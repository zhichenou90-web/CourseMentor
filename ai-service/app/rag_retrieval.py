"""实现课程隔离的 Chroma + BM25Okapi 双路召回、前 6 保护 + 等权 RRF 融合、qwen3-rerank 重排与降级。"""

import asyncio
import logging
import re
import time
from collections import OrderedDict
from dataclasses import dataclass, field
from typing import Any
from urllib.parse import urlsplit

import httpx
from rank_bm25 import BM25Okapi

from app.config import settings
from app.rag_index import CHROMA_LOCK
from app.rag_index import collection as chroma_collection
from app.rag_index import embed, embedding_endpoint, tokenize

logger = logging.getLogger(__name__)

BM25_TOP_K = 10
VECTOR_TOP_K = 10
PROTECTED_TOP_K = 6
RERANK_INPUT_LIMIT = 16
EVIDENCE_LIMIT = 6
RRF_K = 60
MAX_BM25_CACHE = 32
MAX_BM25_CHUNKS = 4000

COMPARE_PATTERNS = (
    re.compile(r"(?:比较|对比|区分|区别|异同|优缺点)[^，。？?]*?(?:的)?(.{2,20}?)(?:和|与|跟|及|vs|VS)(.{2,20}?)(?:的|在|有|区别|差异|异同|优缺点|[？?。！!]|$)"),
    re.compile(r"(.{2,20}?)(?:和|与|跟|vs|VS)(.{2,20}?)(?:有什么|有何|的)?(?:区别|差异|异同|不同|优缺点|对比)"),
)


@dataclass
class RecallHit:
    """表示单路召回命中条目及其在对应分支与子问题中的排名信息。"""

    chunk_id: str
    version_id: str
    score: float
    rank: int
    sub_query_indices: set[int] = field(default_factory=set)


@dataclass
class FusedCandidate:
    """表示完成复核与前 6 保护 + 等权 RRF 融合后的候选证据。"""

    chunk_id: str
    version_id: str
    bm25_rank: int | None
    bm25_score: float | None
    vector_rank: int | None
    vector_score: float | None
    rrf_score: float
    sub_query_indices: set[int]
    selection_reason: str
    evidence: dict


@dataclass
class _Bm25Corpus:
    """缓存与特定课程、章节范围及 scopeRevision 绑定的内存 BM25 语料，同作用域范围变更即淘汰旧快照。"""

    scope_revision: str
    scope_key: tuple[str, str, str]
    items: list[dict]
    bm25: BM25Okapi | None
    truncated: bool = False


_bm25_cache: OrderedDict[tuple[str, str], _Bm25Corpus] = OrderedDict()
_bm25_locks: dict[tuple[str, str], asyncio.Lock] = {}


def split_sub_queries(query: str) -> list[str]:
    """对明确比较两个独立对象的复合问题拆出两条子问题，单一意图保持原问法。"""
    cleaned = " ".join(query.strip().split())
    if not cleaned:
        return []
    for pattern in COMPARE_PATTERNS:
        match = pattern.search(cleaned)
        if not match:
            continue
        left = match.group(1).strip(" ，,、：:？?的")
        right = match.group(2).strip(" ，,、：:？?的")
        if len(left) >= 2 and len(right) >= 2 and left != right:
            return [left, right]
    return [cleaned]


