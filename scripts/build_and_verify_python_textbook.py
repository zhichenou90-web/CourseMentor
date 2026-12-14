"""合并《Python 程序设计基础》分章教材并执行六项上线前自动化质量校验。"""

from __future__ import annotations

import ast
import json
import re
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
AI_SERVICE_DIR = ROOT_DIR / "ai-service"
BOOK_DIR = ROOT_DIR / "data" / "local" / "python-basics"
CHAPTERS_DIR = BOOK_DIR / "chapters"
OUTLINE_PATH = BOOK_DIR / "course-outline.json"
MERGED_PATH = BOOK_DIR / "Python程序设计基础.md"

if str(AI_SERVICE_DIR) not in sys.path:
    sys.path.insert(0, str(AI_SERVICE_DIR))

from app.chunk_parser import MAX_MARKDOWN_CHUNKS, generate_chunks_from_markdown  # noqa: E402
from app.document_converter import paginate_text  # noqa: E402
from app.pdf_parser import MAX_PAGES  # noqa: E402

MAX_TEXT_ORIGINAL_BYTES = 10 * 1024 * 1024
CODE_BLOCK_CHAR_SOFT_LIMIT = 1400
SKIP_EXEC_MARKERS = (
    "语法错误示例",
    "示例：交互式输入",
    "示例：故意触发异常",
    "示例：依赖外部模块或文件结构",
)
RAW_HTML_TAG_RE = re.compile(r"</?[a-zA-Z][a-zA-Z0-9-]*(?:\s+[^<>]*)?/?>")
HTML_COMMENT_RE = re.compile(r"<!--[\s\S]*?-->")
FENCED_CODE_RE = re.compile(r"```([A-Za-z0-9_-]*)\n([\s\S]*?)```", re.MULTILINE)


@dataclass
class VerificationReport:
    """汇总整本教材构建与六项自动化校验的核心指标与异常明细。"""

    chapter_count: int
    knowledge_point_count: int
    total_chars: int
    non_whitespace_chars: int
    merged_bytes: int
    code_block_total: int
    code_block_executed: int
    code_block_skipped: int
    logic_pages: int
    total_chunks: int
    error_chunks: int
    short_chunks: int
    chapter_kp_total: int
    chapter_kp_matched: int
    errors: list[str]
    warnings: list[str]


def _load_outline() -> dict:
    """读取课程章节与知识点大纲 JSON 文件。"""
    return json.loads(OUTLINE_PATH.read_text(encoding="utf-8"))


def _extract_toc_lines(chapter_texts: list[str]) -> list[str]:
    """从各章 Markdown 中提取一级与二级标题，生成纯 Markdown 全书目录清单。"""
    toc: list[str] = ["## 全书目录导航", ""]
    for text in chapter_texts:
        chapter_line = ""
        sections: list[str] = []
        for raw_line in text.splitlines():
            stripped = raw_line.strip()
            if stripped.startswith("# ") and not stripped.startswith("## "):
                chapter_line = stripped[2:].strip()
            elif stripped.startswith("## "):
                sections.append(stripped[3:].strip())
        if chapter_line:
            joined = "；".join(sections) if sections else "课程说明"
            toc.append(f"- **{chapter_line}**：{joined}")
    toc.append("")
    return toc


def _merge_book(outline: dict) -> tuple[str, list[Path]]:
    """按文件名顺序合并前言与全部 12 章正文，写入完整单文件教材。"""
    chapter_files = sorted(CHAPTERS_DIR.glob("*.md"))
    if len(chapter_files) != 13:
        raise RuntimeError(f"预期存在 13 个分章文件（00~12），实际发现 {len(chapter_files)} 个")

    raw_parts = [path.read_text(encoding="utf-8").replace("\r\n", "\n").strip() for path in chapter_files]
    header = [
        f"# {outline['courseTitle']}（{outline['pythonVersion']} 完整教学版）",
        "",
        f"> 课程代码：`{outline['courseCode']}` | 适用版本：`{outline['pythonVersion']}` | "
        f"覆盖范围：{len(outline['chapters'])} 章 · "
        f"{sum(len(ch['knowledgePoints']) for ch in outline['chapters'])} 个核心知识点",
        "",
    ]
    toc_lines = _extract_toc_lines(raw_parts[1:])
    merged = "\n".join(header + toc_lines + ["---", ""] + ["\n\n---\n\n".join(raw_parts)]) + "\n"
    MERGED_PATH.write_text(merged, encoding="utf-8")
    return merged, chapter_files


def _strip_code_and_inline(markdown_text: str) -> str:
    """移除围栏代码块与行内代码反引号，以便仅检查自然语言正文区的格式合规性。"""
    no_fence = FENCED_CODE_RE.sub("\n", markdown_text)
    return re.sub(r"`[^`\n]+`", " ", no_fence)


