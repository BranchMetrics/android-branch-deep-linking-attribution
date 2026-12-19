"""Tests for the test results report: results_report.py's redaction and verdict, the gate results
collect_results.py writes for a run folder in the layout the workflows' report steps leave, scripts/l1_line.sh,
and the report steps' wiring.

Run from the repo root:

    python -m unittest discover -s scripts -p "test_*.py"
"""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

THIS_DIR = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, THIS_DIR)

import collect_results as cr  # noqa: E402
import results_report as rr  # noqa: E402

REPO_ROOT = os.path.dirname(THIS_DIR)
COLLECT = os.path.join(THIS_DIR, "collect_results.py")
L1_LINE = os.path.join(THIS_DIR, "l1_line.sh")
WORKFLOWS = os.path.join(REPO_ROOT, ".github", "workflows")
WIRE, REFERRER = cr.WIRE_JOB, cr.REFERRER_JOB
PASSED = "--- VALIDATION PASSED (2/2 requests valid) ---"
LINE_PREFIX = "./scripts/l1_line.sh "


def read(*parts):
    with open(os.path.join(*parts)) as f:
        return f.read()


def job_text(workflow, job):
    """The text of one job of a workflow file, up to the next job."""
    return re.split(r"\n  [a-z-]+:\n", workflow.split(f"\n  {job}:\n", 1)[1], maxsplit=1)[0]


def step_text(job, name):
    """The text of the step called name, up to the next step."""
    return job.split(f"- name: {name}\n", 1)[-1].split("\n      - name: ", 1)[0]


def emulator_step(job):
    return next(step for step in job.split("\n      - name: ") if "reactivecircus/android-emulator-runner" in step)


def script_lines(job):
    """The lines of a job's emulator step, as the action runs them."""
    step = emulator_step(job)
    return [line.strip() for line in step.split("script: |\n", 1)[1].splitlines() if line.strip()]


L1_WORKFLOW = read(WORKFLOWS, "sdk-l1-validation.yml")
WIRE_LINES = [line[len(LINE_PREFIX):] for line in script_lines(job_text(L1_WORKFLOW, WIRE))]
CHECKED = [m.group(1) for m in cr.CHECK_LINE.finditer(L1_WORKFLOW)]
# The scenarios the workflow has no check line for, so a run skips them with a reason.
UNCHECKED = [f"{sid} {names[0]}" for sid, names in cr.SCENARIOS if not set(names) & set(CHECKED)]
IN_GATE = [f"{sid} {names[0]}" for sid, names in cr.SCENARIOS if set(names) & set(CHECKED)]


class RedactedTests(unittest.TestCase):

    def test_identifier_fields_are_redacted_at_any_depth(self):
        out = rr.redacted({"randomized_bundle_token": "1", "link_data": {"identity_id": "2", "x": {"session_id": 3}},
                           "instrumentation": {"hardware_id": "4"}})
        self.assertEqual(out["randomized_bundle_token"], rr.REDACTED)
        self.assertEqual(out["link_data"]["identity_id"], rr.REDACTED)
        self.assertEqual(out["link_data"]["x"]["session_id"], rr.REDACTED)
        self.assertEqual(out["instrumentation"]["hardware_id"], rr.REDACTED)

    def test_a_field_the_report_does_not_name_is_redacted(self):
        out = rr.redacted({"latest_install_time": 1700000000000, "advertising_ids": {"aaid": "5"}, "brand": "Google",
                           "os": "Android"})
        self.assertEqual(out["latest_install_time"], rr.REDACTED)
        self.assertEqual(out["advertising_ids"], {"aaid": rr.REDACTED})
        self.assertEqual((out["brand"], out["os"]), ("Google", "Android"))

    def test_link_data_shows_whole_apart_from_identifiers(self):
        data = {"+click_timestamp": 1700000000, "+link_click_id": "6", "~id": "7", "identity_id": "8"}
        out = rr.redacted({"link_data": data, "data": dict(data)})
        for key in ("link_data", "data"):
            self.assertEqual(out[key], {"+click_timestamp": 1700000000, "+link_click_id": "6", "~id": "7",
                                        "identity_id": rr.REDACTED})

    def test_request_logs_redact_the_request_and_its_response(self):
        text = "\n".join([
            "posting to https://api2.branch.io/v3/deeplink",
            'Post value = {"randomized_device_token": "9", "os": "Android", "local_ip": "10.0.0.2"}',
            "URL: https://api2.branch.io/v3/deeplink",
            'Server returned: [r1] Status: [200]; Data: {"session_id": "12345", '
            '"data": "{\\"+clicked_branch_link\\":true,\\"identity_id\\":\\"10\\"}"}'])
        [log] = rr.request_logs(text)
        self.assertEqual(log["sent"], {"randomized_device_token": rr.REDACTED, "os": "Android",
                                       "local_ip": rr.REDACTED})
        self.assertEqual(log["status"], "200")
        self.assertEqual(log["received"]["session_id"], rr.REDACTED)
        self.assertEqual(log["received"]["data"], {"+clicked_branch_link": True, "identity_id": rr.REDACTED})


