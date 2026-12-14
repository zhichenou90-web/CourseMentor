"""按原件的文字块、章节标题和自动裁切图示生成带质检标记与目录推荐的候选切片。"""

import json
import re
import time
from concurrent.futures import ThreadPoolExecutor

import pymupdf

from app.figure_extractor import draft_figure_caption, extract_page_figures
from app.pdf_parser import MAX_PDF_BYTES, PdfParseError

TARGET_LENGTH = 800
CODE_BLOCK_MAX_LENGTH = 1400
CHUNK_OVERLAP = 80
MAX_BATCH_PAGES = 12
MAX_CHUNKS = 300
MAX_MARKDOWN_CHUNKS = 2000
HEADING = re.compile(r"^(?:第[一二三四五六七八九十\d]+[章节]\s*|\d+(?:\.\d+){1,4}\s+|[一二三四五六七八九十]+[、．]\s*)")
CODE_HINT = re.compile(r"(?:->|typedef\s+|struct\s+|Status\s+|void\s+|int\s+\w+\s*\(|while\s*\(|for\s*\(|算法\s*\d)")
_PAGE_MARKER_RE = re.compile(r"^\s*<!--\s*page:\s*(\d+)\s*-->\s*$")
_MD_HEADING_RE = re.compile(r"^(#{1,6})\s+(.+?)\s*$")
_MD_ASSET_IMG_LINE_RE = re.compile(r"^!\[[^\]]*\]\(asset://([A-Za-z0-9._-]+)\)\s*$")
_MD_ASSET_ANY_RE = re.compile(r"!\[[^\]]*\]\(asset://([A-Za-z0-9._-]+)\)")
_MD_FENCE_RE = re.compile(r"^\s*(```|~~~)")


def generate_chunks(raw: bytes, first: int, last: int) -> bytes:
    """兼容既有调用：在限定的物理页范围内仅生成正文切片 JSON。"""
    chunks_bytes, _ = generate_chunks_with_assets(raw, first, last, course_outline=None, allow_external_image=False)
    return chunks_bytes


