package io.branch.referral

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BranchErrorTest {

    private val unusedCodes = listOf(
        BranchError.ERR_BRANCH_INIT_FAILED,
        BranchError.ERR_API_LVL_14_NEEDED,
        BranchError.ERR_BRANCH_ALREADY_INITIALIZED,
        BranchError.ERR_IMPROPER_REINITIALIZATION
    )

    private val liveBranchCodes = listOf(
        BranchError.ERR_NO_SESSION,
        BranchError.ERR_NO_INTERNET_PERMISSION,
        BranchError.ERR_BRANCH_DUPLICATE_URL,
        BranchError.ERR_BRANCH_NOT_INSTANTIATED,
        BranchError.ERR_BRANCH_NO_SHARE_OPTION,
        BranchError.ERR_BRANCH_REQ_TIMED_OUT,
        BranchError.ERR_BRANCH_UNABLE_TO_REACH_SERVERS,
        BranchError.ERR_BRANCH_NO_CONNECTIVITY,
        BranchError.ERR_BRANCH_KEY_INVALID,
        BranchError.ERR_BRANCH_RESOURCE_CONFLICT,
        BranchError.ERR_BRANCH_INVALID_REQUEST,
        BranchError.ERR_BRANCH_TRACKING_DISABLED,
        BranchError.ERR_BRANCH_TASK_TIMEOUT,
        BranchError.ERR_NETWORK_ON_MAIN,
        BranchError.ERR_OTHER,
        BranchError.ERR_BRANCH_DNS_BLOCKED,
        BranchError.ERR_BRANCH_VPN_BLOCKED
    )

    private val httpStatuses = listOf(400, 404, 408, 409, 429, 500, 503)

    private val allCodes = liveBranchCodes + unusedCodes + httpStatuses

    @Test
    fun joinsContextAndTableTextWithOneSpace() {
        val error = BranchError("Request: v2/event/standard.", BranchError.ERR_BRANCH_TRACKING_DISABLED)

        assertEquals(
            "Request: v2/event/standard. The request was dropped because the attribution level is NONE." +
                " Set the attribution level to a value other than NONE.",
            error.message
        )
    }

    @Test
    fun trimsContextBeforeJoining() {
        val error = BranchError("  Failed logEvent server request:  ", BranchError.ERR_BRANCH_NO_CONNECTIVITY)

        assertEquals(
            "Failed logEvent server request: The device could not connect to the Branch servers.",
            error.message
        )
    }

    @Test
    fun contextWithoutEndPunctuationGetsAPeriod() {
        val error = BranchError("Request exceeded timeout (30000ms) ", BranchError.ERR_BRANCH_REQ_TIMED_OUT)

        assertEquals(
            "Request exceeded timeout (30000ms). The request to the Branch servers timed out.",
            error.message
        )
    }

    @Test
    fun contextEndingInPunctuationKeepsIt() {
        for (context in listOf("Done.", "Why?", "Stop!", "Request:")) {
            val error = BranchError(context, BranchError.ERR_OTHER)
            assertEquals("$context Branch encountered an error.", error.message)
        }
    }

    @Test
    fun emptyOrBlankContextGivesTableTextAlone() {
        for (context in listOf("", "   ", null)) {
            val error = BranchError(context, BranchError.ERR_OTHER)
            assertEquals("Branch encountered an error.", error.message)
        }
    }

    @Test
    fun everyEntryIsJoinedWithExactlyOneSpace() {
        for (code in allCodes) {
            val tableText = BranchError("", code).message
            val error = BranchError("Context.", code)
            assertEquals("code $code", "Context. $tableText", error.message)
            assertFalse("code $code", tableText.startsWith(" "))
        }
    }

    @Test
    fun networkOnMainKeepsItsCode() {
        val error = BranchError("", BranchError.ERR_NETWORK_ON_MAIN)

        assertEquals(BranchError.ERR_NETWORK_ON_MAIN, error.errorCode)
        assertEquals("A network request was made on the main thread.", error.message)
    }

    @Test
    fun adBlockerCodesKeepTheirCodeAndText() {
        val dns = BranchError("", BranchError.ERR_BRANCH_DNS_BLOCKED)
        val vpn = BranchError("", BranchError.ERR_BRANCH_VPN_BLOCKED)

        assertEquals(-123, dns.errorCode)
        assertEquals("The request was blocked, possibly by an ad blocker or DNS filter.", dns.message)
        assertEquals(-124, vpn.errorCode)
        assertEquals("The request was blocked, possibly by a VPN-based ad blocker.", vpn.message)
    }

    @Test
    fun timeoutAndRateLimitKeepTheirStatusAndOwnText() {
        val timeout = BranchError("", 408)
        val rateLimited = BranchError("", 429)
        val invalid = BranchError("", 404)

        assertEquals(408, timeout.errorCode)
        assertEquals("The Branch servers timed out waiting for the request.", timeout.message)
        assertEquals(429, rateLimited.errorCode)
        assertEquals("The Branch servers are limiting requests, please try again shortly.", rateLimited.message)
        assertEquals(404, invalid.errorCode)
        assertEquals("The network request was invalid.", invalid.message)
    }

    @Test
    fun unknownStatusFallsBackToErrOther() {
        for (status in listOf(-1, 0, 200, 201, 302, -103)) {
            val error = BranchError("", status)
            assertEquals("status $status", BranchError.ERR_OTHER, error.errorCode)
            assertEquals("Branch encountered an error.", error.message)
            assertFalse(error.isRetryable)
        }
    }

    @Test
    fun everyTableEntryEndsWithAPeriod() {
        for (code in allCodes) {
            val message = BranchError("", code).message
            assertTrue("code $code: \"$message\"", message.endsWith("."))
        }
    }

    @Test
    fun noLiveEntryContainsStaleInstructions() {
        val banned = listOf("tracking", "manifest", "init?", "BranchLikedApp")
        for (code in liveBranchCodes + httpStatuses) {
            val message = BranchError("", code).message
            for (word in banned) {
                assertFalse("code $code contains \"$word\": \"$message\"", message.contains(word, ignoreCase = true))
            }
        }
    }

    @Test
    fun retryableCodesMatchTheList() {
        val retryable = listOf(
            500, 503, 599, 408, 429,
            BranchError.ERR_BRANCH_REQ_TIMED_OUT,
            BranchError.ERR_BRANCH_UNABLE_TO_REACH_SERVERS,
            BranchError.ERR_BRANCH_NO_CONNECTIVITY,
            BranchError.ERR_BRANCH_TASK_TIMEOUT
        )
        for (code in retryable) {
            assertTrue("code $code", BranchError("", code).isRetryable)
        }
    }

    @Test
    fun nonRetryableCodesMatchTheList() {
        val notRetryable = listOf(
            400, 401, 403, 404, 409, 422,
            BranchError.ERR_NO_SESSION,
            BranchError.ERR_NO_INTERNET_PERMISSION,
            BranchError.ERR_BRANCH_DUPLICATE_URL,
            BranchError.ERR_BRANCH_NOT_INSTANTIATED,
            BranchError.ERR_BRANCH_NO_SHARE_OPTION,
            BranchError.ERR_BRANCH_KEY_INVALID,
            BranchError.ERR_BRANCH_RESOURCE_CONFLICT,
            BranchError.ERR_BRANCH_INVALID_REQUEST,
            BranchError.ERR_BRANCH_TRACKING_DISABLED,
            BranchError.ERR_NETWORK_ON_MAIN,
            BranchError.ERR_OTHER,
            BranchError.ERR_BRANCH_DNS_BLOCKED,
            BranchError.ERR_BRANCH_VPN_BLOCKED
        ) + unusedCodes
        for (code in notRetryable) {
            assertFalse("code $code", BranchError("", code).isRetryable)
        }
    }

    @Test
    fun branchExceptionExposesRetryableThroughBranchError() {
        val exception = BranchException(BranchError("", BranchError.ERR_BRANCH_NO_CONNECTIVITY))

        assertTrue(exception.branchError.isRetryable)
    }
}
