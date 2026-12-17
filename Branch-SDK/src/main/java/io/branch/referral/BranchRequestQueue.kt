package io.branch.referral

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Request retry tracking information
 * Follows SRP - single responsibility for tracking retry data
 *
 * EMT-3870: elapsed time is measured with SystemClock.elapsedRealtime() (monotonic) rather than
 * System.currentTimeMillis() (wall clock), so a device clock change can never make a request that
 * hasn't really been waiting look timed out, nor mask one that has.
 */
private data class RequestRetryInfo(
    val requestId: String,
    val firstAttemptTime: Long = SystemClock.elapsedRealtime(),
    var retryCount: Int = 0,
    var lastAttemptTime: Long = SystemClock.elapsedRealtime(),
    var firstWaitLockTime: Long = 0L
) {
    fun hasExceededRetryLimit(maxRetries: Int): Boolean = retryCount >= maxRetries

    fun hasExceededTimeout(timeoutMs: Long): Boolean =
        (SystemClock.elapsedRealtime() - firstAttemptTime) > timeoutMs

    fun hasExceededWaitLockTimeout(timeoutMs: Long): Boolean =
        firstWaitLockTime > 0 && (SystemClock.elapsedRealtime() - firstWaitLockTime) > timeoutMs

    fun incrementRetry() {
        retryCount++
        lastAttemptTime = SystemClock.elapsedRealtime()
    }

    fun markFirstWaitLock() {
        if (firstWaitLockTime == 0L) {
            firstWaitLockTime = SystemClock.elapsedRealtime()
        }
    }
}

/**
 * Modern Kotlin-based request queue using Coroutines and Channels
 * Replaces the manual queueing system with a more robust, thread-safe solution
 * Maintains compatibility with ServerRequestQueue.java functionality
 */
class BranchRequestQueue private constructor(private val context: Context) {
    
    companion object {
        // Queue size limit (matches ServerRequestQueue.java)
        private const val MAX_ITEMS = 25
        private const val PREF_KEY = "BNCServerRequestQueue"
        
        // Retry mechanism constants - prevents infinite loops
        private const val MAX_RETRY_ATTEMPTS = 5
        private const val REQUEST_TIMEOUT_MS = 30_000L // 30 seconds
        private const val RETRY_DELAY_MS = 100L
        
        @Volatile
        private var INSTANCE: WeakReference<BranchRequestQueue>? = null
        
        @JvmStatic
        fun getInstance(context: Context): BranchRequestQueue {
            // Check if we have a valid instance
            INSTANCE?.get()?.let { return it }
            
            // Create new instance with proper synchronization
            return synchronized(this) {
                // Double-check after acquiring lock
                INSTANCE?.get() ?: run {
                    val newInstance = BranchRequestQueue(context.applicationContext)
                    INSTANCE = WeakReference(newInstance)
                    BranchLogger.v("BranchRequestQueue instance created")
                    newInstance
                }
            }
        }
        
        @JvmStatic
        fun shutDown() {
            BranchLogger.v("BranchRequestQueue.shutDown called")
            INSTANCE?.get()?.let { instance ->
                instance.shutdown()
                INSTANCE = null
            }
            BranchLogger.v("BranchRequestQueue.shutDown completed")
        }
    }
    
    // Coroutine scope for managing queue operations
    private val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    
    // Single source of truth - only use queueList, channel is just for processing trigger
    private val queueList = Collections.synchronizedList(mutableListOf<ServerRequest>())
    private val processingTrigger = Channel<Unit>(capacity = Channel.UNLIMITED)
    
    // SharedPreferences for persistence (matches original)
    private val sharedPrefs = context.getSharedPreferences("BNC_Server_Request_Queue", Context.MODE_PRIVATE)
    
    // State management
    private val _queueState = MutableStateFlow(QueueState.IDLE)
    val queueState: StateFlow<QueueState> = _queueState.asStateFlow()
    
    private val networkCount = AtomicInteger(0)
    private val isProcessing = AtomicBoolean(false)
    
    // Track active requests and instrumentation data
    private val activeRequests = ConcurrentHashMap<String, ServerRequest>()
    val instrumentationExtraData: ConcurrentHashMap<String, String> = ConcurrentHashMap()
    
    // Track retry information for requests - prevents infinite loops
    private val requestRetryInfo = ConcurrentHashMap<String, RequestRetryInfo>()
    
    enum class QueueState {
        IDLE, PROCESSING, PAUSED, SHUTDOWN
    }
    
    init {
        // Initialize the queue but don't start processing yet
        // Processing will be started explicitly when the SDK is ready
        BranchLogger.v("BranchRequestQueue constructor called")
        BranchLogger.v("BranchRequestQueue constructor completed")
    }
    
    /**
     * Initialize the queue processing - must be called before any requests are processed
     */
    fun initialize() {
        // queueState only leaves IDLE once the coroutine runs, so the flag is what blocks a second loop.
        if (!isProcessing.compareAndSet(false, true)) {
            BranchLogger.v("initialize ignored: processing already started")
            return
        }
        BranchLogger.v("Initializing BranchRequestQueue with coroutines")
        BranchLogger.v("BranchRequestQueue.initialize called")
        startProcessing()
    }
    
