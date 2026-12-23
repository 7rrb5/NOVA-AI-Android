from contextlib import asynccontextmanager
import difflib
import hashlib
import io
import os
import secrets
import zipfile
from fastapi import Depends, FastAPI, HTTPException, Request, Query
from fastapi.responses import FileResponse, Response
from pydantic import BaseModel, Field
from .config import settings
from .security import (
    require_nova_token, project_root, safe_project_asset, safe_project_upload_path,
    safe_project_directory, safe_project_file, PREVIEW_ASSET_EXTENSIONS, TEXT_PROJECT_EXTENSIONS,
)
from .storage import (
    init_db, resolve_preview, ensure_project, create_project, list_projects,
    get_project, rename_project, touch_project,
    record_project_file_version, list_project_file_versions, read_project_file_version,
)
from .agent import chat_agent
from .vision import analyze_screenshot

@asynccontextmanager
async def lifespan(app: FastAPI):
    settings.data_dir.mkdir(parents=True, exist_ok=True)
    init_db()
    yield

app = FastAPI(title="NOVA AI Backend", version="0.11.0", lifespan=lifespan)

PROJECT_SCOPE = "default-device-profile"

class ObserveRequest(BaseModel):
    image_base64: str = Field(min_length=16, max_length=2_666_680)
    question: str = Field(default="اشرح ما يظهر على الشاشة.", max_length=1500)

class ChatRequest(BaseModel):
    conversation_id: str = Field(min_length=16, max_length=64, pattern=r"^[a-fA-F0-9-]+$")
    project_id: str = Field(min_length=16, max_length=64, pattern=r"^[a-fA-F0-9-]+$")
    message: str = Field(min_length=1, max_length=12000)

class ProjectCreateRequest(BaseModel):
    name: str = Field(min_length=1, max_length=80)

class ProjectRenameRequest(BaseModel):
    name: str = Field(min_length=1, max_length=80)

class ProjectFileWriteRequest(BaseModel):
    path: str = Field(min_length=1, max_length=240)
    content: str = Field(max_length=512_000)

class ProjectFileRestoreRequest(BaseModel):
    version_id: int = Field(gt=0)

MAX_UPLOAD_IMAGE_BYTES = 5_000_000
IMAGE_SIGNATURES = {
    ".png": ("image/png", lambda data: data.startswith(b"\x89PNG\r\n\x1a\n")),
    ".jpg": ("image/jpeg", lambda data: data.startswith(b"\xff\xd8\xff")),
    ".jpeg": ("image/jpeg", lambda data: data.startswith(b"\xff\xd8\xff")),
    ".webp": ("image/webp", lambda data: len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WEBP"),
    ".gif": ("image/gif", lambda data: data.startswith((b"GIF87a", b"GIF89a"))),
}

@app.get("/health")
async def health():
    return {"status": "ok", "version": "0.11.0"}


@app.get("/v1/projects", dependencies=[Depends(require_nova_token)])
async def projects_index(
    current_project_id: str | None = Query(default=None, max_length=64),
    current_project_name: str = Query(default="مشروعي الحالي", max_length=80),
):
    # Register a project created by an older NOVA build without changing its ID.
    if current_project_id:
        try:
            ensure_project(PROJECT_SCOPE, current_project_id, current_project_name)
            project_root(current_project_id)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc))
    return {"projects": list_projects(PROJECT_SCOPE), "limit": 50}


@app.post("/v1/projects", dependencies=[Depends(require_nova_token)])
async def create_project_route(body: ProjectCreateRequest):
    try:
        project = create_project(PROJECT_SCOPE, body.name)
        project_root(project["id"])
        return {"project": project}
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.post("/v1/projects/{project_id}/rename", dependencies=[Depends(require_nova_token)])
async def rename_project_route(project_id: str, body: ProjectRenameRequest):
    try:
        updated = rename_project(PROJECT_SCOPE, project_id, body.name)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    if updated is None:
        raise HTTPException(status_code=404, detail="Project not found")
    return {"project": updated}


