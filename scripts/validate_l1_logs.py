"""
Layer 1 wire-validation for the Branch Android SDK.

Parses branchlogs.txt (captured during the L1 instrumented run), extracts each
wire request, and asserts the SDK is emitting every device/SDK field that must
be on the wire. Presence-only check — a missing field fails the run; field
contents are not type-checked.

On success the validator prints the full payload for every captured request
plus a per-field check table so reviewers can verify what actually went over
the wire — no more silent passes when a value is wrong.

Source of truth for the parser: the BranchLogger verbose sink emits paired
lines for every wire request just before HTTP send:

    posting to https://api2.branch.io/v1/install
    Post value = {"hardware_id":"...","sdk":"android5.21.1",...}
"""

import argparse
import json
import os
import re
import sys
from urllib.parse import urlparse

from scenario_contracts import SCENARIO_CONTRACTS

POSTING_PREFIX = "posting to "
POST_VALUE_PREFIX = "Post value = "

# Required on every captured /v1/* request. Lookup tolerates v2 user_data
# nesting (Android emits device fields top-level on v1, nested under
# user_data on /v3/events/*; only /v1/* is in L1 scope today).
REQUIRED_COMMON = [
    "branch_key",
    "sdk",
    "branch_sdk_request_timestamp",
    "branch_sdk_request_unique_id",
    "brand",
    "model",
    "os",
    "os_version",
    "country",
    "language",
    "screen_dpi",
    "screen_height",
    "screen_width",
    "wifi",
    "ui_mode",
]

# Stripped at attribution level NONE, so required only at every other level.
REQUIRED_COMMON_NOT_NONE = ["local_ip"]

# hardware_id is deliberately not common. ServerRequestCreateUrl builds the
# payload and then removes anon_id, is_hardware_id_real and hardware_id before
# sending, so requiring it everywhere fails /v1/url on a correct SDK. Whether
# that removal is right is EMT-4199, open with the server team: iOS sends all
# three on the same endpoint, on both the beta and the release line. Until that
# is answered this layer asserts the field only where both platforms agree it
# belongs, rather than encoding one side of an undecided question.

# Endpoint-specific additions on top of REQUIRED_COMMON.
# connection_type is only emitted on init/event requests, so /v1/url
# (a CreateUrl request) legitimately lacks it.
# An endpoint absent from this table has no L1 contract yet: its payload is printed but nothing is
# asserted. The beta does not emit /v1/install or /v1/open, but this validator also gates master
# PRs, where both are the live init path — so their contracts stay. An endpoint simply not present
# in a capture is not an error; what each scenario must emit belongs in a per-scenario contract.
# The beta's two-request open flow: /v3/deeplink resolves the link, /v3/events/open attributes.
# They share a contract because they carry the same device block; measured on 6.0.0-beta.0, these
# three plus REQUIRED_COMMON are present in every occurrence of both, with and without a resolved
# link.
#
# Deliberately not required:
#   android_app_link_url  — only when the resolution was driven by a URL.
#   link_data             — only on an open that follows a resolved link.
#   randomized_device_token / randomized_bundle_token — the backend issues these once a device is
#     known, so a first-ever open carries neither. iOS excludes them for the same reason.
#   connection_type       — in the iOS common list, absent from both /v3 payloads here.
REQUIRED_V3_SESSION = ["anon_id", "first_install_time", "is_hardware_id_real"]

# Added by ServerRequestInitSession.prepareExecuteWithoutTracking at level NONE.
REQUIRED_V3_NONE_ONLY = ["tracking_disabled"]