    /**
     * Enqueue a new request - SYNCHRONOUS method for compatibility
     * Follows SRP - single responsibility for adding requests to queue
     */
    fun enqueue(request: ServerRequest) {
        BranchLogger.v("BranchRequestQueue.enqueue called for: ${request::class.simpleName}")
        
        if (_queueState.value == QueueState.SHUTDOWN) {
            BranchLogger.w("Cannot enqueue request - queue is shutdown")
            return
        }
        
        // Ensure queue is ready to process requests
        if (_queueState.value == QueueState.IDLE) {
            BranchLogger.v("Queue not initialized, initializing now")
            BranchLogger.v("Queue was IDLE during enqueue, initializing")
            initialize()
        }
        
        BranchLogger.v("Enqueuing request: $request")
        BranchLogger.v("Adding request to queue list")
        
        synchronized(queueList) {
            // Apply MAX_ITEMS limit like original ServerRequestQueue
            queueList.add(request)
            if (queueList.size >= MAX_ITEMS) {
                BranchLogger.v("Queue maxed out. Removing index 1.")
                if (queueList.size > 1) {
                    queueList.removeAt(1) // Remove second item, keep first like original
                }
            }
        }
        
        request.onRequestQueued()
        
        // Trigger processing without blocking
        queueScope.launch {
            try {
                BranchLogger.v("Triggering processing for: ${request::class.simpleName}")
                processingTrigger.send(Unit)
            } catch (e: Exception) {
                BranchLogger.e("Failed to trigger processing: ${e.message}")
                fail(request, RequestFailure.Internal, "Failed to trigger processing")
            }
        }
    }
    
    /**
     * Start processing requests from the queue
     * Follows SRP - single responsibility for queue processing coordination
     */
    private fun startProcessing() {
        BranchLogger.v("BranchRequestQueue.startProcessing called")
        queueScope.launch {
            _queueState.value = QueueState.PROCESSING
            BranchLogger.v("Queue state set to PROCESSING")
            
            try {
                for (trigger in processingTrigger) {
                    if (_queueState.value == QueueState.SHUTDOWN) break
                    
                    processNextRequest()
                }
            } catch (e: Exception) {
                BranchLogger.e("Error in request processing: ${e.message}")
            }
        }
    }
    
    /**
     * Process the next available request from queue
     * Follows SRP - single responsibility for processing next request
     */
    private suspend fun processNextRequest() {
        val request = synchronized(queueList) {
            queueList.firstOrNull()
        }
        
        if (request == null) {
            BranchLogger.v("No requests in queue to process")
            return
        }
        
        BranchLogger.v("BranchRequestQueue.processNextRequest called for: ${request::class.simpleName}")
        
        val requestId = generateRequestId(request)
        // Read once: a lock can be removed from another thread between two reads.
        val isWaitingOnLock = request.isWaitingOnProcessToFinish
        
        if (!canProcessRequest(request, isWaitingOnLock)) {
            if (isWaitingOnLock) {
                val waitLocks = request.printWaitLocks()
                BranchLogger.v("Request cannot be processed - waiting on locks: $waitLocks")
            }
            handleRequestCannotBeProcessed(request, requestId, isWaitingOnLock)
            return
        }
        
        // Active before it leaves the queue, so containsDeepLinkOrOpen never misses it.
        synchronized(queueList) {
            activeRequests[requestId] = request
            queueList.remove(request)
        }
        
        // Clear retry info for successful processing attempts
        requestRetryInfo.remove(requestId)
        
        try {
            // Increment network count
            networkCount.incrementAndGet()
            BranchLogger.v("Processing request: ${request::class.simpleName}, network count: ${networkCount.get()}")
            
            when {
                // NOTE (EMT-3859): a request that isWaitingOnProcessToFinish never reaches here,
                // because canProcessRequest() returns false for any waiting request and routes it
                // to handleRequestCannotBeProcessed() above. The former re-queue arm at this point
                // was dead code and was removed; lock-waiting is handled entirely by the retry path.
                !hasValidSession(request) -> {
                    BranchLogger.v("Request $request has no valid session")
                    BranchLogger.v("Request has no valid session")
                    
                    // Check if there are any initialization requests in the queue
                    val hasInitRequest = synchronized(queueList) {
                        queueList.any { it is ServerRequestInitSession }
                    }
                    
                    if (!hasInitRequest && request !is ServerRequestInitSession) {
                        BranchLogger.v("No init request in queue and no valid session - request will wait for session initialization")
                        // Add back to queue with delay and trigger auto-initialization if needed
                        delay(100)
                        synchronized(queueList) {
                            queueList.add(0, request)
                        }
                        processingTrigger.send(Unit)
                    } else {
                        BranchLogger.v("Handling failure for request without session")
                        fail(request, RequestFailure.NoSession, "Request has no session")
                    }
                }
                else -> {
                    BranchLogger.v("Executing request: ${request::class.simpleName}")
                    if (request is ServerRequestInitSession) {
                        BranchLogger.v("*** EXECUTING SESSION INITIALIZATION REQUEST: ${request::class.simpleName} ***")
                    }
                    executeRequest(request)
                }
            }
        } catch (e: Exception) {
            BranchLogger.e("Error processing request $request: ${e.message}")
            fail(request, RequestFailure.Internal, "Request processing failed: ${e.message}")
        } finally {
            activeRequests.remove(requestId)
            networkCount.decrementAndGet()
            BranchLogger.v("Request processing completed, network count: ${networkCount.get()}")
        }
    }
    
    /**
     * Generate consistent request ID for tracking purposes
     * Uses object identity to ensure same request always gets same ID
     * Follows SRP - single responsibility for ID generation
     */
    private fun generateRequestId(request: ServerRequest): String {
        return "${request::class.simpleName}_${System.identityHashCode(request)}"
    }
    
