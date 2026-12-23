import os
from dataclasses import dataclass
from pathlib import Path

@dataclass(frozen=True)
class Settings:
    nova_api_token: str = os.getenv("NOVA_API_TOKEN", "")
    model_base_url: str = os.getenv("MODEL_BASE_URL", "https://api.openai.com/v1").rstrip("/")
    model_api_key: str = os.getenv("MODEL_API_KEY", "")
    model_name: str = os.getenv("MODEL_NAME", "")
    vision_model_name: str = os.getenv("VISION_MODEL_NAME", "")
    memory_encryption_key: str = os.getenv("MEMORY_ENCRYPTION_KEY", "")
    tavily_api_key: str = os.getenv("TAVILY_API_KEY", "")
    public_base_url: str = os.getenv("PUBLIC_BASE_URL", "http://127.0.0.1:8000").rstrip("/")
    data_dir: Path = Path(os.getenv("DATA_DIR", "./nova_data")).resolve()
    max_tool_rounds: int = max(1, min(int(os.getenv("MAX_TOOL_ROUNDS", "6")), 10))

settings = Settings()
