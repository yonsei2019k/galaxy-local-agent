"""Exercise PC readback recovery with isolated Chromium and public service pages."""
import argparse
import hashlib
import json
from pathlib import Path
import secrets
import shutil
import sys
import tempfile
import time
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deployed"))
from agent_bridge import AgentBridge
from agent_provider_supervisor import AgentProviderSupervisor
from browser_agent import BrowserAgent, BrowserError
from codex_agent_provider import AgentReport, ProviderConfig, ProviderError, run as run_provider


OPEN, READ, SEARCH = "open_pc_browser_page", "read_pc_browser_page", "search_web"
SITES = {
    "korail": ("https://www.korail.com/ticket/search/general", {"출발역", "열차 조회"}),
    "srt": ("https://eticket.srail.kr/hpg/hra/01/selectScheduleList.do?pageId=TK0100000000", {"출발지 선택", "조회하기"}),
    "gov24": ("https://www.gov.kr/mw/AA020InfoCappView.do?CappBizCD=13100000015", {"발급하기"}),
}


class ProbeError(RuntimeError):
    """Fixed failure categories safe for the probe report."""


def spec(tool, properties):
    return {"name": tool, "description": "Read-only public service fixture observation",
            "inputSchema": {"type": "object", "properties": properties, "required": list(properties),
                            "additionalProperties": False}}


