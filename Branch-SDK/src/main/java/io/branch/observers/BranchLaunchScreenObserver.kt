package io.branch.referral

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

/**
 * Tells a launch call made by a screen Android rebuilt, after a configuration change or after it ended
 * the app's process, from a new tap: it remembers the links read in saved state, as Jetpack Navigation
 * does. Reads only an intent's data, never its extras.
 */
internal class BranchLaunchScreenObserver : Application.ActivityLifecycleCallbacks {

    private val readLinks: MutableSet<String> = Collections.synchronizedSet(HashSet())

    // A screen rebuilt after its link was read, and the intent it was rebuilt with, until its first call,
    // until it holds another intent, or until it pauses. Android pauses a screen before onNewIntent, so a
    // call from onResume is still the rebuilt screen's own.
    private var rebuilt: WeakReference<Activity>? = null
    private var rebuiltIntent: Intent? = null

    // The intents of rebuilt screens whose first call was taken, by identity: Android's copy of the intent
    // has no BranchLinkUsed, so the screen's later calls would read its link again.
    private val takenIntents: MutableSet<Intent> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /** True for the intent of a rebuilt screen whose first call was taken: a later call on it reads no new link. */
    fun isTakenRebuildIntent(intent: Intent?): Boolean = intent != null && takenIntents.contains(intent)

    /** Records the link a launch call read, as passed and as the screen's intent now holds it. */
    fun linkRead(uri: Uri?, activity: Activity?) {
        uri?.let { readLinks.add(it.toString()) }
        activity?.intent?.data?.let { readLinks.add(it.toString()) }
    }

    /** True once, for the first call with the link of a screen Android rebuilt after reading it. */
    @Synchronized
    fun takeRebuildCall(uri: Uri?): Boolean {
        val screen = rebuilt?.get() ?: return false
        // A screen given a new intent, as by setIntent in onNewIntent, was handed a new tap.
        if (screen.intent !== rebuiltIntent) {
            clearRebuilt()
            return false
        }
        if (uri == null || rebuiltIntent?.data != uri) return false
        rebuiltIntent?.let { takenIntents.add(it) }
        clearRebuilt()
        return true
    }

    private fun clearRebuilt() {
        rebuilt = null
        rebuiltIntent = null
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {
        val link = activity.intent?.data ?: return
        if (readLinks.contains(link.toString())) outState.putBoolean(KEY_LINK_USED, true)
    }

    @Synchronized
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        clearRebuilt()
        try {
            if (savedInstanceState?.getBoolean(KEY_LINK_USED, false) != true) return
        } catch (e: Exception) {
            BranchLogger.w("BranchLaunchScreenObserver could not read the saved state: $e")
            return
        }
        activity.intent?.data?.let { readLinks.add(it.toString()) }
        rebuilt = WeakReference(activity)
        rebuiltIntent = activity.intent
    }

    @Synchronized
    override fun onActivityPaused(activity: Activity) {
        if (rebuilt?.get() === activity) clearRebuilt()
    }

    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivityDestroyed(activity: Activity) {}

    companion object {
        const val KEY_LINK_USED = "io.branch.sdk.link_used"
    }
}
