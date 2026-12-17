package io.branch.referral

import org.junit.Assert.assertEquals
import org.junit.Test

class RequestFailureTest {

    @Test
    fun eachCaseHasItsCode() {
        assertEquals(BranchError.ERR_NO_SESSION, RequestFailure.NoSession.code)
        assertEquals(BranchError.ERR_BRANCH_REQ_TIMED_OUT, RequestFailure.LockWaitTimeout.code)
        assertEquals(BranchError.ERR_BRANCH_TRACKING_DISABLED, RequestFailure.AttributionNone.code)
        assertEquals(404, RequestFailure.Http(404).code)
        assertEquals(BranchError.ERR_BRANCH_NO_CONNECTIVITY, RequestFailure.Transport(BranchError.ERR_BRANCH_NO_CONNECTIVITY).code)
        assertEquals(BranchError.ERR_OTHER, RequestFailure.Internal.code)
    }

    @Test
    fun fromStatusSplitsHttpAndTransport() {
        assertEquals(RequestFailure.Http(200), RequestFailure.fromStatus(200))
        assertEquals(RequestFailure.Http(201), RequestFailure.fromStatus(201))
        assertEquals(RequestFailure.Http(404), RequestFailure.fromStatus(404))
        assertEquals(RequestFailure.Http(500), RequestFailure.fromStatus(500))
        assertEquals(RequestFailure.Transport(-113), RequestFailure.fromStatus(-113))
        assertEquals(RequestFailure.Transport(-111), RequestFailure.fromStatus(-111))
    }

    @Test
    fun fromStatusKeepsTheCode() {
        for (status in listOf(200, 201, 404, 500, -113, -111)) {
            assertEquals(status, RequestFailure.fromStatus(status).code)
        }
    }

    @Test
    fun toBranchErrorUsesContextAndCode() {
        val cases = listOf(
            RequestFailure.NoSession,
            RequestFailure.LockWaitTimeout,
            RequestFailure.AttributionNone,
            RequestFailure.Http(503),
            RequestFailure.Transport(BranchError.ERR_BRANCH_TASK_TIMEOUT),
            RequestFailure.Internal
        )
        for (failure in cases) {
            val error = failure.toBranchError("Null response")
            val expected = BranchError("Null response", failure.code)

            assertEquals(failure.code, error.errorCode)
            assertEquals(expected.message, error.message)
            assertEquals(expected.isRetryable, error.isRetryable)
        }
    }

    @Test
    fun internalReportsErrOtherForLogoutAndSetUserAlias() {
        val error = RequestFailure.Internal.toBranchError("Error in logout method. Current identity value: bob")

        assertEquals(BranchError.ERR_OTHER, error.errorCode)
        assertEquals("Error in logout method. Current identity value: bob. Branch encountered an error.", error.message)
    }
}
