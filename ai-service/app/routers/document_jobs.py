"""接收 Spring Boot 下发的解析尝试，并通过内部接口读写当前任务。"""

import asyncio
import json
import logging
import time
from datetime import datetime, timezone
from typing import Literal

import httpx
from fastapi import APIRouter, BackgroundTasks, Depends, Header, HTTPException, Request
from pydantic import BaseModel, Field

from app.config import settings
from app.chunk_parser import MAX_BATCH_PAGES, generate_chunks_from_markdown, generate_chunks_with_assets
from app.docmind_parser import convert_to_standard_markdown
from app.document_converter import generate_text_chunks, parse_document
from app.pdf_parser import MAX_PDF_BYTES, PdfParseError
from app.rag_index import IndexFailure, build_index
from app.security import verify_spring_service_token

router = APIRouter(prefix="/internal/v1/document-jobs", tags=["document-jobs"])
logger = logging.getLogger(__name__)
accepted: dict[tuple[str, int], datetime] = {}
running: set[tuple[str, int]] = set()


class Dispatch(BaseModel):
    """标识一次由业务后端创建的本地解析尝试。"""

    jobId: str = Field(pattern=r"^[1-9][0-9]{0,18}$")
    attemptNo: int = Field(gt=0)
    courseId: str = Field(pattern=r"^[1-9][0-9]{0,18}$")
    versionId: str = Field(pattern=r"^[1-9][0-9]{0,18}$")
    jobType: Literal["PARSE", "CONVERT_MD", "RECHUNK", "INDEX"]
    sourceFormat: Literal["PDF", "PPTX", "DOCX", "MD", "TXT", "IMAGE"] = "PDF"
    expectedRevision: int = Field(gt=0)
    leaseExpiresAt: datetime
    pdfPageFrom: int | None = Field(default=None, ge=1, le=500)
    pdfPageTo: int | None = Field(default=None, ge=1, le=500)
    skipBlankPages: bool = True
    ingestPageFrom: int | None = Field(default=None, ge=1, le=500)
    ingestPageTo: int | None = Field(default=None, ge=1, le=500)
    externalTextProcessingAllowed: bool = False
    externalImageProcessingAllowed: bool = False
    markdownReady: bool = False
    courseOutline: list[dict] = Field(default_factory=list)


@router.put("/{job_id}/attempts/{attempt}", status_code=202, dependencies=[Depends(verify_spring_service_token)])
async def accept_job(job_id: str, attempt: int, body: Dispatch, request: Request, tasks: BackgroundTasks,
                     lease: str = Header(alias="X-Job-Lease")) -> dict:
    """接收有效尝试并立即应答，重复派发只回显接收状态。"""
    now = datetime.now(timezone.utc)
    if (body.jobId != job_id or body.attemptNo != attempt or len(lease) != 64
            or body.leaseExpiresAt.tzinfo is None or body.leaseExpiresAt <= now):
        raise HTTPException(status_code=409, detail="解析任务尝试或租约无效")
    if body.jobType == "CONVERT_MD" and (
        body.pdfPageFrom is None or body.pdfPageTo is None or body.pdfPageFrom > body.pdfPageTo
    ):
        raise HTTPException(status_code=422, detail="标准 Markdown 转换页范围无效")
    if body.jobType == "RECHUNK" and (
        body.pdfPageFrom is None or body.pdfPageTo is None
        or body.pdfPageFrom > body.pdfPageTo
        or (not body.markdownReady and not 1 <= body.pdfPageTo - body.pdfPageFrom + 1 <= MAX_BATCH_PAGES)
    ):
        raise HTTPException(status_code=422, detail="切片页范围无效")
    for key, deadline in list(accepted.items()):
        if deadline <= now:
            accepted.pop(key)
    key = (job_id, attempt)
    if key not in accepted:
        if running:
            raise HTTPException(status_code=503, detail="解析服务正在处理另一份资料")
        accepted[key] = body.leaseExpiresAt
        running.add(key)
        tasks.add_task(process_job, body, lease, request.state.request_id)
    return {"data": {"jobId": job_id, "attemptNo": attempt, "status": "ACCEPTED"},
            "requestId": request.state.request_id}


