"""Inspect one ZipHap conversation over a paired ADB connection without opening its UI."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
from chat_private_output import private_output


BASE = "content://com.user.localagent.briefing/v1"
LOCAL_DIR = Path(__file__).resolve().parent.parent / ".local"
PRIVATE_DIR = LOCAL_DIR / "chat-inspect"
IDENTIFIER = re.compile(r"[A-Za-z0-9_-]{1,128}")
RUN_STATES = frozenset(("queued", "running", "waiting_approval", "paused", "completed", "cancelled", "failed", "interrupted"))
# Only product enums can leave the work metadata endpoint, even if a newer provider adds free text.
WORK_KINDS = frozenset("RATIONALE PLAN CONTEXT INFERENCE APPROVAL TOOL VERIFICATION FILE ANSWER RUN".split())
WORK_CODES = frozenset("""
    RUN_STARTED SEMANTIC_STARTED PLAN_READY DECISION_EXPLAINED CONTEXT_READY INFERENCE_STARTED INFERENCE_FINISHED
    APPROVAL_WAITING APPROVAL_ACCEPTED APPROVAL_DECLINED TOOL_STARTED TOOL_RESULT VERIFICATION_RECORDED
    FILE_CHANGE ANSWER_STARTED ANSWER_FINISHED ANSWER_PAUSED RUN_FINISHED RUN_INTERRUPTED
""".split())
EVIDENCE = frozenset(("VERIFIED", "PREPARED", "UNVERIFIED", "FAILED"))
FAILURE_DIR = "/storage/emulated/0/Android/data/com.user.localagent/files/diagnostics"
FAILURE_BYTES = 512 * 1024
FAILURE_STAGES = frozenset("""
    chat_run chat_paused planning direct_tool tool_execution result_verification cloud_register
    cloud_prepare cloud_launch cloud_first_response cloud_question cloud_result
""".split())
FAILURE_CODES = frozenset("""
    SESSION_UNKNOWN SESSION_NOT_FOUND SESSION_NOT_ACTIVE BRIDGE_AUTHORITY_CHANGED BRIDGE_PAIRING_CHANGED
    BRIDGE_OWNER_REQUEST_CHANGED PRIVATE_CLOUD_INPUT PC_REGISTER_UNCONFIRMED PC_REGISTRATION_ROUTE_UNCONFIRMED
    CLOUD_CONNECTION_INTERRUPTED PROVIDER_NOT_STARTED PROVIDER_BUSY PROVIDER_TIMEOUT PROVIDER_RATE_LIMITED
    PROVIDER_DEADLINE PROVIDER_NOT_CONFIGURED PROVIDER_RUN_FAILED PROVIDER_FINAL_FORMAT PROVIDER_FAILED
    FINAL_ALL_READS_WITHHELD FINAL_MISSING_PLAN FINAL_TOOL_BUDGET FINAL_PROVIDER_INCOMPLETE FINAL_EVIDENCE_INCOMPLETE
    PC_BRIDGE_TIMEOUT_POST_REGISTER PC_BRIDGE_TIMEOUT_GET_REGISTER PC_BRIDGE_TIMEOUT_POST_LAUNCH
    PC_BRIDGE_TIMEOUT_GET_PROVIDER PC_BRIDGE_TIMEOUT_GET_SESSION_STATUS PC_BRIDGE_TIMEOUT_POST_PLAN_ACK
    PC_BRIDGE_TIMEOUT_POST_CLAIM PC_BRIDGE_TIMEOUT_POST_RESULT pc_register_offline_before_send
    cloud_register_PcUnavailable execution_not_verified tool_exception tool_call_truncated process_restarted
    waiting_browser_auth browser_auth_on_phone browser_auth_resume_expired provider_question_not_resumable
    waiting_goal_condition KORAIL_LOOKUP_BLOCKED SEOUL_RESERVATION_ACCESS_REDIRECT EFFECT_UNRESOLVED