    /**
     * Handle requests that cannot be processed due to missing session or other conditions
     * Implements retry mechanism with limits to prevent infinite loops
     * Follows SRP - single responsibility for retry logic
     */
    private suspend fun handleRequestCannotBeProcessed(request: ServerRequest, requestId: String, isWaitingOnLock: Boolean) {
        val retryInfo = requestRetryInfo.getOrPut(requestId) {
            RequestRetryInfo(requestId)
        }

        // EMT-3859: lock-waiting requests are bounded only by the 30s timeout, not the retry count.
        // Check if request has exceeded limits
        if (shouldFailRequest(retryInfo, isWaitingOnLock)) {
            handleRequestFailureWithCleanup(request, requestId, retryInfo, isWaitingOnLock)
            // Remove from queue since it failed
            synchronized(queueList) {
                queueList.remove(request)
            }
            return
        }
        
        // Mark first wait lock time for timeout tracking
        if (request.isWaitingOnProcessToFinish) {
            retryInfo.markFirstWaitLock()
        }
        
        // Check for stuck locks and try to resolve them
        if (request.isWaitingOnProcessToFinish) {
            val waitLocks = request.printWaitLocks()
            
            // Check for timeout-based stuck locks (10 seconds)
            if (retryInfo.hasExceededWaitLockTimeout(10_000L)) {
                BranchLogger.v("STUCK_LOCK_DETECTION: Locks have been active for >10s, attempting resolution: $waitLocks")
                tryResolveStuckLocks(request, waitLocks)
            }
            // Check for SDK_INIT_WAIT_LOCK when session is already valid (immediate resolution)
            else if (waitLocks.contains("SDK_INIT_WAIT_LOCK") && isSessionValidForRequest(request)) {
                BranchLogger.v("STUCK_LOCK_DETECTION: SDK_INIT_WAIT_LOCK detected but session is valid, attempting immediate resolution")
                tryResolveStuckSdkInitLock(request)
            }
            // Check for retry-based stuck locks
            else if (retryInfo.retryCount >= 3 && waitLocks.contains("USER_AGENT_STRING_LOCK")) {
                BranchLogger.v("STUCK_LOCK_DETECTION: USER_AGENT_STRING_LOCK detected as stuck after ${retryInfo.retryCount} retries, attempting to resolve")
                tryResolveStuckUserAgentLock(request)
            }
        }
        
        // Increment retry count and attempt requeue
        retryInfo.incrementRetry()
        
        BranchLogger.v("Request cannot be processed yet, retry ${retryInfo.retryCount}/$MAX_RETRY_ATTEMPTS, re-queuing after delay")
        delay(RETRY_DELAY_MS)
        
        // Request stays in queue (don't remove), just trigger processing again
        processingTrigger.send(Unit)
    }
    
    /**
     * Determine if request should fail based on retry limits and timeout
     * Follows SRP - single responsibility for failure criteria evaluation
     */
    private fun shouldFailRequest(retryInfo: RequestRetryInfo, isWaitingOnLock: Boolean): Boolean {
        // EMT-3859: a request that is purely waiting on a process-wait-lock must not be bounded
        // by the retry counter (MAX_RETRY_ATTEMPTS * RETRY_DELAY_MS ~= 500ms, ~60x smaller than
        // the advertised 30s timeout). The counter keeps incrementing so the stuck-lock
        // heuristics still fire, but only the real REQUEST_TIMEOUT_MS (or the stuck-lock
        // resolver) may force-fail a lock-waiting request.
        val retryLimitApplies = !isWaitingOnLock
        return (retryLimitApplies && retryInfo.hasExceededRetryLimit(MAX_RETRY_ATTEMPTS)) ||
               retryInfo.hasExceededTimeout(REQUEST_TIMEOUT_MS)
    }
    
    /**
     * Handle request failure with proper cleanup
     * Follows SRP - single responsibility for failure handling and cleanup
     */
    private fun handleRequestFailureWithCleanup(
        request: ServerRequest,
        requestId: String,
        retryInfo: RequestRetryInfo,
        isWaitingOnLock: Boolean
    ) {
        // EMT-3859: a lock-waiting request can only reach failure through the timeout arm, so
        // never attribute its failure to the retry limit.
        // EMT-3869: report a timeout-specific error for the timeout arm so callers can tell a
        // process-lock-wait timeout apart from a genuinely missing session.
        val (failure, errorMessage) = when {
            !isWaitingOnLock && retryInfo.hasExceededRetryLimit(MAX_RETRY_ATTEMPTS) ->
                RequestFailure.NoSession to "Request exceeded maximum retry attempts (${MAX_RETRY_ATTEMPTS})"
            retryInfo.hasExceededTimeout(REQUEST_TIMEOUT_MS) ->
                RequestFailure.LockWaitTimeout to "Request exceeded timeout (${REQUEST_TIMEOUT_MS}ms)"
            else -> RequestFailure.NoSession to "Request failed unknown reason"
        }

        BranchLogger.v("$errorMessage for request: ${request::class.simpleName}")

        // Clean up retry tracking
        requestRetryInfo.remove(requestId)

        // Fail the request
        fail(request, failure, errorMessage)
    }
    
    /**
     * Fail a request with the code picked by its [RequestFailure]
     */
    private fun fail(request: ServerRequest, failure: RequestFailure, reason: String) {
        request.handleFailure(failure.code, reason)
    }

