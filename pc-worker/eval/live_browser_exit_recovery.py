"""Exercise PC readback recovery with isolated Chromium and public service pages."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import time
import uuid

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "deployed"))
from agent_bridge import AgentBridge
from agent_provider_supervisor import AgentProviderSupervisor
from browser_agent import BrowserAgent, BrowserError
from codex_agent_provider import AgentReport, ProviderError


OPEN, READ = "open_pc_browser_page", "read_pc_browser_page"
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


def exercise(site, crash_after="open"):
    url, expected_labels = SITES[site]
    browser = BrowserAgent()
    broker = AgentBridge()
    owner = str(uuid.uuid4())
    task = "합성 검증 세션으로 공개 서비스 페이지의 지정된 화면 요소를 확인해 줘."
    root = "/v1/agent/sessions"
    status, registered = broker.dispatch_authenticated("POST", root, owner, {
        "version": 1, "parentRunId": owner, "projectBinding": "public-service-readback",
        "authorityRevision": 1, "allowExternalAgent": True, "expiresAfterMs": 120_000,
        "pcWorkspaceProfile": "phone-only", "requestDigest": hashlib.sha256(task.encode()).hexdigest(),
        "phoneTools": [spec(OPEN, {"url": {"type": "string"}}), spec(READ, {})], "requirePlan": True,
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
    stage = "confirm"
    failure = None
    first_document = None

    def dispatch(method, suffix="", body=None, capability=phone, expected=200):
        status, value = broker.dispatch_authenticated(method, session + suffix, owner, body, capability)
        if status != expected:
            raise ProbeError("BROKER_STEP_FAILED")
        return value

    def note_page(agent, tool, args, observe):
        call_id = str(uuid.uuid4())
        dispatch("POST", "/call", {"callId": call_id, "tool": tool, "arguments": args}, agent, expected=202)
        state = dispatch("GET")
        receipt = dispatch("POST", "/claim", {"callId": call_id, "sequence": state["lastSequence"], "revision": state["revision"]})
        result = observe(args)
        if (result.get("url") != url or not result.get("snapshotId") or result.get("loginRequired") is not False
                or any(result.get(key) for key in ("error", "blocked", "pcHandoffUrl"))):
            raise ProbeError("PUBLIC_PAGE_NOT_CONFIRMED")
        labels = {row.get("label") for row in result.get("elements", []) if row.get("tag") in ("input", "button", "a")
                  and not row.get("disabled")}
        public_evidence = {"url": result["url"], "title": result.get("title"), "snapshotId": result["snapshotId"],
                           "loginRequired": False, "labels": sorted(expected_labels & labels)}
        dispatch("POST", "/result", {"callId": call_id, "sequence": state["lastSequence"], "revision": receipt["revision"],
                  "result": {"success": True, "verification": "VERIFIED", "effectNotApplied": False,
                             "content": json.dumps(public_evidence, ensure_ascii=False)}})
        return set(public_evidence["labels"])

    def read_page(agent):
        counts["read"] += 1
        labels = note_page(agent, READ, {}, browser.read)
        checks["sameDocument"] = first_document == browser._main_frame().get("loaderId")
        checks["labelsObserved"] = labels == expected_labels
        return labels

    def runner(_config, bootstrap, request, *, read_recovery=None, **_options):
        nonlocal first_document, stage, failure
        counts["attempts"] += 1
        agent = bootstrap["agentCapability"]
        try:
            if bootstrap["sessionId"] != sid or request != task:
                raise ProbeError("RECOVERY_CONTEXT_CHANGED")
            if read_recovery is None:
                stage = "open"
                plan = dispatch("POST", "/plan", {"goal": task, "requiredTools": [OPEN, READ], "constraints": []}, agent)
                dispatch("POST", "/plan-ack", {"planDigest": plan["plan"]["planDigest"], "accepted": True})
                counts["opened"] += 1
                note_page(agent, OPEN, {"url": url}, browser.open)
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
            if not all(checks.values()):
                raise ProbeError("PUBLIC_READBACK_NOT_CONFIRMED")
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
        deadline = time.monotonic() + 28
        while True:
            state = provider.status(owner, sid, phone)
            if state["state"] == "FINISHED" or time.monotonic() >= deadline:
                break
            dispatch("GET")
            time.sleep(0.1)
        evidence = broker.task_evidence(owner, sid, phone)
        expected_calls = [OPEN, READ]
        observed_calls = [row["tool"] for row in evidence["phoneCalls"]]
        passed = (state["state"] == "FINISHED" and not state["errorCode"] and state.get("report", {}).get("state") == "reported_done"
                  and all(checks.values()) and counts == {"opened": 1, "read": 1, "attempts": 2}
                  and observed_calls == expected_calls and not evidence["unresolvedCalls"])
        return {"site": site, "crashAfter": crash_after, "passed": passed, "phase": stage, "failure": failure or state.get("errorCode"),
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--site", choices=tuple(SITES), required=True)
    parser.add_argument("--crash-after", choices=("open", "read"), default="open")
    options = parser.parse_args()
    report = exercise(options.site, options.crash_after)
    print(json.dumps(report, ensure_ascii=False))
    return not report["passed"]


if __name__ == "__main__":
    raise SystemExit(main())