def fuse_candidates(
    bm25_hits: list[RecallHit],
    vector_hits: list[RecallHit],
    resolved_by_id: dict[str, dict],
    sub_query_count: int = 1,
    limit: int = RERANK_INPUT_LIMIT,
    protected_k: int = PROTECTED_TOP_K,
) -> list[FusedCandidate]:
    """先按复核结果过滤，再执行子问题保底、两路前 6 保护和等权 RRF 补位，输出最多 16 条稳定候选。"""
    valid_bm25 = _filter_and_rerank_branch(bm25_hits, resolved_by_id)
    valid_vec = _filter_and_rerank_branch(vector_hits, resolved_by_id)
    if not valid_bm25 and not valid_vec:
        return []

    bm25_map = {item.chunk_id: item for item in valid_bm25}
    vec_map = {item.chunk_id: item for item in valid_vec}
    all_ids = list(dict.fromkeys([item.chunk_id for item in valid_bm25] + [item.chunk_id for item in valid_vec]))

    pool: dict[str, FusedCandidate] = {}
    for cid in all_ids:
        b = bm25_map.get(cid)
        v = vec_map.get(cid)
        rrf = (1.0 / (RRF_K + b.rank) if b else 0.0) + (1.0 / (RRF_K + v.rank) if v else 0.0)
        sub_hits = (b.sub_query_indices if b else set()) | (v.sub_query_indices if v else set())
        ev = resolved_by_id[cid]
        pool[cid] = FusedCandidate(
            chunk_id=cid,
            version_id=ev["documentVersionId"],
            bm25_rank=b.rank if b else None,
            bm25_score=b.score if b else None,
            vector_rank=v.rank if v else None,
            vector_score=v.score if v else None,
            rrf_score=round(rrf, 6),
            sub_query_indices=set(sub_hits),
            selection_reason="ALL_WITHIN_BUDGET",
            evidence=ev,
        )

    def sort_key(item: FusedCandidate) -> tuple:
        """按 RRF 融合分降序、单路最佳排名升序与稳定切片主键确定最终候选排序。"""
        best_single = min(item.bm25_rank or 10_000, item.vector_rank or 10_000)
        return (-item.rrf_score, best_single, _stable_chunk_key(item.chunk_id))

    if len(pool) <= limit:
        return sorted(pool.values(), key=sort_key)

    selected: list[FusedCandidate] = []
    selected_ids: set[str] = set()

    # 1. 比较题拆分多子问题时，每个有命中的子问题先保底 1 条最高排名的有效候选
    if sub_query_count > 1:
        for sub_idx in range(sub_query_count):
            sub_cands = [item for item in pool.values() if sub_idx in item.sub_query_indices and item.chunk_id not in selected_ids]
            if sub_cands and len(selected) < limit:
                best = min(sub_cands, key=sort_key)
                best.selection_reason = f"SUB_QUERY_{sub_idx + 1}_COVERAGE"
                selected.append(best)
                selected_ids.add(best.chunk_id)

    # 2. 保护两路各自前 6 名有效候选，同名次先取 BM25，已入选跳过
    for idx in range(protected_k):
        if idx < len(valid_bm25) and len(selected) < limit:
            cid = valid_bm25[idx].chunk_id
            if cid not in selected_ids:
                cand = pool[cid]
                cand.selection_reason = "BM25_TOP6_PROTECTED"
                selected.append(cand)
                selected_ids.add(cid)
        if idx < len(valid_vec) and len(selected) < limit:
            cid = valid_vec[idx].chunk_id
            if cid not in selected_ids:
                cand = pool[cid]
                cand.selection_reason = "VECTOR_TOP6_PROTECTED"
                selected.append(cand)
                selected_ids.add(cid)

    # 3. 剩余名额按等权 RRF 降序补位
    remaining = sorted((item for item in pool.values() if item.chunk_id not in selected_ids), key=sort_key)
    for cand in remaining:
        if len(selected) >= limit:
            break
        cand.selection_reason = "RRF_FILL"
        selected.append(cand)
        selected_ids.add(cand.chunk_id)

    return selected


def select_final_evidence(
    ordered: list[FusedCandidate],
    sub_query_count: int = 1,
    limit: int = EVIDENCE_LIMIT,
) -> list[FusedCandidate]:
    """从重排或融合后的有序候选中选取最多 6 条最终证据，比较题尽量兼顾双侧子问题覆盖。"""
    if len(ordered) <= limit or sub_query_count <= 1:
        return ordered[:limit]
    chosen = ordered[:limit]
    covered = set().union(*(item.sub_query_indices for item in chosen))
    for sub_idx in range(sub_query_count):
        if sub_idx in covered:
            continue
        replacement = next((item for item in ordered[limit:] if sub_idx in item.sub_query_indices), None)
        if replacement is not None:
            chosen[-1] = replacement
            covered |= replacement.sub_query_indices
    return chosen


def clear_bm25_cache() -> None:
    """清空内存 BM25 缓存（供单元测试模拟缓存失效场景使用）。"""
    _bm25_cache.clear()


