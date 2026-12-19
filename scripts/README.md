# L1 wire-validation scripts

`validate_l1_logs.py` is the Layer-1 PR gate that asserts the Android SDK is
putting the right device/SDK fields on the wire. It is run by
`.github/workflows/sdk-l1-validation.yml` against a `branchlogs.txt` produced
by the L1 instrumented test, and can be run locally against any captured log.

## Running locally

After capturing a `branchlogs.txt` (from a CI artifact, or by running the
instrumented test by hand), point the validator at it:

```bash
python3 scripts/validate_l1_logs.py path/to/branchlogs.txt
```

To run the validator's own test suite:

```bash
python3 -m unittest discover -s scripts -p 'test_*.py' -v
```

The suite is split by what it judges:

- `test_validate_l1_logs.py`: the parser, the field and contract engine, the registry,
  and the install-referrer scenarios.
- `test_scenario_contracts.py`: each scenario contract against the fixture it was
  written from, and its negatives.
- `test_attribution_none.py`: the required-field tiers for stripped requests, and the
  attribution_none contract.
- `test_scenario_artifact_guards.py`: guards over the wire-gate fixtures (placeholders
  only, wire pairs only) and over the contract table.
- `test_warm_contract_rules.py`: one test per rule of the warm, hot and cold_uriScheme
  contracts, so deleting or weakening a rule fails. It keeps its own fixture map.
- `test_late_duplicate_intent.py`: the late_duplicate_intent contracts against their fixtures, a
  link credited again after Android rebuilt its screen, and a new tap's open skipped or sent without
  its link.
- `test_no_stickiness.py`: the no_stickiness contracts against their fixtures, and an old
  link coming back on the relaunch or after the return.
- `test_retry_across_clear.py`: a launch request retried across a scenario's mid-run capture
  clear, collapsed against the pre-clear capture's request ids, and the warning when that
  capture is not given.

`l1_fixtures.py` holds the fixture directory and the scenario-to-fixture map the other
test files share.

## What gets validated

Presence-only. A required field is either there (pass) or absent (fail). No
type checks, no value-format checks — those are intentionally left to the
backend ingestion gate.

The required field list lives at the top of `validate_l1_logs.py`:

- `REQUIRED_COMMON` — fields the SDK puts on every `/v1/*` request.
- `REQUIRED_PER_ENDPOINT` — additional fields per endpoint. Today this
  covers `is_hardware_id_real` and `first_install_time` on `/v1/install`;
  `randomized_device_token` and `randomized_bundle_token` on `/v1/open`;
  and `connection_type` on both `/v1/install` and `/v1/open` (only emitted
  on init/event requests, so `/v1/url` legitimately lacks it).
- Tiers, per request by its own `cpp_level`: `always` at every level,
  `not_none` (`local_ip` and the `/v3` session fields) at every level except
  `NONE`, and `none_only` (`tracking_disabled` on `/v3`) at `NONE`.

Required-field checks apply to the endpoints in `REQUIRED_PER_ENDPOINT`:
`/v1/*`, `/v3/deeplink` and `/v3/events/open`. Other captured endpoints get
their payload printed for visibility but do not fail the run.

Lookups tolerate `user_data` nesting so a future move from top-level to
nested placement does not break the gate.

## What gets printed on success

For every captured request: the full payload plus a per-field check table
showing the actual value that went over the wire. Silent passes are not
possible because every field's value is visible in the CI log.

## Install-referrer scenarios

`run_l1_referrer.sh` runs one scenario where the app starts at attribution
level NONE on a fresh install that came from a real Branch link click, then
the user consents. `run_l1_referrer.sh --list` names them, and
`run_l1_referrer_scenarios.sh` runs them all. CI runs them in the
`validate-referrer-scenarios` job.

On an emulator without Google Play (AOSP `default` image), as CI does:

```bash
./gradlew :Branch-SDK-TestBed:assembleDebug :Branch-SDK-TestPlayStore:assembleDebug
adb install -r --force-queryable Branch-SDK-TestPlayStore/build/outputs/apk/debug/Branch-SDK-TestPlayStore-debug.apk
adb install -r -t Branch-SDK-TestBed/build/outputs/apk/debug/Branch-SDK-TestBed-debug.apk
./scripts/run_l1_referrer_scenarios.sh
python3 scripts/validate_l1_logs.py wire-none_referrer_install.txt --scenario none_referrer_install \
  --run-id "$(cat wire-none_referrer_install.txt.run_id)" --click-id "$(cat wire-none_referrer_install.txt.click_id)"
```

On a real device with Google Play, set `L1_REFERRER_SOURCE=play`. Google Play
then returns the referrer, so the TestBed has to be built under a package
published on Play (`-Pl1ApplicationId=<package>`), with that app's Branch
link domain and key in `L1_PLAY_PACKAGE`, `L1_PLAY_LINK_HOST` and
`L1_PLAY_BRANCH_KEY`. With more than one device attached, set
`ANDROID_SERIAL`. The script header lists every input.

## One tap, one credit (late_duplicate_intent)

`run_l1_late_duplicate_intent.sh` checks that a link is credited once per tap. A link opens the
app, then the user turns the phone, comes back from recents, and taps new links, and Android ends the
app's process in between. Only the new taps may send a link. It drives the device from the host, because
Android ending the app would also end an instrumentation running in it. `--list` names its two
scenarios: one where `MainActivity` calls `requestDeepLinkData(this)`, and one where it calls
`requestDeepLinkData(getIntent().getData())`. The script header lists every step.

