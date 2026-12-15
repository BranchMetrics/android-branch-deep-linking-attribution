# What differs from `master`, and what is broken

> Contributor-facing notes for work on this branch.
> Last updated 2026-09-03, against `6.0.0-beta.0` at 88b3bf28. Every defect below was verified at that commit; re-check before relying on one.

The single most useful page on this branch. Everything here is verifiable in source on `6.0.0-beta.0`.

## Request queue: the most-changed subsystem

Live path:

```text
Branch.java  (requestQueue_ : BranchRequestQueueAdapter)          Branch.java:217, assigned :328
  -> BranchRequestQueueAdapter.kt   (handleNewRequest, unlockProcessWait; reimplements session gating)
    -> BranchRequestQueue.kt        (synchronized List + Channel<Unit> wake-up; single consumer coroutine)
```

**`ServerRequestQueue.java` is orphaned.** It is not on the live path. The only remaining references to it in `src/main` are in comments. It is kept compiling solely for instrumented-test consumers (`ServerRequestTests`, `BranchCPIDTest`, `BranchEventTest`, `BranchPreinstallFileTest`, `BillingGooglePlayTests`, `BranchTestRequestUtil`, `BranchTest`). Do not add production code against it.

**Storage is `Collections.synchronizedList(...)`** (`BranchRequestQueue.kt:109`). The `Channel<Unit>` (`:110`) is only a wake-up signal, not the queue itself. There is **no `Mutex` or `Semaphore`**: master's single-in-flight `Semaphore(1)` guarantee is not enforced here. Serialization is incidental, from one consumer draining the FIFO head.

**Wait locks are still a plain `HashSet<PROCESS_WAIT_LOCK>`** on each `ServerRequest` (`ServerRequest.java:52-57,94`), and the consumer **polls** for locks to clear rather than being woken on release. Retry and timeout use `RequestRetryInfo` on the monotonic clock, with time-based force-unlock heuristics `tryResolveStuckLocks`, `tryResolveStuckSdkInitLock`, and `tryResolveStuckUserAgentLock`.

Constants (`BranchRequestQueue.kt:66-72`): `MAX_ITEMS = 25`, `MAX_RETRY_ATTEMPTS = 5`, `REQUEST_TIMEOUT_MS = 30_000L`, `RETRY_DELAY_MS = 100L`.

**"Needs a session" logic is duplicated** across `ServerRequestQueue.java`, `BranchRequestQueue.kt`, and `BranchRequestQueueAdapter.kt`, and the copies have diverged. Reconcile all of them if you change gating.

### Invariants any queue change must preserve

Both were broken once already. `git log` carries the detail.

- The launch request must be enqueued only after `readLaunchLink()` has written the link to `PrefHelper`, or the request goes out without it.
- `e7e46854`: the retry-count ceiling must apply **only** to requests that are not waiting on a lock. Lock-waiters may fail only via the 30s timeout. `tryResolveStuckLocks` can force-remove a lock at roughly the 10s window; if that was the request's last lock, the retry ceiling applies again. `shouldFailRequest()` (`BranchRequestQueue.kt:376+`) encodes this. Without it, 5 attempts at 100 ms force-fails a waiting request after roughly 500 ms.

## New request paths

Know these before touching OPEN or attribution behavior.

**`sendOpenAfterDeepLink(RequestDeepLink request, JSONObject response)`** (package-private) enqueues a `RequestOpen` targeting `v3/events/open` after every `RequestDeepLink`: with `link_data` when the response matched a link (`+clicked_branch_link`), and without it after a failure. While attribution is off (level `NONE` or tracking disabled) it sends nothing and keeps the open, with that response. It marks the request `responseHandled`, so `BranchRequestQueue.containsDeepLink()` stops counting it.

