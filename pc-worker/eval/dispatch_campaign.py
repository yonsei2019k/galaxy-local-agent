"""Durable trial records for the isolated long-goal evaluation."""
from collections import Counter
from contextlib import contextmanager
import hashlib
import json
import math
import os
from pathlib import Path
import tempfile


def campaign_manifest(root, cases, repeats, timeout, binary_hash, *, model=None):
    files = (
        "eval/dispatch_campaign.py",
        "eval/long_goal_dispatch_eval.py",
        "deployed/codex_agent_provider.py",
        "deployed/provider_conversation_context.py",
        "deployed/model_orchestration.py",
        "deployed/skills/model-orchestration/SKILL.md",
        "mcp/device_tools_mcp.py",
    )
    return {"version": 2, "cases": cases, "repeats": repeats, "timeout": timeout, "requestedModel": model,
            "executableSha256": binary_hash, "sources": {
                name: hashlib.sha256((root / "pc-worker" / name).read_bytes()).hexdigest() for name in files}}


@contextmanager
def campaign_lock(folder):
    # The OS releases this lock if the runner dies. The trial start marker survives.
    with (folder / ".lock").open("a+b") as lock:
        lock.seek(0)
        try:
            if os.name == "nt":
                import msvcrt
                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise BlockingIOError("Could not lock the campaign; check for another runner") from exc
        yield


def save(path, text):
    tmp = tempfile.NamedTemporaryFile(dir=path.parent, mode="w", encoding="utf8", delete=False)
    try:
        with tmp:
            tmp.write(text)
            tmp.flush()
            os.fsync(tmp.fileno())
        os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


def publish(folder, manifest, rows, started):
    cases, repeats = manifest["cases"], manifest["repeats"]
    ordered = list(rows.values())
    latencies = sorted(r["seconds"] for r in ordered)
    # The fixture records a separate milestone when a successful call loses its response.
    # That milestone belongs to the original tool call.
    tool_calls = sum(event != "effect_response_lost" for row in ordered for event in row["events"])
    report = {
        "evidence": "synthetic_service_real_provider", "plannedTrials": len(cases) * repeats,
        "finishedTrials": len(rows), "interruptedTrials": len(started - rows.keys()),
        "notStartedTrials": len(cases) * repeats - len(started),
        "outcomes": dict(Counter(r["outcome"] for r in ordered)),
        "cases": len(cases), "firstTrialPassed": sum(bool(rows.get((name, 1), {}).get("ok")) for name in cases),
        "repeats": repeats, "allRepeatsPassed": sum(
            all(rows.get((name, n), {}).get("ok") for n in range(1, repeats + 1)) for name in cases),
        "toolCalls": tool_calls,
        "p95FinishedSeconds": latencies[math.ceil(.95 * len(latencies)) - 1] if latencies else None,
        "tokens": None, "cost": None,
    }
    save(folder / "results.jsonl", "".join(json.dumps(r) + "\n" for r in ordered))
    save(folder / "summary.json", json.dumps(report, indent=2) + "\n")
    return report


def run_campaign(folder, manifest, resume, trial):
    if not resume:
        folder.mkdir(parents=True, exist_ok=False)
    with campaign_lock(folder):
        path = folder / "manifest.json"
        records = folder / "trials"
        if resume:
            if json.loads(path.read_text(encoding="utf8")) != manifest:
                raise ValueError("Campaign inputs changed. Use a new output folder.")
        else:
            records.mkdir()
            save(path, json.dumps(manifest, indent=2))
        rows, started = {}, set()
        slots = [(name, n) for n in range(1, manifest["repeats"] + 1) for name in manifest["cases"]]
        for slot in slots:
            name, n = slot
            prefix = records / f"{name}-{n}"
            if prefix.with_suffix(".start").exists():
                started.add(slot)
            result = prefix.with_suffix(".json")
            if result.exists():
                row = json.loads(result.read_text(encoding="utf8"))
                if slot not in started or (row["case"], row["repeat"]) != slot:
                    raise ValueError("Trial record does not match its start marker")
                rows[slot] = row
        try:
            for slot in slots:
                if slot in started:
                    continue
                name, n = slot
                prefix = records / f"{name}-{n}"
                prefix.with_suffix(".start").touch(exist_ok=False)
                started.add(slot)
                row = trial(name)
                row.update(repeat=n, evidence="production_codex_provider_with_synthetic_mcp_service")
                save(prefix.with_suffix(".json"), json.dumps(row))
                rows[slot] = row
                print(json.dumps(row), flush=True)
                if row["error"] and not row["events"]:
                    return 2
        finally:
            report = publish(folder, manifest, rows, started)
        return 0 if report["allRepeatsPassed"] == report["cases"] else 1
