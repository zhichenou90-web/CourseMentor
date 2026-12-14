"""验证 PDF 结构感知切片、自动矢量图裁切、授权门控、目录推荐与三档自动质检。"""

import base64
import json

import pymupdf

from app.chunk_parser import evaluate_text_quality, generate_chunks_with_assets, recommend_outline


def _build_sample_pdf_with_vector_figure() -> bytes:
    """使用 PyMuPDF 构造含标题、代码和矢量链表图的自编测试 PDF。"""
    doc = pymupdf.open()
    page = doc.new_page(width=595, height=842)
    # 写入章节标题、正文与 C 代码（使用内置 cjk/helv 兼容输出）
    page.insert_text((60, 70), "2.3 Singly Linked List Insert", fontsize=14)
    page.insert_text((60, 100), "Status ListInsert(LinkList L, int i) { s->next = p->next; p->next = s; }", fontsize=11)
    # 绘制 3 个链表节点矩形和 2 条箭头连线（构成 >= 4 个矢量图元的簇）
    shape = page.new_shape()
    shape.draw_rect(pymupdf.Rect(80, 180, 160, 230))
    shape.draw_rect(pymupdf.Rect(200, 180, 280, 230))
    shape.draw_rect(pymupdf.Rect(320, 180, 400, 230))
    shape.draw_line(pymupdf.Point(160, 205), pymupdf.Point(200, 205))
    shape.draw_line(pymupdf.Point(280, 205), pymupdf.Point(320, 205))
    shape.finish(color=(0, 0, 0), width=1.5)
    shape.commit()
    page.insert_text((150, 255), "图 2.1 单链表节点指针示意图", fontsize=11)
    return doc.tobytes()


def test_vector_figure_extraction_and_unauthorized_fallback() -> None:
    """验证自动裁切矢量示意图，且未授权图片外发时不调用云端 VLM 并标黄告警。"""
    raw = _build_sample_pdf_with_vector_figure()
    outline = [{
        "chapterId": "10",
        "title": "线性表",
        "knowledgePoints": [{"knowledgePointId": "101", "title": "LinkList"}],
    }]
    chunks_bytes, assets_bytes = generate_chunks_with_assets(
        raw, 1, 1, course_outline=outline, allow_external_image=False
    )
    chunks = json.loads(chunks_bytes.decode("utf-8"))
    assert assets_bytes is not None
    assets = json.loads(assets_bytes.decode("utf-8"))
    assert len(assets) == 1
    assert assets[0]["extractSource"] == "VECTOR_CROP"
    png = base64.b64decode(assets[0]["imageBase64"])
    assert png.startswith(b"\x89PNG\r\n\x1a\n")

    figure_chunks = [c for c in chunks if c["kind"] == "FIGURE"]
    assert len(figure_chunks) == 1
    assert figure_chunks[0]["assetKey"] == assets[0]["assetKey"]
    assert figure_chunks[0]["qualityStatus"] == "WARNING"
    assert "FIGURE_CAPTION_REQUIRED" in figure_chunks[0]["qualityFlags"]

    text_chunks = [c for c in chunks if c["kind"] == "TEXT"]
    assert len(text_chunks) >= 1
    assert text_chunks[0]["recommendedChapterId"] == 10
    assert text_chunks[0]["recommendedKnowledgePointId"] == 101
    assert "CODE_BLOCK_DETECTED" in text_chunks[0]["qualityFlags"]


def test_recommend_outline_and_quality_levels() -> None:
    """验证目录自动推荐与三档质检（PASS/WARNING/ERROR）分类。"""
    outline = [{
        "chapterId": "2",
        "title": "栈和队列",
        "knowledgePoints": [{"knowledgePointId": "21", "title": "循环队列"}],
    }]
    chapter_id, point_id = recommend_outline("3.4 循环队列判满", "当 (rear + 1) % maxsize == front 时队满。", outline)
    assert chapter_id == 2
    assert point_id == 21

    status_pass, flags_pass = evaluate_text_quality("顺序表支持按位序随机访问，时间复杂度为 O(1)。", 2, 21, True)
    assert status_pass == "PASS" and flags_pass == []

    status_err, flags_err = evaluate_text_quality("乱码测试\ufffd\ufffd\ufffd", 2, 21, True)
    assert status_err == "ERROR" and "GARBLED_TEXT" in flags_err


def test_parallel_figure_drafting_preserves_order_and_100mib_limit(monkeypatch) -> None:
    """验证开启图片外发时批内多图并发起草仍严格保持页序与序号确定性，并核验 100 MiB 上限。"""
    import time
    from app import chunk_parser
    from app.figure_extractor import FigureCaptionDraft
    from app.pdf_parser import MAX_PDF_BYTES

    assert MAX_PDF_BYTES == 100 * 1024 * 1024

    doc = pymupdf.open()
    for pg in (1, 2):
        page = doc.new_page(width=595, height=842)
        page.insert_text((60, 70), f"2.{pg} Section", fontsize=14)
        page.insert_text((60, 100), "Body content for linked list test.", fontsize=11)
        shape = page.new_shape()
        shape.draw_rect(pymupdf.Rect(80, 180, 180, 240))
        shape.draw_rect(pymupdf.Rect(220, 180, 320, 240))
        shape.draw_line(pymupdf.Point(180, 210), pymupdf.Point(220, 210))
        shape.draw_line(pymupdf.Point(180, 220), pymupdf.Point(220, 220))
        shape.finish(color=(0, 0, 0), width=1.5)
        shape.commit()

    def fake_draft(figure, allow_external_image: bool):
        """模拟并发返回耗时不一的 VLM 图注结果。"""
        if figure.pdf_page == 1:
            time.sleep(0.05)
        return FigureCaptionDraft(
            title=f"图-P{figure.pdf_page}",
            content=f"自动图注 {figure.asset_key}",
            quality_status="WARNING",
            quality_flags=["AUTO_FIGURE_CAPTION"],
        )

    monkeypatch.setattr(chunk_parser, "draft_figure_caption", fake_draft)
    chunks_bytes, assets_bytes = chunk_parser.generate_chunks_with_assets(
        doc.tobytes(), 1, 2, course_outline=[], allow_external_image=True
    )
    chunks = json.loads(chunks_bytes.decode("utf-8"))
    assets = json.loads(assets_bytes.decode("utf-8"))
    assert [a["pdfPage"] for a in assets] == [1, 2]
    fig_chunks = [c for c in chunks if c["kind"] == "FIGURE"]
    assert [c["pdfPage"] for c in fig_chunks] == [1, 2]
    assert [c["title"] for c in fig_chunks] == ["图-P1", "图-P2"]
