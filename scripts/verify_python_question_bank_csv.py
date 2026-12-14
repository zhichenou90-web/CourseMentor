"""校验《Python 程序设计基础》配套单选题库 CSV 格式、覆盖率与数据库归属，并支持跨环境 ID 重映射导出。"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import subprocess
import sys
from collections import Counter
from dataclasses import dataclass
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent
BOOK_DIR = ROOT_DIR / "data" / "local" / "python-basics"
OUTLINE_PATH = BOOK_DIR / "course-outline.json"
DEFAULT_CSV_PATH = BOOK_DIR / "Python程序设计基础-配套题库.csv"

CSV_HEADER = [
    "chapterId",
    "knowledgePointId",
    "stem",
    "optionA",
    "optionB",
    "optionC",
    "optionD",
    "correctOptionKey",
    "explanation",
    "difficulty",
    "sourceNote",
    "licenseNote",
]
MAX_CSV_ROWS = 500
MAX_CSV_BYTES = 2 * 1024 * 1024
VALID_DIFFICULTIES = {"EASY", "MEDIUM", "HARD"}
POSITIVE_ID_RE = re.compile(r"^[1-9][0-9]{0,18}$")


@dataclass
class CsvValidationReport:
    """汇总 CSV 题库格式预检、覆盖率与分布统计结果。"""

    file_bytes: int
    total_rows: int
    valid_count: int
    invalid_count: int
    duplicate_warnings: list[str]
    row_errors: list[str]
    difficulty_counts: Counter
    option_counts: Counter
    chapter_counts: Counter
    kp_counts: Counter


def parse_csv_content(text: str) -> list[list[str]]:
    """按与后端 QuestionAdminService 一致的字符状态机解析 RFC 4180 CSV 文本。"""
    rows: list[list[str]] = []
    row: list[str] = []
    cell: list[str] = []
    in_quotes = False
    idx = 0
    length = len(text)
    while idx < length:
        ch = text[idx]
        if in_quotes:
            if ch == '"':
                if idx + 1 < length and text[idx + 1] == '"':
                    cell.append('"')
                    idx += 2
                    continue
                in_quotes = False
            else:
                cell.append(ch)
        else:
            if ch == '"':
                in_quotes = True
            elif ch == ",":
                row.append("".join(cell))
                cell.clear()
            elif ch == "\r":
                if idx + 1 < length and text[idx + 1] == "\n":
                    idx += 1
                row.append("".join(cell))
                rows.append(row)
                row = []
                cell.clear()
            elif ch == "\n":
                row.append("".join(cell))
                rows.append(row)
                row = []
                cell.clear()
            else:
                cell.append(ch)
        idx += 1
    if cell or row:
        row.append("".join(cell))
        rows.append(row)
    return rows


def normalize_stem(stem: str) -> str:
    """规范化题干用于粗粒度批内去重检测。"""
    return re.sub(r"\s+", "", stem or "").lower()


def _find_mysql_bin() -> str:
    """定位本地 mysql.exe 或 PATH 中的 mysql 客户端可执行文件。"""
    for candidate in Path(r"C:\Program Files\MySQL").rglob("mysql.exe"):
        return str(candidate)
    return "mysql"


def _query_db_outline(course_id: int, db_user: str, db_password: str, db_name: str) -> list[dict]:
    """从本地 MySQL 只读查询指定课程下全部启用章节与知识点映射。"""
    sql = (
        "SELECT ch.id AS chapter_id, ch.title AS chapter_title, "
        "kp.id AS kp_id, kp.title AS kp_title "
        "FROM chapter ch "
        "JOIN knowledge_point kp ON kp.course_id = ch.course_id AND kp.chapter_id = ch.id "
        f"WHERE ch.course_id = {int(course_id)} AND ch.status = 'ACTIVE' AND kp.status = 'ACTIVE' "
        "ORDER BY ch.sort_order, ch.id, kp.sort_order, kp.id;"
    )
    mysql_bin = _find_mysql_bin()
    env = os.environ.copy()
    if db_password:
        env["MYSQL_PWD"] = db_password
    proc = subprocess.run(
        [mysql_bin, "-u", db_user, "-D", db_name, "--default-character-set=utf8mb4", "--batch", "--raw", "-e", sql],
        capture_output=True,
        text=True,
        encoding="utf-8",
        env=env,
        check=False,
    )
    if proc.returncode != 0:
        raise RuntimeError(f"MySQL 只读查询失败: {proc.stderr.strip()}")
    lines = [line for line in proc.stdout.splitlines() if line.strip()]
    if len(lines) <= 1:
        return []
    result: list[dict] = []
    for line in lines[1:]:
        parts = line.split("\t")
        if len(parts) == 4:
            result.append(
                {
                    "chapterId": int(parts[0]),
                    "chapterTitle": parts[1],
                    "knowledgePointId": int(parts[2]),
                    "kpTitle": parts[3],
                }
            )
    return result


def validate_csv(
    csv_path: Path,
    db_outline_rows: list[dict] | None = None,
    expected_kp_count: int = 54,
) -> CsvValidationReport:
    """按 QuestionAdminService.previewCsv 规则全面验证题库 CSV，并返回质量报告。"""
    if not csv_path.is_file():
        raise FileNotFoundError(f"题库 CSV 文件不存在: {csv_path}")

    raw_bytes = csv_path.read_bytes()
    file_bytes = len(raw_bytes)
    if file_bytes == 0:
        raise ValueError("CSV 文件为空")
    if file_bytes > MAX_CSV_BYTES:
        raise ValueError(f"CSV 文件大小 {file_bytes} 字节超过 2 MiB 上限")

    text = raw_bytes.decode("utf-8")
    rows = parse_csv_content(text)
    if not rows:
        raise ValueError("CSV 内容解析为空")

    header = list(rows[0])
    if header and header[0].startswith("\ufeff"):
        header[0] = header[0][1:]
    if header != CSV_HEADER:
        raise ValueError(f"CSV 表头不匹配，期望: {','.join(CSV_HEADER)}，实际: {','.join(header)}")

    data_rows = [row for row in rows[1:] if any(cell.strip() for cell in row)]
    if len(data_rows) > MAX_CSV_ROWS:
        raise ValueError(f"题目行数 {len(data_rows)} 超过单批 {MAX_CSV_ROWS} 行上限")

    db_outline_map: dict[int, set[int]] = {}
    if db_outline_rows is not None:
        for item in db_outline_rows:
            db_outline_map.setdefault(item["chapterId"], set()).add(item["knowledgePointId"])

    row_errors: list[str] = []
    duplicate_warnings: list[str] = []
    seen_stems: dict[str, int] = {}
    difficulty_counts: Counter = Counter()
    option_counts: Counter = Counter()
    chapter_counts: Counter = Counter()
    kp_counts: Counter = Counter()
    valid_count = 0
    invalid_count = 0

    for idx, cols in enumerate(rows[1:], start=2):
        if all(not c.strip() for c in cols):
            continue
        if len(cols) != len(CSV_HEADER):
            row_errors.append(f"第 {idx} 行: 列数为 {len(cols)}，应为 {len(CSV_HEADER)}")
            invalid_count += 1
            continue

        err_before = len(row_errors)
        ch_raw, kp_raw, stem, opt_a, opt_b, opt_c, opt_d, correct, explanation, diff, src_note, lic_note = [
            c.strip() for c in cols
        ]

        if not POSITIVE_ID_RE.match(ch_raw):
            row_errors.append(f"第 {idx} 行 chapterId 无效: {ch_raw!r}")
        if not POSITIVE_ID_RE.match(kp_raw):
            row_errors.append(f"第 {idx} 行 knowledgePointId 无效: {kp_raw!r}")

        if db_outline_rows is not None and POSITIVE_ID_RE.match(ch_raw) and POSITIVE_ID_RE.match(kp_raw):
            ch_id, kp_id = int(ch_raw), int(kp_raw)
            if ch_id not in db_outline_map:
                row_errors.append(f"第 {idx} 行 chapterId={ch_id} 在目标课程启用目录中不存在")
            elif kp_id not in db_outline_map[ch_id]:
                row_errors.append(f"第 {idx} 行 knowledgePointId={kp_id} 不属于章节 {ch_id} 或未启用")

        if not stem:
            row_errors.append(f"第 {idx} 行 stem 不能为空")
        elif len(stem) > 8000:
            row_errors.append(f"第 {idx} 行 stem 超过 8000 字符")

        opts = {"A": opt_a, "B": opt_b, "C": opt_c, "D": opt_d}
        for key in ("A", "B"):
            if not opts[key]:
                row_errors.append(f"第 {idx} 行 option{key} 不能为空")
        for key, val in opts.items():
            if len(val) > 2000:
                row_errors.append(f"第 {idx} 行 option{key} 超过 2000 字符")

        correct_upper = correct.upper()
        if correct_upper not in opts or not opts[correct_upper]:
            row_errors.append(f"第 {idx} 行 correctOptionKey={correct!r} 未指向有效的非空选项")

        if not explanation:
            row_errors.append(f"第 {idx} 行 explanation 不能为空")
        elif len(explanation) > 8000:
            row_errors.append(f"第 {idx} 行 explanation 超过 8000 字符")

        diff_upper = diff.upper()
        if diff_upper not in VALID_DIFFICULTIES:
            row_errors.append(f"第 {idx} 行 difficulty={diff!r} 必须为 EASY/MEDIUM/HARD")

        if not src_note or len(src_note) > 512:
            row_errors.append(f"第 {idx} 行 sourceNote 长度无效")
        if not lic_note or len(lic_note) > 512:
            row_errors.append(f"第 {idx} 行 licenseNote 长度无效")

        if len(row_errors) > err_before:
            invalid_count += 1
            continue

        norm = normalize_stem(stem)
        if norm in seen_stems:
            duplicate_warnings.append(f"第 {idx} 行题干与第 {seen_stems[norm]} 行重复")
        else:
            seen_stems[norm] = idx

        valid_count += 1
        difficulty_counts[diff_upper] += 1
        option_counts[correct_upper] += 1
        chapter_counts[int(ch_raw)] += 1
        kp_counts[int(kp_raw)] += 1

    if len(kp_counts) < expected_kp_count:
        row_errors.append(f"知识点覆盖不足: 覆盖 {len(kp_counts)}/{expected_kp_count} 个知识点")

    return CsvValidationReport(
        file_bytes=file_bytes,
        total_rows=len(data_rows),
        valid_count=valid_count,
        invalid_count=invalid_count,
        duplicate_warnings=duplicate_warnings,
        row_errors=row_errors,
        difficulty_counts=difficulty_counts,
        option_counts=option_counts,
        chapter_counts=chapter_counts,
        kp_counts=kp_counts,
    )


def remap_csv_for_course(
    src_csv: Path,
    dst_csv: Path,
    target_course_id: int,
    db_user: str,
    db_password: str,
    db_name: str,
) -> int:
    """按 course-outline.json 的章/知识点标题顺序重映射源 CSV 中的 ID 到目标上线数据库课程 ID。"""
    outline = json.loads(OUTLINE_PATH.read_text(encoding="utf-8"))
    db_rows = _query_db_outline(target_course_id, db_user, db_password, db_name)
    if not db_rows:
        raise RuntimeError(f"课程 {target_course_id} 在数据库中未查到启用的章节与知识点")

    # 读取源 CSV（按当前绑定顺序建立 旧KP -> 标题 映射），要求源 CSV 先经过校验
    raw_rows = parse_csv_content(src_csv.read_text(encoding="utf-8"))
    old_kp_order: list[tuple[int, str, str]] = []
    for ch in outline["chapters"]:
        for kp in ch["knowledgePoints"]:
            old_kp_order.append((int(kp["knowledgePointId"]), ch["title"], kp["title"]))

    # 将新库记录按 (chapterTitle, kpTitle) 建立索引
    target_by_titles = {(r["chapterTitle"], r["kpTitle"]): (r["chapterId"], r["knowledgePointId"]) for r in db_rows}

    # 若源 CSV 使用的是原固定库 ID（如 112..123 / 133..186），需通过行内位置与知识点顺序建立索引
    source_rows = [r for r in raw_rows[1:] if any(c.strip() for c in r)]
    seen_src_kps: list[tuple[int, int]] = []
    for r in source_rows:
        pair = (int(r[0].strip()), int(r[1].strip()))
        if pair not in seen_src_kps:
            seen_src_kps.append(pair)
    if len(seen_src_kps) != len(old_kp_order):
        raise RuntimeError(
            f"源 CSV 知识点数量 ({len(seen_src_kps)}) 与 course-outline.json ({len(old_kp_order)}) 不一致，无法按序自动重映射"
        )

    old_to_new: dict[tuple[int, int], tuple[int, int]] = {}
    for (old_ch, old_kp), (_, ch_title, kp_title) in zip(seen_src_kps, old_kp_order):
        if (ch_title, kp_title) not in target_by_titles:
            raise RuntimeError(f"目标课程缺少目录节点: {ch_title} / {kp_title}")
        old_to_new[(old_ch, old_kp)] = target_by_titles[(ch_title, kp_title)]

    dst_csv.parent.mkdir(parents=True, exist_ok=True)
    with open(dst_csv, "w", encoding="utf-8", newline="") as out_f:
        writer = csv.writer(out_f, lineterminator="\n")
        writer.writerow(CSV_HEADER)
        for r in source_rows:
            old_pair = (int(r[0].strip()), int(r[1].strip()))
            new_ch, new_kp = old_to_new[old_pair]
            writer.writerow([str(new_ch), str(new_kp), *r[2:]])
    return len(source_rows)


def main() -> int:
    """解析命令行参数，执行 CSV 题库校验或跨环境 ID 重映射。"""
    parser = argparse.ArgumentParser(description="校验《Python 程序设计基础》配套单选题库 CSV")
    parser.add_argument("--csv", type=Path, default=DEFAULT_CSV_PATH, help="待校验的 CSV 文件路径")
    parser.add_argument("--verify-db-course", type=int, default=None, help="可选：连接本机 MySQL 核验目标课程 ID 目录")
    parser.add_argument("--remap-course-id", type=int, default=None, help="可选：按目标课程 ID 重新映射生成新 CSV")
    parser.add_argument("--output", type=Path, default=None, help="重映射输出 CSV 路径")
    parser.add_argument("--db-user", default="root", help="MySQL 用户名")
    parser.add_argument("--db-password", default="root", help="MySQL 密码")
    parser.add_argument("--db-name", default="course_mentor", help="MySQL 数据库名称")
    args = parser.parse_args()

    if args.remap_course_id is not None:
        if args.output is None:
            raise SystemExit("使用 --remap-course-id 时必须指定 --output 输出文件路径")
        count = remap_csv_for_course(
            args.csv, args.output, args.remap_course_id, args.db_user, args.db_password, args.db_name
        )
        print(f"已按课程 ID={args.remap_course_id} 重新映射导出 {count} 道题目至 {args.output}")
        target_csv = args.output
        verify_course = args.remap_course_id
    else:
        target_csv = args.csv
        verify_course = args.verify_db_course

    db_rows = (
        _query_db_outline(verify_course, args.db_user, args.db_password, args.db_name)
        if verify_course is not None
        else None
    )
    report = validate_csv(target_csv, db_outline_rows=db_rows)

    print("=" * 64)
    print("《Python 程序设计基础》配套单选题库 CSV 校验报告")
    print("=" * 64)
    print(f"CSV 文件路径    : {target_csv}")
    print(f"文件大小 / 题数 : {report.file_bytes:,} bytes / 共 {report.total_rows} 道题")
    print(f"有效 / 错误 / 重复: {report.valid_count} / {report.invalid_count} / {len(report.duplicate_warnings)}")
    print(f"章节 / 知识点覆盖: {len(report.chapter_counts)} 章 / {len(report.kp_counts)} 个知识点")
    print(f"难度分布        : {dict(sorted(report.difficulty_counts.items()))}")
    print(f"答案选项分布    : {dict(sorted(report.option_counts.items()))}")
    if verify_course is not None:
        print(f"数据库目录核验  : 已绑定 course_id={verify_course} ({len(db_rows or [])} 个启用知识点)")

    if report.duplicate_warnings:
        print("\n[重复警告]")
        for warn in report.duplicate_warnings:
            print(f"  - {warn}")
    if report.row_errors:
        print("\n[校验失败项]")
        for err in report.row_errors:
            print(f"  - {err}")
        return 1
    if report.duplicate_warnings:
        return 1

    print("\n[结论] CSV 格式、去重、覆盖率与归属校验全部通过！")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
