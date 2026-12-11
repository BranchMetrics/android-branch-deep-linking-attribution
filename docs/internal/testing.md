# Testing and CI (6.0.0-beta.0)

> Contributor-facing notes for work on this branch.
> Last updated 2026-09-03, against `6.0.0-beta.0` at 88b3bf28.

## Two source sets, both under `io.branch.referral`

| Source set | Runner | Notes |
| --- | --- | --- |
| `Branch-SDK/src/test/` | JVM plus Robolectric | 42 files. Base class `BranchTestBase.kt`. `UnconfinedTestDispatcher` and the `kotlinx-coroutines-test` virtual clock are already on the classpath, see `ModernLinkGeneratorTest` |
| `Branch-SDK/src/androidTest/` | emulator or device | 30 files. `Branch.shutDown()` plus a shared-prefs clear in `@Before`, network swapped with `MockRemoteInterface` |

The unit source set is substantial here, unlike on `master` where only three files exist. Changes on this branch generally want tests in **both** sets.

**`Branch.getTestInstance` does not exist**, on this branch or on `master`. Instrumented tests use `Branch.getInstance()` plus `setBranchRemoteInterface(new MockRemoteInterface())`.

Several queue unit tests reflect on private internals (`RequestRetryInfo`, `shouldFailRequest`, `tryResolveStuck*`). Changing those internals means rewriting the tests, not deleting them.

## Running

```bash
# JVM
./gradlew :Branch-SDK:testDebugUnitTest
./gradlew :Branch-SDK:testDebugUnitTest --tests "io.branch.referral.ModernLinkGeneratorTest"

# Instrumented (device required)
./gradlew :Branch-SDK:connectedDebugAndroidTest
./gradlew :Branch-SDK:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.branch.referral.BranchApiTests

# Coverage: aggregates both, depends on createDebugCoverageReport, so it needs a device
./gradlew :Branch-SDK:jacocoTestReport
```

## Adding a test

Before adding a test, name the failure it catches that no existing test catches, and say so in the PR body.

Test the edge the code exists to handle, not the happy path. A guard, a cap, a truncation, a retry, a fallback: each was written for one specific input, and that input is the only one that verifies it.

**Timing and ordering bugs in the queue do not reliably surface in CI.** When you fix one, add a regression test that reproduces the exact scenario, not a unit test of the mechanism in isolation. The queue's intent-lock ordering and its retry-ceiling rule have each been broken once already.

## CI

| Workflow | Runs on this branch? | What it does |
| --- | --- | --- |
| `unit-and-instrumented-tests-action.yml` | **no** | it is `disabled_manually` at repo level and has zero runs in its history, so nothing has ever exercised the suite in CI on any branch. Tracked as EMT-4261 |
| `sdk-l1-validation.yml` | yes | Both triggers match `6.0.0-beta.*`, so it runs on push to any beta round branch and on PRs into one. A PR targeting a branch further up a stack is not covered, since only the listed bases match; use `workflow_dispatch` there |
| `apiCompatibilityReport` | not a workflow at all | a Gradle task that diffs the public API against a pinned 5.x baseline. Report-only; pass `-PapiDiffStrict` to make a break fail the build |

The L1 wire gate does check the wire format here, and as of EMT-4081 it judges each capture against its scenario contract rather than on field presence alone. What is not checked is the unit and instrumented suite, since that workflow is disabled. To reproduce a wire check locally: `./scripts/run_l1_instrumented.sh` installs both APKs, runs `TEST_CLASS` and pulls the log, then `python3 scripts/validate_l1_logs.py path/to/branchlogs.txt --scenario <NAME>` judges it. Notes in `scripts/README.md`.

## Test results report

The `verify` job in `unit-tests.yml` and both jobs of `sdk-l1-validation.yml` each end with a "Report the results" step. It writes the job's report into the run summary, on the run's page, and uploads it as an artifact:

- `unit-test-report` from `verify`. It also holds Gradle's own report of the JVM unit tests, as it did before, and the report links to it.
- `l1-report` from `validate-wire-logs`, with a screenshot of each scenario.
- `l1-referrer-report` from `validate-referrer-scenarios`.

Each artifact holds `report.html`, `report.md` (the same text as the run summary) and `results.json`. A pull request from a fork gets the L1 run summaries but not the L1 artifacts, as with the jobs' other uploads. `unit-and-instrumented-tests-action.yml` writes no report.

Each L1 scenario gets a table of the requests it sent, with each check its contract makes, and under it the request and response logs. Device identifiers, keys, addresses and the request's own timestamps show as `<redacted>`. Link data and each response's `data` show whole apart from device identifiers, so a link's `+click_timestamp`, `+link_click_id` and `~id` show. The raw captures and the validator output stay on the runner.

The install-referrer job's report, in the run summary as well as `l1-referrer-report`, lists each scenario with its result, the requests it sent and its first failure lines.

Every line of an L1 emulator step runs through `scripts/l1_line.sh`, which records the line's exit code for the report. The emulator-runner action stops at the first line that fails, so the report names that line, and the scenarios after it show as not run.

A job that failed or was cancelled never reports PASS. In an L1 job, a scenario that did not run, or ran but was not validated, fails the gate. A scenario `sdk-l1-validation.yml` has no `check` line for shows as not run, with that reason.

To write the report from a local run folder, laid out as the docstring of `scripts/collect_results.py` describes:

```bash
python3 scripts/collect_results.py path/to/run
```
