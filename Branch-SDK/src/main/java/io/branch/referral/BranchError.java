package io.branch.referral;

/**
 * Returns a general error if the server back-end is down.
 */
public class BranchError {
    
    final String errorMessage_;
    final int errorCode_;
    private final boolean isRetryable_;

    /* Error processing request since session not initialised yet. */
    public static final int ERR_NO_SESSION = -101;
    /* Error processing request since app doesn't have internet permission. */
    public static final int ERR_NO_INTERNET_PERMISSION = -102;
    /* Error processing request since Branch is not initialised. */
    public static final int ERR_BRANCH_INIT_FAILED = -104;
    /* Error processing request since alias is already used. */
    public static final int ERR_BRANCH_DUPLICATE_URL = -105;
    /* Error with API level below 14. */
    public static final int ERR_API_LVL_14_NEEDED = -108;
    /* Error Branch is not instantiated. */
    public static final int ERR_BRANCH_NOT_INSTANTIATED = -109;
    /* Error while creating share options. */
    public static final int ERR_BRANCH_NO_SHARE_OPTION = -110;
    /* Request Branch server timed out. */
    public static final int ERR_BRANCH_REQ_TIMED_OUT = -111;
    /* Request failed to hit branch servers */
    public static final int ERR_BRANCH_UNABLE_TO_REACH_SERVERS = -112;
    /* Request failed due to poor connectivity */
    public static final int ERR_BRANCH_NO_CONNECTIVITY = -113;
    /* Branch key is not specified or invalid */
    public static final int ERR_BRANCH_KEY_INVALID = -114;
    /* Request failed due to resource conflict */
    public static final int ERR_BRANCH_RESOURCE_CONFLICT = -115;
    /* Branch request is invalid */
    public static final int ERR_BRANCH_INVALID_REQUEST = -116;
    /* Tracking is disabled. Requested operations will not work when tracking is disabled */
    public static final int ERR_BRANCH_TRACKING_DISABLED = -117;
    /* Branch session is already initialized */
    public static final int ERR_BRANCH_ALREADY_INITIALIZED = -118;
    /* Reinitializing session without the flag, IntentKey.ForceNewBranchSession */
    public static final int ERR_IMPROPER_REINITIALIZATION = -119;
    /* Request task timed out before completing*/
    public static final int ERR_BRANCH_TASK_TIMEOUT = -120;
    /* Error when network request is made on main thread */
    public static final int ERR_NETWORK_ON_MAIN = -121;
    /* General error reporting */
    public static final int ERR_OTHER = -122;
    /* Request was blocked, possibly by an ad blocker or DNS filter */
    public static final int ERR_BRANCH_DNS_BLOCKED = -123;
    /* Request was blocked, possibly by a VPN-based ad blocker */
    public static final int ERR_BRANCH_VPN_BLOCKED = -124;

    /**
     * <p>Returns the message explaining the error.</p>
     *
     * @return A {@link String} value that can be used in error logging or for dialog display
     * to the user.
     */
    public String getMessage() {
        return errorMessage_;
    }
    
    /**
     * <p>Returns an error code for this Branch Error. </p>
     *
     * @return An {@link Integer} specifying  the error code for this error. Value will be one of the error code defined in branch errors.
     */
    public int getErrorCode() {
        return errorCode_;
    }

    /**
     * <p>Returns whether the failed request can be retried.</p>
     *
     * @return {@code true} if the error is temporary and the request can be retried.
     */
    public boolean isRetryable() {
        return isRetryable_;
    }
    
    /**
     * <p>Overridden toString method for this object; returns the error message rather than the
     * object's address.</p>
     *
     * @return A {@link String} value representing the object's current state.
     */
    @Override
    public String toString() {
        return getMessage();
    }
    
    public BranchError(String failMsg, int statusCode) {
        errorCode_ = resolveErrorCode(statusCode);
        String context = endContext(failMsg);
        String tableText = getTableText(errorCode_).trim();
        errorMessage_ = context.isEmpty() ? tableText : context + " " + tableText;
        isRetryable_ = computeRetryable(errorCode_);
    }

    /*
     * <p> Trims the call-site context and ends it with a period, unless it is empty or already
     * ends with '.', '!', '?' or ':' </p>
     *
     * @param failMsg The call-site context, or null
     *
     * @return The trimmed context, or an empty string if there is none
     */
    private static String endContext(String failMsg) {
        String context = failMsg == null ? "" : failMsg.trim();
        if (context.isEmpty()) {
            return context;
        }
        char last = context.charAt(context.length() - 1);
        if (last == '.' || last == '!' || last == '?' || last == ':') {
            return context;
        }
        return context + ".";
    }