@app.get("/v1/projects/{project_id}/files", dependencies=[Depends(require_nova_token)])
async def list_project_files(project_id: str, directory: str = Query(default="", max_length=240)):
    if get_project(PROJECT_SCOPE, project_id) is None:
        raise HTTPException(status_code=404, detail="Project not found")
    try:
        folder = safe_project_directory(project_id, directory)
        root = project_root(project_id)
        entries = []
        for child in sorted(folder.iterdir(), key=lambda item: (not item.is_dir(), item.name.casefold())):
            if child.is_symlink() or child.name.startswith("."):
                continue
            relative = child.relative_to(root).as_posix()
            if child.is_dir():
                entries.append({"name": child.name, "path": relative, "kind": "directory"})
            elif child.is_file() and child.suffix.lower() in PREVIEW_ASSET_EXTENSIONS:
                entries.append({
                    "name": child.name,
                    "path": relative,
                    "kind": "file",
                    "bytes": child.stat().st_size,
                    "editable": child.suffix.lower() in TEXT_PROJECT_EXTENSIONS,
                })
        if len(entries) > 200:
            raise HTTPException(status_code=413, detail="Folder has more than 200 visible entries")
        touch_project(PROJECT_SCOPE, project_id)
        return {"project_id": project_id, "directory": directory, "entries": entries}
    except HTTPException:
        raise
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except OSError as exc:
        raise HTTPException(status_code=400, detail="Could not read the project folder") from exc


@app.get("/v1/projects/{project_id}/file", dependencies=[Depends(require_nova_token)])
async def read_project_file(project_id: str, path: str = Query(min_length=1, max_length=240)):
    if get_project(PROJECT_SCOPE, project_id) is None:
        raise HTTPException(status_code=404, detail="Project not found")
    try:
        file_path = safe_project_file(project_id, path)
        if not file_path.is_file():
            raise HTTPException(status_code=404, detail="File not found")
        if file_path.stat().st_size > 512_000:
            raise HTTPException(status_code=413, detail="File exceeds the 512 KB editor limit")
        content = file_path.read_text(encoding="utf-8")
        return {"path": path, "content": content, "bytes": file_path.stat().st_size}
    except HTTPException:
        raise
    except (ValueError, UnicodeError) as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.put("/v1/projects/{project_id}/file", dependencies=[Depends(require_nova_token)])
async def write_project_file_route(project_id: str, body: ProjectFileWriteRequest):
    project = get_project(PROJECT_SCOPE, project_id)
    if project is None:
        raise HTTPException(status_code=404, detail="Project not found")
    try:
        path = safe_project_file(project_id, body.path)
        encoded = body.content.encode("utf-8")
        if len(encoded) > 512_000:
            raise HTTPException(status_code=413, detail="File exceeds the 512 KB editor limit")
        root = project_root(project_id)
        existing = [item for item in root.rglob("*") if item.is_file() and not item.is_symlink()]
        total_bytes = sum(item.stat().st_size for item in existing)
        if not path.exists() and len(existing) >= 200:
            raise HTTPException(status_code=413, detail="Project file-count limit (200) reached")
        previous_size = path.stat().st_size if path.is_file() else 0
        if path.exists() and not path.is_file():
            raise HTTPException(status_code=400, detail="Write target is not a regular file")
        if total_bytes - previous_size + len(encoded) > 20_000_000:
            raise HTTPException(status_code=413, detail="Project storage limit (20 MB) reached")
        if path.is_file():
            if previous_size > 512_000:
                raise HTTPException(status_code=413, detail="Existing file is too large to create a safe history checkpoint")
            previous_content = path.read_bytes()
            previous_content.decode("utf-8")
            if previous_content != encoded:
                record_project_file_version(project_id, body.path, previous_content, "editor_save")
        path.parent.mkdir(parents=True, exist_ok=True)
        temp = path.with_name(f".{path.name}.{secrets.token_hex(8)}.tmp")
        try:
            temp.write_bytes(encoded)
            os.replace(temp, path)
        finally:
            temp.unlink(missing_ok=True)
        touch_project(PROJECT_SCOPE, project_id)
        return {"ok": True, "path": body.path, "bytes": len(encoded)}
    except HTTPException:
        raise
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except OSError as exc:
        raise HTTPException(status_code=500, detail="Could not save the project file") from exc