# An endpoint absent from this table has no L1 contract yet: its payload is printed but nothing is
# asserted. The beta does not emit /v1/install or /v1/open, but this validator also gates master
# PRs, where both are the live init path — so their contracts stay. An endpoint simply not present
# in a capture is not an error; what each scenario must emit belongs in a per-scenario contract.
#
# /v2/event/* is still uncontracted. Its schema nests the device block under user_data, which
# lookup_field already resolves, but it carries no `wifi` — a REQUIRED_COMMON field — so a v2
# contract cannot be expressed by extending the common list. iOS gives v2 its own complete list
# instead. That mechanism change is out of scope here.
#
# Tiered by whether the SDK stripped the request (is_stripped): `always` on every request,
# `not_none` on a request it did not strip, `none_only` on one it did. It strips at
# cpp_level NONE, as on iOS, and when tracking is disabled through the deprecated
# disableTracking(true), which sets no level. /v1/* stay flat.
REQUIRED_PER_ENDPOINT = {
    "/v1/install": {
        "always": REQUIRED_COMMON + REQUIRED_COMMON_NOT_NONE
        + ["connection_type", "is_hardware_id_real", "first_install_time", "hardware_id"],
        "not_none": [],
        "none_only": [],
    },
    "/v1/open": {
        "always": REQUIRED_COMMON + REQUIRED_COMMON_NOT_NONE
        + ["connection_type", "randomized_device_token", "randomized_bundle_token", "hardware_id"],
        "not_none": [],
        "none_only": [],
    },
    "/v1/url": {
        "always": REQUIRED_COMMON + REQUIRED_COMMON_NOT_NONE,
        "not_none": [],
        "none_only": [],
    },
    "/v3/deeplink": {
        "always": REQUIRED_COMMON,
        "not_none": REQUIRED_COMMON_NOT_NONE + REQUIRED_V3_SESSION,
        "none_only": REQUIRED_V3_NONE_ONLY,
    },
    "/v3/events/open": {
        "always": REQUIRED_COMMON,
        "not_none": REQUIRED_COMMON_NOT_NONE + REQUIRED_V3_SESSION,
        "none_only": REQUIRED_V3_NONE_ONLY,
    },
}

# Wire spelling of Defines.BranchAttributionLevel.NONE.
ATTRIBUTION_LEVEL_NONE = "NONE"


def parse_branch_logs(file_path):
    """Walk branchlogs.txt and pair each `posting to <url>` with the next
    `Post value = {...}`. Returns list of {uri, url, request}, or None when
    the file is missing.
    """
    if not os.path.exists(file_path):
        print(f"Error: Log file not found at {file_path}")
        return None

    entries = []
    pending_url = None

    with open(file_path, "r", encoding="utf-8", errors="replace") as f:
        for line_no, raw in enumerate(f, start=1):
            line = raw.rstrip("\n")

            if line.startswith(POSTING_PREFIX):
                pending_url = line[len(POSTING_PREFIX):].strip()
                continue

            if line.startswith(POST_VALUE_PREFIX):
                if pending_url is None:
                    print(
                        f"Warning: line {line_no}: 'Post value =' with no "
                        f"preceding 'posting to <url>'. Skipping."
                    )
                    continue

                payload_str = line[len(POST_VALUE_PREFIX):].strip()
                try:
                    payload = json.loads(payload_str)
                except json.JSONDecodeError as e:
                    print(
                        f"Warning: line {line_no}: failed to parse JSON "
                        f"after 'Post value = ': {e}"
                    )
                    pending_url = None
                    continue

                try:
                    path = urlparse(pending_url).path or pending_url
                except Exception:
                    path = pending_url

                entries.append({"uri": path, "url": pending_url, "request": payload})
                pending_url = None

    return entries


def lookup_field(request, field):
    """Return value at top-level, else under user_data. Used so the validator
    keeps working if a future endpoint nests device fields under user_data."""
    if field in request:
        return request[field]
    user_data = request.get("user_data")
    if isinstance(user_data, dict) and field in user_data:
        return user_data[field]
    return None


def is_present(value):
    """A field is considered present when it has a non-null, non-empty value."""
    if value is None:
        return False
    if isinstance(value, str) and value == "":
        return False
    return True


def attribution_level(request):
    """Return the request's cpp_level uppercased, or None when it carries none.
    The SDK writes cpp_level only once a level was set."""
    value = lookup_field(request, "cpp_level")
    if not isinstance(value, str) or value == "":
        return None
    return value.upper()


def is_stripped(request):
    """True when the SDK sent the request without tracking: at cpp_level NONE, or marked
    tracking_disabled. The SDK strips both cases the same way and marks the request."""
    return (attribution_level(request) == ATTRIBUTION_LEVEL_NONE
            or lookup_field(request, "tracking_disabled") is True)


