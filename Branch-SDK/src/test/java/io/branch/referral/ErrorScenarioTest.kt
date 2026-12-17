package io.branch.referral

import android.Manifest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import io.branch.referral.network.BranchRemoteInterface
import io.branch.referral.util.BRANCH_STANDARD_EVENT
import io.branch.referral.util.BranchEvent
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.spy
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Error scenarios driven from the public API: the code, isRetryable() and message the caller
 * receives, and how many network attempts it took.
 */
class ErrorScenarioTest : BranchTestBase() {

    /** Counts network attempts. Each POST blocks on [release] when it is set. */
    private class StubRemoteInterface(
        private val responseCode: Int,
        private val body: String,
        private val release: CountDownLatch? = null
    ) : BranchRemoteInterface() {
        val attempts = AtomicInteger()
        val returned = CountDownLatch(1)

        override fun doRestfulGet(url: String?): BranchResponse {
            attempts.incrementAndGet()
            return BranchResponse(body, responseCode)
        }

        override fun doRestfulPost(url: String?, payload: JSONObject?): BranchResponse {
            attempts.incrementAndGet()
            release?.await(30, TimeUnit.SECONDS)
            returned.countDown()
            return BranchResponse(body, responseCode)
        }
    }

    private val context get() = RuntimeEnvironment.getApplication()

    private val notInitializedText = "Branch has not been initialized."