@app.get("/v1/projects/{project_id}/file-versions", dependencies=[Depends(require_nova_token)])
async def project_file_versions(project_id: str, path: str = Query(min_length=1, max_length=240)):
    if get_project(PROJECT_SCOPE, project_id) is None:
        raise HTTPException(status_code=404, detail="Project not found")
    try:
        safe_project_file(project_id, path)
        versions = list_project_file_versions(project_id, path)
        return {"project_id": project_id, "path": path, "versions": versions, "limit": 10}
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.get("/v1/projects/{project_id}/file-diff", dependencies=[Depends(require_nova_token)])
async def compare_project_file_versions(
    project_id: str,
    path: str = Query(min_length=1, max_length=240),
    from_version_id: int = Query(gt=0),
    to_version_id: int | None = Query(default=None, gt=0),
):
    """Compare two encrypted checkpoints, or one checkpoint against the live text file.

    Only a bounded, line-oriented diff is returned. Full checkpoint contents are never
    included in the response, and both checkpoints must belong to this project and path.
    """
    if get_project(PROJECT_SCOPE, project_id) is None:
        raise HTTPException(status_code=404, detail="Project not found")
    try:
        live_path = safe_project_file(project_id, path)
        from_version = read_project_file_version(project_id, from_version_id)
        if from_version is None:
            raise HTTPException(status_code=404, detail="Base file version not found for this project")
        if from_version["relative_path"] != path:
            raise HTTPException(status_code=400, detail="Base version belongs to another file")

        if to_version_id is not None:
            to_version = read_project_file_version(project_id, to_version_id)
            if to_version is None:
                raise HTTPException(status_code=404, detail="Target file version not found for this project")
            if to_version["relative_path"] != path:
                raise HTTPException(status_code=400, detail="Target version belongs to another file")
            new_bytes = to_version["content"]
            to_meta = {
                "id": to_version["id"],
                "label": f"نسخة #{to_version['id']}",
                "created_at": to_version["created_at"],
                "source": to_version["source"],
                "sha256": to_version["sha256"],
            }
        else:
            if not live_path.is_file():
                raise HTTPException(status_code=404, detail="Current project file not found")
            if live_path.stat().st_size > 512_000:
                raise HTTPException(status_code=413, detail="Current file exceeds the 512 KB comparison limit")
            new_bytes = live_path.read_bytes()
            to_meta = {
                "id": None,
                "label": "الحالة الحالية للملف",
                "created_at": None,
                "source": "current",
                "sha256": hashlib.sha256(new_bytes).hexdigest(),
            }

        old_bytes = from_version["content"]
        if len(old_bytes) > 512_000 or len(new_bytes) > 512_000:
            raise HTTPException(status_code=413, detail="A compared file exceeds the 512 KB limit")
        try:
            old_text = old_bytes.decode("utf-8")
            new_text = new_bytes.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise HTTPException(status_code=400, detail="Only UTF-8 text files can be compared") from exc

        old_lines = old_text.splitlines()
        new_lines = new_text.splitlines()
        if len(old_lines) > 12_000 or len(new_lines) > 12_000:
            raise HTTPException(status_code=413, detail="A compared file exceeds the 12,000-line limit")

        matcher = difflib.SequenceMatcher(a=old_lines, b=new_lines, autojunk=True)
        opcodes = matcher.get_opcodes()
        additions = sum(j2 - j1 for tag, _i1, _i2, j1, j2 in opcodes if tag in {"insert", "replace"})
        deletions = sum(i2 - i1 for tag, i1, i2, _j1, _j2 in opcodes if tag in {"delete", "replace"})
        rows: list[dict] = []
        truncated = False
        max_rows = 1_000
        max_text_chars = 220_000
        text_chars = 0

        # Avoid returning the entire file as context when there are no line-content changes.
        groups = matcher.get_grouped_opcodes(3) if additions or deletions else []
        for group_index, group in enumerate(groups):
            if group_index:
                if len(rows) >= max_rows:
                    truncated = True
                    break
                rows.append({"kind": "meta", "text": "… توجد أسطر متطابقة مخفية بين المقاطع …", "old_line": None, "new_line": None})
            for tag, i1, i2, j1, j2 in group:
                pending: list[dict] = []
                if tag == "equal":
                    for offset in range(i2 - i1):
                        pending.append({
                            "kind": "context", "text": old_lines[i1 + offset],
                            "old_line": i1 + offset + 1, "new_line": j1 + offset + 1,
                        })
                elif tag in {"delete", "replace"}:
                    for offset in range(i1, i2):
                        pending.append({"kind": "remove", "text": old_lines[offset], "old_line": offset + 1, "new_line": None})
                if tag in {"insert", "replace"}:
                    for offset in range(j1, j2):
                        pending.append({"kind": "add", "text": new_lines[offset], "old_line": None, "new_line": offset + 1})
                for row in pending:
                    row_chars = len(row["text"])
                    if len(rows) >= max_rows or text_chars + row_chars > max_text_chars:
                        truncated = True
                        break
                    rows.append(row)
                    text_chars += row_chars
                if truncated:
                    break
            if truncated:
                break

        if truncated and (not rows or rows[-1].get("kind") != "meta"):
            rows.append({"kind": "meta", "text": "تم اختصار المقارنة لحماية الذاكرة. قسّم الملف إلى أجزاء أصغر للمراجعة الكاملة.", "old_line": None, "new_line": None})

        old_line_endings = {
            style for style, marker in (("CRLF", "\r\n"), ("LF", "\n"), ("CR", "\r"))
            if marker in (old_text.replace("\r\n", "") if style != "CRLF" else old_text)
        }
        new_line_endings = {
            style for style, marker in (("CRLF", "\r\n"), ("LF", "\n"), ("CR", "\r"))
            if marker in (new_text.replace("\r\n", "") if style != "CRLF" else new_text)
        }
        line_endings_changed = old_line_endings != new_line_endings
        final_newline_changed = old_text.endswith(("\n", "\r")) != new_text.endswith(("\n", "\r"))

        return {
            "project_id": project_id,
            "path": path,
            "from_version": {
                "id": from_version["id"],
                "label": f"نسخة #{from_version['id']}",
                "created_at": from_version["created_at"],
                "source": from_version["source"],
                "sha256": from_version["sha256"],
            },
            "to_version": to_meta,
            "additions": additions,
            "deletions": deletions,
            "identical": additions == 0 and deletions == 0 and not line_endings_changed and not final_newline_changed,
            "newline_changed": final_newline_changed,
            "line_endings_changed": line_endings_changed,
            "truncated": truncated,
            "lines": rows,
        }
    except HTTPException:
        raise
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except RuntimeError as exc:
        raise HTTPException(status_code=500, detail=str(exc))
    except OSError as exc:
        raise HTTPException(status_code=500, detail="Could not compare project file versions") from exc


