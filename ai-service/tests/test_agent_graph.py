"""验证 M4 LangGraph 固定意图路由、防幻觉、学情分析降级、即时练习结构校验与滚动摘要生成。"""

import asyncio
import json

from app.agent_graph import AgentDeps, run_agent_execution, validate_practice_json


def _base_payload(text: str, *, history: dict | None = None, practice_ref: dict | None = None, selected: str | None = None) -> dict:
    """构造测试用可信上下文与学生输入载荷。"""
    return {
        "context": {
            "executionId": "exec-test-1",
            "entry": "CHAT",
            "courseId": "10",
            "actorRole": "STUDENT",
            "chapterId": None,
            "knowledgePointId": None,
            "allowedTools": [
                "retrieval_scope",
                "retrieval_chunks",
                "evidence_resolution",
                "evidence_images",
                "course_outline",
                "learning_statistics",
                "wrong_question_summaries",
                "conversation_messages",
            ],
            "scopeRevision": "rev-1",
        },
        "conversationId": "100",
        "questionMessageId": "200",
        "input": {
            "text": text,
            "chapterId": None,
            "practiceRef": practice_ref,
            "selectedOptionKey": selected,
        },
        "history": history or {"summaryText": None, "throughSeqNo": None, "recentMessages": []},
    }


def _sample_rag(rerank_score: float = 0.92, bm25_hits: int = 2) -> dict:
    """构造可控的 RAG 检索返回样本。"""
    return {
        "outcome": "MATCHED",
        "stages": [
            {"stage": "bm25", "status": "OK", "hitCount": bm25_hits},
            {"stage": "vector", "status": "OK", "hitCount": 2},
            {"stage": "rerank", "status": "OK"},
        ],
        "evidence": [
            {
                "evidenceNo": "E1",
                "chunkId": "501",
                "documentId": "11",
                "documentVersionId": "21",
                "documentTitle": "数据结构讲义",
                "title": "单链表插入复杂度",
                "kind": "TEXT",
                "content": "已知前驱指针时单链表插入新结点的时间复杂度为 O(1)，按位序查找为 O(n)。",
                "pdfPageFrom": 2,
                "pdfPageTo": 2,
                "printedPageLabel": "24",
                "assetId": None,
                "externalTextAllowed": True,
                "externalImageAllowed": False,
                "rerankScore": rerank_score,
            }
        ],
    }


def _stub_deps(**overrides) -> AgentDeps:
    """生成带默认安全空实现的 AgentDeps 替身。"""
    async def _retrieve(query: str, chapter_id: str | None) -> dict:
        return _sample_rag()

    async def _stats() -> dict:
        return {
            "courseId": "10",
            "from": None,
            "to": None,
            "validAttempts": 2,
            "correctCount": 1,
            "wrongCount": 1,
            "accuracy": 0.5,
            "knowledgePoints": [
                {"knowledgePointId": "7", "title": "单链表", "validAttempts": 2, "wrongCount": 1, "sampleStatus": "LOW_SAMPLE"}
            ],
        }

    async def _wrongs(limit: int = 10) -> list[dict]:
        return [{"questionId": "88", "knowledgePointTitle": "单链表", "wrongCount": 1, "stemPreview": "单链表插入复杂度"}]

    async def _outline(chapter_id: str | None = None) -> list[dict]:
        return []

    async def _msg(message_id: str) -> dict | None:
        return None

    async def _img(asset_id: str) -> bytes | None:
        return None

    async def _chat(*, prompt: str, system: str, images_b64: list[str]) -> str:
        if "只输出唯一英文枚举名" in prompt:
            return "course_qa"
        if "更新滚动摘要" in prompt:
            return "讨论了顺序表与单链表复杂度。"
        return "根据 [E1]，单链表已知前驱时插入为 O(1)。"

    defaults = {
        "retrieve": _retrieve,
        "get_stats": _stats,
        "get_wrongs": _wrongs,
        "get_outline": _outline,
        "get_message": _msg,
        "get_evidence_image": _img,
        "chat_complete": _chat,
    }
    defaults.update(overrides)
    return AgentDeps(**defaults)