def required_fields_for(uri, request):
    """Return the required fields for one request, by whether the SDK stripped
    it, or None when the endpoint has no contract."""
    contract = REQUIRED_PER_ENDPOINT.get(uri)
    if contract is None:
        return None
    fields = list(contract["always"])
    if is_stripped(request):
        fields.extend(contract["none_only"])
    else:
        fields.extend(contract["not_none"])
    return fields


def validate_request(entry, idx, total):
    """Print the full payload + per-field table for one request. Return a
    list of error strings (empty when everything required is present).

    Required-field checks apply to any endpoint with an entry in
    REQUIRED_PER_ENDPOINT. The beta emits `/v3/deeplink` and
    `/v3/events/open`, which the `/v1/*` scope skipped silently. An
    endpoint absent from the table has no L1 contract yet; the validator
    dumps its payload for visibility but does not fail the run."""
    errors = []
    uri = entry["uri"]
    url = entry["url"]
    request = entry["request"]

    print()
    print("=" * 64)
    print(f"[{idx}/{total}] {uri} — POST {url}")
    print("=" * 64)

    if not isinstance(request, dict):
        errors.append(f"Request {idx} ({uri}): payload is not a JSON object")
        return errors

    print("Full payload:")
    print(json.dumps(request, indent=2, sort_keys=True))
    print()

    fields = required_fields_for(uri, request)
    if fields is None:
        print(f"(No L1 contract for this endpoint; required-field checks skipped)")
        return errors

    print(f"Required fields ({len(fields)}):")
    for field in fields:
        value = lookup_field(request, field)
        present = is_present(value)
        marker = "✓" if present else "✗"
        if present:
            print(f"  {marker} {field:<35} {value}")
        else:
            print(f"  {marker} {field:<35} MISSING")
            errors.append(f"Request {idx} ({uri}): missing required field '{field}'")

    disabled = lookup_field(request, "tracking_disabled")
    if is_stripped(request) and is_present(disabled) and disabled is not True:
        errors.append(f"Request {idx} ({uri}): 'tracking_disabled' must be true, got {disabled!r}")

    return errors


# Set at construction and re-sent unchanged on every attempt, so a repeated
# value marks a retry rather than a second logical request.
REQUEST_ID_FIELD = "branch_sdk_request_unique_id"


def _request_id(entry):
    """The entry's request id, or None when it carries none."""
    request = entry.get("request")
    request_id = request.get(REQUEST_ID_FIELD) if isinstance(request, dict) else None
    return request_id if isinstance(request_id, str) and request_id else None


def collapse_retries(entries, earlier_ids=()):
    """Drop retry attempts so a capture holds one entry per logical request.

    The capture line is written in `BranchRemoteInterface.makeRestfulPost`
    (`posting to` / `Post value =`), which runs once per attempt, so a flaky
    network inflates every count. That is the opposite of what exact counts
    are for, and this runner currently fails with socket timeouts, which is
    precisely the condition that produces retries.

    iOS collapses on `retryNumber`. That field does not work here: it is
    stamped in `BranchAsyncNetworkLayer`, while the captured line comes from
    the legacy interface, so no payload in a real capture carries it —
    verified against the capture from run 32502951452, 0 of 8 requests.
    `branch_sdk_request_unique_id` is fixed at construction and re-sent
    unchanged, so a repeat of it is a retry.

    Entries without the field are kept: a request that predates EMT-4198's
    stamping is not silently dropped.

    `earlier_ids` are the request ids of the capture a scenario set aside
    before it cleared this one (preclear_request_ids). An attempt carrying one
    of them is a retry of a request sent before the clear, so it is dropped as
    well, however late it landed. Without them that attempt counts as a new
    request (EMT-4355)."""
    seen = set(earlier_ids)
    kept = []
    for entry in entries:
        request_id = _request_id(entry)
        if request_id is not None:
            if request_id in seen:
                continue
            seen.add(request_id)
        kept.append(entry)
    return kept


def preclear_request_ids(file_path):
    """Return the request ids in a pre-clear capture, or None when the file is
    missing. Only the ids are read: the contract judges the capture taken
    after the clear, and this file only says which of its requests began
    before the clear."""
    entries = parse_branch_logs(file_path)
    if entries is None:
        return None
    return {request_id for request_id in map(_request_id, entries) if request_id is not None}