@app.post("/v1/projects/{project_id}/restore-version", dependencies=[Depends(require_nova_token)])
async def restore_project_file_version(project_id: str, body: ProjectFileRestoreRequest):
    if get_project(PROJECT_SCOPE, project_id) is None:
        raise HTTPException(status_code=404, detail="Project not found")
    try:
        version = read_project_file_version(project_id, body.version_id)
        if version is None:
            raise HTTPException(status_code=404, detail="File version not found for this project")
        relative_path = version["relative_path"]
        path = safe_project_file(project_id, relative_path)
        content = version["content"]
        if len(content) > 512_000:
            raise HTTPException(status_code=413, detail="Restored file exceeds the 512 KB limit")
        root = project_root(project_id)
        existing = [item for item in root.rglob("*") if item.is_file() and not item.is_symlink()]
        if not path.exists() and len(existing) >= 200:
            raise HTTPException(status_code=413, detail="Project file-count limit (200) reached")
        if path.exists() and not path.is_file():
            raise HTTPException(status_code=400, detail="Restore target is not a regular file")
        total_bytes = sum(item.stat().st_size for item in existing)
        current_size = path.stat().st_size if path.is_file() else 0
        if total_bytes - current_size + len(content) > 20_000_000:
            raise HTTPException(status_code=413, detail="Project storage limit (20 MB) reached")
        if path.is_file():
            current_content = path.read_bytes()
            if len(current_content) > 512_000:
                raise HTTPException(status_code=413, detail="Current file is too large to checkpoint before restore")
            current_content.decode("utf-8")
            record_project_file_version(project_id, relative_path, current_content, "restore_before")
        path.parent.mkdir(parents=True, exist_ok=True)
        temp = path.with_name(f".{path.name}.{secrets.token_hex(8)}.restore")
        try:
            temp.write_bytes(content)
            os.replace(temp, path)
        finally:
            temp.unlink(missing_ok=True)
        touch_project(PROJECT_SCOPE, project_id)
        return {
            "ok": True,
            "path": relative_path,
            "bytes": len(content),
            "restored_version_id": body.version_id,
            "sha256": version["sha256"],
        }
    except HTTPException:
        raise
    except (ValueError, UnicodeError) as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except RuntimeError as exc:
        raise HTTPException(status_code=500, detail=str(exc))
    except OSError as exc:
        raise HTTPException(status_code=500, detail="Could not restore file version") from exc