def test_course_qa_and_insufficient_evidence_guard() -> None:
    """验证课程问答不调用个人工具，以及低重排分零 BM25 时拒绝对无答案问题编造引用。"""
    stats_called = False

    async def _stats() -> dict:
        nonlocal stats_called
        stats_called = True
        return {}

    res_ok = asyncio.run(run_agent_execution(
        payload=_base_payload("单链表已知前驱指针插入的时间复杂度是多少？"),
        execution_token="a" * 64,
        request_id="req-1",
        deps=_stub_deps(get_stats=_stats),
    ))
    assert res_ok["intent"] == "course_qa"
    assert res_ok["outcome"] == "ANSWERED"
    assert not stats_called
    assert len(res_ok["evidenceRefs"]) == 1 and res_ok["evidenceRefs"][0]["chunkId"] == "501"

    # 无答案低分（rerank=0.16, bm25=0）必须判定 INSUFFICIENT_EVIDENCE 且零引用
    async def _low_rag(query: str, chapter_id: str | None) -> dict:
        return _sample_rag(rerank_score=0.16, bm25_hits=0)

    res_low = asyncio.run(run_agent_execution(
        payload=_base_payload("TCP 三次握手为什么不能改成两次？"),
        execution_token="a" * 64,
        request_id="req-2",
        deps=_stub_deps(retrieve=_low_rag),
    ))
    assert res_low["outcome"] == "INSUFFICIENT_EVIDENCE"
    assert res_low["evidenceRefs"] == []


def test_learning_analysis_empty_and_mixed_partial_degradation() -> None:
    """验证零练习记录返回 INSUFFICIENT_LEARNING_DATA，以及混合意图下学情工具失败时保留课程答疑返回 PARTIAL。"""
    async def _empty_stats() -> dict:
        return {"validAttempts": 0, "correctCount": 0, "wrongCount": 0, "accuracy": None, "knowledgePoints": []}

    async def _empty_wrongs(limit: int = 10) -> list[dict]:
        return []

    res_empty = asyncio.run(run_agent_execution(
        payload=_base_payload("我最近这门课学得怎么样？"),
        execution_token="a" * 64,
        request_id="req-3",
        deps=_stub_deps(get_stats=_empty_stats, get_wrongs=_empty_wrongs),
    ))
    assert res_empty["intent"] == "learning_analysis"
    assert res_empty["outcome"] == "INSUFFICIENT_LEARNING_DATA"

    async def _boom_stats() -> dict:
        raise RuntimeError("stats down")

    res_mixed = asyncio.run(run_agent_execution(
        payload=_base_payload("我最近单链表错得多，能顺便讲讲单链表插入原理吗？"),
        execution_token="a" * 64,
        request_id="req-4",
        deps=_stub_deps(get_stats=_boom_stats),
    ))
    assert res_mixed["intent"] == "mixed_help"
    assert res_mixed["outcome"] == "PARTIAL"
    assert len(res_mixed["evidenceRefs"]) == 1