def generate_chunks_with_assets(
    raw: bytes,
    first: int,
    last: int,
    course_outline: list[dict] | None = None,
    allow_external_image: bool = False,
    deadline_monotonic: float | None = None,
) -> tuple[bytes, bytes | None]:
    """在限定物理页与租约截止时间内执行结构感知切片、自动提图裁切、上下文图注、目录推荐与三档质检。"""
    if not raw.startswith(b"%PDF-") or len(raw) > MAX_PDF_BYTES:
        raise PdfParseError("PDF_INVALID")
    try:
        document = pymupdf.open(stream=raw, filetype="pdf")
    except (pymupdf.FileDataError, RuntimeError) as exc:
        raise PdfParseError("PDF_INVALID") from exc

    page_bundles: list[tuple[int, str | None, list[tuple[str, str]], list]] = []
    outline = course_outline or []
    active_chapter_heading = ""
    pending_figures = []
    with document:
        if document.needs_pass:
            raise PdfParseError("PDF_ENCRYPTED")
        if not 1 <= first <= last <= document.page_count or last - first + 1 > MAX_BATCH_PAGES:
            raise PdfParseError("PDF_LIMIT_EXCEEDED")
        for number in range(first, last + 1):
            if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                raise TimeoutError("RECHUNK_DEADLINE_EXCEEDED")
            page = document[number - 1]
            page_text = page.get_text("text", sort=True).replace("\x00", "")
            label = page.get_label().strip()
            label = label if label and len(label.encode("utf-16-le")) <= 64 else None
            page_pieces, active_chapter_heading = split_page(page, number, active_chapter_heading)
            page_figures = extract_page_figures(page, number, page_text)
            page_bundles.append((number, label, page_pieces, page_figures))
            pending_figures.extend(page_figures)

    # 2. 在开启第三方图片外发且单批含多张裁图时使用有界线程池并发起草图注，严格按原页序与图序组装结果
    drafted_by_key: dict[str, object] = {}
    if pending_figures:
        if allow_external_image and len(pending_figures) > 1:
            def _draft_with_deadline(fig):
                """检查批次租约截止时间后为单张教学示意图起草图注。"""
                if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                    raise TimeoutError("RECHUNK_DEADLINE_EXCEEDED")
                return fig.asset_key, draft_figure_caption(fig, allow_external_image=True)

            with ThreadPoolExecutor(max_workers=min(4, len(pending_figures))) as pool:
                for asset_key, draft in pool.map(_draft_with_deadline, pending_figures):
                    drafted_by_key[asset_key] = draft
        else:
            for figure in pending_figures:
                if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                    raise TimeoutError("RECHUNK_DEADLINE_EXCEEDED")
                drafted_by_key[figure.asset_key] = draft_figure_caption(
                    figure, allow_external_image=allow_external_image
                )

    chunks: list[dict] = []
    assets: list[dict] = []
    for number, label, page_pieces, page_figures in page_bundles:
        ordinal = 0
        # 按原物理页内文本流顺序写入带章节面包屑与代码保护的正文切片
        for title, text in page_pieces:
            ordinal += 1
            chapter_id, point_id = recommend_outline(title, text, outline)
            quality_status, quality_flags = evaluate_text_quality(text, chapter_id, point_id, bool(outline))
            chunks.append({
                "pdfPage": number,
                "ordinal": ordinal,
                "title": title[:180],
                "content": text,
                "printedPageLabel": label,
                "kind": "TEXT",
                "assetKey": None,
                "qualityStatus": quality_status,
                "qualityFlags": quality_flags,
                "recommendedChapterId": chapter_id,
                "recommendedKnowledgePointId": point_id,
            })
            if len(chunks) > MAX_CHUNKS:
                raise PdfParseError("PDF_LIMIT_EXCEEDED")

        # 紧随本页正文按检测序写入自动裁切图示切片
        for figure in page_figures:
            draft = drafted_by_key[figure.asset_key]
            chapter_id, point_id = recommend_outline(draft.title, draft.content, outline)
            flags = list(draft.quality_flags)
            if outline and point_id is None and "UNMATCHED_KP" not in flags:
                flags.append("UNMATCHED_KP")
            ordinal += 1
            assets.append({
                "assetKey": figure.asset_key,
                "assetType": figure.asset_type,
                "pdfPage": figure.pdf_page,
                "bbox": figure.bbox,
                "captionText": figure.caption_text,
                "extractSource": figure.extract_source,
                "mimeType": "image/png",
                "imageBase64": figure.image_base64,
            })
            chunks.append({
                "pdfPage": number,
                "ordinal": ordinal,
                "title": draft.title[:180],
                "content": draft.content,
                "printedPageLabel": label,
                "kind": "FIGURE",
                "assetKey": figure.asset_key,
                "qualityStatus": draft.quality_status,
                "qualityFlags": flags,
                "recommendedChapterId": chapter_id,
                "recommendedKnowledgePointId": point_id,
            })
            if len(chunks) > MAX_CHUNKS:
                raise PdfParseError("PDF_LIMIT_EXCEEDED")

    if not chunks:
        raise PdfParseError("CHUNK_NO_CONTENT")
    chunks_bytes = json.dumps(chunks, ensure_ascii=False, separators=(",", ":")).encode("utf8")
    if len(chunks_bytes) > 4 * 1024 * 1024:
        raise PdfParseError("PDF_LIMIT_EXCEEDED")
    assets_bytes = None
    if assets:
        assets_bytes = json.dumps(assets, ensure_ascii=False, separators=(",", ":")).encode("utf8")
        if len(assets_bytes) > 15 * 1024 * 1024:
            raise PdfParseError("PDF_LIMIT_EXCEEDED")
    return chunks_bytes, assets_bytes


def split_page(page: pymupdf.Page, number: int, inherited_chapter: str = "") -> tuple[list[tuple[str, str]], str]:
    """以标题和文字块为边界组合正文，维护章节面包屑并尽量保护完整代码块不被腰斩。"""
    result: list[tuple[str, str]] = []
    chapter_heading = inherited_chapter
    section_title = f"PDF 第 {number} 页"
    pending = ""
    for block in text_blocks(page):
        if len(block) <= 88 and "\n" not in block and HEADING.match(block):
            if pending:
                result.append((_format_breadcrumb(chapter_heading, section_title), pending))
                pending = ""
            heading = block.strip()
            if heading.startswith("第") and ("章" in heading[:6]):
                chapter_heading = heading
            section_title = heading
            continue
        is_code = bool(CODE_HINT.search(block))
        limit = CODE_BLOCK_MAX_LENGTH if is_code else TARGET_LENGTH
        pending = append_block_with_overlap(
            result,
            _format_breadcrumb(chapter_heading, section_title),
            pending,
            block,
            limit=limit,
            overlap=CHUNK_OVERLAP,
        )
    if pending:
        result.append((_format_breadcrumb(chapter_heading, section_title), pending))
    return result, chapter_heading


