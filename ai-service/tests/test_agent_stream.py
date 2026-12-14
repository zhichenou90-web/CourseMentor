"""验证 LangGraph 流式 AI 执行依次发出 status、delta 增量与最终 result 权威结果。"""

import asyncio
import unittest

from app.agent_graph import AgentDeps, stream_agent_execution


class AgentStreamTests(unittest.TestCase):
    """覆盖课程问答分支流式增量推送与最终结果结构一致性测试。"""

    def test_course_qa_streams_status_deltas_and_final_result(self) -> None:
        """课程问答流式执行应依次产出 retrieving/generating 状态、多段 delta 与含引用的最终 result。"""

        async def fake_retrieve(query: str, chapter_id: str | None) -> dict:
            """模拟返回两条已授权课程证据。"""
            return {
                "outcome": "RETRIEVED",
                "evidence": [
                    {
                        "evidenceNo": "E1",
                        "documentVersionId": "2",
                        "chunkId": "101",
                        "documentTitle": "数据结构",
                        "pdfPageFrom": 31,
                        "pdfPageTo": 32,
                        "title": "顺序表",
                        "content": "顺序表按位随机存取时间复杂度为 O(1)，插入平均移动 n/2 个元素。",
                        "externalTextAllowed": True,
                        "externalImageAllowed": False,
                        "assetId": None,
                    }
                ],
                "topRerankScore": 0.91,
                "topVectorScore": 0.85,
            }

        async def fake_chat_stream(*, prompt: str, system: str, images_b64: list[str], on_delta) -> str:
            """模拟模型逐块流式吐出增量，并在末尾包含越界编号用于测试最终清洗。"""
            pieces = ["顺序表按位存取复杂度为 ", "$O(1)$ [E1]", "，插入操作平均复杂度为 $O(n)$ [E99]。"]
            for p in pieces:
                await on_delta(p)
            return "".join(pieces)

        async def unused(*_args, **_kwargs):
            """未在本分支调用的桩函数。"""
            return {}

        deps = AgentDeps(
            retrieve=fake_retrieve,
            get_stats=unused,
            get_wrongs=unused,
            get_outline=unused,
            get_message=unused,
            get_evidence_image=unused,
            chat_complete=unused,
            chat_stream=fake_chat_stream,
        )

        payload = {
            "context": {
                "executionId": "exec-stream-1",
                "entry": "CHAT",
                "courseId": "1",
                "actorRole": "STUDENT",
                "chapterId": None,
                "allowedTools": ["retrieval_scope", "retrieval_chunks"],
                "scopeRevision": "rev-1",
            },
            "conversationId": "7",
            "questionMessageId": "15",
            "input": {"text": "请解释顺序表的访问与插入时间复杂度区别"},
            "history": {"summaryText": None, "recentMessages": []},
        }

        async def _collect():
            events = []
            async for ev, data in stream_agent_execution(
                payload=payload,
                execution_token="a" * 64,
                request_id="req-stream-1",
                deps=deps,
            ):
                events.append((ev, data))
            return events

        events = asyncio.run(_collect())
        names = [ev for ev, _ in events]
        self.assertIn("status", names)
        deltas = [data["text"] for ev, data in events if ev == "delta"]
        self.assertEqual(len(deltas), 3)
        self.assertEqual(names[-1], "result")

        final_result = events[-1][1]
        self.assertEqual(final_result["outcome"], "ANSWERED")
        self.assertEqual(final_result["intent"], "course_qa")
        self.assertIn("[E1]", final_result["answer"])
        self.assertNotIn("[E99]", final_result["answer"])
        self.assertEqual(len(final_result["evidenceRefs"]), 1)
        self.assertEqual(final_result["evidenceRefs"][0]["chunkId"], "101")

    def test_page_focus_retrieves_page_evidence_and_attaches_image(self) -> None:
        """携带 pageFocus 时应直连页级检索、自动附带本页已授权图示并输出页级状态提示。"""
        captured_prompt = ""
        captured_images: list[str] = []

        async def should_not_call_hybrid(**_kwargs):
            """页级检索生效时不应调用全课混合检索。"""
            raise AssertionError("pageFocus 不应触发普通全课检索")

        async def fake_retrieve_page(*, version_id: str, pdf_page: int) -> dict:
            """返回目标第 38 页的正文与带图切片。"""
            self.assertEqual(version_id, "2")
            self.assertEqual(pdf_page, 38)
            return {
                "outcome": "RETRIEVED",
                "evidence": [
                    {
                        "evidenceNo": "E1",
                        "documentVersionId": "2",
                        "chunkId": "201",
                        "documentTitle": "数据结构（C语言版）第2版",
                        "pdfPageFrom": 38,
                        "pdfPageTo": 38,
                        "title": "单链表的存储映像",
                        "content": "结点包含数据域与指针域 next，图 2.6 展示了带头结点单链表的逻辑状态。",
                        "externalTextAllowed": True,
                        "externalImageAllowed": True,
                        "assetId": "88",
                    }
                ],
            }

        async def fake_image(asset_id: str) -> bytes:
            """模拟读取已授权示意图 PNG 字节。"""
            self.assertEqual(asset_id, "88")
            return b"\x89PNG\r\n\x1a\nfake"

        async def fake_chat_stream(*, prompt: str, system: str, images_b64: list[str], on_delta) -> str:
            """校验页级聚焦提示与附图已传递至生成模型。"""
            nonlocal captured_prompt, captured_images
            captured_prompt = prompt
            captured_images = list(images_b64)
            await on_delta("第 38 页展示了单链表结点结构 [E1]。")
            return "第 38 页展示了单链表结点结构 [E1]。"

        async def unused(*_args, **_kwargs):
            """未在本分支调用的桩函数。"""
            return {}

        deps = AgentDeps(
            retrieve=should_not_call_hybrid,
            retrieve_page=fake_retrieve_page,
            get_stats=unused,
            get_wrongs=unused,
            get_outline=unused,
            get_message=unused,
            get_evidence_image=fake_image,
            chat_complete=unused,
            chat_stream=fake_chat_stream,
        )
        payload = {
            "context": {
                "executionId": "exec-page-1",
                "entry": "CHAT",
                "courseId": "1",
                "actorRole": "STUDENT",
                "chapterId": None,
                "allowedTools": ["retrieval_scope", "retrieval_chunks", "evidence_images"],
                "scopeRevision": "rev-1",
            },
            "conversationId": "7",
            "questionMessageId": "16",
            "input": {
                "text": "请讲解这一页的核心概念",
                "pageFocus": {"documentId": "1", "versionId": "2", "pdfPage": 38},
            },
            "history": {"summaryText": None, "recentMessages": []},
        }

        async def _collect():
            events = []
            async for ev, data in stream_agent_execution(
                payload=payload,
                execution_token="b" * 64,
                request_id="req-page-1",
                deps=deps,
            ):
                events.append((ev, data))
            return events

        events = asyncio.run(_collect())
        status_labels = [d.get("label", "") for ev, d in events if ev == "status"]
        self.assertTrue(any("第 38 页" in lbl for lbl in status_labels))
        self.assertIn("页级阅读聚焦", captured_prompt)
        self.assertEqual(len(captured_images), 1)
        final_result = events[-1][1]
        self.assertEqual(final_result["outcome"], "ANSWERED")
        self.assertEqual(final_result["evidenceRefs"][0]["chunkId"], "201")

    def test_page_focus_empty_page_returns_insufficient_evidence(self) -> None:
        """目标物理页（如封面第 1 页）无入库切片时应明确提示而非混用其它页回答。"""

        async def fake_retrieve_page(*, version_id: str, pdf_page: int) -> dict:
            """模拟第 1 页无入库切片。"""
            return {"outcome": "PAGE_EVIDENCE_EMPTY", "evidence": []}

        async def should_not_generate(**_kwargs):
            """无页级依据时不应调用对话生成。"""
            raise AssertionError("空页不应触发生成模型")

        async def unused(*_args, **_kwargs):
            """未在本分支调用的桩函数。"""
            return {}

        deps = AgentDeps(
            retrieve=unused,
            retrieve_page=fake_retrieve_page,
            get_stats=unused,
            get_wrongs=unused,
            get_outline=unused,
            get_message=unused,
            get_evidence_image=unused,
            chat_complete=unused,
            chat_stream=should_not_generate,
        )
        payload = {
            "context": {
                "executionId": "exec-page-empty",
                "entry": "CHAT",
                "courseId": "1",
                "actorRole": "STUDENT",
                "chapterId": None,
                "allowedTools": ["retrieval_scope", "retrieval_chunks", "evidence_images"],
                "scopeRevision": "rev-1",
            },
            "conversationId": "7",
            "questionMessageId": "17",
            "input": {
                "text": "帮我讲解这一页的内容",
                "pageFocus": {"documentId": "1", "versionId": "2", "pdfPage": 1},
            },
            "history": {"summaryText": None, "recentMessages": []},
        }

        async def _collect():
            events = []
            async for ev, data in stream_agent_execution(
                payload=payload,
                execution_token="c" * 64,
                request_id="req-page-empty",
                deps=deps,
            ):
                events.append((ev, data))
            return events

        events = asyncio.run(_collect())
        final_result = events[-1][1]
        self.assertEqual(final_result["outcome"], "INSUFFICIENT_EVIDENCE")
        self.assertIn("第 1 页", final_result["answer"])
        self.assertEqual(final_result["evidenceRefs"], [])


if __name__ == "__main__":
    unittest.main()
