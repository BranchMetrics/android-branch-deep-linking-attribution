package io.branch.referral

import android.Manifest
import android.net.NetworkCapabilities
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import io.branch.referral.network.BranchAsyncNetworkLayer
import io.branch.referral.network.BranchRemoteInterface
import io.branch.referral.network.BranchRemoteInterfaceUrlConnectionAsync
import io.branch.referral.util.BRANCH_STANDARD_EVENT
import io.branch.referral.util.BranchEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.mockito.Mockito.`when`
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.security.cert.CertificateException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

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

    private companion object {
        const val RETRY_COUNT = 3
        const val ALL_ATTEMPTS = 1 + RETRY_COUNT
        const val EVENT_PATH = "v3/events/standard"
        const val DEEP_LINK_PATH = "v3/deeplink"
        const val LINK_PATH = "v1/url"
        const val SERVER_TEXT = "Trouble reaching the Branch servers, please try again shortly."
        const val NO_CONNECTIVITY_TEXT = "The device could not connect to the Branch servers."
        const val OTHER_TEXT = "Branch encountered an error."
    }

    // Fake network below BranchAsyncNetworkLayer: the real queue, remote interface and layer run.

    private val attempts = ConcurrentHashMap<String, AtomicInteger>()
    @Volatile private var respond: (URL) -> HttpsURLConnection = { connection(200, "{}") }
    @Volatile private var resolved: Array<InetAddress> =
        arrayOf(InetAddress.getByAddress("api3.branch.io", byteArrayOf(18, 66, 1, 1)))
    @Volatile private var capabilities: NetworkCapabilities? = null

    private fun attemptsTo(path: String) = attempts[path]?.get() ?: 0

    private fun useFakeNetwork() {
        val branch = Branch.getInstance()
        val layer = BranchAsyncNetworkLayer(
            branch,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
            { url ->
                attempts.getOrPut(url.path.trimStart('/')) { AtomicInteger() }.incrementAndGet()
                respond(url)
            },
            { _ -> resolved },
            { capabilities }
        )
        branch.setBranchRemoteInterface(BranchRemoteInterfaceUrlConnectionAsync(branch, layer))
    }

    private fun connection(status: Int, body: String? = null): HttpsURLConnection {
        val connection = mock(HttpsURLConnection::class.java)
        `when`(connection.responseCode).thenReturn(status)
        `when`(connection.outputStream).thenReturn(ByteArrayOutputStream())
        val stream = body?.let { ByteArrayInputStream(it.toByteArray()) }
        if (status == 200) {
            `when`(connection.inputStream).thenReturn(stream)
        } else {
            `when`(connection.errorStream).thenReturn(stream)
        }
        return connection
    }

    private fun failWith(exception: Exception) {
        respond = { throw exception }
    }

    private fun respondWith(status: Int, body: String? = null) {
        respond = { connection(status, body) }
    }

    private fun sinkholeDns() {
        resolved = arrayOf(InetAddress.getByAddress("api3.branch.io", byteArrayOf(0, 0, 0, 0)))
    }

    private fun onVpn(withPermission: Boolean) {
        if (withPermission) {
            Shadows.shadowOf(context).grantPermissions(Manifest.permission.ACCESS_NETWORK_STATE)
        }
        val vpn = ShadowNetworkCapabilities.newInstance()
        Shadows.shadowOf(vpn).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        capabilities = vpn
    }

    private fun assertError(
        error: BranchError,
        code: Int,
        retryable: Boolean,
        message: String,
        expectedAttempts: Int,
        path: String
    ) {
        assertEquals("code", code, error.errorCode)
        assertEquals("isRetryable", retryable, error.isRetryable)
        assertEquals("message", message, error.message)
        assertEquals("network attempts", expectedAttempts, attemptsTo(path))
    }

    /** Logs one event against the fake network and checks what its callback receives. */
    private fun assertQueuedRow(
        code: Int,
        retryable: Boolean,
        expectedAttempts: Int,
        text: String,
        serverMessage: String? = null
    ) {
        attempts.clear()
        val error = logEvent().awaitError()
        val cause = if (serverMessage == null) "" else " $serverMessage"
        assertError(
            error, code, retryable,
            "Failed logEvent server request: $code$cause. $text",
            expectedAttempts, EVENT_PATH
        )
    }

    @Before
    override fun setUpBase() {
        super.setUpBase()
        Branch.shutDown()
        Shadows.shadowOf(context).grantPermissions(Manifest.permission.INTERNET)
    }

    @After
    override fun tearDownBase() {
        // A deep link's follow-up open must finish before shutDown, or its failure reaches the
        // next test's instance.
        val deadline = System.currentTimeMillis() + 10_000
        while (Branch.getInstance()?.requestQueue_?.containsDeepLinkOrOpen() == true &&
            System.currentTimeMillis() < deadline) {
            runMainLooperTasks()
            Thread.sleep(10)
        }
        super.tearDownBase()
        Branch.shutDown()
        Branch._userAgentString = ""
        (ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry).currentState =
            Lifecycle.State.CREATED
    }

    private fun initialize(automaticOpenEvents: Boolean = true) {
        Branch.initialize(
            context,
            BranchConfiguration.Builder("key_live_test123")
                .setRetryCount(RETRY_COUNT)
                .setRetryInterval(1)
                .setAutomaticOpenEvents(automaticOpenEvents)
                .build()
        )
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

    // Queued HTTP rows, through logEvent

    @Test
    fun queuedServerError_isRetryable_afterAllAttempts() {
        initializeWithSession()
        useFakeNetwork()

        respondWith(500)
        assertQueuedRow(500, true, ALL_ATTEMPTS, SERVER_TEXT)

        respondWith(500, """{"error":{"message":"Service unavailable"}}""")
        assertQueuedRow(500, true, ALL_ATTEMPTS, SERVER_TEXT, serverMessage = "Service unavailable")
    }

    @Test
    fun queuedConflict_isNotRetryable_afterOneAttempt() {
        initializeWithSession()
        useFakeNetwork()
        respondWith(409)

        assertQueuedRow(409, false, 1, "A resource with this identifier already exists.")
    }

    @Test
    fun queuedRateLimitAndServerTimeout_areRetryable_afterOneAttempt() {
        initializeWithSession()
        useFakeNetwork()

        respondWith(429)
        assertQueuedRow(429, true, 1, "The Branch servers are limiting requests, please try again shortly.")

        respondWith(408)
        assertQueuedRow(408, true, 1, "The Branch servers timed out waiting for the request.")
    }

    @Test
    fun queuedOtherClientErrors_areNotRetryable_afterOneAttempt() {
        initializeWithSession()
        useFakeNetwork()

        respondWith(404)
        assertQueuedRow(404, false, 1, "The network request was invalid.")

        respondWith(404, """{"error":{"message":"Not found"}}""")
        assertQueuedRow(404, false, 1, "The network request was invalid.", serverMessage = "Not found")

        respondWith(400, """{"error":{"message":"Invalid or no matching key"}}""")
        assertQueuedRow(400, false, 1, "The network request was invalid.", serverMessage = "Invalid or no matching key")
    }

    // Queued transport rows, through logEvent

    @Test
    fun queuedTransportTimeout_isRetryable_afterAllAttempts() {
        initializeWithSession()
        useFakeNetwork()
        failWith(SocketTimeoutException("timeout"))

        assertQueuedRow(
            BranchError.ERR_BRANCH_REQ_TIMED_OUT, true, ALL_ATTEMPTS,
            "The request to the Branch servers timed out."
        )
    }

    @Test
    fun queuedConnectivityFailures_areRetryable_afterAllAttempts() {
        initializeWithSession()
        useFakeNetwork()
        for (exception in listOf(
            ConnectException("Connection refused"),
            UnknownHostException("api3.branch.io"),
            SSLException("Connection reset by peer"),
            IOException("unexpected end of stream on Connection{api3.branch.io:443}")
        )) {
            failWith(exception)
            assertQueuedRow(BranchError.ERR_BRANCH_NO_CONNECTIVITY, true, ALL_ATTEMPTS, NO_CONNECTIVITY_TEXT)
        }
    }

    @Test
    fun queuedPermanentFailures_areNotRetryable() {
        initializeWithSession()
        useFakeNetwork()
        val certificateFailure = SSLHandshakeException("Trust anchor for certification path not found")
        certificateFailure.initCause(CertificateException("untrusted"))
        for (exception in listOf(
            SSLPeerUnverifiedException("peer not authenticated"),
            certificateFailure,
            UnknownServiceException("protocol doesn't support output")
        )) {
            failWith(exception)
            assertQueuedRow(BranchError.ERR_OTHER, false, ALL_ATTEMPTS, OTHER_TEXT)
        }
    }

    @Test
    fun queuedDnsSinkhole_isDnsBlocked_afterOneAttempt() {
        initializeWithSession()
        useFakeNetwork()
        sinkholeDns()
        failWith(ConnectException("Connection refused"))

        assertQueuedRow(
            BranchError.ERR_BRANCH_DNS_BLOCKED, false, 1,
            "The request was blocked, possibly by an ad blocker or DNS filter."
        )
    }

    @Test
    fun queuedVpnBlock_isVpnBlocked_afterOneAttempt() {
        initializeWithSession()
        useFakeNetwork()
        onVpn(withPermission = true)
        failWith(ConnectException("Connection refused"))

        assertQueuedRow(
            BranchError.ERR_BRANCH_VPN_BLOCKED, false, 1,
            "The request was blocked, possibly by a VPN-based ad blocker."
        )
    }

    @Test
    fun queuedVpnWithoutPermission_staysNoConnectivity() {
        initializeWithSession()
        useFakeNetwork()
        onVpn(withPermission = false)
        failWith(ConnectException("Connection refused"))

        assertQueuedRow(BranchError.ERR_BRANCH_NO_CONNECTIVITY, true, ALL_ATTEMPTS, NO_CONNECTIVITY_TEXT)
    }

    // Queued rows that make no network attempt

    @Test
    fun queuedEventWithNoSession_isNoSession_withNoAttempt() {
        initialize(automaticOpenEvents = false)
        Branch._userAgentString = "test-agent"
        useFakeNetwork()
        val deepLinked = CountDownLatch(1)
        Branch.getInstance().requestDeepLinkData(null) { _, _ -> deepLinked.countDown() }
        assertTrue("requestDeepLinkData never called back", deepLinked.await(10, TimeUnit.SECONDS))

        val error = logEvent().awaitError()

        assertEquals(BranchError.ERR_NO_SESSION, error.errorCode)
        assertFalse(error.isRetryable)
        assertTrue(error.message, error.message.startsWith("Failed logEvent server request: -101 "))
        assertTrue(error.message, error.message.endsWith("The Branch user session has not been initialized."))
        assertEquals(0, attemptsTo(EVENT_PATH))

        // Lets the held open finish so teardown can drain it.
        val opened = CountDownLatch(1)
        Branch.getInstance().sendOpen { opened.countDown() }
        assertTrue("the sendOpen callback never fired", opened.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun queuedLockWaitPastTheTimeout_isTimedOut_andNeverSent() {
        initializeWithSession()
        useFakeNetwork()
        // A first event holds the single queue consumer in the network, so the second stays queued.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        respond = {
            if (first.getAndSet(false)) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            connection(200, "{}")
        }
        logEvent()
        assertTrue("the first event never reached the network", entered.await(5, TimeUnit.SECONDS))

        val result = logEvent()
        parkQueuedEventPastTheTimeout(31_000)
        release.countDown()
        val error = result.awaitError()

        assertError(
            error, BranchError.ERR_BRANCH_REQ_TIMED_OUT, true,
            "Failed logEvent server request: -111 Request exceeded timeout (30000ms). " +
                "The request to the Branch servers timed out.",
            1, EVENT_PATH // the first event's attempt; the timed-out event is never sent
        )
    }

    @Test
    fun missingKey_failsBeforeAnyRequest() {
        try {
            BranchConfiguration.Builder("").build()
            fail("expected an empty key to be rejected")
        } catch (e: IllegalArgumentException) {
            // Rejected client-side, so no request is ever built.
        }
        assertEquals(0, attempts.size)
    }

    // requestDeepLinkData end to end

    @Test
    fun deepLinkServerError_reachesTheInitListener() {
        initialize()
        Branch._userAgentString = "test-agent"
        useFakeNetwork()
        respondWith(500)

        val error = awaitDeepLinkError()

        assertEquals(500, error.errorCode)
        assertTrue(error.isRetryable)
        assertTrue(error.message, error.message.startsWith("Trouble initializing Branch."))
        assertTrue(error.message, error.message.endsWith(SERVER_TEXT))
        assertEquals(ALL_ATTEMPTS, attemptsTo(DEEP_LINK_PATH))
    }

    @Test
    fun deepLinkTransportFailure_reachesTheInitListener() {
        initialize()
        Branch._userAgentString = "test-agent"
        useFakeNetwork()
        failWith(ConnectException("Connection refused"))

        val error = awaitDeepLinkError()

        assertEquals(BranchError.ERR_BRANCH_NO_CONNECTIVITY, error.errorCode)
        assertTrue(error.isRetryable)
        assertTrue(error.message, error.message.startsWith("Trouble initializing Branch."))
        assertTrue(error.message, error.message.endsWith(NO_CONNECTIVITY_TEXT))
        assertEquals(ALL_ATTEMPTS, attemptsTo(DEEP_LINK_PATH))
    }

    // Short links, through generateShortUrl

    private fun assertShortLinkRow(code: Int, retryable: Boolean, expectedAttempts: Int, text: String): BranchError {
        attempts.clear()
        val result = generateShortUrl(BranchShortLinkBuilder(context).setChannel("row")).await(15)
        val error = result.error ?: throw AssertionError("expected an error for code $code")
        assertNull(result.url)
        assertEquals("code", code, error.errorCode)
        assertEquals("isRetryable", retryable, error.isRetryable)
        assertTrue("message: ${error.message}", error.message.endsWith(". $text"))
        assertEquals("network attempts for code $code", expectedAttempts, attemptsTo(LINK_PATH))
        return error
    }

    @Test
    fun shortLinkHttpRows() {
        initialize()
        useFakeNetwork()

        respondWith(409)
        assertEquals(
            "Resource conflict - alias may already exist (Status: 409). A resource with this identifier already exists.",
            assertShortLinkRow(BranchError.ERR_BRANCH_RESOURCE_CONFLICT, false, 1, "A resource with this identifier already exists.").message
        )
        respondWith(500)
        assertEquals(
            "Server error during link generation (Status: 500). $SERVER_TEXT",
            assertShortLinkRow(BranchError.ERR_BRANCH_UNABLE_TO_REACH_SERVERS, true, ALL_ATTEMPTS, SERVER_TEXT).message
        )
        respondWith(429)
        assertEquals(
            "Server could not take the request (Status: 429). The Branch servers are limiting requests, please try again shortly.",
            assertShortLinkRow(429, true, 1, "The Branch servers are limiting requests, please try again shortly.").message
        )
        respondWith(408)
        assertEquals(
            "Server could not take the request (Status: 408). The Branch servers timed out waiting for the request.",
            assertShortLinkRow(408, true, 1, "The Branch servers timed out waiting for the request.").message
        )
        respondWith(404)
        assertEquals(
            "Invalid request parameters (Status: 404). The network request was invalid.",
            assertShortLinkRow(BranchError.ERR_BRANCH_INVALID_REQUEST, false, 1, "The network request was invalid.").message
        )
    }

    @Test
    fun shortLinkTransportRows() {
        initialize()
        useFakeNetwork()

        failWith(SocketTimeoutException("timeout"))
        assertShortLinkRow(BranchError.ERR_BRANCH_REQ_TIMED_OUT, true, ALL_ATTEMPTS, "The request to the Branch servers timed out.")
        failWith(ConnectException("Connection refused"))
        assertShortLinkRow(BranchError.ERR_BRANCH_NO_CONNECTIVITY, true, ALL_ATTEMPTS, NO_CONNECTIVITY_TEXT)
        failWith(SSLPeerUnverifiedException("peer not authenticated"))
        assertShortLinkRow(BranchError.ERR_OTHER, false, ALL_ATTEMPTS, OTHER_TEXT)
        failWith(IllegalStateException("unexpected"))
        assertShortLinkRow(BranchError.ERR_OTHER, false, 1, OTHER_TEXT)
    }

    @Test
    fun shortLinkBlockerRows() {
        initialize()
        useFakeNetwork()
        failWith(ConnectException("Connection refused"))

        sinkholeDns()
        assertShortLinkRow(BranchError.ERR_BRANCH_DNS_BLOCKED, false, 1, "The request was blocked, possibly by an ad blocker or DNS filter.")

        resolved = arrayOf(InetAddress.getByAddress("api3.branch.io", byteArrayOf(18, 66, 1, 1)))
        onVpn(withPermission = true)
        assertShortLinkRow(BranchError.ERR_BRANCH_VPN_BLOCKED, false, 1, "The request was blocked, possibly by a VPN-based ad blocker.")
    }

    @Test
    fun createLinkWithoutLongUrlFallback_throwsTheRowCode() {
        initialize()
        useFakeNetwork()
        respondWith(409)

        try {
            runBlocking { BranchShortLinkBuilder(context).setDefaultToLongUrl(false).createLink() }
            fail("expected createLink to throw")
        } catch (e: BranchException) {
            assertEquals(BranchError.ERR_BRANCH_RESOURCE_CONFLICT, e.branchError.errorCode)
            assertFalse(e.branchError.isRetryable)
            assertEquals(1, attemptsTo(LINK_PATH))
        }
    }

    private fun awaitDeepLinkError(): BranchError {
        val delivered = CountDownLatch(1)
        var received: BranchError? = null
        Branch.getInstance().requestDeepLinkData(null) { _, error ->
            received = error
            delivered.countDown()
        }
        assertTrue("requestDeepLinkData never called back", delivered.await(10, TimeUnit.SECONDS))
        runMainLooperTasks()
        return received ?: throw AssertionError("expected requestDeepLinkData to fail")
    }

    /**
     * Gives the queued event a wait lock, and retry info whose first attempt was [ageMs] ago, so
     * the queue's next pass fails it on the 30s lock-wait timeout.
     */
    @Suppress("UNCHECKED_CAST")
    private fun parkQueuedEventPastTheTimeout(ageMs: Long) {
        val queue = field(Branch.getInstance().requestQueue_, "newQueue")
        val queueList = field(queue, "queueList") as MutableList<ServerRequest>
        val retryInfo = field(queue, "requestRetryInfo") as MutableMap<String, Any>

        val deadline = System.currentTimeMillis() + 5_000
        var event: ServerRequest? = null
        while (event == null && System.currentTimeMillis() < deadline) {
            event = synchronized(queueList) { queueList.firstOrNull { it is ServerRequestLogEvent } }
            if (event == null) Thread.sleep(5)
        }
        assertTrue("the event never reached the queue", event != null)
        // Only the 10s stuck-lock check clears this lock, long after the 30s timeout fires here.
        event!!.addProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.INSTALL_REFERRER_FETCH_WAIT_LOCK)

        // Same id as BranchRequestQueue.generateRequestId.
        val requestId = "${event!!::class.simpleName}_${System.identityHashCode(event)}"
        val ctor = Class.forName("io.branch.referral.RequestRetryInfo").getDeclaredConstructor(
            String::class.java,
            Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType
        ).apply { isAccessible = true }
        val now = android.os.SystemClock.elapsedRealtime()
        retryInfo[requestId] = ctor.newInstance(requestId, now - ageMs, 0, now, now)
    }

    private fun field(target: Any, name: String): Any {
        val field = target.javaClass.getDeclaredField(name).apply { isAccessible = true }
        return field.get(target)!!
    }
}
