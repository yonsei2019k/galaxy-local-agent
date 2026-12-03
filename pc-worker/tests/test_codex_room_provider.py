"""Room continuity over an owned stdio process, without an account or network."""
import json
import os
from pathlib import Path
import tempfile
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from uuid import uuid4

from codex_agent_provider import ProviderError
from collections import deque
from codex_room_provider import AppServer, build_room_launch, room_home, run_room


APP_SERVER = r'''
import json, os, sys, uuid

def emit(value):
    print(json.dumps(value), flush=True)

def event(method, **params):
    emit({"method": method, "params": params})

thread = None
turn = None
def finish():
    event("item/completed", threadId=thread, turnId=turn,
          item={"type": "agentMessage", "phase": "final_answer", "text": '{"state":"reported_done","answer":"확인","question":""}'})
    event("turn/completed", threadId=thread, turn={"id": turn, "status": "completed"})

for line in sys.stdin:
    message = json.loads(line)
    method = message.get("method")
    with open(os.environ["FIXTURE_TRACE"], "a", encoding="utf-8") as trace:
        trace.write(json.dumps(message) + "\n")
    params = message.get("params", {})
    if method is None:
        assert message["result"]["success"] is True
        assert json.loads(message["result"]["contentItems"][0]["text"])["effectVerified"] is True
        if os.environ.get("FIXTURE_MODE") == "direct-duplicate":
            emit(direct_request)
            continue
        finish()
        continue
    if method == "initialized":
        continue
    result = {}
    if method == "account/read":
        result = {"account": {"type": "chatgpt", "email": os.environ["FIXTURE_ACCOUNT"]}}
    if method in ("thread/start", "thread/resume"):
        thread = params.get("threadId", str(uuid.uuid4()))
        if method == "thread/resume" and os.environ.get("FIXTURE_MODE") == "stale":
            emit({"id": message["id"], "error": {"code": -32602, "message": "fixture missing"}})
            continue
        result = {"thread": {"id": thread, "ephemeral": params.get("ephemeral", False), "status": {"type": "idle"}}}
    if method == "turn/start":
        assert params["threadId"] == thread
        turn = str(uuid.uuid4())
        result = {"turn": {"id": turn}}
        if os.environ.get("FIXTURE_MODE", "").startswith("direct"):
            emit({"id": message["id"], "result": result})
            direct_request = {"id": "native-request", "method": "item/tool/call", "params": {
                "threadId": thread, "turnId": "wrong-turn" if os.environ["FIXTURE_MODE"] == "direct-wrong-turn" else turn,
                "callId": "one", "tool": "call_device_tool",
                "arguments": {"name": "calculate", "arguments": {"expression":"1+1"}}}}
            emit(direct_request)
            continue
        event("item/completed", threadId="other-thread", turnId=turn,
              item={"type": "commandExecution"})
        if os.environ.get("FIXTURE_MODE") == "unexpected-tool":
            event("item/started", threadId=thread, turnId=turn, item={"type": "commandExecution"})
        if os.environ.get("FIXTURE_MODE") == "mcp-call":
            event("item/completed", threadId=thread, turnId=turn,
                  item={"type":"mcpToolCall", "server":"ziphap_device", "tool":"calculate"})
        event("item/completed", threadId=thread, turnId=turn,
              item={"type": "agentMessage", "phase": "final_answer", "text": '{"state":"reported_done","answer":"확인","question":""}'})
        event("turn/completed", threadId=thread, turn={"id": turn, "status": "completed"})
    emit({"id": message["id"], "result": result})
'''