class OverallTests(unittest.TestCase):

    def _results(self, suites=(), scenarios=(), rows=()):
        return {"suites": list(suites), "scenarios": list(scenarios), "tables": [{"title": "t", "rows": list(rows)}]}

    def test_nothing_that_ran_is_not_run(self):
        self.assertEqual(rr.overall(self._results(scenarios=[{"result": "not run"}])), "not run")

    def test_a_failure_anywhere_fails(self):
        self.assertEqual(rr.overall(self._results(suites=[{"result": "pass"}], rows=[{"result": "fail"}])), "fail")

    def test_a_suite_outside_the_gate_is_not_counted(self):
        results = self._results(suites=[{"result": "pass"}, {"result": "fail", "gate": False}])
        self.assertEqual(rr.overall(results), "pass")

    def test_the_reason_shows_only_for_a_scenario_that_did_not_run(self):
        self.assertEqual(rr.result_text({"result": "not run", "reason": "why"}), "not run: why")
        self.assertEqual(rr.result_text({"result": "pass", "reason": "why"}), "pass")


class MarkdownTests(unittest.TestCase):

    def test_the_run_summary_names_each_failing_table_row_and_its_failure(self):
        failed = "FAILED: Expected 1 '/v3/events/open', got 0"
        counts = {"/v3/deeplink": 1}
        results = {
            "title": "t", "scenarios": [],
            "suites": [{"name": "Install-referrer scenarios", "result": "fail", "passed": 1, "failed": 1,
                        "skipped": 0}],
            "tables": [{"title": "Install-referrer scenarios at attribution level NONE", "rows": [
                {"name": "none_referrer_install", "result": "fail", "failures": [failed],
                 "requests": [{"label": "", "counts": counts}]},
                {"name": "none_organic_install", "result": "pass", "failures": [],
                 "requests": [{"label": "", "counts": counts}]}]}],
        }
        md = rr.markdown(results)
        self.assertIn("| `none_referrer_install` | fail | 1 /v3/deeplink |", md)
        self.assertIn("| `none_organic_install` | pass | 1 /v3/deeplink |", md)
        self.assertIn(f"- `none_referrer_install`: {failed}", md)
        # The table is not counted again as a row of the Suites table.
        self.assertEqual(md.count("| Install-referrer scenarios"), 1)


