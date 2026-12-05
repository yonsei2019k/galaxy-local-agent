"""Pure child lifecycle controls. No CLI/account/network/device is contacted."""
import hashlib
import json
from pathlib import Path
import tempfile
import threading
from types import SimpleNamespace
import unittest
import uuid
from unittest.mock import Mock, call, patch

import test_agent_bridge as bridge_fixtures

from agent_bridge import AgentBridge, BridgeError
from agent_provider_supervisor import AgentProviderSupervisor, load_config
from codex_agent_provider import AgentReport, ProviderError
from test_provider_conversation_context import fixture as context_fixture

OWNER = "10000000-0000-4000-8000-000000000001"
SID = "20000000-0000-4000-8000-000000000002"


class ProviderSupervisorTests(unittest.TestCase):
    def test_native_config_dispatches_a_transient_turn_without_granting_room_persistence(self):
        with tempfile.TemporaryDirectory() as folder:
            home = Path(folder).resolve()
            cfg = dict(executable=str(home/"codex.exe"), executableSha256="a"*64,
                       deviceGateway=str(home/"gateway.py"), deviceGatewaySha256="b"*64,
                       roomCodexHome=str(home), runtimeDirectory=str(home), workspace=str(home))
            path = home / "agent-provider.json"
            path.write_text(json.dumps(cfg))
            config = load_config(home)
            self.assertTrue(config.direct_tools)
            self.assertIsNone(config.python)
            for invalid in ({**cfg, "mcpScript": str(home/"other")}, {**cfg, "roomCodexHome": None}):
                path.write_text(json.dumps(invalid))
                self.assertIsNone(load_config(home))
            (home/".ziphap-room-runtime-v1").touch()
            bridge, _ = self.fixture()
            bridge.read_recovery_context.return_value = None
            def transient(_cfg, _binding, _request, *, cancelled, **kwargs):
                self.assertNotIn("room", kwargs)
                self.assertFalse(cancelled.wait(.001))
                return AgentReport("reported_done", "ok", "", 1, 0)
            manager = AgentProviderSupervisor(bridge, config, room_runner=transient)
            manager.launch(OWNER, SID, "phone", "synthetic")
            self.assertEqual("ok", self.finished(manager)["report"]["answer"])

    def fixture(self, runner=None):
        bridge = Mock()
        bridge.authenticate_phone.return_value = {"revision": 1}
        bridge.dispatch_authenticated.return_value = (200, {"state": "REVOKED"})
        bridge.bootstrap_agent.return_value = {"sessionId": SID, "parentRunId": OWNER,
                                               "agentCapability": "synthetic_" + "a" * 40, "revision": 1}
        return bridge, AgentProviderSupervisor(bridge, object(), runner or (lambda *a, **kw: AgentReport("reported_done", "synthetic", "", 1, 0)))

    def finished(self, manager):
        for _ in range(100):
            value = manager.status(OWNER, SID, "phone")
            if value["state"] == "FINISHED":
                return value
            threading.Event().wait(.005)
        self.fail("synthetic runner did not finish")

    def test_launch_deduplicates_after_finish_and_report_has_no_effect_verification(self):
        bridge, manager = self.fixture()
        with self.assertRaisesRegex(BridgeError, "PROVIDER_NOT_STARTED"):
            manager.status(OWNER, SID, "phone")
        manager.launch(OWNER, SID, "phone", "synthetic owner request")
        report = self.finished(manager)
        self.assertEqual(report, manager.status(OWNER, SID, "phone"))
        manager.launch(OWNER, SID, "phone", "synthetic owner request")
        bridge.bootstrap_agent.assert_called_once()
        self.assertEqual({"state", "report", "errorCode"}, set(report))
        self.assertNotIn("verified", json.dumps(report).lower())
        self.assertEqual("reported_done", report["report"]["state"])
        self.assertEqual({"providerConfigured": True, "cloudProviders": ["codex"], "activeProviders": 0}, manager.health())

    def test_phone_authority_and_exact_request_are_checked_before_bootstrap(self):
        bridge, manager = self.fixture()
        bridge.authenticate_phone.side_effect = BridgeError("REQUEST_DIGEST", 403)
        with self.assertRaises(BridgeError):
            manager.launch(OWNER, SID, "agent-role", "different prompt")
        bridge.bootstrap_agent.assert_not_called()
        self.assertEqual({}, manager.children)

    def test_different_retry_never_relaunches(self):
        bridge, manager = self.fixture()
        manager.launch(OWNER, SID, "phone", "first")
        self.finished(manager)
        with self.assertRaisesRegex(BridgeError, "PROVIDER_REQUEST_CHANGED"):
            manager.launch(OWNER, SID, "phone", "second")
        bridge.bootstrap_agent.assert_called_once()

    def test_room_launch_requires_scoped_capture_and_never_switches_route_on_retry(self):
        bridge, _ = self.fixture()
        bridge.read_recovery_context.return_value = None

        def room_runner(_config, _bootstrap, _owner_request, *, room, **_):
            self.assertEqual("a" * 64, room)
            return AgentReport("reported_done", "synthetic", "", 1, 0)

        with tempfile.TemporaryDirectory() as folder:
            home = Path(folder)
            manager = AgentProviderSupervisor(bridge, SimpleNamespace(room_codex_home=home), room_runner=room_runner)
            bridge.authenticate_phone.return_value = {"state": "ACTIVE"}
            self.assertEqual({"roomSessionVersions": [1]}, manager.room_capabilities(OWNER, SID, "phone"))
            with self.assertRaisesRegex(BridgeError, "ROOM_CODEX_SCOPE"):
                manager.launch(OWNER, SID, "phone", "current", room="a" * 64)
            bridge.authenticate_phone.return_value["roomPersistenceAllowed"] = True
            with self.assertRaisesRegex(BridgeError, "ROOM_CODEX_UNAVAILABLE"):
                manager.launch(OWNER, SID, "phone", "current", room="a" * 64)
            (home / ".ziphap-room-runtime-v1").touch()
            manager.launch(OWNER, SID, "phone", "current", room="a" * 64)
            self.assertEqual("reported_done", self.finished(manager)["report"]["state"])
            with self.assertRaisesRegex(BridgeError, "ROOM_CODEX_SCOPE_CHANGED"):
                manager.launch(OWNER, SID, "phone", "current")
        bridge.bootstrap_agent.assert_called_once()

    def test_early_question_reconsiders_once_in_same_session_with_remaining_budget(self):
        attempts = []
        def runner(config, bootstrap, request, *, read_recovery=None, timeout, **kwargs):
            attempts.append((bootstrap, request, read_recovery, timeout))
            return AgentReport("needs_input", "", "필수 선택", 3, 1)
        bridge, manager = self.fixture(runner)
        bridge.read_recovery_context.return_value = {"acceptedTools": ["search_web"], "failedReads": []}
        manager.launch(OWNER, SID, "phone", "합성 조사")
        report = self.finished(manager)["report"]
        self.assertEqual(2, len(attempts))
        self.assertEqual(attempts[0][:2], attempts[1][:2])
        self.assertIsNone(attempts[0][2])
        self.assertEqual(bridge.read_recovery_context.return_value, attempts[1][2])
        self.assertLessEqual(attempts[1][3], attempts[0][3])
        self.assertEqual(("needs_input", 6, 2), (report["state"], report["elapsedMs"], report["mcpCalls"]))
        bridge.bootstrap_agent.assert_called_once()

    def test_premature_done_after_reconsideration_uses_one_fenced_public_pass(self):
        seen = []
        def runner(config, bootstrap, request, *, read_recovery=None, timeout, **kwargs):
            seen.append((bootstrap, request, read_recovery, timeout))
            return AgentReport("reported_done", "fixture", "", 4, int(len(seen) != 2))
        bridge, manager = self.fixture(runner)
        gap = {"finishReadGap": True, "remainingReads": ["search_web"]}
        bridge.read_recovery_context.side_effect = [{"remainingReads": ["search_web"]}, gap]
        manager.launch(OWNER, SID, "phone", "fixture request")
        report = self.finished(manager)["report"]
        self.assertEqual(3, len(seen))
        self.assertEqual(gap, seen[2][2])
        self.assertEqual(seen[0][:2], seen[2][:2])
        self.assertLessEqual(seen[2][3], seen[0][3])
        self.assertEqual(2, report["mcpCalls"])
        self.assertEqual(12, report["elapsedMs"])
        bridge.bootstrap_agent.assert_called_once()
        bridge.read_recovery_context.assert_called_with(OWNER, SID, "phone", finish_read_gap=True)

    def test_reported_done_with_form_gap_runs_one_readback_pass(self):
        seen = []
        gap = {"finishBrowserReadback": True, "remainingReads": ["read_pc_browser_page"]}
        def runner(config, bootstrap, request, *, read_recovery=None, timeout, **kwargs):
            seen.append((bootstrap, request, read_recovery, timeout))
            return AgentReport("reported_done", "fixture", "", 4, 1)

        bridge, manager = self.fixture(runner)
        bridge.read_recovery_context.side_effect = [None, gap]
        manager.launch(OWNER, SID, "phone", "fixture form request")
        report = self.finished(manager)["report"]
        self.assertEqual([None, gap], [attempt[2] for attempt in seen])
        self.assertEqual(seen[0][:2], seen[1][:2])
        self.assertEqual(2, report["mcpCalls"])
        bridge.bootstrap_agent.assert_called_once()

    def test_provider_terminal_error_can_finish_once_from_settled_reads(self):
        attempts = []
        def runner(config, bootstrap, request, *, read_recovery=None, timeout, **kwargs):
            attempts.append((bootstrap, request, read_recovery, timeout))
            if read_recovery is None:
                raise ProviderError("PROVIDER_FINAL_FORMAT")
            return AgentReport("reported_done", "verified fixture", "", 2, 0)
        bridge, manager = self.fixture(runner)
        bridge.read_recovery_context.return_value = {"readObservationsComplete": True, "acceptedTools": []}
        manager.launch(OWNER, SID, "phone", "fixture request")
        self.assertEqual("reported_done", self.finished(manager)["report"]["state"])
        self.assertEqual(2, len(attempts))
        self.assertEqual(attempts[0][:2], attempts[1][:2])
        self.assertLessEqual(attempts[1][3], attempts[0][3])
        bridge.read_recovery_context.assert_called_once_with(OWNER, SID, "phone", settled_only=True)
        bridge.bootstrap_agent.assert_called_once()

    def test_extended_budget_reserves_time_to_report_settled_reads_after_timeout(self):
        attempts = []
        def runner(config, bootstrap, request, *, read_recovery=None, timeout, **kwargs):
            attempts.append((read_recovery, timeout))
            if read_recovery is None:
                raise ProviderError("PROVIDER_TIMEOUT")
            return AgentReport("partial", "verified fixture", "", 2, 140)

        for recovery, expected in (
            ({"readObservationsComplete": True, "acceptedTools": []}, None),
            ({"acceptedTools": ["search_web"], "observedReads": []}, "PROVIDER_TIMEOUT"),
        ):
            attempts.clear()
            bridge, manager = self.fixture(runner)
            bridge.authenticate_phone.return_value = {"revision": 1, "providerTimeoutSeconds": 600}
            bridge.read_recovery_context.return_value = recovery
            manager.launch(OWNER, SID, "phone", "fixture request")
            finished = self.finished(manager)
            self.assertEqual((None, 540), attempts[0])
            self.assertEqual(expected, finished["errorCode"])
            if expected is None:
                self.assertEqual(140, finished["report"]["mcpCalls"])
                self.assertEqual(recovery, attempts[1][0])
                self.assertGreater(attempts[1][1], 0)
            else:
                self.assertEqual(1, len(attempts))

    def test_provider_terminal_error_with_unsettled_work_is_not_retried(self):
        def runner(config, bootstrap, request, *, read_recovery=None, **kwargs):
            self.assertIsNone(read_recovery)
            raise ProviderError("PROVIDER_RUN_FAILED")
        bridge, manager = self.fixture(runner)
        bridge.read_recovery_context.return_value = None
        manager.launch(OWNER, SID, "phone", "fixture request")
        self.assertEqual("PROVIDER_RUN_FAILED", self.finished(manager)["errorCode"])
        self.assertEqual([call(OWNER, SID, "phone", settled_only=True),
                          call(OWNER, SID, "phone", finish_read_gap=True)], bridge.read_recovery_context.call_args_list)

    def test_history_reaches_explicitly_supported_runner_without_changing_owner_request_binding(self):
        seen = []
        def runner(config, bootstrap, request, *, conversation_context=None, **kwargs):
            seen.append((request, conversation_context))
            return AgentReport("partial", "현재 요청 결과", "", 1, 0)
        bridge, manager = self.fixture(runner)
        context = context_fixture(); expected = json.loads(json.dumps(context))
        manager.launch(OWNER, SID, "phone", "그 작업 이어서", conversation_context=context)
        result = self.finished(manager)
        context["recentTurns"][0]["text"] = "caller mutation after capture"
        self.assertEqual([("그 작업 이어서", expected)], seen)
        bound_requests = [call.kwargs["owner_request"] for call in bridge.authenticate_phone.call_args_list
                          if call.kwargs["owner_request"] is not None]
        self.assertTrue(bound_requests)
        self.assertTrue(all(request == "그 작업 이어서" for request in bound_requests))
        self.assertEqual(hashlib.sha256("그 작업 이어서".encode()).hexdigest(), manager.children[SID].digest)
        self.assertEqual("partial", result["report"]["state"])
        self.assertNotIn("recentTurns", repr(manager.children[SID]))
        self.assertNotIn("recentTurns", json.dumps(result))

    def test_context_is_part_of_retry_identity_including_terminal_runs(self):
        calls = []
        def runner(*args, conversation_context=None, **kwargs):
            calls.append(conversation_context); return AgentReport("partial", "synthetic", "", 1, 0)
        bridge, manager = self.fixture(runner)
        context = context_fixture()
        manager.launch(OWNER, SID, "phone", "current", context); self.finished(manager)
        manager.launch(OWNER, SID, "phone", "current", dict(reversed(list(context.items()))))
        for changed in (None, context | {"previousTask": None}):
            with self.assertRaisesRegex(BridgeError, "PROVIDER_CONTEXT_CHANGED"):
                manager.launch(OWNER, SID, "phone", "current", changed)
        self.assertEqual(1, len(calls)); bridge.bootstrap_agent.assert_called_once()

    def test_new_context_on_legacy_sid_cannot_silently_reuse_the_prior_report(self):
        bridge, manager = self.fixture()
        manager.launch(OWNER, SID, "phone", "current"); self.finished(manager)
        with self.assertRaisesRegex(BridgeError, "PROVIDER_CONTEXT_CHANGED"):
            manager.launch(OWNER, SID, "phone", "current", context_fixture())
        bridge.bootstrap_agent.assert_called_once()

    def test_nonempty_context_requires_declared_runner_support_before_bootstrap(self):
        def legacy(config, bootstrap, request, *, external_allowed, cancelled, timeout):
            self.fail("legacy runtime must not discard context")
        def opaque(*args, **kwargs):
            self.fail("generic kwargs are not an explicit context contract")
        for runner in (legacy, opaque):
            bridge, manager = self.fixture(runner)
            with self.assertRaisesRegex(BridgeError, "PROVIDER_CONTEXT_UNSUPPORTED"):
                manager.launch(OWNER, SID, "phone", "current", context_fixture())
            bridge.bootstrap_agent.assert_not_called(); self.assertEqual({}, manager.children)

    def test_invalid_context_never_gets_authority_or_launches(self):
        bridge, manager = self.fixture()
        for context in ({}, context_fixture() | {"approval": True}, context_fixture() | {"version": True}):
            with self.assertRaisesRegex(BridgeError, "INVALID_CONVERSATION_CONTEXT"):
                manager.launch(OWNER, SID, "phone", "current", context)
        bridge.authenticate_phone.assert_not_called(); bridge.bootstrap_agent.assert_not_called()

    def test_explicit_empty_history_remains_compatible_with_legacy_runner(self):
        def legacy(config, bootstrap, request, *, external_allowed, cancelled, timeout):
            return AgentReport("partial", "synthetic", "", 1, 0)
        _, manager = self.fixture(legacy)
        manager.launch(OWNER, SID, "phone", "current", {"version": 1, "recentTurns": [], "previousTask": None})
        self.assertEqual("partial", self.finished(manager)["report"]["state"])

    def test_cancellation_is_owned_and_revocation_reaches_child(self):
        started = threading.Event(); release = threading.Event(); observed = []
        def runner(*args, **kwargs):
            started.set(); self.assertTrue(release.wait(2))
            observed.append(kwargs["cancelled"].is_set())
            raise ProviderError("PROVIDER_CANCELLED")
        bridge, manager = self.fixture(runner)
        manager.launch(OWNER, SID, "phone", "owner")
        self.assertTrue(started.wait(1))
        self.assertEqual("CANCELLING", manager.cancel(OWNER, SID, "phone")["state"])
        release.set(); result = self.finished(manager)
        self.assertEqual([True], observed)
        self.assertIsNone(result["report"])
        self.assertEqual("PROVIDER_CANCELLED", result["errorCode"])

    def test_live_authority_revocation_without_explicit_cancel_stops_child(self):
        started = threading.Event(); release = threading.Event(); observed = []
        def runner(*args, **kwargs):
            started.set(); self.assertTrue(release.wait(2))
            observed.append(kwargs["cancelled"].is_set())
            raise ProviderError("PROVIDER_CANCELLED")
        bridge, manager = self.fixture(runner)
        manager.launch(OWNER, SID, "phone", "owner")
        self.assertTrue(started.wait(1))
        bridge.authenticate_phone.side_effect = BridgeError("SESSION_EXPIRED", 410)
        release.set()
        for _ in range(100):
            with manager.lock:
                if manager.children[SID].state == "FINISHED": break
            threading.Event().wait(.005)
        self.assertEqual([True], observed)

    def test_unconfigured_and_duplicate_config_fail_closed(self):
        bridge, _ = self.fixture()
        manager = AgentProviderSupervisor(bridge, None)
        with self.assertRaisesRegex(BridgeError, "PROVIDER_NOT_CONFIGURED"):
            manager.launch(OWNER, SID, "phone", "owner")
        with tempfile.TemporaryDirectory() as root:
            self.assertIsNone(load_config(root))
            Path(root, "agent-provider.json").write_text('{"executable":"a","executable":"b"}')
            self.assertIsNone(load_config(root))

    def test_status_cancel_require_phone_role_even_after_finished(self):
        bridge, manager = self.fixture()
        manager.launch(OWNER, SID, "phone", "owner"); self.finished(manager)
        bridge.authenticate_phone.side_effect = BridgeError("CAPABILITY_ROLE", 403)
        for operation in (manager.status, manager.cancel):
            with self.assertRaises(BridgeError): operation(OWNER, SID, "agent")

    def test_more_than_64_finished_runs_do_not_permanently_lock_provider(self):
        bridge, manager = self.fixture()
        first = None
        for index in range(70):
            sid = str(uuid.uuid4());first = first or sid
            manager.launch(OWNER, sid, "phone", "synthetic request")
            for _ in range(100):
                if manager.status(OWNER, sid, "phone")["state"] == "FINISHED":break
                threading.Event().wait(.005)
            self.assertEqual("FINISHED",manager.status(OWNER,sid,"phone")["state"])
        self.assertLessEqual(len(manager.children),64)
        self.assertNotIn(first,manager.children)
        self.assertEqual(70,bridge.bootstrap_agent.call_count)
        self.assertGreaterEqual(bridge.dispatch_authenticated.call_count,6)
        # Eviction first revokes the old broker authority; no terminal replay cache is silently dropped.
        self.assertTrue(all(call.args[1].endswith("/cancel") for call in bridge.dispatch_authenticated.call_args_list))

    def test_terminal_eviction_failure_preserves_replay_receipt_and_blocks_fresh_launch(self):
        bridge, manager = self.fixture()
        for index in range(64):
            sid = str(uuid.uuid4());manager.launch(OWNER,sid,"phone","request")
            for _ in range(100):
                if manager.status(OWNER,sid,"phone")["state"] == "FINISHED":break
                threading.Event().wait(.005)
        before = set(manager.children)
        bridge.dispatch_authenticated.side_effect = BridgeError("SYNTHETIC_REVOKE_FAILURE",503)
        with self.assertRaises(BridgeError):manager.launch(OWNER,str(uuid.uuid4()),"phone","request")
        self.assertEqual(before,set(manager.children))
        self.assertEqual(64,bridge.bootstrap_agent.call_count)

    def test_progress_is_bounded_sanitized_and_old_runner_signature_remains_compatible(self):
        def runner(config,bootstrap,request,*,external_allowed,cancelled,timeout):
            return AgentReport("partial","synthetic","",1,0)
        _, manager = self.fixture(runner)
        manager.launch(OWNER,SID,"phone","request");self.assertNotIn("progress",self.finished(manager))
        def reported(*args,progress,**kwargs):
            progress({"stage":"hidden_reasoning","text":"must not display"})
            progress({"stage":"tool_running","calls":True})
            progress({"stage":"planning","calls":0,"text":"private prompt","sequence":999,"elapsedMs":99999999})
            progress({"stage":"tool_running","calls":0,"toolName":"save_note"})
            for _ in range(600):progress({"stage":"tool_returned","calls":1,"reasoning":"secret"})
            return AgentReport("reported_done","synthetic","",1,1)
        bridge, manager = self.fixture(reported)
        bridge.authenticate_phone.return_value = {"revision":1,"tools":[{"name":"save_note"}]}
        manager.launch(OWNER,SID,"phone","request");value=self.finished(manager)
        self.assertEqual({"sequence","stage","elapsedMs","calls"},set(value["progress"]))
        self.assertEqual(512,value["progress"]["sequence"])
        self.assertEqual("tool_returned",value["progress"]["stage"])
        self.assertEqual(1,value["progress"]["calls"])
        self.assertNotIn("secret",json.dumps(value));self.assertNotIn("private prompt",json.dumps(value))

    def test_cancelled_runner_cannot_publish_late_success(self):
        started = threading.Event();release = threading.Event()
        def runner(*args,**kwargs):
            started.set();release.wait(2)
            return AgentReport("reported_done","late untrusted answer","",1,0)
        _, manager=self.fixture(runner)
        manager.launch(OWNER,SID,"phone","request");self.assertTrue(started.wait(1))
        manager.cancel(OWNER,SID,"phone");release.set();result=self.finished(manager)
        self.assertIsNone(result["report"]);self.assertEqual("PROVIDER_CANCELLED",result["errorCode"])

    def test_generic_failure_with_unconfirmed_revoke_blocks_idle_and_new_work_until_reconciled(self):
        def failed(*args,**kwargs):raise RuntimeError("synthetic failure")
        bridge,manager=self.fixture(failed)
        bridge.dispatch_authenticated.side_effect=BridgeError("SYNTHETIC_REVOKE_FAILURE",503)
        manager.launch(OWNER,SID,"phone","request")
        for _ in range(100):
            with manager.lock:
                if manager.children[SID].state=="REVOCATION_UNCONFIRMED":break
            threading.Event().wait(.005)
        self.assertEqual("REVOCATION_UNCONFIRMED",manager.status(OWNER,SID,"phone")["state"])
        self.assertEqual(1,manager.health()["activeProviders"])
        with self.assertRaisesRegex(BridgeError,"PROVIDER_BUSY"):manager.launch(OWNER,str(uuid.uuid4()),"phone","new request")
        bridge.dispatch_authenticated.side_effect=None
        bridge.dispatch_authenticated.return_value=(200,{"state":"REVOKED"})
        self.assertEqual(0,manager.health()["activeProviders"])
        self.assertEqual("FINISHED",manager.status(OWNER,SID,"phone")["state"])

    def test_cancel_and_report_publication_share_the_same_gate(self):
        started=threading.Event();release=threading.Event()
        def runner(*args,**kwargs):
            started.set();release.wait(2);return AgentReport("reported_done","must not publish after cancel","",1,0)
        _,manager=self.fixture(runner);manager.launch(OWNER,SID,"phone","request");self.assertTrue(started.wait(1))
        with manager.lock:
            release.set()
            manager.cancel(OWNER,SID,"phone")
        value=self.finished(manager)
        self.assertIsNone(value["report"]);self.assertEqual("PROVIDER_CANCELLED",value["errorCode"])

    def real_fixture(self):
        owner = str(uuid.uuid4()); request = "synthetic lifecycle owner request"
        bridge = AgentBridge()
        status, created = bridge.dispatch_authenticated("POST", "/v1/agent/sessions", owner, {
            "version": 1, "parentRunId": owner, "projectBinding": "synthetic-project", "authorityRevision": 1,
            "allowExternalAgent": True, "expiresAfterMs": 60000, "pcWorkspaceProfile": "phone-only",
            "requestDigest": hashlib.sha256(request.encode()).hexdigest(),
            "phoneTools": [{"name": "save_note", "description": "synthetic note",
                            "inputSchema": {"type": "object", "properties": {"content": {"type": "string"}},
                                            "required": ["content"], "additionalProperties": False}}]})
        self.assertEqual(201, status)
        sid, phone = created["sessionId"], created["phoneCapability"]
        path = "/v1/agent/sessions/" + sid
        self.assertEqual(200, bridge.dispatch_authenticated("GET", path, owner, capability=phone)[0])
        started, release = threading.Event(), threading.Event(); self.addCleanup(release.set)
        def runner(*args, **kwargs):
            started.set()
            if not release.wait(2): raise ProviderError("PROVIDER_TIMEOUT")
            raise ProviderError("PROVIDER_RUN_FAILED")
        manager = AgentProviderSupervisor(bridge, object(), runner)
        manager.launch(owner, sid, phone, request); self.assertTrue(started.wait(1))
        agent = bridge.bootstrap_agent(owner, sid, local_authenticated=True)["agentCapability"]
        call_id = str(uuid.uuid4())
        self.assertEqual(202, bridge.dispatch_authenticated("POST", path + "/call", owner,
            {"callId": call_id, "tool": "save_note", "arguments": {"content": "synthetic"}}, agent)[0])
        return bridge, manager, owner, sid, phone, path, call_id, release

    def test_actual_broker_queued_call_is_cancelled_before_provider_cancel_ack(self):
        bridge, manager, owner, sid, phone, path, call_id, release = self.real_fixture()
        manager.cancel(owner, sid, phone)
        call = next(row for row in bridge.task_evidence(owner, sid, phone)["phoneCalls"] if row["callId"] == call_id)
        self.assertEqual("CANCELLED", call["state"])
        release.set()

    def test_actual_broker_claimed_call_stays_unknown_after_cancel_never_requeued(self):
        bridge, manager, owner, sid, phone, path, call_id, release = self.real_fixture()
        _, current = bridge.dispatch_authenticated("GET", path, owner, capability=phone)
        self.assertEqual(200, bridge.dispatch_authenticated("POST", path + "/claim", owner,
            {"callId": call_id, "sequence": 1, "revision": current["revision"]}, phone)[0])
        manager.cancel(owner, sid, phone)
        call = next(row for row in bridge.task_evidence(owner, sid, phone)["phoneCalls"] if row["callId"] == call_id)
        self.assertEqual("UNKNOWN_EFFECT", call["state"])
        release.set()

    def test_actual_broker_provider_failure_revokes_queued_call_before_finished(self):
        bridge, manager, owner, sid, phone, path, call_id, release = self.real_fixture()
        release.set()
        for _ in range(200):
            state = manager.status(owner, sid, phone)
            if state["state"] == "FINISHED": break
            threading.Event().wait(.005)
        self.assertEqual("FINISHED", state["state"])
        self.assertEqual("PROVIDER_RUN_FAILED", state["errorCode"])
        call = next(row for row in bridge.task_evidence(owner, sid, phone)["phoneCalls"] if row["callId"] == call_id)
        self.assertEqual("CANCELLED", call["state"])

    def test_provider_stop_after_note_read_finishes_the_existing_app_observation(self):
        self._assert_recovery_after_note_read(malformed_report=False)

    def test_invalid_provider_report_after_note_read_finishes_the_existing_app_observation(self):
        self._assert_recovery_after_note_read(malformed_report=True)

    def test_bad_report_after_recovered_observation_gets_a_read_only_final_response(self):
        self._assert_recovery_after_note_read(malformed_report=False, malformed_after_recovery=True)

    def _assert_recovery_after_note_read(self, *, malformed_report, malformed_after_recovery=False):
        fixture = bridge_fixtures.AgentBridgePlanTests()
        fixture.setUp()
        fixture.grant["parentRunId"] = fixture.owner = bridge_fixtures.uid()
        fixture.grant["phoneTools"] = [
            bridge_fixtures.note_tool() | {"name": "read_note"},
            bridge_fixtures.clock_tool() | {"name": "read_screen"},
        ]
        fixture._register()
        fixture.accept(fixture.plan(["read_note", "read_screen"]))
        attempts = []

        def settle(tool, arguments, content):
            proposal, (status, _) = fixture.propose(tool, arguments)
            self.assertEqual(202, status)
            _, claim = fixture.claim(proposal)
            _, (status, _) = fixture.post_result(proposal, claim, bridge_fixtures.verified(content))
            self.assertEqual(200, status)

        def runner(*args, read_recovery=None, **kwargs):
            attempts.append(read_recovery)
            if read_recovery is None:
                settle("read_note", {"content": "record to compare"}, "expected order A42")
                if malformed_report:
                    return AgentReport("unknown", "malformed", "", 1, 1)
                raise ProviderError("PROVIDER_FINAL_FORMAT")
            if read_recovery.get("readObservationsComplete"):
                self.assertTrue(malformed_after_recovery)
                self.assertEqual([], read_recovery["acceptedTools"])
                self.assertEqual((403, {"error": "RECOVERY_FINAL_ANSWER_ONLY"}),
                                 fixture.propose("read_screen")[1])
                self.assertEqual(["expected order A42", "active order A42"],
                                 [entry["result"] for entry in read_recovery["observedReads"]])
                return AgentReport("reported_done", "A42 matches", "", 1, 0)
            self.assertEqual(["read_screen"], read_recovery["remainingReads"])
            self.assertEqual("expected order A42", read_recovery["observedReads"][0]["result"])
            settle("read_screen", {}, "active order A42")
            if malformed_after_recovery:
                return AgentReport("unknown", "malformed", "", 1, 1)
            return AgentReport("reported_done", "A42 matches", "", 1, 1)

        manager = AgentProviderSupervisor(fixture.broker, object(), runner)
        manager.launch(fixture.owner, fixture.sid, fixture.phone, fixture.owner_text)
        for _ in range(200):
            state = manager.status(fixture.owner, fixture.sid, fixture.phone)
            if state["state"] == "FINISHED":
                break
            threading.Event().wait(.005)
        self.assertEqual("FINISHED", state["state"])
        self.assertIsNotNone(state["report"], state.get("errorCode"))
        self.assertEqual("A42 matches", state["report"]["answer"])
        self.assertEqual(3 if malformed_after_recovery else 2, len(attempts))

    def test_provider_stop_after_pc_page_open_only_recovers_the_authorized_read(self):
        opened, read = "open_pc_browser_page", "read_pc_browser_page"
        search = "search_shopping"
        cases = [
            (False, False, False, False, True),
            (False, True, False, False, True),
            (True, True, False, False, False),
            (False, True, True, True, True),
            (True, True, True, True, False),
            (False, True, True, False, False),
        ]
        for login_required, alternate_search, timeout, extended, recover in cases:
            with self.subTest(login_required=login_required, alternate_search=alternate_search,
                              timeout=timeout, extended=extended):
                fixture = bridge_fixtures.AgentBridgePlanTests()
                fixture.setUp()
                fixture.grant["parentRunId"] = fixture.owner = bridge_fixtures.uid()
                fixture.grant["phoneTools"] = [bridge_fixtures.clock_tool() | {"name": name} for name in (opened, read)]
                plan_tools = [opened, read]
                if alternate_search:
                    fixture.grant["phoneTools"].append(bridge_fixtures.note_tool() | {"name": search})
                    plan_tools.insert(0, search)
                fixture._register(max_calls=bridge_fixtures.MAX_EXTENDED_CALLS if extended else bridge_fixtures.MAX_CALLS)
                fixture.accept(fixture.plan(plan_tools))
                attempts = []
                failure = "PROVIDER_TIMEOUT" if timeout else "PROVIDER_RUN_FAILED"

                def settle(tool, args, result):
                    proposal, (status, _) = fixture.propose(tool, args)
                    self.assertEqual(202, status)
                    _, claim = fixture.claim(proposal)
                    _, (status, _) = fixture.post_result(proposal, claim, result)
                    self.assertEqual(200, status)

                def observe(tool, page):
                    settle(tool, {}, bridge_fixtures.verified(json.dumps(page)))

                def runner(config, bootstrap, request, *, read_recovery=None, **kwargs):
                    attempts.append((bootstrap["sessionId"], request))
                    if read_recovery is None:
                        if alternate_search:
                            settle(search, {"content": "primary source"}, {
                                "success": False, "verification": "FAILED", "effectNotApplied": True,
                                "content": "unavailable",
                            })
                            settle(search, {"content": "alternate source"}, bridge_fixtures.verified('{"total":120000}'))
                        observe(opened, {"snapshotId": "synthetic-page", "loginRequired": login_required})
                        raise ProviderError(failure)
                    self.assertTrue(read_recovery["finishBrowserReadback"])
                    self.assertEqual([read], read_recovery["remainingReads"])
                    self.assertEqual(403, fixture.propose(opened)[1][0])
                    observe(read, {"snapshotId": "synthetic-page", "loginRequired": False, "title": "Verified"})
                    return AgentReport("reported_done", "Verified", "", 1, 1)

                binding = (fixture.owner, fixture.sid, fixture.phone)
                manager = AgentProviderSupervisor(fixture.broker, object(), runner)
                manager.launch(*binding, fixture.owner_text)
                for _ in range(200):
                    state = manager.status(*binding)
                    if state["state"] == "FINISHED":
                        break
                    threading.Event().wait(.005)
                self.assertEqual("FINISHED", state["state"])
                if not recover:
                    self.assertEqual(failure, state["errorCode"])
                    self.assertEqual([(fixture.sid, fixture.owner_text)], attempts)
                else:
                    self.assertIsNone(state["errorCode"])
                    self.assertEqual("Verified", state["report"]["answer"])
                    self.assertEqual([(fixture.sid, fixture.owner_text)] * 2, attempts)
                    evidence = fixture.broker.task_evidence(*binding)
                    expected_tools = ([search, search] if alternate_search else []) + [opened, read]
                    self.assertEqual(expected_tools, [row["tool"] for row in evidence["phoneCalls"]])
                    self.assertEqual([], evidence["unresolvedCalls"])

    def test_question_after_a_missing_public_source_can_take_one_alternate_read(self):
        for missing in (True, False):
            with self.subTest(missing=missing):
                fixture = bridge_fixtures.AgentBridgePlanTests()
                fixture.setUp()
                fixture.grant["parentRunId"] = fixture.owner = bridge_fixtures.uid()
                fixture.grant["phoneTools"] = [bridge_fixtures.note_tool() | {"name": "read_webpage"}]
                fixture._register()
                fixture.accept(fixture.plan(["read_webpage"]))
                attempts = []

                def observe(target, result):
                    proposal, (status, _) = fixture.propose("read_webpage", {"content": target})
                    self.assertEqual(202, status)
                    _, claim = fixture.claim(proposal)
                    _, (status, _) = fixture.post_result(proposal, claim, result)
                    self.assertEqual(200, status)

                def runner(*args, read_recovery=None, **kwargs):
                    attempts.append(read_recovery)
                    if read_recovery is None:
                        observe("stored address", {"success": False, "verification": "FAILED",
                                "effectNotApplied": True, "content": "Unavailable"})
                        observe("navigation index" if missing else "stored address", bridge_fixtures.verified())
                        return AgentReport("needs_input", "", "Which address should I try?", 1, 2)
                    self.assertEqual(["read_webpage"], read_recovery["alternateTargetReads"])
                    self.assertEqual([], read_recovery["remainingReads"])
                    observe("replacement address", bridge_fixtures.verified("Confirmed replacement"))
                    return AgentReport("reported_done", "Confirmed replacement", "", 1, 1)

                manager = AgentProviderSupervisor(fixture.broker, object(), runner)
                manager.launch(fixture.owner, fixture.sid, fixture.phone, fixture.owner_text)
                for _ in range(200):
                    state = manager.status(fixture.owner, fixture.sid, fixture.phone)
                    if state["state"] == "FINISHED":
                        break
                    threading.Event().wait(.005)
                self.assertEqual("FINISHED", state["state"])
                self.assertEqual("reported_done" if missing else "needs_input", state["report"]["state"])
                self.assertEqual(2 if missing else 1, len(attempts))

    def test_partial_and_question_request_distinct_recovery_checks(self):
        for state in ("partial", "failed", "needs_input", "reported_done"):
            with self.subTest(state=state):
                def runner(config, bootstrap, request, *, read_recovery=None, **kwargs):
                    return AgentReport(state, "synthetic", "", 3, 1)
                bridge, manager = self.fixture(runner)
                bridge.read_recovery_context.return_value = None
                manager.launch(OWNER, SID, "phone", "synthetic request")
                self.finished(manager)
                expected = [call(OWNER, SID, "phone", before_plan=state != "reported_done",
                                 continue_partial_reads=state == "partial",
                                 reconsider_public_read_question=state == "needs_input")]
                if state in {"partial", "reported_done"}:
                    expected.append(call(OWNER, SID, "phone", finish_read_gap=True))
                self.assertEqual(expected, bridge.read_recovery_context.call_args_list)

    def test_partial_recovery_executes_only_a_different_target_on_the_original_broker_session(self):
        fixture = bridge_fixtures.AgentBridgePlanTests()
        fixture.setUp()
        fixture.owner = bridge_fixtures.uid()
        fixture.grant["parentRunId"] = fixture.owner
        fixture.grant["phoneTools"] = [bridge_fixtures.note_tool() | {"name": "read_note"}]
        fixture._register()
        fixture.accept(fixture.plan(["read_note"]))
        first_args, next_args = {"content": "synthetic A"}, {"content": "synthetic B"}
        attempts = []
        executed = []

        def verify_phone_read(arguments):
            proposed, (status, _) = fixture.propose("read_note", arguments)
            self.assertEqual(202, status)
            _, ack = fixture.claim(proposed)
            _, (result_status, _) = fixture.post_result(proposed, ack, bridge_fixtures.verified(arguments["content"]))
            self.assertEqual(200, result_status)
            executed.append(arguments)

        def runner(config, bootstrap, request, *, read_recovery=None, **kwargs):
            attempts.append((bootstrap["sessionId"], request))
            if read_recovery is None:
                verify_phone_read(first_args)
                return AgentReport("partial", "first observed", "", 1, 1)
            self.assertEqual([first_args], [row["arguments"] for row in read_recovery["observedReads"]])
            self.assertEqual([], read_recovery["remainingReads"])
            self.assertEqual(["read_note"], read_recovery["alternateTargetReads"])
            before = fixture.phone_request("GET")[1]["lastSequence"]
            _, (status, repeated) = fixture.propose("read_note", first_args)
            self.assertEqual((200, "RECOVERY_READ_REPEAT"), (status, repeated["reason"]))
            self.assertEqual(before, fixture.phone_request("GET")[1]["lastSequence"])
            verify_phone_read(next_args)
            return AgentReport("reported_done", "both observed", "", 1, 2)

        manager = AgentProviderSupervisor(fixture.broker, object(), runner)
        binding = (fixture.owner, fixture.sid, fixture.phone)
        with patch("agent_provider_supervisor._event") as event:
            manager.launch(*binding, fixture.owner_text)
            for _ in range(200):
                state = manager.status(*binding)
                if state["state"] == "FINISHED":
                    break
                threading.Event().wait(.005)
            self.assertEqual("FINISHED", state["state"])
            self.assertIsNone(state["errorCode"])
            self.assertEqual(["RECONSIDER_READ", "REPORT_REPORTED_DONE"], [call.args[0] for call in event.call_args_list])
        self.assertEqual("reported_done", state["report"]["state"])
        self.assertEqual([(fixture.sid, fixture.owner_text)] * 2, attempts)
        self.assertEqual([first_args, next_args], executed)
        evidence = fixture.broker.task_evidence(*binding)
        self.assertEqual([1, 2], [row["sequence"] for row in evidence["phoneCalls"]])
        self.assertEqual([], evidence["unresolvedCalls"])

    def test_long_read_preserves_requested_facts_and_continues_the_other_lookup(self):
        fixture = bridge_fixtures.AgentBridgePlanTests()
        fixture.setUp()
        fixture.grant["parentRunId"] = fixture.owner = bridge_fixtures.uid()
        fixture.owner_text = "메모 첫 줄의 장소랑 지금 시각을 같이 알려줘."
        fixture.grant["requestDigest"] = hashlib.sha256(fixture.owner_text.encode()).hexdigest()
        fixture.grant["phoneTools"] = [bridge_fixtures.note_tool() | {"name": "read_note"}, bridge_fixtures.clock_tool()]
        fixture._register()
        fixture.accept(fixture.plan(["read_note", "get_current_datetime"]))
        args = {"content": "약속 메모"}

        def read(name, arguments, content):
            call, (status, _) = fixture.propose(name, arguments)
            self.assertEqual(202, status)
            _, ack = fixture.claim(call)
            self.assertEqual(200, fixture.post_result(call, ack, bridge_fixtures.verified(content))[1][0])

        def runner(config, bootstrap, request, *, read_recovery=None, **kwargs):
            self.assertEqual(fixture.owner_text, request)
            if read_recovery is None:
                read("read_note", args, "장소는 도서관이에요.\n" + "뒤쪽 기록\n" * 2000)
                return AgentReport("partial", "장소는 도서관이에요. 지금 시각은 아직 못 봤어요.", "", 1, 1)
            self.assertEqual(["get_current_datetime"], read_recovery["remainingReads"])
            self.assertEqual(["read_note"], read_recovery["completedReadTools"])
            self.assertTrue(read_recovery["observationsOmitted"])
            self.assertEqual([], read_recovery["observedReads"])
            excerpt = read_recovery["observedExcerpt"]
            self.assertEqual(("read_note", args), (excerpt["tool"], excerpt["arguments"]))
            self.assertEqual("장소는 도서관이에요.", excerpt["start"].splitlines()[0])
            self.assertLessEqual(len(bridge_fixtures.canonical(read_recovery)), 16384)
            self.assertEqual("RECOVERY_READ_REPEAT", fixture.propose("read_note", args)[1][1]["reason"])
            read("get_current_datetime", {}, "오후 3시")
            return AgentReport("reported_done", "약속 장소는 도서관이고 지금은 오후 3시예요.", "", 1, 2)

        manager = AgentProviderSupervisor(fixture.broker, object(), runner)
        binding = fixture.owner, fixture.sid, fixture.phone
        manager.launch(*binding, fixture.owner_text)
        for _ in range(200):
            state = manager.status(*binding)
            if state["state"] == "FINISHED":
                break
            threading.Event().wait(.005)
        self.assertEqual("FINISHED", state["state"])
        self.assertIsNone(state["errorCode"])
        self.assertEqual("reported_done", state["report"]["state"])
        self.assertEqual(["read_note", "get_current_datetime"],
                         [row["tool"] for row in fixture.broker.task_evidence(*binding)["phoneCalls"]])


