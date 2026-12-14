"""验证多格式资料转码、Markdown/TXT/图片解析及文本候选切片。"""

import json
import subprocess
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import pymupdf

from app import document_converter
from app.pdf_parser import PdfParseError


def _sample_pdf_bytes(text: str = "第一章 线性表 PPT 课件内容") -> bytes:
    """生成带真实中文/ASCII 可提取文字的最小 PDF 字节。"""
    doc = pymupdf.open()
    page = doc.new_page()
    page.insert_text((72, 72), "Chapter 1 Linear List " + text, fontsize=12)
    return doc.tobytes()


class DocumentConverterTests(unittest.TestCase):
    """覆盖 Office 转码回调、未安装保护以及 Markdown/图片解析切片。"""

    def test_office_converter_missing_libreoffice_raises_unavailable(self) -> None:
        """本机未安装 LibreOffice 时应明确抛出 OFFICE_CONVERTER_UNAVAILABLE。"""
        with patch.object(document_converter, "find_libreoffice_bin", return_value=None):
            with self.assertRaises(PdfParseError) as ctx:
                document_converter.convert_office_to_pdf(b"PK\x03\x04dummy", "PPTX")
            self.assertEqual(str(ctx.exception), "OFFICE_CONVERTER_UNAVAILABLE")

    def test_office_pptx_parse_produces_pages_and_preview_pdf(self) -> None:
        """Mock soffice 成功生成 PDF 后应同时返回解析页 JSON 与预览 PDF 字节。"""
        sample_pdf = _sample_pdf_bytes()

        def fake_run(cmd, **_kwargs):
            out_idx = cmd.index("--outdir") + 1
            out_dir = Path(cmd[out_idx])
            (out_dir / "source.pdf").write_bytes(sample_pdf)
            return SimpleNamespace(returncode=0, stderr="")

        with patch.object(document_converter, "find_libreoffice_bin", return_value="soffice"), \
             patch.object(document_converter.subprocess, "run", side_effect=fake_run):
            pages_bytes, preview_pdf = document_converter.parse_document(b"PK\x03\x04pptx", "PPTX")
        self.assertIsNotNone(preview_pdf)
        self.assertTrue(preview_pdf.startswith(b"%PDF-"))
        pages = json.loads(pages_bytes.decode("utf-8"))
        self.assertEqual(len(pages), 1)
        self.assertIn("Linear List", pages[0]["text"])

    def test_office_converter_timeout_raises_convert_failed(self) -> None:
        """soffice 转码超时时应转为 OFFICE_CONVERT_FAILED。"""
        with patch.object(document_converter, "find_libreoffice_bin", return_value="soffice"), \
             patch.object(document_converter.subprocess, "run", side_effect=subprocess.TimeoutExpired(cmd="soffice", timeout=10)):
            with self.assertRaises(PdfParseError) as ctx:
                document_converter.convert_office_to_pdf(b"PK\x03\x04docx", "DOCX")
            self.assertEqual(str(ctx.exception), "OFFICE_CONVERT_FAILED")

    def test_markdown_parse_and_rechunk_preserve_headings(self) -> None:
        """Markdown 解析与切片应保留标题并推荐匹配课程目录。"""
        md = "# 栈和队列\n\n循环队列的判空条件是 front == rear。".encode("utf-8")
        pages_bytes, preview_pdf = document_converter.parse_document(md, "MD")
        self.assertIsNone(preview_pdf)
        pages = json.loads(pages_bytes.decode("utf-8"))
        self.assertEqual(len(pages), 1)
        self.assertEqual(pages[0]["pdfPage"], 1)

        outline = [{
            "chapterId": "3",
            "title": "第3章 栈和队列",
            "knowledgePoints": [{"knowledgePointId": "31", "title": "循环队列"}],
        }]
        chunks_bytes, assets_bytes = document_converter.generate_text_chunks(md, "MD", 1, 1, outline)
        self.assertIsNone(assets_bytes)
        chunks = json.loads(chunks_bytes.decode("utf-8"))
        self.assertEqual(len(chunks), 1)
        self.assertEqual(chunks[0]["title"], "栈和队列")
        self.assertEqual(chunks[0]["recommendedKnowledgePointId"], 31)

    def test_image_document_parse_returns_single_metadata_page(self) -> None:
        """图片原件应生成可读单页摘要。"""
        doc = pymupdf.open()
        page = doc.new_page(width=200, height=120)
        png_bytes = page.get_pixmap().tobytes("png")
        pages_bytes, preview_pdf = document_converter.parse_document(png_bytes, "IMAGE")
        self.assertIsNone(preview_pdf)
        pages = json.loads(pages_bytes.decode("utf-8"))
        self.assertEqual(len(pages), 1)
        self.assertIn("200", pages[0]["text"])


if __name__ == "__main__":
    unittest.main()
