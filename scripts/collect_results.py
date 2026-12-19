#!/usr/bin/env python3
"""Collects one run of the Android SDK's test automation into a results file and report pages.

Reads a run folder, writes <run dir>/results.json in the format results_report.py describes, and
renders it as <out>.html and <out>.md. Only the suites the folder has outputs for are reported. In a
GitHub Actions job, the commit, branch, workflow name and run page come from the job's environment.

The run folder holds any of:
  about.txt          "key: value" lines: worktree, head, tree, java, host, started, finished, job status (the
                     workflow job's status when its report step ran)
  STEPS.txt          one line per step: "<name><TAB>rc=<exit code><TAB><seconds>s<TAB><output file>"
  jvm-xml/           the JUnit XML of :Branch-SDK:testDebugUnitTest, and jvm-report/ Gradle's own report
  instrumented-xml/  the same for :Branch-SDK:connectedDebugAndroidTest, with instrumented-report/
  gate/              the jobs of .github/workflows/sdk-l1-validation.yml, run locally or by the workflow:
    results.json                each job's emulator, the exit code and time of each line of its emulator
                                step, and the exit codes of its self-test, validation and summary steps
    <job>.lines.tsv             instead of results.json, in a workflow run: what scripts/l1_line.sh wrote for
                                each line of the job's emulator step that ran
    <job>.txt                   with <job>.lines.tsv: "key: value" lines of the job's emulator and the exit
                                codes of its validator self-tests and validation steps, empty for a step that
                                did not run
    <job>.scenarios.txt         optional: the scenarios the job must validate, one per line
    <job>/wire-*.txt            the job's captures, with their .run_id and .click_id files
    <job>/screenshots/<name>.png optional: the emulator's screen at the end of the scenario named <name>
    <job>-line<N>.log           the output of line N of the job's emulator step
    <job>-validator-tests.log   the output of the job's validator self-test step
    <job>-validate.log          the output of the job's validation step, one ::group:: per scenario
    tmp/l1-referrer-results.txt the install-referrer job's "<scenario> pass|fail" lines

A scenario the workflow does not validate shows as not run with that reason. Any other scenario of the L1 wire
gate, or install-referrer scenario, that did not run fails its gate.

Usage: python3 scripts/collect_results.py <run dir> [--validator-dir DIR] [--rerun DIR] [--app APP] [--out BASE]
  --validator-dir  scripts folder of the tested tree, whose validate_l1_logs.py holds the contracts the
                   run was checked against, next to its .github folder (default: this folder)
  --rerun          a gate folder, laid out as gate/ is, from running jobs again on the same build; for each job
                   it ran, its attempt replaces the earlier one, and a scenario that failed only earlier is
                   reported as flaky. May be given more than once, oldest first.
  --app            testbed (default), or bls for a run of scripts/run_l1_bls.sh: its gate/validate-bls job fills
                   the scenarios, each judged with validate_l1_logs.py's contract for that app
  --out            output base path (default: <run dir>/report)
"""
import argparse
import contextlib
import glob
import importlib.util
import io
import json
import os
import re
import sys
import xml.etree.ElementTree as ElementTree
from datetime import datetime, timezone

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import results_report  # noqa: E402

