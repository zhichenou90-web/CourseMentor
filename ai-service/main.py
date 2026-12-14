"""CourseMentor AI Service 入口。"""

import logging
import uuid
from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException
from app.routers.internal_health import router as internal_health_router
from app.routers.document_jobs import router as document_jobs_router
from app.routers.rag import router as rag_router
from app.routers.agent import router as agent_router
from app.security import InternalAuthError, problem_response

logger = logging.getLogger(__name__)

app = FastAPI(
    title="CourseMentor AI Service",
    version="0.1.0",
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)


@app.middleware("http")
async def attach_request_id(request: Request, call_next):
    """继承上游 X-Request-Id 或生成新追踪标识。"""
    incoming = (request.headers.get("X-Request-Id") or "").strip()
    request_id = incoming if incoming else f"req-{uuid.uuid4().hex[:16]}"
    request.state.request_id = request_id
    response = await call_next(request)
    response.headers["X-Request-Id"] = request_id
    return response


@app.exception_handler(InternalAuthError)
async def handle_internal_auth_error(request: Request, exc: InternalAuthError) -> JSONResponse:
    """把服务鉴权异常转成携带当前请求标识的标准错误响应。"""
    request_id = getattr(request.state, "request_id", f"req-{uuid.uuid4().hex[:16]}")
    return problem_response(
        status_code=exc.status_code,
        problem_type="internal-auth-failed",
        title=exc.title,
        detail=exc.detail,
        code=exc.code,
        request_id=request_id,
    )


@app.exception_handler(RequestValidationError)
async def handle_validation_error(request: Request, exc: RequestValidationError) -> JSONResponse:
    """将请求参数校验异常统一转换为 RFC 9457 问题详情。"""
    request_id = getattr(request.state, "request_id", f"req-{uuid.uuid4().hex[:16]}")
    first_err = exc.errors()[0] if exc.errors() else {}
    msg = str(first_err.get("msg") or "请求参数校验未通过")
    return problem_response(
        status_code=422,
        problem_type="validation-failed",
        title="请求参数无效",
        detail=msg,
        code="VALIDATION_FAILED",
        request_id=request_id,
    )


@app.exception_handler(StarletteHTTPException)
async def handle_http_exception(request: Request, exc: StarletteHTTPException) -> JSONResponse:
    """将 HTTPException 统一包装为 RFC 9457 application/problem+json。"""
    request_id = getattr(request.state, "request_id", f"req-{uuid.uuid4().hex[:16]}")
    code_map = {
        403: "FORBIDDEN",
        404: "NOT_FOUND",
        409: "CONFLICT",
        422: "VALIDATION_FAILED",
        503: "SERVICE_UNAVAILABLE",
        504: "DEADLINE_EXCEEDED",
    }
    return problem_response(
        status_code=exc.status_code,
        problem_type="ai-http-error",
        title="AI 请求未完成",
        detail=str(exc.detail or "请求处理失败"),
        code=code_map.get(exc.status_code, f"HTTP_{exc.status_code}"),
        request_id=request_id,
    )


@app.exception_handler(Exception)
async def handle_unexpected_error(request: Request, exc: Exception) -> JSONResponse:
    """捕获未处理异常并仅在服务端日志记录堆栈，对外返回安全 RFC 9457 响应。"""
    request_id = getattr(request.state, "request_id", f"req-{uuid.uuid4().hex[:16]}")
    logger.exception("AI service unhandled exception requestId=%s path=%s", request_id, request.url.path)
    return problem_response(
        status_code=500,
        problem_type="internal-error",
        title="AI 服务内部错误",
        detail="AI 服务处理失败，请携带 requestId 排查日志。",
        code="INTERNAL_ERROR",
        request_id=request_id,
    )


app.include_router(internal_health_router)
app.include_router(document_jobs_router)
app.include_router(rag_router)
app.include_router(agent_router)
