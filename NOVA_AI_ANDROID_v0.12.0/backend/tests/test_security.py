import os
import tempfile
import unittest
import asyncio
import base64
import io
import zipfile
from unittest.mock import AsyncMock, patch

from cryptography.fernet import Fernet

TEST_DIR = tempfile.mkdtemp(prefix="nova-test-")
# Force an isolated test profile. Never inherit a developer's or CI's app data,
# encryption key, or API token into the unit-test database.
os.environ["DATA_DIR"] = TEST_DIR
os.environ["MEMORY_ENCRYPTION_KEY"] = Fernet.generate_key().decode()
os.environ["NOVA_API_TOKEN"] = "test-nova-token-123456"
from fastapi.testclient import TestClient
from nova.main import app
from nova.agent import execute_tool, validate_web_project
from nova.security import safe_project_file, safe_project_asset, project_root, validate_device_action
from nova.storage import append_message, get_messages, count_messages, save_memory, find_memories, connect, init_db, _fernet
from nova.vision import decode_screenshot, MAX_IMAGE_BYTES

class WorkspaceSecurityTests(unittest.TestCase):
    def setUp(self):
        init_db()

    def test_valid_project_path_stays_inside_workspace(self):
        project_id = "12345678-1234-1234-1234-123456789abc"
        path = safe_project_file(project_id, "index.html")
        root = project_root(project_id)
        self.assertEqual(path, root / "index.html")

    def test_parent_traversal_is_blocked(self):
        project_id = "12345678-1234-1234-1234-123456789abc"
        with self.assertRaises(ValueError):
            safe_project_file(project_id, "../../outside.txt")

    def test_executable_extension_is_not_allowed(self):
        project_id = "12345678-1234-1234-1234-123456789abc"
        with self.assertRaises(ValueError):
            safe_project_file(project_id, "run.sh")

    def test_memory_is_saved_and_retrieved(self):
        save_memory("test-user", "The current project is NOVA game developer", ["project"])
        found = find_memories("test-user", "NOVA project")
        self.assertTrue(any("NOVA" in item["text"] for item in found))
        self.assertTrue(any("project" in item["tags"] for item in found))

    def test_memory_tags_are_encrypted_at_rest(self):
        save_memory("tag-encryption-user", "A durable project fact", ["private-tag-marker"])
        with connect() as db:
            row = db.execute(
                "SELECT tags FROM memories WHERE user_scope=? ORDER BY id DESC LIMIT 1",
                ("tag-encryption-user",),
            ).fetchone()
        self.assertIsInstance(row["tags"], bytes)
        self.assertNotIn(b"private-tag-marker", row["tags"])
        self.assertEqual(find_memories("tag-encryption-user", "durable project")[0]["tags"], ["private-tag-marker"])

    def test_legacy_plaintext_tags_are_migrated_to_encrypted_storage(self):
        encrypted_text = _fernet().encrypt("legacy memory fact".encode("utf-8"))
        with connect() as db:
            db.execute(
                "INSERT INTO memories(user_scope,ciphertext,tags,created_at) VALUES(?,?,?,?)",
                ("legacy-user", encrypted_text, '["legacy-tag"]', "2026-01-01T00:00:00+00:00"),
            )
        init_db()
        with connect() as db:
            row = db.execute(
                "SELECT tags FROM memories WHERE user_scope=? ORDER BY id DESC LIMIT 1",
                ("legacy-user",),
            ).fetchone()
        self.assertIsInstance(row["tags"], bytes)
        self.assertNotIn(b"legacy-tag", row["tags"])
        self.assertEqual(find_memories("legacy-user", "legacy-tag")[0]["tags"], ["legacy-tag"])

    def test_arabic_memory_retrieval_normalizes_alef_variants(self):
        save_memory("arabic-user", "تفاصيل مشروع إياد محفوظة", ["مشروع"])
        found = find_memories("arabic-user", "اياد مشروع")
        self.assertTrue(found)
        self.assertIn("إياد", found[0]["text"])

    def test_full_conversation_is_retained_but_context_is_bounded(self):
        conversation_id = "99999999-1234-1234-1234-123456789abc"
        for index in range(45):
            append_message(conversation_id, "user", f"message-{index}")
        self.assertEqual(count_messages(conversation_id), 45)
        recent = get_messages(conversation_id)
        self.assertEqual(len(recent), 40)
        self.assertEqual(recent[0]["content"], "message-5")
        self.assertEqual(len(get_messages(conversation_id, limit=None)), 45)

    def test_conversation_is_round_tripped_through_encryption(self):
        conversation_id = "12345678-1234-1234-1234-123456789abc"
        append_message(conversation_id, "user", "hello private conversation")
        self.assertEqual(get_messages(conversation_id)[-1]["content"], "hello private conversation")
        with connect() as db:
            row = db.execute("SELECT content FROM conversations WHERE id=? ORDER BY rowid DESC LIMIT 1", (conversation_id,)).fetchone()
        self.assertNotIn(b"hello private conversation", bytes(row["content"]))

    def test_api_rejects_missing_access_token(self):
        with TestClient(app) as client:
            response = client.post("/v1/chat", json={
                "conversation_id": "12345678-1234-1234-1234-123456789abc",
                "project_id": "12345678-1234-1234-1234-123456789abc",
                "message": "test"
            })
            self.assertEqual(response.status_code, 401)


    def test_screen_capture_endpoint_requires_access_token(self):
        with TestClient(app) as client:
            response = client.post("/v1/observe", json={
                "image_base64": base64.b64encode(b"\xff\xd8\xfffake\xff\xd9").decode(),
                "question": "What is on this screen?"
            })
            self.assertEqual(response.status_code, 401)

    def test_screenshot_decoder_accepts_jpeg_signature(self):
        sample = b"\xff\xd8\xff" + (b"x" * 64) + b"\xff\xd9"
        decoded, mime = decode_screenshot(base64.b64encode(sample).decode())
        self.assertEqual(decoded, sample)
        self.assertEqual(mime, "image/jpeg")

    def test_screenshot_decoder_rejects_invalid_base64_and_format(self):
        with self.assertRaises(ValueError):
            decode_screenshot("not-base64!!")
        with self.assertRaises(ValueError):
            decode_screenshot(base64.b64encode(b"just plain text").decode())

    def test_screenshot_decoder_rejects_oversized_image(self):
        oversized = b"\xff\xd8\xff" + (b"x" * MAX_IMAGE_BYTES) + b"\xff\xd9"
        with self.assertRaises(OverflowError):
            decode_screenshot(base64.b64encode(oversized).decode())

    def test_screen_observe_endpoint_passes_one_frame_without_persisting_it(self):
        sample = b"\xff\xd8\xff" + (b"z" * 64) + b"\xff\xd9"
        encoded = base64.b64encode(sample).decode()
        with patch("nova.main.analyze_screenshot", new=AsyncMock(return_value="تظهر شاشة إعدادات.")) as mocked:
            with TestClient(app) as client:
                response = client.post("/v1/observe", headers={"X-Nova-Token": "test-nova-token-123456"}, json={
                    "image_base64": encoded,
                    "question": "اشرح ما يظهر"
                })
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.json(), {"answer": "تظهر شاشة إعدادات.", "stored_image": False})
            mocked.assert_awaited_once_with(encoded, "اشرح ما يظهر")

    def test_screen_observe_endpoint_rejects_oversized_json_field(self):
        with TestClient(app) as client:
            response = client.post("/v1/observe", headers={"X-Nova-Token": "test-nova-token-123456"}, json={
                "image_base64": "A" * 2_666_681,
                "question": "analyze"
            })
            self.assertEqual(response.status_code, 422)  # Pydantic rejects before image decoding.

    def test_screen_observe_endpoint_returns_413_for_decoded_image_over_2mb(self):
        raw = b"\xff\xd8\xff" + (b"x" * MAX_IMAGE_BYTES) + b"\xff\xd9"
        encoded = base64.b64encode(raw).decode()
        with TestClient(app) as client:
            response = client.post("/v1/observe", headers={"X-Nova-Token": "test-nova-token-123456"}, json={
                "image_base64": encoded,
                "question": "analyze"
            })
            self.assertEqual(response.status_code, 413)

    def test_screen_observe_endpoint_returns_400_for_non_image(self):
        with TestClient(app) as client:
            response = client.post("/v1/observe", headers={"X-Nova-Token": "test-nova-token-123456"}, json={
                "image_base64": base64.b64encode(b"this is not an image data").decode(),
                "question": "analyze"
            })
            self.assertEqual(response.status_code, 400)

    def test_project_files_and_preview_are_created(self):
        project_id = "abcdef12-1234-1234-1234-123456789abc"
        async def run_tools():
            written = await execute_tool("write_project_file", {"path": "index.html", "content": "<h1>NOVA Preview</h1>"}, "test-user", project_id)
            preview = await execute_tool("create_preview", {}, "test-user", project_id)
            return written, preview
        written, preview = asyncio.run(run_tools())
        self.assertTrue(written["ok"])
        self.assertTrue(preview["ok"])
        token = preview["preview_url"].split("/p/", 1)[1].strip("/")
        with TestClient(app) as client:
            response = client.get(f"/p/{token}/")
            self.assertEqual(response.status_code, 200)
            self.assertIn("NOVA Preview", response.text)

    def test_project_library_registers_legacy_current_project(self):
        project_id = "aabbccdd-1234-1234-1234-123456789abc"
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects?current_project_id={project_id}",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        projects = response.json()["projects"]
        self.assertTrue(any(item["id"] == project_id for item in projects))

    def test_project_library_creates_and_renames_project(self):
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            created = client.post("/v1/projects", headers=headers, json={"name": "لعبة الغابة"})
            self.assertEqual(created.status_code, 200, created.text)
            project = created.json()["project"]
            self.assertEqual(project["name"], "لعبة الغابة")
            renamed = client.post(
                f"/v1/projects/{project['id']}/rename", headers=headers, json={"name": "لعبة الغابة 2"}
            )
        self.assertEqual(renamed.status_code, 200, renamed.text)
        self.assertEqual(renamed.json()["project"]["name"], "لعبة الغابة 2")

    def test_project_names_are_encrypted_at_rest(self):
        from nova.storage import create_project
        created = create_project("project-name-encryption", "اسم خاص لا يجب كشفه")
        with connect() as db:
            row = db.execute(
                "SELECT name FROM projects WHERE id=?", (created["id"],)
            ).fetchone()
        self.assertIsInstance(row["name"], bytes)
        self.assertNotIn("اسم خاص".encode("utf-8"), bytes(row["name"]))
        from nova.storage import get_project
        loaded = get_project("project-name-encryption", created["id"])
        self.assertEqual(loaded["name"], "اسم خاص لا يجب كشفه")

    def test_project_library_enforces_fifty_project_limit(self):
        from nova.storage import create_project
        scope = "fifty-project-limit"
        for index in range(50):
            create_project(scope, f"Project {index + 1}")
        with self.assertRaises(ValueError):
            create_project(scope, "Project 51")

    def test_legacy_plaintext_project_name_is_migrated(self):
        from nova.storage import _migrate_project_names
        project_id = "aabbccdd-eeee-1234-1234-123456789abc"
        now = "2026-12-23T00:00:00+00:00"
        with connect() as db:
            db.execute(
                "INSERT OR REPLACE INTO projects(id,user_scope,name,created_at,updated_at) VALUES(?,?,?,?,?)",
                (project_id, "legacy-project-scope", "legacy readable project name", now, now),
            )
            _migrate_project_names(db)
            row = db.execute("SELECT name FROM projects WHERE id=?", (project_id,)).fetchone()
        self.assertIsInstance(row["name"], bytes)
        self.assertNotIn(b"legacy readable", bytes(row["name"]))
        from nova.storage import get_project
        self.assertEqual(get_project("legacy-project-scope", project_id)["name"], "legacy readable project name")

    def test_project_library_requires_access_token(self):
        with TestClient(app) as client:
            response = client.get("/v1/projects")
        self.assertEqual(response.status_code, 401)

    def test_project_file_manager_lists_nested_directories_and_files(self):
        project_id = "aabbccdd-aaaa-1234-1234-123456789abc"
        from nova.storage import ensure_project
        ensure_project("default-device-profile", project_id, "Nested test")
        root = project_root(project_id)
        (root / "index.html").write_text("<h1>hello</h1>", encoding="utf-8")
        (root / "assets").mkdir(exist_ok=True)
        (root / "assets" / "scene.js").write_text("console.log('scene')", encoding="utf-8")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            top = client.get(f"/v1/projects/{project_id}/files", headers=headers)
            nested = client.get(f"/v1/projects/{project_id}/files?directory=assets", headers=headers)
        self.assertEqual(top.status_code, 200, top.text)
        self.assertTrue(any(item["kind"] == "directory" and item["path"] == "assets" for item in top.json()["entries"]))
        self.assertTrue(any(item["path"] == "assets/scene.js" for item in nested.json()["entries"]))

    def test_editor_save_creates_encrypted_checkpoint_and_lists_it(self):
        project_id = "bcbccddd-1111-2222-3333-444444444444"
        from nova.storage import ensure_project, read_project_file_version
        ensure_project("default-device-profile", project_id, "Version history test")
        root = project_root(project_id)
        file_path = root / "src" / "game.js"
        file_path.parent.mkdir(parents=True, exist_ok=True)
        file_path.write_text("const state = 'before';\n", encoding="utf-8")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            saved = client.put(
                f"/v1/projects/{project_id}/file", headers=headers,
                json={"path": "src/game.js", "content": "const state = 'after';\n"},
            )
            history = client.get(
                f"/v1/projects/{project_id}/file-versions?path=src%2Fgame.js", headers=headers
            )
        self.assertEqual(saved.status_code, 200, saved.text)
        self.assertEqual(history.status_code, 200, history.text)
        versions = history.json()["versions"]
        self.assertEqual(len(versions), 1)
        restored = read_project_file_version(project_id, versions[0]["id"])
        self.assertEqual(restored["content"].decode("utf-8"), "const state = 'before';\n")
        with connect() as db:
            row = db.execute(
                "SELECT ciphertext FROM project_file_versions WHERE id=?", (versions[0]["id"],)
            ).fetchone()
        self.assertNotIn(b"const state", bytes(row["ciphertext"]))

    def test_agent_write_creates_encrypted_checkpoint(self):
        project_id = "bcbccddd-1111-2222-3333-555555555555"
        from nova.storage import ensure_project, list_project_file_versions
        ensure_project("default-device-profile", project_id, "Agent history test")
        first = asyncio.run(execute_tool(
            "write_project_file", {"path": "index.html", "content": "<h1>First</h1>"}, "test-user", project_id
        ))
        second = asyncio.run(execute_tool(
            "write_project_file", {"path": "index.html", "content": "<h1>Second</h1>"}, "test-user", project_id
        ))
        self.assertTrue(first["ok"])
        self.assertTrue(second["ok"])
        self.assertTrue(second["checkpoint_created"])
        versions = list_project_file_versions(project_id, "index.html")
        self.assertEqual(len(versions), 1)
        from nova.storage import read_project_file_version
        self.assertEqual(read_project_file_version(project_id, versions[0]["id"])["content"], b"<h1>First</h1>")

    def test_restore_version_restores_text_and_checkpoints_current_state(self):
        project_id = "bcbccddd-1111-2222-3333-666666666666"
        from nova.storage import ensure_project
        ensure_project("default-device-profile", project_id, "Restore history test")
        root = project_root(project_id)
        root.joinpath("index.html").write_text("<h1>Version A</h1>", encoding="utf-8")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            updated = client.put(
                f"/v1/projects/{project_id}/file", headers=headers,
                json={"path": "index.html", "content": "<h1>Version B</h1>"},
            )
            history = client.get(
                f"/v1/projects/{project_id}/file-versions?path=index.html", headers=headers
            )
            self.assertEqual(updated.status_code, 200, updated.text)
            version_id = history.json()["versions"][0]["id"]
            restored = client.post(
                f"/v1/projects/{project_id}/restore-version", headers=headers,
                json={"version_id": version_id},
            )
            latest_history = client.get(
                f"/v1/projects/{project_id}/file-versions?path=index.html", headers=headers
            )
        self.assertEqual(restored.status_code, 200, restored.text)
        self.assertEqual(root.joinpath("index.html").read_text("utf-8"), "<h1>Version A</h1>")
        self.assertEqual(len(latest_history.json()["versions"]), 2)
        from nova.storage import read_project_file_version
        new_checkpoint = read_project_file_version(project_id, latest_history.json()["versions"][0]["id"])
        self.assertEqual(new_checkpoint["content"].decode("utf-8"), "<h1>Version B</h1>")

    def test_file_version_restore_is_scoped_to_project(self):
        first_project = "bcbccddd-1111-2222-3333-777777777777"
        second_project = "bcbccddd-1111-2222-3333-888888888888"
        from nova.storage import ensure_project
        ensure_project("default-device-profile", first_project, "First project")
        ensure_project("default-device-profile", second_project, "Second project")
        path = project_root(first_project) / "index.html"
        path.write_text("<h1>Private</h1>", encoding="utf-8")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            client.put(
                f"/v1/projects/{first_project}/file", headers=headers,
                json={"path": "index.html", "content": "<h1>Changed</h1>"},
            )
            history = client.get(
                f"/v1/projects/{first_project}/file-versions?path=index.html", headers=headers
            )
            version_id = history.json()["versions"][0]["id"]
            cross_project = client.post(
                f"/v1/projects/{second_project}/restore-version", headers=headers,
                json={"version_id": version_id},
            )
        self.assertEqual(cross_project.status_code, 404)

    def test_file_version_history_rejects_unauthorized_and_traversal(self):
        project_id = "bcbccddd-1111-2222-3333-999999999999"
        from nova.storage import ensure_project
        ensure_project("default-device-profile", project_id, "History API test")
        with TestClient(app) as client:
            unauthorized = client.get(f"/v1/projects/{project_id}/file-versions?path=index.html")
            traversal = client.get(
                f"/v1/projects/{project_id}/file-versions?path=..%2Findex.html",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(unauthorized.status_code, 401)
        self.assertEqual(traversal.status_code, 400)

    def test_file_diff_compares_checkpoint_to_current_file_with_line_numbers(self):
        project_id = "bcbccddd-1111-2222-3333-101010101010"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff current test")
        path = project_root(project_id) / "src" / "game.js"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("const speed = 4;\nconst lives = 3;\n", encoding="utf-8")
        version_id = record_project_file_version(
            project_id, "src/game.js", b"const speed = 2;\nconst lives = 3;\n", "agent_write"
        )
        path.write_text("const speed = 4;\nconst lives = 5;\nconst level = 1;\n", encoding="utf-8")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/file-diff?path=src%2Fgame.js&from_version_id={version_id}",
                headers=headers,
            )
        self.assertEqual(response.status_code, 200, response.text)
        payload = response.json()
        self.assertEqual(payload["additions"], 3)
        self.assertEqual(payload["deletions"], 2)
        self.assertFalse(payload["identical"])
        self.assertEqual(payload["from_version"]["id"], version_id)
        self.assertEqual(payload["to_version"]["source"], "current")
        self.assertTrue(any(row["kind"] == "remove" and "speed = 2" in row["text"] for row in payload["lines"]))
        self.assertTrue(any(row["kind"] == "add" and "level = 1" in row["text"] for row in payload["lines"]))
        self.assertTrue(all("content" not in row for row in payload["lines"]))
        self.assertEqual(path.read_text(encoding="utf-8"), "const speed = 4;\nconst lives = 5;\nconst level = 1;\n")
        from nova.storage import list_project_file_versions
        self.assertEqual(len(list_project_file_versions(project_id, "src/game.js")), 1)

    def test_file_diff_compares_two_versions_only_for_same_path(self):
        project_id = "bcbccddd-1111-2222-3333-202020202020"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff versions test")
        first = record_project_file_version(project_id, "main.js", b"const value = 1;\n", "agent_write")
        second = record_project_file_version(project_id, "main.js", b"const value = 2;\n", "editor_save")
        other = record_project_file_version(project_id, "style.css", b"body { color: red; }", "agent_write")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            same_file = client.get(
                f"/v1/projects/{project_id}/file-diff?path=main.js&from_version_id={first}&to_version_id={second}",
                headers=headers,
            )
            mismatched = client.get(
                f"/v1/projects/{project_id}/file-diff?path=main.js&from_version_id={first}&to_version_id={other}",
                headers=headers,
            )
        self.assertEqual(same_file.status_code, 200, same_file.text)
        self.assertEqual(same_file.json()["additions"], 1)
        self.assertEqual(same_file.json()["deletions"], 1)
        self.assertEqual(mismatched.status_code, 400)

    def test_file_diff_rejects_cross_project_version_ids(self):
        first_project = "bcbccddd-1111-2222-3333-303030303030"
        second_project = "bcbccddd-1111-2222-3333-404040404040"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", first_project, "Diff owner")
        ensure_project("default-device-profile", second_project, "Diff other")
        version_id = record_project_file_version(first_project, "index.html", b"<h1>private</h1>", "agent_write")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{second_project}/file-diff?path=index.html&from_version_id={version_id}",
                headers=headers,
            )
        self.assertEqual(response.status_code, 404)

    def test_file_diff_requires_auth_and_blocks_path_traversal(self):
        project_id = "bcbccddd-1111-2222-3333-505050505050"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff auth test")
        version_id = record_project_file_version(project_id, "index.html", b"one", "agent_write")
        with TestClient(app) as client:
            unauthorized = client.get(
                f"/v1/projects/{project_id}/file-diff?path=index.html&from_version_id={version_id}"
            )
            traversal = client.get(
                f"/v1/projects/{project_id}/file-diff?path=..%2Findex.html&from_version_id={version_id}",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(unauthorized.status_code, 401)
        self.assertEqual(traversal.status_code, 400)

    def test_file_diff_returns_no_context_for_identical_content(self):
        project_id = "bcbccddd-1111-2222-3333-111122223333"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff identical test")
        content = b"line one\nline two\n"
        version_id = record_project_file_version(project_id, "readme.md", content, "agent_write")
        (project_root(project_id) / "readme.md").write_bytes(content)
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/file-diff?path=readme.md&from_version_id={version_id}",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        payload = response.json()
        self.assertTrue(payload["identical"])
        self.assertEqual(payload["lines"], [])
        self.assertEqual(payload["additions"], 0)
        self.assertEqual(payload["deletions"], 0)

    def test_file_diff_detects_trailing_newline_only_change(self):
        project_id = "bcbccddd-1111-2222-3333-707070707070"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff newline test")
        version_id = record_project_file_version(project_id, "readme.md", b"line one", "agent_write")
        (project_root(project_id) / "readme.md").write_text("line one\n", encoding="utf-8")
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/file-diff?path=readme.md&from_version_id={version_id}",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.json()["additions"], 0)
        self.assertEqual(response.json()["deletions"], 0)
        self.assertFalse(response.json()["identical"])
        self.assertTrue(response.json()["newline_changed"])

    def test_file_diff_detects_crlf_vs_lf_line_endings(self):
        project_id = "bcbccddd-1111-2222-3333-909090909090"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff line ending style test")
        version_id = record_project_file_version(project_id, "notes.txt", b"first\r\nsecond\r\n", "agent_write")
        (project_root(project_id) / "notes.txt").write_bytes(b"first\nsecond\n")
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/file-diff?path=notes.txt&from_version_id={version_id}",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        payload = response.json()
        self.assertEqual(payload["additions"], 0)
        self.assertEqual(payload["deletions"], 0)
        self.assertTrue(payload["line_endings_changed"])
        self.assertFalse(payload["identical"])

    def test_file_diff_bounds_large_change_output(self):
        project_id = "bcbccddd-1111-2222-3333-808080808080"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff output limit test")
        old_content = "".join(f"old-line-{index:04d}\n" for index in range(1_500)).encode("utf-8")
        new_content = "".join(f"new-line-{index:04d}\n" for index in range(1_500)).encode("utf-8")
        version_id = record_project_file_version(project_id, "main.js", old_content, "agent_write")
        (project_root(project_id) / "main.js").write_bytes(new_content)
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/file-diff?path=main.js&from_version_id={version_id}",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        self.assertTrue(response.json()["truncated"])
        self.assertLessEqual(len(response.json()["lines"]), 1_001)

    def test_file_diff_rejects_files_over_line_limit(self):
        project_id = "bcbccddd-1111-2222-3333-606060606060"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Diff line limit test")
        content = ("x\n" * 12_001).encode("utf-8")
        version_id = record_project_file_version(project_id, "notes.txt", content, "agent_write")
        (project_root(project_id) / "notes.txt").write_bytes(content)
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/file-diff?path=notes.txt&from_version_id={version_id}",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 413)

    def test_file_version_history_retains_latest_ten_checkpoints(self):
        project_id = "bcbccddd-1111-2222-3333-aaaaaaaaaaaa"
        from nova.storage import ensure_project, record_project_file_version, list_project_file_versions
        ensure_project("default-device-profile", project_id, "Retention test")
        for index in range(15):
            record_project_file_version(project_id, "index.html", f"<h1>{index}</h1>".encode(), "agent_write")
        versions = list_project_file_versions(project_id, "index.html", limit=20)
        self.assertEqual(len(versions), 10)
        from nova.storage import read_project_file_version
        self.assertEqual(read_project_file_version(project_id, versions[0]["id"])["content"], b"<h1>14</h1>")

    def test_version_history_project_wide_storage_cap_prunes_oldest_records(self):
        project_id = "bcbccddd-1111-2222-3333-cccccccccccc"
        from nova.storage import ensure_project, record_project_file_version, list_project_file_versions
        ensure_project("default-device-profile", project_id, "History cap test")
        with patch("nova.storage.FILE_VERSION_PROJECT_MAX_BYTES", 6):
            record_project_file_version(project_id, "one.js", b"1234", "agent_write")
            record_project_file_version(project_id, "two.js", b"5678", "agent_write")
        first = list_project_file_versions(project_id, "one.js")
        second = list_project_file_versions(project_id, "two.js")
        self.assertEqual(first, [])
        self.assertEqual(len(second), 1)

    def test_corrupted_encrypted_file_version_fails_integrity_check(self):
        project_id = "bcbccddd-1111-2222-3333-dddddddddddd"
        from nova.storage import ensure_project, record_project_file_version, read_project_file_version
        ensure_project("default-device-profile", project_id, "Corrupt version test")
        version_id = record_project_file_version(project_id, "main.js", b"const safe = true;", "agent_write")
        with connect() as db:
            db.execute("UPDATE project_file_versions SET ciphertext=? WHERE id=?", (b"invalid-ciphertext", version_id))
        with self.assertRaises(RuntimeError):
            read_project_file_version(project_id, version_id)

    def test_identical_editor_save_does_not_create_redundant_checkpoint(self):
        project_id = "bcbccddd-1111-2222-3333-ffffffffffff"
        from nova.storage import ensure_project, list_project_file_versions
        ensure_project("default-device-profile", project_id, "No-op save test")
        path = project_root(project_id) / "index.html"
        path.write_text("<h1>Same</h1>", encoding="utf-8")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            response = client.put(
                f"/v1/projects/{project_id}/file", headers=headers,
                json={"path": "index.html", "content": "<h1>Same</h1>"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(list_project_file_versions(project_id, "index.html"), [])

    def test_agent_can_checkpoint_an_empty_existing_text_file(self):
        project_id = "bcbccddd-1111-2222-3333-121212121212"
        from nova.storage import ensure_project, list_project_file_versions, read_project_file_version
        ensure_project("default-device-profile", project_id, "Empty checkpoint test")
        path = project_root(project_id) / "notes.txt"
        path.write_text("", encoding="utf-8")
        result = asyncio.run(execute_tool(
            "write_project_file", {"path": "notes.txt", "content": "filled"}, "test-user", project_id
        ))
        versions = list_project_file_versions(project_id, "notes.txt")
        self.assertTrue(result["ok"])
        self.assertTrue(result["checkpoint_created"])
        self.assertEqual(read_project_file_version(project_id, versions[0]["id"])["content"], b"")

    def test_agent_can_inspect_file_history_without_exposing_checkpoint_content(self):
        project_id = "bcbccddd-1111-2222-3333-eeeeeeeeeeee"
        from nova.storage import ensure_project, record_project_file_version
        ensure_project("default-device-profile", project_id, "Agent read-only history")
        record_project_file_version(project_id, "main.js", b"const before = true;", "agent_write")
        result = asyncio.run(execute_tool("list_file_history", {"path": "main.js"}, "test-user", project_id))
        self.assertTrue(result["ok"])
        self.assertEqual(result["versions"][0]["relative_path"], "main.js")
        self.assertNotIn("content", result["versions"][0])

    def test_duplicate_file_checkpoint_is_not_stored_twice(self):
        project_id = "bcbccddd-1111-2222-3333-bbbbbbbbbbbb"
        from nova.storage import ensure_project, record_project_file_version, list_project_file_versions
        ensure_project("default-device-profile", project_id, "Dedup test")
        first = record_project_file_version(project_id, "main.js", b"const x = 1;", "agent_write")
        duplicate = record_project_file_version(project_id, "main.js", b"const x = 1;", "editor_save")
        self.assertIsNotNone(first)
        self.assertIsNone(duplicate)
        self.assertEqual(len(list_project_file_versions(project_id, "main.js")), 1)

    def test_project_file_manager_reads_and_writes_text(self):
        project_id = "aabbccdd-bbbb-1234-1234-123456789abc"
        from nova.storage import ensure_project
        ensure_project("default-device-profile", project_id, "Editor test")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            saved = client.put(
                f"/v1/projects/{project_id}/file",
                headers=headers,
                json={"path": "src/main.js", "content": "const answer = 42;\n"},
            )
            read = client.get(
                f"/v1/projects/{project_id}/file?path=src/main.js", headers=headers
            )
        self.assertEqual(saved.status_code, 200, saved.text)
        self.assertEqual(read.status_code, 200, read.text)
        self.assertEqual(read.json()["content"], "const answer = 42;\n")

    def test_project_file_manager_rejects_parent_traversal_and_binary_editing(self):
        project_id = "aabbccdd-cccc-1234-1234-123456789abc"
        from nova.storage import ensure_project
        ensure_project("default-device-profile", project_id, "Unsafe path test")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            traversal = client.put(
                f"/v1/projects/{project_id}/file", headers=headers,
                json={"path": "../outside.html", "content": "bad"},
            )
            binary = client.put(
                f"/v1/projects/{project_id}/file", headers=headers,
                json={"path": "assets/photo.png", "content": "not a png"},
            )
        self.assertEqual(traversal.status_code, 400)
        self.assertEqual(binary.status_code, 400)

    def test_project_file_manager_hides_dotfiles_and_rejects_symlinks(self):
        project_id = "aabbccdd-dddd-1234-1234-123456789abc"
        from nova.storage import ensure_project
        ensure_project("default-device-profile", project_id, "Hidden files")
        root = project_root(project_id)
        (root / ".secret.txt").write_text("hidden", encoding="utf-8")
        target = root / "visible.txt"
        target.write_text("visible", encoding="utf-8")
        link = root / "linked.txt"
        try:
            link.symlink_to(target)
        except (OSError, NotImplementedError):
            self.skipTest("Symbolic links are not available on this test host")
        headers = {"X-Nova-Token": "test-nova-token-123456"}
        with TestClient(app) as client:
            listing = client.get(f"/v1/projects/{project_id}/files", headers=headers)
            linked_read = client.get(
                f"/v1/projects/{project_id}/file?path=linked.txt", headers=headers
            )
        paths = [item["path"] for item in listing.json()["entries"]]
        self.assertNotIn(".secret.txt", paths)
        self.assertNotIn("linked.txt", paths)
        self.assertEqual(linked_read.status_code, 400)


    def test_project_image_upload_requires_nova_access_token(self):
        project_id = "abcdef12-cccc-1234-1234-123456789abc"
        with TestClient(app) as client:
            response = client.put(
                f"/v1/projects/{project_id}/assets/locked.png",
                headers={"Content-Type": "image/png"},
                content=b"\x89PNG\r\n\x1a\nlocked",
            )
        self.assertEqual(response.status_code, 401)

    def test_project_image_upload_rejects_parent_traversal(self):
        project_id = "abcdef12-dddd-1234-1234-123456789abc"
        with self.assertRaises(ValueError):
            from nova.security import safe_project_upload_path
            safe_project_upload_path(project_id, "assets/../../outside.png")

    def test_project_image_upload_accepts_valid_png_and_previews_it(self):
        project_id = "abcdef12-9999-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text('<html><body><img src="assets/images/test.png"></body></html>', encoding="utf-8")
        png = b"\x89PNG\r\n\x1a\n" + b"small-image-payload"
        with TestClient(app) as client:
            response = client.put(
                f"/v1/projects/{project_id}/assets/assets/images/test.png",
                headers={"X-Nova-Token": "test-nova-token-123456", "Content-Type": "image/png"},
                content=png,
            )
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.json()["asset_path"], "assets/images/test.png")
        uploaded = safe_project_asset(project_id, "assets/images/test.png")
        self.assertEqual(uploaded.read_bytes(), png)
        preview = asyncio.run(execute_tool("create_preview", {}, "test-user", project_id))
        self.assertTrue(preview["ok"], preview)
        token = preview["preview_url"].split("/p/", 1)[1].strip("/")
        with TestClient(app) as client:
            response = client.get(f"/p/{token}/assets/images/test.png")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.content, png)

    def test_project_image_upload_rejects_mismatched_signature_and_executable_path(self):
        project_id = "abcdef12-aaaa-1234-1234-123456789abc"
        with TestClient(app) as client:
            wrong_signature = client.put(
                f"/v1/projects/{project_id}/assets/bad.png",
                headers={"X-Nova-Token": "test-nova-token-123456", "Content-Type": "image/png"},
                content=b"this is not a PNG file",
            )
            executable_path = client.put(
                f"/v1/projects/{project_id}/assets/game.js",
                headers={"X-Nova-Token": "test-nova-token-123456", "Content-Type": "image/png"},
                content=b"\x89PNG\r\n\x1a\nbytes",
            )
        self.assertEqual(wrong_signature.status_code, 415)
        self.assertEqual(executable_path.status_code, 400)

    def test_project_image_upload_enforces_five_megabyte_limit(self):
        project_id = "abcdef12-bbbb-1234-1234-123456789abc"
        large_png = b"\x89PNG\r\n\x1a\n" + (b"x" * 5_000_001)
        with TestClient(app) as client:
            response = client.put(
                f"/v1/projects/{project_id}/assets/large.png",
                headers={"X-Nova-Token": "test-nova-token-123456", "Content-Type": "image/png"},
                content=large_png,
            )
        self.assertEqual(response.status_code, 413)

    def test_preview_is_blocked_when_project_validation_fails(self):
        project_id = "abcdef12-7777-1234-1234-123456789abc"
        async def run_tools():
            await execute_tool("write_project_file", {
                "path": "index.html",
                "content": '<html><head><script src="missing-game.js"></script></head><body>game</body></html>'
            }, "test-user", project_id)
            return await execute_tool("create_preview", {}, "test-user", project_id)
        result = asyncio.run(run_tools())
        self.assertFalse(result["ok"])
        self.assertNotIn("preview_url", result)
        self.assertTrue(any("missing-game.js" in error for error in result["validation"]["errors"]))

    def test_preview_supports_existing_image_assets_without_allowing_agent_text_write(self):
        project_id = "abcdef12-8888-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "assets").mkdir(parents=True, exist_ok=True)
        # A minimal PNG-signature payload is enough to exercise the static file route.
        (root / "assets" / "pixel.png").write_bytes(b"\x89PNG\r\n\x1a\n" + b"test")
        (root / "index.html").write_text('<html><body><img src="assets/pixel.png"></body></html>', encoding="utf-8")
        self.assertEqual(safe_project_asset(project_id, "assets/pixel.png"), root / "assets" / "pixel.png")
        with self.assertRaises(ValueError):
            safe_project_file(project_id, "assets/pixel.png")
        async def run_preview():
            return await execute_tool("create_preview", {}, "test-user", project_id)
        preview = asyncio.run(run_preview())
        self.assertTrue(preview["ok"], preview)
        token = preview["preview_url"].split("/p/", 1)[1].strip("/")
        with TestClient(app) as client:
            response = client.get(f"/p/{token}/assets/pixel.png")
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers.get("content-type", "").split(";")[0], "image/png")

    def test_device_action_proposal_only_accepts_https_public_urls(self):
        action = validate_device_action({
            "action": "open_url", "url": "https://example.com/game", "reason": "فتح صفحة اللعبة"
        })
        self.assertEqual(action["action"], "open_url")
        with self.assertRaises(ValueError):
            validate_device_action({"action": "open_url", "url": "javascript:alert(1)", "reason": "x"})
        with self.assertRaises(ValueError):
            validate_device_action({"action": "open_url", "url": "http://127.0.0.1:8000", "reason": "x"})

    def test_device_action_proposal_limits_settings_and_package_names(self):
        action = validate_device_action({"action": "open_settings", "settings_page": "wifi", "reason": "إعدادات الشبكة"})
        self.assertEqual(action["settings_page"], "wifi")
        with self.assertRaises(ValueError):
            validate_device_action({"action": "open_settings", "settings_page": "developer_options", "reason": "x"})
        with self.assertRaises(ValueError):
            validate_device_action({"action": "open_app", "package_name": "../com.fake", "reason": "x"})

    def test_device_action_tool_returns_pending_proposal_without_execution(self):
        result = asyncio.run(execute_tool("propose_device_action", {
            "action": "open_settings", "settings_page": "display", "reason": "افتح إعدادات الشاشة"
        }, "test-user", "abcdef12-1234-1234-1234-123456789abc"))
        self.assertTrue(result["ok"])
        self.assertTrue(result["requires_user_approval"])
        self.assertEqual(result["pending_action"]["settings_page"], "display")
        self.assertIn("لم ينفذ", result["message"])

    def test_project_validator_finds_missing_assets(self):
        project_id = "abcdef12-2345-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text('<html><head><script src="missing.js"></script></head><body>ok</body></html>', encoding="utf-8")
        report = validate_web_project(project_id)
        self.assertFalse(report["ok"])
        self.assertTrue(any("missing.js" in error for error in report["errors"]))

    def test_project_validator_checks_css_braces(self):
        project_id = "abcdef12-3456-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text('<html><body>ok</body></html>', encoding="utf-8")
        (root / "style.css").write_text('body { color: red;', encoding="utf-8")
        report = validate_web_project(project_id)
        self.assertFalse(report["ok"])
        self.assertTrue(any("CSS" in error for error in report["errors"]))

    def test_project_validator_accepts_complete_static_project(self):
        project_id = "abcdef12-4567-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text('<html><head><link rel="stylesheet" href="style.css"><script src="game.js"></script></head><body>ok</body></html>', encoding="utf-8")
        (root / "style.css").write_text('body { color: red; }', encoding="utf-8")
        (root / "game.js").write_text('const nova = 1;', encoding="utf-8")
        report = validate_web_project(project_id)
        self.assertTrue(report["ok"], report["errors"])

    def test_project_validator_detects_missing_css_url_asset(self):
        project_id = "abcdef12-5678-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text('<html><body>ok</body></html>', encoding="utf-8")
        (root / "style.css").write_text('body { background: url("missing.png"); }', encoding="utf-8")
        report = validate_web_project(project_id)
        self.assertFalse(report["ok"])
        self.assertTrue(any("missing.png" in error for error in report["errors"]))

    def test_project_validator_detects_javascript_syntax_error_when_node_exists(self):
        import shutil
        if not shutil.which("node"):
            self.skipTest("Node.js is not installed in this environment")
        project_id = "abcdef12-6789-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text('<html><body>ok</body></html>', encoding="utf-8")
        (root / "game.js").write_text('function broken( {', encoding="utf-8")
        report = validate_web_project(project_id)
        self.assertFalse(report["ok"])
        self.assertTrue(any("JavaScript" in error for error in report["errors"]))

    def test_chat_agent_returns_device_action_as_pending_for_android_confirmation(self):
        import json
        from nova import agent

        class FakeResponse:
            def __init__(self, payload): self.payload = payload
            def raise_for_status(self): return None
            def json(self): return self.payload

        class FakeClient:
            def __init__(self):
                self.responses = [
                    FakeResponse({"choices": [{"message": {
                        "tool_calls": [{"id": "call-action-1", "type": "function", "function": {
                            "name": "propose_device_action",
                            "arguments": json.dumps({"action": "open_settings", "settings_page": "wifi", "reason": "افتح إعدادات Wi-Fi"}, ensure_ascii=False)
                        }}]
                    }}]}),
                    FakeResponse({"choices": [{"message": {"content": "أعددت طلب فتح إعدادات Wi-Fi. وافق من نافذة NOVA."}}]})
                ]
            async def __aenter__(self): return self
            async def __aexit__(self, exc_type, exc, tb): return False
            async def post(self, *args, **kwargs): return self.responses.pop(0)

        old_key, old_model = agent.settings.model_api_key, agent.settings.model_name
        object.__setattr__(agent.settings, "model_api_key", "test-model-key")
        object.__setattr__(agent.settings, "model_name", "test-model")
        try:
            with patch("nova.agent.httpx.AsyncClient", return_value=FakeClient()):
                result = asyncio.run(agent.chat_agent(
                    "abcdefab-1234-1234-1234-123456789abc",
                    "abcdefab-4321-4321-4321-123456789abc",
                    "افتح إعدادات Wi-Fi"
                ))
        finally:
            object.__setattr__(agent.settings, "model_api_key", old_key)
            object.__setattr__(agent.settings, "model_name", old_model)

        self.assertEqual(result["pending_action"]["action"], "open_settings")
        self.assertEqual(result["pending_action"]["settings_page"], "wifi")
        self.assertIn("ينتظر موافقتك", result["steps"][0])
        self.assertIn("وافق", result["answer"])


    def test_project_export_requires_access_token(self):
        project_id = "abcdef12-1111-1234-1234-123456789abc"
        with TestClient(app) as client:
            response = client.get(f"/v1/projects/{project_id}/export.zip")
        self.assertEqual(response.status_code, 401)

    def test_project_export_contains_game_files_and_uploaded_assets(self):
        project_id = "abcdef12-2222-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text('<html><body><img src="assets/hero.png"></body></html>', encoding="utf-8")
        (root / "game.js").write_text("console.log('nova');", encoding="utf-8")
        assets = root / "assets"
        assets.mkdir(parents=True, exist_ok=True)
        (assets / "hero.png").write_bytes(b"\x89PNG\r\n\x1a\nimage-data")
        (root / ".temporary.upload").write_bytes(b"partial")
        (root / "private.pyc").write_bytes(b"not-exportable")
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/export.zip",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        self.assertEqual(response.headers.get("content-type"), "application/zip")
        with zipfile.ZipFile(io.BytesIO(response.content)) as archive:
            names = set(archive.namelist())
            self.assertEqual(names, {"index.html", "game.js", "assets/hero.png"})
            self.assertIn(b"console.log", archive.read("game.js"))
            self.assertTrue(archive.read("assets/hero.png").startswith(b"\x89PNG"))

    def test_project_export_skips_symlinks(self):
        project_id = "abcdef12-3333-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text("<html>safe</html>", encoding="utf-8")
        outside = root.parent / "outside-secret.txt"
        outside.write_text("do not export", encoding="utf-8")
        link = root / "secret.txt"
        try:
            link.symlink_to(outside)
        except (OSError, NotImplementedError):
            self.skipTest("Symbolic links are unavailable in this environment")
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/export.zip",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 200, response.text)
        with zipfile.ZipFile(io.BytesIO(response.content)) as archive:
            self.assertEqual(archive.namelist(), ["index.html"])
        outside.unlink(missing_ok=True)
        link.unlink(missing_ok=True)

    def test_project_export_returns_not_found_when_workspace_is_empty(self):
        project_id = "abcdef12-4444-1234-1234-123456789abc"
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/export.zip",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 404)


    def test_project_export_enforces_file_count_limit(self):
        project_id = "abcdef12-5555-1234-1234-123456789abc"
        root = project_root(project_id)
        for index in range(201):
            (root / f"file-{index:03}.txt").write_text("x", encoding="utf-8")
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/export.zip",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 413)

    def test_project_export_enforces_uncompressed_size_limit(self):
        project_id = "abcdef12-6666-1234-1234-123456789abc"
        root = project_root(project_id)
        (root / "index.html").write_text("x" * 20_000_001, encoding="utf-8")
        with TestClient(app) as client:
            response = client.get(
                f"/v1/projects/{project_id}/export.zip",
                headers={"X-Nova-Token": "test-nova-token-123456"},
            )
        self.assertEqual(response.status_code, 413)

if __name__ == "__main__":
    unittest.main()
