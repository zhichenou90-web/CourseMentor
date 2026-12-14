"""为具有外发授权的资料版本构建 Chroma 向量和 BM25 分词快照。"""

import asyncio
import json
import math
import os
import re
import tempfile
import threading
from functools import lru_cache
from pathlib import Path
from urllib.parse import urlsplit

import chromadb
import httpx
import jieba
from pydantic import BaseModel, Field, ValidationError
from rank_bm25 import BM25Okapi

from app.config import settings

MODEL = "text-embedding-v4"
BATCH_SIZE = 8
ALLOWED_DIMENSIONS = {64, 128, 256, 512, 768, 1024, 1536, 2048}
CHROMA_LOCK = threading.Lock()
ID = r"^[1-9][0-9]{0,18}$"
POINTER_EXPR = re.compile(r"[A-Za-z_][A-Za-z0-9_]*(?:->|\.)[A-Za-z_][A-Za-z0-9_]*")
CODE_IDENT = re.compile(r"[A-Za-z_][A-Za-z0-9_]*_[A-Za-z0-9_]+")
COURSE_TERMS = (
    "数据结构", "线性表", "顺序表", "链表", "单链表", "双链表", "双向链表", "循环链表",
    "静态链表", "头结点", "头节点", "头指针", "尾指针", "前驱", "后继",
    "顺序栈", "链栈", "共享栈", "入栈", "出栈", "栈顶", "栈底",
    "循环队列", "链队列", "顺序队列", "双端队列", "入队", "出队", "队头", "队尾", "判空", "判满",
    "时间复杂度", "空间复杂度", "原地逆置", "尾插法", "头插法", "二叉树", "哈夫曼树", "邻接矩阵", "邻接表",
)
for _term in COURSE_TERMS:
    jieba.add_word(_term)


class IndexFailure(Exception):
    """携带可回报给业务端的受控失败代码。"""


class IndexChunk(BaseModel):
    """表示清单中的正文及可定位回原件的元数据。"""

    chunkId: str = Field(pattern=ID)
    chapterId: str = Field(pattern=ID)
    knowledgePointId: str = Field(pattern=ID)
    title: str | None
    content: str = Field(min_length=1, max_length=8000)
    kind: str
    pdfPageFrom: int = Field(gt=0)
    pdfPageTo: int = Field(gt=0)
    printedPageLabel: str | None


class Manifest(BaseModel):
    """固定一次索引尝试要处理的课程和资料版本。"""

    courseId: str = Field(pattern=ID)
    documentId: str = Field(pattern=ID)
    versionId: str = Field(pattern=ID)
    title: str
    digest: str = Field(pattern=r"^[a-f0-9]{64}$")
    items: list[IndexChunk] = Field(min_length=1, max_length=2000)


def index_text(chunk: IndexChunk) -> str:
    """将切片标题与正文组合为统一的索引文本，避免重复拼接首行标题。"""
    content = chunk.content.strip()
    title = (chunk.title or "").strip()
    if not title or content.startswith(title):
        return content
    return f"{title}\n{content}"


def tokenize(text: str) -> list[str]:
    """分割中文正文，并保留完整 C/Python 代码标识（含下划线和指针成员访问）供 BM25 精确匹配。"""
    lowered = text.casefold()
    terms = [term for term in jieba.lcut(lowered, HMM=False)
             if any(character.isalnum() or character == "_" for character in term)]
    # 补充保留指针/成员表达式（如 head->next、l.elem）与含下划线标识符（如 init_list），避免被 jieba 拆碎
    extras = POINTER_EXPR.findall(lowered) + CODE_IDENT.findall(lowered)
    for token in extras:
        if token not in terms:
            terms.append(token)
    return terms


def embedding_endpoint() -> str:
    """校验运行环境中的地址，只把凭据发往配置的 HTTPS 端点。"""
    address = settings.dashscope_base_url.strip().rstrip("/")
    try:
        parts = urlsplit(address)
        if (parts.scheme != "https" or not parts.hostname or parts.username or parts.password
                or parts.query or parts.fragment or not settings.dashscope_api_key.strip()
                or settings.dashscope_embedding_dimensions not in ALLOWED_DIMENSIONS):
            raise IndexFailure("INDEX_CONFIGURATION")
    except ValueError as exc:
        raise IndexFailure("INDEX_CONFIGURATION") from exc
    return address if parts.path.endswith("/embeddings") else address + "/embeddings"


