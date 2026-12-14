"""接收 Spring Boot 转发的课程知识库检索测试请求，执行双路召回与重排诊断。"""

from fastapi import APIRouter, Depends, Header, HTTPException, Request
from pydantic import BaseModel, Field, field_validator

from app.rag_retrieval import run_retrieval_pipeline
from app.security import verify_spring_service_token

router = APIRouter(prefix="/internal/v1/rag", tags=["rag"])


class ExecutionContextPayload(BaseModel):
    """表示由 Spring Boot 签发的可信执行上下文。"""

    executionId: str = Field(min_length=4, max_length=64)
    entry: str
    courseId: str = Field(pattern=r"^[1-9][0-9]{0,18}$")
    actorRole: str
    chapterId: str | None = None
    knowledgePointId: str | None = None
    scopeRevision: str


class RetrievalTestPayload(BaseModel):
    """接收管理端检索测试的问题及可选目录筛选条件。"""

    context: ExecutionContextPayload
    query: str = Field(min_length=1, max_length=500)
    chapterId: str | None = None
    knowledgePointId: str | None = None

    @field_validator("query")
    @classmethod
    def normalize_query(cls, value: str) -> str:
        """去除测试问题首尾空白，拦截仅含空白字符的无效请求。"""
        cleaned = value.strip()
        if not cleaned:
            raise ValueError("检索问题不能为空白")
        return cleaned


@router.post("/retrieval-tests", dependencies=[Depends(verify_spring_service_token)])
async def run_retrieval_test(
    body: RetrievalTestPayload,
    request: Request,
    execution_token: str | None = Header(default=None, alias="X-Execution-Token"),
) -> dict:
    """在短期执行凭据约束下执行课程内双路混合检索、融合与重排，返回全阶段诊断结果。"""
    if not execution_token or len(execution_token.strip()) != 64:
        raise HTTPException(status_code=403, detail="缺少有效的执行凭据")
    result = await run_retrieval_pipeline(
        execution_id=body.context.executionId,
        execution_token=execution_token.strip(),
        request_id=request.state.request_id,
        query=body.query,
        chapter_id=body.chapterId or body.context.chapterId,
        knowledge_point_id=body.knowledgePointId or body.context.knowledgePointId,
    )
    return {"data": result, "requestId": request.state.request_id}