class CollectResultsTests(unittest.TestCase):
    """collect_results.py on a run folder laid out as the workflows' report steps leave it."""

    def _collect(self, files, actions=True, validator_dir=None, app=None):
        run_dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, run_dir)
        for name, text in files.items():
            path = os.path.join(run_dir, name)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w") as f:
                f.write(text)
        env = {k: v for k, v in os.environ.items() if not k.startswith("GITHUB_")}
        if actions:
            env["GITHUB_ACTIONS"] = "true"
        args = ["--validator-dir", validator_dir] if validator_dir else []
        args += ["--app", app] if app else []
        subprocess.run([sys.executable, COLLECT, run_dir] + args, env=env, check=True, capture_output=True)
        with open(os.path.join(run_dir, "results.json")) as f:
            results = json.load(f)
        with open(os.path.join(run_dir, "report.md")) as f:
            return results, f.read()

    @staticmethod
    def _wire_run(job="success", exits=None, validation="0", validated=CHECKED):
        """A wire job's results folder: each line of its emulator step with its exit code (exits, by default 0 for
        every line; a shorter list means the step stopped there), and the validation step's output for each name
        in validated."""
        exits = [0] * len(WIRE_LINES) if exits is None else exits
        validate = "".join(f"::group::{name}\n{PASSED}\n::endgroup::\n" for name in validated)
        return {
            "about.txt": f"started: 2026-12-04T10:00:00Z\njob status: {job}\nfinished: 2026-12-04T10:20:00Z\n",
            f"gate/{WIRE}.lines.tsv": "".join(f"{rc}\t10\t{line}\n" for rc, line in zip(exits, WIRE_LINES)),
            f"gate/{WIRE}.txt": f"emulator: API 30 google_apis x86_64\nvalidator self-tests: {validation}\n"
                                f"validation: {validation}\n",
            f"gate/{WIRE}-validate.log": validate,
        }

    @staticmethod
    def _suite(results, name):
        return next(s for s in results["suites"] if s["name"] == name)

    @staticmethod
    def _scenario(results, name):
        return next(s for s in results["scenarios"] if name in s["names"])

    def test_a_workflow_run_passes_and_says_why_a_scenario_did_not_run(self):
        results, md = self._collect(self._wire_run())
        self.assertEqual(rr.overall(results), "pass")
        self.assertEqual(self._suite(results, "L1 wire gate")["failures"], [])
        self.assertIn("validate-wire-logs: emulator API 30 google_apis x86_64", results["environment"])
        for label in UNCHECKED:
            self.assertEqual(self._scenario(results, label.split()[1])["reason"], cr.NOT_IN_WORKFLOW)
            self.assertIn(f"not run: {cr.NOT_IN_WORKFLOW}", md)

    def test_the_emulator_step_stopped_at_a_failed_line(self):
        results, _ = self._collect(self._wire_run(job="failure", exits=[0, 0, 0, 1], validation="", validated=[]))
        gate = self._suite(results, "L1 wire gate")
        self.assertEqual(gate["result"], "fail")
        stopped = self._scenario(results, "cold_https")
        self.assertEqual(stopped["result"], "fail")
        self.assertTrue(stopped["failures"][0].startswith("line 4 of the emulator step exited 1: "), stopped)
        self.assertIn("not validated: the validation step did not run", self._scenario(results, "organic_open")["failures"])
        [failure] = gate["failures"]
        self.assertTrue(failure.startswith("A step failed, and these did not run: C2 cold_uriScheme, W1 "), failure)
        self.assertNotIn("Workflow job", [s["name"] for s in results["suites"]])

    def test_a_job_cancelled_before_the_emulator_step_fails_its_gate(self):
        results, md = self._collect(self._wire_run(job="cancelled", exits=[], validation="", validated=[]))
        [failure] = self._suite(results, "L1 wire gate")["failures"]
        self.assertEqual(failure, "The job was cancelled, and these did not run: " + ", ".join(IN_GATE))
        self.assertIn("**FAIL**.", md)

    def test_a_scenario_whose_line_ran_but_was_not_validated_fails(self):
        results, _ = self._collect(self._wire_run(job="failure", validation="", validated=[]))
        self.assertEqual(self._scenario(results, "organic_open")["failures"],
                         ["not validated: the validation step did not run"])
        self.assertEqual(self._suite(results, "L1 wire gate")["failures"], [])

    def test_a_job_that_failed_outside_the_report_never_reports_pass(self):
        results, md = self._collect(self._wire_run(job="failure"))
        self.assertEqual(rr.overall(results), "fail")
        self.assertEqual(self._suite(results, "Workflow job")["failures"],
                         ["A step this report does not cover failed; see the job's log."])
        self.assertIn("**FAIL**.", md)

    def test_a_referrer_scenario_that_was_not_validated_fails_the_gate(self):
        names = ["none_referrer_install", "none_organic_install"]
        results, _ = self._collect({
            "about.txt": "job status: success\n",
            f"gate/{REFERRER}.lines.tsv": "0\t5\tadb install a\n0\t5\tadb install b\n1\t300\t./scripts/run.sh\n",
            f"gate/{REFERRER}.txt": "emulator: API 34 default x86_64\nvalidator self-tests: 0\nvalidation: 1\n",
            f"gate/{REFERRER}.scenarios.txt": "\n".join(names) + "\n",
            "gate/tmp/l1-referrer-results.txt": "none_referrer_install pass\n",
        })
        gate = self._suite(results, "Install-referrer scenarios")
        self.assertEqual(gate["result"], "fail")
        self.assertEqual(gate["failures"], ["These did not run: none_organic_install"])
        self.assertEqual((gate["passed"], gate["failed"]), (1, 1))
        rows = {row["name"]: row["result"] for row in results["tables"][0]["rows"]}
        self.assertEqual(rows, {"none_referrer_install": "pass", "none_organic_install": "not run"})

    def _raising_validator(self, capture):
        """A scripts folder whose validate_l1_logs.py is the real one, except that parse_branch_logs raises for the
        capture named capture, beside a link to this repo's workflows, which collect_results.py reads."""
        root = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, root)
        os.makedirs(os.path.join(root, "scripts"))
        os.makedirs(os.path.join(root, ".github"))
        os.symlink(WORKFLOWS, os.path.join(root, ".github", "workflows"))
        with open(os.path.join(root, "scripts", "validate_l1_logs.py"), "w") as f:
            f.write(f"""import importlib.util
import sys
sys.path.insert(0, {THIS_DIR!r})
_spec = importlib.util.spec_from_file_location("real_validator", {os.path.join(THIS_DIR, "validate_l1_logs.py")!r})
_real = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(_real)
globals().update({{k: v for k, v in vars(_real).items() if not k.startswith("__")}})


def parse_branch_logs(path):
    if path.endswith({capture!r}):
        raise ValueError("a truncated log line")
    return _real.parse_branch_logs(path)
""")
        return os.path.join(root, "scripts")

    def test_a_scenario_the_report_cannot_read_fails_and_the_rest_of_the_report_still_builds(self):
        broken, other = CHECKED[0], CHECKED[1]
        files = self._wire_run()
        files.update({f"gate/{WIRE}/wire-{broken}.txt": "", f"gate/{WIRE}/wire-{other}.txt": ""})
        results, md = self._collect(files, validator_dir=self._raising_validator(f"wire-{broken}.txt"))
        scenario = self._scenario(results, broken)
        self.assertEqual(scenario["result"], "fail")
        self.assertIn("the report could not read this: ValueError: a truncated log line",
                      [f.split(": ", 1)[-1] if f.startswith(broken + ": ") else f for f in scenario["failures"]])
        self.assertEqual(len(results["scenarios"]), len(cr.SCENARIOS))
        self.assertEqual(self._suite(results, "L1 wire gate")["result"], "fail")
        self.assertIn("**FAIL**", md)
        self.assertIn("a truncated log line", md)

    def test_a_truncated_junit_file_fails_its_suite_and_the_rest_of_the_report_still_builds(self):
        files = {"about.txt": "job status: success\n",
                 "STEPS.txt": "JVM unit tests (:Branch-SDK:testDebugUnitTest)\trc=0\t5s\tthe job log\n",
                 "jvm-xml/TEST-io.branch.SomeTest.xml": '<?xml version="1.0"?><testsuite tests="3"'}
        results, md = self._collect(files)
        suite = self._suite(results, "JVM unit tests")
        self.assertEqual(suite["result"], "fail")
        self.assertTrue(suite["failures"][0].startswith("the report could not read this: ParseError"), suite)
        self.assertIn("**FAIL**", md)

    def test_unit_tests_that_left_no_results_fail(self):
        results, md = self._collect({
            "about.txt": "job status: failure\n",
            "STEPS.txt": "JVM unit tests (:Branch-SDK:testDebugUnitTest)\trc=1\t0s\tthe job log\n"})
        suite = self._suite(results, "JVM unit tests")
        self.assertEqual((suite["result"], suite["failures"]), ("fail", ["no test results; see the job log"]))
        self.assertNotIn("Workflow job", [s["name"] for s in results["suites"]])
        self.assertIn("**FAIL**. JVM unit tests: fail.", md)

    def test_a_workflow_run_links_only_to_the_report_it_uploads(self):
        xml = ('<testsuite name="s" tests="2" failures="0" errors="0" skipped="0">'
               '<testcase classname="c" name="a"/><testcase classname="c" name="b"/></testsuite>')
        files = dict(self._wire_run(), **{"jvm-xml/TEST-s.xml": xml, "jvm-report/index.html": "<html></html>",
                                          f"gate/{WIRE}-validator-tests.log": "Ran 3 tests in 0.1s\n\nOK\n",
                                          "STEPS.txt": "JVM unit tests (:Branch-SDK:testDebugUnitTest)\trc=0\t0s\tx\n"})
        results, _ = self._collect(files)
        self.assertEqual(self._suite(results, "JVM unit tests")["report"]["href"], os.path.join("jvm-report", "index.html"))
        self.assertNotIn("report", self._suite(results, "L1 validator self-tests"))
        self.assertTrue(all(not s["evidence"] for s in results["scenarios"]))

    BLS_NAMES = ("organic_install", "organic_open", "cold_uriScheme", "warm_uriScheme", "cold_https",
                 "warm_https_onNewIntent", "hot_https_foreground", "hot_uriScheme", "no_stickiness",
                 "late_duplicate_intent", "late_duplicate_intent_uri_call", "link_generation",
                 "cold_firstInstall", "no_stickiness_none", "attribution_none")
    # The scenarios whose links carry the run id, which run_l1_bls.sh writes a run id file for.
    BLS_LINKS = ("warm_uriScheme", "cold_https", "warm_https_onNewIntent", "hot_https_foreground",
                 "no_stickiness", "late_duplicate_intent", "late_duplicate_intent_uri_call", "link_generation",
                 "cold_firstInstall", "no_stickiness_none", "attribution_none")

    @classmethod
    def _bls_run(cls, names=BLS_NAMES, validated=None, run_id="fixture-run"):
        """A run of scripts/run_l1_bls.sh: each scenario's capture, from its fixture less the requests the
        TestBed sends itself, a line per scenario, the run id file of each scenario that opens a link made for
        the run, and the validation step's output for each name in validated (default: names). The fixtures'
        links carry l1_run_id fixture-run."""
        from l1_fixtures import SCENARIO_FIXTURES, fixture_path
        from scenario_contracts import APP_TRAFFIC
        validated = names if validated is None else validated
        files = {
            "about.txt": "started: 2026-12-18T10:00:00Z\nfinished: 2026-12-18T10:02:00Z\n",
            f"gate/{cr.BLS_JOB}.lines.tsv": "".join(f"0\t20\tSCENARIO={n} adb steps\n" for n in names),
            f"gate/{cr.BLS_JOB}.txt": "emulator: bnc_api30_gapis\nvalidator self-tests: 0\nvalidation: 0\n",
            f"gate/{cr.BLS_JOB}-validate.log": "".join(f"::group::{n}\n{PASSED}\n::endgroup::\n" for n in validated),
        }
        for name in names:
            kept, skip = [], False
            for line in read(fixture_path(SCENARIO_FIXTURES[name])).splitlines():
                if line.startswith("posting to "):
                    skip = line.endswith(APP_TRAFFIC)
                elif not line.startswith("Post value"):
                    skip = False
                if not skip:
                    kept.append(line + "\n")
            files[f"gate/{cr.BLS_JOB}/wire-{name}.txt"] = "".join(kept)
            if name in cls.BLS_LINKS:
                files[f"gate/{cr.BLS_JOB}/wire-{name}.txt.run_id"] = run_id + "\n"
        return files

    def test_a_bls_run_reports_its_scenarios_against_the_bls_contracts(self):
        results, md = self._collect(self._bls_run(), actions=False, app="bls")
        self.assertEqual(rr.overall(results), "pass")
        self.assertEqual([(s["id"], s["result"]) for s in results["scenarios"]],
                         [(sid, "pass") for sid, _ in cr.SCENARIOS])
        names = {s["id"]: s["names"] for s in results["scenarios"]}
        self.assertEqual(names["N1"], ["organic_install", "organic_open"])
        self.assertEqual(names["C3"], ["cold_firstInstall", "link_generation"])
        self.assertEqual(names["N4"], ["late_duplicate_intent", "late_duplicate_intent_uri_call"])
        gate = self._suite(results, "L1 wire contracts on Branch Link Simulator")
        self.assertEqual((gate["result"], gate["detail"]), ("pass", "scripts/run_l1_bls.sh"))
        warm = self._scenario(results, "warm_uriScheme")
        self.assertEqual(warm["requests"][0]["counts"], {"/v1/url": 1, "/v3/deeplink": 2, "/v3/events/open": 2})
        self.assertEqual([r for r in warm["wire"][0]["rows"] if r.get("result") == "fail"], [])
        self.assertIn("validate-bls: emulator bnc_api30_gapis", results["environment"])
        self.assertEqual(results["title"], "Android SDK on Branch Link Simulator")
        self.assertNotIn("L1 wire gate", [s["name"] for s in results["suites"]])

    def test_a_bls_link_scenario_with_a_marker_is_checked_against_the_run_id(self):
        results, _ = self._collect(self._bls_run(), actions=False, app="bls")
        for name in ("cold_https", "cold_firstInstall"):
            with self.subTest(name=name):
                scenario = self._scenario(results, name)
                prefix = f"{name}: " if len(scenario["names"]) > 1 else ""
                self.assertIn(prefix + "its links carry this run's l1_run_id", scenario["asserts"])
                markers = [r for r in scenario["wire"][0]["rows"] if r["expected"].startswith("l1_run_id=")]
                self.assertEqual([(r["expected"], r["result"]) for r in markers],
                                 [(f"l1_run_id=fixture-run, l1_scenario={name}", "pass")] * 2)
        # Its run id file is there, but the validator has no marker for it, so nothing checks the run id.
        warm = self._scenario(results, "warm_https_onNewIntent")
        self.assertNotIn("its links carry this run's l1_run_id", warm["asserts"])

    def test_a_bls_scenario_left_out_of_the_run_says_so(self):
        results, _ = self._collect(self._bls_run(names=self.BLS_NAMES[:4]), actions=False, app="bls")
        self.assertEqual(rr.overall(results), "pass")
        ran = sorted(s["id"] for s in results["scenarios"] if s["result"] != "not run")
        self.assertEqual(ran, ["C2", "N1", "W2"])
        for item in results["scenarios"]:
            if item["id"] not in ran:
                self.assertEqual(item["reason"], cr.BLS_NOT_RUN, item["id"])

    def test_a_bls_capture_from_another_runs_link_fails_the_marker_rows(self):
        results, _ = self._collect(self._bls_run(run_id="another-run"), actions=False, app="bls")
        rows = self._scenario(results, "cold_https")["wire"][0]["rows"]
        markers = [r for r in rows if r["expected"].startswith("l1_run_id=")]
        self.assertEqual([r["result"] for r in markers], ["fail", "fail"])

    def test_a_bls_scenario_that_was_not_validated_fails(self):
        results, _ = self._collect(self._bls_run(validated=self.BLS_NAMES[:3]), actions=False, app="bls")
        self.assertEqual(rr.overall(results), "fail")
        self.assertIn("the validation step has no output for it", self._scenario(results, "warm_uriScheme")["failures"])

    def test_a_run_with_no_results_says_so(self):
        _, md = self._collect({}, actions=False)
        self.assertIn("**NOT RUN**. No test results were found in this run.", md)
        self.assertNotIn("## Suites", md)


