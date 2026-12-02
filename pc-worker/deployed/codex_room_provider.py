"""Codex App Server over stdio. A durable thread never carries a phone capability."""
from collections import deque
from contextlib import closing, contextmanager
from hashlib import sha256
import json
import os
from pathlib import Path
import queue
import re
import sqlite3
import subprocess
import threading
import time

from codex_agent_provider import (BOOTSTRAP_ENV, DISABLED_FEATURES, FINAL_SCHEMA, MAX_LINE, MAX_OUTPUT,
                                  ProviderError, _ProcessTree, _parse, _pin, bootstrap_secret,
                                  final_report, instructions_for)
from model_orchestration import MODELS, agent_profile, skill_body, subscription_environment
from provider_conversation_context import provider_input


ROOM_KEY = re.compile(r"[a-f0-9]{64}\Z")
NATIVE_ID = re.compile(r"[A-Za-z0-9_-]{1,128}\Z")


def model_rate_limited(error):
    info = error.get("codexErrorInfo") if isinstance(error, dict) else None
    if info in ("usageLimitExceeded", "rateLimitExceeded"):
        return True
    if not isinstance(info, dict) or len(info) != 1:
        return False
    kind, data = next(iter(info.items()))
    return (kind in ("httpConnectionFailed", "responseStreamConnectionFailed", "responseStreamDisconnected")
            and isinstance(data, dict) and data.get("httpStatusCode") == 429)


def inspect_room_home(config):
    if getattr(config, "room_codex_home", None) is None:
        return None, "ROOM_HOME_UNCONFIGURED"
    folder = Path(config.room_codex_home)
    if not folder.is_absolute() or not folder.is_dir():
        return None, "ROOM_HOME_MISSING"
    folder = folder.resolve()
    default_home = Path.home() / ".codex"
    interactive = Path(os.environ.get("CODEX_HOME", default_home)).resolve()
    if folder in (interactive, default_home.resolve()):
        return None, "ROOM_HOME_INTERACTIVE"
    if not (folder / ".ziphap-room-runtime-v1").is_file():
        return None, "ROOM_HOME_MARKER_MISSING"
    # Codex materializes its bundled catalog on the first real turn. Keep custom skill roots out.
    if any((folder / name).exists() for name in ("config.toml", "rules", "plugins", "hooks.json")):
        return None, "ROOM_HOME_CUSTOM_CONFIG"
    skills = folder / "skills"
    bundled = skills / ".system"
    if skills.exists() and (skills.is_symlink() or skills.resolve() != skills or not skills.is_dir() or
            any(entry != bundled for entry in skills.iterdir()) or
            (bundled.exists() and (bundled.is_symlink() or bundled.resolve() != bundled or not bundled.is_dir() or
                                   not (bundled / ".codex-system-skills.marker").is_file()))):
        return None, "ROOM_HOME_CUSTOM_SKILLS"
    return folder, None


def room_home(config):
    return inspect_room_home(config)[0]


