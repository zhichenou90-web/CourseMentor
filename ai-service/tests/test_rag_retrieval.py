"""验证 KB-11 融合配额、前 6 保护、等权 RRF 补位、比较题拆分子问题覆盖及权限过滤规则。"""

import asyncio
from unittest.mock import patch

from app import rag_retrieval
from app.rag_retrieval import (
    RecallHit,
    fuse_candidates,
    run_retrieval_pipeline,
    select_final_evidence,
    split_sub_queries,
)


def _resolved(ids: list[str]) -> dict[str, dict]:
    """构造模拟 Spring Boot 复核通过的证据字典。"""
    return {
        cid: {
            "chunkId": cid,
            "documentVersionId": "10",
            "title": f"切片 {cid}",
            "content": f"正文 {cid}",
            "externalTextAllowed": True,
        }
        for cid in ids
    }


def test_fusion_no_overlap_protects_top6_and_fills_rrf_to_16() -> None:
    """验证两路无重合（共 20 条）时裁剪至 16 条，保护两路前 6 名并按 RRF 补足余下 4 位。"""
    bm25 = [RecallHit(str(i), "10", 10.0 - i * 0.5, i, {0}) for i in range(1, 11)]
    vec = [RecallHit(str(100 + i), "10", 0.99 - i * 0.02, i, {0}) for i in range(1, 11)]
    resolved = _resolved([h.chunk_id for h in bm25 + vec])

    fused = fuse_candidates(bm25, vec, resolved)
    assert len(fused) == 16
    ids = [item.chunk_id for item in fused]
    assert len(set(ids)) == 16
    # 两路各自前 6 名必须全部入选
    for idx in range(1, 7):
        assert str(idx) in ids
        assert str(100 + idx) in ids
    # 其余 4 位为两路第 7、8 名
    assert set(ids[12:]) == {"7", "107", "8", "108"}


def test_fusion_overlap_3_and_5_and_single_branch() -> None:
    """验证重合 3 条（17 选 16）、重合 5 条（15 全保留）及单路为空（最多 10 条）。"""
    # 重合 3 条：1..10 与 1..3 + 21..27
    bm25 = [RecallHit(str(i), "10", 10.0 - i * 0.5, i, {0}) for i in range(1, 11)]
    vec_3 = [RecallHit(str(i), "10", 0.95 - i * 0.01, i, {0}) for i in range(1, 4)] + [
        RecallHit(str(20 + i), "10", 0.85 - i * 0.01, i + 3, {0}) for i in range(1, 8)
    ]
    fused_3 = fuse_candidates(bm25, vec_3, _resolved([h.chunk_id for h in bm25 + vec_3]))
    assert len(fused_3) == 16
    assert len({item.chunk_id for item in fused_3}) == 16

    # 重合 5 条：1..10 与 1..5 + 31..35 -> 15 条全保留
    vec_5 = [RecallHit(str(i), "10", 0.95 - i * 0.01, i, {0}) for i in range(1, 6)] + [
        RecallHit(str(30 + i), "10", 0.85 - i * 0.01, i + 5, {0}) for i in range(1, 6)
    ]
    fused_5 = fuse_candidates(bm25, vec_5, _resolved([h.chunk_id for h in bm25 + vec_5]))
    assert len(fused_5) == 15
    # 双路共同命中的 1 号切片 RRF 最高，应排首位
    assert fused_5[0].chunk_id == "1"

    # 单路为空：只返回另一路最多 10 条
    fused_single = fuse_candidates(bm25, [], _resolved([h.chunk_id for h in bm25]))
    assert len(fused_single) == 10


def test_fusion_filters_invalid_before_top6_and_covers_compare_subqueries() -> None:
    """验证先过滤失效切片再重排前 6 名，且比较题拆题并确保双侧子问题保底覆盖。"""
    subs = split_sub_queries("比较顺序表和单链表插入操作的区别？")
    assert len(subs) == 2
    assert "顺序表" in subs[0] and "单链表" in subs[1]

    # 1 号失效（不在 resolved 中），2..10 为子问题 0，201 为子问题 1 唯一命中且在尾部
    bm25 = [RecallHit(str(i), "10", 10.0 - i * 0.4, i, {0}) for i in range(1, 10)] + [
        RecallHit("201", "10", 1.0, 10, {1})
    ]
    vec = [RecallHit(str(100 + i), "10", 0.95 - i * 0.03, i, {0}) for i in range(1, 11)]
    valid_ids = [h.chunk_id for h in bm25 + vec if h.chunk_id != "1"]
    fused = fuse_candidates(bm25, vec, _resolved(valid_ids), sub_query_count=2)

    assert len(fused) == 16
    assert all(item.chunk_id != "1" for item in fused)
    # 201 虽在 BM25 第 10 名，但作为子问题 1 唯一命中必须被保底纳入
    assert any(item.chunk_id == "201" for item in fused)

    # 最终 Top-4 证据必须同时覆盖子问题 0 与子问题 1
    top4 = select_final_evidence(fused, sub_query_count=2, limit=4)
    assert len(top4) == 4
    covered = set().union(*(item.sub_query_indices for item in top4))
    assert covered == {0, 1}


