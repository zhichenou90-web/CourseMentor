"""从文本型 PDF 页自动提取位图与矢量示意图裁片，并在授权允许时调用 VLM 起草结构化图注。"""

import base64
import json
import logging
import re
import time
from dataclasses import dataclass
from urllib.parse import urlsplit

import httpx
import pymupdf

from app.config import settings

logger = logging.getLogger(__name__)

CAPTION_PATTERN = re.compile(r"图\s*\d+(?:[.\-]\d+)*[^\n]{0,60}")
MAX_FIGURES_PER_PAGE = 4
VECTOR_CLUSTER_GAP_PT = 20.0
MIN_VECTOR_PRIMITIVES = 4
RENDER_DPI = 150


@dataclass
class ExtractedFigure:
    """表示从 PDF 页面自动裁切得到的一张教学示意图及其邻近上下文。"""

    asset_key: str
    asset_type: str
    pdf_page: int
    bbox: list[float]
    caption_text: str | None
    extract_source: str
    image_base64: str
    context_text: str


@dataclass
class FigureCaptionDraft:
    """表示图示切片的正文说明及自动质检结果。"""

    title: str
    content: str
    quality_status: str
    quality_flags: list[str]


def extract_page_figures(page: pymupdf.Page, page_number: int, page_text: str) -> list[ExtractedFigure]:
    """自动检测页面中的嵌入位图与矢量图聚类区域，裁切为 PNG 并关联邻近图题。"""
    min_size = max(48.0, float(settings.figure_min_size_pt))
    page_rect = page.cropbox
    page_area = max(1.0, page_rect.width * page_rect.height)
    caption_blocks = _find_caption_blocks(page)
    candidates: list[tuple[pymupdf.Rect, str]] = []

    # 1. 提取足够大的嵌入位图区域，过滤页眉小图标和装饰细线
    for info in page.get_image_info(xrefs=True):
        rect = pymupdf.Rect(info["bbox"]) & page_rect
        if _is_meaningful_rect(rect, min_size, page_area):
            candidates.append((rect, "EMBEDDED"))

    # 2. 对矢量绘图图元按间距聚类，捕获教材中的链表/栈/队列矢量示意图
    for cluster_rect in _cluster_vector_drawings(page, page_rect, min_size, page_area):
        if not any(_overlap_ratio(cluster_rect, existing) > 0.5 for existing, _ in candidates):
            candidates.append((cluster_rect, "VECTOR_CROP"))

    candidates.sort(key=lambda item: (round(item[0].y0, 1), round(item[0].x0, 1)))
    figures: list[ExtractedFigure] = []
    for index, (rect, source) in enumerate(candidates[:MAX_FIGURES_PER_PAGE], start=1):
        caption, expanded = _attach_nearby_caption(rect, caption_blocks, page_rect)
        clip = _pad_rect(expanded, page_rect, pad=6.0)
        pixmap = page.get_pixmap(clip=clip, dpi=RENDER_DPI, alpha=False)
        png_bytes = pixmap.tobytes("png")
        if not png_bytes or len(png_bytes) > 3 * 1024 * 1024:
            continue
        figures.append(ExtractedFigure(
            asset_key=f"p{page_number}-fig-{index}",
            asset_type="FIGURE",
            pdf_page=page_number,
            bbox=[round(clip.x0, 2), round(clip.y0, 2), round(clip.x1, 2), round(clip.y1, 2)],
            caption_text=caption,
            extract_source=source,
            image_base64=base64.b64encode(png_bytes).decode("ascii"),
            context_text=_extract_context_snippet(page_text, caption),
        ))
    return figures


def draft_figure_caption(figure: ExtractedFigure, allow_external_image: bool) -> FigureCaptionDraft:
    """在图片外发授权允许时调用多模态模型起草结构化图注，否则生成本地待核对占位说明。"""
    default_title = figure.caption_text or f"PDF 第 {figure.pdf_page} 页示意图"
    if not allow_external_image:
        return FigureCaptionDraft(
            title=default_title[:180],
            content=_local_placeholder_text(figure, "当前版本未开启第三方图片处理授权，已保存本地裁片，请对照原图补充结构说明。"),
            quality_status="WARNING",
            quality_flags=["FIGURE_CAPTION_REQUIRED"],
        )

    endpoint = _chat_endpoint()
    if endpoint is None:
        return FigureCaptionDraft(
            title=default_title[:180],
            content=_local_placeholder_text(figure, "AI 服务未配置百炼密钥或地址，已保存裁片供人工核对补充。"),
            quality_status="WARNING",
            quality_flags=["FIGURE_CAPTION_REQUIRED", "VLM_FALLBACK"],
        )

    try:
        parsed = _request_vlm_caption(endpoint, figure)
        return _format_vlm_draft(figure, default_title, parsed)
    except Exception as exc:
        logger.warning("图示 %s 自动生成 VLM 图注失败（%s），已降级为待复核占位", figure.asset_key, type(exc).__name__)
        return FigureCaptionDraft(
            title=default_title[:180],
            content=_local_placeholder_text(figure, "自动读图暂时失败，已保存本地裁片，请对照原图补充说明。"),
            quality_status="WARNING",
            quality_flags=["FIGURE_CAPTION_REQUIRED", "VLM_FALLBACK"],
        )


