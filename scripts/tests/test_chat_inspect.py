import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import stat
import subprocess
from subprocess import CompletedProcess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import chat_inspect as ci
import chat_private_output as private


def body(text, *, full=None, offset=0, next_offset=None, room="r", branch="b", message="m"):
    revision = hashlib.sha256((text if full is None else full).encode()).hexdigest()
    return {"threadId": room, "branchId": branch, "id": message, "text": text, "offset": offset,
            "revision": revision, "nextOffset": next_offset}


class ChatInspectTest(unittest.TestCase):
    @unittest.skipUnless(os.name == "nt", "Windows ACLs")
    def test_windows_acl_is_private_on_new_and_existing_output_folders(self):
        # Independent Windows API readback. The test never changes an ACL outside its temporary directory.
        def acl_status(directory, file=None):
            script = """
            $ErrorActionPreference='Stop'
            $id=[System.Security.Principal.SecurityIdentifier]
            function Rules($path) {
                $acl=if([IO.Directory]::Exists($path)){[IO.Directory]::GetAccessControl($path)}else{[IO.File]::GetAccessControl($path)}
                @{protected=$acl.AreAccessRulesProtected; dacl=$acl.GetSecurityDescriptorSddlForm('Access');
                  trustees=@($acl.GetAccessRules($true,$true,$id) | ForEach-Object {$_.IdentityReference.Value})}
            }
            $x=@{dir=(Rules $env:CHAT_TEST_DIR);user=[System.Security.Principal.WindowsIdentity]::GetCurrent().User.Value}
            if($env:CHAT_TEST_FILE){$x.file=Rules $env:CHAT_TEST_FILE}
            $x|ConvertTo-Json -Compress -Depth 5
            """
            env = dict(os.environ, CHAT_TEST_DIR=str(directory), CHAT_TEST_FILE=str(file or ""))
            output = subprocess.check_output(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
                                             env=env, creationflags=subprocess.CREATE_NO_WINDOW, timeout=30)
            return json.loads(output)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            initial = acl_status(root)["dir"]["dacl"]
            for existed in (True, False):
                directory = root / str(existed)
                if existed:
                    directory.mkdir()
                    sibling = directory / "unrelated.txt"
                    sibling.write_bytes(b"fixture")
                    before = acl_status(directory, sibling)
                path = private.private_output(b"fixture", directory)
                self.assertEqual(path.read_bytes(), b"fixture")
                status = acl_status(path.parent, path)
                allowed = {status["user"], "S-1-5-18", "S-1-5-32-544"}
                for key in ("dir", "file"):
                    self.assertTrue(status[key]["protected"])
                    self.assertEqual(set(status[key]["trustees"]), allowed)
                second = private.private_output(b"second", directory)
                self.assertEqual(acl_status(second.parent, second), status)
                if existed:
                    self.assertEqual(path.parent, directory / "private-exports")
                    self.assertEqual(acl_status(directory, sibling), before)
            self.assertEqual(acl_status(root)["dir"]["dacl"], initial)

    @unittest.skipUnless(os.name == "nt", "Windows junctions and ACLs")
    def test_junction_and_acl_failure_leave_no_transcript(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            outside = root / "sibling"
            outside.mkdir()
            junction = root / "redirect"
            env = dict(os.environ, CHAT_TEST_LINK=str(junction), CHAT_TEST_TARGET=str(outside))
            subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                            "$ErrorActionPreference='Stop'; New-Item -ItemType Junction -Path $env:CHAT_TEST_LINK -Target $env:CHAT_TEST_TARGET | Out-Null"],
                           env=env, creationflags=subprocess.CREATE_NO_WINDOW, timeout=30, check=True)
            for directory in (junction, junction / "child"):
                with self.assertRaises(PermissionError):
                    private.private_output(b"fixture", directory)
            self.assertEqual(list(outside.iterdir()), [])
            junction.rmdir()
            directory = root / "private"
            # Fail the file-handle readback after the verified directory was successfully created.
            with patch.object(private, "_private_acl", side_effect=[True, False]):
                with self.assertRaises(PermissionError):
                    private.private_output(b"never written", directory)
            self.assertEqual(list(directory.iterdir()), [])
            legacy = root / "old"
            child = legacy / "private-exports"
            child.mkdir(parents=True)
            with self.assertRaises(PermissionError):
                private.private_output(b"never written", legacy)
            self.assertEqual(list(child.iterdir()), [])

    @unittest.skipIf(os.name == "nt", "POSIX modes and symlinks")
    def test_posix_private_modes_and_no_follow(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp) / "managed"
            directory.mkdir(mode=0o755)
            path = private.private_output(b"fixture", directory)
            self.assertEqual(stat.S_IMODE(directory.stat().st_mode), 0o700)
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
            link = Path(temp) / "redirect"
            link.symlink_to(directory, target_is_directory=True)
            with self.assertRaises(PermissionError):
                private.private_output(b"fixture", link)

    def test_work_returns_scoped_metadata_and_no_evidence_text(self):
        phone = Mock()
        phone.get.side_effect = [
            {"threadId": "r", "branches": [{"id": "b", "active": True}], "nextCursor": None},
            {"threadId": "r", "branchId": "b", "runId": "run0", "status": "completed", "title": "secret",
             "events": [{"id": "event1", "at": 1, "kind": "PLAN", "code": "PLAN_READY", "publicSummary": "secret"},
                        {"id": "event2", "at": 2, "kind": "TOOL", "code": "TOOL_RESULT", "evidence": "VERIFIED",
                         "fileName": "secret", "arguments": {"token": "secret"}}], "nextCursor": "event1"},
        ]
        result = ci.inspect(phone, ci.options(["work", "r", "run0", "--before", "event3", "--limit", "2"]))
        self.assertEqual(phone.get.call_args.args, ("work", "r", "b", "run0", 2, "event3"))
        self.assertEqual(result["status"], "completed")
        self.assertEqual(result["nextCursor"], "event1")
        self.assertEqual(result["events"][1], {"id": "event2", "at": 2, "kind": "TOOL",
                                               "code": "TOOL_RESULT", "evidence": "VERIFIED"})
        self.assertNotIn("secret", json.dumps(result))

    def test_work_rejects_mismatched_scope_and_unknown_diagnostic_values(self):
        base = {"threadId": "r", "branchId": "b", "runId": "run", "status": "running", "events": [], "nextCursor": None}
        event = {"id": "e", "at": 2, "kind": "TOOL", "code": "TOOL_RESULT", "evidence": "FAILED"}
        invalid = [dict(base, **{k: "other"}) for k in ("threadId", "branchId", "runId", "status")]
        invalid += [dict(base, events=[dict(event, **{k: "private data"})]) for k in ("at", "kind", "code", "evidence")]
        for reply in invalid:
            phone = Mock()
            phone.get.return_value = reply
            with self.assertRaises(ci.ReadError) as caught:
                ci.inspect(phone, ci.options(["work", "r", "run", "--branch", "b"]))
            self.assertNotIn("private data", str(caught.exception))

    def test_work_failure_details_are_opt_in_and_read_only_after_scope_validation(self):
        phone = Mock()
        reply = {"threadId": "r", "branchId": "b", "runId": "run", "status": "failed", "events": [], "nextCursor": None}
        phone.get.return_value = reply
        phone.task_stops.return_value = {"status": "matched", "entries": []}
        args = ["work", "r", "run", "--branch", "b"]

        self.assertNotIn("failureDetails", ci.inspect(phone, ci.options(args)))
        phone.task_stops.assert_not_called()
        result = ci.inspect(phone, ci.options(args + ["--failure-details"]))
        self.assertEqual(phone.task_stops.return_value, result["failureDetails"])
        phone.task_stops.assert_called_once_with("run")

        phone.task_stops.reset_mock()
        phone.get.return_value = dict(reply, branchId="other")
        with self.assertRaises(ci.ReadError):
            ci.inspect(phone, ci.options(args + ["--failure-details"]))
        phone.task_stops.assert_not_called()

    def test_task_stop_log_projects_only_exact_run_and_public_fields(self):
        def line(run="run", stage="chat_paused", code="SESSION_UNKNOWN", steps=2, verified=1):
            return (f"2026-12-03T12:03:04.331Z stage={stage} code={code} chain=privateException at=privateFile:4 "
                    f"run={run} tool=privateTool steps={steps} verified={verified} "
                    "recent(tool:verification:success:effectNotApplied)=privateTool:FAILED:false:false\n").encode()

        phone = ci.Phone("adb", "paired-device")
        phone.run = Mock(side_effect=[
            CompletedProcess([], 0, line(run="run-other") + line(), b"private stderr"),
            CompletedProcess([], 0, line(verified=3) + line(stage="privateStage", code="privateCode"), b""),
        ])
        details = phone.task_stops("run")
        self.assertEqual({"status": "matched", "entries": [
            {"at": "2026-12-03T12:03:04.331Z", "stage": "chat_paused", "code": "SESSION_UNKNOWN", "steps": 2, "verified": 1},
            {"at": "2026-12-03T12:03:04.331Z", "stage": "other", "code": "OTHER", "steps": 2, "verified": 1},
        ]}, details)
        self.assertNotIn("private", json.dumps(details))
        for call, name in zip(phone.run.call_args_list, ("failures.old.log", "failures.log")):
            remote = call.args[0]
            self.assertEqual(["adb", "-s", "paired-device", "exec-out"], remote[:-1])
            self.assertIn(f"tail -c {ci.FAILURE_BYTES} {ci.FAILURE_DIR}/{name}", remote[-1])
            self.assertIn("grep -F -e ' run=run '", remote[-1])

    def test_task_stop_declares_missing_and_unavailable_without_raw_errors(self):
        phone = ci.Phone("adb")
        denied = CompletedProcess([], 2, b"", b"private stderr")
        phone.run = Mock(side_effect=[denied, CompletedProcess([], 1, b"", b"")])
        self.assertEqual({"status": "missing", "entries": []}, phone.task_stops("run"))
        phone.run = Mock(side_effect=[ci.ReadError("private error"), denied])
        self.assertEqual({"status": "unavailable", "entries": []}, phone.task_stops("run"))
        phone.run.reset_mock()
        with self.assertRaises(ValueError):
            phone.task_stops("run'; id;")
        phone.run.assert_not_called()

    def test_default_is_room_metadata_with_no_private_fields(self):
        phone = Mock()
        phone.get.return_value = {"rooms": [{"id": "legacy", "updatedAt": 1, "activeBranchId": "legacy-main",
                                             "archived": False, "title": "private", "text": "private"}],
                                 "nextCursor": None}
        result = ci.inspect(phone, ci.options([]))
        self.assertNotIn("private", json.dumps(result))
        phone.get.assert_called_once_with("rooms", 20)

    def test_explicit_titles_do_not_change_metadata_command(self):
        phone = Mock()
        phone.get.return_value = {"rooms": [{"id": "r1", "updatedAt": 2, "activeBranchId": "b1",
                                             "archived": False, "title": "방 이름"}], "nextCursor": "r1"}
        data = ci.inspect(phone, ci.options(["rooms", "--titles", "--limit", "1", "--after", "previous"]))
        self.assertEqual(data["rooms"][0]["title"], "방 이름")
        self.assertEqual(data["nextCursor"], "r1")
        phone.get.assert_called_once_with("titles", 1, "previous")

    def test_active_branch_and_chronological_page_with_cursor(self):
        phone = Mock()
        phone.get.side_effect = [
            {"threadId": "room", "branches": [{"id": "old", "active": False}], "nextCursor": "old"},
            {"threadId": "room", "branches": [{"id": "chosen", "active": True}], "nextCursor": None},
            {"threadId": "room", "branchId": "chosen", "messages": [{"id": "m1", "role": "user", "createdAt": 3, "text": "hidden"},
                          {"id": "m2", "role": "assistant", "createdAt": 4, "runId": "r1"}], "nextCursor": "m1"},
        ]
        data = ci.inspect(phone, ci.options(["messages", "room", "--before", "m3"]))
        self.assertEqual(data["branch"], "chosen")
        self.assertEqual([m["id"] for m in data["messages"]], ["m1", "m2"])
        self.assertNotIn("hidden", json.dumps(data))
        self.assertEqual(phone.get.call_args.args, ("messages", "room", "chosen", 20, "m3"))

    def test_utf16_chunks_use_scoped_paths_for_every_body_call(self):
        phone = Mock()
        phone.get.side_effect = [
            {"threadId": "legacy", "branchId": "legacy-main", "messages": [{"id": "m1", "role": "assistant", "createdAt": 3}], "nextCursor": None},
            body("😀한", full="😀한글\n", next_offset=3, room="legacy", branch="legacy-main", message="m1"),
            body("글\n", full="😀한글\n", offset=3, room="legacy", branch="legacy-main", message="m1"),
        ]
        data = ci.inspect(phone, ci.options(["read", "legacy", "--branch", "legacy-main"]))
        self.assertEqual(data["messages"][0]["text"], "😀한글\n")
        self.assertEqual([c.args for c in phone.get.call_args_list][1:],
                         [("body", "legacy", "legacy-main", "m1", 0), ("body", "legacy", "legacy-main", "m1", 3)])

    def test_rejects_wrong_body_nonprogress_and_malformed_cursor(self):
        for row in (body("private", message="other"), body("private", room="other", message="m1"),
                    body("private", branch="other", message="m1"), body("abc", next_offset=10, message="m1"),
                    body("", next_offset=0, message="m1"), body("changed", full="before change", message="m1")):
            phone = Mock()
            phone.get.return_value = row
            with self.assertRaises(ci.ReadError):
                ci.inspect(phone, ci.options(["read", "r", "--branch", "b", "--message", "m1"]))
        phone = Mock()
        phone.get.return_value = {"threadId": "r", "branchId": "b", "messages": [{"id": "x"}], "nextCursor": "absent"}
        with self.assertRaises(ci.ReadError):
            ci.page(phone, "messages", "messages", ("r", "b"), 3, None)

    def test_read_preserves_long_korean_and_emoji_across_pages(self):
        chunks = ["한" * 4095] + ["😀" + "글" * 4094] * 12 + ["끝\n"]
        full = "".join(chunks)
        offset = 0
        pages = []
        for i, part in enumerate(chunks):
            following = offset + len(part.encode("utf-16-le")) // 2
            pages.append(body(part, full=full, offset=offset, next_offset=following if i + 1 < len(chunks) else None))
            offset = following
        phone = Mock()
        phone.get.side_effect = pages
        self.assertEqual(ci.message_body(phone, "r", "b", "m"), full)
        self.assertEqual(phone.get.call_count, len(chunks))

    def test_edited_during_read_and_cross_branch_page_are_rejected(self):
        phone = Mock()
        phone.get.side_effect = [body("first", full="first version", next_offset=5),
                                 body("changed version", full="firstchanged version", offset=5)]
        with self.assertRaisesRegex(ci.ReadError, "바뀌"):
            ci.message_body(phone, "r", "b", "m")
        phone = Mock()
        phone.get.return_value = {"threadId": "r", "branchId": "other", "messages": [], "nextCursor": None}
        with self.assertRaisesRegex(ci.ReadError, "방·분기"):
            ci.page(phone, "messages", "messages", ("r", "b"), 3, None)

    def test_rejects_untrusted_argument_before_subprocess(self):
        with patch("subprocess.run") as run, contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            ci.main(["messages", "bad;command"])
        run.assert_not_called()

    def test_failing_transport_never_forwards_raw_data(self):
        for status, raw in ((1, b"PRIVATE_TEXT"), (0, b"error: PRIVATE_TEXT"),
                            (0, b'{"schemaVersion":1,"error":"PRIVATE_TEXT"}')):
            with patch("subprocess.run", return_value=CompletedProcess([], status, raw, b"PRIVATE_TEXT")):
                with self.assertRaises(ci.ReadError) as caught:
                    ci.Phone("adb").get("rooms", 1)
                self.assertNotIn("PRIVATE_TEXT", str(caught.exception))

    def test_wire_uses_separate_argv_and_utf8(self):
        reply = json.dumps({"schemaVersion": 1, "id": "message", "text": "한글"}).encode()
        with patch("subprocess.run", return_value=CompletedProcess([], 0, reply, b"")) as run:
            result = ci.Phone("adb", "device").get("body", "room", "branch", "message", 0)
        self.assertEqual(result["text"], "한글")
        self.assertEqual(run.call_args.args[0], ["adb", "-s", "device", "exec-out", "content", "read", "--user", "0", "--uri",
                                                 f"{ci.BASE}/body/room/branch/message/0"])
        self.assertFalse(run.call_args.kwargs.get("shell", False))

    def test_same_phone_duplicate_transports_but_never_guess_between_phones(self):
        for second, allowed in ((b"same", True), (b"different", False), (b"", False)):
            with self.subTest(second=second):
                raw = [(1, b"", b"error: more than one device/emulator"), (0, b"List of devices attached\na device\nb device\n", b""),
                       (0, b"same", b""), (0, second, b""), (0, b'{"schemaVersion":1}', b"")]
                with patch("subprocess.run", side_effect=[CompletedProcess([], *args) for args in raw]) as run:
                    phone = ci.Phone("adb")
                    if allowed:
                        self.assertEqual(phone.get("rooms", 1), {"schemaVersion": 1})
                        self.assertEqual(run.call_args.args[0][:3], ["adb", "-s", "a"])
                    else:
                        with self.assertRaisesRegex(ci.ReadError, "--serial"):
                            phone.get("rooms", 1)
                        self.assertEqual(run.call_count, 4)

    def test_private_read_defaults_to_file_and_error_leaves_no_partial_result(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(ci, "PRIVATE_DIR", Path(temp) / "private"), patch.object(ci, "Phone") as cls:
            phone = cls.return_value
            phone.get.return_value = body("private fixture")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                self.assertEqual(0, ci.main(["read", "r", "--branch", "b", "--message", "m"]))
            self.assertNotIn("private fixture", out.getvalue())
            saved = Path(out.getvalue().strip())
            self.assertEqual(json.loads(saved.read_text(encoding="utf-8"))["text"], "private fixture")
            phone.get.side_effect = [body("private partial", full="private partial plus more", next_offset=15), ci.ReadError("gone")]
            err = io.StringIO()
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(err):
                self.assertEqual(1, ci.main(["read", "r", "--branch", "b", "--message", "m"]))
            self.assertEqual(list(ci.PRIVATE_DIR.iterdir()), [saved])
            self.assertNotIn("private partial", err.getvalue())


if __name__ == "__main__":
    unittest.main()
