package io.branch.referral

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import io.branch.referral.network.BranchRemoteInterface
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * EMT-4087: one tap on a link is credited once. When Android rebuilds the screen a link opened, after a
 * configuration change or after it ended the app's process, the launch is sent without the link.
 */
class LaunchScreenRebuildTest : BranchTestBase() {

    /** Records every `/v3/deeplink` and `/v3/events/open`, and matches a deeplink that sends a link. */
    private class RecordingRemote : BranchRemoteInterface() {
        val deepLinks = CopyOnWriteArrayList<JSONObject>()
        val opens = CopyOnWriteArrayList<JSONObject>()

        // Holds the first /v3/deeplink's response, as a slow network does, until released.
        @Volatile var holdFirstDeepLink = false
        val firstDeepLinkReleased = CountDownLatch(1)
        @Volatile var failFirstDeepLink = false
        // Holds the first /v3/events/open's response until released.
        @Volatile var holdFirstOpen = false
        val firstOpenReleased = CountDownLatch(1)
        @Volatile var failFirstOpen = false
        // Matches every /v3/deeplink, also one that sends no link, as a deferred deep link match on an install does.
        @Volatile var matchEveryDeepLink = false

        override fun doRestfulGet(url: String?): BranchResponse = BranchResponse("{}", 200)

        override fun doRestfulPost(url: String?, payload: JSONObject?): BranchResponse = when {
            url.orEmpty().endsWith("v3/deeplink") -> {
                val body = JSONObject(payload.toString())
                deepLinks.add(body)
                if (holdFirstDeepLink && deepLinks.size == 1) firstDeepLinkReleased.await(10, TimeUnit.SECONDS)
                when {
                    failFirstDeepLink && deepLinks.size == 1 -> BranchResponse("{}", 500)
                    matchEveryDeepLink || LINK_FIELDS.any { body.has(it) } -> BranchResponse(CLICKED_BODY, 200)
                    else -> BranchResponse(ORGANIC_BODY, 200)
                }
            }
            url.orEmpty().endsWith("v3/events/open") -> {
                opens.add(JSONObject(payload.toString()))
                if (holdFirstOpen && opens.size == 1) firstOpenReleased.await(10, TimeUnit.SECONDS)
                if (failFirstOpen && opens.size == 1) BranchResponse("{}", 500) else BranchResponse(OPEN_RESPONSE, 200)
            }
            else -> BranchResponse("{}", 200)
        }
    }

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var remote: RecordingRemote

