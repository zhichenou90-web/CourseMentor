"""内部健康检查与依赖自检接口（仅面向已认证的 Spring Boot 内部调用）。"""

import importlib.util
import sys
from fastapi import APIRouter, Depends, Request
from app.config import settings
from app.security import verify_spring_service_token

router = APIRouter(prefix="/internal/v1", tags=["internal-health"])

REQUIRED_MODULES = [
    "fastapi",
    "langchain",
    "langgraph",
    "chromadb",
    "rank_bm25",
    "pymupdf",
    "jieba",
    "dashscope",
    "langchain_openai",
]


@router.get("/health", dependencies=[Depends(verify_spring_service_token)])
async def internal_health(request: Request) -> dict:
    """返回 AI 服务基础状态、关键库可用性与本地数据目录状态（轻量低延迟探活）。"""
    module_status: dict[str, bool] = {
        module_name: importlib.util.find_spec(module_name) is not None
        for module_name in REQUIRED_MODULES
    }

    storage = {
        "chromaDirExists": settings.chroma_dir.is_dir(),
        "rawDirExists": settings.raw_dir.is_dir(),
        "parsedDirExists": settings.parsed_dir.is_dir(),
    }
    ready = all(module_status.values()) and all(storage.values())
    return {
        "data": {
            "service": "course-mentor-ai-service",
            "status": "UP" if ready else "DEGRADED",
            "pythonVersion": sys.version.split()[0],
            "modules": module_status,
            "storage": storage,
        },
        "requestId": request.state.request_id,
    }
