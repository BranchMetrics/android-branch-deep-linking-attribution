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
        queue.enqueue(RequestDeepLink(RuntimeEnvironment.getApplication(), null, false))

        assertTrue(queue.containsDeepLink())
    }

    @Test
    fun queuedOpen_isNotADeepLink() {
        queue.enqueue(RequestOpen(RuntimeEnvironment.getApplication(), null, false, null))

        assertFalse(queue.containsDeepLink())
    }
}