**`setAutomaticOpenEvents(false)` and `Branch.sendOpen(callback)`.** With `setAutomaticOpenEvents(false)`, the open after `/v3/deeplink`'s response is kept too, and the app sends it with `sendOpen` (or `suspend fun Branch.sendOpen()`). Its callback, `Branch.SendOpenListener`, gets only the error, or null once the open is sent; the link data comes from `requestDeepLinkData`. The `RequestOpen` is built then, so data set before the call, such as request metadata or partner parameters, is on it. The rules:
- Each `requestDeepLinkData` call gets its own open. The SDK keeps one per response (`keptOpens_`), oldest first, and each `sendOpen` sends the oldest. A `sendOpen` with none kept waits (`openWaiters_`): the next response sends the open, or, if no `/v3/deeplink` is queued or sending, the next process background sends one without link data or a launch link. A `sendOpen` made while a kept open can't be sent (attribution off) is stored on the oldest kept open no `sendOpen` asked for yet (`KeptOpen.callback`), and opt-in sends exactly the opens that were asked for or owed.
- Each open sends the launch link fields its own `/v3/deeplink` sent (`RequestDeepLink.launchLinkForOpen`), or, if that request failed before sending, the ones it kept at the call; never the saved ones, which may already be a later call's.
- While attribution is off, only the newest response's open is held, and it waits for both `sendOpen` and opt-in. It takes over the `sendOpen` callbacks of the opens it replaces, and a later `sendOpen` adds to it, so a rotation with a `sendOpen` per call sends one open at opt-in and answers every callback.
- At a process background, `BranchProcessLifecycleObserver` sends every open the app hasn't sent. A `/v3/deeplink` still waiting is marked `sendOpenWhenAnswered`, so its response sends its open.
- `BranchRequestQueue.clear()` (consent off, logout, a Branch key change) keeps every `/v3/deeplink`, queued or sending, so the app's callback always runs. An open already queued is dropped, and `BranchRequestQueueAdapter.clear(errorCode, reason)` answers its callback: `ERR_BRANCH_TRACKING_DISABLED` for consent off, `ERR_OTHER` for logout or a key change.
- With `setAutomaticOpenEvents(false)`, `RequestDeepLink` hands the response over before the app's callback, so a `sendOpen` in the callback sends it. With `setAutomaticOpenEvents(true)`, the callback still comes first, so data set in it reaches the automatic open.
- These methods read the queue while holding `heldOpenLock_`, so the queue must never call them while it holds its own lock.

Integration notes for this option:
- call `requestDeepLinkData` in `onCreate` and `onNewIntent`: only `/v3/deeplink` finds the link that brought a new user;
- call `sendOpen` once per `requestDeepLinkData` call, from its callback or later, once the partner data is set;
- log events after `sendOpen` completes: on a first install, events before the open fail with -101, and the SDK logs one `logAlways` warning.

**Opting in sends the held open.** When tracking goes from off to on (`setConsumerProtectionAttributionLevel` leaving `NONE`, or the deprecated `disableTracking(false)`), `TrackingController` calls `Branch.sendHeldOpen(callback)`:
- if an open is held, it sends it. It carries `link_data` when its `/v3/deeplink` response matched a link, which a call with a link URI gets even while attribution is off. On an install (no bundle token yet), an open whose response matched no link carries the install's first referring params (`installParams`) instead, so the install is credited to the link that brought it even after a later call or a new process replaced the held open. The open's result goes to the consent callback;
- otherwise it sends nothing and completes the callback at once. Either no `/v3/deeplink` has finished yet (for example the level is applied in `Branch.initialize`), and the next one counts the launch, or the latest is still running and sends its open when it finishes, now that attribution is on.
- with `setAutomaticOpenEvents(false)`, a held open also waits for the app's `sendOpen`, unless a background already passed. Until then, opting in sends nothing and completes the callback at once.