""".split())
TASK_STOP = re.compile(
    r"(?P<at>\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z)"
    r" stage=(?P<stage>[A-Za-z0-9_.-]{1,96}) code=(?P<code>[A-Za-z0-9_.-]{1,96})"
    r" chain=[^\r\n]*? at=[^\r\n]*? run=(?P<run>[A-Za-z0-9_-]{1,96})"
    r" tool=[A-Za-z0-9_.-]{0,96} steps=(?P<steps>[0-9]{1,8}) verified=(?P<verified>[0-9]{1,8})"
    r" recent\(tool:verification:success:effectNotApplied\)=[^\r\n]*"
)


class ReadError(Exception):
    """An error whose message can safely appear on the development console."""


def identifier(value):
    if not isinstance(value, str) or not IDENTIFIER.fullmatch(value):
        raise ValueError("잘못된 ID 형식입니다.")
    return value


def id_argument(value):
    try:
        return identifier(value)
    except ValueError as exc:
        raise argparse.ArgumentTypeError(str(exc)) from None


def limit(value):
    number = int(value)
    if not 1 <= number <= 60:
        raise ValueError("조회 개수는 1~60입니다.")
    return number


def locate_adb(override):
    if override:
        return override
    executable = "adb.exe" if os.name == "nt" else "adb"
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        if os.environ.get(var):
            candidate = Path(os.environ[var]) / "platform-tools" / executable
            if candidate.is_file():
                return str(candidate)
    installed = shutil.which("adb")
    if installed:
        return installed
    location = LOCAL_DIR / "chat-inspect-adb.txt"
    if location.is_file():
        candidate = Path(location.read_text(encoding="utf-8-sig").strip())
        if candidate.is_absolute() and candidate.is_file():
            return str(candidate)
    return executable


class Phone:
    def __init__(self, adb, serial=None):
        self.command = [adb] + (["-s", serial] if serial else [])

    def run(self, command):
        try:
            return subprocess.run(command, capture_output=True, timeout=40, check=False,
                                  creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        except FileNotFoundError:
            raise ReadError("ADB를 찾을 수 없습니다. --adb로 Android SDK의 adb 경로를 지정해 주세요.") from None
        except (OSError, subprocess.TimeoutExpired):
            raise ReadError("ADB 조회를 마치지 못했습니다. 연결 상태를 확인해 주세요.") from None

    def select_duplicate_transport(self):
        # Wireless ADB can register both an mDNS and IP transport for a single phone.
        ambiguous = "여러 ADB 기기가 연결돼 있습니다. --serial로 집순이를 설치한 기기를 지정해 주세요."
        listing = self.run([self.command[0], "devices"])
        lines = listing.stdout.decode("utf-8", errors="replace").splitlines()
        devices = [line.split() for line in lines if line.strip() and not line.startswith("List of devices")]
        if listing.returncode or not devices or any(len(d) != 2 or d[1] != "device" for d in devices):
            raise ReadError(ambiguous)
        identities = set()
        for transport, _ in devices:
            probe = self.run([self.command[0], "-s", transport, "shell", "getprop", "ro.serialno"])
            identity = probe.stdout.strip()
            if probe.returncode or not identity or identity.lower() == b"unknown":
                raise ReadError(ambiguous)
            identities.add(identity)
        if len(identities) != 1:
            raise ReadError(ambiguous)
        self.command += ["-s", devices[0][0]]

    def get(self, operation, *segments):
        # adb exec-out joins remote arguments; only fixed operations, IDs and numbers reach Android.
        uri = "/".join([BASE, operation] + [identifier(str(part)) for part in segments])
        remote = ["exec-out", "content", "read", "--user", "0", "--uri", uri]
        result = self.run(self.command + remote)
        if result.returncode and len(self.command) == 1 and b"more than one device" in result.stderr.lower():
            self.select_duplicate_transport()
            result = self.run(self.command + remote)
        if result.returncode:
            raise ReadError("ADB 연결을 확인해 주세요. 여러 기기가 연결되어 있으면 --serial로 선택할 수 있습니다.")
        try:
            reply = json.loads(result.stdout.decode("utf-8"))
        except (ValueError, UnicodeError):
            raise ReadError("대화 조회 응답을 읽을 수 없습니다. 연결과 설치된 집순이 버전을 확인해 주세요.") from None
        if not isinstance(reply, dict) or type(reply.get("schemaVersion")) is not int or reply["schemaVersion"] != 1:
            raise ReadError("지원하는 대화 조회 응답 형식을 확인할 수 없습니다.")
        if "error" in reply:
            # Never echo phone-supplied error messages, stderr, or a partially read transcript.
            code = reply["error"]
            if code == "DEVICE_LOCKED":
                raise ReadError("재부팅 후 처음 한 번은 휴대전화 잠금을 풀어야 저장된 대화를 읽을 수 있습니다.")
            if code == "BUSY":
                raise ReadError("휴대전화에서 다른 기록을 조회하고 있습니다. 잠시 후 다시 시도해 주세요.")
            label = code if code in ("NOT_FOUND", "INVALID_REQUEST") else "READ_FAILED"
            raise ReadError(f"휴대전화에서 조회를 마치지 못했습니다 ({label}). 방·분기·기록 위치를 확인해 주세요.")
        return reply

    def task_stops(self, run):
        run = identifier(run)
        records = []
        available = False
        for name in ("failures.old.log", "failures.log"):
            path = f"{FAILURE_DIR}/{name}"
            # Filter on Android before transport. No log paths or shell text come from the device or user.
            command = f"if [ -r {path} ]; then tail -c {FAILURE_BYTES} {path} | grep -F -e ' run={run} '; else exit 2; fi"
            try:
                result = self.run(self.command + ["exec-out", command])
            except ReadError:
                continue
            if result.returncode in (0, 1):
                available = True
                records.extend(parse_task_stops(result.stdout, run))
        records = records[-3:]
        return {"status": "matched" if records else "missing" if available else "unavailable", "entries": records}


def parse_task_stops(raw, run):
    records = []
    for line in raw[-FAILURE_BYTES:].decode("utf-8", errors="replace").splitlines():
        if len(line) > 4096:
            continue
        match = TASK_STOP.fullmatch(line)
        if match is None or match["run"] != run:
            continue
        steps, verified = int(match["steps"]), int(match["verified"])
        if verified > steps:
            continue
        stage, code = match["stage"], match["code"]
        records.append({"at": match["at"], "stage": stage if stage in FAILURE_STAGES else "other",
                        "code": code if code in FAILURE_CODES else "OTHER", "steps": steps, "verified": verified})
    return records


def page(phone, operation, key, path, count, cursor):
    parts = [*path, count]
    if cursor is not None:
        parts.append(identifier(cursor))
    reply = phone.get(operation, *parts)
    if any(reply.get(field) != value for field, value in zip(("threadId", "branchId", "runId"), path)):
        raise ReadError("요청한 방·분기 또는 작업의 조회 결과를 확인할 수 없습니다.")
    records = reply.get(key)
    if not isinstance(records, list) or len(records) > count or "nextCursor" not in reply:
        raise ReadError("휴대전화의 목록 응답이 올바르지 않습니다.")
    if any(not isinstance(row, dict) for row in records):
        raise ReadError("휴대전화의 목록 항목을 확인할 수 없습니다.")
    ids = [identifier(row.get("id")) for row in records]
    following = reply["nextCursor"]
    if following is not None:
        following = identifier(following)
        if following not in ids:
            raise ReadError("다음 조회 위치를 확인할 수 없습니다.")
    if len(ids) != len(set(ids)) or cursor in ids:
        raise ReadError("같은 항목이 다시 반환돼 조회를 중단했습니다.")
    return records, following, reply.get("status")


def active_branch(phone, room):
    cursor = None
    visited = set()
    while True:
        rows, cursor, _ = page(phone, "branches", "branches", (room,), 60, cursor)
        for row in rows:
            if row.get("active") is True:
                return row["id"]
        if cursor is None:
            raise ReadError("이 방의 활성 분기를 찾을 수 없습니다. branches로 확인한 분기를 지정해 주세요.")
        if cursor in visited:
            raise ReadError("분기 목록의 다음 위치를 확인할 수 없습니다.")
        visited.add(cursor)


def message_body(phone, room, branch, message):
    offset = 0
    parts = []
    digest = hashlib.sha256()
    revision = None
    while True:
        item = phone.get("body", room, branch, message, offset)
        if (item.get("threadId") != room or item.get("branchId") != branch or item.get("id") != message
                or type(item.get("offset")) is not int or item["offset"] != offset
                or not isinstance(item.get("text"), str) or "nextOffset" not in item):
            raise ReadError("요청한 메시지의 본문을 확인할 수 없습니다.")
        if offset == 0:
            revision = item.get("revision")
            if not isinstance(revision, str) or not re.fullmatch(r"[0-9a-f]{64}", revision):
                raise ReadError("본문의 버전을 확인할 수 없습니다.")
        elif item.get("revision") != revision:
            raise ReadError("읽는 중에 본문이 바뀌었습니다. 다시 조회해 주세요.")
        chunk = item["text"]
        units = len(chunk.encode("utf-16-le")) // 2
        if units > 4096:
            raise ReadError("예상한 본문 조각 크기를 초과했습니다.")
        parts.append(chunk)
        digest.update(chunk.encode("utf-8"))
        following = item["nextOffset"]
        if following is None:
            if digest.hexdigest() != revision:
                raise ReadError("읽어 온 내용이 휴대전화의 본문 버전과 일치하지 않습니다.")
            return "".join(parts)
        if type(following) is not int or units == 0 or following != offset + units:
            raise ReadError("본문을 빠짐없이 이어 읽을 수 없어 조회를 중단했습니다.")
        offset = following


def work_page(phone, args, branch):
    rows, cursor, status = page(phone, "work", "events", (args.room, branch, args.run), args.limit, args.before)
    if not isinstance(status, str) or status not in RUN_STATES:
        raise ReadError("작업 상태를 확인할 수 없습니다.")
    events = []
    for row in rows:
        if type(row.get("at")) is not int or row["at"] < 0:
            raise ReadError("작업 기록의 시각을 확인할 수 없습니다.")
        event = {"id": row["id"], "at": row["at"]}
        for key, allowed in (("kind", WORK_KINDS), ("code", WORK_CODES), ("evidence", EVIDENCE)):
            if key == "evidence" and row.get(key) is None:
                continue
            value = row.get(key)
            if not isinstance(value, str) or not value.isascii() or value.upper() not in allowed:
                raise ReadError("지원하는 작업 기록 값인지 확인할 수 없습니다.")
            event[key] = value
        events.append(event)
    result = {"room": args.room, "branch": branch, "runId": args.run, "status": status, "events": events, "nextCursor": cursor}
    if args.failure_details:
        result["failureDetails"] = phone.task_stops(args.run)
    return result


def inspect(phone, args):
    if args.action in ("rooms", "branches"):
        is_room = args.action == "rooms"
        operation = "titles" if is_room and args.titles else args.action
        fields = ("id", "updatedAt", "activeBranchId", "archived") if is_room else ("id", "createdAt", "active")
        if operation == "titles":
            fields += ("title",)
        path = [] if is_room else [args.room]
        rows, cursor, _ = page(phone, operation, args.action, path, args.limit, args.after)
        return {args.action: [{k: r[k] for k in fields} for r in rows], "nextCursor": cursor}
    branch = args.branch or active_branch(phone, args.room)
    if args.action == "work":
        return work_page(phone, args, branch)
    result = {"room": args.room, "branch": branch}
    if args.action == "read" and args.message:
        result.update(id=args.message, text=message_body(phone, args.room, branch, args.message))
        return result
    rows, cursor, _ = page(phone, "messages", "messages", (args.room, branch), args.limit, args.before)
    messages = []
    for row in rows:
        item = {key: row[key] for key in ("id", "role", "createdAt")}
        for key in ("runId", "status"):
            if key in row:
                item[key] = row[key]
        if args.action == "read":
            item["text"] = message_body(phone, args.room, branch, item["id"])
        messages.append(item)
    return dict(result, messages=messages, nextCursor=cursor)


def options(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", metavar="PATH", help="Android SDK adb 실행 파일")
    parser.add_argument("--serial", help="ADB 기기 선택 (여러 대 연결 시)")
    subs = parser.add_subparsers(dest="action", required=True)
    for action, description in (("rooms", "대화방 목록"), ("branches", "선택한 방의 분기"),
                                ("messages", "선택한 방·분기의 메시지 메타데이터"), ("read", "선택한 방·분기의 본문"),
                                ("work", "선택한 실행의 상태·작업 단계·검증 여부")):
        cmd = subs.add_parser(action, help=description)
        if action != "rooms":
            cmd.add_argument("room", type=id_argument)
        if action == "work":
            cmd.add_argument("run", type=id_argument, help="messages에서 확인한 runId")
            cmd.add_argument("--failure-details", action="store_true", help="이 실행의 제한된 실패 분류와 진행 건수 포함")
        if action == "rooms":
            cmd.add_argument("--titles", action="store_true", help="방 이름 포함")
        if action in ("rooms", "branches"):
            cmd.add_argument("--after", type=id_argument, help="직전 목록의 nextCursor")
        else:
            cmd.add_argument("--branch", type=id_argument, help="생략하면 선택한 방의 활성 분기")
            cmd.add_argument("--before", type=id_argument, help="이전 페이지의 nextCursor")
        if action == "read":
            cmd.add_argument("--message", type=id_argument, help="단일 메시지 ID")
        cmd.add_argument("--limit", type=limit, default=12 if action == "read" else 20, help="페이지당 1~60개")
        if action in ("rooms", "read"):
            cmd.add_argument("--stdout", action="store_true", help="제목 또는 본문을 터미널로 직접 출력")
    args = parser.parse_args(argv or ["rooms"])
    if args.action == "read" and args.message and args.before:
        parser.error("--message와 --before는 각각 단일 메시지와 페이지 조회용입니다.")
    return args


def main(argv=None):
    args = options(sys.argv[1:] if argv is None else argv)
    try:
        result = inspect(Phone(locate_adb(args.adb), args.serial), args)
        encoded = (json.dumps(result, indent=2, ensure_ascii=False, allow_nan=False) + "\n").encode("utf-8")
        private = args.action == "read" or (args.action == "rooms" and args.titles)
        if private and not args.stdout:
            print(private_output(encoded, PRIVATE_DIR))
        else:
            sys.stdout.buffer.write(encoded)
        return 0
    except ReadError as exc:
        print(str(exc), file=sys.stderr)
    except (KeyError, ValueError, TypeError, OSError):
        print("대화 기록을 읽거나 로컬에 저장하지 못했습니다.", file=sys.stderr)
    return 1


if __name__ == "__main__":
    # Keep paths, Korean diagnostics and --help in the same UTF-8 encoding as the JSON output.
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
    raise SystemExit(main())