def _format_breadcrumb(chapter_heading: str, section_title: str) -> str:
    """将章节标题与当前小节标题组合为检索友好的面包屑标题。"""
    if chapter_heading and section_title != chapter_heading and not section_title.startswith("PDF 第 "):
        return f"{chapter_heading} / {section_title}"[:180]
    return section_title[:180]


def recommend_outline(title: str, content: str, outline: list[dict]) -> tuple[int | None, int | None]:
    """根据课程启用目录的标题匹配度，为候选切片自动推荐章节和知识点标识。"""
    if not outline:
        return None, None
    haystack = f"{title}\n{content}".casefold()
    best_score = 0
    best_pair: tuple[int | None, int | None] = (None, None)
    for chapter in outline:
        chapter_title = str(chapter.get("title") or "").strip().casefold()
        chapter_id = int(chapter["chapterId"]) if chapter.get("chapterId") else None
        chapter_bonus = 2 if chapter_title and chapter_title in haystack else 0
        points = chapter.get("knowledgePoints") or []
        if not points and chapter_bonus > best_score and chapter_id is not None:
            best_score = chapter_bonus
            best_pair = (chapter_id, None)
        for point in points:
            point_title = str(point.get("title") or "").strip().casefold()
            if not point_title:
                continue
            score = chapter_bonus
            if point_title in title.casefold():
                score += 6
            elif point_title in haystack:
                score += 4
            else:
                # 统计长度 >= 2 的核心子词命中情况，提高近似表述匹配率
                tokens = [tok for tok in re.split(r"[\s/、，,（）()]+", point_title) if len(tok) >= 2]
                hits = sum(1 for tok in tokens if tok in haystack)
                score += hits * 2
            if score > best_score and score >= 3 and chapter_id is not None:
                best_score = score
                best_pair = (chapter_id, int(point["knowledgePointId"]))
    return best_pair


def evaluate_text_quality(
    text: str,
    chapter_id: int | None,
    point_id: int | None,
    has_outline: bool,
) -> tuple[str, list[str]]:
    """对正文切片执行规则自动质检，输出 PASS / WARNING / ERROR 及原因标签。"""
    stripped = text.strip()
    flags: list[str] = []
    if not stripped:
        return "ERROR", ["EMPTY_CONTENT"]
    garbled = stripped.count("\ufffd")
    if garbled >= 3 or (len(stripped) > 0 and garbled / len(stripped) > 0.05):
        return "ERROR", ["GARBLED_TEXT"]
    if len(stripped) < 15:
        flags.append("SHORT_CONTENT")
    if CODE_HINT.search(stripped):
        flags.append("CODE_BLOCK_DETECTED")
    if has_outline and point_id is None:
        flags.append("UNMATCHED_KP")
    status = "WARNING" if flags else "PASS"
    return status, flags


def text_blocks(page: pymupdf.Page) -> list[str]:
    """提取文字块，按坐标过滤边缘竖排文字和孤立页码。"""
    width, height = page.cropbox.width, page.cropbox.height
    blocks = page.get_text("dict", flags=pymupdf.TEXTFLAGS_TEXT, sort=True)["blocks"]
    result = []
    for block in blocks:
        if block["type"] != 0:
            continue
        lines = []
        for line in block["lines"]:
            left, top, right, bottom = line["bbox"]
            text = "".join(span["text"] for span in line["spans"]).replace("\x00", "").rstrip()
            at_edge = right <= width * 0.13 or left >= width * 0.87
            vertical = abs(line["dir"][1]) > 0.45 or line.get("wmode") == 1
            narrow_margin = at_edge and right - left < width * 0.065 and len(text.strip()) <= 3
            page_number = text.strip().isdigit() and (top < height * 0.10 or bottom > height * 0.92 or at_edge)
            if text.strip() and not (at_edge and vertical or narrow_margin or page_number):
                lines.append(text)
        if lines:
            result.append("\n".join(lines))
    return result


