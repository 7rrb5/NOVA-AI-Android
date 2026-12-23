import json
import re
import secrets
import sqlite3
import unicodedata
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path

from cryptography.fernet import Fernet, InvalidToken

from .config import settings

DB_PATH = settings.data_dir / "nova.sqlite3"
MODEL_CONTEXT_MESSAGES = 40


@contextmanager
def connect():
    settings.data_dir.mkdir(parents=True, exist_ok=True)
    db = sqlite3.connect(DB_PATH, timeout=15)
    db.row_factory = sqlite3.Row
    try:
        yield db
        db.commit()
    except Exception:
        db.rollback()
        raise
    finally:
        db.close()


def init_db():
    with connect() as db:
        db.execute(
            "CREATE TABLE IF NOT EXISTS conversations "
            "(id TEXT NOT NULL, role TEXT NOT NULL, content BLOB NOT NULL, created_at TEXT NOT NULL)"
        )
        db.execute("CREATE INDEX IF NOT EXISTS idx_conversation_id ON conversations(id)")
        db.execute(
            "CREATE TABLE IF NOT EXISTS memories "
            "(id INTEGER PRIMARY KEY AUTOINCREMENT, user_scope TEXT NOT NULL, "
            "ciphertext BLOB NOT NULL, tags BLOB NOT NULL DEFAULT '[]', created_at TEXT NOT NULL)"
        )
        db.execute("CREATE INDEX IF NOT EXISTS idx_memory_scope ON memories(user_scope)")
        db.execute(
            "CREATE TABLE IF NOT EXISTS previews "
            "(token TEXT PRIMARY KEY, project_id TEXT NOT NULL, created_at TEXT NOT NULL)"
        )
        # Project metadata is stored separately from files so Android can show a
        # stable project library even when a project currently has no files.
        db.execute(
            "CREATE TABLE IF NOT EXISTS projects "
            "(id TEXT PRIMARY KEY, user_scope TEXT NOT NULL, name BLOB NOT NULL, "
            "created_at TEXT NOT NULL, updated_at TEXT NOT NULL)"
        )
        db.execute(
            "CREATE INDEX IF NOT EXISTS idx_projects_scope_updated "
            "ON projects(user_scope, updated_at DESC)"
        )
        # Encrypted, bounded source history for editable project files.
        db.execute(
            "CREATE TABLE IF NOT EXISTS project_file_versions "
            "(id INTEGER PRIMARY KEY AUTOINCREMENT, project_id TEXT NOT NULL, "
            "relative_path TEXT NOT NULL, ciphertext BLOB NOT NULL, byte_size INTEGER NOT NULL, "
            "sha256 TEXT NOT NULL, source TEXT NOT NULL, created_at TEXT NOT NULL)"
        )
        db.execute(
            "CREATE INDEX IF NOT EXISTS idx_project_file_versions "
            "ON project_file_versions(project_id, relative_path, id DESC)"
        )
        # v0.3 stored memory tags as plaintext JSON. Encrypt legacy tags on upgrade.
        if settings.memory_encryption_key:
            _migrate_legacy_memory_tags(db)
            _migrate_project_names(db)


def _utc_now() -> str:
    return datetime.now(timezone.utc).isoformat()


def _encrypt_project_name(name: str) -> bytes:
    return _fernet().encrypt(name.encode("utf-8"))


def _decrypt_project_name(raw) -> str:
    cipher = _fernet()
    try:
        return cipher.decrypt(bytes(raw)).decode("utf-8")
    except (InvalidToken, TypeError, ValueError, UnicodeDecodeError):
        # Migration compatibility for a database created by an early 0.9 build.
        if isinstance(raw, bytes):
            return raw.decode("utf-8", errors="replace")
        return str(raw or "مشروع")


def _migrate_project_names(db):
    rows = db.execute("SELECT id,name FROM projects").fetchall()
    cipher = _fernet()
    for row in rows:
        raw = row["name"]
        if isinstance(raw, bytes):
            try:
                cipher.decrypt(raw)
                continue
            except InvalidToken:
                clean = raw.decode("utf-8", errors="replace")
        else:
            clean = str(raw or "مشروع")
        encrypted = cipher.encrypt(clean.encode("utf-8"))
        db.execute("UPDATE projects SET name=? WHERE id=?", (encrypted, row["id"]))