async def run_retrieval_pipeline(
    *,
    execution_id: str,
    execution_token: str,
    request_id: str,
    query: str,
    chapter_id: str | None = None,
    knowledge_point_id: str | None = None,
) -> dict:
    """执行完整的双路召回、实时证据复核、前 6 保护 + RRF 融合与 qwen3-rerank 重排。"""
    started = time.perf_counter()
    timings: dict[str, int] = {}
    base = f"/internal/v1/executions/{execution_id}"
    headers = {
        "Authorization": f"Bearer {settings.outbound_service_token}",
        "X-Execution-Token": execution_token,
        "X-Request-Id": request_id,
    }
    sub_queries = split_sub_queries(query)

    async with httpx.AsyncClient(
        base_url=settings.spring_internal_base_url,
        headers=headers,
        timeout=15.0,
        trust_env=False,
    ) as backend:
        # 1. 拉取 Spring Boot 权威检索范围
        t0 = time.perf_counter()
        scope_params = {"chapterId": chapter_id} if chapter_id else None
        scope_resp = await backend.get(base + "/retrieval-scope", params=scope_params)
        scope_resp.raise_for_status()
        scope = scope_resp.json()["data"]
        timings["scope"] = _ms(t0)

        published = scope.get("publishedVersions") or []
        if not published:
            timings["total"] = _ms(started)
            return {
                "scope": scope,
                "queryInfo": {"originalQuery": query, "subQueries": sub_queries},
                "stages": [],
                "evidence": [],
                "excluded": [],
                "outcome": "NO_PUBLISHED_DOCUMENTS",
                "timingsMs": timings,
            }

        # 2. 并行执行 BM25 关键词召回与 Chroma 语义召回（各自独立捕获失败以便单路降级）
        bm25_task = asyncio.create_task(_recall_bm25(backend, base, scope, sub_queries, chapter_id, knowledge_point_id))
        vec_task = asyncio.create_task(_recall_vector(scope, sub_queries, chapter_id, knowledge_point_id))
        bm25_res, vec_res = await asyncio.gather(bm25_task, vec_task)
        timings["bm25"] = bm25_res["elapsedMs"]
        timings["vector"] = vec_res["elapsedMs"]

        if bm25_res["status"] == "FAILED" and vec_res["status"] != "OK":
            timings["total"] = _ms(started)
            return {
                "scope": scope,
                "queryInfo": {"originalQuery": query, "subQueries": sub_queries},
                "stages": [_stage_view("bm25", bm25_res), _stage_view("vector", vec_res)],
                "evidence": [],
                "excluded": [],
                "outcome": "RETRIEVAL_UNAVAILABLE",
                "timingsMs": timings,
            }

        # 3. 合并去重候选并回查 Spring Boot 实时复核课程、版本与启用状态
        t_res = time.perf_counter()
        unique_refs: list[dict] = []
        seen_keys: set[tuple[str, str]] = set()
        for hit in bm25_res["hits"] + vec_res["hits"]:
            pair = (hit.version_id, hit.chunk_id)
            if pair not in seen_keys:
                seen_keys.add(pair)
                unique_refs.append({"versionId": hit.version_id, "chunkId": hit.chunk_id})

        resolved_by_id: dict[str, dict] = {}
        excluded: list[dict] = []
        if unique_refs:
            res_resp = await backend.post(
                base + "/evidence-resolution",
                json={"scopeRevision": scope["scopeRevision"], "candidates": unique_refs},
            )
            res_resp.raise_for_status()
            res_data = res_resp.json()["data"]
            resolved_by_id = {item["chunkId"]: item for item in (res_data.get("evidence") or [])}
            excluded = res_data.get("excluded") or []
        timings["resolution"] = _ms(t_res)

        # 4. 前 6 保护 + 等权 RRF 融合（上限 16 条）
        t_fuse = time.perf_counter()
        fused = fuse_candidates(
            bm25_res["hits"],
            vec_res["hits"],
            resolved_by_id,
            sub_query_count=len(sub_queries),
            limit=RERANK_INPUT_LIMIT,
            protected_k=PROTECTED_TOP_K,
        )
        timings["fusion"] = _ms(t_fuse)

        fusion_stage = {
            "stage": "fusion",
            "status": "OK",
            "candidateCount": len(fused),
            "items": [
                {
                    "chunkId": item.chunk_id,
                    "versionId": item.version_id,
                    "title": item.evidence.get("title"),
                    "bm25Rank": item.bm25_rank,
                    "vectorRank": item.vector_rank,
                    "rrfScore": item.rrf_score,
                    "selectionReason": item.selection_reason,
                }
                for item in fused
            ],
        }

        if not fused:
            timings["total"] = _ms(started)
            return {
                "scope": scope,
                "queryInfo": {"originalQuery": query, "subQueries": sub_queries},
                "stages": [_stage_view("bm25", bm25_res), _stage_view("vector", vec_res), fusion_stage],
                "evidence": [],
                "excluded": excluded,
                "outcome": "INSUFFICIENT_EVIDENCE",
                "timingsMs": timings,
            }

        # 5. qwen3-rerank 重排（严格排除未获第三方文本处理授权的切片，超时或失败自动降级至 RRF 顺序）
        t_rerank = time.perf_counter()
        rerank_out = await _rerank_candidates(query, fused)
        timings["rerank"] = _ms(t_rerank)

        ordered_after_rerank: list[tuple[FusedCandidate, float | None]] = rerank_out["ordered"]
        if rerank_out["status"] == "OK" and ordered_after_rerank:
            tail_floor = settings.rag_min_rerank_score * 0.8
            kept = [pair for pair in ordered_after_rerank if pair[1] is None or pair[1] >= tail_floor]
            candidates_for_select = [item for item, _ in (kept or ordered_after_rerank[:1])]
        else:
            candidates_for_select = [item for item, _ in ordered_after_rerank]
        selected = select_final_evidence(candidates_for_select, sub_query_count=len(sub_queries))
        score_lookup = {item.chunk_id: score for item, score in ordered_after_rerank}

        evidence_out = []
        for idx, item in enumerate(selected, start=1):
            ev = item.evidence
            evidence_out.append({
                "evidenceNo": f"E{idx}",
                "chunkId": ev["chunkId"],
                "documentId": ev["documentId"],
                "documentVersionId": ev["documentVersionId"],
                "documentTitle": ev["documentTitle"],
                "sourceFormat": ev.get("sourceFormat") or "PDF",
                "chapterId": ev.get("chapterId"),
                "knowledgePointId": ev.get("knowledgePointId"),
                "title": ev.get("title"),
                "kind": ev.get("kind"),
                "content": ev.get("content"),
                "pdfPageFrom": ev["pdfPageFrom"],
                "pdfPageTo": ev["pdfPageTo"],
                "printedPageLabel": ev.get("printedPageLabel"),
                "assetId": ev.get("assetId"),
                "externalTextAllowed": bool(ev.get("externalTextAllowed", False)),
                "externalImageAllowed": ev.get("externalImageAllowed", False),
                "studentPreviewAllowed": ev.get("studentPreviewAllowed", False),
                "bm25Rank": item.bm25_rank,
                "bm25Score": item.bm25_score,
                "vectorRank": item.vector_rank,
                "vectorScore": item.vector_score,
                "rrfScore": item.rrf_score,
                "rerankScore": score_lookup.get(item.chunk_id),
            })

        rerank_stage = {
            "stage": "rerank",
            "status": rerank_out["status"],
            "note": rerank_out["note"],
            "model": settings.dashscope_rerank_model,
            "inputCount": rerank_out["inputCount"],
            "items": [
                {
                    "chunkId": item.chunk_id,
                    "title": item.evidence.get("title"),
                    "rerankScore": score,
                    "rrfScore": item.rrf_score,
                }
                for item, score in ordered_after_rerank
            ],
        }

        degraded = any(st in ("DEGRADED", "FAILED") for st in (bm25_res["status"], vec_res["status"], rerank_out["status"]))
        timings["total"] = _ms(started)
        return {
            "scope": scope,
            "queryInfo": {"originalQuery": query, "subQueries": sub_queries},
            "stages": [_stage_view("bm25", bm25_res), _stage_view("vector", vec_res), fusion_stage, rerank_stage],
            "evidence": evidence_out,
            "excluded": excluded,
            "outcome": "DEGRADED_MATCH" if degraded else "MATCHED",
            "timingsMs": timings,
        }