class RoomIndex:
    def __init__(self, home):
        self.path = home / "ziphap-room-index.sqlite3"

    @contextmanager
    def connect(self):
        with closing(sqlite3.connect(self.path, timeout=2)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS rooms (room TEXT, account TEXT, thread TEXT NOT NULL UNIQUE, "
                       "PRIMARY KEY(room,account))")
            db.execute("CREATE TABLE IF NOT EXISTS room_runs (thread TEXT, run TEXT, PRIMARY KEY(thread,run))")
            yield db

    def lookup(self, room, account):
        with self.connect() as db:
            entry = db.execute("SELECT thread FROM rooms WHERE room=? AND account=?", (room, account)).fetchone()
            any_thread = db.execute("SELECT 1 FROM rooms WHERE room=? LIMIT 1", (room,)).fetchone() is not None
        return (None if entry is None else _native_id(entry[0])), any_thread

    def bind(self, room, account, thread):
        with self.connect() as db:
            db.execute("INSERT INTO rooms(room,account,thread) VALUES(?,?,?)", (room, account, _native_id(thread)))

    def knows_run(self, thread, run):
        with self.connect() as db:
            return db.execute("SELECT 1 FROM room_runs WHERE thread=? AND run=?", (thread, run)).fetchone() is not None

    def admit_run(self, thread, run):
        with self.connect() as db:
            db.execute("INSERT OR IGNORE INTO room_runs(thread,run) VALUES(?,?)", (thread, _native_id(run)))


def _native_id(value):
    if not isinstance(value, str) or not NATIVE_ID.fullmatch(value):
        raise ProviderError("ROOM_CODEX_PROTOCOL")
    return value


def build_room_launch(config, bootstrap, home):
    exe = _pin(config.executable, config.executable_sha256)
    script = _pin(config.mcp_script, config.mcp_script_sha256)
    if not config.python.is_absolute() or not config.python.is_file():
        raise ProviderError("PROVIDER_CONFIGURATION")
    args = [exe, "app-server", "--listen", "stdio://"]
    for feature in DISABLED_FEATURES:
        args.extend(["--disable", feature])
    args.extend(["--enable", "skip_host_skill_discovery", "--disable", "skill_search",
                 "--disable", "skill_mcp_dependency_install"])
    settings = {
        "approval_policy": "never", "sandbox_mode": "read-only", "web_search": "disabled",
        "project_doc_max_bytes": 0, "model_provider": "openai", "forced_login_method": "chatgpt",
        "history.persistence": "none", "features.code_mode_host": True,
        "mcp_servers.ziphap_device.command": str(config.python),
        "mcp_servers.ziphap_device.args": ["-I", "-B", script],
        "mcp_servers.ziphap_device.env_vars": [BOOTSTRAP_ENV],
        "mcp_servers.ziphap_device.required": True,
        "mcp_servers.ziphap_device.tool_timeout_sec": 180,
        "mcp_servers.ziphap_device.default_tools_approval_mode": "approve",
    }
    for key, value in settings.items():
        args.extend(["-c", key + "=" + json.dumps(value, ensure_ascii=False)])
    env = subscription_environment()
    for name in ("OPENAI_BASE_URL", "OPENAI_ACCESS_TOKEN", "CODEX_BASE_URL", "CODEX_ACCESS_TOKEN",
                 "CODEX_CONFIG", "CODEX_HOME", "CODEX_SQLITE_HOME"):
        env.pop(name, None)
    env.update(CODEX_HOME=str(home), CODEX_SQLITE_HOME=str(home), RUST_LOG="off")
    env[BOOTSTRAP_ENV] = bootstrap_secret(bootstrap)
    return args, env


class AppServer:
    """One owned process and one turn, using a fresh MCP grant for this phone run."""
    def __init__(self, child, cancelled, deadline):
        self.child = child
        self.cancelled = cancelled
        self.deadline = deadline
        self.incoming = queue.Queue(maxsize=24)
        self.events = deque()
        self.stopped = threading.Event()
        self.next_id = 0
        self.bytes_read = 0
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.reader.start()

    def _read(self):
        def put(value):
            while not self.stopped.is_set():
                try:
                    self.incoming.put(value, timeout=.1)
                    return
                except queue.Full:
                    continue
        try:
            while not self.stopped.is_set():
                line = self.child.stdout.readline(MAX_LINE + 1)
                if not line:
                    break
                put(line)
                if len(line) > MAX_LINE:
                    break
        except (OSError, ValueError):
            pass
        finally:
            put(None)

    def check_live(self):
        if self.cancelled.is_set():
            raise ProviderError("PROVIDER_CANCELLED")
        if time.monotonic() >= self.deadline:
            raise ProviderError("PROVIDER_TIMEOUT")

    def send(self, value):
        self.check_live()
        try:
            raw = json.dumps(value, allow_nan=False, separators=(",", ":")).encode("utf-8")
            if len(raw) > MAX_LINE:
                raise ProviderError("ROOM_CODEX_PROTOCOL")
            self.child.stdin.write(raw + b"\n")
            self.child.stdin.flush()
        except (OSError, ValueError):
            raise ProviderError("PROVIDER_RUN_FAILED") from None

    def receive(self):
        while True:
            self.check_live()
            try:
                line = self.incoming.get(timeout=.1)
            except queue.Empty:
                continue
            if line is None:
                raise ProviderError("PROVIDER_RUN_FAILED")
            self.bytes_read += len(line)
            if len(line) > MAX_LINE or self.bytes_read > MAX_OUTPUT:
                raise ProviderError("PROVIDER_OUTPUT_BOUND")
            try:
                message = _parse(line)
            except (ValueError, UnicodeError, RecursionError):
                raise ProviderError("ROOM_CODEX_PROTOCOL") from None
            if type(message) is not dict:
                raise ProviderError("ROOM_CODEX_PROTOCOL")
            if "method" in message and "id" in message:
                # Android approvals travel through the existing broker. This RPC channel
                # never grants native shell, file, login or permission escalation requests.
                self.send({"id": message["id"], "error": {"code": -32601, "message": "Use scoped phone tools"}})
                continue
            return message

    def request(self, method, params, failure="ROOM_CODEX_PROTOCOL"):
        self.next_id += 1
        request_id = self.next_id
        self.send({"id": request_id, "method": method, "params": params})
        while True:
            message = self.receive()
            if message.get("id") == request_id:
                if "error" in message or type(message.get("result")) is not dict:
                    raise ProviderError(failure)
                return message["result"]
            if message.get("method") in ("item/started", "item/completed", "turn/completed", "error"):
                if len(self.events) >= 256:
                    raise ProviderError("PROVIDER_OUTPUT_BOUND")
                self.events.append(message)

    def turn_result(self, thread, turn, started, progress):
        answer = None
        calls = 0
        waiting_for_quota = False
        while True:
            try:
                event = self.events.popleft() if self.events else self.receive()
            except ProviderError as error:
                if waiting_for_quota and error.code == "PROVIDER_TIMEOUT":
                    raise ProviderError("PROVIDER_RATE_LIMITED") from None
                raise
            method = event.get("method")
            params = event.get("params")
            if type(params) is not dict or params.get("threadId") != thread:
                continue
            if method == "error" and params.get("turnId") == turn and model_rate_limited(params.get("error")):
                if params.get("willRetry") is False:
                    raise ProviderError("PROVIDER_RATE_LIMITED")
                if params.get("willRetry") is True:
                    waiting_for_quota = True
                    progress("rate_limited", calls)
                continue
            if method == "turn/completed":
                reported = params.get("turn")
                if type(reported) is not dict or reported.get("id") != turn:
                    continue
                if reported.get("status") == "failed" and model_rate_limited(reported.get("error")):
                    raise ProviderError("PROVIDER_RATE_LIMITED")
                if reported.get("status") != "completed" or not isinstance(answer, str):
                    raise ProviderError("PROVIDER_RUN_FAILED")
                return final_report(answer, started, calls)
            if params.get("turnId") != turn or method not in ("item/started", "item/completed"):
                continue
            waiting_for_quota = False
            item = params.get("item")
            if type(item) is not dict:
                raise ProviderError("ROOM_CODEX_PROTOCOL")
            kind = item.get("type")
            if kind in ("commandExecution", "webSearch", "fileChange", "dynamicToolCall", "imageGeneration"):
                raise ProviderError("UNEXPECTED_AGENT_TOOL")
            if kind == "mcpServerToolCall":
                if item.get("server") != "ziphap_device":
                    raise ProviderError("UNEXPECTED_AGENT_TOOL")
                complete = method == "item/completed"
                calls += int(complete)
                progress("tool_returned" if complete else "tool_running", calls, item.get("tool"))
            if kind == "agentMessage" and method == "item/completed" and item.get("phase") in (None, "final_answer"):
                answer = item.get("text")
                progress("answering", calls)


def _run_turn(rpc, index, room, run_id, owner_request, conversation_context, read_recovery, instructions,
              cwd, config, allowed_tools, started, progress):
    rpc.request("initialize", {"clientInfo": {"name": "ziphap_room_agent", "version": "1"}})
    rpc.send({"method": "initialized"})
    account = rpc.request("account/read", {"refreshToken": False}).get("account")
    if type(account) is not dict or account.get("type") != "chatgpt" or not account.get("email"):
        raise ProviderError("ROOM_CODEX_SIGN_IN_REQUIRED")
    identity = [account["email"], account.get("workspaceName")]
    if type(identity[0]) is not str or (identity[1] is not None and type(identity[1]) is not str):
        raise ProviderError("ROOM_CODEX_PROTOCOL")
    account_key = sha256(json.dumps([room, *identity], ensure_ascii=False).encode("utf-8")).hexdigest()
    resume, seen_room = index.lookup(room, account_key)
    model, effort = config.model, None
    if model is None and config.orchestrate:
        models = rpc.request("model/list", {"includeHidden": False, "limit": 100}).get("data", [])
        catalog = {row["model"]: frozenset(level["reasoningEffort"] for level in row["supportedReasoningEfforts"])
                   for row in models if row.get("hidden") is False and row.get("model") in MODELS}
        model, effort = agent_profile(catalog, allowed_tools, read_recovery) or (None, None)
    common = {"cwd": str(cwd), "sandbox": "read-only", "approvalPolicy": "never",
              "modelProvider": "openai", "baseInstructions": instructions}
    if model is not None:
        common["model"] = model
    if resume is None:
        result = rpc.request("thread/start", {**common, "ephemeral": False})
    else:
        result = rpc.request("thread/resume", {**common, "threadId": resume, "excludeTurns": True},
                             "ROOM_CODEX_RESUME_FAILED")
    thread = result.get("thread")
    if type(thread) is not dict or thread.get("ephemeral") is not False:
        raise ProviderError("ROOM_CODEX_PROTOCOL")
    thread_id = _native_id(thread.get("id"))
    status = thread.get("status")
    if resume is not None and (thread_id != resume or (type(status) is dict and status.get("type") == "active")):
        raise ProviderError("ROOM_CODEX_RESUME_FAILED")
    if resume is None:
        index.bind(room, account_key, thread_id)  # Durable before admitting effects.
    if read_recovery is None:
        context = conversation_context if not seen_room else None
        # The native thread has the turns. A phone ledger update belongs to this account only if its run did.
        if resume is not None and conversation_context is not None:
            previous = conversation_context["previousTask"]
            if previous is not None and index.knows_run(thread_id, previous["sourceRunId"]):
                context = {**conversation_context, "recentTurns": []}
        prompt = provider_input(owner_request, context)
    else:
        prompt = json.dumps({"currentOwnerRequest": owner_request, "readRecovery": read_recovery},
                            ensure_ascii=False, allow_nan=False)
    progress("planning", 0)
    start = {"threadId": thread_id, "input": [{"type": "text", "text": prompt, "text_elements": []}],
             "outputSchema": FINAL_SCHEMA}
    if effort is not None:
        start["effort"] = effort
    index.admit_run(thread_id, run_id)
    try:
        turn = rpc.request("turn/start", start, "ROOM_CODEX_TURN_UNCONFIRMED").get("turn")
    except ProviderError as error:
        if error.code == "PROVIDER_RUN_FAILED":
            raise ProviderError("ROOM_CODEX_TURN_UNCONFIRMED") from None
        raise
    if type(turn) is not dict:
        raise ProviderError("ROOM_CODEX_TURN_UNCONFIRMED")
    return rpc.turn_result(thread_id, _native_id(turn.get("id")), started, progress)


def run_room(config, bootstrap, owner_request, *, room, external_allowed=False, cancelled=None,
             timeout=300, progress=None, conversation_context=None, read_recovery=None, allowed_tools=(), office_persona=None):
    if not external_allowed or not isinstance(room, str) or not ROOM_KEY.fullmatch(room):
        raise ProviderError("ROOM_CODEX_SCOPE")
    home = room_home(config)
    if home is None:
        raise ProviderError("ROOM_CODEX_UNAVAILABLE")
    stop = cancelled if cancelled is not None else threading.Event()
    if stop.is_set():
        raise ProviderError("PROVIDER_CANCELLED")
    started = time.monotonic()
    cwd = home / "workspace"
    cwd.mkdir(exist_ok=True)
    if cwd.resolve().parent != home or any(cwd.iterdir()):
        raise ProviderError("PROVIDER_CONFIGURATION")
    args, env = build_room_launch(config, bootstrap, home)
    instructions = instructions_for(conversation_context, read_recovery, office_persona)
    if config.orchestrate:
        instructions += "\n\n" + skill_body()
    def emit(stage, calls, tool=None):
        if progress is not None:
            progress({"stage": stage, "calls": calls, "toolName": tool})
    emit("starting", 0)
    if stop.is_set():
        raise ProviderError("PROVIDER_CANCELLED")
    child = subprocess.Popen(args, cwd=cwd, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                             stderr=subprocess.DEVNULL, start_new_session=os.name != "nt",
                             creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
    tree = rpc = None
    try:
        tree = _ProcessTree(child)
        rpc = AppServer(child, stop, started + timeout)
        result = _run_turn(rpc, RoomIndex(home), room, bootstrap["parentRunId"], owner_request, conversation_context, read_recovery,
                           instructions, cwd, config, allowed_tools, started, emit)
        rpc.check_live()
        child.stdin.close()
        try:
            child.wait(timeout=3)  # Give the rollout writer a graceful shutdown before closing the job.
        except subprocess.TimeoutExpired:
            pass
        return result
    finally:
        if rpc is not None:
            rpc.stopped.set()
        try:
            if tree is not None:
                tree.terminate()
            if child.poll() is None:
                child.kill()
            child.wait(timeout=5)
        finally:
            child.stdin.close()
            child.stdout.close()
            if rpc is not None:
                rpc.reader.join(timeout=1)
            if tree is not None:
                tree.close()