# The scenarios whose driver clears the capture while the app keeps running:
# WireScenarioDriver.setCaptureAside moves it to branchlogs.preclear.txt once
# the launch has settled. A launch request still retrying then lands after the
# clear. If that is the launch's /v3/events/open, it was pending when the link
# arrived, so the delivery's own open was suppressed, and the late attempt
# lands after the delivery's /v3/deeplink: it satisfies the contract in place
# of a request the scenario never sent. Collapsing against the pre-clear
# capture (--preclear) catches that. The other mid-run clears in the run
# scripts force-stop the app first, and BranchRequestQueue keeps no queue
# across a process, so no attempt crosses them.
#
# Validated without --preclear, one of these warns and does not fail. The run
# script does not pull branchlogs.preclear.txt yet, so failing would fail
# these scenarios on every run; passing silently is how EMT-4355 went unseen.
# Kept out of SCENARIO_CONTRACTS, like SCENARIO_LINK_MARKERS.
MID_RUN_CLEAR_SCENARIOS = {"hot_https_foreground", "hot_uriScheme"}


def mid_run_clear_warning(scenario):
    """The warning for a mid-run clear scenario validated without its pre-clear capture."""
    return (
        f"WARNING: {scenario} clears its capture mid-run while the app runs, and no --preclear "
        f"capture was given. A request sent before the clear and retried after it counts as this "
        f"scenario's own, so a /v3/events/open the scenario never sent can satisfy its contract "
        f"(EMT-4355)."
    )


# The l1_scenario each scenario's link carries, checked against the params the
# TestBed receives and, where the contract requires link_data on an open, the
# open's link_data. --run-id adds l1_run_id; it applies to the scenarios whose
# link ScenarioLinkGenerator makes (the cold ones and attribution_none), since
# that is where the run script saves the id, and to late_duplicate_intent, whose
# script puts the id in its links and saves it. The hot_https_foreground and
# no_stickiness drivers stamp their own. Kept out of SCENARIO_CONTRACTS so the contracts stay
# byte-compatible with iOS.
SCENARIO_LINK_MARKERS = {
    "cold_firstInstall": {"l1_scenario": "cold_firstInstall"},
    "cold_https": {"l1_scenario": "cold_https"},
    "hot_https_foreground": {"l1_scenario": "hot_https_foreground"},
    "attribution_none": {"l1_scenario": "attribution_none"},
    "late_duplicate_intent": {"l1_scenario": "late_duplicate_intent"},
    "late_duplicate_intent_uri_call": {"l1_scenario": "late_duplicate_intent_uri_call"},
    "no_stickiness": {"l1_scenario": "no_stickiness"},
    "no_stickiness_none": {"l1_scenario": "no_stickiness_none"},
}


# Android-only, for the install-referrer scenarios (scripts/run_l1_referrer.sh): the l1_link of each link
# the app gets, in order, and the l1_link the open sent at consent carries in link_data (None: no
# link_data). Kept out of SCENARIO_CONTRACTS, like SCENARIO_LINK_MARKERS.
SCENARIO_REFERRER_LINKS = {
    "none_referrer_install": (("install",), "install"),
    "none_referrer_install_reduced": (("install",), "install"),
    "none_referrer_browser_return": (("install",), "install"),
    "none_referrer_background_death": (("install",), "install"),
    "none_referrer_foreground_death": (("install",), "install"),
    "none_referrer_foreground_death_uri_call": (("install",), "install"),
    "none_referrer_second_link": (("install", "second"), "second"),
    "none_referrer_app_passes_click_id": (("install",), "install"),
    "none_organic_install": ((), None),
}


def _link_data(request):
    """The request's link_data as a dict, whether it was sent as an object or a JSON string."""
    data = request.get("link_data")
    if isinstance(data, str):
        try:
            data = json.loads(data)
        except json.JSONDecodeError:
            return None
    return data if isinstance(data, dict) else None