async def run_page_focused_retrieval(
    *,
    execution_id: str,
    execution_token: str,
    request_id: str,
    version_id: str,
    pdf_page: int,
) -> dict[str, Any]:
    """针对阅读器“问 AI 第 N 页”触发的页级精确检索，直接回查目标物理页的已发布启用切片。"""
    started = time.perf_counter()
    base = f"/internal/v1/executions/{execution_id}"
    headers = {
        "Authorization": f"Bearer {settings.outbound_service_token}",
        "X-Execution-Token": execution_token,
        "X-Request-Id": request_id,
    }
    async with httpx.AsyncClient(
        base_url=settings.spring_internal_base_url,
        headers=headers,
        timeout=12.0,
        trust_env=False,
    ) as backend:
        resp = await backend.get(
            base + "/page-evidence",
            params={"versionId": version_id, "pdfPage": int(pdf_page)},
        )
        resp.raise_for_status()
        rows = resp.json().get("data") or []

    evidence_out: list[dict[str, Any]] = []
    for idx, ev in enumerate(rows[:EVIDENCE_LIMIT], start=1):
        evidence_out.append({
            "evidenceNo": f"E{idx}",
            "chunkId": ev["chunkId"],
            "documentId": ev["documentId"],
            "documentVersionId": ev["documentVersionId"],
            "documentTitle": ev["documentTitle"],
            "sourceFormat": ev.get("sourceFormat") or "PDF",
            "chapterId": ev.get("chapterId"),
            "knowledgePointId": ev.get("knowledgePointId"),
            "title": ev.get("title"),
            "kind": ev.get("kind"),
            "content": ev.get("content"),
            "pdfPageFrom": ev["pdfPageFrom"],
            "pdfPageTo": ev["pdfPageTo"],
            "printedPageLabel": ev.get("printedPageLabel"),
            "assetId": ev.get("assetId"),
            "externalTextAllowed": bool(ev.get("externalTextAllowed", False)),
            "externalImageAllowed": bool(ev.get("externalImageAllowed", False)),
            "studentPreviewAllowed": bool(ev.get("studentPreviewAllowed", False)),
            "bm25Rank": None,
            "bm25Score": None,
            "vectorRank": None,
            "vectorScore": 1.0,
            "rrfScore": 1.0,
            "rerankScore": 1.0,
        })

    return {
        "queryInfo": {"mode": "page_focus", "versionId": version_id, "pdfPage": int(pdf_page)},
        "stages": [{"stage": "page_focus", "status": "OK", "candidateCount": len(evidence_out)}],
        "evidence": evidence_out,
        "excluded": [],
        "outcome": "RETRIEVED" if evidence_out else "PAGE_EVIDENCE_EMPTY",
        "timingsMs": {"total": _ms(started)},
    }


