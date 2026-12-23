import json
import os
import re
import shutil
import subprocess
import secrets
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urlsplit, unquote
import httpx
from .config import settings
from .security import project_root, safe_project_file, safe_project_asset, validate_device_action
from .storage import (
    save_memory, find_memories, get_or_create_preview_token, record_project_file_version,
    list_project_file_versions,
)

TOOLS = [
    {"type":"function","function":{"name":"remember_fact","description":"Save a durable, useful fact the user asked you to remember or a stable project decision. Never store passwords, access tokens, private keys, or sensitive personal data.","parameters":{"type":"object","properties":{"text":{"type":"string"},"tags":{"type":"array","items":{"type":"string"}}},"required":["text"]}}},
    {"type":"function","function":{"name":"search_memory","description":"Search stored user/project memories for relevant context.","parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}}},
    {"type":"function","function":{"name":"list_project_files","description":"List editable text files and user-uploaded image assets in this project's isolated workspace.","parameters":{"type":"object","properties":{},"required":[]}}},
    {"type":"function","function":{"name":"read_project_file","description":"Read one text file from this project's workspace.","parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}},
    {"type":"function","function":{"name":"list_file_history","description":"List up to 10 encrypted checkpoints for one editable file. This is read-only; the user restores versions through the project manager.","parameters":{"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}}},
    {"type":"function","function":{"name":"write_project_file","description":"Create or update a text file inside the project's isolated workspace. Only approved text extensions are allowed. Never overwrite unrelated files.","parameters":{"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"}},"required":["path","content"]}}},
    {"type":"function","function":{"name":"create_preview","description":"Create a shareable preview URL only after index.html exists and the server-side static project validation passes.","parameters":{"type":"object","properties":{},"required":[]}}},
    {"type":"function","function":{"name":"web_search","description":"Search the web when current external information is needed. Requires TAVILY_API_KEY to be set on the backend.","parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}}},
    {"type":"function","function":{"name":"validate_web_project","description":"Inspect a static HTML/CSS/JavaScript web game project for missing local assets and JavaScript syntax errors. Does not execute project code.","parameters":{"type":"object","properties":{},"required":[]}}},
    {"type":"function","function":{"name":"propose_device_action","description":"Propose one Android action for the user to review. Nothing is executed on the server. Supported actions: open_app with package_name, open_url with a public HTTPS url, or open_settings with settings_page from home/wifi/bluetooth/display/sound/apps/notifications/battery/privacy. Always explain the reason. The Android app must show a confirmation dialog before opening anything. Do not propose payment, purchase, deletion, account, password, messaging, calling, or security changes.","parameters":{"type":"object","properties":{"action":{"type":"string","enum":["open_app","open_url","open_settings"]},"package_name":{"type":"string"},"url":{"type":"string"},"settings_page":{"type":"string","enum":["home","wifi","bluetooth","display","sound","apps","notifications","battery","privacy"]},"reason":{"type":"string"}},"required":["action","reason"]}}}
]

SYSTEM_PROMPT = """You are NOVA, a capable Arabic-first software and game-development agent.
Act like a careful senior software engineer: understand the full request, plan, use tools when needed, inspect existing files before editing, and verify the result. Respond in the user's language (Arabic by default). Do not claim a file was written, a search was performed, a game was tested, or a preview was published unless the corresponding tool returned success.

Before changing an existing text file, the backend creates an encrypted checkpoint of its previous content (up to 10 versions per file). You can use list_file_history to inspect saved checkpoint metadata; the user restores a version from the Android project manager. You can use only the project workspace tools provided here. Do not claim to click, type, or autonomously control other Android apps. You may call propose_device_action only for opening an app, a public HTTPS URL, or a read-only Android settings page. It creates a pending proposal; the user must approve it in the Android app before anything opens. Never propose payment, purchase, deletion, account, password, messaging, calling, or security changes. The APK can capture a screen session only after Android consent and can send one selected frame for analysis only after a separate in-app confirmation; those frames are not stored by this backend. Do not run shell commands or arbitrary executables. Create complete small web-game prototypes with index.html, style.css, and game.js when requested. Use relative file paths. The user may upload raster images into assets/; inspect the project file list and reference those images by relative paths when useful. After writing index.html, call validate_web_project, fix reported issues, then call create_preview; the server independently blocks previews while validation errors remain. Include the returned URL in your answer. For larger projects, build in clear milestones and explain what is still missing.

Before a long task, search relevant memories if the user refers to a previous project or preference. Use remember_fact for information the user explicitly asks you to remember and for durable project decisions that are genuinely useful later. Do not save every transient message as a memory; the encrypted conversation archive keeps the full history. Never save credentials, tokens, passwords, private keys, health data, or sensitive personal information. Memory retrieval is lexical and Arabic-normalized in this release, not embeddings, human-like learning, or model fine-tuning. The server stores the full encrypted conversation archive, while only the most recent 40 messages are sent to the model as live context. Be transparent about limitations. Never modify files outside the current project workspace."""

async def _web_search(query: str):
    if not settings.tavily_api_key:
        return {"ok": False, "error": "Web search is not configured. Add TAVILY_API_KEY to the server environment."}
    async with httpx.AsyncClient(timeout=25) as client:
        response = await client.post("https://api.tavily.com/search", json={
            "api_key": settings.tavily_api_key,
            "query": query[:500],
            "search_depth": "basic",
            "max_results": 5,
            "include_answer": True
        })
        response.raise_for_status()
        payload = response.json()
    return {"ok": True, "answer": payload.get("answer"), "results": [
        {"title": x.get("title"), "url": x.get("url"), "content": (x.get("content") or "")[:1200]}
        for x in payload.get("results", [])[:5]
    ]}

class _ProjectAssetParser(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.references = []

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        tag = tag.lower()
        candidates = []
        if tag in {"script", "img", "source", "video", "audio"}:
            candidates.extend([values.get("src"), values.get("poster") if tag == "video" else None])
        if tag == "link" and "stylesheet" in (values.get("rel") or "").lower():
            candidates.append(values.get("href"))
        for value in candidates:
            if value:
                self.references.append(value.strip())

def _local_asset_reference(value: str) -> str | None:
    value = value.strip()
    if not value or value.startswith(("#", "data:", "blob:", "mailto:", "tel:")):
        return None
    parsed = urlsplit(value)
    if parsed.scheme or parsed.netloc:
        return None
    return unquote(parsed.path).lstrip("/") or None

def _check_css_braces(content: str) -> bool:
    content = re.sub(r"/\*.*?\*/", "", content, flags=re.S)
    content = re.sub(r"(['\"]).*?\1", "", content, flags=re.S)
    depth = 0
    for char in content:
        if char == "{": depth += 1
        elif char == "}":
            depth -= 1
            if depth < 0: return False
    return depth == 0

def validate_web_project(project_id: str) -> dict:
    root = project_root(project_id)
    files = [path for path in root.rglob("*") if path.is_file()]
    errors, warnings, checks = [], [], []
    if not files:
        return {"ok": False, "errors": ["المشروع فارغ."], "warnings": [], "checks": []}
    index_path = root / "index.html"
    if not index_path.is_file():
        errors.append("ملف index.html غير موجود.")
    else:
        try:
            parser = _ProjectAssetParser()
            parser.feed(index_path.read_text("utf-8"))
            parser.close()
            checks.append("تم تحليل index.html.")
            for ref in parser.references:
                relative = _local_asset_reference(ref)
                if relative is None: continue
                try:
                    target = safe_project_asset(project_id, relative)
                    if not target.is_file(): errors.append(f"ملف محلي مشار إليه غير موجود: {relative}")
                except ValueError:
                    errors.append(f"مرجع ملف غير مسموح: {relative}")
        except Exception as exc:
            errors.append(f"تعذر تحليل index.html: {str(exc)[:160]}")

    for css_path in [p for p in files if p.suffix.lower() == ".css"][:80]:
        try:
            if css_path.stat().st_size > 512_000:
                warnings.append(f"ملف CSS كبير وتم تخطي فحصه: {css_path.relative_to(root)}")
                continue
            css_text = css_path.read_text("utf-8")
            if not _check_css_braces(css_text):
                errors.append(f"أقواس CSS غير متوازنة: {css_path.relative_to(root)}")
            for raw_ref in re.findall(r"url\(\s*['\"]?([^)'\"]+)['\"]?\s*\)", css_text, flags=re.I):
                relative = _local_asset_reference(raw_ref)
                if relative is None: continue
                css_relative = css_path.relative_to(root).parent
                combined = (css_relative / relative).as_posix()
                try:
                    target = safe_project_asset(project_id, combined)
                    if not target.is_file(): errors.append(f"ملف CSS مشار إليه غير موجود: {combined}")
                except ValueError:
                    errors.append(f"مرجع CSS غير مسموح: {combined}")
        except (OSError, UnicodeError):
            errors.append(f"تعذر قراءة CSS: {css_path.relative_to(root)}")
    checks.append("فحص توازن أقواس CSS.")

    node = shutil.which("node")
    js_files = [p for p in files if p.suffix.lower() == ".js"][:80]
    if node and js_files:
        for js_path in js_files:
            if js_path.stat().st_size > 512_000:
                warnings.append(f"ملف JavaScript كبير وتم تخطي فحص الصياغة: {js_path.relative_to(root)}")
                continue
            try:
                result = subprocess.run(
                    [node, "--check", str(js_path)], cwd=str(root),
                    capture_output=True, text=True, timeout=8, check=False,
                    env={"PATH": os.environ.get("PATH", ""), "HOME": str(root)}
                )
                if result.returncode != 0:
                    errors.append(f"خطأ صياغة JavaScript في {js_path.relative_to(root)}: {(result.stderr or result.stdout)[:500]}")
            except subprocess.TimeoutExpired:
                warnings.append(f"انتهت مهلة فحص JavaScript: {js_path.relative_to(root)}")
        checks.append(f"فحص صياغة {len(js_files)} ملف JavaScript باستخدام node --check دون تشغيله." )
    elif js_files:
        warnings.append("Node.js غير متاح على الخادم؛ لم يتم فحص صياغة JavaScript.")
    if len(files) > 200:
        errors.append("عدد ملفات المشروع يتجاوز الحد المسموح (200).")
    checks.append(f"عدد الملفات: {len(files)}.")
    return {"ok": not errors, "errors": errors[:40], "warnings": warnings[:40], "checks": checks}

async def execute_tool(name: str, args: dict, user_scope: str, project_id: str):
    try:
        if name == "remember_fact":
            text = str(args.get("text", "")).strip()
            if not text: return {"ok": False, "error": "Memory text is empty"}
            save_memory(user_scope, text, args.get("tags") or [])
            return {"ok": True, "saved": True, "message": "Memory encrypted and saved on the server."}
        if name == "search_memory":
            return {"ok": True, "memories": find_memories(user_scope, str(args.get("query", "")))}
        if name == "list_project_files":
            root = project_root(project_id)
            return {"ok": True, "files": sorted(str(p.relative_to(root)) for p in root.rglob("*") if p.is_file())}
        if name == "read_project_file":
            path = safe_project_file(project_id, str(args.get("path", "")))
            if not path.is_file(): return {"ok": False, "error": "File not found"}
            if path.stat().st_size > 512_000: return {"ok": False, "error": "File is larger than 512 KB"}
            return {"ok": True, "path": str(args["path"]), "content": path.read_text("utf-8")}
        if name == "list_file_history":
            relative = str(args.get("path", ""))
            safe_project_file(project_id, relative)
            return {"ok": True, "path": relative, "versions": list_project_file_versions(project_id, relative)}
        if name == "write_project_file":
            relative = str(args.get("path", ""))
            content = str(args.get("content", ""))
            content_bytes = len(content.encode("utf-8"))
            if content_bytes > 512_000: return {"ok": False, "error": "File exceeds 512 KB limit"}
            root = project_root(project_id)
            existing_files = [p for p in root.rglob("*") if p.is_file() and not p.is_symlink()]
            total_bytes = sum(p.stat().st_size for p in existing_files)
            path = safe_project_file(project_id, relative)
            if path.exists() and not path.is_file():
                return {"ok": False, "error": "Write target is not a regular file"}
            if not path.exists() and len(existing_files) >= 200:
                return {"ok": False, "error": "Project file-count limit (200) reached"}
            previous_size = path.stat().st_size if path.is_file() else 0
            if total_bytes - previous_size + content_bytes > 20_000_000:
                return {"ok": False, "error": "Project storage limit (20 MB) reached"}
            had_previous_file = path.is_file()
            if had_previous_file:
                if previous_size > 512_000:
                    return {"ok": False, "error": "Existing file is too large to create a safe history checkpoint"}
                previous_content = path.read_bytes()
                previous_content.decode("utf-8")
                if previous_content != content.encode("utf-8"):
                    record_project_file_version(project_id, relative, previous_content, "agent_write")
            path.parent.mkdir(parents=True, exist_ok=True)
            temp = path.with_name(f".{path.name}.{secrets.token_hex(8)}.tmp")
            try:
                temp.write_bytes(content.encode("utf-8"))
                os.replace(temp, path)
            finally:
                temp.unlink(missing_ok=True)
            return {
                "ok": True,
                "path": relative,
                "bytes": content_bytes,
                "checkpoint_created": had_previous_file and previous_content != content.encode("utf-8") if had_previous_file else False,
            }
        if name == "create_preview":
            root = project_root(project_id)
            if not (root / "index.html").is_file():
                return {"ok": False, "error": "index.html must exist before creating a preview"}
            validation = validate_web_project(project_id)
            if not validation.get("ok"):
                return {
                    "ok": False,
                    "error": "فشل فحص المشروع؛ أصلح الأخطاء قبل إنشاء رابط المعاينة.",
                    "validation": validation,
                }
            token = get_or_create_preview_token(project_id)
            url = f"{settings.public_base_url}/p/{token}/"
            return {"ok": True, "preview_url": url, "validation": validation}
        if name == "web_search":
            return await _web_search(str(args.get("query", "")))
        if name == "validate_web_project":
            return validate_web_project(project_id)
        if name == "propose_device_action":
            action = validate_device_action(args)
            action["title"] = {"open_app": "فتح تطبيق", "open_url": "فتح رابط", "open_settings": "فتح الإعدادات"}[action["action"]]
            return {"ok": True, "requires_user_approval": True, "pending_action": action, "message": "لم ينفذ الخادم أي إجراء. يجب أن يوافق المستخدم داخل تطبيق NOVA."}
        return {"ok": False, "error": f"Unknown tool: {name}"}
    except Exception as exc:
        return {"ok": False, "error": str(exc)[:400]}

async def chat_agent(conversation_id: str, project_id: str, message: str):
    if not settings.model_api_key or not settings.model_name:
        raise RuntimeError("Set MODEL_API_KEY and MODEL_NAME in the backend environment before using the agent")
    from .storage import append_message, get_messages
    user_scope = "default-device-profile"
    append_message(conversation_id, "user", message)
    messages = [{"role": "system", "content": SYSTEM_PROMPT}] + get_messages(conversation_id)
    steps = []
    preview_url = None
    pending_action = None
    async with httpx.AsyncClient(timeout=httpx.Timeout(120, connect=20)) as client:
        for round_no in range(settings.max_tool_rounds):
            response = await client.post(
                f"{settings.model_base_url}/chat/completions",
                headers={"Authorization": f"Bearer {settings.model_api_key}", "Content-Type": "application/json"},
                json={"model": settings.model_name, "messages": messages, "tools": TOOLS, "tool_choice": "auto", "temperature": 0.3}
            )
            response.raise_for_status()
            data = response.json()
            choice = (data.get("choices") or [{}])[0]
            assistant_message = choice.get("message") or {}
            tool_calls = assistant_message.get("tool_calls") or []
            if not tool_calls:
                answer = assistant_message.get("content") or "لم يرجع النموذج نصًا."
                append_message(conversation_id, "assistant", answer)
                return {"answer": answer, "steps": steps, "preview_url": preview_url, "pending_action": pending_action}

            # Pass the assistant tool-call structure back unchanged, as required by the API.
            messages.append({"role": "assistant", "content": assistant_message.get("content"), "tool_calls": tool_calls})
            for call in tool_calls:
                function = call.get("function") or {}
                name = function.get("name", "")
                try:
                    args = json.loads(function.get("arguments") or "{}")
                except json.JSONDecodeError:
                    args = {}
                result = await execute_tool(name, args, user_scope, project_id)
                if result.get("pending_action") and pending_action is None:
                    pending_action = result["pending_action"]
                elif result.get("pending_action"):
                    result = {"ok": False, "error": "يسمح باقتراح إجراء جهاز واحد فقط في كل طلب."}
                if result.get("requires_user_approval"):
                    step_status = "ينتظر موافقتك؛ لم يُنفّذ بعد"
                else:
                    step_status = "نجاح" if result.get("ok") else "لم يكتمل"
                steps.append(f"{name}: {step_status}")
                if result.get("preview_url"):
                    preview_url = result["preview_url"]
                messages.append({"role": "tool", "tool_call_id": call.get("id", ""), "content": json.dumps(result, ensure_ascii=False)})
        # One final completion without tools gives a bounded, transparent status update.
        messages.append({"role": "system", "content": "Tool-round limit reached. Summarize completed actions and explicitly state remaining work. Do not claim uncompleted actions."})
        response = await client.post(
            f"{settings.model_base_url}/chat/completions",
            headers={"Authorization": f"Bearer {settings.model_api_key}"},
            json={"model": settings.model_name, "messages": messages, "temperature": 0.2}
        )
        response.raise_for_status()
        answer = response.json().get("choices", [{}])[0].get("message", {}).get("content") or "وصل الوكيل إلى حد الأدوات لهذه المهمة."
        append_message(conversation_id, "assistant", answer)
        return {"answer": answer, "steps": steps, "preview_url": preview_url, "pending_action": pending_action}
