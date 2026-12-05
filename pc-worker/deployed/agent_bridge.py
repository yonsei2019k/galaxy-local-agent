"""Experimental authenticated device bridge, independent of orchestration/v1.

Root's HTTPS Handler MUST authenticate the existing paired bearer before calling
dispatch_authenticated. Credentials never come from a model tool argument. The
two session capabilities distinguish agent proposals from phone execution reports.
All personal arguments/results are RAM-only. A new process revokes every session;
there is deliberately no deserializer that can resume or replay a claimed write.
No server/config/environment/process/model/ADB integration is performed on import.
"""
from __future__ import annotations

from contextlib import contextmanager
from dataclasses import dataclass, field
import copy
import hashlib
import hmac
import json
import math
import os
from pathlib import Path
import re
import secrets
import stat
import struct
import threading
import time
import uuid


RESTART_POLICY = "RAM_ONLY_RESTART_REVOKES"
# Fixed host contracts, never inferred from names, model prose or page contents.
PUBLIC_WEB_READS = frozenset({"read_webpage", "search_web", "search_shopping"})
FAILED_READS_HAVE_NO_EFFECT = PUBLIC_WEB_READS | {"read_screen"}
OWNER_RECALL_READS = frozenset({
    "search_memories", "search_conversation_history", "read_analysis_evidence",
    "list_analysis_sources", "search_conversation_imports", "get_sms_summary",
    "list_messenger_notifications", "search_gmail_messages", "read_gmail_message",
})
BROWSER_READ = "read_app_browser_page"
BROWSER_OPEN = "open_app_browser_page"
BROWSER_ACTION = "app_browser_action"
BROWSER_FOLLOWUP_CALLS = 3
PC_BROWSER_OPEN = "open_pc_browser_page"
PC_BROWSER_READ = "read_pc_browser_page"
PC_BROWSER_ACTION = "act_on_pc_browser_page"
PC_BROWSER_TOOLS = frozenset({PC_BROWSER_OPEN, PC_BROWSER_READ, PC_BROWSER_ACTION})
PRIVATE_PHONE_TOOLS = frozenset({'generate_image'})
MAX_CALLS = 18
MAX_EXTENDED_CALLS = 128
MAX_REJECTED_CALLS = 6
# Rejections caused by the model's call content (never values) count toward the pre-execution cap.
_COUNTED_REJECTIONS = frozenset({"TOOL_NOT_OFFERED", "PRIVATE_IMAGE_WORKROOM", "PLAN_TOOL_NOT_SELECTED",
                                 "ARGUMENT_OBJECT", "BROWSER_RECOVERY_READ_ONLY", "RECALL_RECOVERY_READ_ONLY", "WORKSPACE_PROFILE"})
MAX_PHONE_TOOLS = 128
MAX_TOOL_DESCRIPTION_CHARS = 3072
MAX_TTL_MS = 900_000
PHONE_LEASE_MS = 30_000
MAX_ARGUMENT_BYTES = 32_768
MAX_RESULT_BYTES = 131_072
MAX_WIRE_BYTES = 262_144
PC_TOOLS = (
    {"name": "pc_inspect_workspace", "description": "Read one bound workspace directory; no recursion or writes.",
     "inputSchema": {"type": "object", "additionalProperties": False, "properties": {
         "path": {"type": "string", "maxLength": 512}, "limit": {"type": "integer", "minimum": 1, "maximum": 100}}}},
    {"name": "pc_read_file", "description": "Read a complete UTF-8 file within the bound workspace, at most 32768 bytes; no truncation or writes.",
     "inputSchema": {"type": "object", "additionalProperties": False, "properties": {
         "path": {"type": "string", "minLength": 1, "maxLength": 512},
         "maxBytes": {"type": "integer", "minimum": 1, "maximum": 32768}}, "required": ["path"]}},
)
_PATTERNS = frozenset((r"^[a-f0-9]{64}$", r"^[a-fA-F0-9]{64}$", r"^[0-9]{1,19}$",
    r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
    # Fixed anchored patterns of the full Android tool catalog (dates, goal versions, recording ids).
    r"^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$", r"^[0-9]{4}-[0-9]{2}-[0-9]{2}$", r"^[1-9][0-9]{0,18}$"))


class BridgeError(Exception):
    """Only fixed error codes; never stringify arguments, capabilities or file paths."""
    def __init__(self, code, status=400, detail=None):
        self.code, self.status, self.detail = code, status, detail
        super().__init__(code)


def _require(condition, code, status=400):
    if not condition:
        raise BridgeError(code, status)


def canonical(value):
    """Public resultAck digest format: sorted keys, compact JSON, strict UTF-8."""
    try:
        return json.dumps(value, sort_keys=True, ensure_ascii=False, allow_nan=False,
                          separators=(",", ":")).encode("utf-8", "strict")
    except (TypeError, ValueError, UnicodeError, RecursionError):
        raise BridgeError("JSON_VALUE") from None


def _recovery_observations(context, observed):
    """Pack whole receipts newest first. Keep any excerpt separate from whole evidence."""
    limit = 16384
    context.update(observedReads=[], observationsOmitted=False)
    if len(canonical(context)) > limit:
        # The accepted read plan is bounded. A failed lookup's arguments can be much larger.
        context["failedReadTools"] = sorted({entry["tool"] for entry in context["failedReads"]})
        context["failedReads"] = []
        context["observationsOmitted"] = True
    excerpt_candidate = None
    for entry in reversed(observed):
        context["observedReads"].insert(0, entry)
        if len(canonical(context)) > limit:
            context["observedReads"].pop(0)
            context["observationsOmitted"] = True
            if excerpt_candidate is None and len(entry["result"]) > 1024:
                excerpt_candidate = entry
    if excerpt_candidate is not None:
        result = excerpt_candidate["result"]
        context["observedExcerpt"] = {"tool": excerpt_candidate["tool"], "arguments": excerpt_candidate["arguments"],
                                      "start": result[:512], "end": result[-512:]}
        if len(canonical(context)) > limit:
            del context["observedExcerpt"]
    return copy.deepcopy(context)


def _bounded_json(value, maximum):
    count = 0
    def visit(item, depth=0):
        nonlocal count
        count += 1
        _require(depth <= 24 and count <= 8192, "JSON_BOUND")
        if isinstance(item, dict):
            _require(all(type(k) is str for k in item), "JSON_KEY")
            for child in item.values():
                visit(child, depth + 1)
        elif isinstance(item, list):
            for child in item:
                visit(child, depth + 1)
        else:
            _require(item is None or type(item) in (str, bool, int, float), "JSON_VALUE")
            if type(item) is float:
                _require(math.isfinite(item), "JSON_NUMBER")
    visit(value)
    raw = canonical(value)
    _require(len(raw) <= maximum, "JSON_BOUND")
    return raw


def parse_wire(raw):
    """Optional adapter helper. Existing Handler.body already rejects duplicate keys."""
    _require(type(raw) in (bytes, str), "JSON_OBJECT")
    if isinstance(raw, bytes):
        _require(len(raw) <= MAX_WIRE_BYTES, "JSON_BOUND")
        try:
            raw = raw.decode("utf-8", "strict")
        except UnicodeError:
            raise BridgeError("JSON_UTF8") from None
    def pairs(items):
        result = {}
        for key, value in items:
            _require(key not in result, "DUPLICATE_JSON_KEY")
            result[key] = value
        return result
    def invalid_constant(_):
        raise BridgeError("JSON_NUMBER")
    try:
        value = json.loads(raw, object_pairs_hook=pairs, parse_constant=invalid_constant)
    except (ValueError, RecursionError, UnicodeError):
        raise BridgeError("JSON_FORMAT") from None
    _require(type(value) is dict, "JSON_OBJECT")
    _bounded_json(value, MAX_WIRE_BYTES)
    return value


def _shape(value, required, optional=()):
    _require(type(value) is dict and set(required) <= value.keys()
             and value.keys() <= set(required) | set(optional), "BODY_FIELDS")


def _integer(value, low, high):
    _require(type(value) is int and low <= value <= high, "INTEGER_BOUND")
    return value


def _text(value, maximum, blank=False):
    _require(type(value) is str and len(value) <= maximum and "\x00" not in value
             and (blank or bool(value.strip())), "TEXT_BOUND")
    canonical(value)
    return value


def _uuid(value):
    try:
        _require(type(value) is str and str(uuid.UUID(value)) == value, "UUID_REQUIRED")
    except (ValueError, AttributeError):
        raise BridgeError("UUID_REQUIRED") from None
    return value


def _sha(value):
    _require(type(value) is str and re.fullmatch("[a-f0-9]{64}", value) is not None, "SHA_REQUIRED")
    return value