def ensure_project(user_scope: str, project_id: str, default_name: str = "مشروعي") -> dict:
    """Register an existing v0.x project without changing its folder or ID."""
    from .security import validate_identifier

    validate_identifier(project_id)
    clean_name = str(default_name).strip()[:80] or "مشروعي"
    now = _utc_now()
    with connect() as db:
        row = db.execute(
            "SELECT id,user_scope,name,created_at,updated_at FROM projects WHERE id=? AND user_scope=?",
            (project_id, user_scope),
        ).fetchone()
        if row:
            result = dict(row)
            result["name"] = _decrypt_project_name(row["name"])
            return result
        encrypted_name = _encrypt_project_name(clean_name)
        db.execute(
            "INSERT INTO projects(id,user_scope,name,created_at,updated_at) VALUES(?,?,?,?,?)",
            (project_id, user_scope, encrypted_name, now, now),
        )
    return {
        "id": project_id,
        "name": clean_name,
        "created_at": now,
        "updated_at": now,
    }


def create_project(user_scope: str, name: str) -> dict:
    import uuid

    clean_name = str(name).strip()
    if not clean_name or len(clean_name) > 80:
        raise ValueError("اسم المشروع يجب أن يكون بين حرف واحد و80 حرفًا.")
    if len(list_projects(user_scope)) >= 50:
        raise ValueError("وصلت إلى الحد الأقصى وهو 50 مشروعًا لهذا الملف الشخصي.")
    project_id = str(uuid.uuid4())
    return ensure_project(user_scope, project_id, clean_name)


def list_projects(user_scope: str) -> list[dict]:
    with connect() as db:
        rows = db.execute(
            "SELECT id,name,created_at,updated_at FROM projects "
            "WHERE user_scope=? ORDER BY updated_at DESC, created_at DESC LIMIT 50",
            (user_scope,),
        ).fetchall()
    result = []
    for row in rows:
        item = dict(row)
        item["name"] = _decrypt_project_name(row["name"])
        result.append(item)
    return result


def get_project(user_scope: str, project_id: str) -> dict | None:
    with connect() as db:
        row = db.execute(
            "SELECT id,name,created_at,updated_at FROM projects WHERE id=? AND user_scope=?",
            (project_id, user_scope),
        ).fetchone()
    if not row:
        return None
    result = dict(row)
    result["name"] = _decrypt_project_name(row["name"])
    return result


def rename_project(user_scope: str, project_id: str, name: str) -> dict | None:
    from .security import validate_identifier

    validate_identifier(project_id)
    clean_name = str(name).strip()
    if not clean_name or len(clean_name) > 80:
        raise ValueError("اسم المشروع يجب أن يكون بين حرف واحد و80 حرفًا.")
    now = _utc_now()
    with connect() as db:
        cursor = db.execute(
            "UPDATE projects SET name=?,updated_at=? WHERE id=? AND user_scope=?",
            (_encrypt_project_name(clean_name), now, project_id, user_scope),
        )
        if cursor.rowcount != 1:
            return None
        row = db.execute(
            "SELECT id,name,created_at,updated_at FROM projects WHERE id=? AND user_scope=?",
            (project_id, user_scope),
        ).fetchone()
    if not row:
        return None
    result = dict(row)
    result["name"] = _decrypt_project_name(row["name"])
    return result


def touch_project(user_scope: str, project_id: str) -> None:
    with connect() as db:
        db.execute(
            "UPDATE projects SET updated_at=? WHERE id=? AND user_scope=?",
            (_utc_now(), project_id, user_scope),
        )

FILE_VERSION_LIMIT_PER_PATH = 10
FILE_VERSION_MAX_BYTES = 512_000
FILE_VERSION_PROJECT_MAX_BYTES = 50_000_000
FILE_VERSION_PROJECT_MAX_ROWS = 2_000
FILE_VERSION_SOURCES = {"agent_write", "editor_save", "restore_before"}