    /**
     * Execute the actual network request using appropriate dispatcher
     */
    private suspend fun executeRequest(request: ServerRequest) = withContext(Dispatchers.IO) {
        BranchLogger.v("Executing request: $request")
        BranchLogger.v("BranchRequestQueue.executeRequest called for: ${request::class.simpleName}")
        
        try {
            // Pre-execution on Main thread for UI-related updates
            withContext(Dispatchers.Main) {
                BranchLogger.v("Executing onPreExecute and doFinalUpdateOnMainThread")
                request.onPreExecute()
                request.doFinalUpdateOnMainThread()
            }
            
            // Background processing
            BranchLogger.v("Executing doFinalUpdateOnBackgroundThread")
            request.doFinalUpdateOnBackgroundThread()


            
            // Check if tracking is disabled
            val branch = Branch.getInstance()
            if (branch.trackingController.isTrackingDisabled && !request.prepareExecuteWithoutTracking()) {
                BranchLogger.v("The attribution level is NONE, handling response")
                fail(request, RequestFailure.AttributionNone, "")
                return@withContext
            }

            // TODO: Handle enqueuing setUserAlias & Logout more elegantly
            if(request is QueueOperationSetUserAlias || request is QueueOperationLogout) {
                val response = ServerResponse("", 200, "", "")
                withContext(Dispatchers.Main) {
                    BranchLogger.v("Handling response on main thread")
                    handleResponse(request, response)
                }
            }
            // Execute network call
            else {
                val branchKey = branch.prefHelper_.branchKey
                BranchLogger.v("Executing network call with branch key: $branchKey")
                val response = if (request.isGetRequest) {
                    branch.branchRemoteInterface.make_restful_get(
                        request.requestUrl,
                        request.getParams,
                        request.requestPath,
                        branchKey
                    )
                } else {
                    branch.branchRemoteInterface.make_restful_post(
                        request.getPostWithInstrumentationValues(instrumentationExtraData),
                        request.requestUrl,
                        request.requestPath,
                        branchKey
                    )
                }
                // Handle response on Main thread
                withContext(Dispatchers.Main) {
                    BranchLogger.v("Handling response on main thread")
                    handleResponse(request, response)
                }
            }
            
        } catch (e: Exception) {
            BranchLogger.e("Network request failed: ${e.message}")
            withContext(Dispatchers.Main) {
                fail(request, RequestFailure.Internal, "Network request failed: ${e.message}")
            }
        }
    }
    
    /**
     * Handle network response
     */
    private fun handleResponse(request: ServerRequest, response: ServerResponse?) {
        BranchLogger.v("BranchRequestQueue.handleResponse called for: ${request::class.simpleName}")
        
        if (response == null) {
            BranchLogger.v("Response is null, handling failure")
            fail(request, RequestFailure.Internal, "Null response")
            return
        }
        
        BranchLogger.v("Response status code: ${response.statusCode}")
        
        when (response.statusCode) {
            200 -> {
                try {
                    BranchLogger.v("Response successful, calling onRequestSucceeded")
                    
                    // Enhanced debugging for init session requests
                    if (request is ServerRequestInitSession) {
                        BranchLogger.v("*** SUCCESS: ${request::class.simpleName} request completed successfully ***")
                    }
                    
                    // Process ServerRequestInitSession response data before calling onRequestSucceeded
                    if (request is ServerRequestInitSession) {
                        processInitSessionResponse(request, response)
                    }
                    
                    request.onRequestSucceeded(response, Branch.getInstance())
                    
                    // Additional logging after successful completion
                    if (request is ServerRequestInitSession) {
                        try {
                            val legacyState = Branch.getInstance().initState
                            val hasUser = Branch.getInstance().prefHelper_.getRandomizedBundleToken() != PrefHelper.NO_STRING_VALUE
                            BranchLogger.v("After $request completion - LegacyState: $legacyState, hasUser: $hasUser")
                        } catch (e: Exception) {
                            BranchLogger.v("Could not access session state after request completion: ${e.message}")
                        }
                    }
                } catch (e: Exception) {
                    BranchLogger.e("Error in onRequestSucceeded: ${e.message}")
                    fail(request, RequestFailure.Internal, "Success handler failed")
                }
            }
            else -> {
                BranchLogger.v("Response failed with status: ${response.statusCode}")
                fail(request, RequestFailure.fromStatus(response.statusCode), response.failReason ?: "Request failed")
            }
        }
    }
    
    /**
     * Check if session is valid for the given request
     */
    private fun isSessionValidForRequest(request: ServerRequest): Boolean {
        val branch = Branch.getInstance()
        val hasSession = !branch.prefHelper_.sessionID.equals(PrefHelper.NO_STRING_VALUE)
        val hasDeviceToken = !branch.prefHelper_.getRandomizedDeviceToken().equals(PrefHelper.NO_STRING_VALUE)
        val hasUser = !branch.prefHelper_.getRandomizedBundleToken().equals(PrefHelper.NO_STRING_VALUE)
        val sessionInitialized = branch.initState is BranchSessionState.Initialized
        val canPerformOperations = branch.canPerformOperations()
        
        return (sessionInitialized || canPerformOperations) && hasSession && hasDeviceToken
    }
    
    /**
     * Try to resolve multiple types of stuck locks
     */
    private fun tryResolveStuckLocks(request: ServerRequest, waitLocks: String) {
        BranchLogger.v("STUCK_LOCK_RESOLUTION: Attempting to resolve stuck locks: $waitLocks")
        
        if (waitLocks.contains("USER_AGENT_STRING_LOCK")) {
            tryResolveStuckUserAgentLock(request)
        }
        
        // Add resolution for other common stuck locks
        if (waitLocks.contains("SDK_INIT_WAIT_LOCK")) {
            BranchLogger.v("STUCK_LOCK_RESOLUTION: Attempting to resolve stuck SDK_INIT_WAIT_LOCK")
            tryResolveStuckSdkInitLock(request)
        }
        
        if (waitLocks.contains("GAID_FETCH_WAIT_LOCK")) {
            BranchLogger.v("STUCK_LOCK_RESOLUTION: Forcing removal of stuck GAID_FETCH_WAIT_LOCK")
            request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.GAID_FETCH_WAIT_LOCK)
        }
        