While attribution is off, the only deferred deep link looked up is the install referrer's. On an install launch, until the install has its link (`installParams`), `enqueueLaunchRequest` reads the install referrers but not the ad ID: Google Play, Huawei, Samsung and Xiaomi, and Meta's from the Facebook, Instagram and Facebook Lite apps when a Facebook app ID is set. No bundle token is saved while attribution is off, so an install with no link reads them on every launch until opt-in, as `master`'s `/v1/install` does while tracking is off. A click id it finds is sent as `link_identifier` with `tracking_disabled`, and `prepareExecuteWithoutTracking` removes the other referrer fields. Once that `/v3/deeplink` succeeds, `RequestDeepLink` clears the saved click id, because no open clears it while attribution is off and a process that dies before the background would send it again. A call with no URI and no click id fails with `ERR_BRANCH_TRACKING_DISABLED`, and its held open carries no link.

Consent never sends an OPEN of its own: opting in sends only an OPEN held while attribution was off, and changing between non-`NONE` levels sends none.

Nothing sends an OPEN when the process comes to the foreground (EMT-4479). Each `requestDeepLinkData` call sends its own OPEN, whenever the app makes it, even when another call's OPEN is still waiting to be sent. This diverges from iOS 4.0, which still sends an OPEN when the app becomes active (`automaticOpenEvents` defaults to YES).

**`sessionParams` is cleared at a process background and at `Branch.initialize`**, as on iOS. `BranchProcessLifecycleObserver.onStop` (`ProcessLifecycleOwner`, so not on rotation) also clears the saved launch link (`link_click_id`, app link, push identifier, external intent URI and extras), because while attribution is off no open succeeds to clear it and the next launch would carry it. It keeps `sessionParams` only while a `/v3/deeplink` is queued or executing, because an open never writes them. It skips the link clear while `containsDeepLinkOrOpen()` finds a request queued or executing; the skipped link clear then runs at the next `readLaunchLink` that finds no deep link or open in the queue, before it reads the new link (`launchLinkClearOwed_`). With `setAutomaticOpenEvents(false)` the observer first sends the open the app hasn't sent (`Branch.sendOpenAtBackground`), so the clear waits for it; otherwise it sends no requests.