def record_project_file_version(project_id: str, relative_path: str, content: bytes, source: str) -> int | None:
    """Store an encrypted previous text-file state; return its row ID or None for a duplicate."""
    from pathlib import PurePosixPath
    from .security import validate_identifier, TEXT_PROJECT_EXTENSIONS

    validate_identifier(project_id)
    if not isinstance(relative_path, str) or not relative_path or len(relative_path) > 240:
        raise ValueError("Invalid version path")
    normalized_path = PurePosixPath(relative_path).as_posix()
    if normalized_path != relative_path or relative_path.startswith("/") or "\\" in relative_path or any(part in {".", ".."} or part.startswith(".") for part in PurePosixPath(relative_path).parts):
        raise ValueError("Invalid version path")
    if Path(relative_path).suffix.lower() not in TEXT_PROJECT_EXTENSIONS:
        raise ValueError("Only editable text files can be versioned")
    if source not in FILE_VERSION_SOURCES:
        raise ValueError("Invalid version source")
    raw = bytes(content)
    if len(raw) > FILE_VERSION_MAX_BYTES:
        raise ValueError("File is too large for encrypted version history")
    # All versioned files must be valid UTF-8 text, not binary payloads.
    raw.decode("utf-8")
    import hashlib

    digest = hashlib.sha256(raw).hexdigest()
    cipher = _fernet()
    encrypted = cipher.encrypt(raw)
    with connect() as db:
        latest = db.execute(
            "SELECT sha256 FROM project_file_versions WHERE project_id=? AND relative_path=? ORDER BY id DESC LIMIT 1",
            (project_id, relative_path),
        ).fetchone()
        if latest and latest["sha256"] == digest:
            return None
        cursor = db.execute(
            "INSERT INTO project_file_versions(project_id,relative_path,ciphertext,byte_size,sha256,source,created_at) "
            "VALUES(?,?,?,?,?,?,?)",
            (project_id, relative_path, encrypted, len(raw), digest, source, _utc_now()),
        )
        new_id = int(cursor.lastrowid)
        db.execute(
            "DELETE FROM project_file_versions WHERE project_id=? AND relative_path=? AND id NOT IN "
            "(SELECT id FROM project_file_versions WHERE project_id=? AND relative_path=? ORDER BY id DESC LIMIT ?)",
            (project_id, relative_path, project_id, relative_path, FILE_VERSION_LIMIT_PER_PATH),
        )
        # A project-wide cap prevents the version database from growing without bound.
        while True:
            totals = db.execute(
                "SELECT COUNT(*) AS rows_count, COALESCE(SUM(byte_size),0) AS total_bytes "
                "FROM project_file_versions WHERE project_id=?",
                (project_id,),
            ).fetchone()
            if int(totals["rows_count"]) <= FILE_VERSION_PROJECT_MAX_ROWS and int(totals["total_bytes"]) <= FILE_VERSION_PROJECT_MAX_BYTES:
                break
            oldest = db.execute(
                "SELECT id FROM project_file_versions WHERE project_id=? ORDER BY id ASC LIMIT 1",
                (project_id,),
            ).fetchone()
            if not oldest or int(oldest["id"]) == new_id:
                break
            db.execute("DELETE FROM project_file_versions WHERE id=? AND project_id=?", (oldest["id"], project_id))
    return new_id


def list_project_file_versions(project_id: str, relative_path: str, limit: int = FILE_VERSION_LIMIT_PER_PATH) -> list[dict]:
    from .security import validate_identifier

    from pathlib import PurePosixPath
    validate_identifier(project_id)
    if not isinstance(relative_path, str) or not relative_path or len(relative_path) > 240:
        raise ValueError("Invalid version path")
    normalized_path = PurePosixPath(relative_path).as_posix()
    if normalized_path != relative_path or relative_path.startswith("/") or "\\" in relative_path or any(part in {".", ".."} or part.startswith(".") for part in PurePosixPath(relative_path).parts):
        raise ValueError("Invalid version path")
    safe_limit = max(1, min(int(limit), FILE_VERSION_LIMIT_PER_PATH))
    with connect() as db:
        rows = db.execute(
            "SELECT id,relative_path,byte_size,sha256,source,created_at FROM project_file_versions "
            "WHERE project_id=? AND relative_path=? ORDER BY id DESC LIMIT ?",
            (project_id, relative_path, safe_limit),
        ).fetchall()
    return [dict(row) for row in rows]