def _check_structure_and_size(merged_text: str, outline: dict, report: VerificationReport) -> None:
    """校验一二级标题与课程大纲的一致性、文件字节上限与字数规模。"""
    if report.merged_bytes >= MAX_TEXT_ORIGINAL_BYTES:
        report.errors.append(f"合并后文件大小 {report.merged_bytes} 字节超过 10 MiB 上限")

    headings = [line.strip() for line in merged_text.splitlines() if line.strip().startswith("#")]
    h1_titles = [h[2:].strip() for h in headings if h.startswith("# ") and not h.startswith("## ")]
    h2_titles = [h[3:].strip() for h in headings if h.startswith("## ")]

    for h in h1_titles + h2_titles:
        if "`" in h:
            report.errors.append(f"标题包含反引号，可能影响目录匹配: {h}")

    for chapter in outline["chapters"]:
        ch_title = chapter["title"]
        if not any(ch_title in h for h in h1_titles):
            report.errors.append(f"缺失一级章节标题或与大纲不一致: {ch_title}")
        for kp in chapter["knowledgePoints"]:
            kp_title = kp["title"]
            if not any(kp_title in h for h in h2_titles):
                report.errors.append(f"缺失二级知识点标题或与大纲不一致: {kp_title}")


def _check_frontend_render_safety(merged_text: str, report: VerificationReport) -> None:
    """校验围栏代码块全部闭合，且正文区不含禁用原生 HTML、注释或异常裸美元符号。"""
    fence_count = sum(1 for line in merged_text.splitlines() if line.lstrip().startswith("```"))
    if fence_count % 2 != 0:
        report.errors.append(f"围栏代码块分隔符 ``` 数量为奇数 ({fence_count})，存在未闭合代码块")

    prose = _strip_code_and_inline(merged_text)
    if HTML_COMMENT_RE.search(prose):
        report.errors.append("正文包含 HTML 注释 <!-- ... -->，前端 html:false 渲染时会原样泄露")
    html_hits = RAW_HTML_TAG_RE.findall(prose)
    if html_hits:
        report.errors.append(f"正文检测到原始 HTML 标签 {html_hits[:5]}，前端渲染会被转义显示")

    # 检查同一段落内是否出现非数学公式的奇数/意外成对裸 $ 符号
    for line_no, line in enumerate(prose.splitlines(), start=1):
        stripped = line.replace(r"\$", "")
        if stripped.count("$") % 2 != 0:
            report.errors.append(f"第 {line_no} 行存在未配对的裸 $ 符号: {line[:80]}")


def _check_python_code_blocks(merged_text: str, report: VerificationReport) -> None:
    """提取全书全部 python 代码块执行 ast.parse 语法校验，并运行独立示例验证零报错。"""
    blocks = [(m.group(1).lower(), m.group(2)) for m in FENCED_CODE_RE.finditer(merged_text)]
    python_blocks = [code for lang, code in blocks if lang in ("python", "py")]
    report.code_block_total = len(python_blocks)

    for idx, code in enumerate(python_blocks, start=1):
        first_line = code.lstrip().splitlines()[0] if code.strip() else ""
        if len(code) > CODE_BLOCK_CHAR_SOFT_LIMIT:
            report.warnings.append(f"第 {idx} 个 Python 代码块长度 {len(code)} 字符，接近单块 1400 字符上限")

        if "语法错误示例" in first_line:
            report.code_block_skipped += 1
            continue

        try:
            ast.parse(code)
        except SyntaxError as exc:
            report.errors.append(f"第 {idx} 个 Python 代码块存在语法错误: {exc}")
            continue

        if any(marker in first_line for marker in SKIP_EXEC_MARKERS):
            report.code_block_skipped += 1
            continue

        with tempfile.TemporaryDirectory(prefix="cm-pybook-") as tmp_dir:
            try:
                proc = subprocess.run(
                    [sys.executable, "-c", code],
                    cwd=tmp_dir,
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    timeout=5,
                    check=False,
                )
            except subprocess.TimeoutExpired:
                report.errors.append(f"第 {idx} 个 Python 代码块执行超时 (>5s)")
                continue

            report.code_block_executed += 1
            if proc.returncode != 0:
                snippet = (proc.stderr or proc.stdout).strip().splitlines()[-1:] or ["unknown"]
                report.errors.append(
                    f"第 {idx} 个 Python 代码块运行失败 (exit={proc.returncode}): {snippet[0]} | 首行: {first_line}"
                )