    @Before
    override fun setUpBase() {
        super.setUpBase()
        Branch.shutDown()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.INTERNET)
    }

    @After
    override fun tearDownBase() {
        super.tearDownBase()
        Branch.shutDown()
        Branch._userAgentString = ""
        (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).currentState =
            Lifecycle.State.CREATED
    }

    private fun initialize() {
        Branch.initialize(context, BranchConfiguration.Builder("key_live_test123").build())
    }

    private fun initializeWithSession() {
        initialize()
        // v3/events/* needs a live session to send, and an empty user agent would park it
        // behind USER_AGENT_STRING_LOCK.
        Branch._userAgentString = "test-agent"
        Branch.getInstance().prefHelper_.apply {
            setSessionID("test-session-id")
            setRandomizedDeviceToken("test-device-token")
            setRandomizedBundleToken("test-bundle-token")
        }
    }

    private fun install(stub: StubRemoteInterface): StubRemoteInterface {
        Branch.getInstance().setBranchRemoteInterface(stub)
        return stub
    }

    private class LinkResult {
        val delivered = CountDownLatch(1)
        @Volatile var url: String? = null
        @Volatile var error: BranchError? = null
        @Volatile var atNanos = 0L
    }

    private fun generateShortUrl(builder: BranchShortLinkBuilder): LinkResult {
        val result = LinkResult()
        builder.generateShortUrl { url, error ->
            result.url = url
            result.error = error
            result.atNanos = System.nanoTime()
            result.delivered.countDown()
        }
        return result
    }

    private fun LinkResult.await(seconds: Long = 5): LinkResult {
        assertTrue("the link callback never fired", delivered.await(seconds, TimeUnit.SECONDS))
        return this
    }

    private class EventResult {
        val delivered = CountDownLatch(1)
        @Volatile var error: BranchError? = null
    }

    private fun logEvent(): EventResult {
        val result = EventResult()
        BranchEvent(BRANCH_STANDARD_EVENT.PURCHASE).logEvent(context, object : BranchEvent.BranchLogEventCallback {
            override fun onSuccess(responseCode: Int) {
                result.delivered.countDown()
            }

            override fun onFailure(e: Exception) {
                result.error = (e as BranchException).branchError
                result.delivered.countDown()
            }
        })
        return result
    }

    private fun EventResult.awaitError(): BranchError {
        assertTrue("the logEvent callback never fired", delivered.await(5, TimeUnit.SECONDS))
        runMainLooperTasks()
        return error ?: throw AssertionError("expected logEvent to fail")
    }

    @Test
    fun shortLinkBeforeInitialize_isNotInstantiated() {
        val result = generateShortUrl(BranchShortLinkBuilder(context)).await()

        val error = result.error!!
        assertNull(result.url)
        assertEquals(BranchError.ERR_BRANCH_NOT_INSTANTIATED, error.errorCode)
        assertFalse(error.isRetryable)
        assertEquals(
            "generateShortUrl requires Branch.initialize to have run. Dropping the request. $notInitializedText",
            error.message
        )
    }

    @Test
    fun shortLinkBuilderCreatedBeforeInitialize_succeedsAfterInitialize() {
        val builder = BranchShortLinkBuilder(context).setChannel("early-builder")
        initialize()
        install(StubRemoteInterface(200, """{"url":"https://example.app.link/early"}"""))

        val result = generateShortUrl(builder).await()

        assertNull(result.error)
        assertEquals("https://example.app.link/early", result.url)
    }

    @Test
    fun createLinkBeforeInitialize_throwsNotInstantiated() {
        try {
            runBlocking { BranchShortLinkBuilder(context).createLink() }
            fail("expected createLink to throw")
        } catch (e: BranchException) {
            assertEquals(BranchError.ERR_BRANCH_NOT_INSTANTIATED, e.branchError.errorCode)
            assertFalse(e.branchError.isRetryable)
            assertEquals(
                "createLink requires Branch.initialize to have run. Dropping the request. $notInitializedText",
                e.branchError.message
            )
        }
    }

    @Test
    fun logEventBeforeInitialize_isNotInstantiated() {
        val error = logEvent().awaitError()

        assertEquals(BranchError.ERR_BRANCH_NOT_INSTANTIATED, error.errorCode)
        assertFalse(error.isRetryable)
        assertEquals(
            "logEvent requires Branch.initialize to have run. Dropping the request. $notInitializedText",
            error.message
        )
    }

    @Test
    fun logEventServerFailure_separatesTheStatusFromTheServerMessage() {
        initializeWithSession()
        val stub = install(StubRemoteInterface(500, """{"error":{"message":"Internal server error"}}"""))

        val error = logEvent().awaitError()

        assertEquals(500, error.errorCode)
        assertTrue(error.isRetryable)
        assertEquals(
            "Failed logEvent server request: 500 Internal server error. " +
                "Trouble reaching the Branch servers, please try again shortly.",
            error.message
        )
        assertEquals(1, stub.attempts.get())
    }

    @Test
    fun logEventDroppedAtAttributionNone_namesTheRequestPath() {
        initializeWithSession()
        val stub = install(StubRemoteInterface(200, "{}"))
        Branch.getInstance().setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel.NONE)

        val error = logEvent().awaitError()

        assertEquals(BranchError.ERR_BRANCH_TRACKING_DISABLED, error.errorCode)
        assertFalse(error.isRetryable)
        assertEquals(
            "Failed logEvent server request: -117 Request: v3/events/standard. " +
                "The request was dropped because the attribution level is NONE. " +
                "Set the attribution level to a value other than NONE.",
            error.message
        )
        assertEquals(0, stub.attempts.get())
    }

    @Test
    fun logoutFailure_reportsFalseWithErrOther() {
        initialize()
        val stub = install(StubRemoteInterface(200, "{}"))
        val delivered = CountDownLatch(1)
        var loggedOut: Boolean? = null
        var error: BranchError? = null
        val listener = Branch.LogoutStatusListener { success, branchError ->
            loggedOut = success
            error = branchError
            delivered.countDown()
        }
        val logout = spy(QueueOperationLogout(context, Defines.RequestPath.Logout, listener))
        doThrow(RuntimeException("boom")).`when`(logout).doFinalUpdateOnBackgroundThread()

        Branch.getInstance().requestQueue_.handleNewRequest(logout)

        assertTrue("the logout callback never fired", delivered.await(5, TimeUnit.SECONDS))
        assertEquals(false, loggedOut)
        assertEquals(BranchError.ERR_OTHER, error!!.errorCode)
        assertFalse(error!!.isRetryable)
        assertTrue(error!!.message, error!!.message.startsWith("Error in logout method."))
        assertTrue(error!!.message, error!!.message.endsWith("Branch encountered an error."))
        assertEquals(0, stub.attempts.get())
    }

    @Test
    @Category(SlowTest::class)
    fun shortLinkTimesOutAt10s_andCachesTheLateLink() {
        initialize()
        val release = CountDownLatch(1)
        val stub = install(StubRemoteInterface(200, """{"url":"https://example.app.link/late"}""", release))
        try {
            val start = System.nanoTime()
            val result = generateShortUrl(BranchShortLinkBuilder(context).setChannel("slow")).await(15)
            val elapsedMs = (result.atNanos - start) / 1_000_000

            val error = result.error!!
            assertEquals(BranchError.ERR_BRANCH_REQ_TIMED_OUT, error.errorCode)
            assertTrue(error.isRetryable)
            assertTrue(error.message, error.message.endsWith("The request to the Branch servers timed out."))
            assertTrue("callback arrived after ${elapsedMs}ms", elapsedMs in 9_500..12_000)
            assertEquals("the network call is still blocked", 1L, stub.returned.count)

            release.countDown()
            assertTrue(stub.returned.await(5, TimeUnit.SECONDS))
            Thread.sleep(200)

            val second = generateShortUrl(BranchShortLinkBuilder(context).setChannel("slow")).await()
            assertEquals("https://example.app.link/late", second.url)
            assertEquals("the second call is served from the cache", 1, stub.attempts.get())
        } finally {
            release.countDown()
        }
    }
}