async def process_job(dispatch: Dispatch, lease: str, request_id: str) -> None:
    """从后端读取租约绑定的原件，在后台线程解析，再回报结果。"""
    base = f"/internal/v1/document-jobs/{dispatch.jobId}/attempts/{dispatch.attemptNo}"
    headers = {
        "Authorization": f"Bearer {settings.outbound_service_token}",
        "X-Job-Lease": lease,
        "X-Request-Id": request_id,
    }
    try:
        async with httpx.AsyncClient(base_url=settings.spring_internal_base_url, headers=headers,
                                     timeout=120.0, trust_env=False) as client:
            metadata = {"versionId": dispatch.versionId, "expectedRevision": dispatch.expectedRevision}
            if dispatch.jobType == "INDEX":
                await process_index(client, base, dispatch, metadata)
                return
            try:
                remaining = (dispatch.leaseExpiresAt - datetime.now(timezone.utc)).total_seconds()
                budget = max(1.0, remaining - 8.0)
                deadline_mono = time.monotonic() + budget
                async with asyncio.timeout(budget):
                    assets_payload = None
                    preview_pdf = None
                    if dispatch.jobType == "CONVERT_MD":
                        raw = await download_original(client, base)
                        result, assets_payload = await asyncio.to_thread(
                            convert_to_standard_markdown,
                            raw,
                            dispatch.sourceFormat,
                            dispatch.pdfPageFrom,
                            dispatch.pdfPageTo,
                            dispatch.externalTextProcessingAllowed,
                            dispatch.externalImageProcessingAllowed,
                            dispatch.skipBlankPages,
                            deadline_mono,
                        )
                        part = "markdown"
                    elif dispatch.jobType == "RECHUNK":
                        if dispatch.markdownReady:
                            md_text = await download_markdown(client, base)
                            result = await asyncio.to_thread(
                                generate_chunks_from_markdown,
                                md_text,
                                dispatch.pdfPageFrom,
                                dispatch.pdfPageTo,
                                dispatch.courseOutline,
                            )
                        elif dispatch.sourceFormat in ("MD", "TXT", "IMAGE"):
                            raw = await download_original(client, base)
                            result, assets_payload = await asyncio.to_thread(
                                generate_text_chunks,
                                raw,
                                dispatch.sourceFormat,
                                dispatch.pdfPageFrom,
                                dispatch.pdfPageTo,
                                dispatch.courseOutline,
                            )
                        else:
                            raw = await download_original(client, base)
                            result, assets_payload = await asyncio.to_thread(
                                generate_chunks_with_assets,
                                raw,
                                dispatch.pdfPageFrom,
                                dispatch.pdfPageTo,
                                dispatch.courseOutline,
                                dispatch.externalImageProcessingAllowed,
                                deadline_mono,
                            )
                        part = "chunks"
                    else:
                        raw = await download_original(client, base)
                        result, preview_pdf = await asyncio.to_thread(parse_document, raw, dispatch.sourceFormat)
                        part = "pages"
            except PdfParseError as exc:
                await callback(client, base, {**metadata, "outcome": "FAILED", "errorCode": str(exc)})
            except Exception as exc:
                logger.warning("解析任务 %s 尝试 %s 处理失败（%s）",
                               dispatch.jobId, dispatch.attemptNo, type(exc).__name__)
                await callback(client, base, {**metadata, "outcome": "FAILED", "errorCode": "PARSER_UNAVAILABLE"})
            else:
                await callback(client, base, {**metadata, "outcome": "SUCCEEDED"}, result, part, assets_payload, preview_pdf)
    finally:
        running.discard((dispatch.jobId, dispatch.attemptNo))


async def process_index(client: httpx.AsyncClient, base: str, dispatch: Dispatch, metadata: dict) -> None:
    """在租约剩余时间内构建索引，短暂传输失败仍使用相同的回报载荷。"""
    remaining = (dispatch.leaseExpiresAt - datetime.now(timezone.utc)).total_seconds()
    try:
        async with asyncio.timeout(max(0, remaining - 8)):
            result = await build_index(client, base, dispatch.courseId, dispatch.versionId,
                                       f"{dispatch.jobId}-{dispatch.attemptNo}")
    except IndexFailure as exc:
        await callback(client, base, {**metadata, "outcome": "FAILED", "errorCode": str(exc)})
    except Exception as exc:
        logger.warning("索引任务 %s 尝试 %s 处理失败（%s）", dispatch.jobId, dispatch.attemptNo, type(exc).__name__)
        await callback(client, base, {**metadata, "outcome": "FAILED", "errorCode": "INDEX_UNAVAILABLE"})
    else:
        await callback(client, base, {**metadata, "outcome": "SUCCEEDED", "indexCoverage": result})


async def download_original(client: httpx.AsyncClient, base: str) -> bytes:
    """有界读取 Spring Boot 提供的 PDF，避免把文件路径传给解析器。"""
    raw = bytearray()
    async with client.stream("GET", base + "/original") as response:
        response.raise_for_status()
        async for chunk in response.aiter_bytes():
            raw.extend(chunk)
            if len(raw) > MAX_PDF_BYTES:
                raise PdfParseError("PDF_LIMIT_EXCEEDED")
    return bytes(raw)


async def download_markdown(client: httpx.AsyncClient, base: str) -> str:
    """有界读取后端已保存的标准 Markdown 文稿，供统一 Markdown 切分使用。"""
    raw = bytearray()
    max_md_bytes = 16 * 1024 * 1024
    async with client.stream("GET", base + "/markdown") as response:
        response.raise_for_status()
        async for chunk in response.aiter_bytes():
            raw.extend(chunk)
            if len(raw) > max_md_bytes:
                raise PdfParseError("PDF_LIMIT_EXCEEDED")
    return bytes(raw).decode("utf-8")


async def callback(client: httpx.AsyncClient, base: str, metadata: dict,
                   content: bytes | None = None, part: str = "pages",
                   assets: bytes | None = None, preview_pdf: bytes | None = None) -> None:
    """回报页级产物、标准 Markdown、图文候选、预览 PDF 或错误，遇到短暂传输失败时用原载荷重试一次。"""
    if content is None:
        payload = {"json": metadata}
    else:
        part_filename = "document.md" if part == "markdown" else part + ".json"
        part_mime = "text/markdown" if part == "markdown" else "application/json"
        files = {
            "metadata": (None, json.dumps(metadata), "application/json"),
            part: (part_filename, content, part_mime),
        }
        if assets is not None:
            files["assets"] = ("assets.json", assets, "application/json")
        if preview_pdf is not None:
            files["previewPdf"] = ("preview.pdf", preview_pdf, "application/pdf")
        payload = {"files": files}
    for _ in range(2):
        try:
            response = await client.put(base + "/result", **payload)
            if response.status_code < 500:
                if response.status_code != 200:
                    logger.info("任务回报未被接受，HTTP %s", response.status_code)
                return
        except httpx.TransportError:
            pass
    logger.warning("解析结果未能送达业务后端，等待租约处理")
