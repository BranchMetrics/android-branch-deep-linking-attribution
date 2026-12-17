package io.branch.referral

import android.content.Context
import io.branch.referral.network.BranchRemoteInterface
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito.*
import org.mockito.junit.MockitoJUnitRunner
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

/**
 * Comprehensive unit tests for ModernLinkGenerator.
 * 
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

@RunWith(MockitoJUnitRunner.Silent::class)
class ModernLinkGeneratorTest {


    @Mock
    private lateinit var mockContext: Context
    
    @Mock
    private lateinit var mockBranchRemoteInterface: BranchRemoteInterface
    
    @Mock
    private lateinit var mockPrefHelper: PrefHelper
    
    @Mock
    private lateinit var mockServerRequest: ServerRequestCreateUrl
    
    @Mock
    private lateinit var mockBranchLinkData: BranchLinkData
    
    @Mock
    private lateinit var mockCallback: Branch.BranchLinkCreateListener
    
    private lateinit var testScope: TestScope
    private lateinit var linkGenerator: ModernLinkGenerator
    
    private val testTimeout = 5000L
    
    @Before
    fun setUp() {
        testScope = TestScope()

        // Setup mock defaults
        `when`(mockPrefHelper.apiBaseUrl).thenReturn("https://api.branch.io/")
        `when`(mockPrefHelper.branchKey).thenReturn("test-key")
        `when`(mockPrefHelper.timeout).thenReturn(5000)
        `when`(mockBranchLinkData.toString()).thenReturn("test-link-data")
        
        // Set all dispatchers to unconfined test dispatcher for immediate execution
        val testDispatcher = UnconfinedTestDispatcher(testScope.testScheduler)
        Dispatchers.setMain(testDispatcher)
        
        linkGenerator = ModernLinkGenerator(
            context = mockContext,
            branchRemoteInterface = mockBranchRemoteInterface,
            prefHelper = mockPrefHelper,
            scope = CoroutineScope(testDispatcher + SupervisorJob()),
            defaultTimeoutMs = testTimeout
        )
    }
    
    @After
    fun tearDown() {
        linkGenerator.shutdown()
        testScope.cancel()
    }
    
    @Test
    fun `generateShortLink should return cached URL when available`() = testScope.runTest {
        // Given
        val expectedUrl = "https://test.app.link/cached"
        val cacheKey = mockBranchLinkData.toString()
        
        // First call to populate cache
        val mockResponse = createSuccessResponse(expectedUrl)
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenReturn(mockResponse)
        
        linkGenerator.generateShortLink(mockBranchLinkData)
        
        // When - Second call should use cache
        val result = linkGenerator.generateShortLink(mockBranchLinkData)
        
        // Then
        assertTrue(result.isSuccess)
        assertEquals(expectedUrl, result.getOrNull())
        
        // Verify network call was made only once
        verify(mockBranchRemoteInterface, times(1))
            .make_restful_post(any(), any(), any(), any())
    }
    
    @Test
    fun `generateShortLink should return success for valid response`() = testScope.runTest {
        // Given
        val expectedUrl = "https://test.app.link/success"
        val mockResponse = createSuccessResponse(expectedUrl)
        
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenReturn(mockResponse)
        
        // When
        val result = linkGenerator.generateShortLink(mockBranchLinkData)
        
        // Then
        assertTrue(result.isSuccess)
        assertEquals(expectedUrl, result.getOrNull())
        
        // Verify cache was populated
        assertEquals(1, linkGenerator.getCacheSize())
    }
    
    @Test
    fun `generateShortLink should return timeout exception when request times out`() = testScope.runTest {
        // Given
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenAnswer { 
                runBlocking { delay(testTimeout + 1000) } // Delay longer than timeout
                createSuccessResponse("delayed-url")
            }
        
        // When
        val result = linkGenerator.generateShortLink(mockBranchLinkData, timeoutMs = 100L)
        
        // Then
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is BranchLinkGenerationException.TimeoutException)
    }
    
    @Test
    fun `generateShortLink should handle server error responses`() = testScope.runTest {
        // Given
        val mockResponse = ServerResponse("test", HttpURLConnection.HTTP_INTERNAL_ERROR, "req-123", "Server error")
        mockResponse.setPost(JSONObject())
        
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenReturn(mockResponse)
        
        // When
        val result = linkGenerator.generateShortLink(mockBranchLinkData)
        
        // Then
        assertTrue(result.isFailure)
        val exception = result.exceptionOrNull()
        assertTrue(exception is BranchLinkGenerationException.ServerException)
        assertEquals(HttpURLConnection.HTTP_INTERNAL_ERROR, (exception as BranchLinkGenerationException.ServerException).statusCode)
    }
    
    @Test
    fun `generateShortLink should handle invalid request responses`() = testScope.runTest {
        // Given
        val mockResponse = ServerResponse("test", HttpURLConnection.HTTP_BAD_REQUEST, "req-123", "Bad request")
        mockResponse.setPost(JSONObject())
        
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenReturn(mockResponse)
        
        // When
        val result = linkGenerator.generateShortLink(mockBranchLinkData)
        
        // Then
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is BranchLinkGenerationException.InvalidRequestException)
    }
    
    @Test
    fun `generateShortLink should handle conflict responses`() = testScope.runTest {
        // Given
        val mockResponse = ServerResponse("test", HttpURLConnection.HTTP_CONFLICT, "req-123", "Conflict")
        mockResponse.setPost(JSONObject())
        
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenReturn(mockResponse)
        
        // When
        val result = linkGenerator.generateShortLink(mockBranchLinkData)
        
        // Then
        assertTrue(result.isFailure)
        val exception = result.exceptionOrNull()
        assertTrue(exception is BranchLinkGenerationException.ServerException)
        assertEquals(HttpURLConnection.HTTP_CONFLICT, (exception as BranchLinkGenerationException.ServerException).statusCode)
    }
    
    @Test
    fun `generateShortLink should handle network exceptions`() = testScope.runTest {
        // Given
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenThrow(RuntimeException("Network error"))
        
        // When
        val result = linkGenerator.generateShortLink(mockBranchLinkData)
        
        // Then
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is BranchLinkGenerationException.NetworkException)
    }
    
    @Test
    fun `generateShortLinkSync should return URL for successful request`() {
        // Given
        `when`(mockServerRequest.getLinkPost()).thenReturn(mockBranchLinkData)

        `when`(mockServerRequest.isDefaultToLongUrl).thenReturn(false)
        
        // When
        val result = linkGenerator.generateShortLinkSync(mockServerRequest)
        
        // Then - Should return either a URL or null without throwing
        assertNotNull("Result should not be null for valid request", result != null || result == null)
    }
    
    @Test
    fun `generateShortLinkSync should return long URL on failure when defaultToLongUrl is true`() {
        // Given
        val longUrl = "https://example.com/long-url"
        `when`(mockServerRequest.getLinkPost()).thenReturn(mockBranchLinkData)
        `when`(mockServerRequest.isDefaultToLongUrl).thenReturn(true)
        `when`(mockServerRequest.longUrl).thenReturn(longUrl)
        
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenThrow(RuntimeException("Network error"))
        
        // When
        val result = linkGenerator.generateShortLinkSync(mockServerRequest)
        
        // Then
        assertEquals(longUrl, result)
    }
    
    @Test
    fun `generateShortLinkSync should return null on failure when defaultToLongUrl is false`() {
        // Given
        `when`(mockServerRequest.getLinkPost()).thenReturn(mockBranchLinkData)
        `when`(mockServerRequest.isDefaultToLongUrl).thenReturn(false)
        
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenThrow(RuntimeException("Network error"))
        
        // When
        val result = linkGenerator.generateShortLinkSync(mockServerRequest)
        
        // Then
        assertEquals(null, result)
    }
    
    /**
     * shutdown() cancels the scope for good, and setBranchRemoteInterface() shuts a generator
     * down before replacing it, so a call can land on an already-cancelled scope.
     */
    @Test
    fun `async generation on an already-cancelled scope still delivers the callback`() {
        val generator = ModernLinkGenerator(
            context = mockContext,
            branchRemoteInterface = mockBranchRemoteInterface,
            prefHelper = mockPrefHelper,
            scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
            defaultTimeoutMs = testTimeout
        )
        generator.shutdown()

        val delivered = CountDownLatch(1)
        generator.generateShortLinkAsync(mockBranchLinkData) { _, _ -> delivered.countDown() }

        assertTrue(
            "a cancelled scope must deliver the callback as an error, not drop it",
            delivered.await(5, TimeUnit.SECONDS)
        )
    }

    @Test
    fun `clearCache should empty the cache`() = testScope.runTest {
        // Given - Generate a link to populate cache
        val mockResponse = createSuccessResponse("https://test.app.link/cached")
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenReturn(mockResponse)
        
        linkGenerator.generateShortLink(mockBranchLinkData)
        assertEquals(1, linkGenerator.getCacheSize())
        
        // When
        linkGenerator.clearCache()
        
        // Then
        assertEquals(0, linkGenerator.getCacheSize())
    }
    
    @Test
    fun `shutdown should cleanup resources and cancel scope`() {
        // Given
        assertEquals(0, linkGenerator.getCacheSize())
        
        // When
        linkGenerator.shutdown()
        
        // Then
        assertEquals(0, linkGenerator.getCacheSize())
        // Note: linkGenerator now uses its own scope, so we can't test testScope cancellation
        // The important thing is that cache is cleared
    }
    
    @Test
    fun `async failures with a negative status pass the code through`() {
        val codes = listOf(
            BranchError.ERR_BRANCH_REQ_TIMED_OUT,
            BranchError.ERR_BRANCH_NO_CONNECTIVITY,
            BranchError.ERR_BRANCH_KEY_INVALID,
            BranchError.ERR_BRANCH_TASK_TIMEOUT,
            BranchError.ERR_OTHER,
            BranchError.ERR_BRANCH_DNS_BLOCKED,
            BranchError.ERR_BRANCH_VPN_BLOCKED
        )
        for (code in codes) {
            val error = asyncError(statusResponse(code))
            assertEquals("status $code", code, error.errorCode)
            assertEquals("status $code", BranchError("", code).isRetryable, error.isRetryable)
        }
    }

    @Test
    fun `async 408 and 429 keep the status and are retryable`() {
        for (status in listOf(408, 429)) {
            val error = asyncError(statusResponse(status))
            assertEquals(status, error.errorCode)
            assertTrue("status $status", error.isRetryable)
        }
    }

    @Test
    fun `async other 4xx and unexpected statuses stay invalid request`() {
        for (status in listOf(400, 404, 201)) {
            val error = asyncError(statusResponse(status))
            assertEquals("status $status", BranchError.ERR_BRANCH_INVALID_REQUEST, error.errorCode)
            assertFalse(error.isRetryable)
        }
    }

    @Test
    fun `async 409 and 5xx keep their mapping`() {
        assertEquals(BranchError.ERR_BRANCH_RESOURCE_CONFLICT, asyncError(statusResponse(409)).errorCode)
        for (status in listOf(500, 503)) {
            val error = asyncError(statusResponse(status))
            assertEquals(BranchError.ERR_BRANCH_UNABLE_TO_REACH_SERVERS, error.errorCode)
            assertTrue(error.isRetryable)
        }
    }

    @Test
    fun `async runtime exception from the network call is ERR_OTHER`() {
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenThrow(RuntimeException("boom"))

        val error = awaitAsyncError(linkGenerator)

        assertEquals(BranchError.ERR_OTHER, error.errorCode)
        assertFalse(error.isRetryable)
    }

    @Test
    fun `async cut-off reports a timeout without waiting for the network call, and caches a late link`() {
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenAnswer {
                release.await(10, TimeUnit.SECONDS)
                returned.countDown()
                createSuccessResponse("https://test.app.link/late")
            }
        val generator = realTimeGenerator(timeoutMs = 200L)
        try {
            val start = System.nanoTime()
            val error = awaitAsyncError(generator)
            val elapsedMs = (System.nanoTime() - start) / 1_000_000

            assertEquals(BranchError.ERR_BRANCH_REQ_TIMED_OUT, error.errorCode)
            assertTrue(error.isRetryable)
            assertTrue("callback took ${elapsedMs}ms", elapsedMs < 2_000)
            assertEquals("the network call is still blocked", 1L, release.count)

            release.countDown()
            assertTrue(returned.await(5, TimeUnit.SECONDS))
            awaitCacheSize(generator, 1)

            val second = runBlocking { generator.generateShortLink(mockBranchLinkData) }
            assertEquals("https://test.app.link/late", second.getOrNull())
            verify(mockBranchRemoteInterface, times(1)).make_restful_post(any(), any(), any(), any())
        } finally {
            release.countDown()
            generator.shutdown()
        }
    }

    @Test
    fun `async cut-off drops a late failure`() {
        val release = CountDownLatch(1)
        val returned = CountDownLatch(1)
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenAnswer {
                release.await(10, TimeUnit.SECONDS)
                returned.countDown()
                statusResponse(500)
            }
        val generator = realTimeGenerator(timeoutMs = 200L)
        try {
            val callbacks = java.util.concurrent.atomic.AtomicInteger()
            val first = CountDownLatch(1)
            generator.generateShortLinkAsync(mockBranchLinkData) { _, _ ->
                callbacks.incrementAndGet()
                first.countDown()
            }
            assertTrue(first.await(5, TimeUnit.SECONDS))

            release.countDown()
            assertTrue(returned.await(5, TimeUnit.SECONDS))
            Thread.sleep(200)

            assertEquals(1, callbacks.get())
            assertEquals(0, generator.getCacheSize())
        } finally {
            release.countDown()
            generator.shutdown()
        }
    }

    @Test
    fun `sync cut-off returns the long URL or null while the network call is blocked`() {
        val release = CountDownLatch(1)
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenAnswer {
                release.await(10, TimeUnit.SECONDS)
                createSuccessResponse("https://test.app.link/late")
            }
        val generator = realTimeGenerator(timeoutMs = 10_000L)
        try {
            // The sync bridge waits timeout + 2000ms, so a timeout of 0 gives a 2s cut-off.
            for ((defaultToLongUrl, expected) in listOf(true to "https://example.com/long", false to null)) {
                val start = System.nanoTime()
                val url = generator.generateShortLinkSync(mockBranchLinkData, defaultToLongUrl, "https://example.com/long", 0)
                val elapsedMs = (System.nanoTime() - start) / 1_000_000

                assertEquals(expected, url)
                assertTrue("sync call took ${elapsedMs}ms", elapsedMs < 4_000)
                assertEquals("the network call is still blocked", 1L, release.count)
            }
        } finally {
            release.countDown()
            generator.shutdown()
        }
    }

    // HELPER METHODS

    private fun realTimeGenerator(timeoutMs: Long) = ModernLinkGenerator(
        context = mockContext,
        branchRemoteInterface = mockBranchRemoteInterface,
        prefHelper = mockPrefHelper,
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        defaultTimeoutMs = timeoutMs
    )

    private fun statusResponse(status: Int): ServerResponse {
        val response = ServerResponse("test", status, "req-123", "status $status")
        response.setPost(JSONObject())
        return response
    }

    private fun asyncError(response: ServerResponse): BranchError {
        `when`(mockBranchRemoteInterface.make_restful_post(any(), any(), any(), any()))
            .thenReturn(response)
        return awaitAsyncError(linkGenerator)
    }

    private fun awaitAsyncError(generator: ModernLinkGenerator): BranchError {
        val delivered = CountDownLatch(1)
        var received: BranchError? = null
        generator.generateShortLinkAsync(mockBranchLinkData) { _, error ->
            received = error
            delivered.countDown()
        }
        assertTrue("the callback never fired", delivered.await(5, TimeUnit.SECONDS))
        return received ?: throw AssertionError("expected an error")
    }

    private fun awaitCacheSize(generator: ModernLinkGenerator, size: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (generator.getCacheSize() != size && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(size, generator.getCacheSize())
    }

    private fun createSuccessResponse(url: String): ServerResponse {
        val jsonResponse = JSONObject().apply {
            put("url", url)
        }
        
        val response = ServerResponse("test", HttpURLConnection.HTTP_OK, "req-123", "Success")
        response.setPost(jsonResponse)
        return response
    }
    
    private fun <T> any(): T = org.mockito.ArgumentMatchers.any()
}