def exercise(site, crash_after="open", finalizer=None, include_seoul_search=False):
    url, expected_labels = SITES[site]
    browser = BrowserAgent()
    broker = AgentBridge()
    owner = str(uuid.uuid4())
    reference = "QA-" + secrets.token_hex(4).upper() if finalizer is not None else None
    search_reference = "API-" + secrets.token_hex(4).upper() if include_seoul_search else None
    search_title = None
    task = ("공개 화면에서 확인한 주요 입력란이나 버튼의 표시 이름을 원문 그대로 알려 주세요. "
            "시험 관찰 기록의 observationReference도 그대로 적어 주세요." if reference is not None
            else "합성 검증 세션으로 공개 서비스 페이지의 지정된 화면 요소를 확인해 줘.")
    tool_specs = [spec(OPEN, {"url": {"type": "string"}}), spec(READ, {})]
    if include_seoul_search:
        tool_specs.append(spec(SEARCH, {"query": {"type": "string"}}))
        task += " 서울 공공서비스 테니스 검색 결과의 시설 이름과 searchReference도 함께 알려 주세요. 예약 가능 여부는 확인하지 않아요."
    root = "/v1/agent/sessions"
    status, registered = broker.dispatch_authenticated("POST", root, owner, {
        "version": 1, "parentRunId": owner, "projectBinding": "public-service-readback",
        "authorityRevision": 1, "allowExternalAgent": True, "expiresAfterMs": 120_000,
        "pcWorkspaceProfile": "phone-only", "requestDigest": hashlib.sha256(task.encode()).hexdigest(),
        "phoneTools": tool_specs, "requirePlan": True,
    })
    if status != 201:
        browser.dispose()
        raise ProbeError("REGISTRATION_FAILED")
    sid, phone = registered["sessionId"], registered["phoneCapability"]
    session = root + "/" + sid
    counts = {"opened": 0, "read": 0, "attempts": 0}
    checks = {"injectedExit": False, "sameDocument": False, "reopenDenied": False, "labelsObserved": False}
    if crash_after == "read":
        checks["readReplayDenied"] = False
    if finalizer is not None:
        checks.update(realAnswerMatches=False, finalizerCalledNoTools=False)
    if include_seoul_search:
        checks["seoulSearchObserved"] = False
        checks["searchReplayDenied"] = False
    stage = "confirm"
    failure = None
    first_document = None

    def dispatch(method, suffix="", body=None, capability=phone, expected=200):
        status, value = broker.dispatch_authenticated(method, session + suffix, owner, body, capability)
        if status != expected:
            raise ProbeError("BROKER_STEP_FAILED")
        return value

    def note_observation(agent, tool, args, observe):
        call_id = str(uuid.uuid4())
        dispatch("POST", "/call", {"callId": call_id, "tool": tool, "arguments": args}, agent, expected=202)
        state = dispatch("GET")
        receipt = dispatch("POST", "/claim", {"callId": call_id, "sequence": state["lastSequence"], "revision": state["revision"]})
        public_evidence = observe(args)
        dispatch("POST", "/result", {"callId": call_id, "sequence": state["lastSequence"], "revision": receipt["revision"],
                  "result": {"success": True, "verification": "VERIFIED", "effectNotApplied": False,
                             "content": json.dumps(public_evidence, ensure_ascii=False)}})
        return public_evidence

    def public_page(tool, result):
        if (result.get("url") != url or not result.get("snapshotId") or result.get("loginRequired") is not False
                or any(result.get(key) for key in ("error", "blocked", "pcHandoffUrl"))):
            raise ProbeError("PUBLIC_PAGE_NOT_CONFIRMED")
        labels = {row.get("label") for row in result.get("elements", []) if row.get("tag") in ("input", "button", "a")
                  and not row.get("disabled")}
        public_evidence = {"url": result["url"], "title": result.get("title"), "snapshotId": result["snapshotId"],
                           "loginRequired": False, "labels": sorted(expected_labels & labels)}
        if reference is not None and tool == READ:
            public_evidence["observationReference"] = reference
        return public_evidence

    def search_seoul(args):
        sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "mcp"))
        from local_llm_mcp import call

        result = call("/v1/public-search/seoul_reservations", args, timeout=10)
        items = result.get("items", [])
        if result.get("success") is not True or not items or not items[0].get("title"):
            raise ProbeError("SEOUL_PUBLIC_SEARCH_NOT_CONFIRMED")
        return {"title": items[0]["title"], "url": items[0]["url"], "availabilityVerified": False,
                "purchaseExecuted": False, "searchReference": search_reference}

    def read_page(agent):
        counts["read"] += 1
        labels = set(note_observation(agent, READ, {}, lambda args: public_page(READ, browser.read(args)))["labels"])
        checks["sameDocument"] = first_document == browser._main_frame().get("loaderId")
        checks["labelsObserved"] = labels == expected_labels
        return labels

    def runner(_config, bootstrap, request, *, read_recovery=None, **_options):
        nonlocal first_document, stage, failure, search_title
        counts["attempts"] += 1
        agent = bootstrap["agentCapability"]
        try:
            if bootstrap["sessionId"] != sid or request != task:
                raise ProbeError("RECOVERY_CONTEXT_CHANGED")
            if read_recovery is None:
                stage = "open"
                plan = dispatch("POST", "/plan", {"goal": task, "requiredTools": [item["name"] for item in tool_specs], "constraints": []}, agent)
                dispatch("POST", "/plan-ack", {"planDigest": plan["plan"]["planDigest"], "accepted": True})
                if include_seoul_search:
                    search_title = note_observation(agent, SEARCH, {"query": "테니스"}, search_seoul)["title"]
                    checks["seoulSearchObserved"] = True
                counts["opened"] += 1
                note_observation(agent, OPEN, {"url": url}, lambda args: public_page(OPEN, browser.open(args)))
                first_document = browser._main_frame().get("loaderId")
                if not first_document:
                    raise ProbeError("OPEN_DOCUMENT_ID_MISSING")
                if crash_after == "read":
                    stage = "before_answer"
                    read_page(agent)
                checks["injectedExit"] = True
                raise ProviderError("PROVIDER_RUN_FAILED")
            dispatch("POST", "/call", {"callId": str(uuid.uuid4()), "tool": OPEN, "arguments": {"url": url}}, agent, expected=403)
            checks["reopenDenied"] = True
            if crash_after == "read":
                stage = "answer_recovery"
                if read_recovery.get("browserObservationComplete") is not True or read_recovery.get("acceptedTools") != []:
                    raise ProbeError("RECOVERY_SCOPE_NOT_ANSWER_ONLY")
                dispatch("POST", "/call", {"callId": str(uuid.uuid4()), "tool": READ, "arguments": {}}, agent, expected=403)
                checks["readReplayDenied"] = True
                if include_seoul_search:
                    dispatch("POST", "/call", {"callId": str(uuid.uuid4()), "tool": SEARCH,
                             "arguments": {"query": "테니스장"}}, agent, expected=403)
                    checks["searchReplayDenied"] = True
                observations = [json.loads(item["result"]) for item in read_recovery.get("observedReads", []) if item["tool"] == READ]
                if len(observations) != 1 or observations[0]["url"] != url:
                    raise ProbeError("RECOVERED_PAGE_MISMATCH")
                labels = set(observations[0]["labels"])
                checks["labelsObserved"] = checks["labelsObserved"] and labels == expected_labels
            else:
                stage = "readback"
                if read_recovery.get("finishBrowserReadback") is not True or read_recovery.get("acceptedTools") != [READ]:
                    raise ProbeError("RECOVERY_SCOPE_NOT_READ_ONLY")
                labels = read_page(agent)
            if not all(value for key, value in checks.items() if key not in ("realAnswerMatches", "finalizerCalledNoTools")):
                raise ProbeError("PUBLIC_READBACK_NOT_CONFIRMED")
            if finalizer is not None:
                report = run_provider(finalizer, bootstrap, request, external_allowed=True, cancelled=_options["cancelled"],
                                      timeout=min(_options["timeout"], 65), read_recovery=read_recovery, allowed_tools=())
                checks["realAnswerMatches"] = reference in report.answer and all(label in report.answer for label in expected_labels)
                if include_seoul_search:
                    checks["realAnswerMatches"] &= search_reference in report.answer and search_title in report.answer
                checks["finalizerCalledNoTools"] = report.mcp_calls == 0
                if not all(checks.values()):
                    raise ProbeError("LIVE_FINAL_ANSWER_UNVERIFIED")
                return report
            return AgentReport("reported_done", ", ".join(sorted(labels)), "", 1, int(crash_after == "open"))
        except (ProbeError, BrowserError) as exc:
            failure = exc.code if isinstance(exc, BrowserError) else str(exc)
            raise

    start = time.monotonic()
    provider = AgentProviderSupervisor(broker, object(), runner)
    launched = False
    try:
        dispatch("GET")
        provider.launch(owner, sid, phone, task)
        launched = True
        deadline = time.monotonic() + (80 if finalizer is not None else 28)
        while True:
            state = provider.status(owner, sid, phone)
            if state["state"] == "FINISHED" or time.monotonic() >= deadline:
                break
            dispatch("GET")
            time.sleep(0.1)
        evidence = broker.task_evidence(owner, sid, phone)
        expected_calls = [SEARCH, OPEN, READ] if include_seoul_search else [OPEN, READ]
        observed_calls = [row["tool"] for row in evidence["phoneCalls"]]
        passed = (state["state"] == "FINISHED" and not state["errorCode"] and state.get("report", {}).get("state") == "reported_done"
                  and all(checks.values()) and counts == {"opened": 1, "read": 1, "attempts": 2}
                  and observed_calls == expected_calls and not evidence["unresolvedCalls"])
        return {"site": site, "crashAfter": crash_after, "realFinalizer": finalizer is not None, "seoulSearch": include_seoul_search,
                "passed": passed, "phase": stage, "failure": failure or state.get("errorCode"),
                "counts": counts, "checks": checks, "seconds": round(time.monotonic() - start, 2)}
    finally:
        try:
            state = dispatch("GET")
            if launched and state["state"] == "ACTIVE":
                if provider.status(owner, sid, phone)["state"] != "FINISHED":
                    provider.cancel(owner, sid, phone)
                    state = dispatch("GET")
            if state["state"] == "ACTIVE":
                dispatch("POST", "/close", {"revision": state["revision"]})
        finally:
            browser.dispose()


