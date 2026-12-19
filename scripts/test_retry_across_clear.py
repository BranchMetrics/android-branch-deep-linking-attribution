"""A request retried across a scenario's mid-run capture clear (EMT-4355).

Run from the repo root:

    python -m unittest scripts.test_retry_across_clear
"""

import io
import os
import subprocess
import sys
import unittest
from contextlib import redirect_stdout

THIS_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, THIS_DIR)

import validate_l1_logs as v  # noqa: E402
from l1_fixtures import SCENARIO_FIXTURES, fixture_path as _fixture  # noqa: E402

VALIDATOR = os.path.join(THIS_DIR, "validate_l1_logs.py")
SCENARIO = "hot_uriScheme"
OPEN = "/v3/events/open"
PRECLEAR = "hot_uriScheme_launch_retry.preclear.txt"
# The launch's open retried after the clear, then the delivery's own /v3/deeplink and open.
LAUNCH_RETRY = "hot_uriScheme_launch_retry.txt"
# The delivery's /v3/deeplink, then the launch's open retried after the clear. The delivery's own
# open was never sent: the launch's was still pending, so containsInstallOrOpen suppressed it.
OPEN_SUPPRESSED = "hot_uriScheme_open_suppressed.txt"
FIXTURES = (PRECLEAR, LAUNCH_RETRY, OPEN_SUPPRESSED)


class RetryAcrossClearTests(unittest.TestCase):
    """H2HotUriSchemeWireTest sets the launch's capture aside as branchlogs.preclear.txt and judges
    only what comes after. A launch /v3/events/open that timed out twice before the clear sends its
    third attempt after it, with the request id of the first two.

    The fixtures are built by hand from the hot_uriScheme fixture's two requests, not captured. The
    launch's requests carry no link; the delivery's carry the scheme link. In OPEN_SUPPRESSED the late
    attempt carries the scheme link too, the case where the open's own rules cannot tell it from the
    delivery's: only the request id can."""

    def _raw(self, fixture):
        return v.parse_branch_logs(_fixture(fixture))

    def _preclear_ids(self):
        return v.preclear_request_ids(_fixture(PRECLEAR))

    def _errors(self, fixture, preclear_ids=None):
        """What CI computes for the capture: the raw parse, collapsed inside validate_entries."""
        with redirect_stdout(io.StringIO()):
            return v.validate_entries(self._raw(fixture), v.contract_for(SCENARIO), preclear_ids=preclear_ids)

    def test_a_retried_launch_open_does_not_stand_in_for_a_suppressed_delivery_open(self):
        # The false pass. The only open after the clear is the launch's, so the delivery sent none.
        errors = self._errors(OPEN_SUPPRESSED, self._preclear_ids())
        self.assertIn(f"Expected 1 '{OPEN}' request(s), captured 0.", errors)

    def test_without_the_preclear_capture_the_suppressed_open_passes(self):
        # Pins why the pre-clear capture is load-bearing: the post-clear capture alone satisfies the
        # contract's counts, order and fields. This is the case the missing-file warning names.
        self.assertEqual(self._errors(OPEN_SUPPRESSED), [])

    def test_a_launch_open_retried_across_the_clear_is_collapsed(self):
        # The false failure. Collapsed against the pre-clear ids, the capture holds the delivery's
        # pair alone, which is what it would have held had the launch's open not timed out.
        self.assertEqual(self._errors(LAUNCH_RETRY, self._preclear_ids()), [])

    def test_without_the_preclear_capture_the_retried_launch_open_counts_as_a_second_open(self):
        errors = self._errors(LAUNCH_RETRY)
        self.assertIn(f"Expected 1 '{OPEN}' request(s), captured 2.", errors)

    def test_the_preclear_capture_is_read_for_its_request_ids_only(self):
        # Its two opens are one request retried, so two ids; its endpoints are not counted anywhere.
        self.assertEqual(
            self._preclear_ids(),
            {"00000000-0000-4000-8000-000000000011-2026100920", "00000000-0000-4000-8000-000000000012-2026100920"},
        )

    def test_a_missing_preclear_capture_reads_as_none(self):
        with redirect_stdout(io.StringIO()):
            self.assertIsNone(v.preclear_request_ids(_fixture("no-such-capture.txt")))

    def test_each_fixture_carries_only_fields_the_hot_uriScheme_fixture_carries(self):
        # The artifact guards cover SCENARIO_FIXTURES only, so these get the field check here.
        allowed = set()
        for entry in self._raw(SCENARIO_FIXTURES[SCENARIO]):
            allowed |= set(entry["request"])
        for fixture in FIXTURES:
            with self.subTest(fixture=fixture):
                for entry in self._raw(fixture):
                    self.assertLessEqual(set(entry["request"]), allowed)


