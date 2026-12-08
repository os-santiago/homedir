#!/usr/bin/env python3
"""Tests for the GitHub webhook listener (platform/scripts/homedir-github-webhook.py)."""

from pathlib import Path
import importlib.util
import sys


def _load_webhook_module():
    module_path = Path(__file__).parent.parent / "platform" / "scripts" / "homedir-github-webhook.py"
    spec = importlib.util.spec_from_file_location("homedir_github_webhook", module_path)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def test_webhook_module_has_no_sdlc_or_wos_hooks():
    """The AI-SDLC and WOS delegation hooks were removed; only alert and OpenClaw paths remain."""
    webhook = _load_webhook_module()
    leftovers = [
        name
        for name in dir(webhook)
        if "sdlc" in name.casefold() or "wos" in name.casefold()
    ]
    assert leftovers == [], f"Unexpected removed-hook leftovers: {leftovers}"


def test_issue_opened_is_classified_for_discord_alert():
    webhook = _load_webhook_module()
    event = webhook.classify_event(
        "issues",
        {
            "action": "opened",
            "issue": {"number": 7, "title": "Example", "html_url": "https://example.org/7"},
            "repository": {"full_name": "os-santiago/homedir"},
        },
    )
    assert event is not None
    assert event.severity == "INFO"
    assert event.number == 7
    assert "Issue created #7" in event.summary


def test_labeled_event_is_not_alerted():
    webhook = _load_webhook_module()
    event = webhook.classify_event(
        "issues",
        {
            "action": "labeled",
            "issue": {"number": 8, "title": "Example"},
            "label": {"name": "wos-review"},
            "repository": {"full_name": "os-santiago/homedir"},
        },
    )
    assert event is None