def assert_referrer_scenario(entries, resolved, scenario, run_id=None, click_id=None):
    """Check an install-referrer scenario: the links the app got, the link the open after consent
    carries and, with `click_id`, that the install referrer's click id reaches each request.

    Links count as this scenario's only when they carry its l1_scenario and, with `run_id`, its
    l1_run_id. Returns a list of error strings, empty when everything holds."""
    errors = []
    expected_links, expected_open_link = SCENARIO_REFERRER_LINKS[scenario]

    def is_this_run(params):
        return params.get("l1_scenario") == scenario and (run_id is None or params.get("l1_run_id") == run_id)

    got_links = [params.get("l1_link") for params in resolved if is_this_run(params)]
    if got_links != list(expected_links):
        errors.append(f"Expected the app to get the links {list(expected_links)} in that order, got {got_links}.")

    deeplinks = [entry["request"] for entry in entries if entry["uri"] == "/v3/deeplink"]
    opens = [entry["request"] for entry in entries if entry["uri"] == "/v3/events/open"]
    consent_open = opens[-1] if opens else None
    if consent_open is not None:
        data = _link_data(consent_open)
        if expected_open_link is None:
            if data is not None:
                errors.append("Expected the open after consent to carry no link_data, but it did.")
        elif data is None or not is_this_run(data) or data.get("l1_link") != expected_open_link:
            shown = {key: data.get(key) for key in ("l1_scenario", "l1_run_id", "l1_link")} if data else None
            errors.append(
                f"Expected the open after consent to carry this run's '{expected_open_link}' link in "
                f"link_data, got {shown}."
            )

    if click_id:
        first = deeplinks[0] if deeplinks else None
        sent = first.get("link_identifier") if first else None
        if first is None or str(sent) != click_id:
            errors.append(
                f"Expected the first /v3/deeplink to send the referrer's click id {click_id} as "
                f"link_identifier, got {sent if first else 'no /v3/deeplink'}."
            )
        if consent_open is None:
            errors.append("Expected an open after consent to carry the referrer's click id, got none.")
        else:
            extras = consent_open.get("install_referrer_extras")
            if not (isinstance(extras, str) and f"link_click_id={click_id}" in extras):
                errors.append(
                    f"Expected the open's install_referrer_extras to hold link_click_id={click_id}, "
                    f"got {extras!r}."
                )
            for field in ("link_click_id", "link_identifier"):
                if str(consent_open.get(field)) != click_id:
                    errors.append(
                        f"Expected the open's {field} to be the click id {click_id}, "
                        f"got {consent_open.get(field)!r}."
                    )
            if consent_open.get("app_store") != "PlayStore":
                errors.append(f"Expected the open's app_store to be PlayStore, got {consent_open.get('app_store')!r}.")
    return errors


class UnknownScenario(Exception):
    """Raised for a scenario name with no contract."""


def contract_for(scenario):
    """Return the contract for `scenario`, or raise UnknownScenario."""
    try:
        return SCENARIO_CONTRACTS[scenario]
    except KeyError:
        known = ", ".join(sorted(SCENARIO_CONTRACTS)) or "(none defined yet)"
        raise UnknownScenario(
            f"No contract for scenario '{scenario}'. Known scenarios: {known}"
        )


def occurs_after(uris, earlier, later):
    """True when some `later` request appears after some `earlier` one.

    Relative, not adjacency: unrelated traffic between the two does not
    violate it. Deliberately not "the first `later` follows the first
    `earlier`" — a launch open legitimately precedes a link resolution, so
    that reading would fail a correct capture.

    Fail-closed: if either endpoint is missing the order is not satisfied."""
    for index, uri in enumerate(uris):
        if uri == earlier and later in uris[index + 1:]:
            return True
    return False


POSITION_SUFFIX = re.compile(r"^(?P<endpoint>[^\[\]]+)\[(?P<position>-?[0-9]+)\]$")


def split_position(endpoint_key):
    """Split a `fields` key into (endpoint, position); position is None when plain."""
    match = POSITION_SUFFIX.match(endpoint_key)
    if match is None:
        return endpoint_key, None
    return match["endpoint"], int(match["position"])