def test_practice_generation_retry_validation_and_review() -> None:
    """验证 AI 即时练习结构校验拦截、自动修正重试，以及同会话原题作答程序比对。"""
    # 直接测试结构校验拦截重复选项和越界答案
    bad_pq, err = validate_practice_json(
        json.dumps({
            "stem": "题干",
            "options": [{"key": "A", "text": "O(1)"}, {"key": "B", "text": "O(1)"}],
            "referenceOptionKey": "A",
            "explanation": "解析",
        }),
        {"E1"},
    )
    assert bad_pq is None and "重复" in err

    # 第 1 次模型返回损坏 JSON，第 2 次修正后应通过校验并返回标准即时题
    calls = {"n": 0}

    async def _chat_retry(*, prompt: str, system: str, images_b64: list[str]) -> str:
        calls["n"] += 1
        if calls["n"] == 1:
            return "not-json"
        return json.dumps({
            "stem": "已知前驱指针时，在单链表插入结点的时间复杂度是？",
            "options": [
                {"key": "A", "text": "O(1)"},
                {"key": "B", "text": "O(n)"},
                {"key": "C", "text": "O(log n)"},
            ],
            "referenceOptionKey": "A",
            "explanation": "只需修改前后指针。",
            "difficulty": "EASY",
            "citationIds": ["E1", "E999"],
        }, ensure_ascii=False)

    res_gen = asyncio.run(run_agent_execution(
        payload=_base_payload("请给我出一道单链表的单选题"),
        execution_token="a" * 64,
        request_id="req-5",
        deps=_stub_deps(chat_complete=_chat_retry),
    ))
    assert res_gen["intent"] == "practice_generation"
    assert res_gen["outcome"] == "ANSWERED"
    assert calls["n"] == 2
    assert len(res_gen["practiceQuestions"]) == 1
    assert res_gen["practiceQuestions"][0]["citationIds"] == ["E1"]

    # 测试同会话作答点评（模拟模型故障降级，仍应按程序准确核对参考答案 A）
    saved_pq = res_gen["practiceQuestions"][0]

    async def _get_msg(message_id: str) -> dict | None:
        return {"messageId": message_id, "practiceQuestions": [saved_pq]}

    async def _chat_fail(*, prompt: str, system: str, images_b64: list[str]) -> str:
        raise RuntimeError("llm unavailable")

    res_rev = asyncio.run(run_agent_execution(
        payload=_base_payload(
            "这题我选 B",
            practice_ref={"messageId": "999", "questionNo": 1},
            selected="B",
        ),
        execution_token="a" * 64,
        request_id="req-6",
        deps=_stub_deps(get_message=_get_msg, chat_complete=_chat_fail),
    ))
    assert res_rev["intent"] == "practice_review"
    assert res_rev["outcome"] == "ANSWERED"
    assert "B" in res_rev["answer"] and "A" in res_rev["answer"]


def test_rolling_summary_candidate_advances_boundary() -> None:
    """验证超过近期原文阈值时生成向前推进的滚动摘要候选，并保留近期原文。"""
    recent = [
        {"messageId": str(i), "seqNo": i, "speaker": "STUDENT" if i % 2 else "ASSISTANT", "content": f"第 {i} 条消息"}
        for i in range(1, 9)
    ]
    res = asyncio.run(run_agent_execution(
        payload=_base_payload("进入正式练习", history={"summaryText": None, "throughSeqNo": None, "recentMessages": recent}),
        execution_token="a" * 64,
        request_id="req-7",
        deps=_stub_deps(),
    ))
    assert res["intent"] == "action_guidance"
    cand = res["summaryCandidate"]
    assert cand is not None
    assert cand["oldThroughSeqNo"] is None
    assert cand["newThroughSeqNo"] == 4
    assert len(cand["summaryText"]) > 0


def test_plan_draft_entry_validation_and_fallback() -> None:
    """验证 PLAN_DRAFT 直达入口能过滤跨课非法知识点，并在模型故障时退回确定性课程目录草案。"""
    async def _outline(chapter_id: str | None = None) -> list[dict]:
        return [{
            "chapterId": "1",
            "title": "线性表",
            "sortOrder": 1,
            "knowledgePoints": [
                {"knowledgePointId": "7", "title": "单链表"},
                {"knowledgePointId": "8", "title": "顺序表"},
            ],
        }]

    async def _plan_summary() -> dict:
        return {"courseId": "10", "activePlan": None}

    async def _chat_plan(*, prompt: str, system: str, images_b64: list[str]) -> str:
        return json.dumps({
            "title": "线性表巩固计划",
            "tasks": [
                {"title": "复习单链表插入", "scheduledDate": "2026-11-26", "estimatedMinutes": 35, "knowledgePointId": "7"},
                {"title": "跨课非法知识点应被清空", "scheduledDate": "2026-11-27", "estimatedMinutes": 30, "knowledgePointId": "9999"},
            ],
        }, ensure_ascii=False)

    payload = {
        "context": {
            "executionId": "exec-plan-1",
            "entry": "PLAN_DRAFT",
            "courseId": "10",
            "actorRole": "STUDENT",
            "allowedTools": ["course_outline", "learning_statistics", "wrong_question_summaries", "plan_summary"],
            "scopeRevision": "plan-draft",
        },
        "input": {"focus": "单链表", "startDate": "2026-11-26", "endDate": "2026-12-02", "availableMinutesPerDay": 45},
    }
    res = asyncio.run(run_agent_execution(
        payload=payload,
        execution_token="a" * 64,
        request_id="req-plan-1",
        deps=_stub_deps(get_outline=_outline, get_plan_summary=_plan_summary, chat_complete=_chat_plan),
    ))
    assert res["intent"] == "plan_draft"
    assert res["planDraft"] is not None
    tasks = res["planDraft"]["tasks"]
    assert tasks[0]["knowledgePointId"] == "7"
    assert tasks[1]["knowledgePointId"] is None  # 非当前课程目录的知识点必须被置空

    async def _chat_fail(*, prompt: str, system: str, images_b64: list[str]) -> str:
        raise RuntimeError("llm down")

    res_fb = asyncio.run(run_agent_execution(
        payload=payload,
        execution_token="a" * 64,
        request_id="req-plan-2",
        deps=_stub_deps(get_outline=_outline, get_plan_summary=_plan_summary, chat_complete=_chat_fail),
    ))
    assert res_fb["planDraft"] is not None and len(res_fb["planDraft"]["tasks"]) >= 2


