"""内部接口服务鉴权与 RFC 9457 问题详情辅助。"""

import hmac
from fastapi import Header, Request
from fastapi.responses import JSONResponse


def problem_response(
    *,
    status_code: int,
    problem_type: str,
    title: str,
    detail: str,
    code: str,
    request_id: str,
) -> JSONResponse:
    """按接口设计文档返回 application/problem+json。"""
    return JSONResponse(
        status_code=status_code,
        media_type="application/problem+json",
        content={
            "type": f"urn:learning:problem:{problem_type}",
            "title": title,
            "status": status_code,
            "detail": detail,
            "code": code,
            "requestId": request_id,
        },
        headers={"X-Request-Id": request_id},
    )


class InternalAuthError(Exception):
    """内部服务凭证校验失败异常。"""

    def __init__(self, status_code: int, code: str, title: str, detail: str) -> None:
        """保存鉴权失败的状态码、错误码、标题和说明。"""
        self.status_code = status_code
        self.code = code
        self.title = title
        self.detail = detail
        super().__init__(detail)


def verify_spring_service_token(
    request: Request,
    authorization: str | None = Header(default=None),
) -> None:
    """校验 Spring Boot 调用 FastAPI 时携带的独立 Bearer 服务凭证。"""
    from app.config import settings

    if not authorization or not authorization.startswith("Bearer "):
        raise InternalAuthError(
            status_code=401,
            code="INTERNAL_AUTH_REQUIRED",
            title="内部服务未认证",
            detail="缺少有效的内部服务 Bearer 凭证。",
        )

    token = authorization.removeprefix("Bearer ").strip()
    if not token or not hmac.compare_digest(token, settings.inbound_service_token):
        raise InternalAuthError(
            status_code=403,
            code="INTERNAL_AUTH_FORBIDDEN",
            title="内部服务鉴权失败",
            detail="内部服务凭证无效或无权访问该接口。",
        )