def test_pipeline_returns_unavailable_when_both_recalls_fail_or_skip() -> None:
    """验证 BM25 失败且向量路也失败/未就绪时，管线返回 RETRIEVAL_UNAVAILABLE 而非误报无依据。"""

    class _FakeResp:
        """模拟 Spring Boot retrieval-scope 成功响应。"""

        def raise_for_status(self) -> None:
            """空实现，代表 HTTP 200。"""

        def json(self) -> dict:
            """返回含 1 份已授权资料版本的检索范围。"""
            return {
                "data": {
                    "courseId": "10",
                    "scopeRevision": "rev-1",
                    "publishedVersions": [{
                        "documentId": "1",
                        "versionId": "2",
                        "documentTitle": "数据结构",
                        "indexBuildId": "3-1",
                        "externalTextProcessingAllowed": True,
                        "externalImageProcessingAllowed": False,
                    }],
                }
            }

    class _FakeClient:
        """模拟 httpx.AsyncClient 上下文管理器。"""

        def __init__(self, *args, **kwargs) -> None:
            """初始化桩客户端。"""

        async def __aenter__(self):
            """进入异步上下文。"""
            return self

        async def __aexit__(self, exc_type, exc, tb) -> None:
            """退出异步上下文。"""

        async def get(self, url: str, params=None) -> _FakeResp:
            """拦截 retrieval-scope 请求。"""
            return _FakeResp()

    async def _bm25_failed(*args, **kwargs) -> dict:
        return {"status": "FAILED", "note": "boom", "hits": [], "elapsedMs": 1}

    async def _vec_failed(*args, **kwargs) -> dict:
        return {"status": "FAILED", "note": "chroma boom", "hits": [], "elapsedMs": 1}

    with (
        patch.object(rag_retrieval.httpx, "AsyncClient", _FakeClient),
        patch.object(rag_retrieval, "_recall_bm25", _bm25_failed),
        patch.object(rag_retrieval, "_recall_vector", _vec_failed),
    ):
        res = asyncio.run(run_retrieval_pipeline(
            execution_id="exec-1",
            execution_token="a" * 64,
            request_id="req-unavail-1",
            query="什么是单链表？",
        ))
    assert res["outcome"] == "RETRIEVAL_UNAVAILABLE"
    assert res["evidence"] == []


def test_bm25_cache_preserves_different_chapter_scopes_and_forwards_chapter_id() -> None:
    """验证同课全课检索与单章检索交替时互不淘汰对方 BM25 缓存，且拉取语料正确透传 chapterId。"""
    rag_retrieval._bm25_cache.clear()
    rag_retrieval._bm25_locks.clear()
    recorded_params: list[dict] = []

    class _FakeResp:
        def __init__(self, payload: dict) -> None:
            """保存伪造 HTTP 响应载荷。"""
            self._payload = payload

        def raise_for_status(self) -> None:
            """模拟正常 2xx 响应无异常。"""

        def json(self) -> dict:
            """返回解析后的 JSON 字典。"""
            return self._payload

    class _FakeBackend:
        async def get(self, url: str, params: dict | None = None):
            """记录拉取切片请求参数并返回对应测试语料。"""
            recorded_params.append({"url": url, "params": dict(params or {})})
            ch = (params or {}).get("chapterId")
            return _FakeResp({
                "data": {
                    "items": [{
                        "chunkId": "101" if not ch else "202",
                        "documentVersionId": "10",
                        "title": "线性表" if not ch else "栈",
                        "content": "顺序表与单链表" if not ch else "后进先出栈",
                    }],
                    "nextCursor": None,
                }
            })

    async def _run() -> None:
        backend = _FakeBackend()
        await rag_retrieval._load_bm25_corpus(backend, "/internal/v1/executions/e1", "10", "rev-full", chapter_id=None)
        await rag_retrieval._load_bm25_corpus(backend, "/internal/v1/executions/e1", "10", "rev-ch1", chapter_id="1")
        # 全课缓存仍应保留在内存中，再次读取不会发新 HTTP 请求
        cached_full = await rag_retrieval._load_bm25_corpus(backend, "/internal/v1/executions/e1", "10", "rev-full", chapter_id=None)
        assert cached_full.items[0]["chunkId"] == "101"

    asyncio.run(_run())
    assert len(recorded_params) == 2
    assert "chapterId" not in recorded_params[0]["params"]
    assert recorded_params[1]["params"].get("chapterId") == "1"
    assert ("10", "rev-full") in rag_retrieval._bm25_cache
    assert ("10", "rev-ch1") in rag_retrieval._bm25_cache


def test_default_evidence_limit_expanded_to_six() -> None:
    """验证生成阶段的默认证据保留上限已提升至 6 条，以覆盖跨页复杂度与总结段。"""
    assert rag_retrieval.EVIDENCE_LIMIT == 6
    hits = [RecallHit(str(i), "10", 10.0 - i * 0.2, i, {0}) for i in range(1, 9)]
    fused = fuse_candidates(hits, [], _resolved([h.chunk_id for h in hits]))
    selected = select_final_evidence(fused, sub_query_count=1)
    assert len(selected) == 6
    assert [item.chunk_id for item in selected] == ["1", "2", "3", "4", "5", "6"]
