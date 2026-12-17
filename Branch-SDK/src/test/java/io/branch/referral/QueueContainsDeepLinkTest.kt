package io.branch.referral

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment

/** containsDeepLink() decides whether a background keeps sessionParams, so an open must not count. */
class QueueContainsDeepLinkTest : BranchTestBase() {

    private lateinit var queue: BranchRequestQueue

    @Before
    fun setUpQueue() {
        super.setUpBase()
        // A fresh queue: clear() keeps deep link requests other tests left behind.
        Branch.shutDown()
        Branch.initialize(
            RuntimeEnvironment.getApplication(),
            BranchConfiguration.Builder("key_live_test123").build(),
        )
        queue = BranchRequestQueue.getInstance(RuntimeEnvironment.getApplication())
        queue.clear()
    }

    // A request left queued would be sent during the next test.
    @After
    override fun tearDownBase() {
        queue.clear()
        Branch.shutDown()
        super.tearDownBase()
    }

    @Test
    fun queuedDeepLink_isFoundByContainsDeepLink() {
        queue.enqueue(locked(RequestDeepLink(RuntimeEnvironment.getApplication(), null, false)))

        assertTrue(queue.containsDeepLink())
    }

    @Test
    fun queuedOpen_isNotADeepLink() {
        queue.enqueue(locked(RequestOpen(RuntimeEnvironment.getApplication(), null, false, null)))

        assertFalse(queue.containsDeepLink())
    }

    // Kept queued, so it's never sent. A request that Branch.shutDown() cancels while it's being sent calls
    // handleFailure, which reaches the next test's Branch instance through Branch.getInstance().
    private fun <T : ServerRequest> locked(request: T): T = request.apply {
        addProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.GAID_FETCH_WAIT_LOCK)
    }
}