def test_external_text_blocked_unavailable_and_rerank_skip_guard() -> None:
    """验证未授权文本拦截不外发教材正文给 LLM、检索不可用区分及跳过重排低相似度向量兜底拒答。"""
    answer_prompts: list[str] = []

    async def _track_chat(*, prompt: str, system: str, images_b64: list[str]) -> str:
        if "只输出唯一英文枚举名" in prompt:
            return "course_qa"
        answer_prompts.append(prompt)
        return "不应被调用"

    # 1. externalTextAllowed=False 必须阻止文本外发，回答生成绝不调用 chat_complete
    async def _local_only_rag(query: str, chapter_id: str | None) -> dict:
        rag = _sample_rag(rerank_score=0.95)
        rag["evidence"][0]["externalTextAllowed"] = False
        return rag

    res_local = asyncio.run(run_agent_execution(
        payload=_base_payload("单链表插入复杂度是多少？"),
        execution_token="a" * 64,
        request_id="req-local-only",
        deps=_stub_deps(retrieve=_local_only_rag, chat_complete=_track_chat),
    ))
    assert not answer_prompts
    assert res_local["outcome"] == "INSUFFICIENT_EVIDENCE"
    assert res_local["evidenceRefs"] == []
    assert "第三方文本处理授权" in res_local["answer"]

    # 2. RETRIEVAL_UNAVAILABLE 必须返回服务暂不可用提示（PARTIAL）而非无依据
    async def _unavail_rag(query: str, chapter_id: str | None) -> dict:
        return {"outcome": "RETRIEVAL_UNAVAILABLE", "stages": [], "evidence": []}

    res_unavail = asyncio.run(run_agent_execution(
        payload=_base_payload("什么是顺序表？"),
        execution_token="a" * 64,
        request_id="req-unavail",
        deps=_stub_deps(retrieve=_unavail_rag, chat_complete=_track_chat),
    ))
    assert not answer_prompts
    assert res_unavail["outcome"] == "PARTIAL"
    assert "暂不可用" in res_unavail["answer"]

    # 3. 单候选跳过重排（rerank=SKIPPED）且 BM25 零命中、向量分仅 0.30 时必须触发拒答
    async def _skip_low_vec_rag(query: str, chapter_id: str | None) -> dict:
        return {
            "outcome": "MATCHED",
            "stages": [
                {"stage": "bm25", "status": "OK", "hitCount": 0},
                {"stage": "vector", "status": "OK", "hitCount": 1},
                {"stage": "rerank", "status": "SKIPPED"},
            ],
            "evidence": [{
                "evidenceNo": "E1",
                "chunkId": "501",
                "documentId": "11",
                "documentVersionId": "21",
                "documentTitle": "数据结构讲义",
                "title": "无关切片",
                "kind": "TEXT",
                "content": "线性表的顺序存储地址连续。",
                "pdfPageFrom": 1,
                "pdfPageTo": 1,
                "externalTextAllowed": True,
                "externalImageAllowed": False,
                "bm25Rank": None,
                "vectorRank": 1,
                "vectorScore": 0.30,
                "rerankScore": None,
            }],
        }

    res_skip = asyncio.run(run_agent_execution(
        payload=_base_payload("红黑树删除修复情况？"),
        execution_token="a" * 64,
        request_id="req-skip-low",
        deps=_stub_deps(retrieve=_skip_low_vec_rag, chat_complete=_track_chat),
    ))
    assert not answer_prompts
    assert res_skip["outcome"] == "INSUFFICIENT_EVIDENCE"
    assert res_skip["evidenceRefs"] == []


