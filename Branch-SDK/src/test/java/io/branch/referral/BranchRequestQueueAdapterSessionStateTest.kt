package io.branch.referral

import android.Manifest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import io.branch.referral.network.BranchRemoteInterface
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows

/** Init requests drive getCurrentSessionState(). Requests run on a real dispatcher, so the tests poll for the state. */
class BranchRequestQueueAdapterSessionStateTest : BranchTestBase() {

    private class StubRemoteInterface(
        private val responseCode: Int,
        private val body: String
    ) : BranchRemoteInterface() {
        override fun doRestfulGet(url: String?): BranchResponse = BranchResponse(body, responseCode)
        override fun doRestfulPost(url: String?, payload: JSONObject?): BranchResponse =
            BranchResponse(body, responseCode)
    }

    /** Answers 500 to requests whose URL contains [failingPath], and 200 to the rest. */
    private class FailPathStubRemoteInterface(private val failingPath: String) : BranchRemoteInterface() {
        private fun respond(url: String?): BranchResponse =
            if (url?.contains(failingPath) == true) BranchResponse("""{"error":"boom"}""", 500)
            else BranchResponse("{}", 200)
        override fun doRestfulGet(url: String?): BranchResponse = respond(url)
        override fun doRestfulPost(url: String?, payload: JSONObject?): BranchResponse = respond(url)
    }