def read_project_file_version(project_id: str, version_id: int) -> dict | None:
    from .security import validate_identifier

    validate_identifier(project_id)
    if not isinstance(version_id, int) or version_id <= 0:
        raise ValueError("Invalid version identifier")
    with connect() as db:
        row = db.execute(
            "SELECT id,relative_path,ciphertext,byte_size,sha256,source,created_at "
            "FROM project_file_versions WHERE id=? AND project_id=?",
            (version_id, project_id),
        ).fetchone()
    if not row:
        return None
    try:
        content = _fernet().decrypt(row["ciphertext"])
    except (InvalidToken, TypeError, ValueError) as exc:
        raise RuntimeError("Stored file version cannot be decrypted; check the server encryption key") from exc
    if len(content) != int(row["byte_size"]):
        raise RuntimeError("Stored file version failed its size check")
    import hashlib
    if hashlib.sha256(content).hexdigest() != row["sha256"]:
        raise RuntimeError("Stored file version failed its integrity check")
    result = dict(row)
    result.pop("ciphertext", None)
    result["content"] = content
    return result


def _migrate_legacy_memory_tags(db):
    cipher = _fernet()
    rows = db.execute("SELECT id, tags FROM memories").fetchall()
    for row in rows:
        raw = row["tags"]
        if isinstance(raw, bytes):
            try:
                cipher.decrypt(raw)
                continue
            except InvalidToken:
                raw = raw.decode("utf-8", errors="replace")
        try:
            tags = json.loads(raw or "[]")
            if not isinstance(tags, list):
                tags = []
        except (TypeError, ValueError):
            tags = []
        encrypted = cipher.encrypt(json.dumps(tags, ensure_ascii=False).encode("utf-8"))
        db.execute("UPDATE memories SET tags=? WHERE id=?", (encrypted, row["id"]))


def append_message(conversation_id: str, role: str, content: str):
    if role not in {"user", "assistant"}:
        raise ValueError("Unsupported conversation role")
    if len(content) > 50_000:
        raise ValueError("Conversation message is too long")
    encrypted = _fernet().encrypt(content.encode("utf-8"))
    with connect() as db:
        # Do not silently delete old messages. Full history remains encrypted on disk.
        db.execute(
            "INSERT INTO conversations(id, role, content, created_at) VALUES(?,?,?,?)",
            (conversation_id, role, encrypted, datetime.now(timezone.utc).isoformat()),
        )


def get_messages(conversation_id: str, limit: int | None = MODEL_CONTEXT_MESSAGES):
    with connect() as db:
        if limit is None:
            rows = db.execute(
                "SELECT role,content FROM conversations WHERE id=? ORDER BY rowid ASC",
                (conversation_id,),
            ).fetchall()
        else:
            rows = db.execute(
                "SELECT role,content FROM (SELECT rowid,role,content FROM conversations "
                "WHERE id=? ORDER BY rowid DESC LIMIT ?) ORDER BY rowid ASC",
                (conversation_id, max(1, min(int(limit), 5000))),
            ).fetchall()
    cipher = _fernet()
    messages = []
    for row in rows:
        try:
            content = cipher.decrypt(row["content"]).decode("utf-8")
        except (InvalidToken, UnicodeDecodeError, TypeError):
            continue
        messages.append({"role": row["role"], "content": content})
    return messages


def count_messages(conversation_id: str) -> int:
    with connect() as db:
        row = db.execute(
            "SELECT COUNT(*) AS total FROM conversations WHERE id=?", (conversation_id,)
        ).fetchone()
    return int(row["total"] if row else 0)


def _fernet():
    key = settings.memory_encryption_key.strip().encode()
    if not key:
        raise RuntimeError("MEMORY_ENCRYPTION_KEY is not configured")
    return Fernet(key)