def _find_caption_blocks(page: pymupdf.Page) -> list[tuple[pymupdf.Rect, str]]:
    """扫描页面文字块中的「图 x.x」图题及其包围盒。"""
    results: list[tuple[pymupdf.Rect, str]] = []
    for block in page.get_text("blocks", sort=True):
        if len(block) < 5 or not isinstance(block[4], str):
            continue
        text = " ".join(block[4].strip().split())
        match = CAPTION_PATTERN.search(text)
        if match:
            results.append((pymupdf.Rect(block[:4]), match.group(0).strip()))
    return results


def _cluster_vector_drawings(
    page: pymupdf.Page,
    page_rect: pymupdf.Rect,
    min_size: float,
    page_area: float,
) -> list[pymupdf.Rect]:
    """将彼此邻近的 PDF 矢量图元聚类为示意图候选区域，过滤页眉页脚分割线并兼容复合路径。"""
    entries: list[tuple[pymupdf.Rect, int]] = []
    for drawing in page.get_drawings():
        rect = drawing.get("rect")
        if rect is None:
            continue
        clipped = pymupdf.Rect(rect) & page_rect
        if clipped.is_empty:
            continue
        # 跳过贯穿整页的极细水平/垂直分割线或接近整页的页面边框
        if (clipped.width > page_rect.width * 0.75 and clipped.height < 4.0) or (
            clipped.width * clipped.height > page_area * 0.82
        ):
            continue
        primitive_count = max(1, len(drawing.get("items") or []))
        entries.append((clipped, primitive_count))

    if sum(count for _, count in entries) < MIN_VECTOR_PRIMITIVES:
        return []

    visited = [False] * len(entries)
    clusters: list[pymupdf.Rect] = []
    for start in range(len(entries)):
        if visited[start]:
            continue
        queue = [start]
        visited[start] = True
        total_primitives = entries[start][1]
        union_rect = pymupdf.Rect(entries[start][0])
        while queue:
            current = queue.pop()
            expanded = _pad_rect(entries[current][0], page_rect, VECTOR_CLUSTER_GAP_PT)
            for nxt in range(len(entries)):
                if not visited[nxt] and expanded.intersects(entries[nxt][0]):
                    visited[nxt] = True
                    queue.append(nxt)
                    total_primitives += entries[nxt][1]
                    union_rect |= entries[nxt][0]
        if total_primitives >= MIN_VECTOR_PRIMITIVES and _is_meaningful_rect(union_rect, min_size, page_area):
            clusters.append(union_rect)
    return clusters


def _is_meaningful_rect(rect: pymupdf.Rect, min_size: float, page_area: float) -> bool:
    """判断矩形是否具备教学示意图的合理尺寸与长宽比。"""
    if rect.is_empty or rect.width < min_size or rect.height < min_size * 0.55:
        return False
    ratio = rect.width / max(rect.height, 1.0)
    area = rect.width * rect.height
    return 0.12 <= ratio <= 8.5 and page_area * 0.008 <= area <= page_area * 0.82


def _overlap_ratio(first: pymupdf.Rect, second: pymupdf.Rect) -> float:
    """计算两个矩形的交集占较小矩形面积的比例。"""
    inter = first & second
    if inter.is_empty:
        return 0.0
    base = min(first.width * first.height, second.width * second.height)
    return (inter.width * inter.height) / max(base, 1.0)


def _attach_nearby_caption(
    rect: pymupdf.Rect,
    captions: list[tuple[pymupdf.Rect, str]],
    page_rect: pymupdf.Rect,
) -> tuple[str | None, pymupdf.Rect]:
    """为裁片匹配上下邻近的图题并将图题并入裁剪区域。"""
    best_text = None
    best_rect = rect
    best_distance = 52.0
    for cap_rect, cap_text in captions:
        horizontal_ok = cap_rect.x1 >= rect.x0 - 40 and cap_rect.x0 <= rect.x1 + 40
        if not horizontal_ok:
            continue
        distance = min(abs(cap_rect.y0 - rect.y1), abs(rect.y0 - cap_rect.y1))
        if distance <= best_distance:
            best_distance = distance
            best_text = cap_text
            best_rect = (rect | cap_rect) & page_rect
    return best_text, best_rect


def _pad_rect(rect: pymupdf.Rect, bounds: pymupdf.Rect, pad: float) -> pymupdf.Rect:
    """在不超出页面范围的前提下适度扩展矩形边界。"""
    return pymupdf.Rect(
        max(bounds.x0, rect.x0 - pad),
        max(bounds.y0, rect.y0 - pad),
        min(bounds.x1, rect.x1 + pad),
        min(bounds.y1, rect.y1 + pad),
    )


def _extract_context_snippet(page_text: str, caption: str | None) -> str:
    """从本页文本中截取与图题相邻的上下文片段，用于约束多模态模型减少幻觉。"""
    cleaned = " ".join(page_text.split())
    if not cleaned:
        return ""
    if caption and caption in cleaned:
        pos = cleaned.find(caption)
        start = max(0, pos - 180)
        end = min(len(cleaned), pos + len(caption) + 180)
        return cleaned[start:end]
    return cleaned[:320]