WIRE_JOB, REFERRER_JOB = "validate-wire-logs", "validate-referrer-scenarios"
VERDICT = re.compile(r"^--- VALIDATION (PASSED|FAILED)(?: \((\d+)/(\d+) requests valid\))? ---", re.M)
CHECK_LINE = re.compile(r"^\s*check (\S+) (wire-\S+)(?: (wire-\S+))?\s*$", re.M)
SCENARIOS = [
    ("C1", ["cold_https"]), ("C2", ["cold_uriScheme"]), ("C3", ["cold_firstInstall", "link_generation"]),
    ("W1", ["warm_https_onNewIntent"]), ("W2", ["warm_uriScheme"]), ("H1", ["hot_https_foreground"]),
    ("H2", ["hot_uriScheme"]), ("N1", ["organic_open"]), ("N2", ["no_stickiness", "no_stickiness_none"]),
    ("N3", ["attribution_none"]), ("N4", ["late_duplicate_intent", "late_duplicate_intent_uri_call"]),
]
BLS_JOB = "validate-bls"
# The test plan as scripts/run_l1_bls.sh runs it on Branch Link Simulator. organic_install, the first launch, has
# no id of its own and shows with N1. The script has steps for every name, and gives each one it runs a line even
# when it fails, so one that did not run was left out of the run's SCENARIOS.
BLS_NAMES = {"N1": ["organic_install", "organic_open"]}
BLS_SCENARIOS = [(sid, BLS_NAMES.get(sid, names)) for sid, names in SCENARIOS]
BLS_NOT_RUN = "this run's SCENARIOS left it out"
# --app: the gate job whose captures fill the scenarios, those scenarios, and the gate suite's name and detail.
APPS = {
    "testbed": (WIRE_JOB, SCENARIOS, "L1 wire gate", f"sdk-l1-validation.yml, job {WIRE_JOB}"),
    "bls": (BLS_JOB, BLS_SCENARIOS, "L1 wire contracts on Branch Link Simulator", "scripts/run_l1_bls.sh"),
}
# Why a scenario that sdk-l1-validation.yml has no check line for did not run.
NOT_IN_WORKFLOW = "sdk-l1-validation.yml does not run it"
# The start of a gate's failure line for what did not run, by the job's status.
NOT_RAN = {"cancelled": "The job was cancelled, and these did not run", "failure": "A step failed, and these did not run"}
# The failure line for a job that did not succeed when nothing in the report failed, by the job's status.
JOB_FAILED = {"cancelled": "The job was cancelled before every step ran.",
              "failure": "A step this report does not cover failed; see the job's log."}


def read(path):
    """The text of a file, or "" when it cannot be read."""
    try:
        with open(path, errors="replace") as f:
            return f.read()
    except OSError:
        return ""


def unreadable(error):
    """The failure line for a part of the run the report could not read, which fails that part."""
    return f"the report could not read this: {type(error).__name__}: {error}"