def assert_contract(entries, contract):
    """Check a normalized capture against a scenario contract.

    Returns a list of error strings, empty when the capture satisfies it.
    Holds no endpoint name of its own: every value compared comes from the
    contract, so the same checks serve either platform's capture."""
    errors = []
    uris = [entry["uri"] for entry in entries]

    for endpoint, expected in sorted(contract["counts"].items()):
        actual = uris.count(endpoint)
        if actual == expected:
            continue
        if expected == 0:
            errors.append(
                f"'{endpoint}' must not be captured for this scenario, "
                f"but appeared {actual} time(s)."
            )
        else:
            errors.append(
                f"Expected {expected} '{endpoint}' request(s), captured {actual}."
            )

    for earlier, later in contract["order"]:
        if not occurs_after(uris, earlier, later):
            errors.append(f"Expected a '{later}' request after a '{earlier}' one.")

    for endpoint_key, fields in sorted(contract.get("fields", {}).items()):
        endpoint, position = split_position(endpoint_key)
        if position is None and "[" in endpoint_key:
            errors.append(
                f"Contract error: field key '{endpoint_key}' has a malformed "
                f"position; expected '<endpoint>[<integer>]'."
            )
            continue
        matching = [e for e in entries if e["uri"] == endpoint]
        if position is not None:
            if not -len(matching) <= position < len(matching):
                errors.append(
                    f"Contract error: position {position} in '{endpoint_key}' is "
                    f"out of range for {len(matching)} captured '{endpoint}' request(s)."
                )
                continue
            matching = [matching[position]]
            endpoint = endpoint_key
        for field, expected in sorted(fields.items()):
            actual = sum(
                1 for e in matching if is_present(lookup_field(e["request"], field))
            )
            if actual == expected:
                continue
            if expected == 0:
                errors.append(
                    f"No '{endpoint}' request may carry '{field}', "
                    f"but {actual} of {len(matching)} did."
                )
            else:
                errors.append(
                    f"Expected {expected} of the '{endpoint}' request(s) to carry "
                    f"'{field}', but {actual} of {len(matching)} did."
                )

    return errors


RESOLVED_PREFIX = "Deep link params: "


def parse_resolved_params(file_path):
    """Return the link params the TestBed logged for each resolution, in order.

    MainActivity.handleDeepLink logs them with RESOLVED_PREFIX. Lines that do
    not parse as a JSON object are skipped."""
    resolved = []
    if not os.path.exists(file_path):
        return resolved
    with open(file_path, "r", encoding="utf-8", errors="replace") as f:
        for raw in f:
            line = raw.rstrip("\n")
            if not line.startswith(RESOLVED_PREFIX):
                continue
            try:
                params = json.loads(line[len(RESOLVED_PREFIX):])
            except json.JSONDecodeError:
                continue
            if isinstance(params, dict):
                resolved.append(params)
    return resolved


def assert_resolved(resolved, expected):
    """Check that some resolution carries every `expected` key with its value.

    Returns a list of error strings, empty when one does."""
    for params in resolved:
        if all(params.get(key) == value for key, value in expected.items()):
            return []
    seen = [{key: params.get(key) for key in expected} for params in resolved]
    return [f"Expected a resolution carrying {expected}, got {seen or 'none'}."]


def marker_for(scenario, run_id=None):
    """The link data a cold scenario's links must carry: its marker, plus `run_id` as l1_run_id
    when given. None for a scenario without a marker."""
    marker = SCENARIO_LINK_MARKERS.get(scenario)
    if marker and run_id:
        marker = dict(marker, l1_run_id=run_id)
    return marker


def assert_open_link(entries, expected):
    """Check that some /v3/events/open's link_data carries every `expected` key with its value.

    Returns a list of error strings, empty when one does."""
    links = [_link_data(e["request"]) or {} for e in entries if e["uri"] == "/v3/events/open"]
    for data in links:
        if all(data.get(key) == value for key, value in expected.items()):
            return []
    seen = [{key: data.get(key) for key in expected} for data in links]
    return [f"Expected an open whose link_data carries {expected}, got {seen or 'none'}."]


def _requires_open_link(contract):
    """True when the contract requires link_data on some /v3/events/open."""
    for key, fields in (contract or {}).get("fields", {}).items():
        if split_position(key)[0] == "/v3/events/open" and fields.get("link_data", 0) > 0:
            return True
    return False


