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

## Platform parity

The iOS sibling validator lives in `ios-branch-deep-linking-attribution`
and uses the same architecture but a different required field set —
`wifi` and `ui_mode` are Android-only by design. Cross-platform alignment
of these device-context fields is tracked under the v4 Conversion API
workstream, not this gate.