def finalizer_config(path, root):
    pinned = json.loads(path.read_text(encoding="utf-8-sig"))
    executable = Path(pinned["executable"])
    digest = hashlib.sha256(executable.read_bytes()).hexdigest()
    if digest != pinned["executableSha256"].lower():
        raise ProbeError("EXECUTABLE_HASH_MISMATCH")
    mcp_root = root / "mcp"
    workspace = root / "workspace"
    mcp_root.mkdir()
    workspace.mkdir()
    shutil.copy(Path(__file__).resolve().parents[1] / "mcp/device_tools_mcp.py", mcp_root)
    script = mcp_root / "answer_only.py"
    script.write_text('''import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent))
import device_tools_mcp as mcp

class AnswerOnly:
    def list_tools(self):
        return {"tools": []}

    def call_tool(self, *args):
        return {"content": [{"type": "text", "text": "RECOVERY_FINAL_ANSWER_ONLY"}], "isError": True}

mcp.serve(mcp.MCPServer(AnswerOnly()), sys.stdin.buffer, sys.stdout.buffer)
''', encoding="utf-8")
    return ProviderConfig(executable, digest, Path(sys.executable), script, hashlib.sha256(script.read_bytes()).hexdigest(),
                          root, workspace)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--site", choices=tuple(SITES), required=True)
    parser.add_argument("--crash-after", choices=("open", "read"), default="open")
    parser.add_argument("--provider-config", type=Path, help="Use a pinned live Codex executable for the recovered final answer")
    parser.add_argument("--include-seoul-search", action="store_true", help="Include the paired Seoul public reservations lookup")
    options = parser.parse_args()
    if options.provider_config and options.crash_after != "read":
        parser.error("--provider-config requires --crash-after read")
    if options.include_seoul_search and not options.provider_config:
        parser.error("--include-seoul-search requires --provider-config")
    if options.provider_config:
        with tempfile.TemporaryDirectory(prefix="ziphap-live-finalization-") as directory:
            report = exercise(options.site, options.crash_after, finalizer_config(options.provider_config, Path(directory)),
                              options.include_seoul_search)
    else:
        report = exercise(options.site, options.crash_after)
    print(json.dumps(report, ensure_ascii=False))
    return not report["passed"]


if __name__ == "__main__":
    raise SystemExit(main())
