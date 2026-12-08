#!/usr/bin/env python3
from __future__ import annotations

import hashlib
import hmac
import json
import os
import shlex
import subprocess
from dataclasses import dataclass
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def env_or_file(name: str, default: str = "") -> str:
    value = os.environ.get(name, "")
    if value:
        return value
    file_path = os.environ.get(f"{name}_FILE", "").strip()
    if not file_path:
        return default
    try:
        with open(file_path, "r", encoding="utf-8") as fh:
            return fh.read().strip()
    except OSError:
        return default


PORT = int(os.environ.get("GITHUB_WEBHOOK_PORT", "9001"))
BIND_ADDRESS = os.environ.get("GITHUB_WEBHOOK_BIND_ADDRESS", "127.0.0.1")
LOGFILE = os.environ.get("GITHUB_WEBHOOK_LOGFILE", "/var/log/homedir-github-webhook.log")
ALERT_SCRIPT = os.environ.get("ALERT_SCRIPT", "/usr/local/bin/homedir-discord-alert.sh")
OPENCLAW_MONITOR_COMMAND = os.environ.get("OPENCLAW_GITHUB_MONITOR_COMMAND", "").strip()
ALERT_TIMEOUT_SECONDS = int(os.environ.get("GITHUB_WEBHOOK_ALERT_TIMEOUT_SECONDS", "10"))
OPENCLAW_HOOK_TIMEOUT_SECONDS = int(os.environ.get("OPENCLAW_GITHUB_MONITOR_TIMEOUT_SECONDS", "10"))
DISCORD_TARGET = os.environ.get("GITHUB_WEBHOOK_DISCORD_TARGET", "community").strip().casefold() or "community"
TARGET_BRANCH = os.environ.get("GITHUB_WEBHOOK_TARGET_BRANCH", "main").strip().casefold() or "main"
WEBHOOK_SHARED_SECRET = env_or_file("GITHUB_WEBHOOK_SHARED_SECRET", "")
WEBHOOK_REQUIRE_SIGNATURE = (
    os.environ.get("GITHUB_WEBHOOK_REQUIRE_SIGNATURE", "true").strip().lower() == "true"
)
WEBHOOK_STATUS_TOKEN = env_or_file("GITHUB_WEBHOOK_STATUS_TOKEN", "")
MAX_BODY_BYTES = int(os.environ.get("GITHUB_WEBHOOK_MAX_BODY_BYTES", "1048576"))
ALLOWED_REPOSITORIES = {
    repo.strip().casefold()
    for repo in os.environ.get("GITHUB_WEBHOOK_ALLOWED_REPOSITORIES", "").split(",")
    if repo.strip()
}


@dataclass(frozen=True)
class GitHubEvent:
    event: str
    action: str
    repo: str
    number: int | None
    title: str
    url: str
    summary: str
    details: str
    severity: str

    def to_dict(self) -> dict[str, object]:
        return {
            "event": self.event,
            "action": self.action,
            "repo": self.repo,
            "number": self.number,
            "title": self.title,
            "url": self.url,
            "summary": self.summary,
            "details": self.details,
            "severity": self.severity,
        }


def log_line(msg: str) -> None:
    stamp = utc_timestamp()
    with open(LOGFILE, "a", encoding="utf-8") as fh:
        fh.write(f"{stamp} {msg}\n")


def utc_timestamp() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def safe_remote(handler: BaseHTTPRequestHandler) -> str:
    return handler.client_address[0] if handler.client_address else "unknown"


def parse_bearer_token(value: str | None) -> str:
    if not value:
        return ""
    parts = value.strip().split(" ", 1)
    if len(parts) == 2 and parts[0].lower() == "bearer":
        return parts[1].strip()
    return ""


def is_status_authorized(handler: BaseHTTPRequestHandler) -> bool:
    if not WEBHOOK_STATUS_TOKEN:
        return False
    token = parse_bearer_token(handler.headers.get("Authorization"))
    if not token:
        token = (handler.headers.get("X-Webhook-Status-Token") or "").strip()
    return bool(token and hmac.compare_digest(token, WEBHOOK_STATUS_TOKEN))