def _check_rag_pipeline(merged_text: str, chapter_files: list[Path], outline: dict, report: VerificationReport) -> None:
    """直接调用 CourseMentor 逻辑分页与标准 Markdown 切分器，验证零阻断告警与自动目录匹配率。"""
    outline_chapters = outline["chapters"]

    pages = paginate_text(merged_text, is_markdown=True)
    report.logic_pages = len(pages)
    if report.logic_pages > MAX_PAGES:
        report.errors.append(f"整本教材逻辑分页数 {report.logic_pages} 超过上限 {MAX_PAGES}")

    chunks_bytes = generate_chunks_from_markdown(
        merged_text,
        page_from=1,
        page_to=report.logic_pages,
        course_outline=outline_chapters,
    )
    chunks = json.loads(chunks_bytes.decode("utf-8"))
    report.total_chunks = len(chunks)
    if report.total_chunks > MAX_MARKDOWN_CHUNKS:
        report.errors.append(f"切片总数 {report.total_chunks} 超过上限 {MAX_MARKDOWN_CHUNKS}")

    for idx, chunk in enumerate(chunks, start=1):
        status = chunk["qualityStatus"]
        flags = chunk["qualityFlags"]
        title = chunk["title"]
        if status == "ERROR":
            report.error_chunks += 1
            report.errors.append(f"切片 #{idx} [{title}] 质检为 ERROR: {flags}")
        if "SHORT_CONTENT" in flags:
            report.short_chunks += 1
            report.errors.append(f"切片 #{idx} [{title}] 出现 SHORT_CONTENT 短切片告警 ({len(chunk['content'])} 字)")

        # 仅统计第 1~12 章正文知识点切片的自动目录匹配率（排除前言与全书总目录）
        if re.search(r"第\d+章", title) and re.search(r"\d+\.\d+", title):
            report.chapter_kp_total += 1
            if chunk["recommendedKnowledgePointId"] is not None:
                report.chapter_kp_matched += 1
            else:
                report.warnings.append(f"切片 #{idx} [{title}] 未能自动匹配知识点 ID")

    match_rate = (report.chapter_kp_matched / report.chapter_kp_total) if report.chapter_kp_total else 0.0
    if match_rate < 0.95:
        report.errors.append(
            f"章节知识点自动归类匹配率 {match_rate:.1%} ({report.chapter_kp_matched}/{report.chapter_kp_total}) 低于 95%"
        )

    # 验证 12 个分章文件各自单独上传切分也能通过
    for ch_path in chapter_files:
        if ch_path.name.startswith("00-"):
            continue
        ch_text = ch_path.read_text(encoding="utf-8")
        ch_pages = paginate_text(ch_text, is_markdown=True)
        ch_chunks_bytes = generate_chunks_from_markdown(
            ch_text,
            page_from=1,
            page_to=len(ch_pages),
            course_outline=outline_chapters,
        )
        ch_chunks = json.loads(ch_chunks_bytes.decode("utf-8"))
        for c_idx, chunk in enumerate(ch_chunks, start=1):
            if chunk["qualityStatus"] == "ERROR" or "SHORT_CONTENT" in chunk["qualityFlags"]:
                report.errors.append(
                    f"分章文件 {ch_path.name} 切片 #{c_idx} 质检异常: {chunk['qualityStatus']} {chunk['qualityFlags']}"
                )


def main() -> int:
    """执行整本教材合并与六项自动化验证并打印详细质量报告。"""
    outline = _load_outline()
    merged_text, chapter_files = _merge_book(outline)
    non_ws = len(re.sub(r"\s+", "", merged_text))
    report = VerificationReport(
        chapter_count=len(outline["chapters"]),
        knowledge_point_count=sum(len(ch["knowledgePoints"]) for ch in outline["chapters"]),
        total_chars=len(merged_text),
        non_whitespace_chars=non_ws,
        merged_bytes=MERGED_PATH.stat().st_size,
        code_block_total=0,
        code_block_executed=0,
        code_block_skipped=0,
        logic_pages=0,
        total_chunks=0,
        error_chunks=0,
        short_chunks=0,
        chapter_kp_total=0,
        chapter_kp_matched=0,
        errors=[],
        warnings=[],
    )

    _check_structure_and_size(merged_text, outline, report)
    _check_frontend_render_safety(merged_text, report)
    _check_python_code_blocks(merged_text, report)
    _check_rag_pipeline(merged_text, chapter_files, outline, report)

    kp_rate = (report.chapter_kp_matched / report.chapter_kp_total) if report.chapter_kp_total else 0.0
    print("=" * 64)
    print("《Python 程序设计基础》完整教材合并与六项质量校验报告")
    print("=" * 64)
    print(f"合并产物路径       : {MERGED_PATH}")
    print(f"章节 / 知识点数量  : {report.chapter_count} 章 / {report.knowledge_point_count} 个知识点")
    print(f"全书总字符 / 有效字数: {report.total_chars:,} / {report.non_whitespace_chars:,} 字 ({report.merged_bytes:,} bytes)")
    print(f"Python 代码块统计  : 共 {report.code_block_total} 块 (实际运行通过 {report.code_block_executed} 块, 标注跳过 {report.code_block_skipped} 块)")
    print(f"CourseMentor 分页  : {report.logic_pages} 逻辑页 (上限 {MAX_PAGES})")
    print(f"CourseMentor 切分  : {report.total_chunks} 条切片 (上限 {MAX_MARKDOWN_CHUNKS})")
    print(f"质检 ERROR / 短切片 : {report.error_chunks} / {report.short_chunks}")
    print(f"正文知识点匹配率   : {kp_rate:.1%} ({report.chapter_kp_matched}/{report.chapter_kp_total})")

    if report.warnings:
        print("\n[提示警告]")
        for msg in report.warnings:
            print(f"  - {msg}")

    if report.errors:
        print("\n[校验失败项]")
        for msg in report.errors:
            print(f"  - {msg}")
        return 1

    print("\n[结论] 六项自动化验证全部通过！")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