def test_p1_review_lock_citation_sanitize_summary_boundary_and_referential_rewrite() -> None:
    """验证 P1 边界加固：程序判分置顶防推翻、越界引用清洗、不伪造 E1、奇数半轮不切摘要、追问改写与非法分钟防 500。"""
    # 1. validate_practice_json 对无效 citationIds 拒绝通过，不再静默伪造 E1
    no_cite_pq, err = validate_practice_json(
        json.dumps({
            "stem": "以下关于栈的说法正确的是？",
            "options": [{"key": "A", "text": "后进先出"}, {"key": "B", "text": "先进先出"}],
            "referenceOptionKey": "A",
            "explanation": "栈遵循 LIFO。",
            "citationIds": ["E99"],
        }, ensure_ascii=False),
        {"E1"},
    )
    assert no_cite_pq is None and "依据编号" in err

    # 2. 即时题点评中程序判分结论强制置顶，不被 LLM 回复篡改；同时清洗回答中越界 [E9]
    saved_pq = {
        "questionNo": 1,
        "stem": "栈的原则是？",
        "options": [{"key": "A", "text": "LIFO"}, {"key": "B", "text": "FIFO"}],
        "referenceOptionKey": "A",
        "explanation": "后进先出。",
    }

    async def _get_msg(message_id: str) -> dict | None:
        return {"messageId": message_id, "practiceQuestions": [saved_pq]}

    async def _hostile_chat(*, prompt: str, system: str, images_b64: list[str]) -> str:
        if "只输出唯一英文枚举名" in prompt:
            return "course_qa"
        if "程序判定结论" in prompt:
            return "其实你选 B 也算对（模型试图推翻）"
        return "根据 [E1] 和捏造出处 [E9]，单链表已知前驱插入为 O(1)。"

    res_rev = asyncio.run(run_agent_execution(
        payload=_base_payload("我选 B", practice_ref={"messageId": "99", "questionNo": 1}, selected="B"),
        execution_token="a" * 64,
        request_id="req-p1-rev",
        deps=_stub_deps(get_message=_get_msg, chat_complete=_hostile_chat),
    ))
    assert res_rev["answer"].startswith("你选择了 **B**，但本题参考答案为 **A**，回答有误。")

    # 3. 越界 [E9] 清洗 + 含代词短追问改写检索词
    captured_queries: list[str] = []

    async def _track_retrieve(query: str, chapter_id: str | None) -> dict:
        captured_queries.append(query)
        return _sample_rag()

    res_qa = asyncio.run(run_agent_execution(
        payload=_base_payload(
            "它为什么是 O(1)？",
            history={
                "summaryText": None,
                "throughSeqNo": None,
                "recentMessages": [{"messageId": "1", "seqNo": 1, "speaker": "STUDENT", "content": "单链表已知前驱节点插入"}],
            },
        ),
        execution_token="a" * 64,
        request_id="req-p1-rewrite",
        deps=_stub_deps(retrieve=_track_retrieve, chat_complete=_hostile_chat),
    ))
    assert "[E1]" in res_qa["answer"]
    assert "[E9]" not in res_qa["answer"]
    assert captured_queries and "单链表" in captured_queries[0]

    # 4. 奇数条历史消息时滚动摘要不半轮切断在 STUDENT 上（第 1..5 条中切至第 4 条 ASSISTANT）
    odd_recent = [
        {"messageId": str(i), "seqNo": i, "speaker": "STUDENT" if i % 2 else "ASSISTANT", "content": f"内容 {i}"}
        for i in range(1, 10)
    ]
    res_sum = asyncio.run(run_agent_execution(
        payload=_base_payload("进入正式练习", history={"summaryText": None, "throughSeqNo": None, "recentMessages": odd_recent}),
        execution_token="a" * 64,
        request_id="req-p1-odd-sum",
        deps=_stub_deps(),
    ))
    assert res_sum["summaryCandidate"] is not None
    assert res_sum["summaryCandidate"]["newThroughSeqNo"] == 4

    # 5. clarify 意图跳过摘要生成；PLAN_DRAFT 非法分钟数回退默认值不报 500
    res_clarify = asyncio.run(run_agent_execution(
        payload=_base_payload("嗯", history={"summaryText": None, "throughSeqNo": None, "recentMessages": odd_recent}),
        execution_token="a" * 64,
        request_id="req-p1-clarify",
        deps=_stub_deps(),
    ))
    assert res_clarify["intent"] == "clarify"
    assert res_clarify["summaryCandidate"] is None

    plan_payload = {
        "context": {
            "executionId": "exec-plan-bad-min",
            "entry": "PLAN_DRAFT",
            "courseId": "10",
            "actorRole": "STUDENT",
            "allowedTools": ["course_outline", "learning_statistics", "wrong_question_summaries", "plan_summary"],
            "scopeRevision": "rev-1",
        },
        "input": {"focus": "复习栈", "availableMinutesPerDay": "not-a-number"},
        "history": {},
    }
    res_plan = asyncio.run(run_agent_execution(
        payload=plan_payload,
        execution_token="a" * 64,
        request_id="req-p1-plan",
        deps=_stub_deps(),
    ))
    assert res_plan["planDraft"] is not None
    assert len(res_plan["planDraft"]["tasks"]) >= 1


