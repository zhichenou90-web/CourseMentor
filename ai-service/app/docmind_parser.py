"""阿里云文档智能（DocMind）适配、省额度裁页去空页、噪音图过滤与图文标准 Markdown 组装。"""

import base64
import hashlib
import io
import ipaddress
import json
import logging
import re
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit

import httpcore
import httpx
import pymupdf
from alibabacloud_docmind_api20220711 import models as docmind_models
from alibabacloud_docmind_api20220711.client import Client as DocmindClient
from alibabacloud_tea_openapi import models as open_api_models
from alibabacloud_tea_util.models import RuntimeOptions

from app.config import settings
from app.figure_extractor import _chat_endpoint
from app.pdf_parser import MAX_PAGES, MAX_PDF_BYTES, PdfParseError

logger = logging.getLogger(__name__)

_HEADER_FOOTER_TYPES = {"header", "footer", "page_number", "pagenumber", "watermark", "footnote"}
_IMAGE_TYPES = {"image", "figure", "picture", "chart"}
_MD_IMAGE_RE = re.compile(r"!\[([^\]]*)\]\((https?://[^)\s]+)\)")
_FIG_CAPTION_RE = re.compile(r"(?:图|表|Figure|Fig\.?)\s*\d+", re.IGNORECASE)
_QR_KEYWORD_RE = re.compile(
    r"(?:二维码|扫码|扫描下方|手机扫描|微信|公众号|关注我们|扫一扫|版权所有|微课|视频讲解|看视频|在线视频|配套视频|动画演示|微视频)"
)
_VLM_QR_NOTE_RE = re.compile(
    r"\[INVALID_QR_OR_DECORATION\]"
    r"|(?:该|此|本|提供的|图中|图片|图示)[^。\n]{0,48}二维码"
    r"|(?:的|演示)?二维码(?:资源链接|链接|图标|形式|图示)"
    r"|并非[^。\n]*教学图示"
    r"|不包含任何[^。\n]*教学(?:信息|内容)"
    r"|无法从中提取出[^。\n]*教学图示"
)
_PAGE_NUMBER_ONLY_RE = re.compile(r"[-—\s]*\d{1,4}[-—\s]*")


@dataclass
class DocMindFigure:
    """表示经 DocMind 识别并通过噪音过滤后转存本地的一张教学插图。"""

    asset_key: str
    pdf_page: int
    caption_text: str | None
    image_bytes: bytes
    mime_type: str
    context_text: str


def split_page_batches(kept_pages: list[int], batch_size: int = 40) -> list[list[int]]:
    """按固定页数上限将待转换页码切分为连续批次，防止单次 DocMind 任务过大。"""
    step = max(1, int(batch_size))
    return [kept_pages[idx : idx + step] for idx in range(0, len(kept_pages), step)]


def slice_pdf_pages_skip_blank(
    raw: bytes,
    page_from: int,
    page_to: int,
    skip_blank: bool = True,
) -> tuple[bytes, list[int], list[int]]:
    """按目标页范围裁剪 PDF 并跳过纯空白页，同时返回保留页与跳过页的原书物理页码清单。"""
    if not raw.startswith(b"%PDF-") or len(raw) > MAX_PDF_BYTES:
        raise PdfParseError("PDF_INVALID")
    try:
        src = pymupdf.open(stream=raw, filetype="pdf")
    except (pymupdf.FileDataError, RuntimeError) as exc:
        raise PdfParseError("PDF_INVALID") from exc

    kept_pages: list[int] = []
    skipped_pages: list[int] = []
    with src:
        if src.needs_pass:
            raise PdfParseError("PDF_ENCRYPTED")
        if src.page_count > MAX_PAGES or not 1 <= page_from <= page_to <= src.page_count:
            raise PdfParseError("PDF_LIMIT_EXCEEDED")

        out = pymupdf.open()
        with out:
            for page_no in range(page_from, page_to + 1):
                page = src[page_no - 1]
                if skip_blank and _is_blank_pdf_page(page):
                    skipped_pages.append(page_no)
                    continue
                out.insert_pdf(src, from_page=page_no - 1, to_page=page_no - 1)
                kept_pages.append(page_no)
            if not kept_pages:
                raise PdfParseError("PDF_NO_TEXT")
            return out.tobytes(), kept_pages, skipped_pages