class L1LineTests(unittest.TestCase):
    """scripts/l1_line.sh, with an adb on PATH that reports activity as the resumed one and prints a PNG header
    for a screen capture."""

    def _run(self, *args, results=True, activity="com.android.launcher3/.Launcher"):
        folder = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, folder)
        bin_dir = os.path.join(folder, "bin")
        os.makedirs(bin_dir)
        with open(os.path.join(bin_dir, "adb"), "w") as f:
            f.write('#!/bin/sh\ncase "$*" in\n'
                    f'  "shell dumpsys activity activities") echo "  ResumedActivity: ActivityRecord{{1 u0 {activity} t1}}" ;;\n'
                    "  \"exec-out screencap -p\") printf '\\211PNG\\r\\n\\032\\n' ;;\nesac\n")
        os.chmod(os.path.join(bin_dir, "adb"), 0o755)
        env = {k: v for k, v in os.environ.items() if k != "L1_RESULTS"}
        env["PATH"] = bin_dir + os.pathsep + env["PATH"]
        if results:
            env["L1_RESULTS"] = os.path.join(folder, "results")
        rc = subprocess.run([L1_LINE, *args], env=env, capture_output=True).returncode
        path = os.path.join(folder, "results", "lines.tsv")
        shots = os.path.join(folder, "results", "screenshots")
        self.shots = sorted(os.listdir(shots)) if os.path.isdir(shots) else []
        return rc, read(path) if os.path.exists(path) else None

    def test_a_scenario_line_keeps_the_testbed_screen(self):
        rc, _ = self._run("OUTPUT_LOG=wire-organic_open.txt", "true",
                          activity="io.branch.branchandroidtestbed/.MainActivity")
        self.assertEqual((rc, self.shots), (0, ["organic_open.png"]))

    def test_no_screenshot_when_the_testbed_is_not_in_front(self):
        rc, _ = self._run("COLD_SCENARIO=cold_https", "true")
        self.assertEqual((rc, self.shots), (0, []))

    def test_it_exits_with_the_line_and_records_it(self):
        rc, tsv = self._run("sh", "-c", "exit 3")
        self.assertEqual(rc, 3)
        self.assertRegex(tsv, r"^3\t\d+\tsh -c exit 3\n$")

    def test_the_names_before_the_command_set_its_environment(self):
        rc, tsv = self._run("L1_TEST_VALUE=a b", "sh", "-c", 'test "$L1_TEST_VALUE" = "a b"')
        self.assertEqual(rc, 0)
        self.assertTrue(tsv.startswith("0\t"), tsv)

    def test_without_l1_results_it_only_runs_the_line(self):
        rc, tsv = self._run("sh", "-c", "exit 2", results=False)
        self.assertEqual((rc, tsv), (2, None))


