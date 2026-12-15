package io.branch.referral

import android.content.Context
import org.json.JSONException
import org.json.JSONObject

internal class RequestDeepLink(
    context: Context,
    callback: Branch.BranchReferralInitListener?,
    isAutoInitialization: Boolean
) : ServerRequestInitSession(context, Defines.RequestPath.Deeplink, isAutoInitialization) {

    // Set once sendOpenAfterDeepLink has this request's response; containsDeepLink() then skips it.
    @JvmField @Volatile var responseHandled = false

    // Set under Branch's heldOpenLock_ by a background: its open is sent when it responds, without sendOpen.
    @JvmField @Volatile var sendOpenWhenAnswered = false

    // The process backgrounds counted when requestDeepLinkData was called (Branch.visit_), set under Branch's
    // heldOpenLock_. Its open folds only into a held open of the same visit.
    @JvmField @Volatile var visit = 0

    // The launch link when requestDeepLinkData was called. Sent instead of the saved one, which a later
    // call or consent off can change before this request is sent.
    @Volatile private var launchLink: JSONObject? = null

    // The launch link fields it sent, set when it is prepared to send.
    @Volatile private var sentLaunchLink: JSONObject? = null

    fun keepLaunchLink() {
        launchLink = savedLaunchLink(prefHelper_)
    }

    // Set for a call that read no new link while an earlier call's request still sends the saved one. Its
    // /v3/deeplink and its open send no link, not even the install referrer's; its open sends no link_data, not
    // even the install's; and its response leaves sessionParams and linkClickID as the earlier call's response saved them.
    // While attribution is off its /v3/deeplink still sends the saved link: one without a link isn't sent then, and its
    // callback needs the link. Also set for a request that failed and handed its link to a later call's request, so
    // its open sends no link.
    @Volatile var sendsNoLink = false
        private set

    fun keepNoLaunchLink() {
        keepLaunchLink()
        sendsNoLink = true
    }

    /** Sends the launch link of an earlier call's request that was cancelled before it was sent, and left it to this one. */
    fun takeLaunchLink(cancelled: RequestDeepLink) = takeLaunchLink(cancelled.launchLink, cancelled.installReferrerClickId)

    /**
     * Sends link, the launch link of an earlier call's request that was cancelled or failed and left it to this one,
     * and keeps referrerClickId, the install referrer's click id that request kept.
     */
    fun takeLaunchLink(link: JSONObject?, referrerClickId: String?) {
        link?.let { launchLink = JSONObject(it.toString()) }
        if (installReferrerClickId == null) installReferrerClickId = referrerClickId
        sendsNoLink = false
    }

    // The click id the install referrer saved for this request.
    @Volatile private var installReferrerClickId: String? = null

    /** Keeps the install referrer's click id when it has none: a later call can clear the saved one before this is sent. */
    fun keepInstallReferrerClickId(clickId: String) {
        if (clickId.isBlank() || clickId == PrefHelper.NO_STRING_VALUE) return
        installReferrerClickId = clickId
        val link = launchLink ?: return
        if (link.has(Defines.Jsonkey.LinkIdentifier.key)) return
        launchLink = JSONObject(link.toString()).put(Defines.Jsonkey.LinkIdentifier.key, clickId)
    }

    override fun keptLaunchLink(): JSONObject? = launchLink

    override fun doFinalUpdateOnBackgroundThread() {
        super.doFinalUpdateOnBackgroundThread()
        if (!sendsNoLink || Branch.getInstance()?.trackingController?.isTrackingDisabled == true) {
            launchLink?.let { putLaunchLink(it) }
        } else {
            putLaunchLink(JSONObject(), keepReferrerLink = false)
        }
        // Before consent off strips the intent fields: its open may be sent after opt-in.
        sentLaunchLink = JSONObject().also { link ->
            for (key in LAUNCH_LINK_KEYS) {
                post.opt(key)?.let { link.put(key, it) }
            }
        }
    }

    /**
     * The launch link fields for its open, which may be sent after a later call changed the saved ones:
     * none if it sends no link, else the ones it sent, or the ones it kept if it was never sent.
     */
    fun launchLinkForOpen(): JSONObject? = if (sendsNoLink) JSONObject() else sentLaunchLink ?: launchLink

    init {
        callback_ = callback
        try {
            val deepLinkPost = JSONObject()

            val rdt = prefHelper_.randomizedDeviceToken
            if(rdt != PrefHelper.NO_STRING_VALUE) {
                deepLinkPost.put(
                    Defines.Jsonkey.RandomizedDeviceToken.key,
                    rdt
                )
            }

            val rbt = prefHelper_.randomizedBundleToken
            if(rbt != PrefHelper.NO_STRING_VALUE) {
                deepLinkPost.put(
                    Defines.Jsonkey.RandomizedBundleToken.key,
                    rbt
                )
            }
            setPost(deepLinkPost)
        } catch (ex: JSONException) {
            BranchLogger.w("Caught JSONException ${ex.message}")
            constructError_ = true
        }
    }

    override fun onRequestSucceeded(response: ServerResponse, branch: Branch) {
        super.onRequestSucceeded(response, branch)
        BranchLogger.v("RequestDeepLink Succeeded. Response: ${response.`object`.toString(2)}")

        try {
            val responseJson = response.`object`

            // A call that sent no link keeps the earlier call's link: the queue sent that call's request first.
            if (sendsNoLink) {
                BranchLogger.v("RequestDeepLink: sent no link, so it keeps the earlier call's sessionParams")
            } else {
                if (responseJson.has(Defines.Jsonkey.LinkClickID.key)) {
                    prefHelper_.linkClickID = responseJson.getString(Defines.Jsonkey.LinkClickID.key)
                } else {
                    prefHelper_.linkClickID = PrefHelper.NO_STRING_VALUE
                }

                if (responseJson.has(Defines.Jsonkey.Data.key)) {
                    val params = responseJson.getString(Defines.Jsonkey.Data.key)
                    prefHelper_.sessionParams = params
                    // An install from a link keeps that link's params as the first referring params.
                    if (isInstallLaunch() && prefHelper_.installParams == PrefHelper.NO_STRING_VALUE &&
                        JSONObject(params).optBoolean(Defines.Jsonkey.Clicked_Branch_Link.key)) {
                        prefHelper_.installParams = params
                    }
                } else {
                    prefHelper_.sessionParams = PrefHelper.NO_STRING_VALUE
                }
            }

            // While attribution is off no open clears it, so a process that dies before going to the
            // background would send it again on the next launch.
            if (branch.trackingController.isTrackingDisabled) {
                installReferrerClickId?.let {
                    if (prefHelper_.linkClickIdentifier == it) prefHelper_.linkClickIdentifier = PrefHelper.NO_STRING_VALUE
                }
            }

            // With setAutomaticOpenEvents(false), before the callback, so a sendOpen made in it finds the response.
            if (!branch.automaticOpenEvents_) {
                branch.sendOpenAfterDeepLink(this, response.`object`)
            }

            if (callback_ != null) {
                callback_!!.onInitFinished(branch.latestReferringParams, null)
            }

            prefHelper_.appVersion = prefHelper_.appVersion

        } catch (ex: Exception) {
            BranchLogger.w("Caught Exception processing RequestDeepLink response: ${ex.message}")
        }

        onInitSessionCompleted(response, branch)

        if (!responseHandled) {
            branch.sendOpenAfterDeepLink(this, response.`object`)
        }
    }

    override fun handleFailure(statusCode: Int, causeMsg: String) {
        val serverErrorMessage = "Request DeepLink failed with HTTP code: $statusCode. Server says: $causeMsg"
        BranchLogger.e(serverErrorMessage)

        val error = BranchError("Trouble initializing Branch. $this failed. $causeMsg", statusCode)
        onInitSessionFailed(error)

        if (!responseHandled) {
            // A later call that sends no link because of this one sends this one's link instead, and this one's
            // open sends none.
            if (!sendsNoLink) {
                val link = launchLinkForOpen()
                if (link != null && link.length() > 0 &&
                    Branch.getInstance().requestQueue_.handOnLaunchLink(this, link, installReferrerClickId)) {
                    sendsNoLink = true
                }
            }
            // A failed /v3/deeplink's open has no link_data.
            Branch.getInstance().sendOpenAfterDeepLink(this, null)
        }

        if (callback_ != null) {
            val obj = JSONObject()
            try {
                obj.put("error_message", "Trouble reaching server. Please try again in a few minutes")
            } catch (ex: Exception) {
                BranchLogger.w("Caught JSONException ${ex.message}")
            }
            callback_!!.onInitFinished(obj, error)
        }
    }

    override fun getRequestActionName(): String = "deeplink"

    override fun isGetRequest(): Boolean = false

    override fun clearCallbacks() {
        callback_ = null
    }

    override fun shouldRetryOnFail(): Boolean = false

    override fun handleErrors(context: Context): Boolean = !doesAppHasInternetPermission(context)
}