    /** Answers 500 to /v3/deeplink and 200 to the rest, each after 200 ms, so both deep links are queued before the first answer. */
    private class SlowDeepLinkFailStubRemoteInterface : BranchRemoteInterface() {
        private fun respond(url: String?): BranchResponse {
            Thread.sleep(200)
            return if (url?.contains(Defines.RequestPath.Deeplink.path) == true) BranchResponse("""{"error":"boom"}""", 500)
            else BranchResponse("{}", 200)
        }
        override fun doRestfulGet(url: String?): BranchResponse = respond(url)
        override fun doRestfulPost(url: String?, payload: JSONObject?): BranchResponse = respond(url)
    }

    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    override fun setUpBase() {
        super.setUpBase()
        Branch.shutDown()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.INTERNET)
        Branch.initialize(context, BranchConfiguration.Builder("key_live_test123").build())
        Branch._userAgentString = "test-agent"
    }

    @After
    override fun tearDownBase() {
        // A deep link's follow-up open can still be in flight when a test returns. Let it finish,
        // so its state change can't land on the next test's Branch instance.
        val deadline = System.currentTimeMillis() + 10_000
        while (Branch.getInstance()?.requestQueue_?.containsDeepLinkOrOpen() == true && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        super.tearDownBase()
        Branch.shutDown()
        Branch._userAgentString = ""
        (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).currentState =
            Lifecycle.State.CREATED
    }

    private fun awaitSessionState(
        timeoutMs: Long = 10_000,
        predicate: (BranchSessionState) -> Boolean
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate(Branch.getInstance().currentSessionState)) return true
            Thread.sleep(10)
        }
        return false
    }

    @Test
    fun requestOpen_completesSuccessfully_leavesSessionAbleToPerformOperations() {
        Branch.getInstance().setBranchRemoteInterface(StubRemoteInterface(200, "{}"))
        assertFalse(
            "state must start Uninitialized for this regression to mean anything",
            Branch.getInstance().canPerformOperations()
        )

        Branch.getInstance().requestQueue_.handleNewRequest(RequestOpen(context, null, false, null))

        assertTrue(
            "a completed v3 open must leave canPerformOperations() true, not stuck at Uninitialized",
            awaitSessionState { it is BranchSessionState.Initialized }
        )
        assertTrue(Branch.getInstance().canPerformOperations())
    }

    @Test
    fun requestOpen_serverFailure_transitionsToFailed_notStuckInitializing() {
        Branch.getInstance().setBranchRemoteInterface(StubRemoteInterface(500, """{"error":"boom"}"""))

        Branch.getInstance().requestQueue_.handleNewRequest(RequestOpen(context, null, false, null))

        assertTrue(
            "a failed v3 open must resolve to Failed, not stay parked in Initializing",
            awaitSessionState { it is BranchSessionState.Failed }
        )
    }

    @Test
    fun requestOpen_retryAfterFailure_reachesInitialized() {
        Branch.getInstance().setBranchRemoteInterface(StubRemoteInterface(500, """{"error":"boom"}"""))
        Branch.getInstance().requestQueue_.handleNewRequest(RequestOpen(context, null, false, null))
        assertTrue(awaitSessionState { it is BranchSessionState.Failed })

        Branch.getInstance().setBranchRemoteInterface(StubRemoteInterface(200, "{}"))
        Branch.getInstance().requestQueue_.handleNewRequest(RequestOpen(context, null, false, null))

        assertTrue(
            "a successful retry after a failed open must reach Initialized, not stay at Failed",
            awaitSessionState { it is BranchSessionState.Initialized }
        )
    }

    @Test
    fun requestDeepLink_completesSuccessfully_leavesSessionAbleToPerformOperations() {
        Branch.getInstance().setBranchRemoteInterface(StubRemoteInterface(200, """{"data":"{}"}"""))
        assertFalse(
            "state must start Uninitialized for this regression to mean anything",
            Branch.getInstance().canPerformOperations()
        )

        Branch.getInstance().requestQueue_.handleNewRequest(RequestDeepLink(context, null, false))

        assertTrue(
            "a completed v3 deep link must leave canPerformOperations() true, not stuck at Uninitialized",
            awaitSessionState { it is BranchSessionState.Initialized }
        )
        assertTrue(Branch.getInstance().canPerformOperations())
    }

    @Test
    fun requestDeepLink_failureThenItsOpenSucceeds_reachesInitialized() {
        Branch.getInstance().setBranchRemoteInterface(FailPathStubRemoteInterface(Defines.RequestPath.Deeplink.path))

        Branch.getInstance().requestQueue_.handleNewRequest(RequestDeepLink(context, null, false))

        assertTrue(
            "the open a failed deep link sends must reach Initialized, not stay at Failed",
            awaitSessionState { it is BranchSessionState.Initialized }
        )
    }

    @Test
    fun requestDeepLink_succeedsThenItsOpenFails_staysInitialized() {
        Branch.getInstance().setBranchRemoteInterface(FailPathStubRemoteInterface(Defines.RequestPath.EventsOpen.path))

        Branch.getInstance().requestQueue_.handleNewRequest(RequestDeepLink(context, null, false))

        assertTrue("the deep link never reached Initialized", awaitSessionState { it is BranchSessionState.Initialized })
        val deadline = System.currentTimeMillis() + 10_000
        while (Branch.getInstance().requestQueue_.containsDeepLinkOrOpen() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertFalse("the open never finished", Branch.getInstance().requestQueue_.containsDeepLinkOrOpen())
        assertTrue(
            "a failed open after a successful deep link must leave the session Initialized",
            Branch.getInstance().initState is BranchSessionState.Initialized
        )
        assertTrue(Branch.getInstance().canPerformOperations())
    }

    @Test
    fun requestDeepLink_serverFailure_transitionsToFailed_notStuckInitializing() {
        Branch.getInstance().setBranchRemoteInterface(StubRemoteInterface(500, """{"error":"boom"}"""))

        Branch.getInstance().requestQueue_.handleNewRequest(RequestDeepLink(context, null, false))

        assertTrue(
            "a failed v3 deep link must resolve to Failed, not stay parked in Initializing",
            awaitSessionState { it is BranchSessionState.Failed }
        )
    }

    @Test
    fun twoDeepLinksFail_thenTheOpenSucceeds_reachesInitialized() {
        Branch.getInstance().setBranchRemoteInterface(SlowDeepLinkFailStubRemoteInterface())

        Branch.getInstance().requestQueue_.handleNewRequest(RequestDeepLink(context, null, false))
        Branch.getInstance().requestQueue_.handleNewRequest(RequestDeepLink(context, null, false))

        assertTrue(
            "a successful open after two failed deep links must reach Initialized, not stay at Failed",
            awaitSessionState { it is BranchSessionState.Initialized }
        )
    }
}
