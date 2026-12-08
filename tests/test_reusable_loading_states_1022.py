"""Static assertions for issue #1022: reusable loading states for async
operations across the frontend.

This PR focuses on the actual gaps:
1. A reusable ``button.is-loading`` CSS class in ``homedir.css`` for button
   loading states during async operations (disabled + CSS spinner).

The community page, its bundle and the community board were removed in #1611,
so the assertions that targeted them were removed too.

The notification center reads from localStorage synchronously (fast, no
skeleton needed). The events page is server-rendered (no client-side loading
needed).
"""

from pathlib import Path
import re

HOMEDIR_CSS = Path("quarkus-app/src/main/resources/META-INF/resources/css/homedir.css").read_text(encoding="utf-8")


# ---------------------------------------------------------------------------
# Reusable button loading state CSS
# ---------------------------------------------------------------------------


def test_reusable_button_loading_class_in_homedir_css() -> None:
    """The button.is-loading class must be defined in the shared homedir.css
    so any page can use it (criterion: reusable loading pattern)."""
    rule = re.search(
        r"button\.is-loading\s*\{([^}]*)\}", HOMEDIR_CSS
    )
    assert rule is not None, "button.is-loading rule must exist"
    rule_body = rule.group(1)
    assert "pointer-events: none" in rule_body
    assert "position: relative" in rule_body
    spinner = re.search(
        r"button\.is-loading::after\s*\{([^}]*)\}", HOMEDIR_CSS
    )
    assert spinner is not None, "button.is-loading::after rule must exist"
    assert "border-top-color: transparent" in spinner.group(1)
    assert "animation: hd-btn-spin" in spinner.group(1)
    assert "@keyframes hd-btn-spin" in HOMEDIR_CSS


def test_button_loading_uses_standard_animatable_property() -> None:
    """The spinner animation must use ``transform`` (a standard animatable
    property), not ``content`` (which is non-standard and only works in
    Chromium browsers)."""
    keyframe_block = re.search(
        r"@keyframes hd-btn-spin\s*\{([^}]*)\}", HOMEDIR_CSS
    )
    assert keyframe_block is not None, "hd-btn-spin keyframe must exist"
    assert "transform" in keyframe_block.group(1)
    assert "content" not in keyframe_block.group(1)


def test_button_loading_respects_reduced_motion() -> None:
    """The spinner animation must be disabled under prefers-reduced-motion
    per the project CSS style guide."""
    media_blocks = re.finditer(
        r"@media\s*\(prefers-reduced-motion:\s*reduce\)\s*\{",
        HOMEDIR_CSS,
    )
    inner_blocks = []
    for media in media_blocks:
        start = media.end()
        depth = 1
        i = start
        while i < len(HOMEDIR_CSS) and depth > 0:
            if HOMEDIR_CSS[i] == "{":
                depth += 1
            elif HOMEDIR_CSS[i] == "}":
                depth -= 1
            i += 1
        inner_blocks.append(HOMEDIR_CSS[start:i - 1])
    assert inner_blocks, "prefers-reduced-motion block must exist"
    matched = any(
        re.search(r"button\.is-loading::after\s*\{([^}]*)\}", inner) is not None
        and re.search(r"button\.is-loading::after\s*\{([^}]*animation:\s*none[^}]*)\}", inner)
        is not None
        for inner in inner_blocks
    )
    assert matched, (
        "button.is-loading::after must be disabled under prefers-reduced-motion"
    )


def test_no_unused_skeleton_css() -> None:
    """The .hd-skeleton / .hd-skeleton-card classes should NOT be in homedir.css
    since no template uses them (the notification center reads from localStorage
    synchronously and doesn't need a skeleton)."""
    assert ".hd-skeleton" not in HOMEDIR_CSS
    assert ".hd-skeleton-card" not in HOMEDIR_CSS


def test_no_old_hd_btn_selector() -> None:
    """The old ``.hd-btn.is-loading`` selector must NOT remain — the buttons
    that receive ``is-loading`` use ``btn``, ``btn--primary``, or ``btn-primary``
    classes, not ``hd-btn``. The selector is now ``button.is-loading`` which
    matches any button element."""
    assert ".hd-btn.is-loading" not in HOMEDIR_CSS


# ---------------------------------------------------------------------------
# Notification center does NOT have unnecessary skeleton/error state
# ---------------------------------------------------------------------------


def test_notification_center_has_no_skeleton() -> None:
    """The notification center must NOT have a skeleton loader since it reads
    from localStorage synchronously (no async fetch to wait for)."""
    notif_center_html = Path(
        "quarkus-app/src/main/resources/templates/notifications/center.html"
    ).read_text()
    assert "notif-skeleton" not in notif_center_html
    assert "hd-skeleton" not in notif_center_html


def test_notification_center_has_no_error_state() -> None:
    """The notification center must NOT have a separate error state element
    since localStorage errors are already handled gracefully by the catch
    block returning an empty array."""
    notif_center_html = Path(
        "quarkus-app/src/main/resources/templates/notifications/center.html"
    ).read_text()
    assert "notif-error" not in notif_center_html


def test_no_unused_notification_error_i18n() -> None:
    """The notifications_center_error i18n key should NOT exist since the
    error state element was removed."""
    en = Path("quarkus-app/src/main/resources/messages/i18n.properties").read_text(encoding="utf-8")
    es = Path("quarkus-app/src/main/resources/messages/i18n_es.properties").read_text(encoding="utf-8")
    assert "notifications_center_error=" not in en
    assert "notifications_center_error=" not in es