def _schema(schema, depth=0):
    """Small fail-closed subset actually used by the offered Android tool schema.

    Unsupported schema keywords decline registration; they are never silently ignored.
    Patterns are the fixed bounded identifier patterns, not a regex supplied by a model.
    """
    _require(depth <= 12 and type(schema) is dict, "SCHEMA_BOUND")
    allowed = {"type", "properties", "required", "additionalProperties", "oneOf", "items", "enum",
               "minLength", "maxLength", "minimum", "maximum", "minItems", "maxItems", "uniqueItems",
               "pattern", "format", "description"}
    _require(schema.keys() <= allowed, "SCHEMA_UNSUPPORTED")
    if "description" in schema:
        _text(schema["description"], 2048, True)
    if "type" in schema:
        _require(schema["type"] in ("object", "array", "string", "integer", "boolean", "number"), "SCHEMA_TYPE")
    if "oneOf" in schema:
        _require(type(schema["oneOf"]) is list and 1 <= len(schema["oneOf"]) <= 8, "SCHEMA_BOUND")
        for variant in schema["oneOf"]:
            _schema(variant, depth + 1)
    if "properties" in schema:
        _require(type(schema["properties"]) is dict and len(schema["properties"]) <= 40, "SCHEMA_BOUND")
        for key, spec in schema["properties"].items():
            _text(key, 80)
            _schema(spec, depth + 1)
    if schema.get("type") == "object":
        _require(schema.get("additionalProperties") is False, "SCHEMA_OPEN_OBJECT")
    if "required" in schema:
        required = schema["required"]
        _require(type(required) is list and len(required) <= 40 and all(type(x) is str for x in required)
                 and len(set(required)) == len(required), "SCHEMA_REQUIRED")
        if "properties" in schema:
            _require(set(required) <= schema["properties"].keys(), "SCHEMA_REQUIRED")
    if "pattern" in schema:
        _require(type(schema["pattern"]) is str and schema["pattern"] in _PATTERNS, "SCHEMA_PATTERN")
    if "format" in schema:
        _require(schema["format"] == "date-time", "SCHEMA_FORMAT")
    if "enum" in schema:
        _require(type(schema["enum"]) is list and 1 <= len(schema["enum"]) <= 64
                 and all(type(x) in (str, int, bool) for x in schema["enum"]), "SCHEMA_ENUM")
    for key in ("minLength", "maxLength", "minItems", "maxItems"):
        if key in schema:
            _integer(schema[key], 0, 131072)
    for key in ("minimum", "maximum"):
        if key in schema:
            _require(type(schema[key]) in (int, float) and math.isfinite(schema[key]), "SCHEMA_NUMBER")
    for key in ("additionalProperties", "uniqueItems"):
        if key in schema:
            _require(type(schema[key]) is bool, "SCHEMA_BOOLEAN")
    if "items" in schema:
        _schema(schema["items"], depth + 1)


_JSON_TYPE_NAMES = ((type(None), "null"), (bool, "boolean"), (int, "integer"), (float, "number"),
                    (str, "string"), (list, "array"), (dict, "object"))


def _json_type_name(value):
    for python_type, name in _JSON_TYPE_NAMES:
        if type(value) is python_type:
            return name
    return "unknown"


def _fail(code, path, **extra):
    """Detail carries only schema-derived paths/keywords and type names, never argument values."""
    raise BridgeError(code, 400, {"path": path, **extra})


def _validate(value, schema, path=""):
    kind = schema.get("type")
    if kind:
        valid = {"object": type(value) is dict, "array": type(value) is list,
                 "string": type(value) is str, "integer": type(value) is int,
                 "boolean": type(value) is bool,
                 "number": type(value) in (int, float) and math.isfinite(value)}[kind]
        if not valid:
            extra = {"expected": kind, "received": _json_type_name(value)}
            if kind in ("object", "array") and type(value) is str:
                extra["hint"] = "object 또는 array 자리에 문자열을 보냈습니다. 문자열로 감싸지 말고 값 자체를 보내세요."
            _fail("ARGUMENT_TYPE", path, **extra)
    if type(value) is dict:
        missing = sorted(set(schema.get("required", ())) - value.keys())
        if missing:
            _fail("ARGUMENT_REQUIRED", path, missing=missing)
        if schema.get("additionalProperties") is False:
            unknown = value.keys() - schema.get("properties", {}).keys()
            if unknown:
                _fail("ARGUMENT_UNKNOWN", path, unknownKeyCount=len(unknown))
        if "properties" in schema:
            props = schema["properties"]
            for key in value.keys() & props.keys():
                _validate(value[key], props[key], f"{path}/{key}")
    if "oneOf" in schema:
        matches = 0
        for variant in schema["oneOf"]:
            try:
                _validate(value, variant, path)
                matches += 1
            except BridgeError:
                pass
        if matches != 1:
            _fail("ARGUMENT_ONE_OF", path)
    if "enum" in schema:
        if not any(type(value) is type(x) and value == x for x in schema["enum"]):
            _fail("ARGUMENT_ENUM", path, expected="enum")
    if type(value) is str:
        if not schema.get("minLength", 0) <= len(value) <= schema.get("maxLength", MAX_ARGUMENT_BYTES):
            _fail("ARGUMENT_LENGTH", path, expected="length")
        if "pattern" in schema:
            if re.fullmatch(schema["pattern"], value) is None:
                _fail("ARGUMENT_PATTERN", path, expected="pattern")
        if "format" in schema:
            from datetime import datetime
            try:
                parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
            except ValueError:
                _fail("ARGUMENT_DATETIME", path, expected="date-time")
            if parsed.tzinfo is None:
                _fail("ARGUMENT_DATETIME", path, expected="date-time")
    if type(value) in (int, float):
        if not schema.get("minimum", -float("inf")) <= value <= schema.get("maximum", float("inf")):
            _fail("ARGUMENT_RANGE", path, expected="range")
    if type(value) is list:
        if not schema.get("minItems", 0) <= len(value) <= schema.get("maxItems", 128):
            _fail("ARGUMENT_LENGTH", path, expected="length")
        if schema.get("uniqueItems"):
            if len({canonical(x) for x in value}) != len(value):
                _fail("ARGUMENT_UNIQUE", path, expected="uniqueItems")
        if "items" in schema:
            for index, item in enumerate(value):
                _validate(item, schema["items"], f"{path}/{index}")


_CALCULATION_TOKEN = re.compile(r"[0-9]+(?:\.[0-9]*)?|\.[0-9]+|[-+*/()]|[ \t\r\n]+")


def _recovery_calculation_key(arguments):
    """Match the ASCII token boundaries of the phone's OfficeToolEngine calculator."""
    expression = arguments.get("expression")
    if type(expression) is not str or not 1 <= len(expression) <= 512:
        return None
    if set(arguments) - {"expression", "decimalPlaces"}:
        return None
    # OfficeToolEngine.calculation uses 8 display places when the option is omitted.
    places = arguments.get("decimalPlaces", 8)
    if type(places) is not int or not 0 <= places <= 18:
        return None
    pieces = _CALCULATION_TOKEN.findall(expression)
    if "".join(pieces) != expression:
        return None
    tokens = tuple(piece for piece in pieces if piece[0] not in " \t\r\n")
    return (tokens, places) if tokens else None


def result_digest(result):
    _shape(result, ("success", "content", "verification", "effectNotApplied"))
    _require(type(result["success"]) is bool and type(result["effectNotApplied"]) is bool, "RESULT_BOOLEAN")
    _text(result["content"], MAX_RESULT_BYTES, True)
    _require(result["verification"] in ("VERIFIED", "PREPARED", "UNVERIFIED", "FAILED"), "RESULT_VERIFICATION")
    _require(result["verification"] not in ("VERIFIED", "PREPARED") or result["success"], "RESULT_EFFECT_CONFLICT")
    _require(not result["effectNotApplied"] or
             not result["success"] and result["verification"] == "FAILED", "RESULT_EFFECT_CONFLICT")
    return hashlib.sha256(_bounded_json(result, MAX_RESULT_BYTES)).hexdigest()


@dataclass(repr=False)
class _Call:
    call_id: str
    sequence: int
    tool: str
    arguments: dict = field(repr=False)
    payload_digest: str
    state: str = "QUEUED"
    claim_revision: int | None = None
    result: dict | None = field(default=None, repr=False)
    result_hash: str | None = None
    source: str | None = None


@dataclass(repr=False)
class _Session:
    session_id: str
    owner: str
    project: str
    authority: int
    request_digest: str
    profile: str | None
    tools: dict = field(repr=False)
    phone_hash: str = field(repr=False)
    agent_key: str = field(repr=False)
    deadline: int
    expires_at: int
    phone_seen: int
    max_calls: int = MAX_CALLS
    confirmed: bool = False
    revision: int = 1
    state: str = "ACTIVE"
    calls: dict = field(default_factory=dict, repr=False)
    active: str | None = None
    last_ack: dict | None = None
    require_plan: bool = False
    plan: dict | None = field(default=None, repr=False)
    browser_recovery_tools: frozenset[str] | None = None
    browser_followup_from: int | None = None
    recall_recovery_tools: frozenset[str] | None = None
    read_recovery_tools: frozenset[str] | None = None
    finalize_reads_only: bool = False
    rejected_calls: int = 0