def test_read_learning_data_executes_tools_in_parallel() -> None:
    """验证 PLAN_DRAFT 下 4 个只读学情工具通过 asyncio.gather 并行执行，且单工具失败不影响其余工具。"""
    import time

    started: dict[str, float] = {}

    async def _slow_stats() -> dict:
        started["stats"] = time.perf_counter()
        await asyncio.sleep(0.12)
        return {"validAttempts": 1, "correctCount": 1, "wrongCount": 0, "accuracy": 1.0, "knowledgePoints": []}

    async def _slow_wrongs(limit: int = 10) -> list[dict]:
        started["wrongs"] = time.perf_counter()
        await asyncio.sleep(0.12)
        return []

    async def _slow_outline(chapter_id: str | None = None) -> list[dict]:
        started["outline"] = time.perf_counter()
        await asyncio.sleep(0.12)
        return [{"chapterId": "1", "title": "第1章", "knowledgePoints": [{"knowledgePointId": "7", "title": "线性表"}]}]

    async def _failing_summary() -> dict:
        started["summary"] = time.perf_counter()
        await asyncio.sleep(0.12)
        raise RuntimeError("plan summary temporary error")

    plan_payload = {
        "context": {
            "executionId": "exec-plan-parallel",
            "entry": "PLAN_DRAFT",
            "courseId": "10",
            "actorRole": "STUDENT",
            "allowedTools": ["course_outline", "learning_statistics", "wrong_question_summaries", "plan_summary"],
            "scopeRevision": "rev-1",
        },
        "input": {"focus": "复习线性表"},
        "history": {},
    }
    t0 = time.perf_counter()
    res = asyncio.run(run_agent_execution(
        payload=plan_payload,
        execution_token="a" * 64,
        request_id="req-p2-parallel",
        deps=_stub_deps(
            get_stats=_slow_stats,
            get_wrongs=_slow_wrongs,
            get_outline=_slow_outline,
            get_plan_summary=_failing_summary,
        ),
    ))
    elapsed = time.perf_counter() - t0
    assert len(started) == 4
    # 若串行执行至少耗时 0.48s；并行应显著小于 0.35s
    assert elapsed < 0.35
    assert res["planDraft"] is not None
    assert len(res["planDraft"]["tasks"]) >= 1


def test_plan_practice_requires_questions_at_the_assigned_point():
    """缺题、无错题和其他知识点有题时，只安排可执行任务。"""
    from app.agent_graph import _align_plan_practice

    outline = [{"knowledgePoints": [{"knowledgePointId": "2", "publishedQuestionCount": 1}]}]
    tasks = [
        {"title": "完成正式练习", "knowledgePointId": "1"},
        {"title": "完成 5 道正式练习", "knowledgePointId": "2"},
        {"title": "复盘错题", "knowledgePointId": "2"},
    ]
    _align_plan_practice({"tasks": tasks}, outline, [])
    assert "正式练习" not in tasks[0]["title"]
    assert "1 道正式练习" in tasks[1]["title"]
    assert "错题" not in tasks[2]["title"]



