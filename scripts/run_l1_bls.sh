#!/bin/bash
# Runs the L1 wire contracts against Branch Link Simulator (BLS), a second app, built against this
# SDK checkout (EMT-6482). Every step drives BLS with adb. Its debug build writes every SDK log line
# to files/branchlogs.txt, reads files/l1_launch.properties as the TestBed's L1Hooks does, and has
# receivers that make a link and set NONE (see below). The validator judges each capture
# with --app bls, which expects none of the custom events the TestBed logs itself
# (scenario_contracts.APP_PROFILES).
#
# Needs one device or emulator (ANDROID_SERIAL picks one) with the screen unlocked, Java 17 and
# network access.
#
# Environment:
#   BLS_DIR     an existing BranchLinkSimulatorAndroid checkout to build. Default: BLS_REPO at
#               BLS_REF, fetched into $WORK_DIR/bls.
#   BLS_REPO    default https://github.com/BranchMetrics/BranchLinkSimulatorAndroid.git
#   BLS_REF     the BLS commit to build when BLS_DIR is not set. Default: the pinned commit below.
#   WORK_DIR    the local Maven repository, the BLS checkout and the run folder (default build/l1-bls).
#   SETTLE      seconds to wait after each launch for its requests (default 12).
#   SCENARIOS   which scenarios to run, in order (default: all fifteen below). organic_install,
#               the two late_duplicate_intent scenarios, link_generation, cold_firstInstall and
#               attribution_none start from a new install or cleared data; each other one needs a
#               token from an earlier launch.
#   RUN_ID      the l1_run_id this run's links carry (default: bls- and the time).
#
# BLS makes each scenario's link with the SDK (its debug L1CreateLinkReceiver), at the step the
# TestBed's drivers make theirs, so its /v1/url is held to the same counts. The link carries the
# scenario (l1_scenario) and RUN_ID (l1_run_id), which the validator checks, so a capture only passes
# on this run's link; it opens BLS's Tree page and expires after a day. The two late_duplicate_intent
# scenarios run run_l1_late_duplicate_intent.sh, whose links carry the same data in the URL, on
# LINK_DOMAIN.
#
# The SDK is published unsigned to $WORK_DIR/m2, never to a remote repository or ~/.m2, and BLS
# takes the Branch SDK only from there (-PbranchSdkRepo), so a build that cannot find it there fails
# instead of using Maven Central's. It keeps VERSION_NAME as it stands: the sdk field carries it, and
# the API answered android6.0.0-beta.4-SNAPSHOT with device_fingerprint_id and identity_id instead of
# randomized_device_token and randomized_bundle_token, which the SDK does not read, so no later
# request carried a token.
#
# It writes $WORK_DIR/run in the layout collect_results.py reads, with the job validate-bls: the
# captures, a screenshot at the end of each scenario, each line's output, the validator's output and
# its self-tests. Then collect_results.py --app bls writes report.html and report.md there.
#
# Usage: ./scripts/run_l1_bls.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

BLS_REPO="${BLS_REPO:-https://github.com/BranchMetrics/BranchLinkSimulatorAndroid.git}"
BLS_REF="${BLS_REF:-f4f2175055f7311477d037c1b2738a3516d45220}"
WORK_DIR="${WORK_DIR:-$ROOT/build/l1-bls}"
SETTLE="${SETTLE:-12}"
SCENARIOS="${SCENARIOS:-organic_install organic_open cold_uriScheme warm_uriScheme cold_https warm_https_onNewIntent hot_https_foreground hot_uriScheme no_stickiness late_duplicate_intent late_duplicate_intent_uri_call link_generation cold_firstInstall no_stickiness_none attribution_none}"
RUN_ID="${RUN_ID:-bls-$(date +%s)}"
PKG=io.branch.branchlinksimulator
# BLS registers branchlinksimulator://open. The click id makes the SDK send link_identifier, which
# cold_uriScheme asserts; the server answers a scheme link's click id with +non_branch_link.
LINK="branchlinksimulator://open?link_click_id=1234567890123456789"
# hot_uriScheme's link: no click id, so its open carries no link_data.
BARE_LINK="branchlinksimulator://open"
# BLS's app.link domain for the default key. The server resolves a long link, its data in the URL,
# there; on prod-freedom.branchcustom.xyz, the domain /v1/url answers with, it answers +non_branch_link.
LINK_DOMAIN=https://prod-freedom.app.link