class CollapseAgainstEarlierIdsTests(unittest.TestCase):

    def _entry(self, uri, request_id=None):
        req = {} if request_id is None else {"branch_sdk_request_unique_id": request_id}
        return {"uri": uri, "url": "https://h" + uri, "request": req}

    def test_an_attempt_whose_id_was_sent_before_the_clear_is_dropped(self):
        entries = [self._entry("/a", "id-1"), self._entry("/a", "id-2")]
        kept = v.collapse_retries(entries, {"id-1"})
        self.assertEqual([e["request"]["branch_sdk_request_unique_id"] for e in kept], ["id-2"])

    def test_entries_without_an_id_are_kept_whatever_came_before(self):
        entries = [self._entry("/a"), self._entry("/a")]
        self.assertEqual(len(v.collapse_retries(entries, {"id-1"})), 2)

    def test_the_earlier_ids_are_not_changed(self):
        earlier = {"id-1"}
        v.collapse_retries([self._entry("/a", "id-2")], earlier)
        self.assertEqual(earlier, {"id-1"})


class MidRunClearScenarioTests(unittest.TestCase):
    """What the command line does with a capture cleared mid-run, with and without its pre-clear
    capture."""

    def _run(self, fixture, *args):
        return subprocess.run(
            [sys.executable, VALIDATOR, _fixture(fixture), "--scenario", SCENARIO, *args],
            capture_output=True, text=True,
        )

    def test_every_mid_run_clear_scenario_names_a_contract(self):
        for name in v.MID_RUN_CLEAR_SCENARIOS:
            self.assertIn(name, v.SCENARIO_CONTRACTS, f"'{name}' has no contract")

    def test_the_preclear_flag_fails_the_suppressed_open(self):
        result = self._run(OPEN_SUPPRESSED, "--preclear", _fixture(PRECLEAR))
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn(f"FAILED: Expected 1 '{OPEN}' request(s), captured 0.", result.stdout)

    def test_the_preclear_flag_passes_the_retried_launch_open(self):
        result = self._run(LAUNCH_RETRY, "--preclear", _fixture(PRECLEAR))
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertNotIn("WARNING", result.stdout)

    def test_a_named_preclear_capture_that_is_missing_fails(self):
        # The caller said the scenario set a capture aside; judging without it is the false pass.
        result = self._run(LAUNCH_RETRY, "--preclear", _fixture("no-such-capture.txt"))
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("FAILED: Pre-clear capture not found", result.stdout)

    def test_without_the_preclear_flag_a_mid_run_clear_scenario_warns(self):
        # Warns, not fails: the run script does not pull the pre-clear capture yet, so failing would
        # fail these scenarios on every run.
        result = self._run(OPEN_SUPPRESSED)
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertIn(f"WARNING: {SCENARIO} clears its capture mid-run", result.stdout)
        self.assertIn("EMT-4355", result.stdout)

    def test_a_scenario_that_does_not_clear_mid_run_does_not_warn(self):
        self.assertNotIn("cold_https", v.MID_RUN_CLEAR_SCENARIOS)
        result = subprocess.run(
            [sys.executable, VALIDATOR, _fixture(SCENARIO_FIXTURES["cold_https"]), "--scenario", "cold_https"],
            capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertNotIn("WARNING", result.stdout)


if __name__ == "__main__":
    unittest.main()
