"""验证知识库切片 80 字同小节重叠、句边界对齐、跨标题隔离及逻辑分页零重叠逻辑。"""

import json
import unittest

import pymupdf

from app import chunk_parser, document_converter


def _find_shared_overlap(prev_text: str, next_text: str) -> str:
    """查找前一片末尾与后一片开头的最大重合子串（用于验证重叠长度）。"""
    max_probe = min(len(prev_text), len(next_text))
    for size in range(max_probe, 0, -1):
        suffix = prev_text[-size:]
        if next_text.startswith(suffix):
            return suffix
    return ""


class ChunkOverlapTests(unittest.TestCase):
    """覆盖 split_long、PDF split_page 与 Markdown 切片的重叠与边界隔离规则。"""

    def test_split_long_preserves_exact_80_chars_without_punctuation(self) -> None:
        """无标点超长字符串在 overlap=80 时应严格保留 80 字符重叠。"""
        # 使用非周期递增编号片段，避免末尾与开头出现重复模式干扰重叠长度测量
        text = "".join(f"W{i:04d}" for i in range(190))  # 共 950 字符
        pieces = chunk_parser.split_long(text, limit=800, overlap=chunk_parser.CHUNK_OVERLAP)
        self.assertEqual(len(pieces), 2)
        self.assertEqual(len(pieces[0]), 800)
        overlap = _find_shared_overlap(pieces[0], pieces[1])
        self.assertEqual(len(overlap), 80)
        self.assertEqual(pieces[1], overlap + text[800:])

    def test_split_long_aligns_chinese_sentence_boundary_within_overlap(self) -> None:
        """中文多句超长文本应在不超过 80 字窗口内优先对齐到句末边界且无死循环。"""
        sentences = [f"第{i:02d}句讲解循环队列判空判满条件与尾指针取模运算细节。" for i in range(1, 45)]
        text = "".join(sentences)
        pieces = chunk_parser.split_long(text, limit=800, overlap=chunk_parser.CHUNK_OVERLAP)
        self.assertGreaterEqual(len(pieces), 2)
        overlap = _find_shared_overlap(pieces[0], pieces[1])
        self.assertTrue(0 < len(overlap) <= 80)
        # 重叠起始点对齐在句边界，因此重叠首字符应为“第”而非断字残片
        self.assertTrue(overlap.startswith("第"), f"unexpected overlap head: {overlap!r}")

    def test_split_long_zero_overlap_disables_carry(self) -> None:
        """overlap=0 时 split_long 应保持向后兼容的零重叠切分。"""
        text = "".join(f"X{i:04d}" for i in range(180))  # 共 900 字符
        pieces = chunk_parser.split_long(text, limit=800, overlap=0)
        self.assertEqual([len(p) for p in pieces], [800, 100])
        self.assertEqual(pieces[0] + pieces[1], text)
        self.assertEqual(_find_shared_overlap(pieces[0], pieces[1]), "")

    def test_pdf_split_page_overlaps_same_section_and_isolates_next_heading(self) -> None:
        """PDF 同小节多段超 800 字时第 2 片应保留上一片尾部衔接，跨越标题时严禁重叠。"""
        doc = pymupdf.open()
        page = doc.new_page(width=595, height=1200)
        y = 60
        page.insert_text((60, y), "2.1 Linear List Fundamentals", fontsize=13)
        y += 26
        # 写入第一段与第二段（合计超过 800 字符）验证缓冲刷盘携带 80 字重叠
        para1 = ("Array elements stay contiguous in memory for constant random access. " * 9).strip()
        para2 = ("Insertion shifts trailing elements rightward to keep index order intact. " * 9).strip()
        for para in (para1, para2):
            for offset in range(0, len(para), 75):
                page.insert_text((60, y), para[offset : offset + 75], fontsize=10)
                y += 14
            y += 12
        page.insert_text((60, y), "2.2 Linked Storage Structure", fontsize=13)
        y += 24
        page.insert_text((60, y), "Linked nodes connect via pointer fields instead of contiguous slots.", fontsize=10)

        with doc:
            pieces, _ = chunk_parser.split_page(doc[0], 1)

        sec1 = [(t, b) for t, b in pieces if "2.1" in t]
        sec2 = [(t, b) for t, b in pieces if "2.2" in t]
        self.assertGreaterEqual(len(sec1), 2)
        self.assertEqual(len(sec2), 1)
        first_body = sec1[0][1]
        second_body = sec1[1][1]
        carry = second_body.split("\n\n", 1)[0]
        self.assertTrue(0 < len(carry) <= chunk_parser.CHUNK_OVERLAP)
        self.assertTrue(first_body.endswith(carry))
        self.assertNotIn("keep index order intact", sec2[0][1])

    def test_markdown_chunks_overlap_within_heading_and_reset_across_headings(self) -> None:
        """Markdown 同小节超 800 字应保留 <=80 字重叠，切换标题后绝不携带上一节文本。"""
        unit = "栈遵循后进先出原则，常用于递归调用栈帧保存与表达式求值。"
        para1 = unit * 18  # 504 字
        para2 = "队列遵循先进先出原则，循环队列通过取模避免假溢出问题。" * 16  # 448 字
        md = (
            f"# 第三章 栈和队列\n\n{para1}\n\n{para2}\n\n"
            f"## 3.3 链式存储\n\n链队由头指针和尾指针共同维护，入队出队时间复杂度均为 O(1)。"
        ).encode("utf-8")

        pages_bytes, _ = document_converter.parse_document(md, "MD")
        pages = json.loads(pages_bytes.decode("utf-8"))
        chunks_bytes, _ = document_converter.generate_text_chunks(md, "MD", 1, len(pages), course_outline=[])
        chunks = json.loads(chunks_bytes.decode("utf-8"))

        sec1 = [c for c in chunks if c["title"] == "第三章 栈和队列"]
        sec2 = [c for c in chunks if c["title"] == "3.3 链式存储"]
        self.assertEqual(len(sec1), 2)
        self.assertEqual(len(sec2), 1)
        carry = sec1[1]["content"].split("\n\n", 1)[0]
        self.assertTrue(0 < len(carry) <= chunk_parser.CHUNK_OVERLAP)
        self.assertTrue(sec1[0]["content"].endswith(carry))
        self.assertNotIn("假溢出", sec2[0]["content"])

    def test_paginate_text_keeps_zero_overlap(self) -> None:
        """逻辑分页函数 paginate_text 不应引入内容重叠，确保页内纯文本连续无重复。"""
        block = "".join(f"P{i:04d}" for i in range(420))  # 共 2100 字符
        pages = document_converter.paginate_text(block, is_markdown=False)
        self.assertEqual(len(pages), 2)
        self.assertEqual(pages[0]["text"] + pages[1]["text"], block)


if __name__ == "__main__":
    unittest.main()
