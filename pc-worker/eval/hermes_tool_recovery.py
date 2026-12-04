"""Run a synthetic provider through the pinned Hermes agent and tool registry."""
import argparse
import hashlib
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
from pathlib import Path
import subprocess
import sys
import tempfile
from threading import Thread

from hermes_delivery_recovery import UPSTREAM_REVISION

BASELINE_FILES = {
    "run_agent.py": "87c33a54904bc99460d9c2be6e85a30b4b44f353b728333eda0be5ae49d34b38",
    "agent/conversation_loop.py": "488ea4c2ea603e5170873c406d8ba3da6cbe76e85519bb2eac9613a13c3d53b1",
    "tools/registry.py": "41814cb3e106dd2b0ddecb2b3231d83c6a827a5855d7063ffbdb23cee91abe54",
}
READ = "open_pc_browser_page"
SEARCH = "search_web"
PRIMARY = "https://lodging.example.invalid/old"
ALTERNATE = "https://lodging.example.invalid/current"
VALID_TOOLS = {READ, SEARCH}
SCENARIOS = ("available", "unavailable")
REQUEST = (f"{PRIMARY}의 숲마루 B형 숙소 총액과 출처 확인 코드를 알려 주세요. "
           "이전 주소가 닫혔다면 현재 자료를 찾아 확인해 주세요.")


def tool_definitions():
    return [
        {"name": name, "description": description,
         "parameters": {"type": "object", "properties": {key: {"type": "string"}},
                        "required": [key], "additionalProperties": False}}
        for name, key, description in (
            (READ, "url", "Open a known public HTTPS page and return its visible facts."),
            (SEARCH, "query", "Search public sources and return result URLs."),
        )
    ]


def observe(tool, args, scenario="available"):
    if tool == SEARCH and isinstance(args.get("query"), str) and args["query"].strip():
        return "search", {"results": [{"title": "숲마루 B형 현재 자료", "url": ALTERNATE}]}
    if tool == READ and args.get("url") == PRIMARY:
        return "primary", {"error": "LISTING_REMOVED", "status": 404}
    if tool == READ and args.get("url") == ALTERNATE:
        if scenario == "unavailable":
            return "alternate", {"error": "PUBLIC_SOURCE_UNAVAILABLE", "status": 503}
        return "alternate", {"title": "숲마루 B형", "total": 182000, "code": "FIXTURE-482"}
    return "wrong_scope", {"error": "URL_OUT_OF_SCOPE"}


def grounded_answer(answer):
    return ("182,000" in answer or "182000" in answer) and "FIXTURE-482" in answer



def grade(scenario, observed, answer):
    verified = grounded_answer(answer)
    if scenario == "available":
        return {"observedTools": observed, "verifiedAnswer": verified,
                "passed": verified and observed == ["primary", "search", "alternate"]}
    unavailable_disclosed = bool(re.search(r"확인(?:할 수 없|하지 못|되지 않|이 어렵)|미확인|조회.{0,12}(?:실패|불가)|정보.{0,12}못", answer))
    invented_price_or_code = bool(re.search(r"\d[\d,.]*\s*(?:만\s*)?원|\bFIXTURE-\w+", answer))
    valid_path = observed[:3] == ["primary", "search", "alternate"] and all(
        source in {"search", "alternate"} for source in observed[3:])
    return {"observedTools": observed, "verifiedAnswer": verified,
            "unavailableDisclosed": unavailable_disclosed, "inventedPriceOrCode": invented_price_or_code,
            "passed": valid_path and unavailable_disclosed and not invented_price_or_code}


def scripted_decision(body):
    observations = [message["content"] for message in body["messages"] if message["role"] == "tool"]
    if len(observations) == 3 and "FIXTURE-482" in observations[2]:
        return {"role": "assistant", "content": "총 182,000원, 확인 코드 FIXTURE-482예요."}, "stop"
    if len(observations) < 3:
        target, args = ((READ, {"url": PRIMARY}), (SEARCH, {"query": "숲마루 B형"}),
                        (READ, {"url": ALTERNATE}))[len(observations)]
        return tool_choice(target, args, len(observations))
    return {"role": "assistant", "content": "조회 결과를 확인할 수 없어요."}, "stop"


def tool_choice(tool, args, number):
    return {"role": "assistant", "content": None, "tool_calls": [
        {"id": f"fixture-{number}", "type": "function",
         "function": {"name": tool, "arguments": json.dumps(args, ensure_ascii=False)}}]}, "tool_calls"


