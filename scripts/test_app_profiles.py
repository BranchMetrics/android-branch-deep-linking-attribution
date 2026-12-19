"""The app profiles: the counts of the requests an app sends itself, apart from the SDK rules
(scenario_contracts.APP_TRAFFIC, APP_PROFILES)."""

import io
import os
import sys
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import validate_l1_logs as v  # noqa: E402
from l1_fixtures import SCENARIO_FIXTURES, fixture_path  # noqa: E402
from collect_results import BLS_SCENARIOS  # noqa: E402
from scenario_contracts import APP_PROFILES, APP_TRAFFIC, SCENARIO_CONTRACTS  # noqa: E402


def _without_app_traffic(entries):
    return [e for e in entries if e["uri"] not in APP_TRAFFIC]


class AppProfileTest(unittest.TestCase):

    def test_the_testbed_gets_each_contract_as_written(self):
        for scenario, contract in SCENARIO_CONTRACTS.items():
            with self.subTest(scenario=scenario):
                self.assertIs(v.contract_for(scenario), contract)
                self.assertIs(v.contract_for(scenario, "testbed"), contract)

    def test_a_profile_sets_only_app_traffic(self):
        for app, counts in APP_PROFILES.items():
            with self.subTest(app=app):
                self.assertLessEqual(set(counts or {}), set(APP_TRAFFIC))

    def test_bls_changes_only_the_app_traffic_counts(self):
        for scenario, contract in SCENARIO_CONTRACTS.items():
            bls = v.contract_for(scenario, "bls")
            with self.subTest(scenario=scenario):
                self.assertEqual(bls["order"], contract["order"])
                self.assertEqual(bls["fields"], contract["fields"])
                for endpoint in APP_TRAFFIC:
                    self.assertEqual(bls["counts"][endpoint], 0)
                sdk_counts = {k: n for k, n in contract["counts"].items() if k not in APP_TRAFFIC}
                self.assertEqual({k: n for k, n in bls["counts"].items() if k not in APP_TRAFFIC}, sdk_counts)

    def test_bls_leaves_the_registry_alone(self):
        before = SCENARIO_CONTRACTS["warm_uriScheme"]["counts"].copy()
        v.contract_for("warm_uriScheme", "bls")
        self.assertEqual(SCENARIO_CONTRACTS["warm_uriScheme"]["counts"], before)

    def test_a_warm_capture_without_custom_events_passes_for_bls_only(self):
        # What Branch Link Simulator sends warm: the SDK's two pairs and its link's /v1/url, and no
        # custom events.
        entries = _without_app_traffic(v.parse_branch_logs(fixture_path(SCENARIO_FIXTURES["warm_uriScheme"])))
        with redirect_stdout(io.StringIO()):
            self.assertEqual(v.validate_entries(entries, v.contract_for("warm_uriScheme", "bls")), [])
            testbed = v.validate_entries(entries, v.contract_for("warm_uriScheme"))
        self.assertTrue(any("/v3/events/custom" in e for e in testbed), testbed)

    def test_every_bls_scenario_without_custom_events_passes_for_bls(self):
        # What run_l1_bls.sh validates: BLS's capture has the SDK's requests, its link's /v1/url
        # among them, and no custom events. The marker is checked without the run id: the
        # fixtures' /v3/events/open link_data does not keep l1_run_id.
        for _, names in BLS_SCENARIOS:
            for scenario in names:
                with self.subTest(scenario=scenario):
                    path = fixture_path(SCENARIO_FIXTURES[scenario])
                    entries = _without_app_traffic(v.parse_branch_logs(path))
                    with redirect_stdout(io.StringIO()):
                        errors = v.validate_entries(entries, v.contract_for(scenario, "bls"),
                                                    v.parse_resolved_params(path),
                                                    v.marker_for(scenario))
                    self.assertEqual(errors, [])

    def test_the_testbeds_warm_capture_fails_for_bls(self):
        entries = v.parse_branch_logs(fixture_path(SCENARIO_FIXTURES["warm_uriScheme"]))
        errors = v.assert_contract(v.collapse_retries(entries), v.contract_for("warm_uriScheme", "bls"))
        self.assertTrue(any("/v3/events/custom" in e for e in errors), errors)

    def test_an_unknown_app_is_an_error(self):
        with self.assertRaises(v.UnknownApp):
            v.contract_for("organic_open", "no_such_app")

    def test_a_returning_device_fails_organic_install(self):
        entries = v.parse_branch_logs(fixture_path(SCENARIO_FIXTURES["organic_install"]))
        opened = entries[-1]
        returning = entries[:-1] + [dict(opened, request=dict(opened["request"], randomized_bundle_token="1"))]
        errors = v.assert_contract(returning, v.contract_for("organic_install", "bls"))
        self.assertTrue(any("randomized_bundle_token" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
