
"""Work Queue lifecycle adapter for documented local Codex hooks."""
import hashlib
import json
import os
from pathlib import Path
import re
import sqlite3
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile

MARKER = re.compile(r"WQ-GOAL=([0-9a-fA-F-]{36})")
REQUEST_ID = re.compile(r"[a-zA-Z0-9_-]{1,130}")
MAX_HOOK = 1_048_576
REPORT_FIELDS = ("request", "work", "result", "evidence", "remaining")
REP_PHASES = {"PROGRESS", "VERIFY", "RESULT", "RECOVERING", "FAILED", "QUESTION", "APPROVAL", "RESUMED"}
BASE = "/api/workflow/work-queue/codex"


class Rejected(Exception):
    pass


def read_goal(value):
    match = MARKER.fullmatch(value.strip())
    if not match:
        raise Rejected("INVALID_HANDOFF_MARKER")
    try:
        return str(uuid.UUID(match[1]))
    except ValueError as error:
        raise Rejected("INVALID_HANDOFF_MARKER") from error


def handoff(prompt):
    lines = prompt.splitlines()
    markers = [(n, line) for n, line in enumerate(lines) if line.startswith("WQ-GOAL")]
    archives = [line for line in lines[:4] if line.startswith("WQ-ZIP")]
    if len(markers) > 1 or (markers and markers[0][0] != 0) or len(archives) > 1:
        raise Rejected("INVALID_HANDOFF_MARKER")
    from_prompt = read_goal(markers[0][1]) if markers else None
    from_archive = None
    if archives:
        if not archives[0].startswith("WQ-ZIP="):
            raise Rejected("INVALID_HANDOFF_ARCHIVE")
        path = Path(archives[0][len("WQ-ZIP="):].strip().strip('"'))
        try:
            if not path.is_absolute() or path.suffix.lower() != ".zip" or not path.is_file() or path.stat().st_size > 100_000_000:
                raise Rejected("INVALID_HANDOFF_ARCHIVE")
            with zipfile.ZipFile(path) as archive:
                entries = [entry for entry in archive.infolist() if entry.filename == "WQ-GOAL.txt"]
                if len(entries) != 1 or entries[0].file_size > 96:
                    raise Rejected("INVALID_HANDOFF_ARCHIVE")
                from_archive = read_goal(archive.read(entries[0]).decode("utf-8-sig"))
        except (OSError, UnicodeError, zipfile.BadZipFile, RuntimeError) as error:
            raise Rejected("INVALID_HANDOFF_ARCHIVE") from error
    if from_prompt and from_archive and from_prompt != from_archive:
        raise Rejected("HANDOFF_CONFLICT")
    return from_prompt or from_archive


def stable(key):
    return str(uuid.uuid5(uuid.NAMESPACE_URL, "orbit-work-queue-v1/" + key))


def safe_text(value, limit=1000):
    if not isinstance(value, str) or len(value) > limit:
        return None
    if re.search(r"(?i)bearer\s+|(?:api[_ -]?key|password|token)\s*[:=]|sk-[\w-]{15,}|(?:-----BEGIN .*PRIVATE KEY)", value):
        raise Rejected("SENSITIVE_REPORT_CONTENT")
    return value.strip() or None