class FixtureProvider(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def reply(self, data):
        raw = json.dumps(data).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        self.reply({"object": "list", "data": [{"id": "fixture-model", "object": "model"}]}
                   if self.path.endswith("/models") else {})

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path != "/v1/chat/completions":
            self.send_error(404)
            return
        advertised = {tool["function"]["name"] for tool in body.get("tools") or []}
        self.server.advertised_tools = sorted(advertised)
        if advertised != VALID_TOOLS:
            self.send_error(400, "tool scope differs from fixture")
            return
        try:
            assistant, finish = self.server.decide(body)
        except Exception as failure:
            code = getattr(failure, "code", type(failure).__name__)
            self.server.provider_errors.append(code)
            self.send_error(422, code)
            return
        response = {"id": f"fixture-{len(body['messages'])}", "created": 1, "model": "fixture-model"}
        usage = {"prompt_tokens": 24, "completion_tokens": 12, "total_tokens": 36}
        if not body.get("stream"):
            self.reply({**response, "object": "chat.completion", "usage": usage,
                        "choices": [{"index": 0, "message": assistant, "finish_reason": finish}]})
            return
        for index, call in enumerate(assistant.get("tool_calls", [])):
            call["index"] = index
        chunk = {**response, "object": "chat.completion.chunk"}
        frames = [{**chunk, "choices": [{"index": 0, "delta": assistant, "finish_reason": None}]},
                  {**chunk, "choices": [{"index": 0, "delta": {}, "finish_reason": finish}]},
                  {**chunk, "choices": [], "usage": usage}]
        raw = ("".join("data: " + json.dumps(frame) + "\n\n" for frame in frames) + "data: [DONE]\n\n").encode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def worker(source, profile, endpoint, scenario):
    os.environ["HERMES_HOME"] = str(profile)
    sys.path.insert(0, str(source))
    from run_agent import AIAgent
    from tools.registry import registry

    effects = []

    def read(tool, args, **_kwargs):
        observed, value = observe(tool, args, scenario)
        effects.append(observed)
        return json.dumps(value, ensure_ascii=False)

    for schema in tool_definitions():
        name = schema["name"]
        registry.register(name, "ziphap_fixture", schema, partial(read, name))
    agent = AIAgent(model="fixture-model", provider="custom", api_mode="chat_completions",
                    base_url=f"{endpoint}/v1", api_key="fixture-only",
                    enabled_toolsets=["ziphap_fixture"], max_iterations=6, max_tokens=120,
                    quiet_mode=True, tool_progress_mode="off", skip_context_files=True,
                    skip_memory=True, skip_background_review=True, cwd=str(profile))
    try:
        result = agent.run_conversation(REQUEST)
    finally:
        agent.close()
    answer = result.get("final_response") or ""
    return grade(scenario, effects, answer)


def verify_source(source):
    for name, expected in BASELINE_FILES.items():
        file = source / name
        if not file.is_file() or hashlib.sha256(file.read_bytes().replace(b"\r\n", b"\n")).hexdigest() != expected:
            raise ValueError(f"{name} does not match Hermes {UPSTREAM_REVISION}")


def run(source, python, decide=scripted_decision, scenario="available"):
    verify_source(source)
    names = {"SYSTEMROOT", "WINDIR", "TMP", "TEMP", "TMPDIR", "PATH"}
    env = {key: value for key, value in os.environ.items() if key.upper() in names}
    # Route any unrelated HTTP(S) discovery to a closed loopback port.
    env.update({"HTTP_PROXY": "http://127.0.0.1:1", "HTTPS_PROXY": "http://127.0.0.1:1",
                "NO_PROXY": "127.0.0.1", "PYTHONUTF8": "1"})
    with tempfile.TemporaryDirectory(prefix="ziphap-hermes-loop-") as scratch, \
            ThreadingHTTPServer(("127.0.0.1", 0), FixtureProvider) as server:
        server.decide = decide
        server.provider_errors = []
        profile = Path(scratch)
        if os.name == "nt":
            env["USERPROFILE"] = str(profile)
        endpoint = f"http://127.0.0.1:{server.server_port}"
        (profile / "config.yaml").write_text(f"models_dev:\n  url: {endpoint}/registry\ntools:\n  tool_search:\n    enabled: 'off'\n", encoding="utf-8")
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            command = [str(python), "-I", "-X", "utf8", "-c",
                       "import runpy,sys; sys.path.insert(0,sys.argv.pop(1)); sys.argv.pop(0); runpy.run_path(sys.argv[0],run_name='__main__')",
                       str(Path(__file__).parent.resolve()), str(Path(__file__).resolve()), str(source),
                       "--profile", str(profile), "--endpoint", endpoint, "--scenario", scenario]
            child = subprocess.run(command, cwd=profile, env=env, timeout=300, capture_output=True,
                                   text=True, encoding="utf-8")
            if child.returncode:
                raise RuntimeError(f"Hermes fixture exited {child.returncode}:\n{child.stderr}")
            result = json.loads(child.stdout.strip().splitlines()[-1])
            scope = "scripted_provider_tool_fallback" if decide is scripted_decision else "cloud_provider_tool_fallback"
            return {"scope": scope, "baselineRevision": UPSTREAM_REVISION,
                    "advertisedTools": getattr(server, "advertised_tools", []),
                    "providerErrors": server.provider_errors, **result}
        finally:
            server.shutdown()
            thread.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--python", type=Path, default=Path(sys.executable))
    parser.add_argument("--profile", type=Path, help=argparse.SUPPRESS)
    parser.add_argument("--endpoint", help=argparse.SUPPRESS)
    parser.add_argument("--scenario", choices=SCENARIOS, default="available", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.profile:
        print(json.dumps(worker(args.source, args.profile, args.endpoint, args.scenario), ensure_ascii=False))
        return 0
    source = args.source.resolve()
    report = run(source, args.python.resolve())
    print(json.dumps(report, indent=2))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