def _extract_local_page_index(layout: dict) -> int:
    """从 DocMind 版面块中安全提取 0 基本地页码，兼容整数、数字字符串及单元素列表格式。"""
    raw = layout.get("pageNum")
    if isinstance(raw, (list, tuple)):
        raw = raw[0] if raw else 0
    try:
        return int(raw or 0)
    except (TypeError, ValueError):
        return 0


def _build_batch_sub_pdf(raw: bytes, batch_pages: list[int]) -> bytes:
    """从原始 PDF 中按给定的原书物理页码列表抽出单批子 PDF，用于分批送审 DocMind。"""
    with pymupdf.open(stream=raw, filetype="pdf") as src:
        with pymupdf.open() as out:
            for orig_page in batch_pages:
                out.insert_pdf(src, from_page=orig_page - 1, to_page=orig_page - 1)
            return out.tobytes()


def _is_blank_pdf_page(page: pymupdf.Page) -> bool:
    """判断页面是否既无实质文本（忽略孤立页码），也无嵌入图和有效矢量绘图。"""
    text = (page.get_text("text") or "").replace("\x00", "").strip()
    if text and not _PAGE_NUMBER_ONLY_RE.fullmatch(text):
        return False
    if page.get_images():
        return False
    primitive_count = sum(max(1, len(d.get("items") or [])) for d in page.get_drawings())
    return primitive_count < 4


def _build_docmind_client() -> DocmindClient:
    """依据环境变量构造阿里云 DocMind 客户端，缺少凭据时返回明确配置异常。"""
    ak = settings.aliyun_access_key_id.strip()
    sk = settings.aliyun_access_key_secret.strip()
    if not ak or not sk:
        raise PdfParseError("DOCMIND_CONFIGURATION")
    cfg = open_api_models.Config(
        access_key_id=ak,
        access_key_secret=sk,
        endpoint=(settings.docmind_endpoint or "docmind-api.cn-hangzhou.aliyuncs.com").strip(),
    )
    return DocmindClient(cfg)


def _docmind_cache_path(seed_bytes: bytes, batch_pages: list[int] | None = None) -> Path:
    """计算单批 DocMind 结果的确定性缓存路径（以原件与页码为键），避免 PyMuPDF 每次重建子 PDF 生成随机 ID 导致缓存失效。"""
    hasher = hashlib.sha256()
    hasher.update(seed_bytes)
    if batch_pages:
        hasher.update(b"|")
        hasher.update(",".join(str(p) for p in batch_pages).encode("ascii"))
    digest = hasher.hexdigest()
    enh = "vlm" if settings.docmind_llm_enhancement else "base"
    return settings.parsed_dir / "docmind-cache" / f"{digest}-{enh}.json"


def _load_cached_layouts(cache_path: Path) -> list[dict] | None:
    """读取本机已缓存的 DocMind layouts 结果，损坏时安全忽略并重拉。"""
    if not cache_path.is_file():
        return None
    try:
        payload = json.loads(cache_path.read_text(encoding="utf-8"))
        return payload if isinstance(payload, list) else None
    except (OSError, ValueError):
        return None


def _save_cached_layouts(cache_path: Path, layouts: list[dict]) -> None:
    """将单批 DocMind layouts 持久化至本地缓存目录。"""
    try:
        cache_path.parent.mkdir(parents=True, exist_ok=True)
        cache_path.write_text(json.dumps(layouts, ensure_ascii=False), encoding="utf-8")
    except OSError:
        logger.warning("DocMind 批次缓存写入失败，跳过缓存持久化")


