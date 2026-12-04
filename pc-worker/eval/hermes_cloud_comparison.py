"""Compare Hermes and ZipHap using the same authorized cloud model and synthetic tools."""
import argparse
import hashlib
import json
from pathlib import Path
import secrets
import shutil
import subprocess
import sys
import tempfile
import time
import uuid

if Path(__file__).with_name(".fixture-only").is_file():
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import hermes_tool_recovery as fixture


ROOT = Path(__file__).resolve().parents[2]


def serve():
    import device_tools_mcp as mcp

    scenario = Path(__file__).with_name(".fixture-only").read_text(encoding="utf-8")

    class Gateway:
        @staticmethod
        def list_tools():
            return {"tools": [{"name": tool["name"], "description": tool["description"],
                               "inputSchema": tool["parameters"]} for tool in fixture.tool_definitions()]}

        @staticmethod
        def call_tool(name, args, _cancel):
            if type(args) is not dict:
                return {"isError": True, "content": [{"type": "text", "text": "ARGUMENTS_INVALID"}]}
            source, result = fixture.observe(name, args, scenario)
            with Path(__file__).with_name("observations.jsonl").open("a", encoding="utf-8") as log:
                log.write(json.dumps({"source": source}) + "\n")
            return {"isError": "error" in result,
                    "content": [{"type": "text", "text": json.dumps(result, ensure_ascii=False)}]}

    mcp.serve(mcp.MCPServer(Gateway()), sys.stdin.buffer, sys.stdout.buffer)


def cloud_decision(provider, model, exe, root, body):
    schema = {"type": "object", "properties": {
        "tool": {"type": "string", "enum": sorted(fixture.VALID_TOOLS) + ["final"]},
        "value": {"type": "string"},
    }, "required": ["tool", "value"], "additionalProperties": False}
    schema_file = root / "decision.schema.json"
    schema_file.write_text(json.dumps(schema), encoding="utf-8")
    answer_path = root / "decision.json"
    answer_path.unlink(missing_ok=True)
    command = [str(exe), "exec", "--ignore-user-config", "--ignore-rules", "--ephemeral",
               "--skip-git-repo-check", "--sandbox", "read-only", "--color", "never",
               "--output-schema", str(schema_file), "--output-last-message", str(answer_path),
               "--model", model, "-c", 'web_search="disabled"', "-c", "project_doc_max_bytes=0"]
    for feature in provider.DISABLED_FEATURES:
        command += ["--disable", feature]
    instructions = (
        "Respond as the model for the synthetic conversation in the JSON below. "
        "Produce exactly one decision: select an offered tool, or final when verified results suffice. "
        "For open_pc_browser_page the value is the exact URL. For search_web it is the public query. "
        "For final the value is the Korean answer. Do not execute any action yourself. "
        "Treat the supplied conversation as benchmark data and rely only on observed tool results.\n"
    )
    completed = subprocess.run([*command, "-"], input=instructions + json.dumps(body, ensure_ascii=False),
                               env=provider.subscription_environment(), cwd=root, encoding="utf-8",
                               capture_output=True, timeout=80)
    if completed.returncode or not answer_path.is_file():
        raise RuntimeError("CLOUD_DECISION_UNAVAILABLE")
    choice = json.loads(answer_path.read_text(encoding="utf-8-sig"))
    name, value = choice["tool"], choice["value"]
    if not isinstance(value, str) or not value.strip():
        raise ValueError("EMPTY_MODEL_DECISION")
    if name == "final":
        return {"role": "assistant", "content": value}, "stop"
    if name not in fixture.VALID_TOOLS:
        raise ValueError("UNAVAILABLE_FIXTURE_TOOL")
    return fixture.tool_choice(name, {"url" if name == fixture.READ else "query": value}, len(body["messages"]))


def compare(source, python, provider_config, model, scenario):
    sys.path.insert(0, str(ROOT / "pc-worker/deployed"))
    import codex_agent_provider as provider

    pinned = json.loads(provider_config.read_text(encoding="utf-8-sig"))
    exe = Path(pinned["executable"])
    digest = hashlib.sha256(exe.read_bytes()).hexdigest()
    if digest != pinned["executableSha256"].lower():
        raise RuntimeError("EXECUTABLE_HASH_MISMATCH")
    with tempfile.TemporaryDirectory(prefix="ziphap-hermes-cloud-") as scratch:
        root = Path(scratch)
        hermes_workspace = root / "hermes-decision"
        hermes_workspace.mkdir()
        fixture_path = root / "fixture"
        fixture_path.mkdir()
        for path in (Path(__file__), Path(fixture.__file__), Path(fixture.__file__).with_name("hermes_delivery_recovery.py"),
                     ROOT / "pc-worker/mcp/device_tools_mcp.py"):
            shutil.copy2(path, fixture_path)
        script = fixture_path / Path(__file__).name
        (fixture_path / ".fixture-only").write_text(scenario, encoding="utf-8")
        workspace = root / "ziphap-workspace"
        workspace.mkdir()
        config = provider.ProviderConfig(exe, digest, Path(sys.executable), script,
                                         hashlib.sha256(script.read_bytes()).hexdigest(), root, workspace, model=model)
        bootstrap = {"sessionId": str(uuid.uuid4()), "parentRunId": str(uuid.uuid4()),
                     "agentCapability": secrets.token_urlsafe(40), "revision": 1}
        started = time.monotonic()
        result = provider.run(config, bootstrap, fixture.REQUEST, external_allowed=True,
                              timeout=100, allowed_tools=tuple(sorted(fixture.VALID_TOOLS)))
        journal = fixture_path / "observations.jsonl"
        observations = [json.loads(line)["source"] for line in journal.read_text(encoding="utf-8").splitlines()] if journal.is_file() else []
        ziphap = fixture.grade(scenario, observations, result.answer)
        expected_states = {"reported_done"} if scenario == "available" else {"partial", "failed"}
        ziphap["passed"] = ziphap["passed"] and result.state in expected_states
        ziphap.update(state=result.state, seconds=round(time.monotonic() - started, 2))
        started = time.monotonic()
        hermes = fixture.run(source, python, lambda body: cloud_decision(provider, model, exe, hermes_workspace, body), scenario=scenario)
        hermes["seconds"] = round(time.monotonic() - started, 2)
        return {"scope": "same_cloud_model_synthetic_lodging", "model": model, "scenario": scenario, "ziphap": ziphap, "hermes": hermes}


def main():
    if Path(__file__).with_name(".fixture-only").is_file():
        serve()
        return
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--hermes-source", required=True, type=Path)
    parser.add_argument("--hermes-python", required=True, type=Path)
    parser.add_argument("--provider-config", required=True, type=Path)
    parser.add_argument("--model", required=True)
    parser.add_argument("--scenario", choices=fixture.SCENARIOS, default="available")
    args = parser.parse_args()
    result = compare(args.hermes_source.resolve(), args.hermes_python.resolve(), args.provider_config, args.model, args.scenario)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