class ReportStepWiringTests(unittest.TestCase):
    """The report steps must say how the job ended, without changing how it ends, and read what the steps before
    them wrote."""

    JOBS = {WIRE: "API 30 google_apis x86_64", REFERRER: "API 34 default x86_64"}

    def test_every_emulator_line_runs_through_l1_line(self):
        for job in self.JOBS:
            text = job_text(L1_WORKFLOW, job)
            self.assertIn("L1_RESULTS: ${{ runner.temp }}/l1-lines", emulator_step(text), job)
            for line in script_lines(text):
                self.assertTrue(line.startswith(LINE_PREFIX), f"{job}: {line}")

    def test_each_report_step_writes_the_job_status_and_cannot_fail_the_job(self):
        steps = [(job, step_text(job_text(L1_WORKFLOW, job), "Report the results")) for job in self.JOBS]
        steps.append(("unit-tests.yml", step_text(read(WORKFLOWS, "unit-tests.yml"), "Report the results")))
        for name, step in steps:
            self.assertIn('echo "job status: ${{ job.status }}"', step, name)
            self.assertIn("continue-on-error: true", step, name)

    def test_a_report_step_that_failed_still_leaves_a_line_in_the_run_summary(self):
        name = 'Write to the run summary that "Report the results" failed'
        steps = [(job, step_text(job_text(L1_WORKFLOW, job), name)) for job in self.JOBS]
        steps.append(("unit-tests.yml", step_text(read(WORKFLOWS, "unit-tests.yml"), name)))
        for job, step in steps:
            self.assertIn("steps.report.outcome == 'failure'", step, job)
            self.assertIn('>> "$GITHUB_STEP_SUMMARY"', step, job)

    def test_no_command_in_a_report_step_can_end_it_before_the_report(self):
        steps = [(job, step_text(job_text(L1_WORKFLOW, job), "Report the results")) for job in self.JOBS]
        steps.append(("unit-tests.yml", step_text(read(WORKFLOWS, "unit-tests.yml"), "Report the results")))
        # Each cp, sed or ./scripts/ command anywhere on a line, such as in an if's body, up to the next ";".
        command = re.compile(r"(?:^|[;&|(]|\bthen|\bdo)\s*((?:cp |sed |\./scripts/)[^;\n]*)", re.M)
        for job, step in steps:
            commands = [m[1] for m in command.finditer(step.split("python3 scripts/collect_results.py", 1)[0])]
            self.assertTrue(commands, job)
            for c in commands:
                self.assertTrue(c.rstrip().endswith("|| true"), (job, c))

    def test_the_report_names_the_emulator_the_job_starts(self):
        for job, emulator in self.JOBS.items():
            text = job_text(L1_WORKFLOW, job)
            step = emulator_step(text)
            api, target, arch = (re.search(rf"{key}: (\S+)", step)[1] for key in ("api-level", "target", "arch"))
            self.assertEqual(emulator, f"API {api} {target} {arch}", job)
            self.assertIn(f'echo "emulator: {emulator}"', step_text(text, "Report the results"), job)

    def test_the_self_tests_and_validation_write_where_collect_results_reads(self):
        for job in self.JOBS:
            text = job_text(L1_WORKFLOW, job)
            self.assertIn(f'tee "$RUNNER_TEMP/l1-results/gate/{job}-validator-tests.log"', text, job)
            self.assertIn(f'validate_log="$RUNNER_TEMP/l1-results/gate/{job}-validate.log"', text, job)
            self.assertRegex(text, r'echo "::group::\$\w+" \| tee -a "\$validate_log"', job)
            self.assertIn('echo "::endgroup::" | tee -a "$validate_log"', text, job)

    def test_the_l1_report_uploads_skip_a_fork_pull_request(self):
        for job in self.JOBS:
            step = step_text(job_text(L1_WORKFLOW, job), "Upload the report")
            self.assertIn("github.event.pull_request.head.repo.full_name == github.repository", step, job)

    def test_a_failed_report_upload_cannot_fail_the_job(self):
        steps = [(job, step_text(job_text(L1_WORKFLOW, job), "Upload the report")) for job in self.JOBS]
        steps.append(("unit-tests.yml", step_text(read(WORKFLOWS, "unit-tests.yml"), "Save test report")))
        for job, step in steps:
            self.assertIn("continue-on-error: true", step, job)


if __name__ == "__main__":
    unittest.main()
