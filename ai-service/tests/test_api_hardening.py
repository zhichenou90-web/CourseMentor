"""验证 FastAPI 路由层安全与契约加固：隐藏 OpenAPI、统一 RFC 9457 错误响应及截止时间超限。"""

from datetime import datetime, timedelta, timezone

from fastapi.testclient import TestClient

from app.config import settings
from main import app

client = TestClient(app, raise_server_exceptions=False)


def _service_headers(execution_token: str | None = None) -> dict[str, str]:
    """构造带有效入站服务凭证的内部请求头。"""
    headers = {"Authorization": f"Bearer {settings.inbound_service_token}"}
    if execution_token is not None:
        headers["X-Execution-Token"] = execution_token
    return headers


def test_openapi_schema_and_docs_disabled() -> None:
    """确认生产与单机入口均关闭无认证 /openapi.json 与交互文档暴露。"""
    assert client.get("/openapi.json").status_code == 404
    assert client.get("/docs").status_code == 404
    assert client.get("/redoc").status_code == 404


def test_blank_retrieval_query_returns_problem_json() -> None:
    """确认检索测试接口拦截纯空白 query 并返回 RFC 9457 application/problem+json。"""
    resp = client.post(
        "/internal/v1/rag/retrieval-tests",
        headers=_service_headers("a" * 64),
        json={
            "context": {
                "executionId": "exec-blank-1",
                "entry": "RETRIEVAL_TEST",
                "courseId": "10",
                "actorRole": "ADMIN",
                "scopeRevision": "rev-1",
            },
            "query": "   \t\n  ",
        },
    )
    assert resp.status_code == 422
    assert resp.headers["content-type"].startswith("application/problem+json")
    body = resp.json()
    assert body["code"] == "VALIDATION_FAILED"
    assert body["requestId"]


def test_expired_agent_deadline_returns_504_problem_json() -> None:
    """确认执行上下文 deadlineAt 已过期时立即拦截并返回 504 DEADLINE_EXCEEDED。"""
    expired = (datetime.now(timezone.utc) - timedelta(seconds=10)).isoformat()
    resp = client.post(
        "/internal/v1/agent/executions",
        headers=_service_headers("b" * 64),
        json={
            "context": {
                "executionId": "exec-expired-1",
                "entry": "CHAT",
                "courseId": "10",
                "actorRole": "STUDENT",
                "deadlineAt": expired,
                "allowedTools": ["retrieval_scope"],
                "scopeRevision": "rev-1",
            },
            "input": {"text": "什么是顺序表？"},
        },
    )
    assert resp.status_code == 504
    assert resp.headers["content-type"].startswith("application/problem+json")
    body = resp.json()
    assert body["code"] == "DEADLINE_EXCEEDED"
    assert body["requestId"]