def _call_docmind_batch(
    batch_bytes: bytes,
    ext: str,
    deadline_monotonic: float | None = None,
    cache_seed: bytes | None = None,
    batch_pages: list[int] | None = None,
) -> list[dict]:
    """调用阿里云 DocMind 异步解析三步接口并分页拉取完整 layouts 列表。"""
    cache_path = _docmind_cache_path(cache_seed if cache_seed is not None else batch_bytes, batch_pages)
    cached = _load_cached_layouts(cache_path)
    if cached is not None:
        logger.info("DocMind 批次命中本地缓存（%s），跳过云端调用", cache_path.name)
        return cached

    client = _build_docmind_client()
    clean_ext = ext.lstrip(".").lower() or "pdf"
    req = docmind_models.SubmitDocParserJobAdvanceRequest(
        file_name=f"batch.{clean_ext}",
        file_name_extension=clean_ext,
        file_url_object=io.BytesIO(batch_bytes),
        output_html_table=False,
        formula_enhancement=True,
        llm_enhancement=bool(settings.docmind_llm_enhancement),
        enhancement_mode="VLM" if settings.docmind_llm_enhancement else None,
        need_header_footer=False,
    )
    try:
        submit_resp = client.submit_doc_parser_job_advance(req, RuntimeOptions())
        task_id = getattr(getattr(getattr(submit_resp, "body", None), "data", None), "id", None)
    except PdfParseError:
        raise
    except Exception as exc:
        logger.warning("DocMind 提交任务异常（%s, code=%s）", type(exc).__name__, getattr(exc, "code", None))
        raise PdfParseError("DOCMIND_UNAVAILABLE") from exc

    if not task_id:
        raise PdfParseError("DOCMIND_FAILED")

    poll_interval = max(0.5, float(settings.docmind_poll_interval_seconds))
    timeout_sec = max(30, int(settings.docmind_timeout_seconds))
    end_mono = time.monotonic() + timeout_sec
    if deadline_monotonic is not None:
        end_mono = min(end_mono, deadline_monotonic)

    while True:
        if time.monotonic() >= end_mono:
            raise PdfParseError("DOCMIND_UNAVAILABLE")
        try:
            status_resp = client.query_doc_parser_status(
                docmind_models.QueryDocParserStatusRequest(id=task_id)
            )
            status_str = str(
                getattr(getattr(getattr(status_resp, "body", None), "data", None), "status", "") or ""
            ).strip().lower()
        except Exception as exc:
            logger.warning("DocMind 状态查询异常（%s, code=%s）", type(exc).__name__, getattr(exc, "code", None))
            raise PdfParseError("DOCMIND_UNAVAILABLE") from exc

        if status_str == "success":
            break
        if status_str in ("fail", "failed", "error"):
            raise PdfParseError("DOCMIND_FAILED")
        time.sleep(poll_interval)

    layouts: list[dict] = []
    layout_num = 0
    step_size = 1000
    while True:
        if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
            raise PdfParseError("DOCMIND_UNAVAILABLE")
        try:
            res_resp = client.get_doc_parser_result(
                docmind_models.GetDocParserResultRequest(
                    id=task_id,
                    layout_num=layout_num,
                    layout_step_size=step_size,
                )
            )
            data = getattr(getattr(res_resp, "body", None), "data", None) or {}
        except Exception as exc:
            logger.warning("DocMind 拉取解析结果异常（%s, code=%s）", type(exc).__name__, getattr(exc, "code", None))
            raise PdfParseError("DOCMIND_UNAVAILABLE") from exc

        batch_layouts = data.get("layouts") if isinstance(data, dict) else None
        if not batch_layouts:
            break
        layouts.extend(item for item in batch_layouts if isinstance(item, dict))
        if len(batch_layouts) < step_size:
            break
        layout_num += len(batch_layouts)

    _save_cached_layouts(cache_path, layouts)
    return layouts


def _detect_image_mime(content: bytes) -> str | None:
    """通过文件魔数校验图片格式，返回合法 MIME 类型，非法格式返回 None。"""
    if len(content) >= 8 and content.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if len(content) >= 3 and content.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if len(content) >= 12 and content[:4] == b"RIFF" and content[8:12] == b"WEBP":
        return "image/webp"
    return None


def _is_vlm_rejected_noise_note(note: str | None) -> bool:
    """识别 VLM 显式拒绝标记或典型二维码拒答话术，用于第二道噪音图彻底剔除。"""
    return bool(note and _VLM_QR_NOTE_RE.search(note))


