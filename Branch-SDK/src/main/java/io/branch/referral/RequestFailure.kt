package io.branch.referral

/**
 * Why a queued request failed. The single place the request queue picks an error code.
 */
internal sealed class RequestFailure {

    abstract val code: Int

    /** The request needs a session and none was established. */
    object NoSession : RequestFailure() {
        override val code: Int = BranchError.ERR_NO_SESSION
    }

    /** The request waited on a process lock past the queue timeout. */
    object LockWaitTimeout : RequestFailure() {
        override val code: Int = BranchError.ERR_BRANCH_REQ_TIMED_OUT
    }

    /** The request was dropped because the attribution level is NONE. */
    object AttributionNone : RequestFailure() {
        override val code: Int = BranchError.ERR_BRANCH_TRACKING_DISABLED
    }

    /** The server answered with a status other than 200. */
    data class Http(val status: Int) : RequestFailure() {
        override val code: Int = status
    }

    /** The network layer failed with a negative Branch error code. */
    data class Transport(override val code: Int) : RequestFailure()

    /** The SDK failed internally while handling the request. */
    object Internal : RequestFailure() {
        override val code: Int = BranchError.ERR_OTHER
    }

    fun toBranchError(context: String): BranchError = BranchError(context, code)

    companion object {
        /** Maps a response status: a negative status is a transport code, anything else is HTTP. */
        fun fromStatus(status: Int): RequestFailure =
            if (status < 0) Transport(status) else Http(status)
    }
}