@app.post("/v1/chat", dependencies=[Depends(require_nova_token)])
async def chat(request: ChatRequest):
    try:
        return await chat_agent(request.conversation_id, request.project_id, request.message)
    except RuntimeError as exc:
        raise HTTPException(status_code=503, detail=str(exc))
    except Exception as exc:
        raise HTTPException(status_code=502, detail=f"Agent provider error: {str(exc)[:300]}")

@app.put("/v1/projects/{project_id}/assets/{relative_path:path}", dependencies=[Depends(require_nova_token)])
async def upload_project_image(project_id: str, relative_path: str, request: Request):
    try:
        path = safe_project_upload_path(project_id, relative_path)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))

    declared_type = request.headers.get("content-type", "").split(";", 1)[0].strip().lower()
    expected_type, signature_check = IMAGE_SIGNATURES[path.suffix.lower()]
    if declared_type and declared_type != expected_type:
        raise HTTPException(status_code=415, detail="Content-Type does not match the image extension")

    content = bytearray()
    async for chunk in request.stream():
        if len(content) + len(chunk) > MAX_UPLOAD_IMAGE_BYTES:
            raise HTTPException(status_code=413, detail="Image exceeds the 5 MB upload limit")
        content.extend(chunk)
    data = bytes(content)
    if not data:
        raise HTTPException(status_code=400, detail="Image file is empty")
    if not signature_check(data):
        raise HTTPException(status_code=415, detail="Image signature does not match the selected image type")

    root = project_root(project_id)
    existing = [item for item in root.rglob("*") if item.is_file()]
    total_bytes = sum(item.stat().st_size for item in existing)
    if not path.exists() and len(existing) >= 200:
        raise HTTPException(status_code=413, detail="Project file-count limit (200) reached")
    if total_bytes - (path.stat().st_size if path.exists() else 0) + len(data) > 20_000_000:
        raise HTTPException(status_code=413, detail="Project storage limit (20 MB) reached")

    path.parent.mkdir(parents=True, exist_ok=True)
    temp_path = path.with_name(f".{path.name}.{secrets.token_hex(8)}.upload")
    try:
        temp_path.write_bytes(data)
        os.replace(temp_path, path)
    finally:
        if temp_path.exists():
            temp_path.unlink(missing_ok=True)
    return {"ok": True, "asset_path": relative_path, "bytes": len(data), "content_type": expected_type}


