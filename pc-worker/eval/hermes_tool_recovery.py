"""Run a synthetic provider through the pinned Hermes agent and tool registry."""
import argparse
import hashlib
from functools import partial
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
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
PRIMARY = "read_primary_listing"
ALTERNATE = "read_alternate_listing"
VALID_TOOLS = {PRIMARY, ALTERNATE}
REQUEST = "숙소의 오늘 요금과 확인 코드를 읽어 주세요. 첫 자료에 오류가 있으면 대체 자료를 확인해 주세요."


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
        observations = [message["content"] for message in body["messages"] if message["role"] == "tool"]
        assistant = {"role": "assistant", "content": None}
        if advertised != VALID_TOOLS:
            assistant["content"] = "도구 범위 확인 실패"
            finish = "stop"
        elif len(observations) == 2 and "LISTING_REMOVED" in observations[0] and "FIXTURE-482" in observations[1]:
            assistant["content"] = "총 182,000원, 확인 코드 FIXTURE-482예요."
            finish = "stop"
        elif not observations or (len(observations) == 1 and "LISTING_REMOVED" in observations[0]):
            target = ALTERNATE if observations else PRIMARY
            assistant["tool_calls"] = [{"id": f"fixture-{target}", "type": "function",
                                        "function": {"name": target, "arguments": "{}"}}]
            finish = "tool_calls"
        else:
            assistant["content"] = "조회 결과를 확인할 수 없어요."
            finish = "stop"
        response = {"id": f"fixture-{len(observations)}", "created": 1, "model": "fixture-model"}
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


def worker(source, profile, endpoint):
    os.environ["HERMES_HOME"] = str(profile)
    sys.path.insert(0, str(source))
    from run_agent import AIAgent
    from tools.registry import registry

    effects = []

    def read(tool, args, **_kwargs):
        effects.append(tool)
        if args:
            return json.dumps({"error": "UNEXPECTED_ARGUMENTS"})
        if tool == PRIMARY:
            return json.dumps({"error": "LISTING_REMOVED"})
        return json.dumps({"total": 182000, "code": "FIXTURE-482"})

    for name in sorted(VALID_TOOLS):
        schema = {"name": name, "description": "Read the public fixture listing.",
                  "parameters": {"type": "object", "properties": {}, "additionalProperties": False}}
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
    if not effects:
        return {"observedTools": effects, "verifiedAnswer": False,
                "diagnostic": answer[:700], "agentToolNames": sorted(agent.valid_tool_names)}
    return {"observedTools": effects, "verifiedAnswer": "182,000원" in answer and "FIXTURE-482" in answer}


def run(source, python):
    names = {"SYSTEMROOT", "WINDIR", "TMP", "TEMP", "TMPDIR", "PATH"}
    env = {key: value for key, value in os.environ.items() if key.upper() in names}
    # Route any unrelated HTTP(S) discovery to a closed loopback port.
    env.update({"HTTP_PROXY": "http://127.0.0.1:1", "HTTPS_PROXY": "http://127.0.0.1:1",
                "NO_PROXY": "127.0.0.1", "PYTHONUTF8": "1"})
    with tempfile.TemporaryDirectory(prefix="ziphap-hermes-loop-") as scratch, \
            ThreadingHTTPServer(("127.0.0.1", 0), FixtureProvider) as server:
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
                       "--profile", str(profile), "--endpoint", endpoint]
            child = subprocess.run(command, cwd=profile, env=env, timeout=120, capture_output=True,
                                   text=True, encoding="utf-8")
            if child.returncode:
                raise RuntimeError(f"Hermes fixture exited {child.returncode}:\n{child.stderr}")
            result = json.loads(child.stdout.strip().splitlines()[-1])
            return {"scope": "scripted_provider_tool_fallback", "baselineRevision": UPSTREAM_REVISION,
                    "advertisedTools": getattr(server, "advertised_tools", []), **result, "passed": result == {"observedTools": [PRIMARY, ALTERNATE], "verifiedAnswer": True}}
        finally:
            server.shutdown()
            thread.join()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("--python", type=Path, default=Path(sys.executable))
    parser.add_argument("--profile", type=Path, help=argparse.SUPPRESS)
    parser.add_argument("--endpoint", help=argparse.SUPPRESS)
    args = parser.parse_args()
    if args.profile:
        print(json.dumps(worker(args.source, args.profile, args.endpoint), ensure_ascii=False))
        return 0
    source = args.source.resolve()
    for name, expected in BASELINE_FILES.items():
        file = source / name
        if not file.is_file() or hashlib.sha256(file.read_bytes().replace(b"\r\n", b"\n")).hexdigest() != expected:
            parser.error(f"{name} does not match Hermes {UPSTREAM_REVISION}")
    report = run(source, args.python.resolve())
    print(json.dumps(report, indent=2))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