M2="$WORK_DIR/m2"
RUN="$WORK_DIR/run"
JOB=validate-bls
GATE="$RUN/gate"
CAP="$GATE/$JOB"
rm -rf "$RUN" "$M2"
mkdir -p "$M2" "$CAP/screenshots"
M2="$(cd "$M2" && pwd)"
STARTED="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# 1. Publish this checkout's SDK to a local Maven repository only this run reads.
SDK_VERSION="$(sed -n 's/^VERSION_NAME=//p' gradle.properties)"
echo "Publishing the SDK as $SDK_VERSION to $M2"
./gradlew -q :Branch-SDK:publishReleasePublicationToMavenLocal -x signReleasePublication \
  -Dmaven.repo.local="$M2"

# 2. Build BLS against it.
if [ -z "${BLS_DIR:-}" ]; then
  BLS_DIR="$WORK_DIR/bls"
  rm -rf "$BLS_DIR"
  git init -q "$BLS_DIR"
  git -C "$BLS_DIR" fetch -q --depth 1 "$BLS_REPO" "$BLS_REF"
  git -C "$BLS_DIR" checkout -q FETCH_HEAD
fi
echo "Building BLS at $(git -C "$BLS_DIR" rev-parse --short HEAD) against $SDK_VERSION"
(cd "$BLS_DIR" && ./gradlew -q :app:assembleDebug -PbranchSdkVersion="$SDK_VERSION" -PbranchSdkRepo="$M2")
APK="$BLS_DIR/app/build/outputs/apk/debug/app-debug.apk"

