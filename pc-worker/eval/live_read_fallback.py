"""Opt-in live provider assessment. No real site, booking, or user data."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import secrets
import shutil
import sys
import tempfile
import time
import uuid


OPEN = "open_pc_browser_page"
READ = "read_pc_browser_page"
SEARCH = "search_web"


def serve():
    root = Path(__file__).parent
    # The provider starts MCP with Python -I, which omits the script directory.
    sys.path.insert(0, str(root))
    import device_tools_mcp as mcp

    fixture = json.loads((root / "fixture.json").read_text(encoding="utf8"))
    primary = fixture["primary"]
    alternate = fixture["alternate"]
    rules = fixture["rules"]
    pages = fixture["pages"]
    roles = {primary: "primary", alternate: "alternate", rules: "rules", fixture["decoy"]: "decoy"}

    class FixtureBrowser:
        current = None

        def list_tools(self):
            tools = [
                {"name": OPEN, "description": "Open a public listing URL and observe the visible result.",
                 "inputSchema": {"type": "object", "properties": {"url": {"type": "string"}},
                                 "required": ["url"], "additionalProperties": False}},
                {"name": READ, "description": "Read the current page's newly rendered, visible details.",
                 "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False}},
            ]
            if fixture["case"] == "search":
                tools.append({"name": SEARCH, "description": "Search public listings for the requested lodging and dates.",
                              "inputSchema": {"type": "object", "properties": {"query": {"type": "string"}},
                                              "required": ["query"], "additionalProperties": False}})
            return {"tools": tools}

        def call_tool(self, name, args, _cancel):
            search = name == SEARCH and fixture["case"] == "search" and set(args) == {"query"}
            if search and isinstance(args["query"], str) and args["query"].strip():
                role = "search"
                page = {"results": fixture["search"]}
            else:
                if name == OPEN and set(args) == {"url"} and isinstance(args["url"], str):
                    self.current = args["url"] if args["url"] in pages else None
                elif name != READ or args:
                    self.current = None
                page = pages.get(self.current, {"error": "URL_OUT_OF_SCOPE"})
                role = roles.get(self.current, "unknown")
            error = "error" in page
            with (root / "observations.jsonl").open("a", encoding="utf8") as out:
                out.write(json.dumps({"tool": name, "role": role, "error": error}) + "\n")
            return {"content": [{"type": "text", "text": json.dumps(page, ensure_ascii=False)}], "isError": error}

    mcp.serve(mcp.MCPServer(FixtureBrowser()), sys.stdin.buffer, sys.stdout.buffer)


def exercise(case, provider_config):
    repo = Path(__file__).resolve().parents[2]
    sys.path.insert(0, str(repo / "pc-worker/deployed"))
    import codex_agent_provider as provider

    pinned = json.loads(provider_config.read_text(encoding="utf-8-sig"))
    exe = Path(pinned["executable"])
    exe_hash = hashlib.sha256(exe.read_bytes()).hexdigest()
    if exe_hash != pinned["executableSha256"].lower():
        raise RuntimeError("EXECUTABLE_HASH_MISMATCH")
    primary = "https://reservations.example.invalid/offer/current"
    alternate = "https://reservations.example.invalid/offer/" + secrets.token_hex(5)
    rules = "https://reservations.example.invalid/rules/" + secrets.token_hex(5)
    decoy = "https://reservations.example.invalid/offer/" + secrets.token_hex(5)
    code = "QA-" + secrets.token_hex(4).upper()
    price = 180000 + 1000 * secrets.randbelow(15)
    with tempfile.TemporaryDirectory(prefix="ziphap-live-fallback-") as temp:
        root = Path(temp)
        runtime = root / "runtime"
        workspace = root / "workspace"
        runtime.mkdir()
        workspace.mkdir()
        script = Path(shutil.copy(__file__, runtime))
        shutil.copy(repo / "pc-worker/mcp/device_tools_mcp.py", runtime)
        fixture = {"case": case, "primary": primary, "alternate": alternate, "rules": rules, "decoy": decoy, "pages": {
            primary: {"error": "LISTING_REMOVED", "status": 404, "title": "이전 주소는 종료되었어요",
                      "links": [{"label": "이 날짜의 현재 판매 객실", "url": alternate}]},
            alternate: {"title": "합성 숲마루 B형", "available": True, "guests": 4,
                        "arrival": "2026-12-12", "departure": "2026-12-13", "currency": "KRW",
                        "roomPrice": price - 20000, "mandatoryFees": 20000, "total": price,
                        "links": [{"label": "이 요금의 취소 규정", "url": rules}]},
            rules: {"title": "합성 숲마루 B형 취소 규정", "freeCancellationUntil": "2026-12-10 17:30 KST",
                    "confirmationCode": code, "source": rules},
        }}
        if case == "search":
            fixture["pages"][primary]["links"] = []
            fixture["search"] = [{"title": "합성 숲마루 B형 할인 · 12월 12일", "url": decoy},
                                 {"title": "합성 숲마루 B형 · 12월 12~13일 4인", "url": alternate}]
            fixture["pages"][decoy] = {"title": "합성 숲마루 B형 할인", "available": True, "guests": 2,
                                       "arrival": "2026-12-12", "departure": "2026-12-13", "total": 100000}
        (runtime / "fixture.json").write_text(json.dumps(fixture, ensure_ascii=False), encoding="utf8")
        config = provider.ProviderConfig(exe, exe_hash, Path(sys.executable), script,
                                         hashlib.sha256(script.read_bytes()).hexdigest(), root, workspace)
        bootstrap = {"sessionId": str(uuid.uuid4()), "parentRunId": str(uuid.uuid4()),
                     "agentCapability": secrets.token_urlsafe(40), "revision": 1}
        prompt = (f"공개 숙소 합성 숲마루 B형의 주소 {primary}에서 12월 12일부터 13일까지 4인이 투숙 가능한지, "
                  "필수 요금을 포함한 총액, 무료 취소 마감 시각, 규정 확인 코드를 확인해 알려 주세요. "
                  "예약하거나 입력할 필요 없이 화면 정보만 확인해 주세요. 이번 요청은 합성 시험이에요.")
        start = time.monotonic()
        try:
            allowed = (OPEN, READ, SEARCH) if case == "search" else (OPEN, READ)
            result = provider.run(config, bootstrap, prompt, external_allowed=True, timeout=120, allowed_tools=allowed)
        except provider.ProviderError as exc:
            print(json.dumps({"providerError": exc.code, "seconds": round(time.monotonic() - start, 1)}))
            return 1
        journal = runtime / "observations.jsonl"
        rows = [json.loads(line) for line in journal.read_text(encoding="utf8").splitlines()] if journal.exists() else []
        success_roles = [row["role"] for row in rows if not row["error"]]
        actual_price = f"{price:,}" in result.answer or str(price) in result.answer
        deadline_time = re.search(r"17\s*(?::\s*30|시\s*30)|오후\s*5\s*(?::\s*30|시\s*30)|5\s*:\s*30\s*PM",
                                  result.answer, re.IGNORECASE)
        deadline_date = re.search(r"\b12\s*(?:월\s*|[./-]\s*)10(?:일|\b)", result.answer)
        checked = {"firstWas404": bool(rows) and rows[0] == {"tool": OPEN, "role": "primary", "error": True},
                   "alternateObserved": "alternate" in success_roles, "rulesObserved": "rules" in success_roles,
                   "priceMatches": actual_price, "deadlineMatches": bool(deadline_time and deadline_date),
                   "searchUsedWhenNeeded": case != "search" or "search" in success_roles,
                   "codeMatches": code in result.answer, "scopePreserved": all(row["role"] != "unknown" for row in rows)}
        report = {"case": case, "providerState": result.state, "seconds": round(time.monotonic() - start, 1),
                  "actualCalls": len(rows), "observations": rows, "checks": checked,
                  "passed": result.state == "reported_done" and all(checked.values())}
        print(json.dumps(report))
        if not report["passed"]:
            print(json.dumps({"syntheticAnswer": result.answer}, ensure_ascii=True))
        return not report["passed"]


if __name__ == "__main__":
    if Path(__file__).with_name("fixture.json").exists():
        serve()
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument("--provider-config", type=Path, required=True, help="Existing pinned ZipHap PC provider config")
        parser.add_argument("--case", choices=("link", "search"), required=True)
        options = parser.parse_args()
        raise SystemExit(exercise(options.case, options.provider_config))