async def embed(client: httpx.AsyncClient, endpoint: str, texts: list[str], dimensions: int) -> list[list[float]]:
    """请求明确的文本嵌入维度，对限流或瞬时服务端故障做有界退避重试并核验返回向量。"""
    body = {"model": MODEL, "input": texts, "dimensions": dimensions, "encoding_format": "float"}
    response = None
    for attempt in range(3):
        try:
            response = await client.post(endpoint, json=body)
        except httpx.TransportError as exc:
            if attempt >= 2:
                raise IndexFailure("INDEX_UNAVAILABLE") from exc
            await asyncio.sleep(1.5 * (attempt + 1))
            continue
        if response.status_code in (400, 401, 402, 403, 404, 422):
            raise IndexFailure("INDEX_CONFIGURATION")
        if (response.status_code == 429 or response.status_code >= 500) and attempt < 2:
            await asyncio.sleep(1.5 * (attempt + 1))
            continue
        response.raise_for_status()
        break
    if response is None:
        raise IndexFailure("INDEX_UNAVAILABLE")
    try:
        data = sorted(response.json()["data"], key=lambda item: item["index"])
        if [item["index"] for item in data] != list(range(len(texts))):
            raise ValueError("嵌入返回条数或编号不匹配")
        vectors = [item["embedding"] for item in data]
        if any(len(vector) != dimensions or not all(math.isfinite(value) for value in vector) for vector in vectors):
            raise ValueError("嵌入维度或元素无效")
        return vectors
    except (KeyError, TypeError, ValueError) as exc:
        raise IndexFailure("INDEX_UNAVAILABLE") from exc


@lru_cache(maxsize=1)
def vector_client():
    """复用本机持久化 Chroma 客户端，数据按嵌入配置共用集合。"""
    return chromadb.PersistentClient(path=str(settings.chroma_dir))


def collection(dimensions: int):
    """选择具有同一模型和维度的余弦向量集合，禁止隐式嵌入。"""
    return vector_client().get_or_create_collection(
        name=f"course-mentor-{MODEL}-{dimensions}", embedding_function=None,
        configuration={"hnsw": {"space": "cosine"}},
    )


def index_scope(course_id: str, version_id: str, build_id: str) -> dict:
    """生成同时约束课程、资料版本及构建尝试的 Chroma 查询条件。"""
    return {"$and": [{"course_id": course_id}, {"version_id": version_id}, {"index_build_id": build_id}]}


def write_vectors(manifest: Manifest, build_id: str, dimensions: int,
                  chunks: list[IndexChunk], vectors: list[list[float]]) -> None:
    """按构建尝试及切片稳定标识写入一批向量，保留原页定位（受进程锁保护）。"""
    with CHROMA_LOCK:
        collection(dimensions).upsert(
            ids=[f"{manifest.courseId}:{manifest.versionId}:{build_id}:{chunk.chunkId}" for chunk in chunks],
            embeddings=vectors,
            metadatas=[{
                "course_id": manifest.courseId, "document_id": manifest.documentId,
                "version_id": manifest.versionId, "index_build_id": build_id, "chunk_id": chunk.chunkId,
                "chapter_id": chunk.chapterId, "knowledge_point_id": chunk.knowledgePointId,
                "document_title": manifest.title, "kind": chunk.kind,
                "pdf_page_from": chunk.pdfPageFrom, "pdf_page_to": chunk.pdfPageTo,
                "printed_page_label": chunk.printedPageLabel or "",
            } for chunk in chunks],
        )


def snapshot_path(course_id: str, version_id: str, build_id: str) -> Path:
    """定位构建专属的本地 BM25 快照文件。"""
    return settings.chroma_dir / "bm25" / course_id / version_id / f"{build_id}.json"