# 3. The steps. Each one only uses adb, and a failed command fails its scenario's line.
launch_bare() { adb shell am start -W -n "$PKG/.MainActivity" && sleep "$SETTLE"; }
# MainActivity is singleTask, so a link sent while the app runs reaches onNewIntent.
launch_link() { adb shell "am start -W -a android.intent.action.VIEW -d '$1' $PKG" && sleep "$SETTLE"; }
go_home() { adb shell input keyevent KEYCODE_HOME && sleep 3; }
stop_app() { adb shell am force-stop "$PKG"; }
reinstall() { { adb uninstall "$PKG" || true; } && adb install -r -t "$APK"; }
app_pid() { adb shell pidof "$PKG" | tr -d '\r'; }
# Deletes the capture, so the next request starts it.
clear_log() { adb shell run-as "$PKG" rm -f files/branchlogs.txt; }
# A stopped app with no capture and no launch switches, when it is installed.
fresh_start() {
  if adb shell pm path "$PKG" > /dev/null 2>&1; then
    stop_app && adb shell run-as "$PKG" rm -f files/branchlogs.txt files/l1_launch.properties
  fi
}
# The attribution level the next launch starts with (L1Hooks.applyLaunchConfig).
set_launch_level() {
  adb shell "run-as $PKG sh -c 'mkdir -p files && echo attribution_level=$1 > files/l1_launch.properties'"
}
# NONE while the app runs (L1AttributionNoneReceiver). The broadcast completes once the SDK has it.
set_none_now() {
  adb shell am broadcast -n "$PKG/.L1AttributionNoneReceiver" | tr -d '\r' | grep -q 'data="NONE"' ||
    { echo "the attribution level did not change to NONE"; return 1; }
}
# Fails unless MainActivity is the resumed activity. Reads all of dumpsys, for pipefail.
in_front() {
  adb shell dumpsys activity activities | tr -d '\r' |
    awk '/(topResumedActivity|mResumedActivity)[=:]/ && !seen { print; seen = 1 }' | grep -q "$PKG/.MainActivity" ||
    { echo "MainActivity is not in front"; return 1; }
}
# Opens recents and taps the task card nearest the middle of the screen, the app just left: a return
# with no new intent. As in run_l1_late_duplicate_intent.sh.
back_from_recents() {
  local xy="" i
  adb shell input keyevent KEYCODE_APP_SWITCH
  for ((i = 0; i < 10; i++)); do
    sleep 1
    xy=$(adb exec-out uiautomator dump /dev/tty 2> /dev/null | python3 -c 'import re, sys
dump = sys.stdin.read()
box = r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\""
width = max([int(m.group(3)) for m in re.finditer(box, dump)] or [0])
cards = [tuple(map(int, m.groups())) for m in re.finditer(r"id/snapshot\"[^>]*?" + box, dump)]
if cards:
    l, t, r, b = min(cards, key=lambda c: abs((c[0] + c[2]) / 2 - width / 2))
    print("%d %d" % ((l + r) // 2, (t + b) // 2))' || true)
    [ -n "$xy" ] && break
  done
  [ -n "$xy" ] || { echo "recents showed no task card"; return 1; }
  sleep 1
  adb shell input tap $xy && sleep "$SETTLE" && in_front
}
# Has BLS make the scenario's link with the SDK (L1CreateLinkReceiver), as the TestBed's drivers do,
# and sets LINK_URL to it. The app must be running. The link carries $1 as l1_scenario and RUN_ID as
# l1_run_id, which the validator checks against wire-<scenario>.txt.run_id.
make_link() {
  local out
  out="$(adb shell am broadcast -n "$PKG/.L1CreateLinkReceiver" --es l1_scenario "$1" --es l1_run_id "$RUN_ID" |
    tr -d '\r')"
  LINK_URL="$(printf '%s\n' "$out" | sed -n 's/.*data="\(https:[^"]*\)".*/\1/p')"
  [ -n "$LINK_URL" ] || { echo "BLS made no link: $out"; return 1; }
  printf '%s\n' "$RUN_ID" > "$CAP/wire-$1.txt.run_id"
  echo "BLS made $LINK_URL"
  # The TestBed's drivers wait for quiet after the link, too.
  sleep 3
}
# hot_https_foreground and hot_uriScheme: the link arrives while MainActivity stays in front, in the
# same process. With no link given, BLS makes one first. The launch's requests and the link's
# /v1/url are set aside, by deleting the capture, before the link arrives.
hot() {
  local pid link="${2:-}"
  launch_bare && in_front && pid="$(app_pid)" &&
    { [ -n "$link" ] || { make_link "$1" && link="$LINK_URL"; }; } &&
    clear_log && launch_link "$link" && in_front &&
    { [ "$(app_pid)" = "$pid" ] || { echo "the app's process changed"; return 1; }; }
}
# no_stickiness, and with "none" no_stickiness_none: BLS makes a link, which opens warm, then Home,
# back from recents, Home, force-stop, and a launch with no link in a new process. At NONE the level
# is set after the link exists, so the link and the relaunch happen at NONE.
no_stickiness() {
  launch_bare && make_link "$1" && { [ "${2:-}" != none ] || set_none_now; } &&
    go_home && launch_link "$LINK_URL" &&
    go_home && back_from_recents &&
    go_home && stop_app && launch_bare
}

describe() {
  case "$1" in
    organic_install) echo "uninstall, install, launch from the launcher" ;;
    organic_open) echo "force-stop, launch from the launcher" ;;
    cold_uriScheme) echo "force-stop, open $LINK" ;;
    warm_uriScheme) echo "force-stop, launch from the launcher, BLS makes a link, Home, open $LINK" ;;
    cold_https) echo "force-stop, launch, BLS makes a link, force-stop, set the capture aside, open the link" ;;
    warm_https_onNewIntent) echo "force-stop, launch from the launcher, BLS makes a link, Home, open it" ;;
    hot_https_foreground) echo "force-stop, launch from the launcher, BLS makes a link, set the capture aside, open it in front" ;;
    hot_uriScheme) echo "force-stop, launch from the launcher, set the capture aside, open $BARE_LINK in front" ;;
    no_stickiness) echo "force-stop, launch, BLS makes a link, Home, open it, Home, back from recents, Home, force-stop, launch" ;;
    late_duplicate_intent | late_duplicate_intent_uri_call)
      echo "run_l1_late_duplicate_intent.sh with links on $LINK_DOMAIN" ;;
    link_generation) echo "uninstall, install, launch from the launcher, BLS makes a link" ;;
    cold_firstInstall) echo "uninstall, install, launch, BLS makes a link, uninstall, install, open the link" ;;
    no_stickiness_none)
      echo "force-stop, launch, BLS makes a link, set NONE, Home, open it, Home, back from recents, Home, force-stop, launch" ;;
    attribution_none) echo "clear data, launch, BLS makes a link, force-stop, set the capture aside, start at NONE, open the link" ;;
    *) echo "no BLS steps" ;;
  esac
}

steps() {
  case "$1" in
    organic_install) reinstall && launch_bare ;;
    organic_open) launch_bare ;;
    cold_uriScheme) launch_link "$LINK" ;;
    # The TestBed's W2 makes a link before Home too, and its contract counts that /v1/url.
    warm_uriScheme) launch_bare && make_link "$1" && go_home && launch_link "$LINK" ;;
    cold_https) launch_bare && make_link "$1" && stop_app && clear_log && launch_link "$LINK_URL" ;;
    warm_https_onNewIntent) launch_bare && make_link "$1" && go_home && launch_link "$LINK_URL" ;;
    hot_https_foreground) hot "$1" ;;
    hot_uriScheme) hot "$1" "$BARE_LINK" ;;
    no_stickiness) no_stickiness "$1" ;;
    # It clears the app's data, writes the capture and its run id itself, and puts the rotation back.
    late_duplicate_intent | late_duplicate_intent_uri_call)
      SCENARIO="$1" APP_PACKAGE="$PKG" LINK_HOST="$LINK_DOMAIN" L1_RUN_ID="$RUN_ID" \
        OUTPUT_LOG="$CAP/wire-$1.txt" ./scripts/run_l1_late_duplicate_intent.sh ;;
    # The first launch after an install, then the link, which the TestBed's gate captures apart.
    link_generation) reinstall && launch_bare && make_link "$1" ;;
    cold_firstInstall) reinstall && launch_bare && make_link "$1" && reinstall && launch_link "$LINK_URL" ;;
    no_stickiness_none) no_stickiness "$1" none ;;
    attribution_none)
      adb shell pm clear "$PKG" && launch_bare && make_link "$1" && stop_app && clear_log &&
        set_launch_level NONE && launch_link "$LINK_URL" ;;
    *) echo "No BLS steps for scenario '$1'"; return 2 ;;
  esac
}