def validate_entries(entries, contract=None, resolved=None, marker=None, preclear_ids=None):
    """Check every request's required fields, the capture against `contract`,
    and the `resolved` params and the opens' link_data against `marker`, each
    when given. `preclear_ids` are the request ids sent before the capture was
    cleared mid-run; an attempt carrying one is not counted against the
    contract. Returns aggregated errors."""
    errors = []

    if not entries:
        errors.append("No Branch SDK wire requests were captured in the logs.")
        return errors

    print(f"Captured {len(entries)} Branch wire requests. Validating...")

    preclear_ids = preclear_ids or set()
    for entry in entries:
        if _request_id(entry) in preclear_ids:
            print(
                f"Not counted: {entry['uri']} {_request_id(entry)} retries a request "
                f"sent before the capture was cleared."
            )
    collapsed = collapse_retries(entries, preclear_ids)

    # No endpoint is mandatory. A correct beta capture contains no install at all: on
    # 6.0.0-beta.0 the first launch resolves through requestDeepLinkData and the open goes to
    # /v3/events/open, so requiring /v1/install failed every correct run. What each scenario must
    # emit belongs in a per-scenario contract, not in a global rule.

    if contract is not None:
        errors.extend(assert_contract(collapsed, contract))

    if marker:
        errors.extend(assert_resolved(resolved or [], marker))
        if _requires_open_link(contract):
            errors.extend(assert_open_link(collapsed, marker))

    for i, entry in enumerate(entries, start=1):
        errors.extend(validate_request(entry, i, len(entries)))

    return errors


def main():
    parser = argparse.ArgumentParser(description="Validate a Branch SDK wire capture.")
    parser.add_argument(
        "log_file", nargs="?", default="branchlogs.txt",
        help="capture to validate (default: branchlogs.txt)",
    )
    parser.add_argument(
        "--scenario", default=None,
        help="which scenario produced this capture; selects its contract. "
             "Omitted, only the per-request required fields are asserted.",
    )
    parser.add_argument(
        "--run-id", default=None,
        help="cold and install-referrer scenarios: the l1_run_id the scenario's links carry",
    )
    parser.add_argument(
        "--click-id", default=None,
        help="install-referrer scenarios: the link_click_id in the Play referrer the scenario set",
    )
    parser.add_argument(
        "--preclear", default=None,
        help="the capture the scenario set aside before it cleared this one mid-run. A request "
             "here that repeats one of its request ids is a retry from before the clear, and is "
             "not counted against the contract.",
    )
    args = parser.parse_args()
    log_file_path = args.log_file

    entries = parse_branch_logs(log_file_path)

    if entries is None:
        print("\n--- VALIDATION FAILED ---")
        print(f"FAILED: Log file not found at {log_file_path}")
        sys.exit(1)

    try:
        if os.path.getsize(log_file_path) == 0:
            print("\n--- VALIDATION FAILED ---")
            print("FAILED: Log file is empty; no Branch SDK wire requests were captured.")
            sys.exit(1)
    except OSError:
        pass

    try:
        contract = contract_for(args.scenario) if args.scenario else None
    except UnknownScenario as e:
        print("\n--- VALIDATION FAILED ---")
        print(f"FAILED: {e}")
        sys.exit(1)

    preclear_ids = set()
    if args.preclear:
        preclear_ids = preclear_request_ids(args.preclear)
        if preclear_ids is None:
            print("\n--- VALIDATION FAILED ---")
            print(f"FAILED: Pre-clear capture not found at {args.preclear}")
            sys.exit(1)

    marker = marker_for(args.scenario, args.run_id or None) if args.scenario else None
    resolved = parse_resolved_params(log_file_path)
    errors = validate_entries(entries, contract, resolved, marker, preclear_ids)
    if args.scenario in SCENARIO_REFERRER_LINKS:
        errors.extend(assert_referrer_scenario(
            collapse_retries(entries, preclear_ids), resolved, args.scenario,
            args.run_id or None, args.click_id or None
        ))

    if args.scenario in MID_RUN_CLEAR_SCENARIOS and not args.preclear:
        print()
        print(mid_run_clear_warning(args.scenario))

    if errors:
        print("\n--- VALIDATION FAILED ---")
        for err in errors:
            print(f"FAILED: {err}")
        sys.exit(1)

    print(f"\n--- VALIDATION PASSED ({len(entries)}/{len(entries)} requests valid) ---")
    sys.exit(0)


if __name__ == "__main__":
    main()