    @Before
    override fun setUpBase() {
        super.setUpBase()
        Branch.shutDown()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.INTERNET)
        Branch.initialize(context, BranchConfiguration.Builder("key_live_test123").build())
        Branch._userAgentString = "test-agent"
        remote = RecordingRemote()
        Branch.getInstance().setBranchRemoteInterface(remote)
    }

    @After
    override fun tearDownBase() {
        setReferrerInstallId(PrefHelper.NO_STRING_VALUE)
        setProcessState(Lifecycle.State.CREATED)
        // A request still being sent or handled when Branch.shutDown() cancels the queue calls handleFailure, which
        // reaches the next test's Branch instance through Branch.getInstance(). Let each one finish first.
        awaitDeepLinksAndOpensFinished()
        super.tearDownBase()
        Branch.shutDown()
        Branch._userAgentString = ""
    }

    @Test
    fun activityCall_afterAndroidEndedTheApp_sendsNoLink() {
        val first = screen(linkIntent(LINK_A)).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)

        // Android rebuilds the screen with its own copy of the intent that opened it.
        val rebuilt = screen(linkIntent(LINK_A)).create(saved)
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(2)

        assertCredited(0, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertNotCredited(1)
    }

    @Test
    fun activityCall_afterAndroidEndedTheApp_doesNotSendTheClickIdAgain() {
        val first = screen(linkIntent(SCHEME_LINK)).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)

        // Android's copy still has the click id the first read took out of the screen's intent.
        val rebuilt = screen(linkIntent(SCHEME_LINK)).create(saved)
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(2)

        assertCredited(0, Defines.Jsonkey.LinkIdentifier.key)
        assertNotCredited(1)
    }

    @Test
    fun activityCall_afterAndroidEndedTheApp_theRebuiltScreensNextCallSendsNoLink() {
        val first = screen(linkIntent(LINK_A)).create().start()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)

        // The rebuilt screen calls from onStart, and again when the user comes back to it from another screen.
        val rebuilt = screen(linkIntent(LINK_A)).create(saved).start()
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(2)
        rebuilt.resume().pause().stop().restart().start()
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(3)

        assertCredited(0, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertNotCredited(1)
        assertNotCredited(2)
    }

    @Test
    fun activityCall_clickIdLink_afterAndroidEndedTheApp_theRebuiltScreensNextCallSendsNoLink() {
        val first = screen(linkIntent(SCHEME_LINK)).create().start()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)

        // Android's copy of the intent still has the click id, which the first call stripped from the original.
        val rebuilt = screen(linkIntent(SCHEME_LINK)).create(saved).start()
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(2)
        rebuilt.resume().pause().stop().restart().start()
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(3)

        assertCredited(0, Defines.Jsonkey.LinkIdentifier.key)
        assertNotCredited(1)
        assertNotCredited(2)
    }

    @Test
    fun uriCall_afterAConfigurationChange_sendsNoLink() {
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(intent.data) { _, _ -> }
        awaitOpens(1)
        val saved = Bundle().also { first.saveInstanceState(it) }

        // A configuration change rebuilds the screen with the same intent.
        val rotated = screen(intent).create(saved)
        Branch.getInstance().requestDeepLinkData(rotated.get().intent.data) { _, _ -> }
        awaitOpens(2)

        assertCredited(0, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertNotCredited(1)
    }

    @Test
    fun uriCall_afterTheRebuiltScreenResumed_isANewTap() {
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(intent.data) { _, _ -> }
        awaitOpens(1)
        val saved = Bundle().also { first.saveInstanceState(it) }
        val rotated = screen(intent).create(saved)
        Branch.getInstance().requestDeepLinkData(intent.data) { _, _ -> }
        awaitOpens(2)
        rotated.start().resume()

        // The user taps the link again; onNewIntent calls with it without setIntent.
        Branch.getInstance().requestDeepLinkData(Uri.parse(LINK_A)) { _, _ -> }
        awaitOpens(3)

        assertNotCredited(1)
        assertCredited(2, Defines.Jsonkey.AndroidAppLinkURL.key)
    }

    @Test
    fun activityCall_rebuiltScreenThenANewLinkThroughOnNewIntent_creditsTheNewLink() {
        val first = screen(linkIntent(LINK_A)).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)
        val rebuilt = screen(linkIntent(LINK_A)).create(saved)
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(2)

        rebuilt.get().intent = linkIntent(LINK_C)
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(3)

        assertNotCredited(1)
        assertCredited(2, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertEquals(LINK_C, remote.deepLinks[2].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
    }

    @Test
    fun rebuiltScreenAndANewLinkCalledBackToBack_eachSendsItsOpen_andTheNewLinkIsCredited() {
        val first = screen(linkIntent(LINK_A)).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)

        // Android rebuilds the screen, whose onCreate calls, then hands it link C through onNewIntent.
        val rebuilt = screen(linkIntent(LINK_A)).create(saved)
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        rebuilt.get().intent = linkIntent(LINK_C)
        Branch.getInstance().requestDeepLinkData(rebuilt.get()) { _, _ -> }
        awaitOpens(3)

        assertNotCredited(1)
        assertEquals(LINK_C, remote.deepLinks[2].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
        val credited = remote.opens.drop(1).filter { it.has(LINK_DATA) }
        assertEquals("one of the two opens credits a link: ${remote.opens}", 1, credited.size)
        assertEquals(LINK_C, credited[0].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
    }

    @Test
    fun activityCall_screenRebuiltBeforeTheFirstDeepLinkReturns_creditsTheLinkOnceAndRoutesTheRebuiltScreen() {
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)

        // The user turns the phone while the first /v3/deeplink is still waiting for its response.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        val rebuiltParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(rotated.get()) { params, _ -> rebuiltParams.set(params) }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertCreditedOnce(LINK_A)
        assertNotCredited(1)
        assertRoutesToTheLink(rebuiltParams.get())
    }

    @Test
    fun uriCall_screenRebuiltBeforeTheFirstDeepLinkReturns_creditsTheLinkOnceAndRoutesTheRebuiltScreen() {
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(intent.data) { _, _ -> }
        awaitDeepLinks(1)

        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        val rebuiltParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(rotated.get().intent.data) { params, _ -> rebuiltParams.set(params) }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertCreditedOnce(LINK_A)
        assertNotCredited(1)
        assertRoutesToTheLink(rebuiltParams.get())
    }

    @Test
    fun activityCall_calledTwiceForOneLaunch_creditsTheLinkOnceAndRoutesBothCalls() {
        val screen = screen(linkIntent(LINK_A)).create()
        remote.holdFirstDeepLink = true
        val firstParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(screen.get()) { params, _ -> firstParams.set(params) }
        awaitDeepLinks(1)

        // The app calls again for the same launch, as from both onStart and onNewIntent.
        val secondParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(screen.get()) { params, _ -> secondParams.set(params) }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertCreditedOnce(LINK_A)
        assertNotCredited(1)
        assertRoutesToTheLink(firstParams.get())
        assertRoutesToTheLink(secondParams.get())
    }

    @Test
    fun uriCall_calledTwiceForOneLaunch_creditsTheLinkOnceAndRoutesBothCalls() {
        val intent = linkIntent(LINK_A)
        screen(intent).create()
        remote.holdFirstDeepLink = true
        val firstParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(intent.data) { params, _ -> firstParams.set(params) }
        awaitDeepLinks(1)

        // The app calls again for the same launch, as from both onStart and onNewIntent.
        val secondParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(intent.data) { params, _ -> secondParams.set(params) }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertCreditedOnce(LINK_A)
        assertNotCredited(1)
        assertRoutesToTheLink(firstParams.get())
        assertRoutesToTheLink(secondParams.get())
    }

    @Test
    fun installFromALink_openedFromTheIcon_twoCallsForOneLaunch_creditTheInstallsLinkOnce() {
        val referrerRead = CountDownLatch(1)
        useInstallReferrer(REFERRER_CLICK_ID, referrerRead)
        val launcher = screen(launcherIntent()).create()
        Branch.getInstance().requestDeepLinkData(launcher.get()) { _, _ -> }
        // The app calls again for the same launch, as from both onCreate and onStart.
        Branch.getInstance().requestDeepLinkData(launcher.get()) { _, _ -> }
        referrerRead.countDown()
        awaitOpens(2)

        assertInstallsLinkCreditedOnce()
    }

    @Test
    fun installFromALink_openedFromTheIcon_rotationBeforeTheFirstResponse_creditsTheInstallsLinkOnce() {
        val referrerRead = CountDownLatch(1)
        useInstallReferrer(REFERRER_CLICK_ID, referrerRead)
        val intent = launcherIntent()
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }
        referrerRead.countDown()
        awaitOpens(2)

        assertInstallsLinkCreditedOnce()
    }

    @Test
    fun installFromALink_openedFromTheIcon_splashThenMainScreenBothCall_creditsTheInstallsLinkOnce() {
        val referrerRead = CountDownLatch(1)
        useInstallReferrer(REFERRER_CLICK_ID, referrerRead)
        val splash = screen(launcherIntent()).create()
        Branch.getInstance().requestDeepLinkData(splash.get()) { _, _ -> }
        // The splash screen forwards its intent to the main screen, which calls too.
        val main = screen(Intent(splash.get().intent)).create()
        Branch.getInstance().requestDeepLinkData(main.get()) { _, _ -> }
        referrerRead.countDown()
        awaitOpens(2)

        assertInstallsLinkCreditedOnce()
    }

    @Test
    fun activityCall_calledTwiceForOneLaunch_andTheFirstDeepLinkFails_theSecondCreditsAndRoutesTheLink() {
        // Not an install, whose open would carry the install's link.
        PrefHelper.getInstance(context).randomizedBundleToken = "rbt"
        remote.failFirstDeepLink = true
        remote.holdFirstDeepLink = true
        val screen = screen(linkIntent(LINK_A)).create()
        Branch.getInstance().requestDeepLinkData(screen.get()) { _, _ -> }
        awaitDeepLinks(1)
        val secondParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(screen.get()) { params, _ -> secondParams.set(params) }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertEquals(LINK_A, remote.deepLinks[1].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
        assertCreditedOnce(LINK_A)
        assertFalse("the failed call's open carries the link: ${remote.opens[0]}",
            remote.opens[0].has(Defines.Jsonkey.AndroidAppLinkURL.key))
        assertRoutesToTheLink(secondParams.get())
    }

    @Test
    fun rotationWhileTheFirstOpenIsOnTheNetwork_andItFails_theRotatedScreensCallCreditsTheLink() {
        remote.holdFirstOpen = true
        remote.failFirstOpen = true
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpensSent(1)

        // The user turns the phone while the first /v3/events/open is on the network, and that open fails.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }
        remote.firstOpenReleased.countDown()
        awaitOpens(2)

        assertEquals(LINK_A, remote.deepLinks[1].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
        assertTrue("the second open credits the link: ${remote.opens[1]}", remote.opens[1].has(LINK_DATA))
    }

    @Test
    fun firstDeepLinkFails_aLaterCallWithItsOwnLink_sendsItsOwnLink() {
        PrefHelper.getInstance(context).randomizedBundleToken = "rbt"
        remote.failFirstDeepLink = true
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(Uri.parse(LINK_A)) { _, _ -> }
        awaitDeepLinks(1)
        Branch.getInstance().requestDeepLinkData(Uri.parse(LINK_C)) { _, _ -> }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertEquals(LINK_C, remote.deepLinks[1].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
        assertCreditedOnce(LINK_C)
    }

    @Test
    fun launchFromTheIcon_withALinkSavedBeforeAndroidEndedTheApp_sendsNoLink() {
        // The earlier launch's process ended before its /v3/events/open succeeded and before the app went to the background.
        val prefs = PrefHelper.getInstance(context)
        prefs.randomizedBundleToken = "rbt"
        prefs.appLink = LINK_A
        prefs.externalIntentUri = LINK_A
        val launcher = screen(launcherIntent()).create().start()
        Branch.getInstance().requestDeepLinkData(launcher.get()) { _, _ -> }
        awaitOpens(1)

        assertNotCredited(0)
    }

    @Test
    fun pushOpensAScreen_whileAnEarlierCallIsOnTheNetwork_sendsThePushLink() {
        PrefHelper.getInstance(context).randomizedBundleToken = "rbt"
        remote.holdFirstDeepLink = true
        val launcher = screen(launcherIntent()).create()
        Branch.getInstance().requestDeepLinkData(launcher.get()) { _, _ -> }
        awaitDeepLinks(1)
        val push = screen(Intent(Intent.ACTION_MAIN).putExtra(Defines.IntentKeys.BranchURI.key, PUSH_LINK)).create()
        Branch.getInstance().requestDeepLinkData(push.get()) { _, _ -> }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertEquals(PUSH_LINK, remote.deepLinks[1].optString(Defines.Jsonkey.AndroidPushIdentifier.key))
    }

    @Test
    fun activityCall_screenRebuiltAfterTheFirstOpenFailed_sendsTheSavedLink() {
        remote.failFirstOpen = true
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)

        // No earlier request is left to credit the link, as when a rotation cancelled it before it was sent.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }
        awaitOpens(2)

        assertCredited(1, Defines.Jsonkey.AndroidAppLinkURL.key)
    }

    @Test
    fun automaticOpensOff_screenRebuiltBeforeTheAppSendsTheOpen_creditsTheLinkOnceAndRoutesTheRebuiltScreen() {
        Branch.shutDown()
        Branch.initialize(context, BranchConfiguration.Builder("key_live_test123").setAutomaticOpenEvents(false).build())
        Branch.getInstance().setBranchRemoteInterface(remote)
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)
        settle(300)

        // The first call's open waits for sendOpen when the user turns the phone.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        val rebuiltParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(rotated.get()) { params, _ -> rebuiltParams.set(params) }
        awaitDeepLinks(2)
        settle(300)
        Branch.getInstance().sendOpen(null)
        Branch.getInstance().sendOpen(null)
        awaitOpens(2)

        assertCreditedOnce(LINK_A)
        assertNotCredited(1)
        assertRoutesToTheLink(rebuiltParams.get())
    }

    @Test
    fun installLaunch_referrerReadFinishesAfterTheScreenWasRebuilt_theRebuiltCallSendsNoClickId() {
        val referrerRead = CountDownLatch(1)
        useInstallReferrer(REFERRER_CLICK_ID, referrerRead)
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }

        // The user turns the phone before the install referrer read finishes.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }
        referrerRead.countDown()
        awaitOpens(2)

        assertEquals(REFERRER_CLICK_ID, remote.deepLinks[0].optString(Defines.Jsonkey.LinkIdentifier.key))
        assertNotCredited(1)
    }

    @Test
    fun installLaunch_screenRebuiltAndTheFirstOpenFailed_theRebuiltCallsOpenSendsNoClickId() {
        useInstallReferrer(REFERRER_CLICK_ID)
        remote.failFirstOpen = true
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)

        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        // The failed open left the referrer's click id saved.
        assertFalse("open 1 sends the referrer's click id: ${remote.opens[1]}", remote.opens[1].has(Defines.Jsonkey.LinkIdentifier.key))
        assertNotCredited(1)
    }

    @Test
    fun installLaunch_serverAlsoMatchesTheRebuiltCallsDeepLink_creditsTheLinkOnce() {
        remote.matchEveryDeepLink = true
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)

        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertCreditedOnce(LINK_A)
        assertNotCredited(1)
    }

    @Test
    fun activityCall_restoredScreenThatMakesNoOnCreateCall_creditsTheLinkFromOnNewIntent() {
        val first = screen(linkIntent(LINK_A)).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)

        // A singleTask screen handles its intent only when savedInstanceState is null. Android rebuilds
        // it for the user's tap on link C, then onNewIntent calls setIntent(C) and requestDeepLinkData.
        val restored = screen(linkIntent(LINK_A)).create(saved)
        restored.get().intent = linkIntent(LINK_C)
        Branch.getInstance().requestDeepLinkData(restored.get()) { _, _ -> }
        awaitOpens(2)

        assertCredited(1, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertEquals(LINK_C, remote.deepLinks[1].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
    }

    @Test
    fun uriCall_restoredScreenThatMakesNoOnCreateCall_creditsTheLinkFromOnNewIntent() {
        val first = screen(linkIntent(LINK_A)).create()
        Branch.getInstance().requestDeepLinkData(first.get().intent.data) { _, _ -> }
        awaitOpens(1)
        val saved = backgroundAndSave(first)

        val restored = screen(linkIntent(LINK_A)).create(saved)
        restored.get().intent = linkIntent(LINK_C)
        Branch.getInstance().requestDeepLinkData(restored.get().intent.data) { _, _ -> }
        awaitOpens(2)

        assertCredited(1, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertEquals(LINK_C, remote.deepLinks[1].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
    }

    @Test
    fun uriCall_rebuiltScreenCallsOnceItResumed_sendsNoLink() {
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        Branch.getInstance().requestDeepLinkData(intent.data) { _, _ -> }
        awaitOpens(1)

        // A Compose LaunchedEffect or repeatOnLifecycle(RESUMED) calls once the rebuilt screen resumes.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) }).start().resume()
        Branch.getInstance().requestDeepLinkData(rotated.get().intent.data) { _, _ -> }
        awaitOpens(2)

        assertCredited(0, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertNotCredited(1)
    }

    @Test
    fun installLaunch_attributionTurnedOffBeforeTheFirstDeepLinkReturns_optInCreditsTheLinkOnce() {
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }

        // A consent prompt turns attribution off before either response.
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)
        remote.firstDeepLinkReleased.countDown()
        awaitDeepLinks(2)
        // The user opts in after both responses are handled.
        awaitDeepLinksAnswered()
        settle(300)
        assertEquals("no open is sent while attribution is off: ${remote.opens}", 0, remote.opens.size)
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.FULL)
        awaitOpens(1)

        assertCreditedOnce(LINK_A)
    }

    @Test
    fun attributionOffForBothCalls_optInBeforeEitherResponse_creditsTheLinkOnce() {
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }

        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.FULL)
        remote.firstDeepLinkReleased.countDown()
        awaitOpens(2)

        assertCreditedOnce(LINK_A)
        assertNotCredited(1)
    }

    @Test
    fun attributionOff_screenRebuiltBeforeTheFirstDeepLinkReturns_routesTheRebuiltScreen_andOptInCreditsTheLinkOnce() {
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)

        // While attribution is off a /v3/deeplink with no link isn't sent, so the rebuilt screen's call sends the link.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        val rebuiltParams = AtomicReference<JSONObject?>()
        Branch.getInstance().requestDeepLinkData(rotated.get()) { params, _ -> rebuiltParams.set(params) }
        remote.firstDeepLinkReleased.countDown()
        awaitDeepLinks(2)
        // The user opts in after both responses are handled.
        awaitDeepLinksAnswered()
        settle(300)
        assertEquals(LINK_A, remote.deepLinks[1].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
        assertRoutesToTheLink(rebuiltParams.get())

        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.FULL)
        awaitOpens(1)

        assertCreditedOnce(LINK_A)
    }

    @Test
    fun attributionOff_linkThenReturnFromRecents_optInSendsTheReturnsOpen() {
        // Not an install, whose open would carry the install's link.
        PrefHelper.getInstance(context).randomizedBundleToken = "rbt"
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)
        val first = screen(linkIntent(LINK_A)).create()
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)
        awaitDeepLinksAnswered()

        // Home, then back from recents: the screen calls again on the intent it already read.
        setProcessState(Lifecycle.State.RESUMED)
        setProcessState(Lifecycle.State.CREATED)
        settle(300)
        setProcessState(Lifecycle.State.RESUMED)
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        settle(300)
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.FULL)
        awaitOpens(1)

        assertTheReturnsOpenIsSent()
    }

    @Test
    fun attributionOff_firstDeepLinkAnsweredInTheBackground_optInSendsTheReturnsOpen() {
        PrefHelper.getInstance(context).randomizedBundleToken = "rbt"
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)
        val first = screen(linkIntent(LINK_A)).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)

        // Home while the /v3/deeplink is on a slow network; its response arrives in the background.
        setProcessState(Lifecycle.State.RESUMED)
        setProcessState(Lifecycle.State.CREATED)
        settle(300)
        remote.firstDeepLinkReleased.countDown()
        awaitDeepLinksAnswered()
        setProcessState(Lifecycle.State.RESUMED)
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        settle(300)
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.FULL)
        awaitOpens(1)

        assertTheReturnsOpenIsSent()
    }

    @Test
    fun attributionOff_rotationThenHomeBeforeEitherResponse_optInCreditsTheLinkOnce() {
        PrefHelper.getInstance(context).randomizedBundleToken = "rbt"
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)
        val intent = linkIntent(LINK_A)
        val first = screen(intent).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)

        // The user turns the phone and presses Home while the /v3/deeplink is on a slow network. Both
        // responses arrive in the background, and the two calls are still one visit.
        val rotated = screen(intent).create(Bundle().also { first.saveInstanceState(it) })
        Branch.getInstance().requestDeepLinkData(rotated.get()) { _, _ -> }
        setProcessState(Lifecycle.State.RESUMED)
        setProcessState(Lifecycle.State.CREATED)
        settle(300)
        remote.firstDeepLinkReleased.countDown()
        awaitDeepLinks(2)
        awaitDeepLinksAnswered()

        // Back from recents, with no call: this app calls only from onCreate. Then the user opts in.
        setProcessState(Lifecycle.State.RESUMED)
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.FULL)
        awaitOpens(1)

        assertCreditedOnce(LINK_A)
    }

    @Test
    fun attributionOff_returnFromRecentsBeforeTheFirstDeepLinkReturns_optInSendsTheReturnsOpen() {
        PrefHelper.getInstance(context).randomizedBundleToken = "rbt"
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)
        val first = screen(linkIntent(LINK_A)).create()
        remote.holdFirstDeepLink = true
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        awaitDeepLinks(1)

        // Home and back from recents while the /v3/deeplink is still on a slow network.
        setProcessState(Lifecycle.State.RESUMED)
        setProcessState(Lifecycle.State.CREATED)
        settle(300)
        setProcessState(Lifecycle.State.RESUMED)
        Branch.getInstance().requestDeepLinkData(first.get()) { _, _ -> }
        remote.firstDeepLinkReleased.countDown()
        awaitDeepLinks(2)
        awaitDeepLinksAnswered()
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.FULL)
        awaitOpens(1)

        assertTheReturnsOpenIsSent()
    }

    @Test
    fun suspendCall_cancelledAfterALaterCallLeftTheLinkToIt_theLaterCallCreditsTheLink() {
        val referrerRead = CountDownLatch(1)
        useInstallReferrer(REFERRER_CLICK_ID, referrerRead)
        val splash = screen(linkIntent(LINK_A)).create()
        // A splash screen calls from its lifecycleScope; on an install its request waits for the install referrer.
        val splashCall = CoroutineScope(Dispatchers.IO).launch { Branch.getInstance().requestDeepLinkData(splash.get()) }
        awaitQueueSize(1)

        // It forwards its intent, already read, to the main screen, which calls, then finishes.
        val main = screen(Intent(splash.get().intent)).create()
        Branch.getInstance().requestDeepLinkData(main.get()) { _, _ -> }
        runBlocking { splashCall.cancel(); splashCall.join() }
        referrerRead.countDown()
        awaitOpens(1)

        assertEquals("only the main screen's /v3/deeplink is sent: ${remote.deepLinks}", 1, remote.deepLinks.size)
        assertCredited(0, Defines.Jsonkey.AndroidAppLinkURL.key)
        assertEquals(LINK_A, remote.deepLinks[0].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
    }

    @Test
    fun screenWithAnUnreadLink_savesNoMark() {
        val first = screen(linkIntent(LINK_A)).create()
        val saved = Bundle().also { first.saveInstanceState(it) }

        assertFalse(saved.getBoolean(BranchLaunchScreenObserver.KEY_LINK_USED, false))
    }

    private fun screen(intent: Intent): ActivityController<Activity> = Robolectric.buildActivity(Activity::class.java, intent)

    private fun linkIntent(link: String) = Intent(Intent.ACTION_VIEW, Uri.parse(link))

    /** The app opened from its icon: no link in the intent. */
    private fun launcherIntent() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    /** One open credits the install referrer's link, and the second call's /v3/deeplink doesn't send it. */
    private fun assertInstallsLinkCreditedOnce() {
        assertEquals("one open credits the install's link: ${remote.opens}", 1, remote.opens.count { it.has(LINK_DATA) })
        assertTrue("open 0 credits the install's link: ${remote.opens[0]}", remote.opens[0].has(LINK_DATA))
        assertEquals(REFERRER_CLICK_ID, remote.deepLinks[0].optString(Defines.Jsonkey.LinkIdentifier.key))
        assertNotCredited(1)
    }

    /** Home, then Android saves the screen, as before it ends the app's process. */
    private fun backgroundAndSave(screen: ActivityController<Activity>): Bundle {
        setProcessState(Lifecycle.State.RESUMED)
        setProcessState(Lifecycle.State.CREATED)
        settle(300)
        return Bundle().also { screen.saveInstanceState(it) }
    }

    private fun assertCredited(index: Int, field: String) {
        assertTrue("deeplink $index sends its link: ${remote.deepLinks[index]}", remote.deepLinks[index].has(field))
        assertTrue("open $index credits the link: ${remote.opens[index]}", remote.opens[index].has(LINK_DATA))
    }

    private fun assertNotCredited(index: Int) {
        for (field in LINK_FIELDS) {
            assertFalse("deeplink $index sends $field: ${remote.deepLinks[index]}", remote.deepLinks[index].has(field))
        }
        assertFalse("open $index credits a link: ${remote.opens[index]}", remote.opens[index].has(LINK_DATA))
    }

    /** The callback, and getLatestReferringParams() after it, report the link. */
    private fun assertRoutesToTheLink(params: JSONObject?) {
        assertTrue("the callback reports the link: $params", params?.optBoolean(CLICKED) == true)
        val latest = Branch.getInstance().latestReferringParams
        assertTrue("getLatestReferringParams() reports the link: $latest", latest.optBoolean(CLICKED))
    }

    /** The one open sent at opt-in is the return from recents', not the earlier visit's, as on 6.0.0-beta.5. */
    private fun assertTheReturnsOpenIsSent() {
        assertFalse("the return's open credits the earlier link: ${remote.opens[0]}", remote.opens[0].has(LINK_DATA))
        assertFalse("the return's open carries the earlier link: ${remote.opens[0]}",
            remote.opens[0].has(Defines.Jsonkey.AndroidAppLinkURL.key))
    }

    private fun assertCreditedOnce(link: String) {
        val credited = remote.opens.filter { it.has(LINK_DATA) }
        assertEquals("one open credits a link: ${remote.opens}", 1, credited.size)
        assertEquals(link, credited[0].optString(Defines.Jsonkey.AndroidAppLinkURL.key))
    }

    /** The install referrer read saves clickId, as a click-through install's does, once release is counted down. */
    private fun useInstallReferrer(clickId: String, release: CountDownLatch? = null) {
        setReferrerInstallId(clickId)
        val observer = object : SystemObserver() {
            override fun fetchAdId(context: Context, callback: AdsParamsFetchEvents?) {
                thread { callback?.onAdsParamsFetchFinished() }
            }

            override fun fetchInstallReferrer(context: Context, callback: InstallReferrerFetchEvents?) {
                thread {
                    release?.await(10, TimeUnit.SECONDS)
                    PrefHelper.getInstance(context).linkClickIdentifier = clickId
                    callback?.onInstallReferrersFinished()
                }
            }
        }
        DeviceInfo::class.java.getDeclaredField("systemObserver_").apply { isAccessible = true }
            .set(DeviceInfo.getInstance(), observer)
    }

    private fun setReferrerInstallId(clickId: String) {
        AppStoreReferrer::class.java.getDeclaredField("installID_").apply { isAccessible = true }.set(null, clickId)
    }

    private fun setProcessState(state: Lifecycle.State) {
        (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).currentState = state
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }

    private fun awaitDeepLinks(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (remote.deepLinks.size < count && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(count, remote.deepLinks.size)
    }

    /** Until every /v3/deeplink queued or sent has its response handled, and its open sent, kept or held. */
    private fun awaitDeepLinksAnswered() {
        val deadline = System.currentTimeMillis() + 10_000
        while (Branch.getInstance().requestQueue_.containsDeepLink() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertFalse("a /v3/deeplink is still waiting", Branch.getInstance().requestQueue_.containsDeepLink())
    }

    /** Until no /v3/deeplink or /v3/events/open is queued, being sent or having its response handled. */
    private fun awaitDeepLinksAndOpensFinished() {
        val deadline = System.currentTimeMillis() + 10_000
        while (Branch.getInstance().requestQueue_.containsDeepLinkOrOpen() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private fun awaitQueueSize(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (Branch.getInstance().requestQueue_.getSize() < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(count, Branch.getInstance().requestQueue_.getSize())
    }

    /** Until count /v3/events/open reached the server, whatever their responses. */
    private fun awaitOpensSent(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (remote.opens.size < count && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(count, remote.opens.size)
    }

    private fun awaitOpens(count: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (remote.opens.size < count && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(count, remote.opens.size)
        settle(300)
    }

    private fun settle(ms: Long) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private companion object {
        const val LINK_A = "https://example.app.link/linkA"
        const val LINK_C = "https://example.app.link/linkC"
        const val SCHEME_LINK = "exampleapp://open?link_click_id=123456"
        const val PUSH_LINK = "https://example.app.link/push"
        const val LINK_DATA = "link_data"
        const val CLICKED = "+clicked_branch_link"
        const val REFERRER_CLICK_ID = "referrer-click-id"
        val LINK_FIELDS = listOf(
            Defines.Jsonkey.AndroidAppLinkURL.key,
            Defines.Jsonkey.External_Intent_URI.key,
            Defines.Jsonkey.LinkIdentifier.key,
        )
        const val ORGANIC_BODY =
            """{"data":"{\"+clicked_branch_link\":false,\"+is_first_session\":false}","randomized_device_token":"rdt"}"""
        const val CLICKED_BODY =
            """{"data":"{\"+clicked_branch_link\":true,\"~campaign\":\"summer\"}","randomized_device_token":"rdt"}"""
        const val OPEN_RESPONSE =
            """{"randomized_bundle_token":"rbt","randomized_device_token":"rdt","session_id":"sid"}"""
    }
}
