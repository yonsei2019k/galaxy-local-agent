import importlib.util
import json
from pathlib import Path
import tempfile
import os
import sys
import time
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).parents[1] / "distillation-queue.py"
SPEC = importlib.util.spec_from_file_location("distillation_queue", SCRIPT)
QUEUE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(QUEUE)


JUNIT_TEST = {"runner": "junit", "target": "core", "id": "fixture.ScheduledStopTest#reportsExpectedStop"}


def verified(test, failed):
    return {"test": test, "run": 1, "failed": int(failed)}


def receipt(outcome, key="", **extra):
    if outcome == "found":
        extra.setdefault("test", JUNIT_TEST)
    return {"outcome": outcome, "key": key, "summary": "synthetic", "evidence": "fixture", **extra}


def write_junit_report(directory, klass, method, failed):
    failure = "<failure message='synthetic assertion'/>" if failed else ""
    (directory / f"TEST-{klass}.xml").write_text(
        f"<testsuite tests='1' skipped='0' errors='0' failures='{int(failed)}'>"
        f"<testcase classname='{klass}' name='{method}'>{failure}</testcase></testsuite>",
        encoding="utf-8",
    )


class FakePair:
    def __init__(self, *results):
        self.results = iter(results)
        self.observed = []

    def execute(self, job, spec, known):
        self.observed.append((job["round"], job["stage"], spec["head"], list(known)))
        result = next(self.results)
        if isinstance(result, Exception):
            raise result
        if ((job["stage"] == "reproduce" and result["outcome"] in {"pass", "reject"})
                or (job["stage"] == "implement" and result["outcome"] == "pass")):
            test = json.loads(job["input"])["discovery"]["test"]
            result = dict(result, verifiedTest=verified(test, job["stage"] == "reproduce" and result["outcome"] == "pass"))
        return result


class QueueTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.db = Path(temporary.name) / "queue.sqlite3"
        self.queue = self.open_queue()
        self.queue.start("memory", {"base": "0" * 40, "completed": {"older-change": "9" * 40}})

    def open_queue(self):
        queue = QUEUE.Queue(self.db)
        self.addCleanup(queue.db.close)
        return queue

    def state(self):
        return self.queue.db.execute("SELECT state FROM campaigns WHERE id='memory'").fetchone()[0]

    def test_two_rounds_then_independent_exhaustion(self):
        pair = FakePair(
            receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap"),
            receipt("pass", "first-gap", commit="1" * 40), receipt("pass", "first-gap"), receipt("pass", "first-gap"),
            receipt("found", "second-gap"), receipt("pass", "second-gap"), receipt("pass", "second-gap"),
            receipt("pass", "second-gap", commit="2" * 40), receipt("pass", "second-gap"), receipt("pass", "second-gap"),
            receipt("empty"), receipt("empty"),
        )
        for _ in range(14):
            self.assertTrue(QUEUE.run_one(self.queue, pair))
        self.assertFalse(QUEUE.run_one(self.queue, pair))
        self.assertEqual(self.state(), "exhausted")
        self.assertEqual(pair.observed[6][:3], (2, "discover", "1" * 40))
        self.assertEqual(pair.observed[12][:3], (3, "discover", "2" * 40))
        self.assertIn("older-change", pair.observed[0][3])
        self.assertIn("first-gap", pair.observed[6][3])

    def test_revision_keeps_same_round_and_releases_next_once(self):
        pair = FakePair(receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap"),
                        receipt("pass", "first-gap", commit="1" * 40), receipt("revise", "first-gap"),
                        receipt("pass", "first-gap", commit="2" * 40), receipt("pass", "first-gap"), receipt("pass", "first-gap"))
        for _ in range(8):
            QUEUE.run_one(self.queue, pair)
        self.assertEqual([stage for _, stage, _, _ in pair.observed].count("implement"), 2)
        self.assertEqual(self.queue.db.execute("SELECT count(*) FROM jobs WHERE round=2").fetchone()[0], 1)

    def test_restart_rejects_stale_result_and_deduplicates_current_receipt(self):
        now = time.time()
        first = self.queue.claim(now)
        resumed = self.open_queue()
        self.assertIsNone(resumed.claim(now))
        current = resumed.claim(now + QUEUE.LEASE + 1)
        self.assertFalse(self.queue.finish(first, receipt("empty")))
        self.assertTrue(resumed.finish(current, receipt("empty"), now + QUEUE.LEASE + 1))
        self.assertFalse(resumed.finish(current, receipt("empty"), now + QUEUE.LEASE + 1))
        self.assertEqual(resumed.claim(now + QUEUE.LEASE + 2)["stage"], "confirm")

    def test_rollback_before_successor_commit_restores_original_claim(self):
        job = self.queue.claim(time.time())
        self.queue.db.executescript("""
            CREATE TRIGGER injected_error BEFORE INSERT ON jobs WHEN NEW.stage='confirm'
            BEGIN SELECT RAISE(ABORT, 'injected'); END;
        """)
        with self.assertRaises(QUEUE.sqlite3.IntegrityError):
            self.queue.finish(job, receipt("empty"))
        self.assertEqual(self.queue.db.execute("SELECT count(*) FROM receipts").fetchone()[0], 0)
        self.queue.db.execute("DROP TRIGGER injected_error")
        self.assertTrue(self.open_queue().finish(job, receipt("empty")))

    def test_interrupted_edit_is_never_reissued_automatically(self):
        for report in (receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap")):
            QUEUE.run_one(self.queue, FakePair(report))
        edit = self.queue.claim(0)
        self.assertEqual(edit["stage"], "implement:0")
        self.assertIsNone(self.open_queue().claim(QUEUE.VERIFICATION_LEASE + 1))
        self.assertFalse(self.queue.finish(dict(edit, stage="implement"), receipt("pass", "first-gap", commit="1" * 40)))
        self.assertEqual(self.state(), "blocked")

    def test_transient_failure_and_duplicate_key_are_not_exhaustion(self):
        self.queue.fail(self.queue.claim(time.time()), "timeout")
        QUEUE.run_one(self.queue, FakePair(receipt("found", "older-change")))
        self.assertEqual(self.state(), "blocked")

    def test_pause_keeps_successors_but_prevents_claim(self):
        now = time.time()
        first = self.queue.claim(now)
        self.queue.pause("memory", True)
        self.queue.finish(first, receipt("empty"))
        self.assertIsNone(self.open_queue().claim(1))
        self.queue.pause("memory", False)
        self.assertEqual(self.queue.claim(1)["stage"], "confirm")

    def test_paused_campaign_does_not_hold_an_independent_scope(self):
        now = time.time()
        self.queue.claim(now)
        self.queue.pause("memory", True)
        self.queue.start("another", {"base": "0" * 40, "completed": {}})
        self.assertEqual(self.open_queue().claim(now)["campaign"], "another")

    def test_expired_receipt_rejected_without_a_sweeper(self):
        job = self.queue.claim(0)
        self.assertFalse(self.queue.finish(job, receipt("empty"), QUEUE.LEASE + 1))
        self.assertEqual(self.queue.db.execute("SELECT count(*) FROM receipts").fetchone()[0], 0)

    def test_blocked_read_only_candidate_does_not_stop_other_discovery(self):
        pair = FakePair(receipt("found", "first-gap"), receipt("blocked", "first-gap"),
                        receipt("empty"), receipt("empty"))
        for _ in range(4):
            self.assertTrue(QUEUE.run_one(self.queue, pair))
        self.assertEqual(pair.observed[2][:2], (2, "discover"))
        self.assertEqual(self.state(), "blocked")
        self.assertFalse(QUEUE.run_one(self.queue, pair))

    def test_foreign_or_keyless_reproduction_cannot_advance_the_claim(self):
        key = "scheduled-read-waiting-approval-stop-receipt"
        foreign = "restore-error-reporter"
        QUEUE.run_one(self.queue, FakePair(receipt("found", key)))
        wrong = receipt("pass", foreign, summary="Restore reporter fixture failed", coverage=[])
        for report in (wrong, dict(wrong, key="")):
            with self.subTest(key=report["key"]):
                with self.assertRaises(QUEUE.ReceiptKeyMismatch):
                    QUEUE.parse_report(json.dumps(report), "reproduce", candidate_key=key)
                self.assertTrue(QUEUE.run_one(self.queue, FakePair(report)))
                row = self.queue.db.execute("SELECT state,result FROM jobs WHERE stage='reproduce'").fetchone()
                self.assertEqual(row["state"], "queued")
                self.assertIn("candidate key", row["result"])
                self.assertEqual(self.queue.db.execute("SELECT count(*) FROM receipts").fetchone()[0], 1)
                self.assertEqual(self.queue.db.execute("SELECT count(*) FROM jobs WHERE stage='design'").fetchone()[0], 0)

        matching = receipt("pass", key, summary="Scheduled read stop fixture failed", coverage=[])
        parsed = QUEUE.parse_report(json.dumps(matching), "reproduce", candidate_key=key)
        self.assertTrue(QUEUE.run_one(self.queue, FakePair(parsed)))
        design = self.queue.claim(time.time())
        self.assertEqual((design["stage"], design["key"]), ("design", key))
        self.assertEqual(json.loads(design["input"])["reproduce"],
                         dict(matching, verifiedTest=verified(JUNIT_TEST, True)))

    def run_reproduction_with_junit_result(self, actual_class, actual_method, *, failed=True):
        key = "scheduled-read-waiting-approval-stop-receipt"
        expected = JUNIT_TEST["id"]
        self.queue.pause("memory", True)
        self.queue.start("junit-fixture", {
            "base": "0" * 40, "completed": {}, "allowed": ["fixture/"],
            "focus": "Scheduled read stop must emit a receipt",
        }, receipt("found", key, evidence="Regression: junit:" + expected))
        pair = QUEUE.CodexPair(self.db.parent, "unused", {"developer": "fixture"}, self.queue.current)

        java = self.db.parent / "fake-jdk/bin/java.exe"
        java.parent.mkdir(parents=True)
        java.touch()

        def run(args, path, prompt, *, env, stdout, stderr=None, timeout=None):
            self.assertEqual(args[0], str(java))
            self.assertEqual(args[-2:], ["--tests", expected.replace("#", ".")])
            report_dir = Path(args[1].split("=", 1)[1])
            write_junit_report(report_dir, actual_class, actual_method, failed=failed)
            return int(failed)

        with (patch.object(pair, "workspace", return_value=self.db.parent),
              patch.object(QUEUE, "git", side_effect=lambda _, command, *args: "0" * 40 if command == "rev-parse" else ""),
              patch.object(QUEUE, "tool_environment", return_value={"JAVA_HOME": str(java.parents[1])}),
              patch.object(QUEUE, "run_in_job", side_effect=run)):
            self.assertTrue(QUEUE.run_one(self.queue, pair))
        return self.queue.db.execute(
            "SELECT key FROM jobs WHERE campaign='junit-fixture' AND stage='design'",
        ).fetchall()

    def test_matching_key_and_junit_failure_is_positive_control(self):
        rows = self.run_reproduction_with_junit_result("fixture.ScheduledStopTest", "reportsExpectedStop")
        self.assertEqual([row["key"] for row in rows], ["scheduled-read-waiting-approval-stop-receipt"])

    def test_matching_key_and_unrelated_junit_failure_must_not_advance(self):
        rows = self.run_reproduction_with_junit_result("fixture.RestoreReporterTest", "reportsRestoreError")
        self.assertEqual(rows, [])

    def test_passing_baseline_rejects_and_enqueues_next_round(self):
        rows = self.run_reproduction_with_junit_result(
            "fixture.ScheduledStopTest", "reportsExpectedStop", failed=False,
        )
        self.assertEqual(rows, [])
        job = self.queue.claim(time.time())
        self.assertEqual((job["campaign"], job["round"], job["stage"]), ("junit-fixture", 2, "discover"))
        stored = self.queue.db.execute(
            "SELECT result FROM jobs WHERE campaign='junit-fixture' AND stage='reproduce'",
        ).fetchone()[0]
        self.assertEqual(json.loads(stored)["verifiedTest"], verified(JUNIT_TEST, False))

    def test_rust_reports_must_name_the_same_regression_in_red_and_green(self):
        test_id = "tests::expected_stop"
        red = ("test tests::expected_stop ... FAILED\n"
               "test result: FAILED. 0 passed; 1 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s")
        wrong_green = ("test tests::other_stop ... ok\n"
                       "test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s")
        self.assertEqual(QUEUE.rust_result(red, test_id, 101), 1)
        self.assertEqual(QUEUE.rust_result(wrong_green.replace("other_stop", "expected_stop"), test_id, 0), 0)
        with self.assertRaises(QUEUE.Blocked):
            QUEUE.rust_result(wrong_green, test_id, 0)

    def test_junit_counts_must_be_bound_to_an_exact_fresh_test_case(self):
        with self.assertRaises(QUEUE.Blocked):
            QUEUE.junit_result(self.db.parent, JUNIT_TEST["id"], 0)
        klass, method = JUNIT_TEST["id"].split("#")
        write_junit_report(self.db.parent, klass, method, failed=False)
        self.assertEqual(QUEUE.junit_result(self.db.parent, JUNIT_TEST["id"], 0), 0)
        with self.assertRaises(QUEUE.Blocked):
            QUEUE.junit_result(self.db.parent, JUNIT_TEST["id"], 1)
        with self.assertRaises(QUEUE.Blocked):
            QUEUE.junit_result(self.db.parent, f"{klass}#other", 0)
        report = self.db.parent / f"TEST-{klass}.xml"
        report.write_text(report.read_text(encoding="utf-8").replace("skipped='0'", "skipped='1'"), encoding="utf-8")
        with self.assertRaises(QUEUE.Blocked):
            QUEUE.junit_result(self.db.parent, JUNIT_TEST["id"], 0)

    def test_finish_uses_persisted_candidate_key_and_does_not_commit_mismatch(self):
        QUEUE.run_one(self.queue, FakePair(receipt("found", "first-gap")))
        claim = self.queue.claim(time.time())
        with self.assertRaises(QUEUE.ReceiptKeyMismatch):
            self.queue.finish(dict(claim, key="second-gap"), receipt("pass", "second-gap"))
        self.assertTrue(self.queue.current(claim))
        self.assertEqual(self.queue.db.execute("SELECT count(*) FROM receipts WHERE job=?", (claim["id"],)).fetchone()[0], 0)

    def test_import_rejects_foreign_and_legacy_reproduction_without_new_campaign(self):
        spec = {"base": "0" * 40, "completed": {}}
        candidate = receipt("found", "first-gap")
        for key in ("second-gap", ""):
            with self.subTest(key=key), self.assertRaises(QUEUE.ReceiptKeyMismatch):
                self.queue.start("imported", spec, candidate, receipt("pass", key))
            self.assertIsNone(self.queue.db.execute("SELECT 1 FROM campaigns WHERE id='imported'").fetchone())

    def test_empty_requires_full_host_inventory(self):
        result = receipt("empty", coverage=["first.rs"])
        with self.assertRaisesRegex(ValueError, "Incomplete discovery coverage"):
            QUEUE.parse_report(json.dumps(result), "discover", ["first.rs", "second.rs"])
        self.assertEqual(QUEUE.parse_report(json.dumps(result), "discover", ["first.rs"]), result)

    @unittest.skipUnless(os.name == "nt", "Windows process custody")
    def test_successful_child_cannot_leave_writer_behind(self):
        destination = self.db.with_name("late.txt")
        child = "import pathlib,sys,time; time.sleep(1); pathlib.Path(sys.argv[1]).write_text('late')"
        parent = (
            "import subprocess,sys; "
            "subprocess.Popen([sys.executable, '-c', sys.argv[1], sys.argv[2]], "
            "stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)"
        )
        command = [sys.executable, "-c", parent, child, str(destination)]
        self.assertEqual(QUEUE.run_in_job(command, self.db.parent, b"fixture"), 0)
        time.sleep(1.3)
        self.assertFalse(destination.exists())

    def test_candidate_checkout_contains_only_pinned_committed_source(self):
        original = self.db.parent / "original"
        original.mkdir()
        QUEUE.git(original, "init", "--quiet")
        (original / "tracked.txt").write_text("committed", encoding="utf-8")
        QUEUE.git(original, "add", "tracked.txt")
        QUEUE.git(original, "-c", "user.name=Fixture", "-c", "user.email=fixture@localhost",
                  "commit", "--quiet", "-m", "Fixture")
        base = QUEUE.git(original, "rev-parse", "HEAD").strip()
        (original / "tracked.txt").write_text("uncommitted", encoding="utf-8")
        (original / "private.txt").write_text("untracked", encoding="utf-8")
        pair = QUEUE.CodexPair(self.db.parent, None, {}, lambda _job: True)
        work = pair.workspace({"campaign": "memory"}, {"repository": str(original), "base": base})
        self.assertEqual((work / "tracked.txt").read_text(encoding="utf-8"), "committed")
        self.assertFalse((work / "private.txt").exists())
        self.assertEqual(QUEUE.git(work, "remote"), "")
        self.assertEqual(QUEUE.git(work, "rev-parse", "--is-shallow-repository").strip(), "true")

    def test_standalone_cli_drops_app_registration_and_preserves_toolchain(self):
        self.assertEqual(QUEUE.standalone_env({
            "CODEX_WINDOWS_REGISTERED_CORE": "registered",
            "codex_windows_sandbox_package_family": "desktop",
            "CODEX_PERMISSION_PROFILE": "desktop-only",
            "CODEX_APP_TOOLS_PIPE_PATH": "pipe",
            "JAVA_HOME": "sdk",
            "PATH": "bin",
        }), {"JAVA_HOME": "sdk", "PATH": "bin"})

    def test_shell_evidence_requires_an_actual_process_exit(self):
        trace = self.db.with_name("trace.jsonl")
        def event(exit_code):
            return json.dumps({"type": "item.completed", "item": {
                "type": "command_execution", "exit_code": exit_code,
            }})
        trace.write_text(event(-1) + "\n", encoding="utf-8")
        with self.assertRaises(QUEUE.ShellUnavailable):
            QUEUE.require_shell_evidence("reproduce", receipt("pass"), QUEUE.command_events(trace))
        trace.write_text(event(101) + "\n", encoding="utf-8")
        QUEUE.require_shell_evidence("reproduce", receipt("pass"), QUEUE.command_events(trace))
        with self.assertRaises(QUEUE.Blocked):
            QUEUE.require_shell_evidence("implement", receipt("pass"), QUEUE.command_events(trace))

    def test_legacy_same_key_result_cannot_seed_or_advance_a_candidate(self):
        spec = {"base": "0" * 40, "completed": {}}
        candidate = receipt("found", "first-gap")
        with self.assertRaises(QUEUE.UnverifiedLineage):
            self.queue.start("legacy", spec, candidate, receipt("pass", "first-gap"))
        QUEUE.run_one(self.queue, FakePair(candidate))
        job = self.queue.claim(time.time())
        with self.assertRaisesRegex(ValueError, "exact test"):
            self.queue.finish(job, receipt("pass", "first-gap"))
        with self.assertRaisesRegex(ValueError, "exact test"):
            self.queue.finish(job, receipt("reject", "first-gap"))
        wrong = dict(JUNIT_TEST, id="fixture.OtherTest#unrelated")
        with self.assertRaisesRegex(ValueError, "exact test"):
            self.queue.finish(job, receipt("pass", "first-gap", verifiedTest=verified(wrong, True)))
        self.assertTrue(self.queue.finish(job, receipt("pass", "first-gap", verifiedTest=verified(JUNIT_TEST, True))))

    def test_handoff_restart_and_approval_from_the_same_durable_campaign(self):
        pair = FakePair(
            receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap"),
            receipt("pass", "first-gap", commit="1" * 40), receipt("pass", "first-gap"),
            receipt("pass", "first-gap"), receipt("empty"),
        )
        for _ in range(2):
            self.assertTrue(QUEUE.run_one(self.queue, pair))
        claim = self.queue.claim(time.time())
        self.queue.pause("memory", True)
        with self.assertRaises(ValueError):
            self.queue.configure("memory", "claude", True)
        report = pair.execute(claim, {"head": "0" * 40}, [])
        self.assertTrue(self.queue.finish(claim, report))
        self.queue.configure("memory", "claude", True)
        resumed = self.open_queue()
        resumed.pause("memory", False)
        for _ in range(2):
            self.assertTrue(QUEUE.run_one(resumed, pair))
        self.assertFalse(QUEUE.run_one(resumed, pair))
        job = resumed.db.execute("SELECT id FROM jobs WHERE stage='integrate:0'").fetchone()["id"]
        self.assertEqual(resumed.awaiting_approval(), [{"job": job, "campaign": "memory", "commit": "1" * 40}])
        with self.assertRaises(ValueError):
            resumed.approve_integration("memory", job, "2" * 40)
        resumed.approve_integration("memory", job, "1" * 40)
        resumed.approve_integration("memory", job, "1" * 40)
        resumed.pause("memory", True)
        resumed.configure("memory", "codex", None)
        resumed.configure("memory", "claude", None)
        resumed.pause("memory", False)
        self.assertFalse(QUEUE.run_one(resumed, pair))
        resumed.approve_integration("memory", job, "1" * 40)
        self.assertTrue(QUEUE.run_one(resumed, pair))
        next_process = self.open_queue()
        self.assertTrue(QUEUE.run_one(next_process, pair))
        events = next_process.db.execute("SELECT job,attempt,kind,detail FROM continuity_events ORDER BY id").fetchall()
        self.assertEqual([row["kind"] for row in events].count("integration_approved"), 2)
        claimed = [json.loads(row["detail"]) for row in events if row["kind"] == "claimed"]
        self.assertEqual([item["stage"] for item in claimed].count("reproduce"), 1)
        self.assertEqual([item["provider"] for item in claimed if item["stage"] == "implement"], ["claude"])
        self.assertEqual(claimed[-1]["head"], "1" * 40)
        self.assertEqual(claimed[-1]["stage"], "discover")

    def test_provider_timeout_before_effect_can_retry_a_writer_but_generic_failure_cannot(self):
        pair = FakePair(receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap"))
        for _ in range(3):
            QUEUE.run_one(self.queue, pair)
        self.assertTrue(QUEUE.run_one(self.queue, FakePair(QUEUE.ProviderTimeout("before model return"))))
        self.assertTrue(QUEUE.run_one(self.queue, FakePair(RuntimeError("effect uncertain"))))
        job = self.queue.db.execute("SELECT state,attempt,failures FROM jobs WHERE stage='implement:0'").fetchone()
        self.assertEqual(tuple(job), ("blocked", 2, 2))
        self.assertEqual(self.state(), "blocked")

    def test_recover_provider_without_reassigning_an_effect_uncertain_job(self):
        pair = FakePair(receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap"))
        for _ in range(3):
            self.assertTrue(QUEUE.run_one(self.queue, pair))
        self.assertTrue(QUEUE.run_one(self.queue, FakePair(QUEUE.ProviderUnavailable("no provider"))))
        job = self.queue.db.execute("SELECT id FROM jobs WHERE stage='implement:0'").fetchone()[0]
        with self.assertRaises(ValueError):
            self.queue.retry_provider("memory", job)
        self.queue.pause("memory", True)
        self.queue.configure("memory", "claude", True)
        self.queue.retry_provider("memory", job)
        self.assertIsNone(self.queue.claim(time.time()))
        self.queue.pause("memory", False)
        next_claim = self.queue.claim(time.time())
        self.assertEqual((next_claim["id"], next_claim["attempt"], next_claim["provider"]), (job, 2, "claude"))
        self.queue.fail(next_claim, "dirty checkout")
        self.queue.pause("memory", True)
        with self.assertRaises(ValueError):
            self.queue.retry_provider("memory", job)

    def test_claude_text_edits_are_validated_as_a_batch_before_writing(self):
        path = self.db.parent / "source"
        path.mkdir()
        original = path / "first.kt"
        original.write_text("old", encoding="utf-8")
        good = {"path": "first.kt", "content": "new"}
        for bad in (
            {"path": "../queue.sqlite3", "content": "outside"},
            {"path": "skipped.kt", "content": "unknown"},
            {"path": "first.kt", "content": "duplicate"},
            {"path": "also.kt", "content": "x\x00"},
        ):
            target = path / "also.kt"
            target.write_text("old", encoding="utf-8")
            with self.subTest(edit=bad), self.assertRaises(QUEUE.Blocked):
                QUEUE.apply_claude_edits(path,[good,bad],{"first.kt":"old","also.kt":"old"})
            self.assertEqual(original.read_text(encoding="utf-8"),"old")
        QUEUE.apply_claude_edits(path,[good],{"first.kt":"old"})
        self.assertEqual(original.read_text(encoding="utf-8"),"new")

    def test_discovery_pins_one_supported_test(self):
        found = receipt("found", "first-gap", coverage=[])
        self.assertEqual(QUEUE.parse_report(json.dumps(found), "discover")["test"], JUNIT_TEST)
        for bad in (None, dict(JUNIT_TEST, target="other"), dict(JUNIT_TEST, id="fixture.*")):
            with self.subTest(test=bad), self.assertRaises(ValueError):
                QUEUE.parse_report(json.dumps(dict(found, test=bad)), "discover")
        response = receipt("pass", "first-gap", coverage=[], verifiedTest=verified(JUNIT_TEST, True))
        with self.assertRaisesRegex(ValueError, "receipt shape"):
            QUEUE.parse_report(json.dumps(response), "reproduce", candidate_key="first-gap")

    def test_junit_verification_has_its_own_budget_bounded_by_the_claim(self):
        pair = QUEUE.CodexPair(self.db.parent, "unused", {}, lambda _job: True)
        snapshot = "1" * 40
        job = {"deadline": 5_000}
        with (patch.object(QUEUE.time, "time", return_value=1_000),
              patch.object(QUEUE, "verify_test") as verify):
            pair.verify_claimed_test(job, self.db.parent, snapshot, JUNIT_TEST, failed=True)
        verify.assert_called_once_with(self.db.parent, self.db.parent, snapshot, JUNIT_TEST,
                                       failed=True, timeout=QUEUE.JVM_VERIFICATION_TIMEOUT)
        self.assertLess(QUEUE.COMMAND_TIMEOUT, QUEUE.JVM_VERIFICATION_TIMEOUT)
        with (patch.object(QUEUE.time, "time", return_value=4_900),
              patch.object(QUEUE, "verify_test") as verify):
            pair.verify_claimed_test(job, self.db.parent, snapshot, JUNIT_TEST, failed=True)
        verify.assert_called_once_with(self.db.parent, self.db.parent, snapshot, JUNIT_TEST,
                                       failed=True, timeout=85)

    def test_old_unverified_design_is_held_before_model_launch(self):
        self.queue.pause("memory", True)
        spec = {"base": "0" * 40, "completed": {}, "focus": "fixture", "allowed": ["core/"]}
        self.queue.start("legacy", spec)
        discovery = receipt("found", "scheduled-stop")
        report = receipt("pass", "scheduled-stop")
        self.queue.db.execute("UPDATE jobs SET state='done' WHERE campaign='legacy'")
        self.queue.enqueue("legacy", 1, "scheduled-stop", "design", {"discovery": discovery, "reproduce": report})
        pair = QUEUE.CodexPair(self.db.parent, "unused", {"reviewer": "fixture"}, self.queue.current)
        with (patch.object(pair, "workspace", return_value=self.db.parent),
              patch.object(QUEUE, "run_in_job") as runner):
            self.assertTrue(QUEUE.run_one(self.queue, pair))
        runner.assert_not_called()
        result = self.queue.db.execute("SELECT state,result FROM jobs WHERE campaign='legacy' AND stage='design'").fetchone()
        self.assertEqual(result["state"], "blocked")
        self.assertIn("replay from reproduction", result["result"])

    def test_design_receives_pinned_source_and_verified_reproduction_without_shell(self):
        self.queue.pause("memory", True)
        baseline = "0" * 40
        spec = {"base": baseline, "allowed": ["core/"], "focus": "fixture", "completed": {}}
        self.queue.start("design-fixture", spec, receipt("found", "first-gap"),
                         receipt("pass", "first-gap", verifiedTest=verified(JUNIT_TEST, True)))
        pair = QUEUE.CodexPair(self.db.parent, "unused", {"reviewer": "fixture"}, self.queue.current)

        def git(_path, verb, *args):
            return {"rev-parse": baseline, "status": "", "ls-tree": "core/Fix.kt\\0",
                    "cat-file": "21", "show": "pinned-source-fixture"}[verb]

        def run(args, path, prompt, *, env, stdout):
            text = prompt.decode("utf-8")
            self.assertIn("pinned-source-fixture", text)
            self.assertIn(JUNIT_TEST["id"], text)
            self.assertIn("Do not run shell commands or builds", text)
            self.assertEqual(args[args.index("--sandbox") + 1], "read-only")
            output = Path(args[args.index("--output-last-message") + 1])
            output.write_text(json.dumps(receipt("pass", "first-gap", coverage=[])), encoding="utf-8")
            return 0

        with (patch.object(pair, "workspace", return_value=self.db.parent),
              patch.object(QUEUE, "git", side_effect=git),
              patch.object(QUEUE, "run_in_job", side_effect=run)):
            self.assertTrue(QUEUE.run_one(self.queue, pair))
        self.assertEqual(self.queue.claim(time.time())["stage"], "implement:0")

    def test_shell_failure_holds_campaign_without_generating_more_candidates(self):
        self.queue.start("recover", {"base": "0" * 40, "completed": {}}, receipt("found", "saved-gap"))
        self.queue.pause("memory", True)
        self.assertTrue(QUEUE.run_one(self.queue, FakePair(QUEUE.ShellUnavailable("no command exit"))))
        self.assertIsNone(self.queue.claim(time.time()))
        self.assertEqual(self.queue.db.execute(
            "SELECT stage,state FROM jobs WHERE campaign='recover'"
        ).fetchone()[:], ("reproduce", "blocked"))

    def test_retry_exact_reproduction_preserves_old_failure_and_holds_next_round(self):
        self.queue.pause("memory", True)
        spec = {"base": "0" * 40, "completed": {}}
        self.queue.start("replay", spec, receipt("found", "first-gap"))
        blocked = self.queue.claim(time.time())
        self.queue.fail(blocked, "TimeoutExpired", retry=False)
        with self.assertRaises(ValueError):
            self.queue.retry_reproduction("replay", blocked["id"])
        self.queue.pause("replay", True)
        self.queue.retry_reproduction("replay", blocked["id"])
        self.assertIsNone(self.queue.claim(time.time()))
        saved = self.queue.db.execute("SELECT attempt,result FROM receipts WHERE job=?", (blocked["id"],)).fetchone()
        self.assertEqual((saved["attempt"], json.loads(saved["result"])["reason"]), (1, "TimeoutExpired"))
        next_id = self.queue.db.execute("SELECT id FROM jobs WHERE campaign='replay' AND state='held'").fetchone()[0]
        self.queue.pause("replay", False)
        again = self.queue.claim(time.time())
        self.assertEqual((again["id"], again["attempt"], again["stage"]), (blocked["id"], 2, "reproduce"))
        self.assertTrue(self.queue.finish(again, receipt("reject", "first-gap",
                                                       verifiedTest=verified(JUNIT_TEST, False))))
        self.assertEqual(self.queue.claim(time.time())["id"], next_id)

    def test_retry_reproduction_refuses_to_rewind_a_claimed_successor(self):
        self.queue.pause("memory", True)
        self.queue.start("replay", {"base": "0" * 40, "completed": {}}, receipt("found", "first-gap"))
        blocked = self.queue.claim(time.time())
        self.queue.fail(blocked, "TimeoutExpired", retry=False)
        following = self.queue.claim(time.time())
        self.queue.fail(following, "TimeoutExpired")
        self.queue.pause("replay", True)
        with self.assertRaisesRegex(ValueError, "later job was already started"):
            self.queue.retry_reproduction("replay", blocked["id"])

    def test_retry_reuses_a_committed_candidate_after_review_block(self):
        pair = FakePair(receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap"),
                        receipt("pass", "first-gap", commit="1" * 40), receipt("blocked", "first-gap"))
        for _ in range(5):
            QUEUE.run_one(self.queue, pair)
        self.assertEqual(self.state(), "blocked")
        self.queue.retry("memory")
        job = self.queue.claim(time.time())
        self.assertEqual((job["stage"], job["attempt"]), ("review:0", 2))
        self.assertEqual(json.loads(job["input"])["commit"], "1" * 40)

    def test_retried_integration_advances_to_next_round_after_pass(self):
        pair = FakePair(receipt("found", "first-gap"), receipt("pass", "first-gap"), receipt("pass", "first-gap"),
                        receipt("pass", "first-gap", commit="1" * 40), receipt("pass", "first-gap"),
                        receipt("blocked", "first-gap"), receipt("pass", "first-gap"))
        for _ in range(6):
            QUEUE.run_one(self.queue, pair)
        self.assertEqual(self.state(), "blocked")
        self.queue.retry("memory")
        QUEUE.run_one(self.queue, pair)
        job = self.queue.claim(time.time())
        self.assertEqual((job["round"], job["stage"]), (2, "discover"))
        self.assertEqual(self.queue.db.execute(
            "SELECT head FROM campaigns WHERE id='memory'"
        ).fetchone()[0], "1" * 40)

    @unittest.skipUnless(os.name == "nt", "Windows Python executable")
    def test_headless_supervisor_supplies_its_installed_console_python_to_gradle(self):
        folder = self.db.parent
        console_python = folder / "python.exe"
        console_python.touch()
        with patch.object(QUEUE.sys, "executable", str(folder / "pythonw.exe")):
            self.assertEqual(QUEUE.tool_environment(folder, {})["ZIPHAP_PYTHON"], str(console_python))
            env = QUEUE.tool_environment(folder, {"ziphap_python": "owner-override"})
            self.assertEqual(env, {"ziphap_python": "owner-override"})

    def test_toolchain_configuration_requires_existing_directories_and_known_keys(self):
        folder = self.db.parent
        config = folder / "toolchain.json"
        config.write_text(json.dumps({"JAVA_HOME": str(folder)}), encoding="utf-8")
        env = QUEUE.tool_environment(folder, {"PATH": "bin"})
        self.assertEqual(env["PATH"], "bin")
        self.assertEqual(env["JAVA_HOME"], str(folder))
        config.write_text(json.dumps({"JAVA_HOME": str(folder / "absent")}), encoding="utf-8")
        with self.assertRaises(QUEUE.ShellUnavailable):
            QUEUE.tool_environment(folder, {})
        config.write_text(json.dumps({"PATH": str(folder)}), encoding="utf-8")
        with self.assertRaises(QUEUE.ShellUnavailable):
            QUEUE.tool_environment(folder, {})

    @unittest.skipUnless(os.name == "nt", "Windows console mode")
    def test_agent_child_has_no_console(self):
        code = "import ctypes,sys; sys.exit(bool(ctypes.windll.kernel32.GetConsoleWindow()))"
        self.assertEqual(QUEUE.run_in_job([sys.executable, "-c", code], self.db.parent, b"fixture"), 0)

    def test_recover_timed_out_writer_reuses_only_a_verified_scoped_commit(self):
        self.queue.pause("memory", True)
        base, candidate = "0" * 40, "1" * 40
        self.queue.start("recover", {"base": base, "allowed": ["fixed.kt"], "completed": {}},
                         receipt("found", "second-gap"),
                         receipt("pass", "second-gap", verifiedTest=verified(JUNIT_TEST, True)))
        QUEUE.run_one(self.queue, FakePair(receipt("pass", "second-gap")))
        job = self.queue.claim(time.time())
        self.queue.fail(job, "TimeoutExpired")
        report = self.db.with_name("junit.log")
        report.write_text("OK (28 tests)\n", encoding="utf-8")
        with patch.object(QUEUE, "git", side_effect=["", f"{candidate} {base}", "outside.kt\0"]):
            with self.assertRaisesRegex(ValueError, "outside the assignment"):
                self.queue.recover_implementation("recover", candidate, report)
        self.assertIsNone(self.queue.claim(time.time()))
        green_paths = ["", f"{candidate} {base}", "fixed.kt\0", ""]
        with (patch.object(QUEUE, "git", side_effect=green_paths),
              patch.object(QUEUE, "verify_test", side_effect=QUEUE.Blocked("unrelated result"))):
            with self.assertRaises(QUEUE.Blocked):
                self.queue.recover_implementation("recover", candidate, report)
        self.assertIsNone(self.queue.claim(time.time()))
        with (patch.object(QUEUE, "git", side_effect=green_paths * 2),
              patch.object(QUEUE, "verify_test", return_value=verified(JUNIT_TEST, False)) as verify):
            self.queue.recover_implementation("recover", candidate, report)
        verify.assert_called_once_with(self.db.parent, self.db.parent / "work/recover",
                                       candidate, JUNIT_TEST, failed=False)
        review = self.queue.claim(time.time())
        self.assertEqual((review["round"], review["stage"]), (1, "review:0"))
        self.assertEqual(json.loads(review["input"])["commit"], candidate)
        rows = self.queue.db.execute(
            "SELECT result FROM receipts WHERE job=? ORDER BY attempt", (job["id"],)
        ).fetchall()
        self.assertEqual(json.loads(rows[0][0])["reason"], "TimeoutExpired")
        recovered = json.loads(rows[1][0])
        self.assertEqual(recovered["verifiedTest"], verified(JUNIT_TEST, False))
        self.assertIn("legacyArtifactSha256", recovered)
        self.assertEqual(json.loads(rows[1][0])["key"], "second-gap")

    def test_invalid_empty_result_is_not_evidence_of_exhaustion(self):
        with self.assertRaises(ValueError):
            QUEUE.parse_report(json.dumps(receipt("empty", evidence="")), "discover")
        QUEUE.run_one(self.queue, FakePair(receipt("empty")))
        for _ in range(3):
            QUEUE.run_one(self.queue, FakePair(ValueError("invalid output")))
        self.assertEqual(self.state(), "blocked")


if __name__ == "__main__":
    unittest.main()
