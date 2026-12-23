import hmac
import re
from urllib.parse import urlsplit
from pathlib import Path, PurePosixPath
from fastapi import Header, HTTPException
from .config import settings

# Text files can be edited through the agent. Binary media is preview-only in this release.
TEXT_PROJECT_EXTENSIONS = {".html", ".css", ".js", ".json", ".txt", ".md", ".svg", ".xml"}
UPLOADABLE_IMAGE_EXTENSIONS = {".png", ".jpg", ".jpeg", ".webp", ".gif"}
PREVIEW_ASSET_EXTENSIONS = TEXT_PROJECT_EXTENSIONS | {
    *UPLOADABLE_IMAGE_EXTENSIONS,
    ".avif", ".ico", ".mp3", ".wav", ".ogg", ".m4a",
    ".mp4", ".webm", ".woff", ".woff2", ".ttf", ".otf"
}

async def require_nova_token(x_nova_token: str = Header(default="")) -> None:
    expected = settings.nova_api_token
    if not expected:
        raise HTTPException(status_code=503, detail="NOVA_API_TOKEN is not configured on the server")
    if not hmac.compare_digest(x_nova_token, expected):
        raise HTTPException(status_code=401, detail="Invalid NOVA access token")

def validate_identifier(value: str) -> str:
    if not re.fullmatch(r"[a-fA-F0-9-]{16,64}", value or ""):
        raise ValueError("Invalid project identifier")
    return value

def project_root(project_id: str) -> Path:
    validate_identifier(project_id)
    root = (settings.data_dir / "projects" / project_id).resolve()
    base = (settings.data_dir / "projects").resolve()
    if base not in root.parents:
        raise ValueError("Project path escapes workspace")
    root.mkdir(parents=True, exist_ok=True)
    return root

def safe_project_file(project_id: str, relative_path: str) -> Path:
    parts = _safe_relative_parts(relative_path)
    candidate = project_root(project_id).joinpath(*parts)
    # Reject symlinks explicitly instead of resolving them and accidentally
    # accepting a link that points somewhere else inside/outside the workspace.
    current = project_root(project_id)
    for part in parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("Symbolic links are not allowed in editable project files")
    candidate = candidate.resolve()
    root = project_root(project_id).resolve()
    if candidate == root or root not in candidate.parents:
        raise ValueError("Path traversal is not allowed")
    if candidate.suffix.lower() not in TEXT_PROJECT_EXTENSIONS:
        raise ValueError("This operation only supports editable text project files")
    return candidate


def safe_project_asset(project_id: str, relative_path: str) -> Path:
    """Resolve a preview resource while preventing traversal and blocking executable formats."""
    parts = _safe_relative_parts(relative_path, allow_hidden=False)
    raw_candidate = project_root(project_id).joinpath(*parts)
    current = project_root(project_id)
    for part in parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("Symbolic links are not allowed in preview assets")
    candidate = raw_candidate.resolve()
    root = project_root(project_id).resolve()
    if candidate == root or root not in candidate.parents:
        raise ValueError("Asset path escapes workspace")
    if candidate.suffix.lower() not in PREVIEW_ASSET_EXTENSIONS:
        raise ValueError("This preview asset type is not allowed")
    return candidate


def _safe_relative_parts(relative_path: str, allow_hidden: bool = False) -> tuple[str, ...]:
    if not isinstance(relative_path, str) or not relative_path or len(relative_path) > 240:
        raise ValueError("Invalid project path")
    if "\\" in relative_path or "\x00" in relative_path or relative_path.startswith("/"):
        raise ValueError("Invalid project path")
    path = PurePosixPath(relative_path)
    parts = path.parts
    if not parts or any(part in {"", ".", ".."} for part in parts):
        raise ValueError("Invalid project path")
    if any(not re.fullmatch(r"[A-Za-z0-9_.@ -]{1,100}", part) for part in parts):
        raise ValueError("Project path contains unsupported characters")
    if not allow_hidden and any(part.startswith(".") for part in parts):
        raise ValueError("Hidden project paths are not available")
    return parts


def safe_project_directory(project_id: str, relative_path: str = "") -> Path:
    root = project_root(project_id).resolve()
    if relative_path == "":
        return root
    parts = _safe_relative_parts(relative_path, allow_hidden=False)
    raw = root.joinpath(*parts)
    current = root
    for part in parts:
        current = current / part
        if current.is_symlink():
            raise ValueError("Symbolic links are not allowed in project folders")
    candidate = raw.resolve()
    if candidate == root or root not in candidate.parents or not candidate.is_dir():
        raise ValueError("Project folder not found")
    return candidate


def safe_project_upload_path(project_id: str, relative_path: str) -> Path:
    """Resolve a user-uploaded raster image path; executable/text formats are not accepted."""
    candidate = safe_project_asset(project_id, relative_path)
    if candidate.suffix.lower() not in UPLOADABLE_IMAGE_EXTENSIONS:
        raise ValueError("Only PNG, JPEG, WebP, and GIF image uploads are supported")
    return candidate


SAFE_SETTINGS_PAGES = {
    "home", "wifi", "bluetooth", "display", "sound", "apps",
    "notifications", "battery", "privacy"
}

def validate_device_action(args: dict) -> dict:
    """Validate a *proposal* for a native Android action; this never executes it."""
    if not isinstance(args, dict):
        raise ValueError("بيانات أمر الجهاز غير صحيحة.")
    action = str(args.get("action", "")).strip().lower()
    reason = str(args.get("reason", "")).strip()
    if not reason or len(reason) > 300:
        raise ValueError("يجب توضيح سبب الإجراء بحد أقصى 300 حرف.")

    if action == "open_app":
        package_name = str(args.get("package_name", "")).strip()
        if not re.fullmatch(r"[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z0-9_]+){1,8}", package_name):
            raise ValueError("اسم حزمة التطبيق غير صالح.")
        return {"action": action, "package_name": package_name, "reason": reason}

    if action == "open_url":
        url = str(args.get("url", "")).strip()
        parsed = urlsplit(url)
        if (parsed.scheme.lower() != "https" or not parsed.hostname or
                parsed.username or parsed.password or len(url) > 2048):
            raise ValueError("يسمح بفتح روابط HTTPS عامة فقط.")
        if parsed.hostname.lower() in {"localhost", "127.0.0.1", "::1"}:
            raise ValueError("لا يسمح بفتح عنوان محلي كإجراء خارجي.")
        return {"action": action, "url": url, "reason": reason}

    if action == "open_settings":
        page = str(args.get("settings_page", "home")).strip().lower()
        if page not in SAFE_SETTINGS_PAGES:
            raise ValueError("صفحة الإعدادات المطلوبة غير مدعومة.")
        return {"action": action, "settings_page": page, "reason": reason}

    raise ValueError("هذا النوع من إجراءات الجهاز غير متاح.")