**`requestDeepLinkData(uri, callback)`** (`Branch.java`, public) manually resolves a URI. It builds a `RequestDeepLink` (`RequestDeepLink.kt`, a `ServerRequestInitSession` subclass) hitting the new `v3/deeplink` endpoint (`Defines.RequestPath.Deeplink`) and routes it through `requestQueue_.handleNewRequest(...)`. `readLaunchLink` clears the saved launch link (unless the Activity's intent was already read, as after a rotation), saves the URI's `link_click_id`, app link or scheme URI to prefs, and the request keeps a copy (`RequestDeepLink.keepLaunchLink`). It reads nothing for the first call from a screen Android rebuilt after its link was read (`BranchLaunchScreenObserver.takeRebuildCall`), until that screen gets another intent or pauses; Android pauses a screen before `onNewIntent`, so a call from `onResume` still counts as the rebuilt screen's. Once that call is taken, the screen's later calls on the same intent read it as already read (`BranchLaunchScreenObserver.isTakenRebuildIntent`, checked by `isIntentParamsAlreadyConsumed`), because Android's copy of the intent has no `BranchLinkUsed`. A call that reads no new link, that one or a call on an intent already read, sends no link while an earlier call's request is queued or executing, or its open is kept for `sendOpen` or held while attribution is off, unless that open is an earlier visit's (`RequestDeepLink.keepNoLaunchLink`). A visit ends at each process background, and each call keeps the visit it was made in (`RequestDeepLink.visit`, from `Branch.visit_`), so an open is an earlier visit's when its call came before the last background, even if its response arrived after it. An earlier visit's `/v3/deeplink` still counts while it waits, because the saved link isn't cleared until it finishes. This is decided at either attribution level, because the level can change before either response. Its open sends no `link_data` and no launch link fields, and while attribution is off it doesn't replace the held open, which stays the earlier call's; it only adds its `sendOpen` to it. A held open from an earlier visit it replaces, as any later visit's open does; two calls of one visit still fold when both responses arrive after the background. Its `/v3/deeplink` sends no link and not the install referrer's `link_identifier` (`putLaunchLink`'s `keepReferrerLink`), except while attribution is off at send time: a `/v3/deeplink` with no link isn't sent then, so it sends the saved link and its callback still gets it. Its response doesn't overwrite `sessionParams`, so its callback and `getLatestReferringParams()` still report the earlier call's link. If the suspend `requestDeepLinkData`'s caller is cancelled while its request is still queued, `BranchRequestQueue.removeCancelled` hands that request's launch link to the next queued `RequestDeepLink` that sends none because of it (`RequestDeepLink.takeLaunchLink`). Otherwise it keeps the saved link, which a request cancelled before sending left unsent. At send time `putLaunchLink` replaces the launch link fields in the post with that copy, removing any it lacks, because a later call, an open's success or consent off can change the saved ones before it sends. The one exception is a first install: `link_identifier` (and the app link of a full app conversion), which the install referrer saves after the call, still comes from prefs when the copy has none. On success it writes `sessionParams`, fires the callback with `latestReferringParams`, and chains a `sendOpenAfterDeepLink(request, response)`, which holds the OPEN while attribution is off. With `setAutomaticOpenEvents(false)`, it hands the response to `sendOpenAfterDeepLink` after writing `sessionParams` and before the callback. On failure it sends the OPEN without `link_data`, still with its own launch link. It is coroutine-friendly and intended to be called from a `LifecycleScope`.

## Other beta subsystems

- **`ModernLinkGenerator.kt`** is the coroutine link-creation path replacing the AsyncTask pattern, and it establishes the branch's async idiom: per-class `CoroutineScope(SupervisorJob() + Dispatchers.IO)` with a `shutdown()`, `withTimeout` for cancellation, a single `runBlocking` or `scope.launch { ... withContext(Main) { callback } }` bridge for Java callers, and sealed exceptions mapped back to `BranchError`. **Reuse this idiom** for new async code.
- **`BranchSessionState*.kt`** is the sealed session state (`Uninitialized`, `Initializing`, `Initialized`, `Resetting`, `Failed`) in a `MutableStateFlow` (`BranchSessionStateManager`, `BranchSessionStateProvider`). The StateFlow is currently consumed via `.value`, `instanceof`, and manual listeners, not reactively collected.
- **`network/BranchAsyncNetworkLayer.kt`** is the coroutine network layer with non-blocking `delay()` backoff.
- **`modernization/`** holds `PublicApiRegistry`, `wrappers/PreservedBranchApi.kt` (legacy API shims), and `core/ModernBranchCore.kt` (the new reactive session entry point).
- **Logging.** `BranchLogger` has levels `ERROR` through `VERBOSE` and no separate trace channel. Per `604fd770`, route internal and queue trace through the existing `.v()` level. **Do not add a second logging gate.** Trace lines are prose with an all-caps label, for example `STUCK_LOCK_DETECTION:`, not `key=value` pairs, so grepping a field name will not find them.

## Public API diff is report-only

`apiCompatibilityReport` (`Branch-SDK/build.gradle.kts:418`, `bf422f32`) diffs the public API against a hardcoded last-5.x-release Maven coordinate. It is **not wired into any workflow** and does not fail the build without `-PapiDiffStrict`. There is no baseline artifact to update. Running it is informational. Intentional API changes are expected on the beta.

## Removed and restored APIs

Check `git log` before assuming an API's state. `InitSessionBuilder`, with its `reInit()` and `isReInitializing`, is removed. `Branch.notifyNativeToInit()` and the branch.json `deferInitForPluginRuntime` key are deprecated and do nothing: nothing starts a launch on its own any more, so a plugin calls `requestDeepLinkData` once its runtime is ready. Some 5.x source-compat aliases were deliberately restored earlier in the beta: the no-arg `Branch.logout()`, a relocated LATD listener alias, and the synchronous deep-link param getters.