# Each scenario is one line in $JOB.lines.tsv: its steps, the screen, then the capture.
n=0
failed_lines=0
for scenario in $SCENARIOS; do
  n=$((n + 1))
  start=$(date +%s)
  rc=0
  LINK_URL=""
  {
    fresh_start && steps "$scenario" &&
      adb exec-out screencap -p > "$CAP/screenshots/$scenario.png" &&
      { [ -e "$CAP/wire-$scenario.txt" ] ||
        adb shell run-as "$PKG" cat files/branchlogs.txt > "$CAP/wire-$scenario.txt"; }
  } > "$GATE/$JOB-line$n.log" 2>&1 || rc=$?
  stop_app > /dev/null 2>&1 || true
  # NONE stays in the SDK's prefs, so clear the app's data after it, as the TestBed's WIPE_AFTER does.
  case "$scenario" in *_none) adb shell pm clear "$PKG" > /dev/null 2>&1 || true ;; esac
  [ "$rc" -eq 0 ] || failed_lines=$((failed_lines + 1))
  printf '%s\t%s\t%s%s\n' "$rc" "$(( $(date +%s) - start ))" "SCENARIO=$scenario $(describe "$scenario")" \
    "${LINK_URL:+ ($LINK_URL)}" >> "$GATE/$JOB.lines.tsv"
done

# 4. Validate each capture, and run the validator's self-tests.
validation=0
for scenario in $SCENARIOS; do
  echo "::group::$scenario" >> "$GATE/$JOB-validate.log"
  run_id=()
  [ -f "$CAP/wire-$scenario.txt.run_id" ] && run_id=(--run-id "$RUN_ID")
  if python3 scripts/validate_l1_logs.py "$CAP/wire-$scenario.txt" --scenario "$scenario" --app bls \
      ${run_id[@]+"${run_id[@]}"} >> "$GATE/$JOB-validate.log" 2>&1; then
    echo "== $scenario: PASSED"
  else
    validation=1
    echo "== $scenario: FAILED"
  fi
  echo "::endgroup::" >> "$GATE/$JOB-validate.log"
done
self_tests=0
python3 -m unittest discover -s scripts -p 'test_*.py' > "$GATE/$JOB-validator-tests.log" 2>&1 || self_tests=$?

serial="${ANDROID_SERIAL:-$(adb get-serialno)}"
case "$serial" in
  emulator-*) device="$(adb emu avd name 2> /dev/null | sed -n 1p | tr -d '\r')" ;;
  *) device="$(adb shell getprop ro.product.model | tr -d '\r')" ;;
esac
printf 'emulator: %s\nvalidator self-tests: %s\nvalidation: %s\n' "$device" "$self_tests" "$validation" \
  > "$GATE/$JOB.txt"
{
  echo "head: $(git rev-parse HEAD)"
  # The JDK Gradle builds with, which is JAVA_HOME's when it is set.
  echo "java: $("${JAVA_HOME:+$JAVA_HOME/bin/}java" -version 2>&1 | sed -n 1p)"
  echo "host: $(uname -sm)"
  echo "started: $STARTED"
  echo "finished: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
} > "$RUN/about.txt"

# 5. The report.
if python3 scripts/collect_results.py "$RUN" --app bls > "$RUN/collect_results.log" 2>&1; then
  echo "Report: $RUN/report.html"
else
  echo "collect_results.py failed; see $RUN/collect_results.log"
fi

if [ "$failed_lines" -ne 0 ] || [ "$validation" -ne 0 ] || [ "$self_tests" -ne 0 ]; then
  echo "BLS RUN FAILED: $failed_lines line(s) failed, validation exit $validation, self-tests exit $self_tests"
  exit 1
fi
echo "BLS RUN PASSED"
