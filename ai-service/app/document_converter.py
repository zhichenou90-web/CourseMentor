"""多格式课程资料转码与解析（支持 PDF、PPTX/DOCX 经 LibreOffice 转 PDF、Markdown/TXT 与图片）。"""

import json
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

import pymupdf

from app.chunk_parser import (
    CHUNK_OVERLAP,
    MAX_CHUNKS,
    TARGET_LENGTH,
    append_block_with_overlap,
    evaluate_text_quality,
    recommend_outline,
    split_long,
)
from app.config import settings
from app.pdf_parser import MAX_PAGES, MAX_RESULT_BYTES, PdfParseError, parse_pdf

TEXT_PAGE_CHAR_LIMIT = 1800
_WINDOWS_SOFFICE_CANDIDATES = (
    r"C:\Program Files\LibreOffice\program\soffice.exe",
    r"C:\Program Files (x86)\LibreOffice\program\soffice.exe",
)
_MD_HEADING_RE = re.compile(r"^(#{1,4})\s+(.+?)\s*$")


def find_libreoffice_bin() -> str | None:
    """按显式配置、系统 PATH 与 Windows 默认安装目录探测 LibreOffice 可执行路径。"""
    configured = (settings.libreoffice_bin or "").strip()
    if configured:
        candidate = Path(configured)
        if candidate.is_file():
            return str(candidate)
    in_path = shutil.which("soffice")
    if in_path:
        return in_path
    for raw_path in _WINDOWS_SOFFICE_CANDIDATES:
        if Path(raw_path).is_file():
            return raw_path
    return None


def convert_office_to_pdf(content: bytes, source_format: str) -> bytes:
    """调用本机 LibreOffice Headless 将 PPTX/DOCX 转为可供 PyMuPDF 与 PDF.js 共用的 PDF 字节流。"""
    soffice = find_libreoffice_bin()
    if not soffice:
        raise PdfParseError("OFFICE_CONVERTER_UNAVAILABLE")

    ext = ".pptx" if source_format.upper() == "PPTX" else ".docx"
    with tempfile.TemporaryDirectory(prefix="cm-office-") as tmp_root:
        root_path = Path(tmp_root)
        in_path = root_path / f"source{ext}"
        out_dir = root_path / "out"
        profile_dir = root_path / "profile"
        out_dir.mkdir(parents=True, exist_ok=True)
        profile_dir.mkdir(parents=True, exist_ok=True)
        in_path.write_bytes(content)

        cmd = [
            soffice,
            "--headless",
            "--nologo",
            "--nofirststartwizard",
            f"-env:UserInstallation={profile_dir.as_uri()}",
            "--convert-to",
            "pdf",
            "--outdir",
            str(out_dir),
            str(in_path),
        ]
        try:
            proc = subprocess.run(
                cmd,
                capture_output=True,
                text=True,
                timeout=max(15, int(settings.office_convert_timeout_seconds)),
                check=False,
            )
        except (subprocess.TimeoutExpired, OSError) as exc:
            raise PdfParseError("OFFICE_CONVERT_FAILED") from exc

        pdf_path = out_dir / "source.pdf"
        if proc.returncode != 0 or not pdf_path.is_file():
            raise PdfParseError("OFFICE_CONVERT_FAILED")
        pdf_bytes = pdf_path.read_bytes()
        if not pdf_bytes.startswith(b"%PDF-"):
            raise PdfParseError("OFFICE_CONVERT_FAILED")
        return pdf_bytes


def paginate_text(text: str, is_markdown: bool = False) -> list[dict]:
    """将 Markdown/TXT 文本按标题或字数切分为连续逻辑页，保证与页级预览结构兼容。"""
    cleaned = text.replace("\x00", "").replace("\r\n", "\n").replace("\r", "\n").strip()
    if not cleaned:
        raise PdfParseError("PDF_NO_TEXT")

    blocks = [part.strip() for part in re.split(r"\n{2,}", cleaned) if part.strip()]
    pages_text: list[str] = []
    current = ""

    for block in blocks:
        is_heading = is_markdown and bool(_MD_HEADING_RE.match(block.splitlines()[0]))
        if current and ((is_heading and len(current) >= 320) or len(current) + len(block) + 2 > TEXT_PAGE_CHAR_LIMIT):
            pages_text.append(current)
            current = ""
        if len(block) > TEXT_PAGE_CHAR_LIMIT:
            for piece in split_long(block, TEXT_PAGE_CHAR_LIMIT, overlap=0):
                if current and len(current) + len(piece) + 2 > TEXT_PAGE_CHAR_LIMIT:
                    pages_text.append(current)
                    current = ""
                current = f"{current}\n\n{piece}" if current else piece
        else:
            current = f"{current}\n\n{block}" if current else block

    if current:
        pages_text.append(current)

    if len(pages_text) > MAX_PAGES:
        raise PdfParseError("PDF_LIMIT_EXCEEDED")

    return [
        {"pdfPage": idx, "printedPageLabel": None, "text": body, "warnings": []}
        for idx, body in enumerate(pages_text, start=1)
    ]