class AgentBridge:
    """Thread-safe RAM broker; only Root's authenticated HTTP adapter calls this.

    pc_executor(profile,tool,args) is a trusted read-only injection for tests/host
    integration. Default executes only the two fixed WorkspaceExecutor operations.
    No configuration is read automatically and no credentials are logged.
    """
    def __init__(self, workspace_profiles=None, *, clock_ms=None, epoch_ms=None,
                 pc_executor=None, max_sessions=64, private_roots=()):
        self._clock = clock_ms or (lambda: int(time.monotonic() * 1000))
        self._epoch = epoch_ms or (lambda: int(time.time() * 1000))
        _require("phone-only" not in (workspace_profiles or {}), "WORKSPACE_PROFILE_RESERVED")
        self._profiles = {name: WorkspaceExecutor(path, private_roots=private_roots) for name, path in (workspace_profiles or {}).items()}
        self._pc_executor = pc_executor
        self._limit = _integer(max_sessions, 1, 128)
        self._sessions = {}
        self._owners = set()
        self._lock = threading.RLock()
        self._last_clock = None

    def __repr__(self):
        return "AgentBridge(private RAM sessions; restart revokes)"

    def _now(self):
        now = self._clock()
        _integer(now, 0, 2**63 - 1)
        if self._last_clock is not None and now < self._last_clock:
            for s in self._sessions.values():
                self._revoke(s, "REVOKED")
            raise BridgeError("CLOCK_ROLLBACK_REVOKED", 410)
        self._last_clock = now
        return now

    def _revoke(self, session, target):
        if session.state in ("CLOSED", "EXPIRED", "REVOKED"):
            return
        session.state = target
        session.revision += 1
        if session.active:
            call = session.calls[session.active]
            if call.state == "QUEUED":
                call.state = "CANCELLED"
                session.active = None
            elif call.state in ("CLAIMED", "RUNNING"):
                call.state = "UNKNOWN_EFFECT"
                if target == "REVOKED":
                    session.state = "CANCELLING"

    def _session(self, owner, sid):
        _uuid(owner); _uuid(sid)
        session = self._sessions.get(sid)
        _require(session is not None, "SESSION_MISSING_OR_RESTART_REVOKED", 410)
        _require(hmac.compare_digest(session.owner, owner), "SESSION_AUTHORITY", 403)
        now = self._now()
        self._expire_session(session, now)
        return session, now

    def _expire_session(self, session, now):
        if session.state == "ACTIVE" and now >= session.deadline:
            self._revoke(session, "EXPIRED")
        if session.state == "ACTIVE" and now - session.phone_seen >= PHONE_LEASE_MS:
            self._revoke(session, "REVOKED")

    def _make_room(self, now):
        if len(self._sessions) < self._limit:
            return
        # Keep recent receipts until space is needed. An old capability then gets
        # 410, while the parent-run tombstone still forbids a second registration.
        for session in self._sessions.values():
            self._expire_session(session, now)
            if session.state in ("CLOSED", "REVOKED", "EXPIRED") and session.active is None:
                del self._sessions[session.session_id]
                return
        raise BridgeError("SESSION_CAPACITY", 429)

    @staticmethod
    def _role(session, capability):
        _require(type(capability) is str and re.fullmatch(r"[A-Za-z0-9_-]{32,512}", capability) is not None,
                 "SESSION_CAPABILITY", 403)
        digest = hashlib.sha256(capability.encode("ascii")).hexdigest()
        if hmac.compare_digest(digest, session.phone_hash):
            return "phone"
        if hmac.compare_digest(capability, session.agent_key):
            return "agent"
        raise BridgeError("SESSION_CAPABILITY", 403)

    @staticmethod
    def _active(session):
        _require(session.state == "ACTIVE", "SESSION_NOT_ACTIVE", 410)
        _require(session.confirmed, "PHONE_NOT_CONFIRMED", 409)

    def _pending(self, s):
        if not s.active:
            return None
        c = s.calls[s.active]
        if c.tool.startswith("pc_"):
            return None
        value = {"callId": c.call_id, "sequence": c.sequence, "state": c.state, "tool": c.tool,
                 "arguments": copy.deepcopy(c.arguments), "requestDigest": s.request_digest,
                 "projectBinding": s.project, "authorityRevision": s.authority}
        if c.claim_revision is not None:
            value["claimRevision"] = c.claim_revision
        return value

    def _snapshot(self, s):
        value = {"sessionId": s.session_id, "revision": s.revision, "state": s.state,
                 "expiresAtEpochMs": s.expires_at, "lastSequence": len(s.calls),
                 "allowExternalAgent": True, "tools": copy.deepcopy(list(s.tools.values())),
                 "pendingCall": self._pending(s), "restartPolicy": RESTART_POLICY}
        if s.last_ack:
            value["resultAck"] = copy.deepcopy(s.last_ack)
        if s.require_plan:
            value["requiresPlan"] = True
            value["plan"] = copy.deepcopy(s.plan)
        return value

    @staticmethod
    def _call_view(c):
        value = {"callId": c.call_id, "sequence": c.sequence, "state": c.state}
        if c.result is not None:
            value["result"] = copy.deepcopy(c.result)
            value["resultSource"] = c.source
        return value

    @staticmethod
    def _registration_phone(owner, receipt):
        _require(type(receipt) is str and re.fullmatch(r"[a-f0-9]{64}", receipt) is not None,
                 "REGISTRATION_RECEIPT_FORMAT")
        return hashlib.sha256(f"ziphap-registration-v1:{owner}:{receipt}".encode("ascii")).hexdigest()

    def _registration_receipt(self, owner, receipt):
        phone = self._registration_phone(owner, receipt)
        digest = hashlib.sha256(phone.encode("ascii")).hexdigest()
        session = next((s for s in self._sessions.values() if s.owner == owner), None)
        _require(session is not None and hmac.compare_digest(session.phone_hash, digest),
                 "REGISTRATION_RECEIPT_MISSING", 404)
        self._expire_session(session, self._now())
        _require(session.state == "ACTIVE" and not session.confirmed,
                 "REGISTRATION_RECEIPT_MISSING", 404)
        return self._snapshot(session) | {"phoneCapability": phone}

    def _create(self, owner, body, max_calls, registration_receipt=None):
        _uuid(owner)
        _shape(body, ("version", "parentRunId", "projectBinding", "authorityRevision", "expiresAfterMs",
                      "phoneTools", "pcWorkspaceProfile", "requestDigest"), ("allowExternalAgent", "requirePlan"))
        _require(body.get("allowExternalAgent") is True, "EXTERNAL_AGENT_NOT_ALLOWED", 403)
        require_plan = body.get("requirePlan", False)
        _require(type(require_plan) is bool, "PLAN_REQUIRED_BOOLEAN")
        max_calls = _integer(max_calls, 1, MAX_EXTENDED_CALLS)
        _require(max_calls <= MAX_CALLS or require_plan, "PLAN_REQUIRED_FOR_EXTENDED_BUDGET")
        _require(type(body["version"]) is int and body["version"] == 1 and body["parentRunId"] == owner, "GRANT_BINDING")
        project = _text(body["projectBinding"], 256)
        authority = _integer(body["authorityRevision"], 0, 2**63 - 1)
        ttl = _integer(body["expiresAfterMs"], 1000, MAX_TTL_MS)
        digest = _sha(body["requestDigest"])
        profile = body["pcWorkspaceProfile"]
        _require(profile is None or type(profile) is str and
                 (profile == "phone-only" or profile in self._profiles), "WORKSPACE_PROFILE")
        offered = body["phoneTools"]
        _require(type(offered) is list and len(offered) <= MAX_PHONE_TOOLS, "TOOL_CATALOG_BOUND")
        catalog = {}
        for spec in offered:
            _shape(spec, ("name", "description", "inputSchema"))
            name = spec["name"]
            _require(type(name) is str and re.fullmatch(r"[a-z][a-z0-9_]{0,63}", name) is not None
                     and not name.startswith("pc_") and name not in catalog, "TOOL_NAME")
            _text(spec["description"], MAX_TOOL_DESCRIPTION_CHARS, True)
            _schema(spec["inputSchema"])
            _require(spec["inputSchema"].get("type") == "object", "TOOL_SCHEMA_OBJECT")
            catalog[name] = copy.deepcopy(spec)
        if profile is not None and profile != "phone-only":
            catalog.update({item["name"]: copy.deepcopy(item) for item in PC_TOOLS})
        _require(not require_plan or "plan_task" not in catalog, "PLAN_TOOL_RESERVED")
        _require(bool(catalog), "EMPTY_TOOL_CATALOG")
        _bounded_json(list(catalog.values()), 200_000)
        _require(owner not in self._owners, "PARENT_ALREADY_REGISTERED", 409)
        phone = (secrets.token_urlsafe(32) if registration_receipt is None else
                 self._registration_phone(owner, registration_receipt))
        now = self._now()
        self._make_room(now)
        agent = secrets.token_urlsafe(32)
        s = _Session(str(uuid.uuid4()), owner, project, authority, digest, profile, catalog,
                     hashlib.sha256(phone.encode("ascii")).hexdigest(), agent, now + ttl,
                     self._epoch() + ttl, now, max_calls=max_calls)
        s.require_plan = require_plan
        self._sessions[s.session_id] = s
        self._owners.add(owner)  # Never reset the call budget under the same parent run.
        return self._snapshot(s) | {"phoneCapability": phone}

    def bootstrap_agent(self, owner, session_id, *, local_authenticated=False):
        """Root-only loopback+paired-auth function, not a public agent/MCP route.

        Root may adapt this only through its authenticated loopback control IPC;
        never expose it through public agent routes or MCP tools. Root passes the
        result to private RAM launcher state, not model arguments/logs/Git. No
        phone capability is returned.
        """
        _require(local_authenticated is True, "LOCAL_BOOTSTRAP_REQUIRED", 403)
        with self._lock:
            s, _ = self._session(owner, session_id)
            self._active(s)
            return {"sessionId": s.session_id, "parentRunId": s.owner,
                    "agentCapability": s.agent_key, "revision": s.revision}

    def authenticate_phone(self, owner, session_id, capability, owner_request=None):
        """Root host adapter: role-only for status/cancel; exact owner text for launch.

        Does not launch a provider or return secrets. Missing text means role-only,
        NOT a successful launch check. Request text is hashed transiently, never
        stored here. Handler must still perform its existing paired authentication.
        """
        with self._lock:
            s, _ = self._session(owner, session_id)
            _require(self._role(s, capability) == "phone", "CAPABILITY_ROLE", 403)
            if owner_request is not None:
                self._active(s)
                _text(owner_request, 12000)
                digest = hashlib.sha256(owner_request.encode("utf-8", "strict")).hexdigest()
                _require(hmac.compare_digest(digest, s.request_digest), "OWNER_REQUEST_DIGEST", 403)
            snapshot = self._snapshot(s)
            if owner_request is not None:
                # Internal metadata for the provider launcher only, outside the v1 phone response.
                snapshot["providerTimeoutSeconds"] = 600 if s.max_calls > MAX_CALLS else 300
                snapshot["roomPersistenceAllowed"] = s.profile == "phone-only" and s.require_plan
            return snapshot

    @staticmethod
    def _plan_text(value, maximum):
        _text(value, maximum)
        _require(len(value.encode("utf-16-le", "strict")) // 2 <= maximum, "PLAN_TEXT_BOUND")

    def _propose_plan(self, s, body):
        self._active(s)
        _require(s.require_plan, "PLAN_NOT_REQUIRED", 409)
        _shape(body, ("goal", "requiredTools", "constraints"))
        self._plan_text(body["goal"], 1000)
        names, constraints = body["requiredTools"], body["constraints"]
        _require(type(names) is list and len(names) <= 12 and
                 all(type(name) is str and name in s.tools for name in names), "PLAN_TOOLS")
        _require(len(set(names)) == len(names), "PLAN_TOOLS")
        _require(not PRIVATE_PHONE_TOOLS.intersection(names), "PRIVATE_IMAGE_WORKROOM", 403)
        _require(type(constraints) is list and len(constraints) <= 6, "PLAN_CONSTRAINTS")
        for item in constraints:
            self._plan_text(item, 240)
        bound = {"version": 1, "parentRunId": s.owner, "projectBinding": s.project,
                 "authorityRevision": s.authority, "requestDigest": s.request_digest,
                 "goal": body["goal"], "requiredTools": names, "constraints": constraints}
        digest = hashlib.sha256(canonical(bound)).hexdigest()
        if s.plan is not None:
            _require(hmac.compare_digest(s.plan["planDigest"], digest), "PLAN_PAYLOAD_CONFLICT", 409)
            return self._snapshot(s)
        _require(not s.calls, "PLAN_AFTER_EFFECTS", 409)
        s.plan = {"state": "AWAITING_HOST", "planDigest": digest, "requestDigest": s.request_digest,
                  "goal": body["goal"], "requiredTools": copy.deepcopy(names), "constraints": copy.deepcopy(constraints)}
        s.revision += 1
        return self._snapshot(s)

    @staticmethod
    def _complete_pc_observation(c):
        """Operation-level current host evidence; never phone or whole-goal evidence."""
        if c.source != "PC_WORKSPACE" or c.state != "COMPLETED" or c.result is None:
            return False
        r = c.result
        if not r["success"] or r["verification"] != "VERIFIED" or r["effectNotApplied"]:
            return False
        try:
            if result_digest(r) != c.result_hash:
                return False
            data = parse_wire(r["content"])
            if data.get("path") != c.arguments.get("path", "") or data.get("readOnly") is not True or data.get("filesChanged") is not False:
                return False
            if data.get("partial") is not False:
                return False
            if c.tool == "pc_inspect_workspace":
                entries = data.get("entries")
                return (data.get("enumerationComplete") is True and data.get("recursive") is False
                        and type(entries) is list and len(entries) <= c.arguments.get("limit", 50))
            if c.tool == "pc_read_file":
                text = data.get("text")
                if type(text) is not str or data.get("complete") is not True:
                    return False
                raw = text.encode("utf-8", "strict")
                return (type(data.get("bytes")) is int and data["bytes"] == len(raw)
                        and len(raw) <= c.arguments.get("maxBytes", 32768)
                        and data.get("sha256") == hashlib.sha256(raw).hexdigest())
            return False
        except (BridgeError, UnicodeError, ValueError):
            return False

    def read_recovery_context(self, owner, session_id, capability, *, before_plan=False, settled_only=False,
                              continue_partial_reads=False, reconsider_public_read_question=False,
                              finish_read_gap=False, browser_readback_only=False):
        """Reconsider safe reads, or finish a planned browser observation without navigating again."""
        with self._lock:
            session, _ = self._session(owner, session_id)
            _require(self._role(session, capability) == "phone", "CAPABILITY_ROLE", 403)
            self._active(session)
            plan = session.plan
            if settled_only:
                completed_browser = self._completed_pc_browser_reads(session)
                if completed_browser is not None:
                    return completed_browser
            if finish_read_gap or browser_readback_only:
                readback = self._pc_browser_readback_gap(session)
                if readback is not None or browser_readback_only:
                    return readback
                if session.profile != "phone-only":
                    return None
            if not finish_read_gap and not settled_only and before_plan and session.require_plan and session.profile == "phone-only" and plan is None and not session.calls:
                return {"planAccepted": False, "acceptedTools": [], "failedReads": [], "observedReads": []}
            browser_tools = {BROWSER_OPEN, BROWSER_READ}
            if (session.require_plan and plan and plan["state"] == "ACCEPTED"
                    and set(plan["requiredTools"]) == browser_tools and session.active is None
                    and session.calls
                    and all(call.tool in browser_tools and call.state == "COMPLETED"
                            and call.source == "PHONE_EXECUTOR" and call.result and call.result["success"]
                            and call.result["verification"] == "VERIFIED" and not call.result["effectNotApplied"]
                            for call in session.calls.values())):
                calls = list(session.calls.values())
                if calls[-1].tool == "read_app_browser_page" and (before_plan or settled_only) and any(
                        call.tool == "open_app_browser_page" for call in calls[:-1]):
                    context = {"planAccepted": True, "acceptedTools": [], "browserObservationComplete": True,
                               "failedReads": [], "observedReads": [{"tool": calls[-1].tool,
                               "arguments": {}, "result": calls[-1].result["content"]}]}
                    if len(canonical(context)) <= 16384:
                        session.browser_recovery_tools = frozenset()
                        return context
                if not settled_only and len(calls) < session.max_calls and all(call.tool == "open_app_browser_page" for call in calls):
                    session.browser_recovery_tools = frozenset({"read_app_browser_page"})
                    return {"planAccepted": True, "acceptedTools": ["read_app_browser_page"],
                            "browserOpened": True, "failedReads": [], "observedReads": []}
            if before_plan:
                browser_followup = self._browser_followup(session)
                if browser_followup is not None:
                    return browser_followup
            reads = FAILED_READS_HAVE_NO_EFFECT | OWNER_RECALL_READS | {
                "calculate", "date_calculate", "get_current_datetime", "search_notes", "read_note"}
            if (not session.require_plan or not plan or plan["state"] != "ACCEPTED"
                    or not plan["requiredTools"] or not set(plan["requiredTools"]) <= reads | {"patch_note", "screen_action"}
                    or session.active):
                return None
            required = set(plan["requiredTools"])
            recall_plan = bool(required & OWNER_RECALL_READS)
            if recall_plan and (session.profile != "phone-only" or not required <= reads):
                return None
            observed, verified_tools = [], set()
            unresolved_reads = {}
            for call in session.calls.values():
                if (call.state != "COMPLETED" or call.source != "PHONE_EXECUTOR" or not call.result
                        or call.tool not in reads):
                    return None
                entry = {"tool": call.tool, "arguments": call.arguments}
                if call.result["success"] and call.result["verification"] == "VERIFIED" and not call.result["effectNotApplied"]:
                    observed.append(entry | {"result": call.result["content"]})
                    verified_tools.add(call.tool)
                    unresolved_reads.pop(call.payload_digest, None)
                elif (not call.result["success"] and call.result["verification"] == "FAILED" and
                      (call.result["effectNotApplied"] or call.tool in FAILED_READS_HAVE_NO_EFFECT)):
                    unresolved_reads[call.payload_digest] = entry
                else:
                    return None
            failed = list(unresolved_reads.values())
            read_only = required <= reads
            all_required_reads_verified = required <= verified_tools
            read_budget_exhausted = len(session.calls) >= session.max_calls
            read_rejection_limit = session.rejected_calls >= MAX_REJECTED_CALLS
            out_of_calls = read_budget_exhausted or read_rejection_limit
            if finish_read_gap:
                remaining = [name for name in plan["requiredTools"] if name not in verified_tools]
                if (not read_only or recall_plan or not (observed or failed)
                        or not remaining or out_of_calls or session.finalize_reads_only):
                    return None
                context = _recovery_observations({
                    "planAccepted": True, "acceptedTools": plan["requiredTools"], "completedReadTools": sorted(verified_tools),
                    "remainingReads": remaining, "alternateTargetReads": [], "failedReads": failed, "finishReadGap": True,
                }, observed)
                session.read_recovery_tools = frozenset(remaining)
                return context
            # Reading one target does not fulfill every lookup using the same tool.
            # A partial report may reconsider an alternate target in an already accepted read-only plan.
            completed = [name for name in plan["requiredTools"] if name in verified_tools]
            alternates = [name for name in completed
                          if session.tools[name]["inputSchema"].get("properties")
                          or session.tools[name]["inputSchema"].get("oneOf")]
            if failed:
                alternates = [name for name in alternates if name in PUBLIC_WEB_READS] if required <= PUBLIC_WEB_READS else []
            if reconsider_public_read_question and required <= PUBLIC_WEB_READS and not failed:
                return None  # There is no unresolved public lookup to reconsider.
            question_has_unresolved_public_read = (
                reconsider_public_read_question and bool(failed) and required <= PUBLIC_WEB_READS
            )
            continue_alternate = ((continue_partial_reads or question_has_unresolved_public_read)
                                  and before_plan and not settled_only
                                  and read_only and not recall_plan and bool(alternates)
                                  and not out_of_calls and not session.finalize_reads_only)
            if (observed and (before_plan or settled_only)
                    and ((all_required_reads_verified and not failed and not continue_alternate)
                         or (out_of_calls and read_only))):
                context = _recovery_observations({
                    "planAccepted": True, "acceptedTools": [], "readObservationsComplete": True,
                    "readBudgetExhausted": read_budget_exhausted, "readRejectionLimitReached": read_rejection_limit,
                    "completedReadTools": completed,
                    "unverifiedReadTools": [name for name in plan["requiredTools"] if name not in verified_tools],
                    "failedReadTools": sorted({entry["tool"] for entry in failed}), "failedReads": [],
                }, observed)
                if not (context["observedReads"] or context.get("observedExcerpt")):
                    return None
                session.finalize_reads_only = True
                return context
            if (all_required_reads_verified and not continue_alternate) or session.finalize_reads_only or out_of_calls:
                return None
            if recall_plan:
                # A recovery provider sees only phone-delivered receipts. It can finish
                # the unfulfilled tools in the same accepted read-only plan.
                remaining = [name for name in plan["requiredTools"] if name not in verified_tools]
                if session.recall_recovery_tools is not None or (settled_only and not observed):
                    return None
                context = _recovery_observations({
                    "planAccepted": True, "acceptedTools": remaining, "completedReadTools": completed, "failedReads": failed,
                }, observed)
                session.recall_recovery_tools = frozenset(remaining)
                return context
            if settled_only:
                return None
            context = {"planAccepted": True, "acceptedTools": plan["requiredTools"], "failedReads": failed}
            if read_only:
                remaining = [name for name in plan["requiredTools"] if name not in verified_tools]
                context.update(completedReadTools=completed, remainingReads=remaining, alternateTargetReads=alternates)
                context = _recovery_observations(context, observed)
                session.read_recovery_tools = frozenset(remaining + alternates)
                return context
            # Recovery that can propose an effect still needs the complete lookup history.
            context["observedReads"] = observed
            if len(canonical(context)) > 16384:
                return None
            return copy.deepcopy(context)

    @staticmethod
    def _public_browser_snapshot(call):
        try:
            page = parse_wire(call.result["content"])
        except BridgeError:
            return None
        if (type(page) is not dict or page.get("loginRequired") is not False or page.get("blocked")
                or page.get("externalHandoffBlocked") or page.get("pcHandoffUrl") or page.get("error")
                or type(page.get("snapshotId")) is not str or not page["snapshotId"].strip()):
            return None
        return page

    def _completed_pc_browser_reads(self, session):
        plan = session.plan
        required = set(plan["requiredTools"]) if plan else set()
        if (session.profile != "phone-only" or not session.require_plan or not plan or plan["state"] != "ACCEPTED"
                or PC_BROWSER_OPEN not in required or not required & {PC_BROWSER_READ, PC_BROWSER_ACTION}
                or not required <= PC_BROWSER_TOOLS | PUBLIC_WEB_READS
                or session.active is not None or session.finalize_reads_only):
            return None
        observed, current_url, waiting_for_read = [], None, False
        current_snapshot = None
        verified_tools = set()
        for call in session.calls.values():
            if (call.tool not in required or call.state != "COMPLETED" or call.source != "PHONE_EXECUTOR" or not call.result):
                return None
            result = call.result
            public_read = call.tool in PUBLIC_WEB_READS
            if public_read and not result["success"] and result["verification"] == "FAILED" and result["effectNotApplied"]:
                continue  # A different lookup may already have supplied a verified receipt for this tool.
            if not result["success"] or result["verification"] != "VERIFIED" or result["effectNotApplied"]:
                return None
            verified_tools.add(call.tool)
            if public_read:
                observed.append({"tool": call.tool, "arguments": call.arguments, "result": result["content"]})
                continue
            page = self._public_browser_snapshot(call)
            url = page.get("url") if page is not None else None
            if not isinstance(url, str) or not url.startswith(("https://", "http://")):
                return None
            if call.tool == PC_BROWSER_OPEN:
                if waiting_for_read:
                    return None
                current_url, waiting_for_read = url, True
            else:
                if call.tool == PC_BROWSER_ACTION:
                    if (not current_snapshot or call.arguments.get("snapshotId") != current_snapshot
                            or call.arguments.get("action") != "click" or "approvalId" in call.arguments
                            or page.get("publicNavigationReadback") is not True or page["snapshotId"] == current_snapshot
                            or url == current_url or not isinstance(page.get("text"), str) or not page["text"].strip()):
                        return None
                    current_url = url
                elif url != current_url:
                    return None
                waiting_for_read = False
                observed.append({"tool": call.tool, "arguments": {}, "result": result["content"]})
            current_snapshot = page["snapshotId"]
        missing = required - verified_tools
        # Android completion accepts this destination observation in place of a separate read
        # for a public web plan. The original plan and the phone's actual receipts remain intact.
        link_replaces_read = (missing == {PC_BROWSER_READ} and PC_BROWSER_ACTION in verified_tools
                              and required <= PC_BROWSER_TOOLS | {"search_web", "read_webpage"})
        if waiting_for_read or current_url is None or (missing and not link_replaces_read):
            return None
        context = _recovery_observations({"planAccepted": True, "acceptedTools": [],
                                          "browserObservationComplete": True, "failedReads": []}, observed)
        if not (context["observedReads"] or context.get("observedExcerpt")):
            return None
        session.finalize_reads_only = True
        return context

    def _pc_browser_readback_gap(self, session):
        """Only the already authorized current page read can fill this completion gap."""
        plan = session.plan
        if (session.profile != "phone-only" or not session.require_plan or not plan
                or plan["state"] != "ACCEPTED" or session.active is not None
                or session.browser_recovery_tools is not None or session.finalize_reads_only
                or len(session.calls) >= session.max_calls or session.rejected_calls >= MAX_REJECTED_CALLS):
            return None
        required = set(plan["requiredTools"])
        if not {PC_BROWSER_OPEN, PC_BROWSER_READ} <= required or not required <= PC_BROWSER_TOOLS | PUBLIC_WEB_READS:
            return None
        calls = list(session.calls.values())
        verified_calls = []
        for call in calls:
            if (call.tool not in required or call.state != "COMPLETED"
                    or call.source != "PHONE_EXECUTOR" or not call.result):
                return None
            result = call.result
            if result["success"] and result["verification"] == "VERIFIED" and not result["effectNotApplied"]:
                verified_calls.append(call)
            elif not (call.tool in PUBLIC_WEB_READS and not result["success"]
                      and result["verification"] == "FAILED" and result["effectNotApplied"]):
                return None
        if {call.tool for call in verified_calls} - {PC_BROWSER_READ} != required - {PC_BROWSER_READ}:
            return None
        browser_calls = [call for call in verified_calls if call.tool in PC_BROWSER_TOOLS]
        last_step = PC_BROWSER_ACTION if PC_BROWSER_ACTION in required else PC_BROWSER_OPEN
        if browser_calls[-1].tool != last_step:
            return None
        pages = [self._public_browser_snapshot(call) for call in browser_calls if call.tool == last_step]
        if any(page is None for page in pages):
            return None
        if last_step == PC_BROWSER_ACTION and (any(not page.get("performed") for page in pages)
                or all(page.get("publicNavigationReadback") is True for page in pages)):
            return None
        context = {"planAccepted": True, "acceptedTools": [PC_BROWSER_READ], "finishBrowserReadback": True,
                   "remainingReads": [PC_BROWSER_READ], "failedReads": [], "observedReads": []}
        for call in reversed(verified_calls):
            arguments = call.arguments if call.tool in PUBLIC_WEB_READS else {}
            entry = {"tool": call.tool, "arguments": arguments, "result": call.result["content"]}
            context["observedReads"].insert(0, entry)
            if len(canonical(context)) > 16384:
                context["observedReads"].pop(0)
        session.browser_followup_from = len(calls)
        session.browser_recovery_tools = frozenset({PC_BROWSER_READ})
        return context

    def _browser_followup(self, session):
        """Look again after a settled browser task, without replaying its actions."""
        plan = session.plan
        if (session.profile != "phone-only" or not session.require_plan or not plan or
                plan["state"] != "ACCEPTED" or BROWSER_READ not in plan["requiredTools"] or
                session.active is not None or session.browser_recovery_tools is not None or
                len(session.calls) >= session.max_calls or session.rejected_calls >= MAX_REJECTED_CALLS):
            return None
        last_browser = None
        for call in session.calls.values():
            if call.state != "COMPLETED" or call.source != "PHONE_EXECUTOR" or not call.result:
                return None
            result = call.result
            if result["success"] and result["verification"] == "VERIFIED" and not result["effectNotApplied"]:
                if call.tool in {BROWSER_OPEN, BROWSER_READ, BROWSER_ACTION}:
                    last_browser = call
            elif not (not result["success"] and result["verification"] == "FAILED" and result["effectNotApplied"]):
                return None
            elif call.tool in {BROWSER_OPEN, BROWSER_READ, BROWSER_ACTION}:
                # An authentication handoff belongs to the phone owner and ends this provider pass.
                if "PHONE_BROWSER_AUTH_REQUIRED" in result["content"]:
                    return None
        if last_browser is None:
            return None
        remaining = session.max_calls - len(session.calls)
        allowed = [BROWSER_READ]
        if BROWSER_ACTION in plan["requiredTools"] and remaining >= BROWSER_FOLLOWUP_CALLS:
            allowed.append(BROWSER_ACTION)
        context = {"planAccepted": True, "acceptedTools": allowed, "browserFollowup": True,
                   "failedReads": [], "observedReads": []}
        entry = {"tool": last_browser.tool, "arguments": {}, "result": last_browser.result["content"]}
        if len(canonical(entry)) <= 15500:
            context["observedReads"].append(entry)
        session.browser_followup_from = len(session.calls)
        session.browser_recovery_tools = frozenset(allowed)
        return context

    @staticmethod
    def _check_browser_followup(session, tool, arguments):
        start = session.browser_followup_from
        if start is None:
            return
        recent = list(session.calls.values())[start:]
        if tool == PC_BROWSER_READ:
            _require(not recent and not arguments, "BROWSER_RECOVERY_READ_ONLY", 403)
            return
        _require(len(recent) < BROWSER_FOLLOWUP_CALLS, "BROWSER_RECOVERY_READ_ONLY", 403)
        if tool == BROWSER_READ:
            return
        _require(tool == BROWSER_ACTION and arguments.get("action") == "scroll" and
                 not any(call.tool == BROWSER_ACTION for call in recent) and len(recent) == 1,
                 "BROWSER_RECOVERY_READ_ONLY", 403)
        previous = recent[0]
        result = previous.result
        _require(previous.tool == BROWSER_READ and result and result["success"] and
                 result["verification"] == "VERIFIED" and not result["effectNotApplied"],
                 "BROWSER_RECOVERY_READ_ONLY", 403)
        try:
            snapshot = parse_wire(result["content"]).get("snapshotId")
        except BridgeError:
            snapshot = None
        _require(bool(snapshot) and snapshot == arguments.get("snapshotId"), "BROWSER_RECOVERY_READ_ONLY", 403)

    def task_evidence(self, owner, session_id, capability):
        """Phone-authenticated metadata/PC evidence only, not AgentReport completion.

        Phone results are deliberately not exported as Android effects. Root must
        join the actual Android callback ledger/TaskHarness/readback independently.
        Call before close drops private PC result bodies; no digest-only repair.
        """
        with self._lock:
            s, _ = self._session(owner, session_id)
            _require(self._role(s, capability) == "phone", "CAPABILITY_ROLE", 403)
            accepted = s.plan if s.require_plan and s.plan and s.plan["state"] == "ACCEPTED" else None
            required = copy.deepcopy(accepted["requiredTools"]) if accepted else []
            pc_calls, phone_calls, verified_pc, unresolved, prepared = [], [], set(), [], []
            for c in s.calls.values():
                metadata = {"callId": c.call_id, "sequence": c.sequence, "tool": c.tool, "state": c.state}
                if c.state in ("QUEUED", "CLAIMED", "RUNNING", "UNKNOWN_EFFECT"):
                    unresolved.append(copy.deepcopy(metadata))
                if c.result is not None and c.result["verification"] == "PREPARED":
                    prepared.append(copy.deepcopy(metadata))
                if c.tool.startswith("pc_"):
                    complete = self._complete_pc_observation(c)
                    row = metadata | {"evidenceSource": "BROKER_PC", "verifiedComplete": complete}
                    if c.result is not None:
                        row |= {"arguments": copy.deepcopy(c.arguments), "result": copy.deepcopy(c.result), "resultDigest": c.result_hash}
                    pc_calls.append(row)
                    if complete:
                        verified_pc.add(c.tool)
                else:
                    phone_calls.append(metadata)  # No server phone content/verification is promoted.
            value = {"sessionId": s.session_id, "parentRunId": s.owner, "revision": s.revision, "state": s.state,
                     "projectBinding": s.project, "authorityRevision": s.authority, "requestDigest": s.request_digest,
                     "acceptedPlan": copy.deepcopy(accepted), "requiredTools": required,
                     "verifiedPcTools": sorted(verified_pc), "pcCalls": pc_calls, "phoneCalls": phone_calls,
                     "phoneToolsRequiringLocalEvidence": [name for name in required if not name.startswith("pc_")],
                     "unresolvedCalls": unresolved, "preparedCalls": prepared,
                     "phoneEvidenceImported": False, "restartPolicy": RESTART_POLICY}
            _bounded_json(value, MAX_WIRE_BYTES)  # Never silently clip evidence and call it complete.
            return value

    def dispatch_authenticated(self, method, path, owner, request=None, capability=None, *, max_calls=MAX_CALLS,
                               registration_receipt=None):
        """Only call AFTER existing paired-token HTTPS Handler authentication.

        Returns (HTTP status, JSON object), with no variable exception details.
        Duplicate-key raw bodies must be rejected by Handler.body/parse_wire.
        """
        try:
            _uuid(owner)
            _require(type(path) is str and "?" not in path and "%" not in path, "ROUTE")
            if registration_receipt is not None:
                _require(path == "/v1/agent/sessions" and capability is None,
                         "REGISTRATION_RECEIPT_SCOPE", 403)
            if path == "/v1/agent/sessions" and method == "GET" and registration_receipt is not None:
                with self._lock:
                    return 200, self._registration_receipt(owner, registration_receipt)
            if method == "POST" and path == "/v1/agent/sessions":
                _bounded_json(request, MAX_WIRE_BYTES)
                with self._lock:
                    return 201, self._create(owner, request, max_calls, registration_receipt)
            match = re.fullmatch(r"/v1/agent/sessions/([0-9a-f-]{36})(?:/(call|claim|result|cancel|close|plan|plan-ack)|/calls/([0-9a-f-]{36}))?", path)
            _require(match is not None, "ROUTE", 404)
            sid, operation, call_id = match.groups()
            if method == "POST":
                _bounded_json(request, MAX_WIRE_BYTES)
            with self._lock:
                s, now = self._session(owner, sid)
                role = self._role(s, capability)
                if method == "GET" and operation is None and call_id is None:
                    if role == "phone" and s.state == "ACTIVE":
                        s.phone_seen, s.confirmed = now, True
                    elif role == "agent":
                        self._active(s)
                        return 200, self._snapshot(s) | {"maxToolCalls": s.max_calls}
                    return 200, self._snapshot(s)
                if method == "GET" and call_id:
                    _require(role == "agent", "CAPABILITY_ROLE", 403)
                    self._active(s)
                    _uuid(call_id)
                    _require(call_id in s.calls, "CALL_MISSING", 404)
                    return 200, self._call_view(s.calls[call_id])
                _require(method == "POST" and operation is not None, "METHOD", 405)
                if operation == "plan":
                    _require(role == "agent", "CAPABILITY_ROLE", 403)
                    return 200, self._propose_plan(s, request) | {"maxToolCalls": s.max_calls}
                if operation == "call":
                    _require(role == "agent", "CAPABILITY_ROLE", 403)
                    self._active(s)
                    _shape(request, ("callId", "tool", "arguments"))
                    cid = _uuid(request["callId"])
                    tool, arguments = request["tool"], request["arguments"]
                    _require(cid in s.calls or s.rejected_calls < MAX_REJECTED_CALLS, "REJECTED_CALL_LIMIT", 429)
                    try:
                        _require(type(tool) is str, "TOOL_NOT_OFFERED", 403)
                        _require(tool not in PRIVATE_PHONE_TOOLS, "PRIVATE_IMAGE_WORKROOM", 403)
                        if s.require_plan:
                            _require(s.plan is not None and s.plan["state"] == "ACCEPTED", "PLAN_NOT_ACCEPTED", 409)
                            _require(tool in s.plan["requiredTools"], "PLAN_TOOL_NOT_SELECTED", 403)
                        _require(type(arguments) is dict, "ARGUMENT_OBJECT")
                        payload = hashlib.sha256(_bounded_json({"tool": tool, "arguments": arguments}, MAX_ARGUMENT_BYTES)).hexdigest()
                        if cid in s.calls:
                            c = s.calls[cid]
                            _require(hmac.compare_digest(c.payload_digest, payload), "CALL_PAYLOAD_CONFLICT", 409)
                            return 200, self._call_view(c)  # Never dispatch the same call twice.
                        _require(not s.finalize_reads_only, "RECOVERY_FINAL_ANSWER_ONLY", 403)
                        if s.browser_recovery_tools is not None:
                            _require(tool in s.browser_recovery_tools, "BROWSER_RECOVERY_READ_ONLY", 403)
                            self._check_browser_followup(s, tool, arguments)
                        if s.recall_recovery_tools is not None:
                            _require(tool in s.recall_recovery_tools, "RECALL_RECOVERY_READ_ONLY", 403)
                        _require(tool in s.tools, "TOOL_NOT_OFFERED", 403)
                        _require(not tool.startswith("pc_") or s.profile in self._profiles,
                                 "WORKSPACE_PROFILE", 403)
                        _require(s.active is None, "CALL_ALREADY_ACTIVE", 409)
                        _validate(arguments, s.tools[tool]["inputSchema"])
                        if s.read_recovery_tools is not None:
                            calculation = _recovery_calculation_key(arguments) if tool == "calculate" else None
                            if any(c.tool == tool and c.state == "COMPLETED"
                                   and c.source == "PHONE_EXECUTOR" and c.result and c.result["success"]
                                   and c.result["verification"] == "VERIFIED" and not c.result["effectNotApplied"]
                                   and (c.payload_digest == payload or
                                        (calculation is not None and _recovery_calculation_key(c.arguments) == calculation))
                                   for c in s.calls.values()):
                                # This authorized read already has a receipt. Only invalid calls consume the rejection budget.
                                return 200, {"callId": cid, "state": "SKIPPED", "reason": "RECOVERY_READ_REPEAT"}
                            _require(tool in s.read_recovery_tools, "PLAN_TOOL_NOT_SELECTED", 403)
                    except BridgeError as rejected:
                        if rejected.code in _COUNTED_REJECTIONS or rejected.code.startswith("ARGUMENT_"):
                            s.rejected_calls += 1  # Separate counter; never bumps revision or calls.
                        raise
                    if tool in PUBLIC_WEB_READS:
                        previous = [c for c in s.calls.values() if c.payload_digest == payload
                                    and c.state == "COMPLETED" and c.source == "PHONE_EXECUTOR"]
                        if len(previous) >= 2 or any(c.result and c.result["success"]
                                                     and c.result["verification"] == "VERIFIED" for c in previous):
                            return 200, {"callId": cid, "state": "SKIPPED", "reason": "PUBLIC_READ_REPEAT"}
                    _require(len(s.calls) < s.max_calls, "CALL_BUDGET", 429)
                    c = _Call(cid, len(s.calls) + 1, tool, copy.deepcopy(arguments), payload)
                    s.calls[cid], s.active = c, cid
                    s.revision += 1
                    if not tool.startswith("pc_"):
                        return 202, self._call_view(c)
                    c.state, c.source = "RUNNING", "PC_WORKSPACE"
                    profile = s.profile
                else:
                    _require(role == "phone", "CAPABILITY_ROLE", 403)
                    return self._phone(s, operation, request)
            # Only the fixed two read-only PC tools execute outside the session lock.
            try:
                if self._pc_executor:
                    result = self._pc_executor(profile, tool, copy.deepcopy(arguments))
                else:
                    result = self._profiles[profile].execute(tool, arguments)
                digest = result_digest(result)
            except Exception:
                result = {"success": False, "content": "PC_WORKSPACE_READ_FAILED", "verification": "FAILED", "effectNotApplied": True}
                digest = result_digest(result)
            with self._lock:
                s, _ = self._session(owner, sid)
                c = s.calls[cid]
                if s.state != "ACTIVE":
                    c.state, s.active = "CANCELLED", None
                    if s.state == "CANCELLING":
                        s.state = "REVOKED"
                else:
                    c.state, c.result, c.result_hash, s.active = "COMPLETED", copy.deepcopy(result), digest, None
                s.revision += 1
                return 200, self._call_view(c)
        except BridgeError as error:
            if error.detail is not None:
                return error.status, {"error": error.code, "detail": error.detail}
            return error.status, {"error": error.code}

    def _phone(self, s, operation, body):
        if operation == "plan-ack":
            self._active(s)
            _require(s.require_plan and s.plan is not None, "PLAN_MISSING", 409)
            _shape(body, ("planDigest", "accepted"))
            _require(type(body["accepted"]) is bool, "PLAN_ACK_FIELDS")
            _sha(body["planDigest"])
            _require(hmac.compare_digest(s.plan["planDigest"], body["planDigest"]), "PLAN_DIGEST_CONFLICT", 409)
            target = "ACCEPTED" if body["accepted"] else "REJECTED"
            if s.plan["state"] != "AWAITING_HOST":
                _require(s.plan["state"] == target, "PLAN_ACK_CONFLICT", 409)
                return 200, self._snapshot(s)
            s.plan["state"] = target
            s.revision += 1
            return 200, self._snapshot(s)
        if operation == "claim":
            self._active(s)
            _shape(body, ("callId", "sequence", "revision"))
            cid = _uuid(body["callId"])
            _require(cid in s.calls and cid == s.active, "CLAIM_NOT_CURRENT", 409)
            c = s.calls[cid]
            _require(body["sequence"] == c.sequence and type(body["sequence"]) is int, "CALL_SEQUENCE", 409)
            _require(type(body["revision"]) is int, "REVISION_CONFLICT", 409)
            if c.state == "CLAIMED":
                _require(body["revision"] == c.claim_revision - 1, "REVISION_CONFLICT", 409)
                return 200, self._snapshot(s)  # Receipt replay, never permission to execute again.
            _require(c.state == "QUEUED", "CALL_NOT_QUEUED", 409)
            _require(type(body["revision"]) is int and body["revision"] == s.revision, "REVISION_CONFLICT", 409)
            s.revision += 1
            c.state, c.claim_revision = "CLAIMED", s.revision
            return 200, self._snapshot(s)
        if operation == "result":
            _shape(body, ("callId", "sequence", "revision", "result"))
            cid = _uuid(body["callId"])
            _require(cid in s.calls, "CALL_MISSING", 404)
            c = s.calls[cid]
            _require(type(body["sequence"]) is int and body["sequence"] == c.sequence
                     and type(body["revision"]) is int and body["revision"] == c.claim_revision, "RESULT_CLAIM_BINDING", 409)
            digest = result_digest(body["result"])
            if c.result_hash is not None:
                _require(hmac.compare_digest(c.result_hash, digest), "RESULT_PAYLOAD_CONFLICT", 409)
                value = self._snapshot(s)
                value["resultAck"] = {"callId": cid, "sequence": c.sequence, "resultDigest": digest}
                return 200, value
            _require(s.active == cid and c.state in ("CLAIMED", "UNKNOWN_EFFECT"), "RESULT_NOT_CLAIMED", 409)
            c.result, c.result_hash, c.source = copy.deepcopy(body["result"]), digest, "PHONE_EXECUTOR"
            known = (c.result["verification"] in ("VERIFIED", "PREPARED") or c.result["effectNotApplied"] or
                     c.tool in FAILED_READS_HAVE_NO_EFFECT and c.result['verification']=='FAILED' and not c.result['success'])
            c.state = "COMPLETED" if known else "UNKNOWN_EFFECT"
            if known:
                s.active = None
                if s.state == "CANCELLING":
                    s.state = "REVOKED"
            s.last_ack = {"callId": cid, "sequence": c.sequence, "resultDigest": digest}
            s.revision += 1
            return 200, self._snapshot(s)
        _shape(body, ("revision",))
        revision = _integer(body["revision"], 1, s.revision)
        if operation == "cancel":
            self._revoke(s, "REVOKED")
            return 200, self._snapshot(s)
        _require(operation == "close", "ROUTE", 404)
        _require(revision == s.revision, "REVISION_CONFLICT", 409)
        _require(s.active is None, "UNRESOLVED_CALL", 409)
        s.state, s.revision = "CLOSED", s.revision + 1
        for c in s.calls.values():
            c.arguments, c.result = {}, None  # Drop private bodies, not a fake persistent completion.
        return 200, self._snapshot(s)


class WorkspaceExecutor:
    """Bounded read-only host-configured workspace. No shell, ADB, URL or file writes.

    POSIX walks with directory handles/O_NOFOLLOW. Windows opens and retains every
    component with OPEN_REPARSE_POINT and share-read only, rejects reparse handles,
    and enumerates through the verified directory handle, not a raced path string.
    """
    def __init__(self, root, *, private_roots=()):
        self._root = Path(os.path.abspath(os.fspath(root)))
        _require(self._root.is_absolute(), "WORKSPACE_ROOT")
        # Host-only exclusions: reject both a private subtree and a broad workspace
        # containing it, before any enumeration or file content can be returned.
        candidate = self._root.resolve(strict=True)
        _require(not any(part.lower()=='.local' for part in candidate.parts) and not (candidate / '.local').exists(),
                 "WORKSPACE_PRIVATE_RUNTIME", 403)
        for private in private_roots:
            protected = Path(private).resolve(strict=False)
            _require(candidate != protected and candidate not in protected.parents and protected not in candidate.parents,
                     "WORKSPACE_PRIVATE_RUNTIME", 403)
        info = self._root.lstat()
        _require(stat.S_ISDIR(info.st_mode) and not self._linked(info), "WORKSPACE_ROOT")
        _require(self._root.resolve(strict=True) == self._root, "WORKSPACE_ROOT_REPARSE")
        if os.name == "nt":
            fd = self._win_open(self._root)
        else:
            _require(hasattr(os, "O_NOFOLLOW"), "WORKSPACE_PLATFORM")
            fd = os.open(self._root, os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY)
        try:
            # Use the same handle-stat API on every operation. Path and handle
            # stat can expose different-width file IDs on Windows/Python versions.
            opened = os.fstat(fd)
            _require(stat.S_ISDIR(opened.st_mode) and opened.st_ino != 0, "WORKSPACE_IDENTITY_UNAVAILABLE")
            self._identity = (opened.st_dev, opened.st_ino)
        finally:
            os.close(fd)

    def __repr__(self):
        return "WorkspaceExecutor(private configured root)"

    @staticmethod
    def _linked(info):
        return stat.S_ISLNK(info.st_mode) or bool(getattr(info, "st_file_attributes", 0) & 0x400)

    @staticmethod
    def _parts(path):
        _text(path, 512, True)
        _require(not any(ch in path for ch in ("\\", ":", "\x00")) and not path.startswith("/"), "WORKSPACE_PATH")
        parts = path.split("/") if path else []
        _require(len(parts) <= 16, "WORKSPACE_PATH")
        for item in parts:
            _require(item.lower() != '.local', "WORKSPACE_PRIVATE_RUNTIME", 403)
            _require(item not in ("", ".", "..") and item[-1:] not in (" ", ".")
                     and not any(ord(c) < 32 for c in item), "WORKSPACE_PATH")
            name = item.split(".")[0].upper()
            _require(name not in {"CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"} and re.fullmatch(r"(?:COM|LPT)[0-9]", name) is None, "WORKSPACE_PATH")
        return parts

    @staticmethod
    def _win_open(path):
        import ctypes
        from ctypes import wintypes
        import msvcrt
        api = ctypes.WinDLL("kernel32", use_last_error=True)
        api.CreateFileW.argtypes = (wintypes.LPCWSTR, wintypes.DWORD, wintypes.DWORD, wintypes.LPVOID,
                                    wintypes.DWORD, wintypes.DWORD, wintypes.HANDLE)
        api.CreateFileW.restype = wintypes.HANDLE
        api.CloseHandle.argtypes = (wintypes.HANDLE,)
        api.GetFileInformationByHandleEx.argtypes = (wintypes.HANDLE, ctypes.c_int, wintypes.LPVOID, wintypes.DWORD)
        handle = api.CreateFileW(str(path), 0x80000000, 1, None, 3, 0x00200000 | 0x02000000, None)
        _require(handle != ctypes.c_void_p(-1).value, "WORKSPACE_OPEN")
        try:
            attrs = ctypes.create_string_buffer(8)
            _require(api.GetFileInformationByHandleEx(handle, 9, attrs, 8), "WORKSPACE_ATTRIBUTES")
            _require(not (struct.unpack_from("<I", attrs.raw)[0] & 0x400), "WORKSPACE_REPARSE")
            fd = msvcrt.open_osfhandle(handle, os.O_RDONLY | os.O_BINARY)
            handle = None  # fd owns the native handle now.
            return fd
        finally:
            if handle is not None:
                api.CloseHandle(handle)

    @contextmanager
    def _open(self, parts, directory=False):
        handles = []
        try:
            if os.name == "nt":
                handles.append(self._win_open(self._root))
            else:
                _require(hasattr(os, "O_NOFOLLOW") and os.open in os.supports_dir_fd, "WORKSPACE_PLATFORM")
                handles.append(os.open(self._root, os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY))
            root_info = os.fstat(handles[0])
            _require((root_info.st_dev, root_info.st_ino) == self._identity, "WORKSPACE_CHANGED")
            for index, item in enumerate(parts):
                is_dir = index < len(parts) - 1 or directory
                if os.name == "nt":
                    fd = self._win_open(self._root.joinpath(*parts[:index + 1]))
                else:
                    flags = os.O_RDONLY | os.O_NOFOLLOW | getattr(os, "O_NONBLOCK", 0)
                    if is_dir:
                        flags |= os.O_DIRECTORY
                    fd = os.open(item, flags, dir_fd=handles[-1])
                handles.append(fd)
                info = os.fstat(fd)
                _require(not self._linked(info) and info.st_dev == root_info.st_dev, "WORKSPACE_REPARSE")
                _require(stat.S_ISDIR(info.st_mode) if is_dir else stat.S_ISREG(info.st_mode), "WORKSPACE_FILE_TYPE")
            yield handles[-1]
        finally:
            for fd in reversed(handles):
                os.close(fd)

    @staticmethod
    def _win_entries(fd):
        import ctypes
        from ctypes import wintypes
        import msvcrt
        api = ctypes.WinDLL("kernel32", use_last_error=True)
        api.GetFileInformationByHandleEx.argtypes = (wintypes.HANDLE, ctypes.c_int, wintypes.LPVOID, wintypes.DWORD)
        handle = msvcrt.get_osfhandle(fd)
        first = True
        while True:
            data = ctypes.create_string_buffer(65536)
            if not api.GetFileInformationByHandleEx(handle, 11 if first else 10, data, len(data)):
                if ctypes.get_last_error() == 18:  # ERROR_NO_MORE_FILES
                    return
                raise BridgeError("WORKSPACE_ENUMERATION")
            first = False
            at = 0
            while True:
                _require(at + 104 <= len(data), "WORKSPACE_ENUMERATION")
                next_offset = struct.unpack_from("<I", data.raw, at)[0]
                attrs, length = struct.unpack_from("<II", data.raw, at + 56)
                size = struct.unpack_from("<q", data.raw, at + 40)[0]
                _require(length % 2 == 0 and at + 104 + length <= len(data), "WORKSPACE_ENUMERATION")
                name = data.raw[at + 104:at + 104 + length].decode("utf-16-le", "strict")
                if name not in (".", ".."):
                    yield name, bool(attrs & 0x10), bool(attrs & 0x400), max(0, size)
                if next_offset == 0:
                    break
                _require(next_offset >= 104 and next_offset % 8 == 0, "WORKSPACE_ENUMERATION")
                at += next_offset

    def execute(self, tool, arguments):
        _require(tool in {x["name"] for x in PC_TOOLS}, "PC_TOOL")
        _validate(arguments, next(x["inputSchema"] for x in PC_TOOLS if x["name"] == tool))
        parts = self._parts(arguments.get("path", ""))
        if tool == "pc_read_file":
            _require(bool(parts), "WORKSPACE_FILE_REQUIRED")
            maximum = arguments.get("maxBytes", 32768)
            with self._open(parts) as fd:
                before = os.fstat(fd)
                _require(before.st_nlink == 1 and before.st_size <= maximum, "WORKSPACE_READ_BOUND")
                data = os.read(fd, maximum + 1)
                after = os.fstat(fd)
                _require(len(data) == before.st_size and len(data) <= maximum and
                         (before.st_ino, before.st_size, before.st_mtime_ns) ==
                         (after.st_ino, after.st_size, after.st_mtime_ns), "WORKSPACE_CHANGED")
                text = data.decode("utf-8", "strict")
                value = {"path": "/".join(parts), "text": text, "bytes": len(data),
                         "sha256": hashlib.sha256(data).hexdigest(), "complete": True, "partial": False,
                         "readOnly": True, "filesChanged": False}
        else:
            limit, entries = arguments.get("limit", 50), []
            private_omitted = False
            with self._open(parts, directory=True) as fd:
                if os.name == "nt":
                    iterator = self._win_entries(fd)
                    for name, folder, linked, size in iterator:
                        if name.lower()=='.local':
                            private_omitted = True
                            continue
                        entries.append({"name": name, "directory": folder, "readable": not linked, "reparse": linked, "bytes": None if folder else size})
                        if len(entries) > limit:
                            break
                else:
                    with os.scandir(fd) as iterator:
                        for entry in iterator:
                            if entry.name.lower()=='.local':
                                private_omitted = True
                                continue
                            info = entry.stat(follow_symlinks=False)
                            linked, folder = self._linked(info), stat.S_ISDIR(info.st_mode)
                            entries.append({"name": entry.name, "directory": folder, "readable": not linked, "reparse": linked, "bytes": None if folder else info.st_size})
                            if len(entries) > limit:
                                break
            value = {"path": "/".join(parts), "entries": entries[:limit], "partial": len(entries) > limit or private_omitted,
                     "enumerationComplete": len(entries) <= limit and not private_omitted, "readOnly": True, "filesChanged": False,
                     "recursive": False}
        return {"success": True, "content": canonical(value).decode("utf-8"), "verification": "VERIFIED", "effectNotApplied": False}