class CodexRoomProviderTests(unittest.TestCase):
    def test_quota_retry_reports_a_wait_and_preserves_cancellation(self):
        for stop, expected in (("PROVIDER_TIMEOUT", "PROVIDER_RATE_LIMITED"), ("PROVIDER_CANCELLED", "PROVIDER_CANCELLED")):
            warning = {"method":"error","params":{"threadId":"room","turnId":"t","willRetry":True,
                                                   "error":{"codexErrorInfo":"rateLimitExceeded"}}}
            def receive():
                raise ProviderError(stop)
            seen = []
            with self.assertRaisesRegex(ProviderError, expected):
                AppServer.turn_result(SimpleNamespace(events=deque([warning]),receive=receive), "room", "t", 0,
                                      lambda stage, calls: seen.append((stage, calls)))
            self.assertEqual([("rate_limited", 0)], seen)

    def test_rate_limit_requires_a_matching_turn_and_a_typed_provider_error(self):
        for terminal,expected in (({"codexErrorInfo":"rateLimitExceeded"}, "PROVIDER_RATE_LIMITED"),
                                  ({"codexErrorInfo":{"httpConnectionFailed":{"httpStatusCode":429}}}, "PROVIDER_RATE_LIMITED"),
                                  ({"message":"429 Too Many Requests"}, "PROVIDER_RUN_FAILED")):
            events = deque([
                {"method":"error","params":{"threadId":"old","turnId":"t","willRetry":False,
                                          "error":{"codexErrorInfo":"usageLimitExceeded"}}},
                {"method":"turn/completed","params":{"threadId":"room","turn":{"id":"t","status":"failed","error":terminal}}},
            ])
            with self.assertRaisesRegex(ProviderError, expected):
                AppServer.turn_result(SimpleNamespace(events=events), "room", "t", 0, lambda *args: None)

    def setUp(self):
        root = self.enterContext(tempfile.TemporaryDirectory())
        self.home = Path(root) / "private-room-home"
        self.home.mkdir()
        (self.home / ".ziphap-room-runtime-v1").touch()
        self.trace = Path(root) / "trace.jsonl"
        self.app_server = Path(root) / "fixture.py"
        self.app_server.write_text(APP_SERVER, encoding="utf-8")
        self.config = SimpleNamespace(room_codex_home=self.home, model=None, orchestrate=False)

    def run_fixture(self, room="a" * 64, account="a@example.invalid", mode="", previous_task=None, office_persona=None):
        self.trace.write_text("", encoding="utf-8")
        self.parent_run = str(uuid4())
        env = dict(os.environ, FIXTURE_TRACE=str(self.trace), FIXTURE_ACCOUNT=account, FIXTURE_MODE=mode)
        try:
            with patch("codex_room_provider.build_room_launch", return_value=([sys.executable, "-I", str(self.app_server)], env)):
                return run_room(self.config, {"parentRunId": self.parent_run}, "다음 단계", external_allowed=True, room=room, timeout=10,
                                conversation_context={"version": 1, "recentTurns": [{"text": "이전 대화"}],
                                                      "previousTask": previous_task}, office_persona=office_persona)
        finally:
            self.messages = [json.loads(line) for line in self.trace.read_text(encoding="utf-8").splitlines()]

    def message(self, method):
        return next((value["params"] for value in self.messages if value.get("method") == method), None)

    def test_direct_room_uses_fresh_gateway_and_separate_native_thread(self):
        self.run_fixture()
        old_thread = self.message("turn/start")["threadId"]
        self.config.direct_tools = True
        dispatched = []
        class FakeGateway:
            catalog = None
            def list_tools(self):
                self.catalog = {"calculate": {}}
            def call_tool(self, name, arguments, cancel):
                dispatched.append((name, arguments, cancel.is_set()))
                return True, {"effectVerified": True}
        with patch("codex_room_provider.open_direct_gateway", side_effect=lambda *_: (FakeGateway(), ValueError)) as opened:
            report = self.run_fixture(mode="direct")
            self.assertEqual("확인", report.answer)
            self.assertEqual(1, report.mcp_calls)
            self.assertTrue(self.message("initialize")["capabilities"]["experimentalApi"])
            self.assertEqual(["list_device_tools", "call_device_tool"],
                             [item["name"] for item in self.message("thread/start")["dynamicTools"]])
            new_thread = self.message("turn/start")["threadId"]
            self.assertNotEqual(old_thread, new_thread)
            self.run_fixture(mode="direct")
            self.assertEqual(new_thread, self.message("thread/resume")["threadId"])
            with self.assertRaisesRegex(ProviderError, "ROOM_CODEX_PROTOCOL"):
                self.run_fixture(mode="direct-wrong-turn")
            with self.assertRaisesRegex(ProviderError, "ROOM_CODEX_PROTOCOL"):
                self.run_fixture(mode="direct-duplicate")
        self.assertEqual(4, opened.call_count)
        self.assertEqual([("calculate", {"expression": "1+1"}, False)] * 3, dispatched)

    def test_direct_launch_keeps_the_broker_capability_out_of_the_child(self):
        self.config.executable = Path(sys.executable)
        self.config.executable_sha256 = "pin"
        with (patch("codex_room_provider._pin", return_value=sys.executable),
              patch("codex_room_provider.subscription_environment",
                    return_value={"ZIPHAP_DEVICE_BRIDGE_BOOTSTRAP": "stale-host-value"})):
            args, env = build_room_launch(self.config, {}, self.home, direct=True)
        self.assertFalse(any("mcp_servers." in argument for argument in args))
        self.assertNotIn("ZIPHAP_DEVICE_BRIDGE_BOOTSTRAP", env)
        self.assertIn("features.code_mode_host=true", args)

    def test_unscoped_native_request_creates_only_ephemeral_threads(self):
        self.config.direct_tools = True
        with patch("codex_room_provider.open_direct_gateway", return_value=(object(), ValueError)):
            for _ in range(2):
                self.run_fixture(room=None)
                self.assertTrue(self.message("thread/start")["ephemeral"])
                self.assertIsNone(self.message("thread/resume"))
                self.assertIn("이전 대화", self.message("turn/start")["input"][0]["text"])
        self.assertFalse((self.home / "ziphap-room-index.sqlite3").exists())

    def test_transport_migration_checks_legacy_account_before_forwarding_phone_history(self):
        self.run_fixture()
        self.config.direct_tools = True
        with patch("codex_room_provider.open_direct_gateway", return_value=(object(), ValueError)):
            self.run_fixture(account="another@example.invalid")
        self.assertEqual("다음 단계", self.message("turn/start")["input"][0]["text"])

    def test_reopens_same_thread_without_copying_context_and_isolates_scope_and_account(self):
        self.assertEqual("확인", self.run_fixture().answer)
        self.assertIsNotNone(self.message("thread/start"))
        thread = self.message("turn/start")["threadId"]
        self.assertIn("이전 대화", self.message("turn/start")["input"][0]["text"])
        self.run_fixture()
        self.assertIsNone(self.message("thread/start"))
        self.assertEqual(thread, self.message("thread/resume")["threadId"])
        self.assertEqual("다음 단계", self.message("turn/start")["input"][0]["text"])
        for alternate in ({"room": "b" * 64}, {"account": "other@example.invalid"}):
            self.run_fixture(**alternate)
            self.assertIsNone(self.message("thread/resume"))
            self.assertNotEqual(thread, self.message("turn/start")["threadId"])
        self.assertEqual("다음 단계", self.message("turn/start")["input"][0]["text"])

    def test_direct_room_reuses_the_persona_on_start_and_resume(self):
        self.config.direct_tools = True
        persona = "Test persona: concise, warm and playful in ordinary chat."
        with patch("codex_room_provider.open_direct_gateway", return_value=(object(), ValueError)):
            self.run_fixture(office_persona=persona)
            first = self.message("thread/start")
            thread_id = self.message("turn/start")["threadId"]
            self.run_fixture(office_persona=persona)
            resumed = self.message("thread/resume")

        self.assertEqual(thread_id, resumed["threadId"])
        self.assertIn(persona, first["baseInstructions"])
        self.assertEqual(first["baseInstructions"], resumed["baseInstructions"])

    def test_resumed_thread_gets_fresh_phone_checkpoint_without_stale_turns(self):
        self.run_fixture()
        checkpoint = {"sourceRunId": self.parent_run, "goal": "마지막 일정 검증", "unresolvedEffects": True}
        self.run_fixture(previous_task=checkpoint)
        context = json.loads(self.message("turn/start")["input"][0]["text"])["conversationContext"]
        self.assertEqual(checkpoint, context["previousTask"])
        self.assertEqual([], context["recentTurns"])
        self.run_fixture(account="other@example.invalid", previous_task=checkpoint)
        self.assertEqual("다음 단계", self.message("turn/start")["input"][0]["text"])
        self.run_fixture(account="other@example.invalid", previous_task=checkpoint)
        self.assertEqual("다음 단계", self.message("turn/start")["input"][0]["text"])

    def test_stale_thread_reports_failure_without_creating_a_replacement_or_running_a_turn(self):
        self.run_fixture()
        with self.assertRaisesRegex(ProviderError, "ROOM_CODEX_RESUME_FAILED"):
            self.run_fixture(mode="stale")
        self.assertIsNone(self.message("thread/start"))
        self.assertIsNone(self.message("turn/start"))

    def test_rejects_unexpected_native_execution_for_the_active_turn(self):
        with self.assertRaisesRegex(ProviderError, "UNEXPECTED_AGENT_TOOL"):
            self.run_fixture(mode="unexpected-tool")

    def test_counts_pinned_cli_mcp_event_and_rejects_it_on_native_transport(self):
        self.assertEqual(1, self.run_fixture(mode="mcp-call").mcp_calls)
        self.config.direct_tools = True
        with patch("codex_room_provider.open_direct_gateway", return_value=(object(), ValueError)):
            with self.assertRaisesRegex(ProviderError, "UNEXPECTED_AGENT_TOOL"):
                self.run_fixture(mode="mcp-call")

    def test_room_requires_dedicated_home_and_current_authority(self):
        with patch.dict(os.environ, {"CODEX_HOME": str(self.home)}):
            self.assertIsNone(room_home(self.config))
        (self.home / "config.toml").touch()
        self.assertIsNone(room_home(self.config))
        with self.assertRaisesRegex(ProviderError, "ROOM_CODEX_SCOPE"):
            run_room(self.config, {}, "다음 단계", room="a" * 64)

    def test_native_bundled_skill_catalog_does_not_block_the_next_turn(self):
        self.run_fixture()
        bundled = self.home / "skills" / ".system"
        bundled.mkdir(parents=True)
        (bundled / ".codex-system-skills.marker").touch()
        self.run_fixture()
        self.assertIsNotNone(self.message("thread/resume"))
        (bundled.parent / "custom").mkdir()
        self.assertIsNone(room_home(self.config))


if __name__ == "__main__":
    unittest.main()