def test_llm_intent_classifier_lists_all_allowed_intents() -> None:
    """验证受控意图分类提示词完整包含全部 9 个受支持意图，并能接受 plan_draft 与 practice_review。"""
    from app.agent_graph import ALLOWED_INTENTS, _classify_intent_with_llm

    captured: list[str] = []

    async def _fake_chat(*, prompt: str, system: str, images_b64: list[str]) -> str:
        captured.append(prompt)
        return "plan_draft"

    deps = _stub_deps(chat_complete=_fake_chat)
    intent = asyncio.run(_classify_intent_with_llm(deps, "下周复习一下图和查找"))
    assert intent == "plan_draft"
    assert len(captured) == 1
    for allowed in ALLOWED_INTENTS:
        assert f"- {allowed}:" in captured[0]


def test_user_preferences_inject_style_instruction_into_answer_prompt() -> None:
    """验证学生的学习目标与 AI 讲解风格偏好会注入回答提示词中，同时保留默认均衡空开销。"""
    from app.agent_graph import _build_answer_prompt, _build_style_instruction

    assert _build_style_instruction({"userPreferences": {"aiAnswerStyle": "BALANCED", "learningGoal": "COURSE_STUDY"}}) == ""
    hint = _build_style_instruction({"userPreferences": {"aiAnswerStyle": "CONCISE", "learningGoal": "EXAM_408"}})
    assert "精炼的分点总结" in hint
    assert "考研 408" in hint

    prompt = _build_answer_prompt({
        "normalized_query": "什么是虚拟内存？",
        "user_input": {"userPreferences": {"aiAnswerStyle": "INTUITIVE", "learningGoal": "INTERVIEW"}},
        "history": {},
        "evidence_items": [],
        "intent": "course_qa",
    })
    assert "【学习者个性化偏好】" in prompt
    assert "直观" in prompt and "技术面试求职" in prompt


def test_evidence_location_formatting_respects_source_format() -> None:
    """验证问答与出题提示词能按原件格式展示来源（Markdown 显示小节标题而非 PDF 页码）。"""
    from app.agent_graph import _build_answer_prompt, _build_practice_prompt, _format_evidence_location

    md_ev = {
        "evidenceNo": "E1",
        "documentTitle": "Python 程序设计基础",
        "sourceFormat": "MD",
        "title": "第5章 函数与作用域 / 5.3 变量作用域与 LEGB 查找规则",
        "content": "global 用于全局作用域绑定，nonlocal 用于外层闭包作用域绑定。",
        "pdfPageFrom": 1,
        "externalTextAllowed": True,
    }
    pdf_ev = {
        "evidenceNo": "E2",
        "documentTitle": "数据结构讲义",
        "sourceFormat": "PDF",
        "title": "3.4 循环队列",
        "content": "循环队列队满条件。",
        "pdfPageFrom": 12,
        "printedPageLabel": "8",
        "externalTextAllowed": True,
    }
    assert _format_evidence_location(md_ev) == "小节：第5章 函数与作用域 / 5.3 变量作用域与 LEGB 查找规则"
    assert _format_evidence_location(pdf_ev) == "PDF 第 12 页（书页 8）"
    assert _format_evidence_location({"sourceFormat": "IMAGE", "pdfPageFrom": 1}) == "图片原件"
    assert _format_evidence_location({"sourceFormat": "PPTX", "pdfPageFrom": 5}) == "幻灯片第 5 页"

    answer_prompt = _build_answer_prompt({
        "normalized_query": "global 和 nonlocal 有什么区别？",
        "user_input": {},
        "history": {},
        "evidence_items": [md_ev],
        "intent": "course_qa",
    })
    assert "小节：第5章 函数与作用域 / 5.3 变量作用域与 LEGB 查找规则" in answer_prompt
    assert "PDF 第 1 页" not in answer_prompt

    practice_prompt = _build_practice_prompt({
        "normalized_query": "出题",
        "evidence_items": [md_ev],
        "intent": "practice_generation",
    })
    assert "小节：第5章 函数与作用域 / 5.3 变量作用域与 LEGB 查找规则" in practice_prompt
    assert "PDF 第 1 页" not in practice_prompt
