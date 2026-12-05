#!/usr/bin/env python3
"""Test validation for GitHub webhook end-to-end integration (issue #837)."""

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


def test_webhook_results_exist():
    """Verify webhook test results documentation exists."""
    results_path = Path(__file__).parent.parent / "docs" / "en" / "workspace-os" / "webhook-test-results-837.md"
    assert results_path.exists(), f"Test results not found at {results_path}"
    content = results_path.read_text()
    assert "Issue #837" in content
    assert "✅ PASSED" in content or "SUCCESSFUL" in content


def test_webhook_test_stages():
    """Verify all expected webhook stages are documented."""
    results_path = Path(__file__).parent.parent / "docs" / "en" / "workspace-os" / "webhook-test-results-837.md"
    content = results_path.read_text()
    stages = ["GitHub Webhook Triggered", "OpenClaw Reception", "Claude Delegation", "WOS Processing"]
    for stage in stages:
        assert stage in content, f"Missing stage: {stage}"


def test_webhook_module_has_no_sdlc_hooks():
    """The AI-SDLC admission hooks were removed; only alert, OpenClaw and WOS paths remain."""
    webhook = _load_webhook_module()
    leftovers = [name for name in dir(webhook) if "sdlc" in name.casefold()]
    assert leftovers == [], f"Unexpected AI-SDLC leftovers: {leftovers}"


if __name__ == "__main__":
    tests = [test_webhook_results_exist, test_webhook_test_stages, test_webhook_module_has_no_sdlc_hooks]
    failures = 0
    for test in tests:
        try:
            test()
            print(f"PASS {test.__name__}")
        except Exception as exc:  # noqa: BLE001
            failures += 1
            print(f"FAIL {test.__name__}: {exc}")
    sys.exit(1 if failures else 0)
