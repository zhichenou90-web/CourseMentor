"""AI 服务运行配置（通过环境变量或 .env 注入）。"""

from pathlib import Path
from pydantic import model_validator
from typing import Self
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """集中管理端口、双向服务凭证、本地目录及模型占位配置。"""

    ai_service_host: str = "127.0.0.1"
    ai_service_port: int = 8001
    spring_internal_base_url: str = "http://127.0.0.1:8080"

    # 双向独立服务凭证：inbound 校验来自 Spring Boot 的请求，outbound 用于回查 Spring Boot
    inbound_service_token: str
    outbound_service_token: str

    data_root_dir: str = "../data"
    dashscope_api_key: str = ""
    dashscope_base_url: str = ""
    dashscope_embedding_dimensions: int = 1024
    dashscope_vlm_model: str = "qwen3.8-flash"
    dashscope_chat_model: str = "qwen3.8-flash"
    dashscope_rerank_url: str = "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank"
    dashscope_rerank_model: str = "qwen3-rerank"
    rag_min_rerank_score: float = 0.28
    rag_min_vector_score: float = 0.45
    chat_summary_trigger_messages: int = 8
    chat_summary_keep_recent: int = 4
    figure_min_size_pt: float = 90.0
    libreoffice_bin: str = ""
    office_convert_timeout_seconds: int = 120
    aliyun_access_key_id: str = ""
    aliyun_access_key_secret: str = ""
    docmind_endpoint: str = "docmind-api.cn-hangzhou.aliyuncs.com"
    docmind_batch_pages: int = 40
    docmind_llm_enhancement: bool = True
    docmind_poll_interval_seconds: float = 2.0
    docmind_timeout_seconds: int = 300
    docmind_allowed_image_host_suffixes: str = "aliyuncs.com"
    docmind_max_image_bytes: int = 4 * 1024 * 1024

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        hide_input_in_errors=True,
    )

    @model_validator(mode="after")
    def validate_service_tokens(self) -> Self:
        """验证入站和出站服务凭据已配置且互不相同。"""
        if (not self.inbound_service_token.strip() or not self.outbound_service_token.strip()
                or self.inbound_service_token == self.outbound_service_token):
            raise ValueError("请配置两枚不同的内部服务凭证")
        return self

    @property
    def resolved_data_root(self) -> Path:
        """以 AI 工程目录为基准解析本地数据根目录配置。"""
        base = Path(__file__).resolve().parent.parent
        path = Path(self.data_root_dir)
        return path if path.is_absolute() else (base / path).resolve()

    @property
    def raw_dir(self) -> Path:
        """返回原始资料存储目录。"""
        return self.resolved_data_root / "raw"

    @property
    def parsed_dir(self) -> Path:
        """返回资料解析产物存储目录。"""
        return self.resolved_data_root / "parsed"

    @property
    def chroma_dir(self) -> Path:
        """返回 Chroma 向量库目录。"""
        return self.resolved_data_root / "chroma"


settings = Settings()
