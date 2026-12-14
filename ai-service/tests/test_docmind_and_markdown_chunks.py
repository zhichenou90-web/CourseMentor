"""验证阿里云 DocMind 转换适配、省额度裁页去空页、噪音过滤与统一标准 Markdown 切分。"""

import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import pymupdf

from app import chunk_parser, docmind_parser
from app.pdf_parser import PdfParseError


def _make_png(width: int, height: int, checkerboard: bool = False) -> bytes:
    """使用 PyMuPDF 构造指定宽高及图案的最小合法 PNG 字节流。"""
    doc = pymupdf.open()
    page = doc.new_page(width=width, height=height)
    if checkerboard:
        shape = page.new_shape()
        # 绘制高对比度黑白方块矩阵模拟二维码特征
        cell = 16
        for row in range(0, height, cell):
            for col in range(0, width, cell):
                fill = (0, 0, 0) if ((row // cell + col // cell) % 2 == 0) else (1, 1, 1)
                shape.draw_rect(pymupdf.Rect(col, row, min(width, col + cell), min(height, row + cell)))
                shape.finish(fill=fill, color=fill, width=0)
        shape.commit()
    else:
        shape = page.new_shape()
        shape.draw_rect(pymupdf.Rect(20, 20, max(30, width - 20), max(30, height - 20)))
        shape.finish(color=(0.1, 0.4, 0.4), fill=(0.9, 0.95, 0.94), width=2)
        shape.commit()
    pix = page.get_pixmap(dpi=72)
    return pix.tobytes("png")


def _make_pdf_with_blanks() -> bytes:
    """构造含封面(P1)、仅页码空白页(P2)、有效正文页(P3)与纯空白页(P4)的测试 PDF。"""
    doc = pymupdf.open()
    p1 = doc.new_page(width=595, height=842)
    p1.insert_text((72, 100), "Course Cover Page", fontsize=16)
    p2 = doc.new_page(width=595, height=842)
    p2.insert_text((280, 810), "2", fontsize=10)
    p3 = doc.new_page(width=595, height=842)
    p3.insert_text((72, 100), "3.4 Circular Queue Fundamentals", fontsize=14)
    doc.new_page(width=595, height=842)
    return doc.tobytes()


class DocMindAndMarkdownChunkTests(unittest.TestCase):
    """覆盖 DocMind 省额度预处理、缓存复用、权限拦截、图文拼装与统一 Markdown 切分。"""

    def test_slice_pdf_skips_blank_pages_and_preserves_original_page_mapping(self) -> None:
        """按范围裁剪 PDF 时应跳过纯空白页与孤立页码页，并保持原书物理页码映射。"""
        raw = _make_pdf_with_blanks()
        sub_pdf, kept, skipped = docmind_parser.slice_pdf_pages_skip_blank(raw, 2, 4, skip_blank=True)
        self.assertEqual(kept, [3])
        self.assertEqual(skipped, [2, 4])
        with pymupdf.open(stream=sub_pdf, filetype="pdf") as sub:
            self.assertEqual(sub.page_count, 1)
            self.assertIn("Circular Queue", sub[0].get_text("text"))

    def test_split_batches_40_and_cache_prevents_duplicate_sdk_calls(self) -> None:
        """45 个有效页应拆成 [40, 5] 两批，且相同批次再次解析时命中本机缓存不再调用 SDK。"""
        batches = docmind_parser.split_page_batches(list(range(1, 46)), 40)
        self.assertEqual([len(b) for b in batches], [40, 5])

        calls = {"submit": 0}

        class FakeClient:
            """模拟 DocMind SDK 客户端，计数并验证缓存生效。"""

            def submit_doc_parser_job_advance(self, req, _runtime):
                """模拟提交解析任务。"""
                calls["submit"] += 1
                return SimpleNamespace(body=SimpleNamespace(data=SimpleNamespace(id="task-1")))

            def query_doc_parser_status(self, _req):
                """模拟任务状态直接返回成功。"""
                return SimpleNamespace(body=SimpleNamespace(data=SimpleNamespace(status="success")))

            def get_doc_parser_result(self, req):
                """模拟分页返回 layouts。"""
                return SimpleNamespace(body=SimpleNamespace(data={
                    "layouts": [{"type": "text", "pageNum": 0, "markdownContent": "循环队列正文"}]
                }))

        with tempfile.TemporaryDirectory() as tmp_dir:
            with patch.object(docmind_parser.settings, "data_root_dir", tmp_dir), \
                 patch.object(docmind_parser, "_build_docmind_client", return_value=FakeClient()):
                first = docmind_parser._call_docmind_batch(b"%PDF-1.7\nbatch-a", "pdf")
                second = docmind_parser._call_docmind_batch(b"%PDF-1.7\nbatch-a", "pdf")
        self.assertEqual(calls["submit"], 1)
        self.assertEqual(first, second)

    def test_auth_and_missing_key_raise_expected_error_codes(self) -> None:
        """未授权文本外发或缺失 DocMind AccessKey 时应分别返回约定失败码。"""
        raw = _make_pdf_with_blanks()
        with self.assertRaises(PdfParseError) as deny_ctx:
            docmind_parser.convert_to_standard_markdown(
                raw, "PDF", 3, 3, allow_external_text=False, allow_external_image=False
            )
        self.assertEqual(str(deny_ctx.exception), "EXTERNAL_TEXT_NOT_ALLOWED")

        with patch.object(docmind_parser.settings, "aliyun_access_key_id", ""), \
             patch.object(docmind_parser.settings, "aliyun_access_key_secret", ""):
            with self.assertRaises(PdfParseError) as cfg_ctx:
                docmind_parser.convert_to_standard_markdown(
                    raw, "PDF", 3, 3, allow_external_text=True, allow_external_image=False
                )
            self.assertEqual(str(cfg_ctx.exception), "DOCMIND_CONFIGURATION")

    def test_docmind_cleans_headers_filters_qr_and_embeds_meaningful_figure_with_note(self) -> None:
        """DocMind 转换应丢弃页眉、保留 MD 表格、过滤小图与二维码，并将有效图与上下文图注嵌入原段落。"""
        raw = _make_pdf_with_blanks()
        small_icon = _make_png(40, 40)
        qr_img = _make_png(192, 192, checkerboard=True)
        valid_fig = _make_png(240, 160, checkerboard=False)

        fake_layouts = [
            {"type": "header", "pageNum": [0], "markdownContent": "第3章 栈和队列"},
            {"type": "title", "pageNum": [0], "markdownContent": "## 3.4 循环队列"},
            {"type": "table", "pageNum": 0, "markdownContent": "| 条件 | 表达式 |\n|---|---|\n| 队空 | front == rear |"},
            {"type": "image", "pageNum": [0], "markdownContent": "![icon](https://oss.example.com/icon.png)"},
            {"type": "image", "pageNum": 0, "markdownContent": "![图](https://oss.example.com/qr.png)"},
            {"type": "image", "pageNum": [0], "markdownContent": "![图3.14 循环队列示意图](https://oss.example.com/fig314.png)"},
        ]

        url_map = {
            "https://oss.example.com/icon.png": small_icon,
            "https://oss.example.com/qr.png": qr_img,
            "https://oss.example.com/fig314.png": valid_fig,
        }

        with patch.object(docmind_parser, "_call_docmind_batch", return_value=fake_layouts), \
             patch.object(docmind_parser, "_download_image_bytes", side_effect=lambda u: url_map.get(u)), \
             patch.object(docmind_parser, "_generate_embedded_figure_note", return_value="> **图示解析**：展示头尾指针关系。"):
            md_bytes, assets_bytes = docmind_parser.convert_to_standard_markdown(
                raw, "PDF", 2, 4, allow_external_text=True, allow_external_image=True, skip_blank=True
            )

        md_text = md_bytes.decode("utf-8")
        self.assertIn("<!-- page: 3 -->", md_text)
        self.assertNotIn("第3章 栈和队列", md_text)  # header 已被丢弃
        self.assertIn("| 条件 | 表达式 |", md_text)
        self.assertIn("![图3.14 循环队列示意图](asset://p3-dm-1)", md_text)
        self.assertIn("> **图示解析**：展示头尾指针关系。", md_text)

        self.assertIsNotNone(assets_bytes)
        assets = json.loads(assets_bytes.decode("utf-8"))
        self.assertEqual(len(assets), 1)
        self.assertEqual(assets[0]["assetKey"], "p3-dm-1")
        self.assertEqual(assets[0]["pdfPage"], 3)
        self.assertEqual(assets[0]["extractSource"], "DOCMIND")

    def test_markdown_chunker_overlaps_isolates_images_and_tracks_cross_page_ranges(self) -> None:
        """统一 Markdown 切分应保留 80 字重叠、跨页绑定主图且不将图片锚点渗入下一片，跨标题清零重叠。"""
        p1 = "循环队列利用取模实现数组空间复用，避免顺序队列出现假溢出问题。" * 16  # 512 字
        p2 = "入队时尾指针加一并对最大容量取模，出队时头指针加一并对最大容量取模。" * 14  # 476 字
        md = (
            "<!-- page: 2 -->\n"
            "# 第三章 栈和队列\n\n"
            "## 3.4 循环队列\n\n"
            f"{p1}\n\n"
            "![图3.14 循环队列](asset://p2-dm-1)\n"
            "> **图示解析**：展示循环队列队头与队尾指针位置。\n\n"
            "<!-- page: 3 -->\n"
            f"{p2}\n\n"
            "## 3.5 链队列\n\n"
            "链队列采用带头结点的单链表表示，不存在队满溢出的问题。\n"
        )
        outline = [{
            "chapterId": "3",
            "title": "栈和队列",
            "knowledgePoints": [{"knowledgePointId": "34", "title": "循环队列"}],
        }]
        chunks_bytes = chunk_parser.generate_chunks_from_markdown(md, 2, 3, course_outline=outline)
        chunks = json.loads(chunks_bytes.decode("utf-8"))

        sec34 = [c for c in chunks if "3.4 循环队列" in c["title"]]
        sec35 = [c for c in chunks if "3.5 链队列" in c["title"]]
        self.assertEqual(len(sec34), 2)
        self.assertEqual(len(sec35), 1)

        # 第一片含正文与图片锚点，绑定 p2-dm-1 且处于第 2 页
        self.assertEqual(sec34[0]["kind"], "TEXT")
        self.assertEqual(sec34[0]["assetKey"], "p2-dm-1")
        self.assertEqual(sec34[0]["pdfPage"], 2)
        self.assertEqual(sec34[0]["recommendedKnowledgePointId"], 34)

        # 第二片包含 80 字以内重叠上下文，但绝不重复携带 asset:// 图片锚点
        self.assertNotIn("asset://", sec34[1]["content"])
        self.assertIsNone(sec34[1]["assetKey"])
        self.assertEqual(sec34[1]["pdfPageTo"], 3)
        carry_head = sec34[1]["content"].split("\n\n", 1)[0]
        self.assertTrue(0 < len(carry_head) <= chunk_parser.CHUNK_OVERLAP)

        # 跨标题不重叠
        self.assertNotIn("取模", sec35[0]["content"])

        # 同页切片序号严格唯一
        origins = {(c["pdfPage"], c["ordinal"]) for c in chunks}
        self.assertEqual(len(origins), len(chunks))

    def test_deterministic_cache_key_survives_non_deterministic_sub_pdf_bytes(self) -> None:
        """同一原 PDF 与页码批次即使每次切出的子 PDF 字节不同，也应命中同一本地缓存且仅调用一次 SDK。"""
        raw = _make_pdf_with_blanks()
        sdk_calls = {"submit": 0}
        sub_call = {"n": 0}

        class FakeClient:
            """模拟 DocMind SDK 客户端。"""

            def submit_doc_parser_job_advance(self, _req, _runtime):
                """记录真实提交次数。"""
                sdk_calls["submit"] += 1
                return SimpleNamespace(body=SimpleNamespace(data=SimpleNamespace(id="task-det")))

            def query_doc_parser_status(self, _req):
                """模拟状态返回成功。"""
                return SimpleNamespace(body=SimpleNamespace(data=SimpleNamespace(status="success")))

            def get_doc_parser_result(self, _req):
                """模拟返回单条文本。"""
                return SimpleNamespace(body=SimpleNamespace(data={
                    "layouts": [{"type": "text", "pageNum": [0], "markdownContent": "确定性缓存命中测试"}]
                }))

        def fake_sub_pdf(_raw: bytes, _batch: list[int]) -> bytes:
            """模拟 PyMuPDF 每次切出含随机 ID 的不同子 PDF 字节。"""
            sub_call["n"] += 1
            return f"%PDF-1.7\nrandom-id-{sub_call['n']}".encode("ascii")

        with tempfile.TemporaryDirectory() as tmp_dir:
            with patch.object(docmind_parser.settings, "data_root_dir", tmp_dir), \
                 patch.object(docmind_parser, "_build_docmind_client", return_value=FakeClient()), \
                 patch.object(docmind_parser, "_build_batch_sub_pdf", side_effect=fake_sub_pdf):
                md1, _ = docmind_parser.convert_to_standard_markdown(
                    raw, "PDF", 3, 3, allow_external_text=True, allow_external_image=False
                )
                md2, _ = docmind_parser.convert_to_standard_markdown(
                    raw, "PDF", 3, 3, allow_external_text=True, allow_external_image=False
                )

        self.assertEqual(sdk_calls["submit"], 1)
        self.assertEqual(md1, md2)

    def test_framed_qr_filtered_locally_and_vlm_rejected_qr_dropped(self) -> None:
        """带蓝色边框的中心二维码应被本地拦截，逃过本地拦截但被 VLM 识别为二维码的图片也应彻底从图文流与资产中剔除。"""
        # 1. 构造外围带宽彩色边框、中心为高频黑白棋盘格的小方图（模拟双色教材微课二维码）
        doc = pymupdf.open()
        page = doc.new_page(width=220, height=240)
        shape = page.new_shape()
        shape.draw_rect(pymupdf.Rect(0, 0, 220, 240))
        shape.finish(fill=(0.25, 0.55, 0.85), color=(0.25, 0.55, 0.85), width=0)
        cell = 8
        for row in range(44, 176, cell):
            for col in range(44, 176, cell):
                fill = (0, 0, 0) if ((row // cell + col // cell) % 2 == 0) else (1, 1, 1)
                shape.draw_rect(pymupdf.Rect(col, row, col + cell, row + cell))
                shape.finish(fill=fill, color=fill, width=0)
        shape.commit()
        framed_qr = page.get_pixmap(dpi=72).tobytes("png")
        self.assertFalse(docmind_parser._is_meaningful_docmind_image(framed_qr, "扫一扫看微课"))
        self.assertFalse(docmind_parser._is_meaningful_docmind_image(framed_qr, None))

        # 2. 构造普通测试图假装通过本地过滤，但在 VLM 阶段返回二维码自拒标记与典型句式
        raw = _make_pdf_with_blanks()
        soft_fig = _make_png(240, 160, checkerboard=False)
        fake_layouts = [
            {"type": "text", "pageNum": [0], "markdownContent": "哈夫曼树算法步骤如下。"},
            {"type": "image", "pageNum": [0], "markdownContent": "![图1](https://oss.example.com/vlm_qr.png)"},
            {"type": "image", "pageNum": [0], "markdownContent": "![图5.12 哈夫曼树](https://oss.example.com/real_fig.png)"},
        ]
        url_map = {
            "https://oss.example.com/vlm_qr.png": soft_fig,
            "https://oss.example.com/real_fig.png": soft_fig,
        }

        def fake_note(fig: docmind_parser.DocMindFigure, _allow: bool) -> str:
            if "p3-dm-1" == fig.asset_key:
                return "[INVALID_QR_OR_DECORATION]"
            return "> **图示解析**：展示哈夫曼树构造过程。"

        with patch.object(docmind_parser, "_call_docmind_batch", return_value=fake_layouts), \
             patch.object(docmind_parser, "_download_image_bytes", side_effect=lambda u: url_map.get(u)), \
             patch.object(docmind_parser, "_generate_embedded_figure_note", side_effect=fake_note):
            md_bytes, assets_bytes = docmind_parser.convert_to_standard_markdown(
                raw, "PDF", 3, 3, allow_external_text=True, allow_external_image=True, skip_blank=True
            )

        md_text = md_bytes.decode("utf-8")
        self.assertNotIn("p3-dm-1", md_text)
        self.assertNotIn("[INVALID_QR_OR_DECORATION]", md_text)
        self.assertIn("p3-dm-2", md_text)
        assets = json.loads(assets_bytes.decode("utf-8"))
        self.assertEqual([a["assetKey"] for a in assets], ["p3-dm-2"])

    def test_dispatch_model_persists_skip_blank_pages_flag(self) -> None:
        """Dispatch 模型默认开启跳空页，且支持显式透传 skipBlankPages=False。"""
        from datetime import datetime, timezone
        from app.routers.document_jobs import Dispatch

        base = {
            "jobId": "10",
            "attemptNo": 1,
            "courseId": "1",
            "versionId": "2",
            "jobType": "CONVERT_MD",
            "expectedRevision": 1,
            "leaseExpiresAt": datetime.now(timezone.utc),
        }
        self.assertTrue(Dispatch(**base).skipBlankPages)
        self.assertFalse(Dispatch(**(base | {"skipBlankPages": False})).skipBlankPages)

    def test_download_image_bytes_enforces_whitelist_no_redirect_and_stream_limit(self) -> None:
        """DocMind 图片下载应拦截非白名单域名、HTTP、私网 IP、重定向及超限流式响应，仅放行合法 OSS 图片。"""
        import httpx

        valid_png = _make_png(120, 90)

        def fake_getaddrinfo(host: str, *_args, **_kwargs):
            """为白名单域名返回公网测试 IP，为私网测试域名返回内网/回环 IP。"""
            if host == "evil.aliyuncs.com":
                return [(2, 1, 6, "", ("127.0.0.1", 443))]
            if host == "private.aliyuncs.com":
                return [(2, 1, 6, "", ("10.0.0.8", 443))]
            return [(2, 1, 6, "", ("47.96.1.10", 443))]

        # 1. 非法协议 / 非白名单域名 / 裸 IP / 解析到内网 IP 均被直接拦截（不发起网络请求）
        with patch.object(docmind_parser.socket, "getaddrinfo", side_effect=fake_getaddrinfo):
            self.assertIsNone(docmind_parser._download_image_bytes("http://docmind.oss-cn-hangzhou.aliyuncs.com/a.png"))
            self.assertIsNone(docmind_parser._download_image_bytes("https://attacker.example.com/a.png"))
            self.assertIsNone(docmind_parser._download_image_bytes("https://127.0.0.1/a.png"))
            self.assertIsNone(docmind_parser._download_image_bytes("https://evil.aliyuncs.com/a.png"))
            self.assertIsNone(docmind_parser._download_image_bytes("https://private.aliyuncs.com/a.png"))

        # 2. 模拟重定向 302、超限流式响应与合法 200 图片响应
        redirect_seen = {"follow_redirects": None}

        def build_mock_client(status_code: int, body_chunks: list[bytes], headers: dict | None = None):
            """构造拦截 httpx.Client 并返回模拟流式响应的工厂函数。"""

            def _factory(*_args, **kwargs):
                redirect_seen["follow_redirects"] = kwargs.get("follow_redirects")

                class FakeStreamResp:
                    """模拟 httpx 流式响应上下文。"""

                    def __init__(self):
                        self.status_code = status_code
                        self.headers = headers or {}

                    def __enter__(self):
                        return self

                    def __exit__(self, *_exc):
                        return False

                    def iter_bytes(self, chunk_size: int = 65536):
                        """按给定分块序列产出模拟字节流。"""
                        _ = chunk_size
                        for item in body_chunks:
                            yield item

                class FakeHttpClient:
                    """模拟禁用重定向的 httpx 客户端。"""

                    def __enter__(self):
                        return self

                    def __exit__(self, *_exc):
                        return False

                    def stream(self, _method: str, _url: str):
                        """返回预置模拟流响应。"""
                        return FakeStreamResp()

                return FakeHttpClient()

            return _factory

        safe_url = "https://docmind-bucket.oss-cn-hangzhou.aliyuncs.com/fig1.png"
        with patch.object(docmind_parser.socket, "getaddrinfo", side_effect=fake_getaddrinfo):
            # 302 重定向必须被拒且显式关闭 follow_redirects
            with patch.object(httpx, "Client", side_effect=build_mock_client(302, [valid_png], {"location": "http://127.0.0.1"})):
                self.assertIsNone(docmind_parser._download_image_bytes(safe_url))
                self.assertFalse(redirect_seen["follow_redirects"])

            # 超过上限（模拟分块流超过设定阈值）立即截断返回 None
            with patch.object(docmind_parser.settings, "docmind_max_image_bytes", 1024), \
                 patch.object(httpx, "Client", side_effect=build_mock_client(200, [b"\x89PNG" + b"a" * 700, b"b" * 700])):
                self.assertIsNone(docmind_parser._download_image_bytes(safe_url))

            # 合法白名单 HTTPS 图片正常返回
            with patch.object(httpx, "Client", side_effect=build_mock_client(200, [valid_png[:64], valid_png[64:]])):
                downloaded = docmind_parser._download_image_bytes(safe_url)
                self.assertEqual(downloaded, valid_png)

    def test_docmind_transport_pins_resolved_public_ip_and_blocks_rebind(self) -> None:
        """即使校验后 DNS 被篡改为私网地址，实际建连也必须固定使用已验证的公网 IP 并拒绝不可信目标。"""
        import httpcore

        host = "docmind-bucket.oss-cn-hangzhou.aliyuncs.com"
        dns_results = [[(2, 1, 6, "", ("47.96.1.10", 443))]]
        with patch.object(docmind_parser.socket, "getaddrinfo", side_effect=lambda *_a, **_kw: dns_results[0]):
            resolved = docmind_parser._validate_and_resolve_image_url(f"https://{host}/fig1.png")
        self.assertEqual(resolved, (host, ["47.96.1.10"]))

        transport = docmind_parser._SafeDocMindTransport(host, resolved[1])
        backend = transport._pool._network_backend
        connected_targets: list[tuple[str, int]] = []

        def fake_super_connect(self_inner, host: str, port: int, **_kwargs):
            """记录实际传给底层 TCP 连接的主机参数并返回哨兵对象。"""
            connected_targets.append((host, port))
            return object()

        # 模拟校验完成后 DNS 重绑定为 127.0.0.1；建连仍固定连接此前校验通过的 47.96.1.10
        dns_results[0] = [(2, 1, 6, "", ("127.0.0.1", 443))]
        with patch.object(httpcore.SyncBackend, "connect_tcp", new=fake_super_connect):
            backend.connect_tcp(host, 443)
            self.assertEqual(connected_targets, [("47.96.1.10", 443)])

            # 非允许域名或内网 IP 后端必须直接拒绝建连
            with self.assertRaises(httpcore.ConnectError):
                backend.connect_tcp("attacker.example.com", 443)
            evil_backend = docmind_parser._SafePublicNetworkBackend(host, ["127.0.0.1"])
            with self.assertRaises(httpcore.ConnectError):
                evil_backend.connect_tcp(host, 443)


if __name__ == "__main__":
    unittest.main()