async def _recall_bm25(
    backend: httpx.AsyncClient,
    base: str,
    scope: dict,
    sub_queries: list[str],
    chapter_id: str | None = None,
    knowledge_point_id: str | None = None,
) -> dict:
    """加载或重建与 scopeRevision 及章节范围绑定的 BM25 语料并执行关键词召回。"""
    t0 = time.perf_counter()
    try:
        eff_chapter = scope.get("chapterId") or chapter_id
        eff_kp = scope.get("knowledgePointId") or knowledge_point_id
        corpus = await _load_bm25_corpus(
            backend, base, scope["courseId"], scope["scopeRevision"],
            chapter_id=eff_chapter, knowledge_point_id=eff_kp,
        )
        if not corpus.items or corpus.bm25 is None:
            return {"status": "OK", "note": "当前范围暂无可用语料", "hits": [], "elapsedMs": _ms(t0)}
        hits = await asyncio.to_thread(_score_bm25_queries, corpus, sub_queries)
        note = f"当前范围切片超过 {MAX_BM25_CHUNKS} 条上限，BM25 语料已截断。" if corpus.truncated else None
        return {"status": "OK", "note": note, "hits": hits, "elapsedMs": _ms(t0)}
    except Exception as exc:
        logger.warning("BM25 召回失败（%s）", type(exc).__name__)
        return {"status": "FAILED", "note": f"BM25 不可用：{type(exc).__name__}", "hits": [], "elapsedMs": _ms(t0)}


async def _load_bm25_corpus(
    backend: httpx.AsyncClient,
    base: str,
    course_id: str,
    scope_revision: str,
    *,
    chapter_id: str | None = None,
    knowledge_point_id: str | None = None,
) -> _Bm25Corpus:
    """按 (courseId, scopeRevision) 复用内存语料，加并发锁防击穿并仅淘汰同作用域旧版本。"""
    cache_key = (course_id, scope_revision)
    cached = _bm25_cache.get(cache_key)
    if cached is not None:
        _bm25_cache.move_to_end(cache_key)
        return cached

    lock = _bm25_locks.setdefault(cache_key, asyncio.Lock())
    async with lock:
        cached = _bm25_cache.get(cache_key)
        if cached is not None:
            _bm25_cache.move_to_end(cache_key)
            return cached

        items: list[dict] = []
        cursor: str | None = None
        truncated = False
        while True:
            params: dict[str, str | int] = {"scopeRevision": scope_revision, "limit": 200}
            if chapter_id:
                params["chapterId"] = chapter_id
            if cursor:
                params["cursor"] = cursor
            resp = await backend.get(base + "/retrieval-chunks", params=params)
            resp.raise_for_status()
            page = resp.json()["data"]
            items.extend(page.get("items") or [])
            cursor = page.get("nextCursor")
            if not cursor:
                break
            if len(items) >= MAX_BM25_CHUNKS:
                truncated = True
                logger.warning(
                    "BM25 语料达到 %s 条上限被截断 courseId=%s scopeRevision=%s",
                    MAX_BM25_CHUNKS, course_id, scope_revision,
                )
                break

        scope_key = (course_id, chapter_id or "", knowledge_point_id or "")
        corpus = await asyncio.to_thread(_build_bm25_object, scope_revision, scope_key, items, truncated)
        # 仅淘汰同一课程且同一章节/知识点过滤条件的旧版本缓存，避免全课与分章查询互相颠簸
        for key, existing in list(_bm25_cache.items()):
            if existing.scope_key == scope_key:
                _bm25_cache.pop(key, None)
        _bm25_cache[cache_key] = corpus
        while len(_bm25_cache) > MAX_BM25_CACHE:
            _bm25_cache.popitem(last=False)
        return corpus


