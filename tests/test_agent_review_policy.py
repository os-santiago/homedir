"""Human-review approval path enforced by the PR state labeler."""
import importlib.util
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("label_pr_state", ROOT / "scripts/ci/label_pr_state.py")
labeler = importlib.util.module_from_spec(spec)
with patch.dict("sys.modules", {"github": SimpleNamespace(Github=object, Auth=object)}):
    spec.loader.exec_module(labeler)


def pr_with_labels(*labels):
    return SimpleNamespace(merged=False, state="open", draft=False, mergeable=True,
                           get_labels=lambda: [SimpleNamespace(name=name) for name in labels])


class ReviewPolicyTests(unittest.TestCase):
    def test_low_risk_with_zero_human_approvals_still_needs_review(self):
        with patch.object(labeler, "get_ci_status", return_value="passed"), \
                patch.object(labeler, "count_human_approvals", return_value=(0, False)):
            self.assertEqual(labeler.get_pr_state_label(pr_with_labels("pr:risk-low"))[0], labeler.LABEL_NEEDS_REVIEW)


    def test_human_path_and_change_requests_remain_enforced(self):
        for risk, count in labeler.RISK_APPROVALS.items():
            with patch.object(labeler, "get_ci_status", return_value="passed"), \
                    patch.object(labeler, "count_human_approvals", return_value=(count, False)):
                self.assertEqual(labeler.get_pr_state_label(pr_with_labels(risk))[0], labeler.LABEL_APPROVED)
            with patch.object(labeler, "get_ci_status", return_value="passed"), \
                    patch.object(labeler, "count_human_approvals", return_value=(count, True)):
                self.assertEqual(labeler.get_pr_state_label(pr_with_labels(risk))[0], labeler.LABEL_CHANGES_REQUESTED)