        if (waitLocks.contains("INSTALL_REFERRER_FETCH_WAIT_LOCK")) {
            BranchLogger.v("STUCK_LOCK_RESOLUTION: Forcing removal of stuck INSTALL_REFERRER_FETCH_WAIT_LOCK")
            request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.INSTALL_REFERRER_FETCH_WAIT_LOCK)
        }
    }
    
    /**
     * Try to resolve a stuck USER_AGENT_STRING_LOCK
     * This can happen when user agent fetch fails or takes too long
     */
    private fun tryResolveStuckUserAgentLock(request: ServerRequest) {
        try {
            // Check if user agent is now available
            if (!android.text.TextUtils.isEmpty(Branch._userAgentString)) {
                BranchLogger.v("User agent is now available: ${Branch._userAgentString}, removing stuck lock")
                request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.USER_AGENT_STRING_LOCK)
                return
            }
            
            // If user agent is still empty after retries, force unlock to prevent infinite retry
            BranchLogger.v("STUCK_LOCK_RESOLUTION: Forcing removal of USER_AGENT_STRING_LOCK to unblock request processing")
            request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.USER_AGENT_STRING_LOCK)
            
            // Set a fallback user agent to prevent future issues
            if (android.text.TextUtils.isEmpty(Branch._userAgentString)) {
                Branch._userAgentString = "Branch-Android-SDK-Fallback"
                BranchLogger.v("Set fallback user agent to prevent future locks")
            }
            
        } catch (e: Exception) {
            BranchLogger.e("Error resolving stuck USER_AGENT_STRING_LOCK: ${e.message}")
            // Force unlock even if there's an error
            try {
                request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.USER_AGENT_STRING_LOCK)
            } catch (ex: Exception) {
                BranchLogger.e("Failed to force unlock USER_AGENT_STRING_LOCK: ${ex.message}")
            }
        }
    }
    
    /**
     * Try to resolve a stuck SDK_INIT_WAIT_LOCK
     * This can happen when session is already initialized but lock wasn't removed
     */
    private fun tryResolveStuckSdkInitLock(request: ServerRequest) {
        try {
            val branch = Branch.getInstance()
            
            // Check if session is actually valid now
            val hasSession = !branch.prefHelper_.sessionID.equals(PrefHelper.NO_STRING_VALUE)
            val hasDeviceToken = !branch.prefHelper_.getRandomizedDeviceToken().equals(PrefHelper.NO_STRING_VALUE)
            val hasUser = !branch.prefHelper_.getRandomizedBundleToken().equals(PrefHelper.NO_STRING_VALUE)
            val sessionInitialized = branch.initState is BranchSessionState.Initialized
            val canPerformOperations = branch.canPerformOperations()
            
            BranchLogger.v("SDK_INIT_WAIT_LOCK resolution check - hasSession: $hasSession, hasDeviceToken: $hasDeviceToken, hasUser: $hasUser, sessionInitialized: $sessionInitialized, canPerformOperations: $canPerformOperations")
            
            // If session is valid but lock is still present, remove it
            if ((sessionInitialized || canPerformOperations) && hasSession && hasDeviceToken) {
                BranchLogger.v("STUCK_LOCK_RESOLUTION: Session is initialized but SDK_INIT_WAIT_LOCK is still present, removing lock")
                request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.SDK_INIT_WAIT_LOCK)
                
                // Also call the official unlock method to ensure consistency
                try {
                    branch.unlockSDKInitWaitLock()
                } catch (e: Exception) {
                    BranchLogger.w("Failed to call unlockSDKInitWaitLock: ${e.message}")
                }
            } else {
                BranchLogger.v("Session not ready yet, keeping SDK_INIT_WAIT_LOCK")
            }
            
        } catch (e: Exception) {
            BranchLogger.e("Error resolving stuck SDK_INIT_WAIT_LOCK: ${e.message}")
            // Force unlock if there's an error to prevent infinite retry
            try {
                request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.SDK_INIT_WAIT_LOCK)
                BranchLogger.v("STUCK_LOCK_RESOLUTION: Force removed SDK_INIT_WAIT_LOCK due to error")
            } catch (ex: Exception) {
                BranchLogger.e("Failed to force unlock SDK_INIT_WAIT_LOCK: ${ex.message}")
            }
        }
    }
    
    /**
     * Process ServerRequestInitSession response to extract session tokens
     * Matches the logic from ServerRequestQueue.java for compatibility
     */
    private fun processInitSessionResponse(request: ServerRequestInitSession, response: ServerResponse) {
        BranchLogger.v("Processing init session response for: ${request::class.simpleName}")
        
        try {
            val branch = Branch.getInstance()
            if (branch.trackingController.isTrackingDisabled) {
                BranchLogger.v("The attribution level is NONE, skipping token processing")
                return
            }
            
            val respJson = response.getObject()
            if (respJson == null) {
                BranchLogger.v("Response JSON is null, skipping token processing")
                return
            }
            
            var updateRequestsInQueue = false
            
            // Process SessionID
            if (respJson.has(Defines.Jsonkey.SessionID.key)) {
                val sessionId = respJson.getString(Defines.Jsonkey.SessionID.key)
                branch.prefHelper_.sessionID = sessionId
                updateRequestsInQueue = true
                BranchLogger.v("Set SessionID: $sessionId")
            }
            
            // Process RandomizedBundleToken - this is what makes hasUser() return true
            if (respJson.has(Defines.Jsonkey.RandomizedBundleToken.key)) {
                val newRandomizedBundleToken = respJson.getString(Defines.Jsonkey.RandomizedBundleToken.key)
                val currentToken = branch.prefHelper_.getRandomizedBundleToken()
                
                if (currentToken != newRandomizedBundleToken) {
                    // On setting a new Randomized Bundle Token clear the link cache
                    branch.linkCache_.clear()
                    branch.prefHelper_.randomizedBundleToken = newRandomizedBundleToken
                    updateRequestsInQueue = true
                    BranchLogger.v("Set RandomizedBundleToken: $newRandomizedBundleToken (was: $currentToken)")
                }
            }
            
            // Process RandomizedDeviceToken
            if (respJson.has(Defines.Jsonkey.RandomizedDeviceToken.key)) {
                val deviceToken = respJson.getString(Defines.Jsonkey.RandomizedDeviceToken.key)
                branch.prefHelper_.randomizedDeviceToken = deviceToken
                updateRequestsInQueue = true
                BranchLogger.v("Set RandomizedDeviceToken: $deviceToken")
            }
            
            if (updateRequestsInQueue) {
                BranchLogger.v("Updating all requests in queue with new tokens")
                updateAllRequestsInQueue()
            }
            
        } catch (e: Exception) {
            BranchLogger.e("Error processing init session response: ${e.message}")
        }
    }
    
    /**
     * Check if request can be processed
     * ServerRequestInitSession types should always be processed to establish session
     * Follows SRP - single responsibility for processing eligibility
     */
    private fun canProcessRequest(request: ServerRequest, isWaiting: Boolean): Boolean {
        val needsSession = requestNeedsSession(request)
        val hasValidSession = hasValidSession(request)
        
        // Enhanced logic for ServerRequestInitSession types
        val result = when {
            // Always allow session initialization requests to proceed if not waiting
            request is ServerRequestInitSession -> {
                val canProceed = !isWaiting
                if (isWaiting) {
                    val waitLocks = request.printWaitLocks()
                    BranchLogger.v("ServerRequestInitSession waiting on locks: $waitLocks")
                }
                BranchLogger.v("ServerRequestInitSession can proceed: $canProceed (isWaiting: $isWaiting)")
                canProceed
            }
            // Regular requests need to check wait locks first
            isWaiting -> {
                val waitLocks = request.printWaitLocks()
                BranchLogger.v("Request is waiting on process locks: $waitLocks")
                false
            }
            // Then check session requirements
            needsSession && !hasValidSession -> {
                BranchLogger.v("Request needs session but doesn't have valid session")
                false
            }
            // Default allow
            else -> {
                BranchLogger.v("Request can proceed (default case)")
                true
            }
        }
        
        BranchLogger.v("canProcessRequest - isWaiting: $isWaiting, needsSession: $needsSession, hasValidSession: $hasValidSession, isInitSession: ${request is ServerRequestInitSession}, result: $result")
        return result
    }
    
    /**
     * Check if request needs a session
     */
    private fun requestNeedsSession(request: ServerRequest): Boolean {
        val result = when (request) {
            is ServerRequestInitSession -> false
            is ServerRequestCreateUrl -> false
            is QueueOperationLogout -> false
            is QueueOperationSetUserAlias -> false
            else -> true
        }
        BranchLogger.v("requestNeedsSession for ${request::class.simpleName} - result: $result")
        return result
    }
    
    /**
     * Check if valid session exists for request
     */
    private fun hasValidSession(request: ServerRequest): Boolean {
        if (!requestNeedsSession(request)) {
            BranchLogger.v("Request does not need session, returning true")
            return true
        }
        
        val branch = Branch.getInstance()
        val hasSession = !branch.prefHelper_.sessionID.equals(PrefHelper.NO_STRING_VALUE)
        val hasDeviceToken = !branch.prefHelper_.getRandomizedDeviceToken().equals(PrefHelper.NO_STRING_VALUE)
        val hasUser = !branch.prefHelper_.getRandomizedBundleToken().equals(PrefHelper.NO_STRING_VALUE)
        
        val result = hasSession && hasDeviceToken && hasUser
        
        BranchLogger.v("hasValidSession - hasSession: $hasSession, hasDeviceToken: $hasDeviceToken, hasUser: $hasUser, result: $result")
        return result
    }
    
    /**
     * Get current queue size (matches original API)
     */
    fun getSize(): Int {
        synchronized(queueList) {
            val size = queueList.size
            BranchLogger.v("BranchRequestQueue.getSize called - result: $size")
            return size
        }
    }
    
    /**
     * Peek at first request
     */
    fun peek(): ServerRequest? {
        BranchLogger.v("BranchRequestQueue.peek called")
        synchronized(queueList) {
            val result = queueList.firstOrNull()
            BranchLogger.v("Request peek result: ${result?.javaClass?.simpleName}")
            return result
        }
    }
    
    /** Whether a deep link or open request is queued or executing. */
    fun containsDeepLinkOrOpen(): Boolean {
        synchronized(queueList) {
            return queueList.any { it is RequestOpen || it is RequestDeepLink } ||
                activeRequests.values.any { it is RequestOpen || it is RequestDeepLink }
        }
    }

    /** Whether a RequestDeepLink is queued or executing, with its response not handled yet. */
    internal fun containsDeepLink(): Boolean = deepLinksWaiting().isNotEmpty()

    /** The RequestDeepLinks queued or executing, with their responses not handled yet. */
    internal fun deepLinksWaiting(): List<RequestDeepLink> {
        synchronized(queueList) {
            return (queueList + activeRequests.values).filterIsInstance<RequestDeepLink>()
                .filter { !it.responseHandled }.distinct()
        }
    }

    /**
     * Peek at request at specific index
     */
    fun peekAt(index: Int): ServerRequest? {
        BranchLogger.v("BranchRequestQueue.peekAt called for index: $index")
        synchronized(queueList) {
            val result = if (index >= 0 && index < queueList.size) {
                queueList[index]
            } else {
                null
            }
            BranchLogger.v("Request peek at index $index result: ${result?.javaClass?.simpleName}")
            return result
        }
    }
    
    /**
     * Insert request at specific index (matches original API)
     */
    fun insert(request: ServerRequest, index: Int) {
        synchronized(queueList) {
            try {
                BranchLogger.v("Queue operation insert. Request: $request Size: ${queueList.size} Index: $index")
                BranchLogger.v("BranchRequestQueue.insert called for: ${request::class.simpleName} at index: $index, current size: ${queueList.size}")
                val actualIndex = if (queueList.size < index) queueList.size else index
                queueList.add(actualIndex, request)
                BranchLogger.v("Request inserted at actual index: $actualIndex, new size: ${queueList.size}")
            } catch (e: Exception) {
                BranchLogger.e("Caught IndexOutOfBoundsException ${e.message}")
            }
        }
    }
    
    /**
     * Remove request at specific index
     */
    fun removeAt(index: Int): ServerRequest? {
        BranchLogger.v("BranchRequestQueue.removeAt called for index: $index")
        synchronized(queueList) {
            val result = if (index >= 0 && index < queueList.size) {
                queueList.removeAt(index)
            } else {
                null
            }
            BranchLogger.v("Request removal at index $index result: ${result?.javaClass?.simpleName}")
            return result
        }
    }
    
    /**
     * Remove specific request from queue
     */
    fun remove(request: ServerRequest?): Boolean {
        BranchLogger.v("BranchRequestQueue.remove called for: ${request?.javaClass?.simpleName}")
        synchronized(queueList) {
            val result = queueList.remove(request)
            BranchLogger.v("Request removal result: $result")
            return result
        }
    }
    
    /**
     * Removes a cancelled call's request that wasn't sent. When it sends a launch link and the next RequestDeepLink
     * queued after it sends none because of it, that one sends the link instead.
     */
    fun removeCancelled(request: ServerRequest): Boolean {
        synchronized(queueList) {
            val index = queueList.indexOf(request)
            if (index < 0) return false
            queueList.removeAt(index)
            if (request is RequestDeepLink && !request.sendsNoLink) {
                val next = queueList.drop(index).filterIsInstance<RequestDeepLink>().firstOrNull()
                if (next != null && next.sendsNoLink) {
                    BranchLogger.v("removeCancelled: the next call sends the cancelled call's launch link")
                    next.takeLaunchLink(request)
                }
            }
            return true
        }
    }

    /**
     * Gives link, the launch link of request, which failed, to the next RequestDeepLink queued after it when that
     * one sends none because of it. Returns whether that one took the link.
     */
    fun handOnLaunchLink(request: ServerRequest, link: JSONObject, referrerClickId: String?): Boolean {
        synchronized(queueList) {
            // A request that failed while it waited to be sent is still queued, and one that failed before it was
            // queued has no request queued after it.
            val index = queueList.indexOf(request)
            if (index < 0 && !activeRequests.containsValue(request)) return false
            val next = queueList.drop(index + 1).filterIsInstance<RequestDeepLink>().firstOrNull()
            if (next == null || !next.sendsNoLink) return false
            BranchLogger.v("handOnLaunchLink: the next call sends the launch link of a request that failed")
            next.takeLaunchLink(link, referrerClickId)
            return true
        }
    }

    /**
     * Insert request at front (matches original API)
     */
    fun insertRequestAtFront(request: ServerRequest) {
        BranchLogger.v("Queue operation insertRequestAtFront $request networkCount_: ${networkCount.get()}")
        BranchLogger.v("BranchRequestQueue.insertRequestAtFront called for: ${request::class.simpleName}, network count: ${networkCount.get()}")
        
        if (networkCount.get() == 0) {
            insert(request, 0)
            BranchLogger.v("Inserted request at index 0 (network count was 0)")
        } else {
            insert(request, 1)
            BranchLogger.v("Inserted request at index 1 (network count was ${networkCount.get()})")
        }
    }
    
    /**
     * Get self init request (matches original API)
     */
    fun getSelfInitRequest(): ServerRequest? {
        synchronized(queueList) {
            for (req in queueList) {
                BranchLogger.v("Checking if $req is instanceof ServerRequestInitSession")
                if (req is ServerRequestInitSession) {
                    BranchLogger.v("$req is initiated by client: ${req.initiatedByClient}")
                    if (req.initiatedByClient) {
                        BranchLogger.v("Found self init request: ${req::class.simpleName}")
                        return req
                    }
                }
            }
        }
        BranchLogger.v("No self init request found in queue")
        return null
    }
    
    /**
     * Whether the queue can clear init data: true when at most one init request remains
     * (the one currently being removed). Mirrors ServerRequestQueue.canClearInitData() so the
     * modern adapter keeps API parity with the legacy queue.
     */
    fun canClearInitData(): Boolean {
        synchronized(queueList) {
            return queueList.count { it is ServerRequestInitSession } <= 1
        }
    }

    /**
     * Unlock process wait (matches original API)
     */
    fun unlockProcessWait(lock: ServerRequest.PROCESS_WAIT_LOCK) {
        BranchLogger.v("Queue operation unlockProcessWait $lock")
        BranchLogger.v("BranchRequestQueue.unlockProcessWait called for lock: $lock")
        
        synchronized(queueList) {
            for (req in queueList) {
                req.removeProcessWaitLock(lock)
            }
        }
        BranchLogger.v("Process wait lock $lock removed from all requests")
    }
    
    /**
     * Update all requests in queue
     */
    fun updateAllRequestsInQueue() {
        BranchLogger.v("BranchRequestQueue.updateAllRequestsInQueue called")
        synchronized(queueList) {
            for (req in queueList) {
                req.updateEnvironment(context, req.post)
            }
        }
        BranchLogger.v("BranchRequestQueue.updateAllRequestsInQueue completed")
    }
    
    /**
     * Clear init data after initialization
     */
    fun clearDeepLinkStorage() {
        BranchLogger.v("BranchRequestQueue.clearDeepLinkStorage called")
        synchronized(queueList) {
            val prefHelper_ = Branch.getInstance().prefHelper

            if (prefHelper_ != null) {
                prefHelper_.setLinkClickIdentifier(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setGoogleSearchInstallIdentifier(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setAppStoreReferrer(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setExternalIntentUri(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setExternalIntentExtra(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setAppLink(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setPushIdentifier(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setInstallReferrerParams(PrefHelper.NO_STRING_VALUE)
                prefHelper_.setIsFullAppConversion(false)
                prefHelper_.setInitialReferrer(PrefHelper.NO_STRING_VALUE)

                if (prefHelper_.getLong(PrefHelper.KEY_PREVIOUS_UPDATE_TIME) == 0L) {
                    prefHelper_.setLong(
                        PrefHelper.KEY_PREVIOUS_UPDATE_TIME,
                        prefHelper_.getLong(PrefHelper.KEY_LAST_KNOWN_UPDATE_TIME)
                    )
                }
            }
        }
        BranchLogger.v("BranchRequestQueue.postInitClear completed")
    }
    
    /**
     * Check if queue has user
     */
    fun hasUser(): Boolean {
        val hasUser = !Branch.getInstance().prefHelper_.getRandomizedBundleToken().equals(PrefHelper.NO_STRING_VALUE)
        BranchLogger.v("BranchRequestQueue.hasUser called - result: $hasUser")
        return hasUser
    }
    
    /**
     * Add extra instrumentation data
     */
    fun addExtraInstrumentationData(key: String, value: String) {
        BranchLogger.v("BranchRequestQueue.addExtraInstrumentationData called - key: $key, value: $value")
        instrumentationExtraData[key] = value
        BranchLogger.v("BranchRequestQueue.addExtraInstrumentationData completed")
    }
    
    /**
     * Clear all requests from queue, except RequestDeepLinks: a /v3/deeplink the app asked for is always sent.
     * Returns the queued requests it removed.
     * Follows SRP - single responsibility for clearing queue state
     */
    fun clear(): List<ServerRequest> {
        BranchLogger.v("BranchRequestQueue.clear called")
        val removed = synchronized(queueList) {
            queueList.filter { it !is RequestDeepLink }.also { queueList.retainAll { it is RequestDeepLink } }
        }
        activeRequests.values.removeAll { it !is RequestDeepLink || it.responseHandled }
        requestRetryInfo.clear()
        BranchLogger.v("BranchRequestQueue.clear completed")
        return removed
    }
    
    /**
     * Pause queue processing
     */
    fun pause() {
        _queueState.value = QueueState.PAUSED
    }
    
    /**
     * Resume queue processing
     */
    fun resume() {
        if (_queueState.value == QueueState.PAUSED) {
            _queueState.value = QueueState.PROCESSING
        }
    }
    
    /**
     * Shutdown the queue and cleanup resources
     * Follows SRP - single responsibility for clean shutdown with proper cleanup
     */
    fun shutdown() {
        BranchLogger.v("BranchRequestQueue.shutdown called")
        _queueState.value = QueueState.SHUTDOWN
        queueScope.cancel()
        
        // Clean up retry tracking maps to prevent memory leaks
        cleanupRetryTrackingMaps()
        
        BranchLogger.v("BranchRequestQueue.shutdown completed")
    }
    
    /**
     * Clean up retry tracking maps to prevent memory leaks
     * Follows SRP - single responsibility for memory cleanup
     */
    private fun cleanupRetryTrackingMaps() {
        try {
            requestRetryInfo.clear()
            activeRequests.clear()
            BranchLogger.v("Retry tracking maps cleaned up")
        } catch (e: Exception) {
            BranchLogger.e("Error cleaning up retry tracking maps: ${e.message}")
        }
    }
    
    /**
     * Print queue state for debugging
     */
    fun printQueue() {
        if (BranchLogger.loggingLevel.level >= BranchLogger.BranchLogLevel.VERBOSE.level) {
            val activeCount = activeRequests.size
            BranchLogger.v("Queue state: ${_queueState.value}, Active requests: $activeCount, Network count: ${networkCount.get()}")
        }
        BranchLogger.v("Queue state: ${_queueState.value}, Queue size: ${getSize()}, Active requests: ${activeRequests.size}, Network count: ${networkCount.get()}")
    }
} 