With the debug TestBed installed and the screen unlocked:

```bash
SCENARIO=late_duplicate_intent ./scripts/run_l1_late_duplicate_intent.sh
python3 scripts/validate_l1_logs.py wire-late_duplicate_intent.txt --scenario late_duplicate_intent \
  --run-id "$(cat wire-late_duplicate_intent.txt.run_id)"
```

It works on a real device too; with more than one device attached, set `ANDROID_SERIAL`. A lock screen
with a pattern, PIN or password must be unlocked first. The script puts the rotation setting back on exit.

## Captures cleared mid-run

The validator counts a request once, however many attempts it took, by its
`branch_sdk_request_unique_id`. That only works while the first attempt is in
the capture. `hot_https_foreground` and `hot_uriScheme` clear the capture once
the launch has settled, with the app still running
(`WireScenarioDriver.setCaptureAside` moves it to `branchlogs.preclear.txt`), so
a launch request still retrying lands after the clear as if it were new. When
that request is the launch's `/v3/events/open`, it can stand in for the
delivery's own open, which the SDK suppressed because the launch's was still
pending, and the scenario passes without sending its open (EMT-4355).

`--preclear` names the capture set aside before the clear. Only its request ids
are read; an attempt in the validated capture that repeats one is not counted:

```bash
adb shell "run-as io.branch.branchandroidtestbed cat files/branchlogs.preclear.txt" > wire-hot_uriScheme.preclear.txt
python3 scripts/validate_l1_logs.py wire-hot_uriScheme.txt --scenario hot_uriScheme \
  --preclear wire-hot_uriScheme.preclear.txt
```

A `--preclear` file that does not exist fails the run. Without `--preclear`,
those two scenarios still pass or fail on their own capture, and print a
warning that names this risk. They warn rather than fail because
`run_l1_instrumented.sh` does not pull `branchlogs.preclear.txt` yet, so failing
would fail them on every run. The other scenarios that clear the capture partway
through (the cold scenarios and `late_duplicate_intent`) force-stop the app
first, and the request queue does not outlive the process, so no attempt
crosses their clear.

## Test results report

`collect_results.py` reads the folder that a run of the test automation fills,
in a workflow job or locally: the JVM unit tests, both jobs of
`sdk-l1-validation.yml`, the validator's self-tests and the instrumented suite.
It writes `results.json`, then a report as HTML and Markdown, with only the
suites the folder has outputs for. The docstring at the top of the script lists
the files it reads. In a GitHub Actions job it takes the commit, branch,
workflow name and run link from the job's environment, and the pages link only
to what the job uploads with them: the screenshots, and Gradle's report of the
JVM unit tests.

```bash
python3 scripts/collect_results.py path/to/run --validator-dir path/to/tested/tree/scripts
```

`--validator-dir` names the validator whose contracts the run was checked
against, so the report states what each scenario asserted. The unit and
instrumented test counts come from Gradle's JUnit XML, and the report links to
Gradle's own HTML test reports instead of listing the tests.

Each scenario gets a table of the requests it sent: every check its contract
makes, with what was expected, what the capture holds and the validator's
verdict on that check, and the link fields each request carried. The
link_data of each /v3/events/open is compared with the data in the response
to the /v3/deeplink before it, which the capture logs. Link fields
and flags show their values; device identifiers, keys, addresses and
timestamps show only whether they are present. Under each table, the request
and response logs show every request's body and the response logged for it,
with device identifiers, keys, addresses and the request's own timestamps
redacted. Link data and each response's `data` show whole apart from device
identifiers, including the link's `+click_timestamp`, `+link_click_id` and
`~id`. When the run folder has
`gate/<job>/screenshots/<scenario>.png`, the report shows it next to the table.

In `sdk-l1-validation.yml`, every line of an emulator step runs through
`l1_line.sh`, which runs the line and, when `L1_RESULTS` names a folder,
appends the line's exit code and time to `$L1_RESULTS/lines.tsv`. For a line
that names its scenario (`OUTPUT_LOG=wire-<scenario>.txt` or
`COLD_SCENARIO=<scenario>`), it also keeps the emulator's last screen while a
TestBed activity was in front as `$L1_RESULTS/screenshots/<scenario>.png`.
Each job's "Report the results" step copies those files, the captures and the
validator's output into a run folder on the runner, runs `collect_results.py`
on it, and uploads only the report and the screenshots.

```bash
L1_RESULTS=path/to/folder ./scripts/l1_line.sh TEST_CLASS=N1OrganicOpenWireTest OUTPUT_LOG=wire-organic_open.txt ./scripts/run_l1_instrumented.sh
```

`results_report.py` renders one run's `results.json` as HTML and Markdown, and
`collect_results.py` calls it. The iOS repo keeps an identical copy of it;
each repo's runs get their own report.

```bash
python3 scripts/results_report.py path/to/run/results.json --out path/to/report
```

## Platform parity

The iOS sibling validator lives in `ios-branch-deep-linking-attribution`
and uses the same architecture but a different required field set —
`wifi` and `ui_mode` are Android-only by design. Cross-platform alignment
of these device-context fields is tracked under the v4 Conversion API
workstream, not this gate.