def report(message):
    if not isinstance(message, str):
        return None
    lines = [line for line in message.splitlines() if line.startswith("WQ-REPORT ")]
    if len(lines) != 1 or len(lines[0]) > 5500:
        return None
    try:
        value = json.loads(lines[0].removeprefix("WQ-REPORT "))
    except ValueError:
        return None
    if not isinstance(value, dict) or value.get("phase") not in REP_PHASES:
        return None
    summary = safe_text(value.get("fact"))
    if not summary:
        return None
    result = {"phase": value["phase"], "fact": summary}
    fields = {key: safe_text(value.get(key)) for key in REPORT_FIELDS if key in value}
    if any(fields.values()):
        result["report"] = {key: text for key, text in fields.items() if text}
    return result


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Pos:
    def __init__(self):
        self.origin = os.environ.get("WQ_POS_URL", "")
        self.token = os.environ.get("WQ_CODEX_TOKEN", "")
        parsed = urllib.parse.urlsplit(self.origin)
        loopback = (os.environ.get("WQ_ALLOW_LOOPBACK") == "true"
                    and parsed.scheme == "http" and parsed.hostname == "127.0.0.1")
        if (not parsed.hostname or parsed.path or parsed.query or parsed.fragment or parsed.username
                or parsed.password or (parsed.scheme != "https" and not loopback) or len(self.token) < 32):
            raise Rejected("CODEX_QUEUE_CONFIGURATION_REQUIRED")
        self.client = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def call(self, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(self.origin + BASE + path, data=data,
                                         headers={"X-Work-Queue-Codex": self.token,
                                                  "Content-Type": "application/json"})
        with self.client.open(request, timeout=2.5) as response:
            return json.loads(response.read(65536))

    def deliver(self, body):
        try:
            return self.call("/events", body)
        except urllib.error.HTTPError as error:
            if 400 <= error.code < 500 and error.code not in (408, 429):
                raise Rejected(f"POS_HTTP_{error.code}") from error
            raise


def connect(origin):
    base = Path(os.environ.get("WQ_CODEX_STATE_DIR") or
                Path(os.environ.get("LOCALAPPDATA") or Path.home() / ".local" / "state") / "orbit-work-queue")
    base.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = base / (hashlib.sha256(origin.encode()).hexdigest()[:24] + ".sqlite")
    db = sqlite3.connect(path, timeout=3)
    db.row_factory = sqlite3.Row
    db.executescript("""
        CREATE TABLE IF NOT EXISTS session (
          id TEXT PRIMARY KEY, goal TEXT, intervention TEXT, quarantined INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS pending (
          id TEXT PRIMARY KEY, session TEXT NOT NULL REFERENCES session(id), body TEXT NOT NULL
        );
    """)
    return db


def queue(db, session, key, payload):
    body = dict(payload, requestId=stable(session + "/" + key), sourceKey=session)
    if re.fullmatch(r"[0-9a-fA-F-]{36}", session):
        body["sourceUrl"] = "codex://threads/" + session
    db.execute("INSERT OR IGNORE INTO pending VALUES (?,?,?)",
               (body["requestId"], session, json.dumps(body, ensure_ascii=False)))


def flush(db, pos, session):
    # Keep follow-up reports behind the original registration, including after an interrupted POST.
    rows = db.execute("SELECT * FROM pending WHERE session=? ORDER BY rowid LIMIT 8", (session,)).fetchall()
    for row in rows:
        body = json.loads(row["body"])
        if body["phase"] not in ("START", "LINK") and not body.get("goalId"):
            body["goalId"] = db.execute("SELECT goal FROM session WHERE id=?", (session,)).fetchone()["goal"]
            if not body["goalId"]:
                return None
            db.execute("UPDATE pending SET body=? WHERE id=?", (json.dumps(body), row["id"]))
            db.commit()
        try:
            # Existing request keys always receive the canonical receipt on re-delivery.
            receipt = pos.deliver(body)
        except (OSError, ValueError, urllib.error.URLError):
            return None
        if receipt.get("status") not in ("PENDING", "STORED", "APPLIED"):
            raise Rejected("POS_RECEIPT_REJECTED")
        goal = str(uuid.UUID(receipt["goalId"]))
        if body.get("goalId") and goal != body["goalId"]:
            raise Rejected("POS_RECEIPT_CONFLICT")
        db.execute("UPDATE session SET goal=? WHERE id=?", (goal, session))
        db.execute("DELETE FROM pending WHERE id=?", (row["id"],))
        db.commit()
    return db.execute("SELECT goal FROM session WHERE id=?", (session,)).fetchone()["goal"]


def collect(event, db, pos):
    name = event.get("hook_event_name")
    session = event.get("session_id", "")
    if not REQUEST_ID.fullmatch(session):
        return {}
    if name == "SessionStart":
        if event.get("source") == "startup":
            db.execute("INSERT OR IGNORE INTO session(id) VALUES(?)", (session,))
            db.commit()
        return {}
    current = db.execute("SELECT * FROM session WHERE id=?", (session,)).fetchone()
    if not current:
        return {}
    turn = event.get("turn_id") or "unscoped"
    intervention = current["intervention"]
    try:
        if name == "UserPromptSubmit":
            prompt = event.get("prompt") or ""
            if not prompt.strip():
                return {}
            target = handoff(prompt)
            if current["quarantined"] and not target:
                return {"systemMessage": "작업큐 인계 격리 중. 유효한 WQ-GOAL 또는 WQ-ZIP를 제공하세요."}
            if current["goal"] and target and target != current["goal"]:
                raise Rejected("SESSION_ALREADY_BOUND")
            if target and not current["goal"]:
                if current["quarantined"]:
                    db.execute("DELETE FROM pending WHERE session=?", (session,))
                queue(db, session, "link/" + target, {"phase": "LINK", "goalId": target,
                                                       "fact": "Codex 구현 인계가 연결되었습니다."})
            elif not current["goal"]:
                queue(db, session, "start", {"phase": "START", "title": "Codex 작업",
                                             "fact": "Codex에서 새 업무 입력을 접수했습니다."})
            else:
                queue(db, session, turn + "/prompt", {"phase": "RESUMED", "intervention": intervention,
                                                       "fact": "Codex 후속 입력을 받았습니다."})
                db.execute("UPDATE session SET intervention=NULL WHERE id=?", (session,))
            db.execute("UPDATE session SET quarantined=0 WHERE id=?", (session,))
        elif current["quarantined"]:
            return {}
        elif name == "PermissionRequest":
            intervention = stable(turn + "/permission")
            queue(db, session, turn + "/permission", {"phase": "APPROVAL", "intervention": intervention,
                                                       "fact": "Codex 도구 실행에 사용자 승인이 필요합니다."})
            db.execute("UPDATE session SET intervention=? WHERE id=?", (intervention, session))
        elif name == "PreToolUse" and re.search(r"(?:^|__)request_user_input(?:_async)?$", event.get("tool_name", "")):
            tool_id = event.get("tool_use_id") or turn
            intervention = stable(tool_id + "/question")
            queue(db, session, tool_id + "/question", {"phase": "QUESTION", "intervention": intervention,
                                                        "fact": "Codex에서 질문에 답해야 진행할 수 있습니다."})
            db.execute("UPDATE session SET intervention=? WHERE id=?", (intervention, session))
        elif name == "PostToolUse":
            tool_id = event.get("tool_use_id") or turn
            reply = event.get("tool_response")
            exit_code = (reply.get("exit_code") if isinstance(reply, dict) else None)
            if intervention in (stable(turn + "/permission"), stable(tool_id + "/question")):
                queue(db, session, tool_id + "/resolved", {"phase": "RESUMED", "intervention": intervention,
                                                            "fact": "Codex가 사용자 개입 이후 다시 진행합니다."})
                db.execute("UPDATE session SET intervention=NULL WHERE id=?", (session,))
            if isinstance(exit_code, int) and exit_code != 0:
                queue(db, session, tool_id + "/recovering", {"phase": "RECOVERING",
                        "fact": "도구가 오류를 반환해 Codex에서 복구를 진행합니다."})
        elif name == "Stop":
            update = report(event.get("last_assistant_message"))
            if update:
                if update["phase"] in ("RECOVERING", "RESUMED"):
                    update["intervention"] = intervention
                queue(db, session, turn + "/stop", update)
            else:
                queue(db, session, turn + "/stop", {"phase": "WAIT", "fact": "Codex 응답이 끝났습니다."})
        elif name == "Interrupt":
            queue(db, session, turn + "/interrupt", {"phase": "WAIT", "fact": "Codex 작업을 일시 중단했습니다."})
        else:
            return {}
        db.commit()
        goal = flush(db, pos, session)
        if goal is None:
            return {"systemMessage": "작업큐 수신 미확인. 다음 훅에서 기존 요청 키로 재시도합니다."}
        if name == "UserPromptSubmit":
            return {
                "hookSpecificOutput": {"hookEventName": name, "additionalContext":
                    f"POS 작업큐 WQ-GOAL={goal}. 주요 변경이나 종료 시 마지막 답변 한 줄을 WQ-REPORT JSON으로 "
                    "작성하면 간단한 검증 근거와 함께 보드에 반영됩니다. phase, fact, request, work, result, evidence, remaining 중 "
                    "필요한 필드만 전송하고 원문과 비밀은 제외하세요. 검증 결과가 준비되면 RESULT, "
                    "복구 중이면 RECOVERING, 해결 불가면 FAILED를 사용하세요."}}
        return {}
    except Rejected as error:
        db.execute("UPDATE session SET quarantined=1 WHERE id=?", (session,))
        db.commit()
        return {"systemMessage": f"작업큐 작업 격리 ({error}). 기존 등록을 확인하세요."}


def main():
    try:
        if os.environ.get("WQ_CODEX_ENABLED") != "true" or os.environ.get("TEAM_KAFKA_ATTENTION_OWNER") == "canonical-v9":
            print("{}")
            return
        event = json.loads(sys.stdin.buffer.read(MAX_HOOK + 1))
        pos = Pos()
        with connect(pos.origin) as db:
            print(json.dumps(collect(event, db, pos), ensure_ascii=True))
    except (Rejected, OSError, ValueError, sqlite3.Error, KeyError, TypeError):
        print(json.dumps({"systemMessage": "작업큐 수신 여부를 확인할 수 없습니다."}, ensure_ascii=True))


if __name__ == "__main__":
    main()