def verify_signature(body: bytes, signature_256: str | None, signature_1: str | None) -> bool:
    if not WEBHOOK_SHARED_SECRET:
        return False
    candidate = (signature_256 or signature_1 or "").strip()
    if not candidate:
        return False
    algo = "sha256"
    hex_digest = candidate
    if "=" in candidate:
        prefix, value = candidate.split("=", 1)
        algo = prefix.strip().lower()
        hex_digest = value.strip()
    if algo not in {"sha1", "sha256"} or not hex_digest:
        return False
    digestmod = hashlib.sha256 if algo == "sha256" else hashlib.sha1
    expected = hmac.new(WEBHOOK_SHARED_SECRET.encode("utf-8"), body, digestmod).hexdigest()
    return hmac.compare_digest(expected, hex_digest)


def repo_is_allowed(repo: str) -> bool:
    return not ALLOWED_REPOSITORIES or repo.casefold() in ALLOWED_REPOSITORIES


def classify_event(event_name: str, payload: dict[str, object]) -> GitHubEvent | None:
    action = str(payload.get("action") or "").strip().casefold()

    if event_name == "issues":
        issue = payload.get("issue") if isinstance(payload.get("issue"), dict) else {}
        repository = payload.get("repository") if isinstance(payload.get("repository"), dict) else {}
        repo = _repo_full_name(repository)
        if not repo_is_allowed(repo):
            return None
        number = _int(issue.get("number"))
        title = str(issue.get("title") or "").strip()
        url = str(issue.get("html_url") or "").strip()
        if action == "opened":
            summary = f"Issue created #{number or '?'} in {repo}: {title or '(no title)'}"
            details = f"action=opened url={url or 'n/a'}"
            return GitHubEvent(event_name, action, repo, number, title, url, summary, details, "INFO")
        if action == "closed":
            summary = f"Issue closed #{number or '?'} in {repo}: {title or '(no title)'}"
            details = f"action=closed url={url or 'n/a'}"
            return GitHubEvent(event_name, action, repo, number, title, url, summary, details, "RECOVERY")
        if action == "reopened":
            summary = f"Issue reopened #{number or '?'} in {repo}: {title or '(no title)'}"
            details = f"action=reopened url={url or 'n/a'}"
            return GitHubEvent(event_name, action, repo, number, title, url, summary, details, "WARN")
        return None

    if event_name == "pull_request":
        pr = payload.get("pull_request") if isinstance(payload.get("pull_request"), dict) else {}
        repository = payload.get("repository") if isinstance(payload.get("repository"), dict) else {}
        repo = _repo_full_name(repository)
        if not repo_is_allowed(repo):
            return None
        number = _int(pr.get("number"))
        title = str(pr.get("title") or "").strip()
        url = str(pr.get("html_url") or "").strip()
        merged = bool(pr.get("merged"))
        base = pr.get("base") if isinstance(pr.get("base"), dict) else {}
        base_ref = str(base.get("ref") or "").strip().casefold()
        if action == "opened":
            summary = f"PR created #{number or '?'} in {repo}: {title or '(no title)'}"
            details = f"action=opened url={url or 'n/a'}"
            return GitHubEvent(event_name, action, repo, number, title, url, summary, details, "INFO")
        if action == "reopened":
            summary = f"PR reopened #{number or '?'} in {repo}: {title or '(no title)'}"
            details = f"action=reopened url={url or 'n/a'}"
            return GitHubEvent(event_name, action, repo, number, title, url, summary, details, "WARN")
        if action == "closed" and merged and (not TARGET_BRANCH or base_ref == TARGET_BRANCH):
            summary = f"PR merged into {TARGET_BRANCH} #{number or '?'} in {repo}: {title or '(no title)'}"
            details = f"action=closed merged=true base={base_ref or 'n/a'} url={url or 'n/a'}"
            return GitHubEvent(event_name, action, repo, number, title, url, summary, details, "RECOVERY")
        if action == "closed" and not merged:
            summary = f"PR closed #{number or '?'} in {repo}: {title or '(no title)'}"
            details = f"action=closed merged=false base={base_ref or 'n/a'} url={url or 'n/a'}"
            return GitHubEvent(event_name, action, repo, number, title, url, summary, details, "WARN")
        return None

    return None


