"""只在本机解析文本型 PDF，并逐页保留与原件对应的位置。"""

import json

import pymupdf

MAX_PDF_BYTES = 100 * 1024 * 1024
MAX_PAGES = 500
MAX_RESULT_BYTES = 8 * 1024 * 1024


class PdfParseError(Exception):
    """表示可安全回报给业务后端的 PDF 处理错误。"""


def parse_pdf(content: bytes) -> bytes:
    """提取页序、可用页签和正文，标记缺字或无文本的页面。"""
    if not content.startswith(b"%PDF-"):
        raise PdfParseError("PDF_INVALID")
    if len(content) > MAX_PDF_BYTES:
        raise PdfParseError("PDF_LIMIT_EXCEEDED")
    try:
        document = pymupdf.open(stream=content, filetype="pdf")
    except (pymupdf.FileDataError, RuntimeError) as exc:
        raise PdfParseError("PDF_INVALID") from exc
    with document:
        if document.needs_pass:
            raise PdfParseError("PDF_ENCRYPTED")
        if document.page_count > MAX_PAGES:
            raise PdfParseError("PDF_LIMIT_EXCEEDED")
        return extract_pages(document)


def extract_pages(document: pymupdf.Document) -> bytes:
    """逐页构造有界的 JSON 产物，页号始终从 PDF 的第一页起算。"""
    pages: list[bytes] = []
    total = 2
    has_text = False
    for index, page in enumerate(document, start=1):
        text = page.get_text("text", sort=True).replace("\x00", "").strip("\r\n")
        if len(text.encode("utf-16-le", errors="replace")) > 120_000:
            raise PdfParseError("PDF_LIMIT_EXCEEDED")
        warnings = []
        if not text.strip():
            warnings.append("本页没有可提取文字。")
        else:
            has_text = True
        if "\ufffd" in text:
            warnings.append("本页含无法准确识别的字符，请对照原件。")
        label = page.get_label().strip()
        row = {
            "pdfPage": index,
            "printedPageLabel": label if label and len(label.encode("utf-16-le")) <= 64 else None,
            "text": text,
            "warnings": warnings,
        }
        encoded = json.dumps(row, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        total += len(encoded) + 1
        if total > MAX_RESULT_BYTES:
            raise PdfParseError("PDF_LIMIT_EXCEEDED")
        pages.append(encoded)
    if not has_text:
        raise PdfParseError("PDF_NO_TEXT")
    return b"[" + b",".join(pages) + b"]"