def _normalise_tokens(value: str) -> set[str]:
    text = unicodedata.normalize("NFKC", value).casefold()
    text = re.sub(r"[\u064b-\u065f\u0670\u0640]", "", text)
    text = text.translate(str.maketrans({"أ": "ا", "إ": "ا", "آ": "ا", "ٱ": "ا", "ى": "ي"}))
    return {token for token in re.findall(r"[a-z0-9_\u0600-\u06ff]+", text) if len(token) > 1}


def save_memory(user_scope: str, text: str, tags=None):
    clean_text = str(text).strip()
    if not clean_text:
        raise ValueError("Memory text is empty")
    if len(clean_text) > 4000:
        raise ValueError("Memory text is too long")
    safe_tags = [str(item).strip()[:40] for item in (tags or [])[:12] if str(item).strip()]
    cipher = _fernet()
    encrypted_text = cipher.encrypt(clean_text.encode("utf-8"))
    encrypted_tags = cipher.encrypt(json.dumps(safe_tags, ensure_ascii=False).encode("utf-8"))
    with connect() as db:
        db.execute(
            "INSERT INTO memories(user_scope,ciphertext,tags,created_at) VALUES(?,?,?,?)",
            (user_scope, encrypted_text, encrypted_tags, datetime.now(timezone.utc).isoformat()),
        )


def _decode_tags(cipher, raw) -> list[str]:
    try:
        decoded = cipher.decrypt(raw).decode("utf-8") if isinstance(raw, bytes) else str(raw or "[]")
        value = json.loads(decoded)
        return [str(item)[:40] for item in value[:12]] if isinstance(value, list) else []
    except (InvalidToken, UnicodeDecodeError, TypeError, ValueError):
        # Backward compatibility for an older database before tags were encrypted.
        try:
            decoded = raw.decode("utf-8") if isinstance(raw, bytes) else str(raw or "[]")
            value = json.loads(decoded)
            return [str(item)[:40] for item in value[:12]] if isinstance(value, list) else []
        except (UnicodeDecodeError, TypeError, ValueError):
            return []


def find_memories(user_scope: str, query: str, limit=6):
    query_tokens = _normalise_tokens(query)
    with connect() as db:
        rows = db.execute(
            "SELECT id,ciphertext,tags,created_at FROM memories "
            "WHERE user_scope=? ORDER BY id DESC LIMIT 500",
            (user_scope,),
        ).fetchall()

    scored = []
    cipher = _fernet()
    for row in rows:
        try:
            text = cipher.decrypt(row["ciphertext"]).decode("utf-8")
        except (InvalidToken, UnicodeDecodeError, TypeError):
            continue
        tags = _decode_tags(cipher, row["tags"])
        searchable_tokens = _normalise_tokens(text + " " + " ".join(tags))
        overlap = len(query_tokens & searchable_tokens)
        # A small exact phrase bonus helps preserve topic relevance without embeddings.
        phrase_bonus = 2 if query.strip() and query.casefold() in text.casefold() else 0
        score = overlap + phrase_bonus
        if score > 0 or not query_tokens:
            scored.append((score, row["id"], text, tags, row["created_at"]))

    scored.sort(key=lambda item: (item[0], item[1]), reverse=True)
    safe_limit = max(1, min(int(limit), 30))
    return [
        {"id": item[1], "text": item[2], "tags": item[3], "created_at": item[4]}
        for item in scored[:safe_limit]
    ]


def get_or_create_preview_token(project_id: str) -> str:
    with connect() as db:
        row = db.execute(
            "SELECT token FROM previews WHERE project_id=? ORDER BY created_at DESC LIMIT 1",
            (project_id,),
        ).fetchone()
        if row:
            return row["token"]
        token = secrets.token_urlsafe(32)
        db.execute(
            "INSERT INTO previews(token,project_id,created_at) VALUES(?,?,?)",
            (token, project_id, datetime.now(timezone.utc).isoformat()),
        )
        return token


def resolve_preview(token: str):
    with connect() as db:
        row = db.execute("SELECT project_id FROM previews WHERE token=?", (token,)).fetchone()
    return row["project_id"] if row else None