def _repo_full_name(repository: dict[str, object]) -> str:
    full_name = str(repository.get("full_name") or "").strip()
    if full_name:
        return full_name
    owner = repository.get("owner") if isinstance(repository.get("owner"), dict) else {}
    owner_login = str(owner.get("login") or "").strip()
    name = str(repository.get("name") or "").strip()
    if owner_login and name:
        return f"{owner_login}/{name}"
    return name or "unknown/unknown"


def _int(value: object) -> int | None:
    try:
        return int(value) if value is not None else None
    except (TypeError, ValueError):
        return None


def _quoted_env(value: str) -> str:
    return shlex.quote(value)


def run_alert(target: str, event: GitHubEvent) -> None:
    if not ALERT_SCRIPT:
        return
    try:
        subprocess.run(
            [
                ALERT_SCRIPT,
                target,
                event.severity,
                f"GitHub {event.event}",
                event.summary,
                event.details,
            ],
            check=False,
            capture_output=True,
            text=True,
            timeout=ALERT_TIMEOUT_SECONDS,
        )
    except subprocess.TimeoutExpired:
        log_line(
            f"alert script timeout target={target} event={event.event} "
            f"repo={event.repo} timeout={ALERT_TIMEOUT_SECONDS}s"
        )
    except Exception as exc:  # noqa: BLE001
        log_line(f"alert script failed target={target} event={event.event} repo={event.repo} error={exc}")