    /*
     * <p> Resolves the error code for the given status code </p>
     *
     * @param statusCode Http error code or Branch error codes
     *
     * @return The given code if it is a Branch error code or an Http error status, otherwise {@link #ERR_OTHER}
     */
    private static int resolveErrorCode(int statusCode) {
        switch (statusCode) {
            case ERR_NO_SESSION:
            case ERR_NO_INTERNET_PERMISSION:
            case ERR_BRANCH_INIT_FAILED:
            case ERR_BRANCH_DUPLICATE_URL:
            case ERR_API_LVL_14_NEEDED:
            case ERR_BRANCH_NOT_INSTANTIATED:
            case ERR_BRANCH_NO_SHARE_OPTION:
            case ERR_BRANCH_REQ_TIMED_OUT:
            case ERR_BRANCH_UNABLE_TO_REACH_SERVERS:
            case ERR_BRANCH_NO_CONNECTIVITY:
            case ERR_BRANCH_KEY_INVALID:
            case ERR_BRANCH_RESOURCE_CONFLICT:
            case ERR_BRANCH_INVALID_REQUEST:
            case ERR_BRANCH_TRACKING_DISABLED:
            case ERR_BRANCH_ALREADY_INITIALIZED:
            case ERR_IMPROPER_REINITIALIZATION:
            case ERR_BRANCH_TASK_TIMEOUT:
            case ERR_NETWORK_ON_MAIN:
            case ERR_OTHER:
            case ERR_BRANCH_DNS_BLOCKED:
            case ERR_BRANCH_VPN_BLOCKED:
                return statusCode;
            default:
                return statusCode >= 400 ? statusCode : ERR_OTHER;
        }
    }

    /*
     * <p> Provides the error message for the given error code </p>
     *
     * @param errorCode A code returned by {@link #resolveErrorCode(int)}
     *
     * @return A {@link String} with the error message for the given code
     */
    private static String getTableText(int errorCode) {
        String errMsg;
        if (errorCode == ERR_BRANCH_NO_CONNECTIVITY) {
            errMsg = "The device could not connect to the Branch servers.";
        } else if (errorCode == ERR_BRANCH_KEY_INVALID) {
            errMsg = "The Branch key is missing or invalid.";
        } else if (errorCode == ERR_BRANCH_INIT_FAILED) {
            errMsg = " Did you forget to call init? Make sure you init the session before making Branch calls.";
        } else if (errorCode == ERR_NO_SESSION) {
            errMsg = "The Branch user session has not been initialized.";
        } else if (errorCode == ERR_NO_INTERNET_PERMISSION) {
            errMsg = "The app does not have the android.permission.INTERNET permission.";
        } else if (errorCode == ERR_BRANCH_DUPLICATE_URL) {
            errMsg = "A resource with this identifier already exists.";
        } else if (errorCode == ERR_API_LVL_14_NEEDED) {
            errMsg = "Branch class can be used only" +
                    " with API level 14 or above. Please make sure your minimum API level supported is 14." +
                    " If you wish to use API level below 14 consider calling getInstance(Context) instead.";
        } else if (errorCode == ERR_BRANCH_NOT_INSTANTIATED) {
            errMsg = "Branch has not been initialized.";
        } else if (errorCode == ERR_BRANCH_NO_SHARE_OPTION) {
            errMsg = "No app on the device can share the link.";
        } else if (errorCode == ERR_BRANCH_REQ_TIMED_OUT) {
            errMsg = "The request to the Branch servers timed out.";
        } else if (errorCode == ERR_BRANCH_TRACKING_DISABLED) {
            errMsg = "The request was dropped because the attribution level is NONE." +
                    " Set the attribution level to a value other than NONE.";
        } else if (errorCode == ERR_BRANCH_ALREADY_INITIALIZED) {
            errMsg = " Session initialization already happened. To force a new session, " +
                    "set intent extra, \"branch_force_new_session\", to true.";
        } else if (errorCode >= 500 || errorCode == ERR_BRANCH_UNABLE_TO_REACH_SERVERS) {
            errMsg = "Trouble reaching the Branch servers, please try again shortly.";
        } else if (errorCode == 409 || errorCode == ERR_BRANCH_RESOURCE_CONFLICT) {
            errMsg = "A resource with this identifier already exists.";
        } else if (errorCode == 408) {
            errMsg = "The Branch servers timed out waiting for the request.";
        } else if (errorCode == 429) {
            errMsg = "The Branch servers are limiting requests, please try again shortly.";
        } else if (errorCode >= 400 || errorCode == ERR_BRANCH_INVALID_REQUEST) {
            errMsg = "The network request was invalid.";
        } else if (errorCode == ERR_IMPROPER_REINITIALIZATION) {
            errMsg = "Intra-app linking (i.e. session reinitialization) requires an intent flag, \"branch_force_new_session\".";
        } else if (errorCode == ERR_BRANCH_TASK_TIMEOUT) {
            errMsg = "The request did not finish before the task timeout.";
        } else if (errorCode == ERR_NETWORK_ON_MAIN) {
            errMsg = "A network request was made on the main thread.";
        } else if (errorCode == ERR_BRANCH_DNS_BLOCKED) {
            errMsg = "The request was blocked, possibly by an ad blocker or DNS filter.";
        } else if (errorCode == ERR_BRANCH_VPN_BLOCKED) {
            errMsg = "The request was blocked, possibly by a VPN-based ad blocker.";
        } else {
            errMsg = "Branch encountered an error.";
        }
        return errMsg;
    }

    private static boolean computeRetryable(int errorCode) {
        return errorCode >= 500
                || errorCode == 408
                || errorCode == 429
                || errorCode == ERR_BRANCH_REQ_TIMED_OUT
                || errorCode == ERR_BRANCH_UNABLE_TO_REACH_SERVERS
                || errorCode == ERR_BRANCH_NO_CONNECTIVITY
                || errorCode == ERR_BRANCH_TASK_TIMEOUT;
    }
}