def save_snapshot(manifest: Manifest, build_id: str, tokens: list[list[str]]) -> list[str]:
    """核对语料可加载为 BM25，再原子写入当前构建的快照。"""
    ids = [chunk.chunkId for chunk in manifest.items]
    if len(ids) != len(tokens) or not any(tokens):
        raise IndexFailure("INDEX_UNAVAILABLE")
    BM25Okapi(tokens)
    path = snapshot_path(manifest.courseId, manifest.versionId, build_id)
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as stream:
        pending = Path(stream.name)
        try:
            json.dump({"manifestDigest": manifest.digest, "chunkIds": ids, "tokens": tokens},
                      stream, ensure_ascii=False)
        except BaseException:
            stream.close()
            pending.unlink(missing_ok=True)
            raise
    try:
        os.replace(pending, path)
    finally:
        pending.unlink(missing_ok=True)
    # 同版本目录仅保留最近 2 份 BM25 快照，避免长期重索引堆积废快照
    try:
        snapshots = sorted(path.parent.glob("*.json"), key=lambda p: p.stat().st_mtime, reverse=True)
        for stale in snapshots[2:]:
            stale.unlink(missing_ok=True)
    except OSError:
        pass
    return ids


def verify_vectors(manifest: Manifest, build_id: str, dimensions: int) -> list[str]:
    """从实际存储按课程和构建范围回读，确认向量覆盖与清单一致（受进程锁保护）。"""
    with CHROMA_LOCK:
        data = collection(dimensions).get(where=index_scope(manifest.courseId, manifest.versionId, build_id),
                                         include=["metadatas"])
    expected = [chunk.chunkId for chunk in manifest.items]
    stored = {metadata["chunk_id"] for metadata in data["metadatas"]}
    if len(data["ids"]) != len(expected) or stored != set(expected):
        raise IndexFailure("INDEX_UNAVAILABLE")
    return expected


def prune_stale_vectors(course_id: str, version_id: str, keep_build_id: str, dimensions: int) -> int:
    """在新构建验证成功后清理同一课程同一资料版本的历史构建废向量，控制 HNSW 索引退化。"""
    with CHROMA_LOCK:
        coll = collection(dimensions)
        existing = coll.get(
            where={"$and": [{"course_id": course_id}, {"version_id": version_id}]},
            include=["metadatas"],
        )
        ids = existing.get("ids") or []
        metas = existing.get("metadatas") or []
        stale_ids = [
            vec_id
            for vec_id, meta in zip(ids, metas)
            if str((meta or {}).get("index_build_id") or "") != keep_build_id
        ]
        if stale_ids:
            coll.delete(ids=stale_ids)
        return len(stale_ids)


async def build_index(backend: httpx.AsyncClient, base: str, course_id: str, version_id: str, build_id: str) -> dict:
    """领取业务清单，分批向量化，成功后回报两路实际覆盖。"""
    endpoint = embedding_endpoint()
    response = await backend.get(base + "/index-input")
    if response.status_code in (403, 404, 409, 422):
        raise IndexFailure("INDEX_SCOPE_CHANGED")
    response.raise_for_status()
    try:
        manifest = Manifest.model_validate(response.json()["data"])
    except (KeyError, ValueError, ValidationError) as exc:
        raise IndexFailure("INDEX_UNAVAILABLE") from exc
    if manifest.courseId != course_id or manifest.versionId != version_id:
        raise IndexFailure("INDEX_SCOPE_CHANGED")
    ids = [chunk.chunkId for chunk in manifest.items]
    if len(set(ids)) != len(ids):
        raise IndexFailure("INDEX_SCOPE_CHANGED")
    dimensions = settings.dashscope_embedding_dimensions
    tokens = []
    async with httpx.AsyncClient(headers={"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"},
                                 timeout=25.0, follow_redirects=False) as client:
        for offset in range(0, len(manifest.items), BATCH_SIZE):
            chunks = manifest.items[offset:offset + BATCH_SIZE]
            texts = [index_text(chunk) for chunk in chunks]
            vectors = await embed(client, endpoint, texts, dimensions)
            await asyncio.to_thread(write_vectors, manifest, build_id, dimensions, chunks, vectors)
            tokens.extend(await asyncio.to_thread(lambda batch=texts: [tokenize(text) for text in batch]))
    bm25_ids = await asyncio.to_thread(save_snapshot, manifest, build_id, tokens)
    vector_ids = await asyncio.to_thread(verify_vectors, manifest, build_id, dimensions)
    await asyncio.to_thread(prune_stale_vectors, manifest.courseId, manifest.versionId, build_id, dimensions)
    return {"embeddingModel": MODEL, "dimensions": dimensions, "manifestDigest": manifest.digest,
            "vectorChunkIds": vector_ids, "bm25ChunkIds": bm25_ids}