def _tail_overlap(text: str, overlap: int = CHUNK_OVERLAP) -> str:
    """从前一片正文末尾截取不超过指定长度的重叠衔接文本，并尽量对齐到完整句边界。"""
    cleaned = text.strip()
    if overlap <= 0 or not cleaned:
        return ""
    if len(cleaned) <= overlap:
        return cleaned
    tail = cleaned[-overlap:]
    search_end = overlap // 2
    candidates = [pos for pos in (tail.find(mark, 0, search_end) for mark in "。！？\n；") if pos >= 0]
    if candidates:
        split_pos = min(candidates) + 1
        aligned = tail[split_pos:].lstrip()
        if aligned:
            return aligned
    return tail.lstrip()


def append_block_with_overlap(
    chunks: list[tuple[str, str]],
    title: str,
    pending: str,
    block: str,
    limit: int = TARGET_LENGTH,
    overlap: int = CHUNK_OVERLAP,
) -> str:
    """向同小节累积缓冲区追加文本块，超限输出时在相邻切片间保留句边界对齐的重叠上下文。"""
    effective_overlap = max(0, min(overlap, limit // 4))
    pieces = split_long(block, limit, overlap=effective_overlap)
    for idx, piece in enumerate(pieces):
        if pending and len(pending) + len(piece) + 2 > limit:
            flushed = pending
            chunks.append((title, flushed))
            carry = _tail_overlap(flushed, effective_overlap) if idx == 0 and effective_overlap > 0 else ""
            if carry and len(carry) + len(piece) + 2 <= limit + effective_overlap + 2:
                pending = f"{carry}\n\n{piece}"
            else:
                pending = piece
        else:
            pending = f"{pending}\n\n{piece}" if pending else piece
    return pending


def split_long(text: str, limit: int = TARGET_LENGTH, overlap: int = 0) -> list[str]:
    """优先在句末或换行处切开过长内容，并支持在相邻分片间保留句边界对齐的重叠上下文。"""
    cleaned = text.strip()
    if not cleaned:
        return []
    if len(cleaned) <= limit:
        return [cleaned]

    effective_overlap = max(0, min(overlap, limit // 4))
    pieces: list[str] = []
    start = 0
    total = len(cleaned)
    while start < total:
        if total - start <= limit:
            tail_piece = cleaned[start:].strip()
            if tail_piece:
                pieces.append(tail_piece)
            break

        search_from = start + limit // 2
        search_to = start + limit
        boundary = max(cleaned.rfind(mark, search_from, search_to) for mark in "。！？\n；")
        cut = boundary + 1 if boundary >= 0 else search_to
        head = cleaned[start:cut].strip()
        if head:
            pieces.append(head)

        if cut >= total:
            break

        if effective_overlap > 0:
            back_start = max(start + 1, cut - effective_overlap)
            align_end = min(cut - 1, back_start + effective_overlap // 2)
            candidates = [
                pos
                for pos in (cleaned.find(mark, back_start, align_end) for mark in "。！？\n；")
                if pos >= 0
            ]
            next_start = min(candidates) + 1 if candidates else back_start
            while next_start < cut and cleaned[next_start].isspace():
                next_start += 1
            if next_start <= start or next_start >= cut:
                next_start = cut
        else:
            next_start = cut

        while next_start < total and cleaned[next_start] == "\n":
            next_start += 1
        start = next_start
    return pieces


def _markdown_tail_overlap(text: str, overlap: int = CHUNK_OVERLAP) -> str:
    """在提取 Markdown 重叠尾前先剥离图片锚点行，防止前一片的插图引用渗入下一片。"""
    if overlap <= 0 or not text:
        return ""
    stripped_lines = [line for line in text.splitlines() if not _MD_ASSET_ANY_RE.search(line)]
    cleaned = "\n".join(stripped_lines).strip()
    if not cleaned:
        return ""
    return _tail_overlap(cleaned, overlap)


def _clamp_page(raw_page: int, page_from: int, page_to: int) -> int:
    """将 Markdown 页锚点编号钳制在当前任务授权页区间内。"""
    return max(page_from, min(page_to, int(raw_page)))


def _parse_markdown_blocks(markdown_text: str, page_from: int, page_to: int) -> list[tuple[str, int, int, int, str]]:
    """逐行扫描标准化 Markdown，提取标题块与代码/表格/图文原子块及所属起止页码。

    返回列表元素为 (kind, level, p_from, p_to, text)，其中 kind 取值为 heading / atomic / text。
    """
    lines = markdown_text.replace("\x00", "").replace("\r\n", "\n").replace("\r", "\n").splitlines()
    blocks: list[tuple[str, int, int, int, str]] = []
    cur_page = page_from
    idx = 0
    total = len(lines)

    while idx < total:
        line = lines[idx]
        page_match = _PAGE_MARKER_RE.match(line)
        if page_match:
            cur_page = _clamp_page(int(page_match.group(1)), page_from, page_to)
            idx += 1
            continue

        if not line.strip():
            idx += 1
            continue

        heading_match = _MD_HEADING_RE.match(line)
        if heading_match:
            level = len(heading_match.group(1))
            blocks.append(("heading", level, cur_page, cur_page, heading_match.group(2).strip()))
            idx += 1
            continue

        fence_match = _MD_FENCE_RE.match(line)
        if fence_match:
            fence = fence_match.group(1)
            start_page = cur_page
            buf = [line]
            idx += 1
            while idx < total:
                cur_line = lines[idx]
                p_match = _PAGE_MARKER_RE.match(cur_line)
                if p_match:
                    cur_page = _clamp_page(int(p_match.group(1)), page_from, page_to)
                    idx += 1
                    continue
                buf.append(cur_line)
                idx += 1
                if cur_line.strip().startswith(fence):
                    break
            blocks.append(("atomic", 0, start_page, cur_page, "\n".join(buf).strip()))
            continue

        if _MD_ASSET_IMG_LINE_RE.match(line.strip()):
            start_page = cur_page
            buf = [line.strip()]
            idx += 1
            # 吸收紧贴在插图下方的引用块图注，保持图文一体不腰斩
            while idx < total:
                peek = lines[idx]
                p_match = _PAGE_MARKER_RE.match(peek)
                if p_match:
                    cur_page = _clamp_page(int(p_match.group(1)), page_from, page_to)
                    idx += 1
                    continue
                if not peek.strip() and idx + 1 < total and lines[idx + 1].lstrip().startswith(">"):
                    idx += 1
                    continue
                if peek.lstrip().startswith(">"):
                    buf.append(peek.rstrip())
                    idx += 1
                    continue
                break
            blocks.append(("atomic", 0, start_page, cur_page, "\n".join(buf).strip()))
            continue

        if line.lstrip().startswith("|") and idx + 1 < total and lines[idx + 1].lstrip().startswith("|"):
            start_page = cur_page
            buf = [line.rstrip()]
            idx += 1
            while idx < total:
                cur_line = lines[idx]
                p_match = _PAGE_MARKER_RE.match(cur_line)
                if p_match:
                    cur_page = _clamp_page(int(p_match.group(1)), page_from, page_to)
                    idx += 1
                    continue
                if cur_line.lstrip().startswith("|"):
                    buf.append(cur_line.rstrip())
                    idx += 1
                    continue
                break
            blocks.append(("atomic", 0, start_page, cur_page, "\n".join(buf).strip()))
            continue

        # 收集连续普通段落行，直到空行或特殊结构边界
        start_page = cur_page
        buf = [line.rstrip()]
        idx += 1
        while idx < total:
            cur_line = lines[idx]
            p_match = _PAGE_MARKER_RE.match(cur_line)
            if p_match:
                cur_page = _clamp_page(int(p_match.group(1)), page_from, page_to)
                idx += 1
                continue
            if (not cur_line.strip() or _MD_HEADING_RE.match(cur_line) or _MD_FENCE_RE.match(cur_line)
                    or _MD_ASSET_IMG_LINE_RE.match(cur_line.strip())
                    or (cur_line.lstrip().startswith("|") and idx + 1 < total and lines[idx + 1].lstrip().startswith("|"))):
                break
            buf.append(cur_line.rstrip())
            idx += 1
        blocks.append(("text", 0, start_page, cur_page, "\n".join(buf).strip()))

    return blocks


def generate_chunks_from_markdown(
    markdown_text: str,
    page_from: int,
    page_to: int,
    course_outline: list[dict] | None = None,
) -> bytes:
    """基于标准图文 Markdown 执行统一结构感知切分，支持面包屑、原子块保护、80 字重叠与跨页绑定。"""
    cleaned = (markdown_text or "").replace("\x00", "").strip()
    if not cleaned:
        raise PdfParseError("CHUNK_NO_CONTENT")
    if not 1 <= page_from <= page_to:
        raise PdfParseError("PDF_LIMIT_EXCEEDED")

    blocks = _parse_markdown_blocks(cleaned, page_from, page_to)
    heading_stack: list[tuple[int, str]] = []
    pending_parts: list[tuple[int, int, str]] = []
    raw_chunks: list[tuple[str, int, int, str]] = []  # (title, p_from, p_to, content)

    def _current_title(fallback_page: int) -> str:
        """组合当前多级标题面包屑，未出现标题时回退为物理页提示。"""
        if heading_stack:
            return " / ".join(name for _, name in heading_stack)[:180]
        return f"PDF 第 {fallback_page} 页"

    def _flush_pending(fallback_page: int) -> str:
        """将当前小节缓冲合并为单条候选切片并返回正文，空缓冲时返回空字符串。"""
        nonlocal pending_parts
        if not pending_parts:
            return ""
        text = "\n\n".join(part[2] for part in pending_parts).strip()
        p_from = min(part[0] for part in pending_parts)
        p_to = max(part[1] for part in pending_parts)
        pending_parts = []
        if text:
            raw_chunks.append((_current_title(fallback_page), p_from, p_to, text))
        return text

    for kind, level, b_from, b_to, body in blocks:
        if kind == "heading":
            _flush_pending(b_from)
            while heading_stack and heading_stack[-1][0] >= level:
                heading_stack.pop()
            heading_stack.append((level, body[:88]))
            continue

        is_atomic = kind == "atomic" or bool(CODE_HINT.search(body))
        limit = CODE_BLOCK_MAX_LENGTH if is_atomic else TARGET_LENGTH
        pieces = split_long(body, limit, overlap=CHUNK_OVERLAP)
        for p_idx, piece in enumerate(pieces):
            current_joined = "\n\n".join(item[2] for item in pending_parts)
            if pending_parts and len(current_joined) + len(piece) + 2 > limit:
                flushed_text = _flush_pending(b_from)
                carry = _markdown_tail_overlap(flushed_text, CHUNK_OVERLAP) if p_idx == 0 else ""
                if carry and len(carry) + len(piece) + 2 <= limit + CHUNK_OVERLAP + 2:
                    pending_parts = [(b_from, b_from, carry), (b_from, b_to, piece)]
                else:
                    pending_parts = [(b_from, b_to, piece)]
            else:
                pending_parts.append((b_from, b_to, piece))

    _flush_pending(page_to)

    if not raw_chunks:
        raise PdfParseError("CHUNK_NO_CONTENT")
    if len(raw_chunks) > MAX_MARKDOWN_CHUNKS:
        raise PdfParseError("PDF_LIMIT_EXCEEDED")

    outline = course_outline or []
    ordinal_by_page: dict[int, int] = {}
    result: list[dict] = []
    for title, c_from, c_to, body in raw_chunks:
        ord_no = ordinal_by_page.get(c_from, 0) + 1
        ordinal_by_page[c_from] = ord_no
        asset_match = _MD_ASSET_ANY_RE.search(body)
        asset_key = asset_match.group(1) if asset_match else None
        chapter_id, point_id = recommend_outline(title, body, outline)
        q_status, q_flags = evaluate_text_quality(body, chapter_id, point_id, bool(outline))
        if asset_key and "待核对图示" in body and "FIGURE_CAPTION_REQUIRED" not in q_flags:
            q_flags.append("FIGURE_CAPTION_REQUIRED")
            q_status = "WARNING" if q_status != "ERROR" else q_status
        elif asset_key and "图示解析" in body and "AUTO_FIGURE_CAPTION" not in q_flags:
            q_flags.append("AUTO_FIGURE_CAPTION")
            q_status = "WARNING" if q_status != "ERROR" else q_status

        result.append({
            "pdfPage": c_from,
            "pdfPageTo": c_to,
            "ordinal": ord_no,
            "title": title[:180],
            "content": body[:3950],
            "printedPageLabel": None,
            "kind": "TEXT",
            "assetKey": asset_key,
            "qualityStatus": q_status,
            "qualityFlags": q_flags,
            "recommendedChapterId": chapter_id,
            "recommendedKnowledgePointId": point_id,
        })

    encoded = json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(encoded) > 12 * 1024 * 1024:
        raise PdfParseError("PDF_LIMIT_EXCEEDED")
    return encoded
