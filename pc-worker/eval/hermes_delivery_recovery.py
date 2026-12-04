"""Measure Hermes cron delivery recovery using its real queue and a local fake send."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


UPSTREAM_REVISION = "d2cf716470ce3aad6bb469594a9850ecda00f024"
BASELINE_FILES = {
    "cron/delivery_queue.py": "2431ad22c2c585b2822810ee77520309269ef152777a6f373af3caa2d63c2bbd",
    "cron/executions.py": "a0a0f3ff0429aeeff395351be77455d348b67e9c4bcff5c4125e29c0feb8e7c8",
}
EXECUTION = "fixture-occurrence"
REPORT = "Synthetic completed report"
ABRUPT_EXIT = 61
JOB = {"id": "fixture-job"}


def worker(source, profile, phase):
    os.environ["HERMES_HOME"] = str(profile)
    sys.path.insert(0, str(source))
    from cron import delivery_queue

    def send(job, content, for_failure):
        if job != JOB or for_failure:
            raise ValueError("Unexpected delivery scope")
        with (profile / "effects.txt").open("a", encoding="utf-8") as effects:
            effects.write(content + "\n")
            effects.flush()
            os.fsync(effects.fileno())
        if phase == "send_before_ack":
            os._exit(ABRUPT_EXIT)

    queued = delivery_queue.enqueue(EXECUTION, JOB, REPORT)
    if phase == "enqueue_before_claim":
        if queued["status"] != "pending":
            raise RuntimeError("Expected the first durable queue entry")
        os._exit(ABRUPT_EXIT)
    recovered = delivery_queue.recover_abandoned()
    processed = delivery_queue.drain(send)
    status = delivery_queue.get_status(EXECUTION)["status"]
    print(json.dumps({"status": status, "processed": processed, "abandoned": recovered}))


def run(source):
    # Preserve OS startup variables while keeping account and model settings out of the subprocess.
    names = {"SYSTEMROOT", "WINDIR", "TMP", "TEMP", "TMPDIR", "PATH"}
    env = {key: value for key, value in os.environ.items() if key.upper() in names}
    cases = (
        ("enqueue_before_claim", ABRUPT_EXIT, "delivered", 1, 0),
        ("send_before_ack", ABRUPT_EXIT, "unknown", 0, 1),
        ("after_ack", 0, "delivered", 0, 0),
    )
    results = []
    with tempfile.TemporaryDirectory(prefix="ziphap-hermes-cron-") as scratch:
        for phase, exit_code, status, processed, abandoned in cases:
            profile = Path(scratch) / phase
            profile.mkdir()
            command = [sys.executable, "-I", str(Path(__file__).resolve()), str(source), "--profile", str(profile)]
            first = subprocess.run([*command, "--phase", phase], cwd=profile, env=env,
                                   timeout=30, capture_output=True, text=True, encoding="utf-8")
            if first.returncode != exit_code:
                raise RuntimeError(f"{phase}: expected exit {exit_code}, got {first.returncode}\n{first.stderr}")
            resumed = subprocess.run([*command, "--phase", "resume"], cwd=profile, env=env, check=True,
                                     timeout=30, capture_output=True, text=True, encoding="utf-8")
            result = json.loads(resumed.stdout)
            effects = (profile / "effects.txt").read_text(encoding="utf-8").splitlines()
            expected = {"status": status, "processed": processed, "abandoned": abandoned}
            results.append({"interruption": phase, **result, "mockSendEffects": len(effects),
                            "passed": result == expected and effects == [REPORT]})
    return {"scope": "hermes_cron_delivery_queue", "baselineRevision": UPSTREAM_REVISION, "cases": results}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="Local Hermes source at the documented baseline revision")
    parser.add_argument("--profile", type=Path, help=argparse.SUPPRESS)
    parser.add_argument("--phase", choices=("enqueue_before_claim", "send_before_ack", "after_ack", "resume"),
                        help=argparse.SUPPRESS)
    args = parser.parse_args()
    source = args.source.resolve()
    if args.phase:
        worker(source, args.profile.resolve(), args.phase)
        return 0
    for name, expected in BASELINE_FILES.items():
        file = source / name
        if not file.is_file() or hashlib.sha256(file.read_bytes().replace(b"\r\n", b"\n")).hexdigest() != expected:
            parser.error(f"{name} does not match Hermes {UPSTREAM_REVISION}")
    report = run(source)
    print(json.dumps(report, indent=2))
    return 0 if all(case["passed"] for case in report["cases"]) else 1


if __name__ == "__main__":
    raise SystemExit(main())
