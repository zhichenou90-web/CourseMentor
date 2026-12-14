"""接收 Spring Boot 转发的课程会话 AI Agent 同步或 SSE 流式执行请求。"""

import asyncio
import json
from datetime import datetime, timezone

from fastapi import APIRouter, Depends, Header, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from app.agent_graph import run_agent_execution, stream_agent_execution
from app.security import problem_response, verify_spring_service_token

router = APIRouter(prefix="/internal/v1/agent", tags=["agent"])


class AgentContextPayload(BaseModel):
    """强类型校验 Spring Boot 签发的可信执行上下文。"""

    executionId: str = Field(min_length=4, max_length=64)
    entry: str = Field(min_length=1, max_length=32)
    courseId: str = Field(pattern=r"^[1-9][0-9]{0,18}$")
    actorRole: str = Field(min_length=1, max_length=32)
    chapterId: str | None = None
    knowledgePointId: str | None = None
    deadlineAt: datetime | None = None
    allowedTools: list[str] = Field(default_factory=list)
    scopeRevision: str = Field(min_length=1, max_length=128)


class AgentExecutionPayload(BaseModel):
    """接收 Spring Boot 构造的可信执行上下文、学生输入及同会话历史窗口。"""

    context: AgentContextPayload
    conversationId: str | None = None
    questionMessageId: str | None = None
    input: dict = Field(default_factory=dict)
    history: dict = Field(default_factory=dict)


@router.post("/executions", dependencies=[Depends(verify_spring_service_token)])
async def execute_agent(
    body: AgentExecutionPayload,
    request: Request,
    execution_token: str | None = Header(default=None, alias="X-Execution-Token"),
):
    """在短期执行凭据、工具白名单与整轮截止时间约束下运行 LangGraph 状态图。"""
    if not execution_token or len(execution_token.strip()) != 64:
        raise HTTPException(status_code=403, detail="缺少有效的执行凭据")

    timeout_sec = 85.0
    if body.context.deadlineAt is not None:
        dl = body.context.deadlineAt
        if dl.tzinfo is None:
            dl = dl.replace(tzinfo=timezone.utc)
        remaining = (dl - datetime.now(timezone.utc)).total_seconds() - 2.0
        if remaining <= 0:
            return problem_response(
                status_code=504,
                problem_type="deadline-exceeded",
                title="AI 执行已过截止时间",
                detail="执行凭据已过期或剩余时间不足，请重试。",
                code="DEADLINE_EXCEEDED",
                request_id=request.state.request_id,
            )
        timeout_sec = min(85.0, remaining)

    try:
        async with asyncio.timeout(timeout_sec):
            result = await run_agent_execution(
                payload=body.model_dump(mode="json"),
                execution_token=execution_token.strip(),
                request_id=request.state.request_id,
            )
    except TimeoutError:
        return problem_response(
            status_code=504,
            problem_type="deadline-exceeded",
            title="AI 执行超时",
            detail="本轮 AI 处理未在截止时间内完成，请稍后重试。",
            code="DEADLINE_EXCEEDED",
            request_id=request.state.request_id,
        )
    return {"data": result, "requestId": request.state.request_id}


def _resolve_timeout_seconds(body: AgentExecutionPayload) -> float | None:
    """结合 Spring Boot 签发的截止时间戳计算本轮剩余可用执行秒数，已过期返回 None。"""
    timeout_sec = 85.0
    if body.context.deadlineAt is not None:
        dl = body.context.deadlineAt
        if dl.tzinfo is None:
            dl = dl.replace(tzinfo=timezone.utc)
        remaining = (dl - datetime.now(timezone.utc)).total_seconds() - 2.0
        if remaining <= 0:
            return None
        timeout_sec = min(85.0, remaining)
    return timeout_sec


@router.post("/executions/stream", dependencies=[Depends(verify_spring_service_token)])
async def execute_agent_stream(
    body: AgentExecutionPayload,
    request: Request,
    execution_token: str | None = Header(default=None, alias="X-Execution-Token"),
):
    """以 SSE 事件流推送 AI 执行阶段提示、增量回答文本及最终结构化结果。"""
    if not execution_token or len(execution_token.strip()) != 64:
        raise HTTPException(status_code=403, detail="缺少有效的执行凭据")

    timeout_sec = _resolve_timeout_seconds(body)
    if timeout_sec is None:
        return problem_response(
            status_code=504,
            problem_type="deadline-exceeded",
            title="AI 执行已过截止时间",
            detail="执行凭据已过期或剩余时间不足，请重试。",
            code="DEADLINE_EXCEEDED",
            request_id=request.state.request_id,
        )

    token_clean = execution_token.strip()
    payload_dict = body.model_dump(mode="json")
    req_id = request.state.request_id

    async def event_generator():
        """按 SSE 格式逐帧吐出 status、delta、result 与 error 事件。"""
        try:
            async with asyncio.timeout(timeout_sec):
                async for event_name, event_data in stream_agent_execution(
                    payload=payload_dict,
                    execution_token=token_clean,
                    request_id=req_id,
                ):
                    yield f"event: {event_name}\ndata: {json.dumps(event_data, ensure_ascii=False)}\n\n"
        except TimeoutError:
            err_payload = {"code": "DEADLINE_EXCEEDED", "detail": "本轮 AI 处理未在截止时间内完成，请稍后重试。"}
            yield f"event: error\ndata: {json.dumps(err_payload, ensure_ascii=False)}\n\n"

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache, no-transform", "X-Accel-Buffering": "no"},
    )