def _is_meaningful_docmind_image(img_bytes: bytes, caption: str | None) -> bool:
    """双层过滤极小图标、装饰横线、版权扫码说明及带彩色外框的微课二维码，保留教学原理图。"""
    if not img_bytes or len(img_bytes) > 4 * 1024 * 1024:
        return False
    if caption and _QR_KEYWORD_RE.search(caption):
        return False
    try:
        pix = pymupdf.Pixmap(img_bytes)
        width, height = int(pix.width), int(pix.height)
    except (pymupdf.FileDataError, RuntimeError, ValueError):
        return False
    if width < 80 or height < 60:
        return False
    ratio = width / max(1, height)
    if ratio > 10.0 or ratio < 0.1:
        return False

    # 无编号图题的小尺寸近似方图（含带蓝色边框/文字标签的微课二维码）检测整图及中心 60% 区域高对比跳变特征
    has_fig_caption = bool(caption and _FIG_CAPTION_RE.search(caption))
    if not has_fig_caption and 0.72 <= ratio <= 1.38 and max(width, height) <= 440:
        try:
            gray = pymupdf.Pixmap(pymupdf.csGRAY, pix) if pix.colorspace != pymupdf.csGRAY else pix
            samples = gray.samples
            if samples:
                if 0.82 <= ratio <= 1.22 and max(width, height) <= 320:
                    total = len(samples)
                    step = max(1, total // 4096)
                    sampled = samples[::step]
                    extreme = sum(1 for val in sampled if val < 42 or val > 213)
                    if extreme / len(sampled) > 0.86:
                        return False

                # 截取中心 60% 区域，避开教材蓝色边框与下方文字提示，仅检验核心码阵黑白高频跳变
                x0, x1 = int(width * 0.2), max(int(width * 0.2) + 1, int(width * 0.8))
                y0, y1 = int(height * 0.2), max(int(height * 0.2) + 1, int(height * 0.8))
                center_vals: list[int] = []
                transitions = 0
                pairs = 0
                stride_y = max(1, (y1 - y0) // 48)
                stride_x = max(1, (x1 - x0) // 48)
                for row in range(y0, y1, stride_y):
                    row_offset = row * width
                    prev_bw: int | None = None
                    for col in range(x0, x1, stride_x):
                        v = samples[row_offset + col]
                        center_vals.append(v)
                        cur_bw = 1 if v < 110 else (0 if v > 155 else -1)
                        if cur_bw != -1 and prev_bw != -1:
                            pairs += 1
                            if cur_bw != prev_bw:
                                transitions += 1
                        if cur_bw != -1:
                            prev_bw = cur_bw
                if center_vals:
                    extreme_ratio = sum(1 for v in center_vals if v < 50 or v > 205) / len(center_vals)
                    edge_ratio = (transitions / pairs) if pairs else 0.0
                    if extreme_ratio > 0.78 and edge_ratio > 0.14:
                        return False
        except (RuntimeError, ValueError):
            pass
    return True


def _is_public_ip(raw_ip: str) -> bool:
    """校验解析出的目标 IP 是否为公网可路由地址，阻止回环、内网及保留网段访问。"""
    try:
        ip = ipaddress.ip_address(raw_ip.split("%", 1)[0])
    except ValueError:
        return False
    return bool(
        ip.is_global
        and not ip.is_private
        and not ip.is_loopback
        and not ip.is_link_local
        and not ip.is_multicast
        and not ip.is_reserved
        and not ip.is_unspecified
    )


def _is_allowed_image_host(host: str) -> bool:
    """校验主机名非裸 IP 且命中配置的阿里云受信域名后缀白名单。"""
    clean_host = (host or "").strip().rstrip(".").lower()
    if not clean_host:
        return False
    try:
        ipaddress.ip_address(clean_host)
        return False
    except ValueError:
        pass
    allowed_suffixes = [
        item.strip().lstrip(".").lower()
        for item in settings.docmind_allowed_image_host_suffixes.split(",")
        if item.strip()
    ]
    return bool(allowed_suffixes and any(clean_host == suffix or clean_host.endswith(f".{suffix}") for suffix in allowed_suffixes))


def _validate_and_resolve_image_url(url: str) -> tuple[str, list[str]] | None:
    """单次校验 DocMind 图片 URL 并固定其公网解析 IP，防止校验与建连之间的 DNS 重绑定。"""
    parts = urlsplit((url or "").strip())
    if parts.scheme.lower() != "https" or not parts.hostname:
        return None
    host = parts.hostname.rstrip(".").lower()
    if not _is_allowed_image_host(host):
        return None

    try:
        port = parts.port or 443
        addr_infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    except (OSError, ValueError):
        return None
    if not addr_infos:
        return None

    pinned_ips: list[str] = []
    for info in addr_infos:
        if not info[4]:
            continue
        raw_ip = str(info[4][0]).split("%", 1)[0]
        if not _is_public_ip(raw_ip):
            return None
        if raw_ip not in pinned_ips:
            pinned_ips.append(raw_ip)
    return (host, pinned_ips) if pinned_ips else None


def _is_allowed_image_url(url: str) -> bool:
    """校验 DocMind 图片下载 URL：强制 HTTPS、匹配受信域名后缀白名单且仅解析为公网 IP。"""
    return _validate_and_resolve_image_url(url) is not None


class _SafePublicNetworkBackend(httpcore.SyncBackend):
    """在 TCP 建连阶段强制绑定已核验通过的目标域名与公网 IP，阻断二次 DNS 解析与私网回环访问。"""

    def __init__(self, expected_host: str, pinned_ips: list[str]):
        """保存校验通过的目标域名与固定公网 IP 列表。"""
        self._expected_host = expected_host
        self._pinned_ips = list(pinned_ips)

    def connect_tcp(
        self,
        host: str,
        port: int,
        timeout: float | None = None,
        local_address: str | None = None,
        socket_options=None,
    ):
        """仅允许向预先核验通过的同域名与固定公网 IP 发起 TCP 连接。"""
        normalized = (host or "").strip().rstrip(".").lower()
        if normalized != self._expected_host or not _is_allowed_image_host(normalized):
            raise httpcore.ConnectError("Untrusted outbound host blocked")
        candidates = [ip for ip in self._pinned_ips if _is_public_ip(ip)]
        if not candidates:
            raise httpcore.ConnectError("No pinned public IP available")
        last_exc: Exception | None = None
        for ip in candidates:
            try:
                return super().connect_tcp(
                    host=ip,
                    port=port,
                    timeout=timeout,
                    local_address=local_address,
                    socket_options=socket_options,
                )
            except httpcore.ConnectError as exc:
                last_exc = exc
        raise last_exc or httpcore.ConnectError("Failed to connect pinned public IP")


class _SafeDocMindTransport(httpx.HTTPTransport):
    """为 DocMind 图片下载构造受控传输层，将连接后端锁定到单次 DNS 核验结果。"""

    def __init__(self, expected_host: str, pinned_ips: list[str]):
        """初始化禁用环境代理与重试的传输层并注入受控网络后端。"""
        super().__init__(verify=True, trust_env=False, retries=0)
        if not hasattr(self._pool, "_network_backend"):
            raise RuntimeError("httpcore ConnectionPool missing _network_backend")
        self._pool._network_backend = _SafePublicNetworkBackend(expected_host, pinned_ips)


def _download_image_bytes(url: str) -> bytes | None:
    """在有效期内按受信域名、连接级公网 IP 绑定、禁重定向和流式上限校验拉取 DocMind 返回的 OSS 临时图片。"""
    clean_url = (url or "").strip()
    resolved = _validate_and_resolve_image_url(clean_url)
    if resolved is None:
        return None
    expected_host, pinned_ips = resolved
    max_bytes = max(1024, int(settings.docmind_max_image_bytes))
    buf = bytearray()
    try:
        transport = _SafeDocMindTransport(expected_host, pinned_ips)
        with httpx.Client(timeout=20.0, follow_redirects=False, trust_env=False, transport=transport) as client:
            with client.stream("GET", clean_url) as resp:
                if resp.status_code != 200:
                    return None
                raw_len = resp.headers.get("content-length")
                if raw_len:
                    try:
                        if int(raw_len) > max_bytes:
                            return None
                    except ValueError:
                        return None
                for chunk in resp.iter_bytes(chunk_size=65536):
                    if not chunk:
                        continue
                    buf.extend(chunk)
                    if len(buf) > max_bytes:
                        return None
    except Exception:
        return None
    data = bytes(buf)
    if not data or _detect_image_mime(data) is None:
        return None
    return data


def _generate_embedded_figure_note(figure: DocMindFigure, allow_external_image: bool) -> str:
    """在图片外发授权允许时为内嵌插图生成 2~4 句结合上下文的中文图注。"""
    if not allow_external_image:
        return f"> **待核对图示**：未开启第三方图片处理授权，已在第 {figure.pdf_page} 页保留原图锚点，请人工补充说明。"

    endpoint = _chat_endpoint()
    if endpoint is None:
        return f"> **待核对图示**：未配置百炼视觉端点，已在第 {figure.pdf_page} 页保留原图锚点供手工核对。"

    b64 = base64.b64encode(figure.image_bytes).decode("ascii")
    prompt = (
        "你是计算机专业教材整理助手。如果该图片仅为二维码、扫一扫微课/视频入口、公众号或无实质教学内容的装饰图标，"
        "请只输出固定标记 [INVALID_QR_OR_DECORATION]，不要输出任何其他内容。"
        "否则请结合图片与同页前后正文，用 2～4 句准确简洁的中文解释该教学图示展示的核心结构、"
        "关键节点/指针方向、坐标变化或算法流程。禁止编造图中不存在的内容，也不要输出多余标题。\n"
        f"图题：{figure.caption_text or '无'}\n"
        f"邻近正文：{figure.context_text or '无'}"
    )
    payload = {
        "model": settings.dashscope_vlm_model,
        "enable_thinking": False,
        "temperature": 0.1,
        "messages": [{
            "role": "user",
            "content": [
                {"type": "text", "text": prompt},
                {"type": "image_url", "image_url": {"url": f"data:{figure.mime_type};base64,{b64}"}},
            ],
        }],
    }
    headers = {"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"}
    try:
        with httpx.Client(headers=headers, timeout=30.0, follow_redirects=False) as client:
            for attempt in range(3):
                try:
                    resp = client.post(endpoint, json=payload)
                    if (resp.status_code == 429 or resp.status_code >= 500) and attempt < 2:
                        time.sleep(1.5 * (attempt + 1))
                        continue
                    resp.raise_for_status()
                    raw = resp.json()["choices"][0]["message"]["content"]
                    if isinstance(raw, list):
                        raw = "".join(p.get("text", "") for p in raw if isinstance(p, dict))
                    note = " ".join(str(raw).strip().split())
                    if note:
                        return f"> **图示解析**：{note[:600]}"
                    break
                except (httpx.TimeoutException, httpx.TransportError):
                    if attempt >= 2:
                        raise
                    time.sleep(1.5 * (attempt + 1))
    except Exception as exc:
        logger.warning("DocMind 插图 %s 生成上下文图注失败（%s）", figure.asset_key, type(exc).__name__)
    return f"> **待核对图示**：自动生成图示解析暂时失败，已在第 {figure.pdf_page} 页保留原图供对照补充。"


def _collect_neighbor_context(layouts: list[dict], index: int, target_page: int) -> str:
    """提取指定版面块同页前后紧邻正文，作为约束 VLM 图注的上下文。"""
    snippets: list[str] = []
    for offset in (-2, -1, 1, 2):
        pos = index + offset
        if not 0 <= pos < len(layouts):
            continue
        item = layouts[pos]
        if _extract_local_page_index(item) != target_page:
            continue
        ltype = str(item.get("type") or "").strip().lower()
        if ltype in _HEADER_FOOTER_TYPES or ltype in _IMAGE_TYPES:
            continue
        txt = " ".join(str(item.get("markdownContent") or item.get("text") or "").split())
        if txt:
            snippets.append(txt[:260])
    return "\n".join(snippets)[:520]


def _assemble_markdown_from_layouts(
    layouts_with_pages: list[tuple[dict, int]],
    allow_external_image: bool,
    deadline_monotonic: float | None = None,
) -> tuple[str, list[dict]]:
    """清洗 DocMind 版面流、过滤噪音并下载有效图片，组装为带页码锚点的图文标准 Markdown。"""
    all_layouts = [item for item, _ in layouts_with_pages]
    per_page_seq: dict[int, int] = {}
    figures: list[DocMindFigure] = []
    tokens: list[tuple[str, int, str]] = []  # ("md" | "fig", page, content_or_asset_key)

    # 先收集本批全部待拉取的唯一 OSS 图片 URL 并并发下载，再严格按版面序组装图文流
    pending_blocks: list[tuple[int, int, str, list[tuple[str, str]]]] = []
    unique_urls: list[str] = []
    seen_urls: set[str] = set()

    for idx, (layout, orig_page) in enumerate(layouts_with_pages):
        ltype = str(layout.get("type") or "").strip().lower()
        if ltype in _HEADER_FOOTER_TYPES:
            continue
        md_content = str(layout.get("markdownContent") or layout.get("text") or "").strip()
        if not md_content:
            continue

        local_page = _extract_local_page_index(layout)
        img_matches = list(_MD_IMAGE_RE.finditer(md_content))
        direct_url = str(layout.get("imageUrl") or layout.get("url") or "").strip()
        is_image_block = ltype in _IMAGE_TYPES or bool(img_matches)

        if is_image_block:
            urls_with_alts: list[tuple[str, str]] = [(m.group(1).strip(), m.group(2).strip()) for m in img_matches]
            if not urls_with_alts and direct_url.startswith(("http://", "https://")):
                urls_with_alts.append((str(layout.get("text") or "").strip(), direct_url))
            cleaned_non_img = _MD_IMAGE_RE.sub("", md_content).strip()
            if cleaned_non_img and ltype not in _IMAGE_TYPES:
                tokens.append(("md", orig_page, cleaned_non_img))
            context_txt = _collect_neighbor_context(all_layouts, idx, local_page)
            pending_blocks.append((len(tokens), orig_page, context_txt, urls_with_alts))
            for _, u in urls_with_alts:
                if u and u not in seen_urls:
                    seen_urls.add(u)
                    unique_urls.append(u)
            continue

        tokens.append(("md", orig_page, md_content))

    downloaded_by_url: dict[str, bytes | None] = {}
    if unique_urls:
        def _download_task(target_url: str) -> tuple[str, bytes | None]:
            """受截止时间保护地下载单张 DocMind OSS 图片。"""
            if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                raise TimeoutError("CONVERT_MD_DEADLINE_EXCEEDED")
            return target_url, _download_image_bytes(target_url)

        with ThreadPoolExecutor(max_workers=min(10, len(unique_urls))) as dl_pool:
            for target_url, content in dl_pool.map(_download_task, unique_urls):
                downloaded_by_url[target_url] = content

    token_inserts: list[tuple[int, tuple[str, int, str]]] = []
    for insert_pos, orig_page, context_txt, urls_with_alts in pending_blocks:
        for alt_text, url in urls_with_alts:
            img_bytes = downloaded_by_url.get(url)
            if img_bytes is None or not _is_meaningful_docmind_image(img_bytes, alt_text or context_txt):
                continue
            mime = _detect_image_mime(img_bytes) or "image/png"
            seq = per_page_seq.get(orig_page, 0) + 1
            per_page_seq[orig_page] = seq
            asset_key = f"p{orig_page}-dm-{seq}"
            caption = (alt_text or f"第 {orig_page} 页示意图")[:240]
            figures.append(DocMindFigure(
                asset_key=asset_key,
                pdf_page=orig_page,
                caption_text=caption,
                image_bytes=img_bytes,
                mime_type=mime,
                context_text=context_txt,
            ))
            token_inserts.append((insert_pos, ("fig", orig_page, asset_key)))

    for offset, (insert_pos, tok) in enumerate(token_inserts):
        tokens.insert(insert_pos + offset, tok)

    notes_by_key: dict[str, str] = {}
    if figures:
        if allow_external_image and len(figures) > 1:
            def _caption_task(fig: DocMindFigure) -> tuple[str, str]:
                """在截止时间内并发起草单张 DocMind 插图的中文上下文说明。"""
                if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                    raise TimeoutError("CONVERT_MD_DEADLINE_EXCEEDED")
                return fig.asset_key, _generate_embedded_figure_note(fig, True)

            with ThreadPoolExecutor(max_workers=min(8, len(figures))) as pool:
                for k, note in pool.map(_caption_task, figures):
                    notes_by_key[k] = note
        else:
            for fig in figures:
                if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                    raise TimeoutError("CONVERT_MD_DEADLINE_EXCEEDED")
                notes_by_key[fig.asset_key] = _generate_embedded_figure_note(fig, allow_external_image)

    rejected_keys = {k for k, note in notes_by_key.items() if _is_vlm_rejected_noise_note(note)}
    if rejected_keys:
        figures = [fig for fig in figures if fig.asset_key not in rejected_keys]
        tokens = [(k, p, payload) for k, p, payload in tokens if not (k == "fig" and payload in rejected_keys)]

    fig_map = {fig.asset_key: fig for fig in figures}
    lines: list[str] = []
    last_page: int | None = None
    for kind, orig_page, payload in tokens:
        if orig_page != last_page:
            lines.append(f"<!-- page: {orig_page} -->")
            last_page = orig_page
        if kind == "md":
            lines.append(payload)
        else:
            fig = fig_map[payload]
            alt = (fig.caption_text or f"第 {orig_page} 页示意图").replace("[", "(").replace("]", ")")
            note = notes_by_key.get(payload, "")
            block = f"![{alt}](asset://{payload})" + (f"\n{note}" if note else "")
            lines.append(block)

    markdown_text = "\n\n".join(part.strip() for part in lines if part.strip()).strip()
    if not markdown_text:
        raise PdfParseError("PDF_NO_TEXT")

    assets_payload = [
        {
            "assetKey": fig.asset_key,
            "assetType": "FIGURE",
            "pdfPage": fig.pdf_page,
            "bbox": None,
            "captionText": fig.caption_text,
            "extractSource": "DOCMIND",
            "mimeType": fig.mime_type,
            "imageBase64": base64.b64encode(fig.image_bytes).decode("ascii"),
        }
        for fig in figures
    ]
    return markdown_text, assets_payload


def convert_to_standard_markdown(
    raw: bytes,
    source_format: str,
    page_from: int,
    page_to: int,
    allow_external_text: bool,
    allow_external_image: bool,
    skip_blank: bool = True,
    deadline_monotonic: float | None = None,
) -> tuple[bytes, bytes | None]:
    """统一将目标资料页范围转为带 <!-- page: N --> 锚点与本地 asset:// 的标准 Markdown 稿。"""
    fmt = (source_format or "PDF").upper()
    if fmt in ("MD", "TXT"):
        try:
            text = raw.decode("utf-8").replace("\x00", "").replace("\r\n", "\n").replace("\r", "\n").strip()
        except UnicodeDecodeError as exc:
            raise PdfParseError("DOCUMENT_INVALID") from exc
        if not text:
            raise PdfParseError("PDF_NO_TEXT")
        normalized = text if "<!-- page:" in text else f"<!-- page: 1 -->\n\n{text}"
        return normalized.encode("utf-8"), None

    if not allow_external_text:
        raise PdfParseError("EXTERNAL_TEXT_NOT_ALLOWED")

    layouts_with_pages: list[tuple[dict, int]] = []
    if fmt == "PDF":
        _, kept_pages, _ = slice_pdf_pages_skip_blank(raw, page_from, page_to, skip_blank=skip_blank)
        batches = split_page_batches(kept_pages, settings.docmind_batch_pages)
        for batch in batches:
            if deadline_monotonic is not None and time.monotonic() >= deadline_monotonic:
                raise PdfParseError("DOCMIND_UNAVAILABLE")
            sub_pdf = _build_batch_sub_pdf(raw, batch)
            batch_layouts = _call_docmind_batch(
                sub_pdf,
                "pdf",
                deadline_monotonic=deadline_monotonic,
                cache_seed=raw,
                batch_pages=batch,
            )
            for item in batch_layouts:
                local_idx = _extract_local_page_index(item)
                mapped_idx = max(0, min(local_idx, len(batch) - 1))
                layouts_with_pages.append((item, batch[mapped_idx]))
    elif fmt in ("PPTX", "DOCX"):
        batch_layouts = _call_docmind_batch(raw, fmt.lower(), deadline_monotonic=deadline_monotonic)
        for item in batch_layouts:
            orig_page = _extract_local_page_index(item) + 1
            if page_from <= orig_page <= page_to:
                layouts_with_pages.append((item, orig_page))
    else:
        raise PdfParseError("DOCUMENT_INVALID")

    markdown_text, assets_payload = _assemble_markdown_from_layouts(
        layouts_with_pages,
        allow_external_image=allow_external_image,
        deadline_monotonic=deadline_monotonic,
    )
    md_bytes = markdown_text.encode("utf-8")
    assets_bytes = json.dumps(assets_payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8") if assets_payload else None
    return md_bytes, assets_bytes