@app.get("/v1/projects/{project_id}/export.zip", dependencies=[Depends(require_nova_token)])
async def export_project(project_id: str):
    try:
        root = project_root(project_id)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))

    entries = []
    total_bytes = 0
    for path in sorted(root.rglob("*")):
        # Never follow or package symbolic links or transient upload files.
        if path.is_symlink() or not path.is_file():
            continue
        relative = path.relative_to(root).as_posix()
        if any(part.startswith(".") for part in relative.split("/")) or path.name.endswith(".upload"):
            continue
        try:
            safe_project_asset(project_id, relative)
        except ValueError:
            continue
        size = path.stat().st_size
        total_bytes += size
        entries.append((path, relative, size))
        if len(entries) > 200:
            raise HTTPException(status_code=413, detail="Project file-count limit (200) reached")
        if total_bytes > 20_000_000:
            raise HTTPException(status_code=413, detail="Project export exceeds the 20 MB limit")

    if not entries:
        raise HTTPException(status_code=404, detail="Project has no exportable files")

    archive_buffer = io.BytesIO()
    try:
        with zipfile.ZipFile(archive_buffer, mode="w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
            for path, relative, _ in entries:
                # Store only normalized paths relative to the project root.
                archive.write(path, arcname=relative)
    except (OSError, zipfile.BadZipFile) as exc:
        raise HTTPException(status_code=500, detail="Could not create project archive") from exc

    archive_bytes = archive_buffer.getvalue()
    if len(archive_bytes) > 25_000_000:
        raise HTTPException(status_code=413, detail="Compressed project archive exceeds the 25 MB limit")
    return Response(
        content=archive_bytes,
        media_type="application/zip",
        headers={"Content-Disposition": 'attachment; filename="nova-project.zip"', "Cache-Control": "no-store"},
    )


@app.post("/v1/observe", dependencies=[Depends(require_nova_token)])
async def observe(request: ObserveRequest):
    try:
        answer = await analyze_screenshot(request.image_base64, request.question)
        # Screenshot bytes are deliberately not written to the conversation archive or project files.
        return {"answer": answer, "stored_image": False}
    except OverflowError as exc:
        raise HTTPException(status_code=413, detail=str(exc))
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except RuntimeError as exc:
        raise HTTPException(status_code=503, detail=str(exc))
    except Exception:
        raise HTTPException(status_code=502, detail="تعذر تحليل الصورة عبر مزود النموذج.")

@app.get("/p/{token}/")
async def preview_index(token: str):
    project_id = resolve_preview(token)
    if not project_id:
        raise HTTPException(status_code=404, detail="Preview not found")
    path = project_root(project_id) / "index.html"
    if not path.is_file():
        raise HTTPException(status_code=404, detail="Preview entry file not found")
    return FileResponse(path, media_type="text/html; charset=utf-8")

@app.get("/p/{token}/{relative_path:path}")
async def preview_asset(token: str, relative_path: str):
    project_id = resolve_preview(token)
    if not project_id:
        raise HTTPException(status_code=404, detail="Preview not found")
    try:
        path = safe_project_asset(project_id, relative_path)
    except Exception:
        raise HTTPException(status_code=404, detail="Asset not found")
    if not path.is_file():
        raise HTTPException(status_code=404, detail="Asset not found")
    return FileResponse(path)