def run_openclaw_hook(event: GitHubEvent, payload: dict[str, object]) -> None:
    if not OPENCLAW_MONITOR_COMMAND:
        return

    env = os.environ.copy()
    env["OPENCLAW_GITHUB_EVENT_JSON"] = json.dumps(payload, ensure_ascii=False)
    env["OPENCLAW_GITHUB_EVENT"] = event.event
    env["OPENCLAW_GITHUB_ACTION"] = event.action
    env["OPENCLAW_GITHUB_REPO"] = event.repo
    env["OPENCLAW_GITHUB_NUMBER"] = str(event.number or "")
    env["OPENCLAW_GITHUB_TITLE"] = event.title
    env["OPENCLAW_GITHUB_URL"] = event.url
    env["OPENCLAW_GITHUB_SUMMARY"] = event.summary
    env["OPENCLAW_GITHUB_DETAILS"] = event.details
    env["OPENCLAW_GITHUB_SEVERITY"] = event.severity

    rendered = OPENCLAW_MONITOR_COMMAND.format(
        event=_quoted_env(event.event),
        action=_quoted_env(event.action),
        repo=_quoted_env(event.repo),
        number=_quoted_env(str(event.number or "")),
        title=_quoted_env(event.title),
        url=_quoted_env(event.url),
        summary=_quoted_env(event.summary),
        details=_quoted_env(event.details),
    )
    command = shlex.split(rendered)
    try:
        completed = subprocess.run(
            command,
            check=False,
            capture_output=True,
            text=True,
            env=env,
            timeout=OPENCLAW_HOOK_TIMEOUT_SECONDS,
        )
        stdout = (completed.stdout or "").strip()
        stderr = (completed.stderr or "").strip()
        log_line(
            f"openclaw hook event={event.event} action={event.action} repo={event.repo} "
            f"exit={completed.returncode} stdout={stdout} stderr={stderr}"
        )
    except subprocess.TimeoutExpired:
        log_line(
            f"openclaw hook timeout event={event.event} repo={event.repo} "
            f"timeout={OPENCLAW_HOOK_TIMEOUT_SECONDS}s"
        )
    except Exception as exc:  # noqa: BLE001
        log_line(f"openclaw hook failed event={event.event} repo={event.repo} error={exc}")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        return

    def do_GET(self):
        if not is_status_authorized(self):
            self.send_response(403)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.end_headers()
            self.wfile.write(b"forbidden\n")
            log_line(f"status denied remote={safe_remote(self)}")
            return

        payload = {
            "service": "homedir-github-webhook",
            "timestamp_utc": utc_timestamp(),
            "discord_target": DISCORD_TARGET,
            "openclaw_hook_enabled": bool(OPENCLAW_MONITOR_COMMAND),
            "signature_required": WEBHOOK_REQUIRE_SIGNATURE,
            "allowed_repositories": sorted(ALLOWED_REPOSITORIES),
            "target_branch": TARGET_BRANCH,
            "max_body_bytes": MAX_BODY_BYTES,
        }

        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.end_headers()
        self.wfile.write((json.dumps(payload) + "\n").encode("utf-8"))
        log_line(f"status served remote={safe_remote(self)}")

    def do_POST(self):
        raw_length = (self.headers.get("content-length") or "").strip()
        try:
            length = int(raw_length)
        except ValueError:
            self.send_response(400)
            self.send_header("Content-Type", "text/plain")
            self.end_headers()
            self.wfile.write(b"invalid content-length\n")
            log_line(f"rejected invalid content-length remote={safe_remote(self)} value={raw_length!r}")
            return

        if length <= 0:
            self.send_response(400)
            self.send_header("Content-Type", "text/plain")
            self.end_headers()
            self.wfile.write(b"empty payload\n")
            log_line(f"rejected empty payload remote={safe_remote(self)} bytes={length}")
            return

        if length > MAX_BODY_BYTES:
            self.send_response(413)
            self.send_header("Content-Type", "text/plain")
            self.end_headers()
            self.wfile.write(b"payload too large\n")
            log_line(f"rejected payload too large remote={safe_remote(self)} bytes={length}")
            return

        body = self.rfile.read(length)
        signature_valid = verify_signature(
            body,
            self.headers.get("X-Hub-Signature-256"),
            self.headers.get("X-Hub-Signature"),
        )
        if WEBHOOK_REQUIRE_SIGNATURE and not signature_valid:
            self.send_response(401)
            self.send_header("Content-Type", "text/plain")
            self.end_headers()
            self.wfile.write(b"invalid signature\n")
            log_line(f"rejected invalid signature remote={safe_remote(self)} bytes={len(body)}")
            return

        event_name = (self.headers.get("X-GitHub-Event") or "").strip().casefold()
        delivery = (self.headers.get("X-GitHub-Delivery") or "").strip()
        if not event_name:
            self.send_response(400)
            self.send_header("Content-Type", "text/plain")
            self.end_headers()
            self.wfile.write(b"missing event header\n")
            log_line(f"rejected missing event header remote={safe_remote(self)}")
            return

        try:
            payload = json.loads(body)
        except Exception as exc:  # noqa: BLE001
            self.send_response(400)
            self.send_header("Content-Type", "text/plain")
            self.end_headers()
            self.wfile.write(b"invalid json\n")
            log_line(f"rejected invalid json remote={safe_remote(self)} error={exc}")
            return

        event = classify_event(event_name, payload if isinstance(payload, dict) else {})
        log_line(
            f"received remote={safe_remote(self)} event={event_name} delivery={delivery} "
            f"signature_valid={signature_valid} handled={bool(event)}"
        )

        if event is not None:
            run_alert(DISCORD_TARGET, event)
            run_openclaw_hook(event, payload if isinstance(payload, dict) else {})

        self.send_response(200)
        self.send_header("Content-Type", "text/plain")
        self.end_headers()
        self.wfile.write(b"ok\n")


def main():
    if WEBHOOK_REQUIRE_SIGNATURE and not WEBHOOK_SHARED_SECRET:
        log_line("WARNING: signature required but GITHUB_WEBHOOK_SHARED_SECRET is not set")
    if not WEBHOOK_STATUS_TOKEN:
        log_line("WARNING: GITHUB_WEBHOOK_STATUS_TOKEN is not set; GET status endpoint is disabled")
    server = ThreadingHTTPServer((BIND_ADDRESS, PORT), Handler)
    log_line(f"github webhook server starting on {BIND_ADDRESS}:{PORT}")
    server.serve_forever()


if __name__ == "__main__":
    main()