def _build_bm25_object(
    scope_revision: str,
    scope_key: tuple[str, str, str],
    items: list[dict],
    truncated: bool = False,
) -> _Bm25Corpus:
    """对有效切片的标题与正文执行同口径分词并构造 BM25Okapi 实例。"""
    tokenized = []
    for item in items:
        title = (item.get("title") or "").strip()
        content = (item.get("content") or "").strip()
        combined = f"{title}\n{content}" if title and not content.startswith(title) else content
        tokenized.append(tokenize(combined))
    bm25 = BM25Okapi(tokenized) if tokenized and any(tokenized) else None
    return _Bm25Corpus(
        scope_revision=scope_revision,
        scope_key=scope_key,
        items=items,
        bm25=bm25,
        truncated=truncated,
    )


def _score_bm25_queries(corpus: _Bm25Corpus, sub_queries: list[str]) -> list[RecallHit]:
    """按单问题或比较题预算执行 BM25 评分并交替合并去重。"""
    assert corpus.bm25 is not None
    per_sub_limit = BM25_TOP_K if len(sub_queries) == 1 else max(1, BM25_TOP_K // len(sub_queries))
    per_sub_lists: list[list[RecallHit]] = []
    for sub_idx, text in enumerate(sub_queries):
        q_tokens = tokenize(text)
        if not q_tokens:
            per_sub_lists.append([])
            continue
        scores = corpus.bm25.get_scores(q_tokens)
        ranked = [
            (float(scores[i]), i)
            for i in range(len(corpus.items))
            if float(scores[i]) > 0.0
        ]
        ranked.sort(key=lambda pair: (-pair[0], _stable_chunk_key(corpus.items[pair[1]]["chunkId"])))
        sub_hits = []
        for rank_idx, (score, doc_idx) in enumerate(ranked[:per_sub_limit], start=1):
            item = corpus.items[doc_idx]
            sub_hits.append(RecallHit(
                chunk_id=item["chunkId"],
                version_id=item["documentVersionId"],
                score=round(score, 6),
                rank=rank_idx,
                sub_query_indices={sub_idx},
            ))
        per_sub_lists.append(sub_hits)
    return _interleave_sub_hits(per_sub_lists, BM25_TOP_K)


async def _recall_vector(
    scope: dict,
    sub_queries: list[str],
    chapter_id: str | None,
    knowledge_point_id: str | None,
) -> dict:
    """调用百炼 text-embedding-v4 生成查询向量，并按课程与有效构建过滤查询本机 Chroma。"""
    t0 = time.perf_counter()
    eligible_versions = [
        v for v in (scope.get("publishedVersions") or [])
        if v.get("externalTextProcessingAllowed") and v.get("indexBuildId")
    ]
    if not eligible_versions:
        return {
            "status": "SKIPPED",
            "note": "当前有效资料均未开启第三方文本处理授权或缺少向量构建标识，已跳过向量路仅使用 BM25。",
            "hits": [],
            "elapsedMs": _ms(t0),
        }
    try:
        endpoint = embedding_endpoint()
    except Exception:
        return {
            "status": "DEGRADED",
            "note": "AI 服务未配置百炼嵌入参数，已降级仅使用 BM25。",
            "hits": [],
            "elapsedMs": _ms(t0),
        }

    dimensions = settings.dashscope_embedding_dimensions
    try:
        async with httpx.AsyncClient(
            headers={"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"},
            timeout=15.0,
            follow_redirects=False,
        ) as client:
            vectors = await embed(client, endpoint, sub_queries, dimensions)
        hits = await asyncio.to_thread(
            _query_chroma,
            scope["courseId"],
            eligible_versions,
            vectors,
            dimensions,
            chapter_id,
            knowledge_point_id,
        )
        return {"status": "OK", "note": None, "hits": hits, "elapsedMs": _ms(t0)}
    except Exception as exc:
        logger.warning("向量召回失败（%s），将降级至 BM25", type(exc).__name__)
        return {
            "status": "FAILED",
            "note": f"向量召回暂不可用（{type(exc).__name__}），已降级至 BM25。",
            "hits": [],
            "elapsedMs": _ms(t0),
        }


def _query_chroma(
    course_id: str,
    eligible_versions: list[dict],
    vectors: list[list[float]],
    dimensions: int,
    chapter_id: str | None,
    knowledge_point_id: str | None,
) -> list[RecallHit]:
    """在强制课程与有效 (version_id, index_build_id) 过滤下查询本机 Chroma 集合。"""
    coll = chroma_collection(dimensions)
    per_sub_limit = VECTOR_TOP_K if len(vectors) == 1 else max(1, VECTOR_TOP_K // len(vectors))
    version_clauses = [
        {"$and": [{"version_id": v["versionId"]}, {"index_build_id": v["indexBuildId"]}]}
        for v in eligible_versions
    ]
    filters: list[dict] = [{"course_id": course_id}]
    filters.append(version_clauses[0] if len(version_clauses) == 1 else {"$or": version_clauses})
    if chapter_id:
        filters.append({"chapter_id": chapter_id})
    if knowledge_point_id:
        filters.append({"knowledge_point_id": knowledge_point_id})
    where_clause = {"$and": filters}

    per_sub_lists: list[list[RecallHit]] = []
    with CHROMA_LOCK:
        total_count = coll.count()
        if total_count <= 0:
            return []
        query_limit = max(1, min(per_sub_limit, total_count))
        raw_results = [
            coll.query(
                query_embeddings=[vec],
                n_results=query_limit,
                where=where_clause,
                include=["metadatas", "distances"],
            )
            for vec in vectors
        ]
    for sub_idx, res in enumerate(raw_results):
        metadatas = (res.get("metadatas") or [[]])[0]
        distances = (res.get("distances") or [[]])[0]
        sub_hits: list[RecallHit] = []
        for rank_idx, (meta, dist) in enumerate(zip(metadatas, distances), start=1):
            # Chroma cosine space 返回 distance = 1 - cosine_similarity
            similarity = round(max(-1.0, 1.0 - float(dist)), 6)
            sub_hits.append(RecallHit(
                chunk_id=str(meta["chunk_id"]),
                version_id=str(meta["version_id"]),
                score=similarity,
                rank=rank_idx,
                sub_query_indices={sub_idx},
            ))
        per_sub_lists.append(sub_hits)
    return _interleave_sub_hits(per_sub_lists, VECTOR_TOP_K)


async def _rerank_candidates(query: str, fused: list[FusedCandidate]) -> dict:
    """对获准文本外发的候选执行 qwen3-rerank 重排；少于 2 条或服务异常时保持融合顺序降级。"""
    allowed = [item for item in fused if item.evidence.get("externalTextAllowed")]
    local_only = [item for item in fused if not item.evidence.get("externalTextAllowed")]
    if len(allowed) <= 1:
        note = "候选不足 2 条或未开启第三方文本处理授权，跳过重排沿用融合顺序。"
        return {
            "status": "SKIPPED",
            "note": note,
            "inputCount": len(allowed),
            "ordered": [(item, None) for item in fused],
        }

    endpoint = _rerank_endpoint()
    if endpoint is None:
        return {
            "status": "DEGRADED",
            "note": "未配置百炼重排密钥或地址，已降级使用等权 RRF 融合顺序。",
            "inputCount": len(allowed),
            "ordered": [(item, None) for item in fused],
        }

    documents = []
    for item in allowed:
        title = (item.evidence.get("title") or "").strip()
        content = (item.evidence.get("content") or "").strip()
        documents.append(f"{title}\n{content}" if title and not content.startswith(title) else content)

    payload = {
        "model": settings.dashscope_rerank_model,
        "input": {"query": query, "documents": documents},
        "parameters": {"top_n": len(documents), "return_documents": False},
    }
    try:
        async with httpx.AsyncClient(
            headers={"Authorization": f"Bearer {settings.dashscope_api_key.strip()}"},
            timeout=15.0,
            follow_redirects=False,
        ) as client:
            resp = await client.post(endpoint, json=payload)
            resp.raise_for_status()
            data = resp.json()
        results = (data.get("output") or {}).get("results") or data.get("results") or []
        if not results:
            raise ValueError("重排响应结果为空")
        ordered: list[tuple[FusedCandidate, float | None]] = []
        used: set[int] = set()
        for row in results:
            idx = int(row["index"])
            if 0 <= idx < len(allowed) and idx not in used:
                used.add(idx)
                ordered.append((allowed[idx], round(float(row.get("relevance_score", 0.0)), 6)))
        for idx, item in enumerate(allowed):
            if idx not in used:
                ordered.append((item, None))
        for item in local_only:
            ordered.append((item, None))
        return {"status": "OK", "note": None, "inputCount": len(allowed), "ordered": ordered}
    except Exception as exc:
        logger.warning("qwen3-rerank 重排失败（%s），降级使用 RRF 顺序", type(exc).__name__)
        return {
            "status": "DEGRADED",
            "note": f"重排服务暂不可用（{type(exc).__name__}），已降级沿用等权 RRF 融合顺序。",
            "inputCount": len(allowed),
            "ordered": [(item, None) for item in fused],
        }


def _rerank_endpoint() -> str | None:
    """校验百炼重排端点和密钥配置。"""
    key = settings.dashscope_api_key.strip()
    url = settings.dashscope_rerank_url.strip()
    if not key or not url:
        return None
    parts = urlsplit(url)
    if parts.scheme != "https" or not parts.hostname:
        return None
    return url


def _interleave_sub_hits(per_sub_lists: list[list[RecallHit]], limit: int) -> list[RecallHit]:
    """将多个子问题的召回结果按名次交替合并并去重，同时汇总各条命中的子问题编号。"""
    merged: list[RecallHit] = []
    by_id: dict[str, RecallHit] = {}
    max_len = max((len(lst) for lst in per_sub_lists), default=0)
    for pos in range(max_len):
        for lst in per_sub_lists:
            if pos >= len(lst):
                continue
            hit = lst[pos]
            existing = by_id.get(hit.chunk_id)
            if existing is not None:
                existing.sub_query_indices |= hit.sub_query_indices
                if hit.score > existing.score:
                    existing.score = hit.score
            elif len(merged) < limit:
                copied = RecallHit(
                    chunk_id=hit.chunk_id,
                    version_id=hit.version_id,
                    score=hit.score,
                    rank=len(merged) + 1,
                    sub_query_indices=set(hit.sub_query_indices),
                )
                merged.append(copied)
                by_id[hit.chunk_id] = copied
    return merged


def _filter_and_rerank_branch(hits: list[RecallHit], resolved_by_id: dict[str, dict]) -> list[RecallHit]:
    """保留经 Spring Boot 复核通过的有效候选，并重编分支内部连续名次。"""
    valid: list[RecallHit] = []
    seen: set[str] = set()
    for hit in hits:
        if hit.chunk_id in resolved_by_id and hit.chunk_id not in seen:
            seen.add(hit.chunk_id)
            valid.append(RecallHit(
                chunk_id=hit.chunk_id,
                version_id=hit.version_id,
                score=hit.score,
                rank=len(valid) + 1,
                sub_query_indices=set(hit.sub_query_indices),
            ))
    return valid


def _stage_view(stage: str, result: dict) -> dict:
    """将单路召回内部结果转换为便于管理端展示的阶段摘要。"""
    return {
        "stage": stage,
        "status": result["status"],
        "note": result["note"],
        "elapsedMs": result["elapsedMs"],
        "hitCount": len(result["hits"]),
        "items": [
            {
                "chunkId": hit.chunk_id,
                "versionId": hit.version_id,
                "rank": hit.rank,
                "score": hit.score,
            }
            for hit in result["hits"]
        ],
    }


def _stable_chunk_key(chunk_id: str) -> tuple[int, str]:
    """提供确定性同分排序键，优先按数值主键升序排列。"""
    return (int(chunk_id), chunk_id) if chunk_id.isdigit() else (10**18, chunk_id)


def _ms(start: float) -> int:
    """计算从给定起始时刻至今的耗时毫秒数。"""
    return int(round((time.perf_counter() - start) * 1000))