def load_validator(scripts_dir):
    """Imports validate_l1_logs.py from scripts_dir."""
    sys.path.insert(0, scripts_dir)
    spec = importlib.util.spec_from_file_location("validate_l1_logs", os.path.join(scripts_dir, "validate_l1_logs.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def key_values(text):
    """{key: value} from "key: value" lines; the first of a repeated key wins."""
    out = {}
    for line in text.splitlines():
        key, sep, value = line.partition(":")
        if sep:
            out.setdefault(key.strip(), value.strip())
    return out


def gate_jobs(gate_dir):
    """{job name: job} of a gate folder, from its results.json, or else from each <job>.lines.tsv and <job>.txt a
    workflow's report step wrote, in the same shape."""
    saved = read(os.path.join(gate_dir, "results.json"))
    if saved:
        return json.loads(saved).get("jobs", {})
    jobs = {}
    for path in sorted(glob.glob(os.path.join(gate_dir, "*.lines.tsv"))):
        name = os.path.basename(path)[:-len(".lines.tsv")]
        info = key_values(read(os.path.join(gate_dir, f"{name}.txt")))
        job = {"device": {"avd": info.get("emulator", "")}, "lines": []}
        for line in read(path).splitlines():
            parts = line.split("\t", 2)
            if len(parts) == 3:
                job["lines"].append({"line": parts[2], "exit": int(parts[0]), "seconds": int(parts[1])})
        for key, field in (("validator self-tests", "validator_tests_exit"), ("validation", "validate_exit")):
            if info.get(key, "").isdigit():
                job[field] = int(info[key])
        jobs[name] = job
    return jobs


def validation_blocks(text):
    """{scenario: lines} from a validation step's output, split on its ::group:: lines."""
    blocks, current = {}, None
    for line in text.splitlines():
        if line.startswith("::group::"):
            current = line[len("::group::"):].strip()
            blocks[current] = []
        elif line.startswith("::endgroup::"):
            current = None
        elif current:
            blocks[current].append(line)
    return blocks


def verdict(lines):
    """(result, check, failures) from one scenario's validator output."""
    text = "\n".join(lines)
    m = VERDICT.search(text)
    failures = [line for line in lines if line.startswith("FAILED")]
    if m and m.group(1) == "PASSED" and not failures:
        return "pass", f"validate_l1_logs.py: {m.group(2)} of {m.group(3)} requests valid", []
    return "fail", None, failures[:4] or ["validate_l1_logs.py gave no verdict"]


def parsed(validator, path):
    """A capture's requests, with retries collapsed as the validator collapses them; None when it is missing."""
    if not os.path.exists(path):
        return None
    with contextlib.redirect_stdout(io.StringIO()):
        entries = validator.parse_branch_logs(path) or []
    collapse = getattr(validator, "collapse_retries", None)
    return collapse(entries) if collapse else entries


def request_counts(validator, path):
    """Requests per endpoint in a capture, or None when it is missing."""
    entries = parsed(validator, path)
    if entries is None:
        return None
    counts = {}
    for entry in entries:
        counts[entry["uri"]] = counts.get(entry["uri"], 0) + 1
    return counts


def marker_rows(validator, name, path, contract, run_id):
    """The checks of the scenario's link marker that validate_l1_logs.py makes: that the app's resolved link
    params carry it, and, when the contract wants link_data on an open, that an open's link_data does."""
    marker = validator.marker_for(name, run_id) if hasattr(validator, "marker_for") else None
    if not marker:
        return []
    expected = ", ".join(f"{key}={value}" for key, value in sorted(marker.items()))
    with contextlib.redirect_stdout(io.StringIO()):
        errors = validator.assert_resolved(validator.parse_resolved_params(path), marker)
    rows = [{"request": "All requests", "check": "The link params the app received", "expected": expected,
             "actual": "carry it" if not errors else errors[0], "result": "fail" if errors else "pass"}]
    if getattr(validator, "_requires_open_link", lambda c: False)(contract):
        errors = validator.assert_open_link(parsed(validator, path) or [], marker)
        rows.append({"request": "All requests", "check": "link_data of a /v3/events/open", "expected": expected,
                     "actual": "carries it" if not errors else errors[0], "result": "fail" if errors else "pass"})
    return rows


def line_for(job, name):
    """(line number, line) of the job's emulator step line that makes the scenario's capture."""
    pattern = re.compile(rf"(OUTPUT_LOG=wire-{re.escape(name)}\.txt|LINK_LOG=wire-{re.escape(name)}\.txt|"
                         rf"SCENARIO={re.escape(name)})(\s|$)")
    for n, line in enumerate(job.get("lines", []), start=1):
        if pattern.search(line["line"]):
            return n, line
    return None, None


def junit(folder):
    """Counts and failing test names from a folder of JUnit XML files, or None when there are none."""
    paths = sorted(glob.glob(os.path.join(folder, "*.xml")))
    if not paths:
        return None
    tests = failures = errors = skipped = 0
    failed = []
    for path in paths:
        root = ElementTree.parse(path).getroot()
        for suite in [root] if root.tag == "testsuite" else root.iter("testsuite"):
            tests += int(suite.get("tests", 0))
            failures += int(suite.get("failures", 0))
            errors += int(suite.get("errors", 0))
            skipped += int(suite.get("skipped", 0))
            for case in suite.iter("testcase"):
                if case.find("failure") is not None or case.find("error") is not None:
                    failed.append(f"{case.get('classname')}.{case.get('name')}")
    return {"passed": tests - failures - errors - skipped, "failed": failures + errors, "skipped": skipped,
            "failures": failed[:10]}


def first_index(folder):
    """The index.html nearest the top of folder, or None."""
    found = sorted(glob.glob(os.path.join(folder, "**", "index.html"), recursive=True), key=lambda p: p.count(os.sep))
    return found[0] if found else None


def gradle_suite(run_dir, name, kind, xml_dir, report_dir, step, detail):
    """A suite's counts from its JUnit XML, with a link to Gradle's own report."""
    suite = {"name": name, "kind": kind, "detail": detail, "seconds": step["seconds"] if step else None}
    try:
        counts = junit(os.path.join(run_dir, xml_dir))
    except Exception as error:  # a truncated JUnit XML file fails the suite, and the rest of the report still builds
        suite.update(result="fail", passed=None, failures=[unreadable(error)])
        return suite
    if counts is None:
        suite.update(result="not run" if not step else "fail", passed=None,
                     failures=[f"no test results; see {step['log']}"] if step else [])
        return suite
    suite.update(counts, result="fail" if counts["failed"] or (step and step["rc"] != "0") else "pass")
    index = first_index(os.path.join(run_dir, report_dir))
    if index:
        suite["report"] = {"label": "Gradle test report", "href": os.path.relpath(index, run_dir)}
    return suite


def unittest_suite(run_dir, log, exit_code=None):
    """The validator self-tests' counts, from the output of python3 -m unittest in the file named log, relative to
    run_dir; exit_code is the step's exit code, or None when it is not known."""
    text = read(os.path.join(run_dir, log)) if log else ""
    ran = re.search(r"^Ran (\d+) tests?", text, re.M)
    if not ran:
        if exit_code:
            return {"name": "L1 validator self-tests", "kind": "Self-tests", "result": "fail", "passed": None,
                    "failures": [f"python3 -m unittest exited {exit_code} before it ran the tests; see the job's log"]}
        return {"name": "L1 validator self-tests", "kind": "Self-tests", "result": "not run", "passed": None}
    total = int(ran.group(1))
    bad = re.search(r"^FAILED \((.*)\)", text, re.M)
    failed = sum(int(n) for n in re.findall(r"(?:failures|errors)=(\d+)", bad.group(1))) if bad else 0
    skipped = sum(int(n) for n in re.findall(r"skipped=(\d+)", text))
    return {"name": "L1 validator self-tests", "kind": "Self-tests", "result": "fail" if bad else "pass",
            "passed": total - failed - skipped, "failed": failed, "skipped": skipped,
            "detail": "sdk-l1-validation.yml · python3 -m unittest discover -s scripts",
            "report": {"label": "unittest output", "href": log}}


def main():
    parser = argparse.ArgumentParser(description="Collect a run of the Android SDK's test automation.")
    parser.add_argument("run_dir")
    parser.add_argument("--validator-dir", default=HERE)
    parser.add_argument("--out")
    parser.add_argument("--app", default="testbed", choices=sorted(APPS))
    parser.add_argument("--rerun", action="append", default=[],
                        help="a gate folder from running jobs again on the same build; it replaces the earlier "
                             "attempt of each job it ran, and what failed only before is reported as flaky")
    args = parser.parse_args()
    run_dir = os.path.abspath(args.run_dir)
    scripts_dir = os.path.abspath(args.validator_dir)
    validator = load_validator(scripts_dir)
    info = key_values(read(os.path.join(run_dir, "about.txt")))
    attempts = {}  # job name: [(gate folder, job)], oldest first
    for gate_dir in [os.path.join(run_dir, "gate")] + [os.path.abspath(d) for d in args.rerun]:
        for job_name, job in gate_jobs(gate_dir).items():
            attempts.setdefault(job_name, []).append((gate_dir, job))
    jobs = {name: runs[-1][1] for name, runs in attempts.items()}
    job_dir = {name: runs[-1][0] for name, runs in attempts.items()}
    rel = lambda path: os.path.relpath(path, run_dir)  # noqa: E731
    steps = []
    for line in read(os.path.join(run_dir, "STEPS.txt")).splitlines():
        parts = line.split("\t")
        if len(parts) == 4:
            steps.append({"name": parts[0], "rc": parts[1][len("rc="):], "seconds": int(parts[2].rstrip("s")), "log": parts[3]})
    step_named = {s["name"].split(" (")[0]: s for s in steps}

    # Which captures the workflow validates, and which of them must carry a run id, from its own check lines.
    wire_job, plan, gate_name, gate_detail = APPS[args.app]
    workflow = read(os.path.join(os.path.dirname(scripts_dir), ".github", "workflows", "sdk-l1-validation.yml"))
    checked = {m.group(1): m.group(3) for m in CHECK_LINE.finditer(workflow)} if args.app == "testbed" else {}
    wire = jobs.get(wire_job, {})
    wire_dir = job_dir.get(wire_job, os.path.join(run_dir, "gate"))
    blocks = validation_blocks(read(os.path.join(wire_dir, f"{wire_job}-validate.log")))

    def run_id_file_for(name):
        """The capture's run id file, when its links must carry the run id: from the workflow's check line for the
        TestBed; for another app, wire-<name>.txt.run_id next to the capture, when the scenario has a marker."""
        if args.app == "testbed":
            return checked.get(name)
        candidate = f"wire-{name}.txt.run_id"
        has_marker = hasattr(validator, "marker_for") and validator.marker_for(name)
        return candidate if has_marker and os.path.exists(os.path.join(wire_dir, wire_job, candidate)) else None

    def judge_name(job, name, blocks):
        """(result, checks, failures, (line number, line)) for one scenario name of the wire job."""
        failures, checks = [], []
        n, line = line_for(job, name)
        ran = line is not None
        if line is not None and line["exit"] != 0:
            failures.append(f"line {n} of the emulator step exited {line['exit']}: {line['line'][:120]}")
        if name in blocks:
            ran = True
            result, check, fails = verdict(blocks[name])
            failures += fails
            if check:
                checks.append(check)
        elif ran:
            failures.append("the validation step has no output for it" if job.get("validate_exit") is not None
                            else "not validated: the validation step did not run")
        if not ran:
            return "not run", checks, failures, None
        return ("fail" if failures else "pass"), checks, failures, (n, line)

    scenarios = []
    for sid, names in plan:
        results, checks, failures, requests, asserts, evidence, tables, shots = [], [], [], [], [], [], [], []
        for name in names:
            result, name_checks, name_failures, where = judge_name(wire, name, blocks)
            prefix = f"{name}: " if len(names) > 1 else ""
            checks += [prefix + c for c in name_checks]
            failures += [prefix + f for f in name_failures]
            try:
                capture = rel(os.path.join(wire_dir, wire_job, f"wire-{name}.txt"))
                requests.append({"label": name if len(names) > 1 else "",
                                 "counts": request_counts(validator, os.path.join(run_dir, capture))})
                try:
                    # An older tested tree's contract_for takes the scenario only, so the TestBed's call passes
                    # nothing else.
                    contract = validator.contract_for(name, args.app) if args.app != "testbed" else validator.contract_for(name)
                except Exception:  # a scenario with no contract on the tested tree
                    contract = None
                if contract:
                    asserts += [prefix + a for a in results_report.describe_contract(contract)]
                path = os.path.join(run_dir, capture)
                entries = parsed(validator, path)
                if entries is not None:
                    run_id_file = run_id_file_for(name)
                    run_id = read(os.path.join(wire_dir, wire_job, run_id_file)).strip() if run_id_file else None
                    tables.append({"label": name if len(names) > 1 else "",
                                   "rows": marker_rows(validator, name, path, contract, run_id or None)
                                   + results_report.wire_rows(validator, entries, contract,
                                                              results_report.deeplink_responses(read(path))),
                                   "logs": results_report.request_logs(read(path), collapse=True)})
                shot = os.path.join(wire_dir, wire_job, "screenshots", f"{name}.png")
                if os.path.exists(shot):
                    shots.append({"label": f"The emulator at the end of {name}" if len(names) > 1 else
                                  "The emulator at the end of the scenario", "href": rel(shot)})
                if run_id_file_for(name):
                    asserts.append(f"{prefix}its links carry this run's l1_run_id")
                if os.path.exists(os.path.join(run_dir, capture)):
                    evidence.append({"label": f"{name} capture" if len(names) > 1 else "capture", "href": capture})
                if where:
                    evidence.append({"label": f"line {where[0]} output", "href": rel(os.path.join(wire_dir, f"{wire_job}-line{where[0]}.log"))})
            except Exception as error:  # this name fails, and the rest of the report still builds
                result = "fail"
                failures.append(prefix + unreadable(error))
            results.append(result)
        result = "fail" if "fail" in results else ("not run" if all(r == "not run" for r in results) else "pass")
        if result == "pass" and "not run" in results:
            failures.append("part of the scenario did not run")
            result = "fail"
        reason = ""
        if result == "not run" and args.app == "bls":
            reason = BLS_NOT_RUN
        elif result == "not run" and checked and not any(n in checked for n in names):
            reason = NOT_IN_WORKFLOW
        scenarios.append({"id": sid, "names": names, "result": result, "reason": reason,
                          "requests": requests, "asserts": asserts, "checks": checks, "failures": failures,
                          "evidence": evidence, "wire": tables, "screenshots": shots})

    def referrer_outcomes(gate_dir):
        """{scenario: (result, failures)} of one attempt of the referrer job."""
        found = validation_blocks(read(os.path.join(gate_dir, f"{REFERRER_JOB}-validate.log")))
        out = {}
        for line in read(os.path.join(gate_dir, "tmp", "l1-referrer-results.txt")).splitlines():
            name, _, outcome = line.partition(" ")
            out[name] = ("pass", []) if outcome == "pass" else ("fail", verdict(found.get(name, []))[2])
        return out

    referrer = jobs.get(REFERRER_JOB, {})
    referrer_runs = attempts.get(REFERRER_JOB, [])
    referrer_dir = referrer_runs[-1][0] if referrer_runs else os.path.join(run_dir, "gate")
    earlier = [referrer_outcomes(gate_dir) for gate_dir, _ in referrer_runs[:-1]]
    outcomes = referrer_outcomes(referrer_dir) if referrer_runs else {}
    if referrer_runs:
        for name in read(os.path.join(referrer_dir, f"{REFERRER_JOB}.scenarios.txt")).split():
            outcomes.setdefault(name, ("not run", []))
    referrer_rows, flaky = [], []
    for name, (result, failures) in outcomes.items():
        before = [(n, o[name][1]) for n, o in enumerate(earlier, start=1) if o.get(name, ("pass",))[0] == "fail"]
        if before and result == "pass":
            flaky.append(name)
        try:
            counts = request_counts(validator, os.path.join(referrer_dir, REFERRER_JOB, f"wire-{name}.txt"))
        except Exception as error:  # this scenario fails, and the rest of the report still builds
            counts, result, failures = None, "fail", failures + [unreadable(error)]
        referrer_rows.append({"name": name, "result": result, "failures": failures,
                              "requests": [{"label": "", "counts": counts}]})

    job_status = info.get("job status", "")

    def gate_suite(name, job_name, job, items, labels, **extra):
        """A CI gate suite for one job: fail when a line of its emulator step or its validation failed or did
        not run, when one of its items failed, or when an item labelled in labels did not run with no reason."""
        suite = dict({"name": name, "kind": "CI gate", "passed": None,
                      "detail": f"sdk-l1-validation.yml, job {job_name}"}, **extra)
        if not job:
            return dict(suite, result="not run")
        missing = [label for label, item in zip(labels, items) if item["result"] == "not run" and not item.get("reason")]
        bad = any(line["exit"] != 0 for line in job.get("lines", [])) or job.get("validate_exit") != 0
        suite["result"] = "fail" if bad or missing or any(i["result"] == "fail" for i in items) else "pass"
        suite["failures"] = [f"{NOT_RAN.get(job_status, 'These did not run')}: {', '.join(missing)}"] if missing else []
        return suite

    # A scenario that did not run fails the gate, so it counts with the failed ones.
    rp, rf, rn = results_report.tally(referrer_rows)
    rf += rn
    self_tests_log = next((log for log in (os.path.join(wire_dir, f"{wire_job}-validator-tests.log"),
                                           os.path.join(referrer_dir, f"{REFERRER_JOB}-validator-tests.log"))
                           if os.path.exists(log)), None)
    self_tests_exit = next((job.get("validator_tests_exit") for job in (wire, referrer)
                            if job.get("validator_tests_exit") is not None), None)
    suites = [
        gradle_suite(run_dir, "JVM unit tests", "Unit tests", "jvm-xml", "jvm-report", step_named.get("JVM unit tests"),
                     "unit-tests.yml · :Branch-SDK:testDebugUnitTest"),
        gate_suite(gate_name, wire_job, wire, scenarios, [f"{s['id']} {s['names'][0]}" for s in scenarios],
                   detail=gate_detail),
        gate_suite("Install-referrer scenarios", REFERRER_JOB, referrer, referrer_rows,
                   [row["name"] for row in referrer_rows], passed=rp if referrer_rows else None, failed=rf, skipped=0,
                   detail=f"sdk-l1-validation.yml, job {REFERRER_JOB}"
                          + (f" · attempt {len(referrer_runs)}, after a flaky attempt" if flaky else "")),
        dict(gradle_suite(run_dir, "Instrumented tests", "Instrumented tests", "instrumented-xml", "instrumented-report",
                          step_named.get("Instrumented tests"),
                          "unit-and-instrumented-tests-action.yml · API 21 emulator"),
             gate=False),
        unittest_suite(run_dir, rel(self_tests_log) if self_tests_log else None, self_tests_exit),
    ]
    for suite in suites:
        if args.app == "bls" and suite["kind"] == "Self-tests" and suite.get("detail"):
            suite["detail"] = "scripts/run_l1_bls.sh · python3 -m unittest discover -s scripts"
    suites = [suite for suite in suites if suite["result"] != "not run"]
    kotlin = step_named.get("Build the Kotlin testbed")
    if kotlin:
        suites.append({"name": "Kotlin testbed build", "kind": "Build", "passed": None,
                       "result": "pass" if kotlin["rc"] == "0" else "fail",
                       "detail": "unit-tests.yml · :Branch-SDK-Testbed-Kotlin:assembleDebug"})

    for job_name, runs in attempts.items():
        for k, (gate_dir, job) in enumerate(runs, start=1):
            title = f"{job_name}, attempt {k}" if len(runs) > 1 else job_name
            for n, line in enumerate(job.get("lines", []), start=1):
                steps.append({"name": f"{title}: {line['line'][:140]}", "rc": line["exit"], "seconds": line["seconds"],
                              "log": rel(os.path.join(gate_dir, f"{job_name}-line{n}.log"))})
            for key, label, log in (("validator_tests_exit", "validator self-tests", "validator-tests"),
                                    ("validate_exit", "validation", "validate"), ("summary_exit", "run summary", "summary")):
                if key in job:
                    steps.append({"name": f"{title}: {label}", "rc": job[key], "seconds": "",
                                  "log": rel(os.path.join(gate_dir, f"{job_name}-{log}.log"))})
    environment = [x for x in (info.get("java"), info.get("host")) if x]
    environment += [f"{name}: emulator {j['device']['avd']}" for name, j in jobs.items() if j.get("device", {}).get("avd")]
    for path in glob.glob(os.path.join(run_dir, "instrumented-xml", "TEST-*.xml"))[:1]:
        emulator = re.match(r"TEST-(?P<avd>.+?)\(AVD\) - (?P<version>[\d.]+)-", os.path.basename(path))
        if emulator:
            environment.append(f"Instrumented tests: emulator {emulator['avd']}, Android {emulator['version']}")
    env = os.environ
    in_actions = env.get("GITHUB_ACTIONS") == "true"
    if in_actions:
        # The job uploads only the pages, the screenshots and Gradle's report of the JVM unit tests.
        for item in scenarios:
            item["evidence"] = []
        for suite in suites:
            if not suite.get("report", {}).get("href", "").startswith("jvm-report" + os.sep):
                suite.pop("report", None)
    results = {
        "schema": results_report.SCHEMA, "platform": "Android",
        "title": f"Android SDK · {env['GITHUB_WORKFLOW']}" if in_actions and env.get("GITHUB_WORKFLOW")
                 else "Android SDK on Branch Link Simulator" if args.app == "bls" else "Android SDK test results",
        "generated": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"), "base_dir": run_dir,
        "code": {"commit": env.get("GITHUB_SHA", "") if in_actions else info.get("head", ""),
                 "ref": (env.get("GITHUB_HEAD_REF") or env.get("GITHUB_REF_NAME", "")) if in_actions else "",
                 "tree": info.get("tree", "")},
        "environment": environment,
        "run": {"started": info.get("started", ""), "finished": info.get("finished", ""),
                "url": f"{env['GITHUB_SERVER_URL']}/{env['GITHUB_REPOSITORY']}/actions/runs/{env['GITHUB_RUN_ID']}"
                       if in_actions and all(env.get(k) for k in ("GITHUB_SERVER_URL", "GITHUB_REPOSITORY", "GITHUB_RUN_ID")) else ""},
        "suites": suites, "scenarios": scenarios if wire else [],
        "tables": [{"title": "Install-referrer scenarios at attribution level NONE", "rows": referrer_rows}] if referrer_rows else [],
        "steps": steps,
    }
    if job_status and job_status != "success" and results_report.overall(results) != "fail":
        suites.append({"name": "Workflow job", "kind": "CI job", "result": "fail", "passed": None,
                       "detail": f"job status: {job_status}",
                       "failures": [JOB_FAILED.get(job_status, f"The job's status was {job_status}.")]})
    with open(os.path.join(run_dir, "results.json"), "w") as f:
        json.dump(results, f, indent=2)
    out = args.out or os.path.join(run_dir, "report")
    sys.argv = ["results_report.py", os.path.join(run_dir, "results.json"), "--out", out]
    results_report.main()


if __name__ == "__main__":
    main()