def _local_placeholder_text(figure: ExtractedFigure, reason: str) -> str:
    """构造未调用云端视觉模型时的本地待复核图示说明。"""
    parts = [f"【图示定位】PDF 第 {figure.pdf_page} 页（裁片 {figure.asset_key}）"]
    if figure.caption_text:
        parts.append(f"【图题】{figure.caption_text}")
    if figure.context_text:
        parts.append(f"【同页上下文】{figure.context_text}")
    parts.append(f"【待复核说明】{reason}")
    return "\n".join(parts)


def _chat_endpoint() -> str | None:
    """校验百炼配置并返回 OpenAI 兼容的 chat/completions 端点地址。"""
    api_key = settings.dashscope_api_key.strip()
    address = settings.dashscope_base_url.strip().rstrip("/")
    if not api_key or not address:
        return None
    parts = urlsplit(address)
    if parts.scheme != "https" or not parts.hostname or parts.username or parts.password:
        return None
    if parts.path.endswith("/embeddings"):
        address = address.removesuffix("/embeddings")
    return address if address.endswith("/chat/completions") else address + "/chat/completions"


def _request_vlm_caption(endpoint: str, figure: ExtractedFigure) -> dict:
    """向百炼多模态模型发送裁图与上下文提示词，解析结构化 JSON 图注。"""
    prompt = (
        "你是计算机专业课程知识库构建助手。请严格根据提供的教学示意图和同页上下文，"
        "输出一个 JSON 对象（不要输出 Markdown 代码块标记），字段包括：\n"
        '- "figureType": 字符串（如 链表/栈/队列/树/图/流程图/表格/其他）\n'
        '- "summary": 一句话检索摘要\n'
        '- "structuredDescription": 准确描述图中节点、指针/边方向、索引位置或操作步骤，严禁编造未画出的元素\n'
        '- "extractedText": 图中出现的关键变量、函数名或标签字符串\n'
        '- "confidence": 仅取 HIGH / MEDIUM / LOW\n'
        '- "uncertainItems": 字符串数组，列出任何模糊或无法确认的关系，无则为空数组\n'
        f"图题：{figure.caption_text or '无明确图题'}\n"
        f"同页上下文：{figure.context_text or '无'}\n"
    )
    payload = {
        "model": settings.dashscope_vlm_model,
        "enable_thinking": False,
        "temperature": 0.1,
        "messages": [{
            "role": "user",
            "content": [
                {"type": "text", "text": prompt},
                {"type": "image_url", "image_url": {"url": f"data:image/png;base64,{figure.image_base64}"}},
            ],
        }],
    }
    headers = {"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"}
    raw_content = None
    with httpx.Client(headers=headers, timeout=30.0, follow_redirects=False) as client:
        for attempt in range(3):
            try:
                response = client.post(endpoint, json=payload)
                if (response.status_code == 429 or response.status_code >= 500) and attempt < 2:
                    time.sleep(1.5 * (attempt + 1))
                    continue
                response.raise_for_status()
                raw_content = response.json()["choices"][0]["message"]["content"]
                break
            except (httpx.TimeoutException, httpx.TransportError):
                if attempt >= 2:
                    raise
                time.sleep(1.5 * (attempt + 1))
    if isinstance(raw_content, list):
        raw_content = "".join(part.get("text", "") for part in raw_content if isinstance(part, dict))
    text = str(raw_content).strip()
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end <= start:
        raise ValueError("VLM 未返回可解析的 JSON 结构")
    return json.loads(text[start:end + 1])


def _format_vlm_draft(figure: ExtractedFigure, default_title: str, data: dict) -> FigureCaptionDraft:
    """将 VLM 返回的结构化图注整理为可读切片正文并计算质检告警标签。"""
    summary = str(data.get("summary") or "").strip()
    description = str(data.get("structuredDescription") or "").strip()
    extracted = str(data.get("extractedText") or "").strip()
    confidence = str(data.get("confidence") or "MEDIUM").strip().upper()
    uncertain = [str(item).strip() for item in (data.get("uncertainItems") or []) if str(item).strip()]
    if not description and not summary:
        raise ValueError("VLM 返回的图注内容为空")

    lines = []
    if figure.caption_text:
        lines.append(f"【图题】{figure.caption_text}")
    if summary:
        lines.append(f"【摘要】{summary}")
    if description:
        lines.append(f"【结构说明】{description}")
    if extracted:
        lines.append(f"【图中标识】{extracted}")
    if uncertain:
        lines.append("【待人工核对项】" + "；".join(uncertain))

    flags = ["AUTO_FIGURE_CAPTION"]
    if confidence != "HIGH" or uncertain:
        flags.append("LOW_VLM_CONFIDENCE")
    return FigureCaptionDraft(
        title=default_title[:180],
        content="\n".join(lines)[:3900],
        quality_status="WARNING",
        quality_flags=flags,
    )