class OfficePersonaTests(ProviderSupervisorTests):
    def test_persona_reaches_only_runners_declaring_the_keyword(self):
        seen = []
        def declaring(config, bootstrap, request, *, office_persona=None, **kwargs):
            seen.append(("declaring", office_persona))
            return AgentReport("partial", "x", "", 1, 0)
        def legacy(config, bootstrap, request, **kwargs):
            seen.append(("legacy", sorted(kwargs)))
            return AgentReport("partial", "x", "", 1, 0)
        bridge, manager = self.fixture(declaring)
        manager.launch(OWNER, SID, "phone", "요청", office_persona="합성\n페르소나")
        self.finished(manager)
        self.assertEqual([("declaring", "합성\n페르소나")], seen)
        bridge, manager = self.fixture(legacy)
        seen.clear()
        manager.launch(OWNER, SID, "phone", "요청", office_persona="합성 페르소나")
        self.finished(manager)
        self.assertEqual("legacy", seen[0][0]); self.assertNotIn("office_persona", seen[0][1])

    def test_persona_does_not_change_request_identity(self):
        bridge, manager = self.fixture()
        manager.launch(OWNER, SID, "phone", "요청", office_persona="합성 페르소나")
        self.finished(manager)
        self.assertEqual(hashlib.sha256("요청".encode()).hexdigest(), manager.children[SID].digest)
        manager.launch(OWNER, SID, "phone", "요청")  # same identity without persona still deduplicates

    def test_invalid_persona_is_rejected_before_authority(self):
        for bad in ("a\x00b", "a\x07b", "x" * 6001, "", " lead", "trail ", 5, b"x", ["x"]):
            bridge, manager = self.fixture()
            with self.assertRaises(BridgeError) as caught:
                manager.launch(OWNER, SID, "phone", "요청", office_persona=bad)
            self.assertEqual("INVALID_OFFICE_PERSONA", caught.exception.code)
            bridge.bootstrap_agent.assert_not_called()
        bridge, manager = self.fixture()
        manager.launch(OWNER, SID, "phone", "요청", office_persona="x" * 6000)


if __name__ == "__main__":
    unittest.main()
