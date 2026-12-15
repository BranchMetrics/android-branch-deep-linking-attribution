#!/bin/bash
# Runs one line of an L1 emulator step, "[NAME=value ...] command [argument ...]", and exits with its exit code.
#
# When L1_RESULTS names a folder, it also appends "<exit code><TAB><seconds><TAB><line>" to $L1_RESULTS/lines.tsv,
# and, for a line that names its scenario with OUTPUT_LOG=wire-<scenario>.txt or COLD_SCENARIO=<scenario>, keeps
# the emulator's screen as $L1_RESULTS/screenshots/<scenario>.png: the last one taken, every 2 seconds and once
# at the end, while a TestBed activity was the resumed one.
#
# Usage: ./scripts/l1_line.sh [NAME=value ...] command [argument ...]
set -u
TESTBED=io.branch.branchandroidtestbed

if [ -z "${L1_RESULTS:-}" ]; then
  exec env "$@"
fi
mkdir -p "$L1_RESULTS/screenshots"

scenario=""
for arg in "$@"; do
  case "$arg" in
    OUTPUT_LOG=wire-*.txt) scenario="${arg#OUTPUT_LOG=wire-}"; scenario="${scenario%.txt}" ;;
    COLD_SCENARIO=*) scenario="${arg#COLD_SCENARIO=}" ;;
  esac
done
shot="$L1_RESULTS/screenshots/$scenario.png"

# shoot: replaces the scenario's screenshot when a TestBed activity is the resumed one.
shoot() {
  adb shell dumpsys activity activities 2>/dev/null | grep ResumedActivity | grep -q "$TESTBED" || return 0
  adb exec-out screencap -p > "$shot.part" 2>/dev/null
  if [ "$(head -c 4 "$shot.part" | od -An -tx1 | tr -d ' \n')" = "89504e47" ]; then
    mv "$shot.part" "$shot"
  else
    rm -f "$shot.part"
  fi
}

start=$(date +%s)
env "$@" &
pid=$!
if [ -n "$scenario" ]; then
  while kill -0 "$pid" 2>/dev/null; do
    shoot
    sleep 2
  done
fi
wait "$pid"
rc=$?
if [ -n "$scenario" ]; then
  shoot
fi
printf '%s\t%s\t%s\n' "$rc" "$(( $(date +%s) - start ))" "$*" >> "$L1_RESULTS/lines.tsv"
exit "$rc"