def _parse_image_page(content: bytes) -> list[dict]:
    """校验常见图片格式并生成单页描述记录。"""
    if content.startswith(b"\x89PNG\r\n\x1a\n"):
        fmt = "png"
    elif content.startswith(b"\xff\xd8\xff"):
        fmt = "jpeg"
    elif len(content) >= 12 and content[:4] == b"RIFF" and content[8:12] == b"WEBP":
        fmt = "webp"
    else:
        raise PdfParseError("DOCUMENT_INVALID")

    try:
        pix = pymupdf.Pixmap(content)
        width, height = int(pix.width), int(pix.height)
    except (pymupdf.FileDataError, RuntimeError, ValueError) as exc:
        raise PdfParseError("DOCUMENT_INVALID") from exc
    if width < 1 or height < 1:
        raise PdfParseError("DOCUMENT_INVALID")
    desc = (
        f"[图片资料] 分辨率 {width} × {height} 像素（{fmt.upper()}）。\n"
        "网页内阅读器可直接展示原图；若需纳入文本检索，请在切片校对环节补充或审核文字说明。"
    )
    return [{
        "pdfPage": 1,
        "printedPageLabel": None,
        "text": desc,
        "warnings": ["图片类资料无内嵌纯文本，建议在切片审核时核对补充说明。"],
    }]


def _encode_pages(rows: list[dict]) -> bytes:
    """将逻辑页数组编码为有界 UTF-8 JSON 字节流。"""
    encoded = json.dumps(rows, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) > MAX_RESULT_BYTES:
        raise PdfParseError("PDF_LIMIT_EXCEEDED")
    return encoded


def parse_document(content: bytes, source_format: str) -> tuple[bytes, bytes | None]:
    """按原件格式执行解析：PDF 直接解析，PPTX/DOCX 先转 PDF 再解析，MD/TXT/IMAGE 生成逻辑页。"""
    fmt = (source_format or "PDF").upper()
    if fmt == "PDF":
        return parse_pdf(content), None
    if fmt in ("PPTX", "DOCX"):
        preview_pdf = convert_office_to_pdf(content, fmt)
        return parse_pdf(preview_pdf), preview_pdf
    if fmt in ("MD", "TXT"):
        try:
            text = content.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise PdfParseError("DOCUMENT_INVALID") from exc
        rows = paginate_text(text, is_markdown=(fmt == "MD"))
        return _encode_pages(rows), None
    if fmt == "IMAGE":
        rows = _parse_image_page(content)
        return _encode_pages(rows), None
    raise PdfParseError("DOCUMENT_INVALID")


def generate_text_chunks(
    content: bytes,
    source_format: str,
    first: int,
    last: int,
    course_outline: list[dict] | None = None,
) -> tuple[bytes, bytes | None]:
    """为 Markdown/TXT/图片资料按逻辑页区间切分并执行自动目录推荐与质检。"""
    fmt = (source_format or "MD").upper()
    if fmt in ("MD", "TXT"):
        try:
            text = content.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise PdfParseError("DOCUMENT_INVALID") from exc
        pages = paginate_text(text, is_markdown=(fmt == "MD"))
    elif fmt == "IMAGE":
        pages = _parse_image_page(content)
    else:
        raise PdfParseError("DOCUMENT_INVALID")

    if not 1 <= first <= last <= len(pages):
        raise PdfParseError("PDF_LIMIT_EXCEEDED")

    outline = course_outline or []
    chunks: list[dict] = []
    for row in pages[first - 1 : last]:
        page_no = row["pdfPage"]
        raw_text = row["text"]
        ordinal = 0
        section_title = f"第 {page_no} 节"
        pending = ""
        page_pieces: list[tuple[str, str]] = []
        for block in [p.strip() for p in raw_text.split("\n\n") if p.strip()]:
            first_line = block.splitlines()[0]
            heading_match = _MD_HEADING_RE.match(first_line) if fmt == "MD" else None
            if heading_match:
                if pending:
                    page_pieces.append((section_title, pending))
                    pending = ""
                section_title = heading_match.group(2).strip()[:180]
                rest = "\n".join(block.splitlines()[1:]).strip()
                if not rest:
                    continue
                block = rest

            pending = append_block_with_overlap(
                page_pieces,
                section_title,
                pending,
                block,
                limit=TARGET_LENGTH,
                overlap=CHUNK_OVERLAP,
            )

        if pending:
            page_pieces.append((section_title, pending))

        for title_item, body_item in page_pieces:
            ordinal += 1
            chapter_id, point_id = recommend_outline(title_item, body_item, outline)
            q_status, q_flags = evaluate_text_quality(body_item, chapter_id, point_id, bool(outline))
            chunks.append({
                "pdfPage": page_no,
                "ordinal": ordinal,
                "title": title_item[:180],
                "content": body_item,
                "printedPageLabel": None,
                "kind": "TEXT",
                "assetKey": None,
                "qualityStatus": q_status,
                "qualityFlags": q_flags,
                "recommendedChapterId": chapter_id,
                "recommendedKnowledgePointId": point_id,
            })
            if len(chunks) > MAX_CHUNKS:
                raise PdfParseError("PDF_LIMIT_EXCEEDED")

    if not chunks:
        raise PdfParseError("CHUNK_NO_CONTENT")
    encoded = json.dumps(chunks, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    return encoded, None
