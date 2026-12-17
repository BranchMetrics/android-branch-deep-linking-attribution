package io.branch.referral;

import static io.branch.referral.BranchUtil.isTestModeEnabled;
import static io.branch.referral.Defines.Jsonkey.EXTERNAL_BROWSER;
import static io.branch.referral.Defines.Jsonkey.IN_APP_WEBVIEW;
import static io.branch.referral.util.DependencyUtilsKt.billingGooglePlayClass;
import static io.branch.referral.util.DependencyUtilsKt.classExists;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.core.app.ActivityCompat;

import com.android.billingclient.api.Purchase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.branch.indexing.BranchUniversalObject;
import io.branch.interfaces.IBranchLoggingCallbacks;
import io.branch.referral.network.BranchRemoteInterface;
import io.branch.referral.network.BranchRemoteInterfaceUrlConnection;
import io.branch.referral.util.DependencyUtilsKt;
import io.branch.referral.util.LinkProperties;


/**
 * <p>
 * The core object required when using Branch SDK. You should declare an object of this type at
 * the class-level of each Activity or Fragment that you wish to use Branch functionality within.
 * </p>
 * <p>
 * Normal instantiation of this object would look like this:
 * </p>
 * <!--
 * <pre style="background:#fff;padding:10px;border:2px solid silver;">
 * Branch.getInstance(this.getApplicationContext()) // from an Activity
 * Branch.getInstance(getActivity().getApplicationContext())    // from a Fragment
 * </pre>
 * -->
 */

public class Branch {

    private static final String BRANCH_LIBRARY_VERSION = "io.branch.sdk.android:library:" + Branch.getSdkVersionNumber();
    static final String GOOGLE_VERSION_TAG = "!SDK-VERSION-STRING!" + ":" + BRANCH_LIBRARY_VERSION;

    /**
     * Hard-coded {@link String} that denotes a {@link BranchLinkData}; applies to links that
     * are shared with others directly as a user action, via social media for instance.
     */
    public static final String FEATURE_TAG_SHARE = "share";

    /**
     * The redirect URL provided when the link is handled by a desktop client.
     */
    public static final String REDIRECT_DESKTOP_URL = "$desktop_url";

    /**
     * The redirect URL provided when the link is handled by an Android device.
     */
    public static final String REDIRECT_ANDROID_URL = "$android_url";

    /**
     * The redirect URL provided when the link is handled by an iOS device.
     */
    public static final String REDIRECT_IOS_URL = "$ios_url";

    /**
     * The redirect URL provided when the link is handled by a large form-factor iOS device such as
     * an iPad.
     */
    public static final String REDIRECT_IPAD_URL = "$ipad_url";

    /**
     * The redirect URL provided when the link is handled by an Amazon Fire device.
     */
    public static final String REDIRECT_FIRE_URL = "$fire_url";

    /**
     * The redirect URL provided when the link is handled by a Blackberry device.
     */
    public static final String REDIRECT_BLACKBERRY_URL = "$blackberry_url";

    /**
     * The redirect URL provided when the link is handled by a Windows Phone device.
     */
    public static final String REDIRECT_WINDOWS_PHONE_URL = "$windows_phone_url";

    /**
     * Open Graph: The title of your object as it should appear within the graph, e.g., "The Rock".
     *
     * @see <a href="http://ogp.me/#metadata">Open Graph - Basic Metadata</a>
     */
    public static final String OG_TITLE = "$og_title";

    /**
     * The description of the object to appear in social media feeds that use
     * Facebook's Open Graph specification.
     *
     * @see <a href="http://ogp.me/#metadata">Open Graph - Basic Metadata</a>
     */
    public static final String OG_DESC = "$og_description";

    /**
     * An image URL which should represent your object to appear in social media feeds that use
     * Facebook's Open Graph specification.
     *
     * @see <a href="http://ogp.me/#metadata">Open Graph - Basic Metadata</a>
     */
    public static final String OG_IMAGE_URL = "$og_image_url";

    /**
     * A URL to a video file that complements this object.
     *
     * @see <a href="http://ogp.me/#metadata">Open Graph - Basic Metadata</a>
     */
    public static final String OG_VIDEO = "$og_video";

    /**
     * The canonical URL of your object that will be used as its permanent ID in the graph.
     *
     * @see <a href="http://ogp.me/#metadata">Open Graph - Basic Metadata</a>
     */
    public static final String OG_URL = "$og_url";

    /**
     * Unique identifier for the app in use.
     */
    public static final String OG_APP_ID = "$og_app_id";

    /**
     * {@link String} value denoting the deep link path to override Branch's default one. By
     * default, Branch will use yourapp://open?link_click_id=12345. If you specify this key/value,
     * Branch will use yourapp://'$deeplink_path'?link_click_id=12345
     */
    public static final String DEEPLINK_PATH = "$deeplink_path";

    /**
     * {@link String} value indicating whether the link should always initiate a deep link action.
     * By default, unless overridden on the dashboard, Branch will only open the app if they are
     * 100% sure the app is installed. This setting will cause the link to always open the app.
     * Possible values are "true" or "false"
     */
    public static final String ALWAYS_DEEPLINK = "$always_deeplink";

    /**
     * An {@link Integer} value indicating the link type. In this case, the link can be used an
     * unlimited number of times.
     */
    public static final int LINK_TYPE_UNLIMITED_USE = 0;

    /**
     * An {@link Integer} value indicating the link type. In this case, the link can be used only
     * once. After initial use, subsequent attempts will not validate.
     */
    public static final int LINK_TYPE_ONE_TIME_USE = 1;

    /**
     * If true, instantiate a new webview instance ui thread to retrieve user agent string
     */
    static volatile boolean userAgentSync;

    /**
     * Package private user agent string cached to save on repeated queries
     */
    public static String _userAgentString = "";
    static boolean referringLinkAttributionForPreinstalledAppsEnabled = false;

    /* Json object containing key-value pairs for debugging deep linking */
    private JSONObject deeplinkDebugParams_;

    /**
     * <p>A {@link Branch} object that is instantiated on init and holds the singleton instance of
     * the class during application runtime.</p>
     */
    private static Branch branchReferral_;

    private BranchRemoteInterface branchRemoteInterface_;
    final PrefHelper prefHelper_;
    private final DeviceInfo deviceInfo_;
    private final BranchPluginSupport branchPluginSupport_;
    private final Context context_;

    private final BranchQRCodeCache branchQRCodeCache_;
    private final BranchConfigurationController branchConfigurationController_;

    public final BranchRequestQueueAdapter requestQueue_;

    final ConcurrentHashMap<BranchLinkData, String> linkCache_ = new ConcurrentHashMap<>();

    /* Modern link generator to replace deprecated AsyncTask pattern */
    private ModernLinkGenerator modernLinkGenerator_;

    /* Legacy link generator for fallback compatibility */
    private BranchLegacyLinkGenerator legacyLinkGenerator_;

    /* Set to true when {@link Activity} life cycle callbacks are registered. */
    private static boolean isActivityLifeCycleCallbackRegistered_ = false;
    private CustomTabsIntent customTabsIntentOverride;

    // Replace SESSION_STATE enum with SessionState
    private final Object sessionStateLock = new Object();

    /* Holds the current Session state. Default is set to UNINITIALISED. */
    BranchSessionState initState_ = BranchSessionState.Uninitialized.INSTANCE;

    // New StateFlow-based session state manager
    private final BranchSessionStateManager sessionStateManager = new BranchSessionStateManager();

    /* */
    static boolean deferInitForPluginRuntime = false;

    /* Flag to indicate if the `v1/close` is expected by the server at the end of this session. */
    public boolean closeRequestNeeded = false;

    /* Instance  of share link manager to share links automatically with third party applications. */

    
    /* The current activity instance for the application.*/
    WeakReference<Activity> currentActivityReference_;

    // Null when initialize got a context without an Application.
    @Nullable BranchLaunchScreenObserver launchScreenObserver_;
    
    /* Key for Auto Deep link param. The activities which need to automatically deep linked should define in this in the activity metadata. */
    private static final String AUTO_DEEP_LINK_KEY = "io.branch.sdk.auto_link_keys";
    
    /* Path for $deeplink_path or $android_deeplink_path to auto deep link. The activities which need to automatically deep linked should define in this in the activity metadata. */
    private static final String AUTO_DEEP_LINK_PATH = "io.branch.sdk.auto_link_path";
    
    /* Key for disabling auto deep link feature. Setting this to true in manifest will disable auto deep linking feature. */
    private static final String AUTO_DEEP_LINK_DISABLE = "io.branch.sdk.auto_link_disable";
    
    /*Key for defining a request code for an activity. should be added as a metadata for an activity. This is used as a request code for launching a an activity on auto deep link. */
    private static final String AUTO_DEEP_LINK_REQ_CODE = "io.branch.sdk.auto_link_request_code";
    
    /* Request code  used to launch and activity on auto deep linking unless DEF_AUTO_DEEP_LINK_REQ_CODE is not specified for teh activity in manifest.*/
    private static final int DEF_AUTO_DEEP_LINK_REQ_CODE = 1501;


    
    /* List of keys whose values are collected from the Intent Extra.*/
    private static final String[] EXTERNAL_INTENT_EXTRA_KEY_WHITE_LIST = new String[]{
            "extra_launch_uri",   // Key for embedded uri in FB ads triggered intents
            "branch_intent"       // A boolean that specifies if this intent is originated by Branch
    };

    public static String installDeveloperId = null;

    private final TrackingController trackingController;

    // Variables for reporting plugin type and version, plus helps us make data driven decisions.
    private static String pluginVersion = null;
    private static String pluginName = null;

    private BranchReferralInitListener deferredCallback;
    private Uri deferredUri;
    // Under heldOpenLock_: the opens not sent yet, oldest first, and the callback of each sendOpen
    // still waiting for a /v3/deeplink response because no kept open was there for it.
    private final Object heldOpenLock_ = new Object();
    private final ArrayDeque<KeptOpen> keptOpens_ = new ArrayDeque<>();
    private final List<BranchReferralInitListener> openWaiters_ = new ArrayList<>();
    // Under heldOpenLock_: the process backgrounds so far. A call's visit is this count when it was made.
    private int visit_;
    // Set when a background could not clear the saved launch link because a launch request was still in the queue.
    volatile boolean launchLinkClearOwed_;
    // Set by BranchConfiguration.setAutomaticOpenEvents.
    volatile boolean automaticOpenEvents_ = true;
    private volatile boolean sendOpenWarningLogged_;

    private int networkCount_ = 0;
    private ServerResponse serverResponse_;

    /**
     * Enum to track the state of the session
     */
    public enum SESSION_STATE {
        UNINITIALISED,
        INITIALISING,
        INITIALISED
    }

    static volatile IBranchRequestTracingCallback _iBranchRequestTracingCallback;

    /**
     * <p>The main constructor of the Branch class is private because the class uses the Singleton
     * pattern.</p>
     * <p>Use {@link #getInstance()} method when instantiating.</p>
     *
     * @param context A {@link Context} from which this call was made.
     */
    private Branch(@NonNull Context context) {
        context_ = context;
        prefHelper_ = PrefHelper.getInstance(context);
        trackingController = new TrackingController(context);
        branchRemoteInterface_ = new BranchRemoteInterfaceUrlConnection(this);
        deviceInfo_ = new DeviceInfo(context);
        branchPluginSupport_ = new BranchPluginSupport(context);
        branchQRCodeCache_ = new BranchQRCodeCache(context);
        branchConfigurationController_ = new BranchConfigurationController();
        requestQueue_ = BranchRequestQueueAdapter.getInstance(context);
        BranchLogger.v("Branch constructor - initializing request queue");
        requestQueue_.initialize();
        BranchLogger.v("Branch constructor - request queue initialized");

        // Initialize modern link generator with default parameters
        modernLinkGenerator_ = new ModernLinkGenerator(
            context,
            branchRemoteInterface_,
            prefHelper_
        );
        BranchLogger.v("Branch constructor - modern link generator initialized");

        // Initialize legacy link generator for fallback compatibility
        legacyLinkGenerator_ = new BranchLegacyLinkGenerator(prefHelper_, branchRemoteInterface_);
        BranchLogger.v("Branch constructor - legacy link generator initialized");
    }

    /**
     * <p>Singleton method to return the pre-initialised object of the type {@link Branch}.
     * Make sure your app has called {@link #initialize(Context, BranchConfiguration)}
     * before calling this method.</p>
     *
     * @return An initialised singleton {@link Branch} object
     */
    synchronized public static Branch getInstance() {
        if (branchReferral_ == null) {
            BranchLogger.v("Branch instance is not created yet. Make sure you call Branch.initialize(context, config).");
        }
        return branchReferral_;
    }

    private static void applyBranchKey(@NonNull Context context, @NonNull Branch branch, String branchKey) {
        if (TextUtils.isEmpty(branchKey)) {
            BranchLogger.w("Warning: Please pass your Branch key to BranchConfiguration.Builder!");
            branch.prefHelper_.setBranchKey(PrefHelper.NO_STRING_VALUE);
        } else {
            branch.prefHelper_.setBranchKey(branchKey);
            branch.prefHelper_.setBranchKeySource("init_function");
        }
    }

    public Context getApplicationContext() {
        return context_;
    }

    /**
     * Single canonical initialization entry point. Call once in {@code Application.onCreate};
     * use {@link #getInstance()} afterwards to access the singleton.
     */
    synchronized public static void initialize(@NonNull Context context, @NonNull BranchConfiguration config) {
        if (branchReferral_ != null) {
            BranchLogger.logAlways("Warning, attempted to reinitialize Branch SDK singleton!");
            return;
        }
        if (config.getBranchKey() == null) {
            throw new IllegalArgumentException(BranchConfiguration.MISSING_BRANCH_KEY);
        }

        // Before anything else, so construction and branch-key warnings are visible.
        config.applyLogging();

        branchReferral_ = new Branch(context.getApplicationContext());
        applyBranchKey(context, branchReferral_, config.getBranchKey());

        config.applyTo(branchReferral_);

        BranchConfigurationManager.loadConfiguration(context, branchReferral_);

        // The last process may have died without a background.
        branchReferral_.prefHelper_.setSessionParams(PrefHelper.NO_STRING_VALUE);
        try {
            BranchProcessLifecycleObserver.register(branchReferral_);
        } catch (Exception | LinkageError e) {
            BranchLogger.w("Could not register the process lifecycle observer: " + e);
        }
        if (context.getApplicationContext() instanceof Application) {
            branchReferral_.launchScreenObserver_ = new BranchLaunchScreenObserver();
            ((Application) context.getApplicationContext())
                    .registerActivityLifecycleCallbacks(branchReferral_.launchScreenObserver_);
        }

        logInitializeComplete(branchReferral_, config);
    }

    /** Discriminator for the single-line JSON emitted at the end of {@link #initialize}. */
    static final String EVENT_INITIALIZE_COMPLETE = "branch_initialize_complete";

    /**
     * Logs the values actually in force once initialization has finished, as a single-line JSON
     * object with a fixed field order. Anything here that disagrees with the
     * {@code branch_configuration_applied} line above it was overridden after the configuration was
     * applied.
     */
    private static void logInitializeComplete(@NonNull Branch branch, @NonNull BranchConfiguration config) {
        if (!BranchLogger.isLoggable(BranchLogger.BranchLogLevel.DEBUG)) {
            return;
        }
        PrefHelper prefHelper = branch.getPrefHelper();
        Defines.BranchAttributionLevel attributionLevel = prefHelper.getConsumerProtectionAttributionLevel();

        StringBuilder json = new StringBuilder("{");
        appendJsonField(json, "event", EVENT_INITIALIZE_COMPLETE);
        appendJsonField(json, "sdkVersion", BRANCH_LIBRARY_VERSION);
        appendJsonField(json, "apiUrl", prefHelper.getAPIBaseUrl(true));
        appendJsonField(json, "logLevel", BranchLogger.getLoggingLevel().name());
        appendJsonField(json, "attributionLevel", attributionLevel == null ? null : attributionLevel.name());
        appendJsonField(json, "testMode", BranchUtil.isTestModeEnabled());
        appendJsonField(json, "facebookAppId", PrefHelper.fbAppId_);
        appendJsonField(json, "networkTimeout", prefHelper.getTimeout());
        appendJsonField(json, "networkConnectTimeout", prefHelper.getConnectTimeout());
        appendJsonField(json, "retryCount", prefHelper.getRetryCount());
        appendJsonField(json, "retryInterval", prefHelper.getRetryInterval());
        json.append('}');

        BranchLogger.d(json.toString());
    }

    /** Appends {@code "key":value} with JSON escaping, inserting a separator when needed. */
    private static void appendJsonField(StringBuilder json, String key, Object value) {
        if (json.length() > 1) {
            json.append(',');
        }
        json.append(JSONObject.quote(key)).append(':');
        if (value == null) {
            json.append("null");
        } else if (value instanceof Boolean || value instanceof Number) {
            json.append(value);
        } else {
            json.append(JSONObject.quote(value.toString()));
        }
    }

    /**
     * Applies the settings set on {@code config}. Settings it doesn't set keep their current values.
     * Whitelisted schemes and URI hosts to skip are added to the ones already set. The API URL,
     * CDN URL and EU endpoint apply to every request sent after this call, including requests
     * already queued. The Branch key, test mode, remote interface, install attribution settings and
     * automatic open events only apply at {@link #initialize}.
     *
     * @param config The settings to change, built with {@link BranchConfiguration.Builder#Builder()}.
     */
    public void updateConfiguration(@NonNull BranchConfiguration config) {
        config.applyLoggingUpdate();
        BranchLogger.d("updateConfiguration: " + config);
        List<String> ignored = config.initializeOnlySettings();
        if (!ignored.isEmpty()) {
            BranchLogger.logAlways("Warning, updateConfiguration ignored settings that only apply at initialize: " + ignored);
        }
        config.applyUpdate(this);
    }


    /**
     * Swaps the HTTP layer. Configured pre-init via
     * {@link BranchConfiguration.Builder#setRemoteInterface}; package-private so tests can
     * substitute a mock.
     */
    void setBranchRemoteInterface(BranchRemoteInterface remoteInterface) {
        if (remoteInterface == null) {
            branchRemoteInterface_ = new BranchRemoteInterfaceUrlConnection(this);
        } else {
            branchRemoteInterface_ = remoteInterface;
        }

        // Generators capture the interface at construction; rebuild or link creation keeps
        // posting through the replaced one.
        if (modernLinkGenerator_ != null) {
            modernLinkGenerator_.shutdown();
        }
        modernLinkGenerator_ = new ModernLinkGenerator(context_, branchRemoteInterface_, prefHelper_);
        legacyLinkGenerator_ = new BranchLegacyLinkGenerator(prefHelper_, branchRemoteInterface_);

        // Cached links aren't keyed by interface; clear so old-interface entries don't leak through.
        linkCache_.clear();
    }

    public BranchRemoteInterface getBranchRemoteInterface() {
        return branchRemoteInterface_;
    }
    
    /**
     * @deprecated Use {@link BranchConfiguration.Builder#setAttributionLevel} with
     * {@link Defines.BranchAttributionLevel#NONE} instead.
     */
    @Deprecated
    public void disableTracking(boolean disableTracking, @Nullable TrackingStateCallback callback) {
        trackingController.disableTracking(context_, disableTracking, callback);
    }

    /**
     * @deprecated Use {@link BranchConfiguration.Builder#setAttributionLevel} with
     * {@link Defines.BranchAttributionLevel#NONE} instead.
     */
    @Deprecated
    public void disableTracking(boolean disableTracking) {
        disableTracking(disableTracking, null);
    }

    public interface TrackingStateCallback {
        void onTrackingStateChanged(boolean trackingDisabled, @Nullable JSONObject referringParams, @Nullable BranchError error);
    }
    
    /**
     * Checks if tracking is disabled. See {@link #disableTracking(boolean)}
     *
     * @return {@code true} if tracking is disabled
     */
    public boolean isTrackingDisabled() {
        return trackingController.isTrackingDisabled();
    }



    // Package Private
    // For Unit Testing, we need to reset the Branch state
    static void shutDown() {
        // Shutdown modern link generator before other components
        if (branchReferral_ != null && branchReferral_.modernLinkGenerator_ != null) {
            branchReferral_.modernLinkGenerator_.shutdown();
        }

        // Legacy link generator doesn't need explicit shutdown (no coroutines)

        try {
            if (isTestModeEnabled()) {
                BranchProcessLifecycleObserver.shutDownForTesting();
            } else {
                BranchProcessLifecycleObserver.unregister();
            }
        } catch (Exception | LinkageError e) {
            BranchLogger.w("Could not unregister the process lifecycle observer: " + e);
        }
        if (branchReferral_ != null && branchReferral_.launchScreenObserver_ != null
                && branchReferral_.context_ instanceof Application) {
            ((Application) branchReferral_.context_)
                    .unregisterActivityLifecycleCallbacks(branchReferral_.launchScreenObserver_);
        }

        BranchRequestQueueAdapter.shutDown();
        BranchRequestQueue.shutDown();
        PrefHelper.shutDown();
        BranchUtil.shutDown();

        // DeepLinkRoutingValidator.shutDown();
        // GooglePlayStoreAttribution.shutDown();

        // IntegrationValidator.shutDown();
        // ShareLinkManager.shutDown();
        UniversalResourceAnalyser.shutDown();

        // Release these contexts immediately.

        // Reset all of the statics.
        branchReferral_ = null;
        _iBranchRequestTracingCallback = null;
    }




    // ===== NEW STATEFLOW-BASED SESSION STATE API =====

    /**
     * Add a listener to observe session state changes using the new StateFlow-based system.
     * This provides deterministic state observation for SDK clients.
     *
     * @param listener The listener to add
     */
    public void addSessionStateObserver(@NonNull BranchSessionStateListener listener) {
        sessionStateManager.addListener(listener, true);
    }

    /**
     * Add a simple listener to observe session state changes.
     *
     * @param listener The simple listener to add
     */
    public void addSessionStateObserver(@NonNull SimpleBranchSessionStateListener listener) {
        sessionStateManager.addListener(listener, true);
    }

    /**
     * Remove a session state observer.
     *
     * @param listener The listener to remove
     */
    public void removeSessionStateObserver(@NonNull BranchSessionStateListener listener) {
        sessionStateManager.removeListener(listener);
    }

    /**
     * Get the current session state using the new StateFlow-based system.
     *
     * @return The current session state
     */
    @NonNull
    public BranchSessionState getCurrentSessionState() {
        try {
            return sessionStateManager.getCurrentState();
        } catch (Exception e) {
            BranchLogger.e("Error getting current session state: " + e.getMessage());
            // Fallback to legacy state mapping
            BranchSessionState currentState = getInitState();
            if (currentState instanceof BranchSessionState.Initialized) {
                return BranchSessionState.Initialized.INSTANCE;
            } else if (currentState instanceof BranchSessionState.Initializing) {
                return BranchSessionState.Initializing.INSTANCE;
            } else {
                return BranchSessionState.Uninitialized.INSTANCE;
            }
        }
    }

    /**
     * Check if the SDK can currently perform operations.
     *
     * @return true if operations can be performed, false otherwise
     */
    public boolean canPerformOperations() {
        try {
            return sessionStateManager.canPerformOperations();
        } catch (Exception e) {
            BranchLogger.e("Error checking canPerformOperations: " + e.getMessage());
            // Fallback to legacy state check
            return getInitState() instanceof BranchSessionState.Initialized;
        }
    }

    /**
     * Check if there's an active session.
     *
     * @return true if there's an active session, false otherwise
     */
    public boolean hasActiveSession() {
        try {
            return sessionStateManager.hasActiveSession();
        } catch (Exception e) {
            BranchLogger.e("Error checking hasActiveSession: " + e.getMessage());
            // Fallback to legacy state check
            return getInitState() instanceof BranchSessionState.Initialized;
        }
    }

    /**
     * Get the StateFlow for observing session state changes in Kotlin code.
     *
     * @return StateFlow of BranchSessionState
     */
    @NonNull
    public kotlinx.coroutines.flow.StateFlow<BranchSessionState> getSessionStateFlow() {
        return sessionStateManager.getSessionState();
    }
    
    /**
     * <p>Attaches additional metadata to every outgoing request. This is a runtime setting —
     * it may be changed at any point after initialization.</p>
     *
     * @param key   A {@link String} key for the metadata entry.
     * @param value A {@link String} value for the metadata entry.
     */
    public void setRequestMetadata(@NonNull String key, @NonNull String value) {
        prefHelper_.setRequestMetadata(key, value);
    }

    /*
     * <p>Closes the current session. Should be called by on getting the last actvity onStop() event.
     * </p>
     */
    void closeSessionInternal() {
        clearPartnerParameters();
        executeClose();
        prefHelper_.setSessionParams(PrefHelper.NO_STRING_VALUE);
        prefHelper_.setExternalIntentUri(null);
        trackingController.updateTrackingState(context_); // Update the tracking state for next cold start
    }
    
    /**
     * Clears all pending requests in the queue
     */
    void clearPendingRequests() {
        requestQueue_.clear(BranchError.ERR_BRANCH_TRACKING_DISABLED, "Tracking is disabled");
    }
    
    /**
     * <p>Perform the state-safe actions required to terminate any open session, and report the
     * closed application event to the Branch API.</p>
     */
    private void executeClose() {
        BranchLogger.v("executeClose called - resetting session state");

        // Reset legacy session state first to ensure consistency
        setInitState(BranchSessionState.Uninitialized.INSTANCE);

        // Reset session state via StateFlow system
        sessionStateManager.reset();

        BranchLogger.v("executeClose completed - session state reset to Uninitialized");
    }

    public static void registerPlugin(String name, String version) {
        pluginName = name;
        pluginVersion = version;
    }

    public static String getPluginVersion() {
        return pluginVersion;
    }

    static String getPluginName() {
        return pluginName;
    }

    void unlockSDKInitWaitLock() {
        BranchLogger.v("unlockSDKInitWaitLock called");
        if (requestQueue_ == null) {
            BranchLogger.v("requestQueue_ is null, cannot unlock");
            return;
        }
        BranchLogger.v("Clearing init data and unlocking SDK_INIT_WAIT_LOCK");
        requestQueue_.postInitClear();
        requestQueue_.unlockProcessWait(ServerRequest.PROCESS_WAIT_LOCK.SDK_INIT_WAIT_LOCK);
    }
    
    private boolean isIntentParamsAlreadyConsumed(Activity activity) {
        // Or the intent of a screen Android rebuilt, whose first call took it as read.
        boolean result = activity != null && activity.getIntent() != null &&
                (activity.getIntent().getBooleanExtra(Defines.IntentKeys.BranchLinkUsed.getKey(), false)
                        || (launchScreenObserver_ != null && launchScreenObserver_.isTakenRebuildIntent(activity.getIntent())));
        BranchLogger.v("isIntentParamsAlreadyConsumed " + result);
        return result;
    }
    
    private boolean isActivityLaunchedFromHistory(Activity activity) {
        return activity != null && activity.getIntent() != null &&
                (activity.getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0;
    }

    /**
     * Package Private.
     * @return the link which opened this application session if opened by a link click.
     */
    String getSessionReferredLink() {
        String link = prefHelper_.getExternalIntentUri();
        return (link.equals(PrefHelper.NO_STRING_VALUE) ? null : link);
    }

    
    /**
     * Check and update the URL / URI Skip list in case an update is available.
     */
    void updateSkipURLFormats() {
        UniversalResourceAnalyser.getInstance(context_).checkAndUpdateSkipURLFormats(context_);
    }
    
    /**
     * <p>Identifies the current user to the Branch API by supplying a unique identifier as a
     * {@link String} value. No callback.</p>
     *
     * @param userId A {@link String} value containing the unique identifier of the user.
     */
    public void setUserAlias(@NonNull String userId) {
        setUserAlias(userId, null);
    }
    
    /**
     * <p>Sets a user alias to the Branch API by supplying a unique identifier as a
     * {@link String} value, with a callback specified to perform a defined action upon successful
     * response to request.</p>
     *
     * @param userId   A {@link String} value containing the unique identifier of the user.
     * @param callback A {@link BranchReferralInitListener} callback instance that will return
     *                 the data associated with the user id being assigned, if available.
     */

    public void setUserAlias(@NonNull String userId, @Nullable BranchReferralInitListener callback) {
        this.requestQueue_.handleNewRequest(new QueueOperationSetUserAlias(context_, Defines.RequestPath.SetUserAlias, userId, callback));
    }



    /**
     * Indicates whether or not this user has a custom alias specified for them. Note that this is independent of installs.
     * If you call setUserAlias, this device will have that alias associated with this user until logout is called.
     * This includes persisting through uninstalls, as we track device id.
     *
     * @return A {@link Boolean} value that will return <i>true</i> only if user already has an alias.
     */
    public boolean isUserIdentified() {
        return !prefHelper_.getUserAlias().equals(PrefHelper.NO_STRING_VALUE);
    }

    /**
     * <p>This method should be called if you know that a different person is about to use the app. For example,
     * if you allow users to log out and let their friend use the app, you should call this to notify Branch
     * to create a new user for this device. This will clear the first and latest params, as a new session is created.</p>
     */
    public void logout() {
        logout(null);
    }

    /**
     * <p>This method should be called if you know that a different person is about to use the app. For example,
     * if you allow users to log out and let their friend use the app, you should call this to notify Branch
     * to create a new user for this device. This will clear the first and latest params, as a new session is created.</p>
     *
     * @param callback An instance of {@link io.branch.referral.Branch.LogoutStatusListener} to callback with the logout operation status.
     */
    public void logout(LogoutStatusListener callback) {
        QueueOperationLogout queueOperationLogout = new QueueOperationLogout(context_, Defines.RequestPath.Logout, callback);
        requestQueue_.handleNewRequest(queueOperationLogout);
    }

    private static final int LATCH_WAIT_UNTIL = 2500; // ms; the *Sync getters give up waiting after this.

    /* package */ volatile CountDownLatch getFirstReferringParamsLatch = null;
    /* package */ volatile CountDownLatch getLatestReferringParamsLatch = null;

    /**
     * <p>Returns the parameters associated with the link that referred the user. This is only set once,
     * the first time the user is referred by a link. Think of this as the user referral parameters.
     * It is also only set if isReferrable is equal to true, which by default is only true
     * on a fresh install (not upgrade or reinstall). This will change on setUserAlias (if the
     * user already exists from a previous device) and logout.</p>
     *
     * @return A {@link JSONObject} containing the install-time parameters as configured
     * locally.
     */
    public JSONObject getFirstReferringParams() {
        String storedParam = prefHelper_.getInstallParams();
        JSONObject firstReferringParams = convertParamsStringToDictionary(storedParam);
        firstReferringParams = appendDebugParams(firstReferringParams);
        return firstReferringParams;
    }

    /**
     * <p>This function must be called from a non-UI thread! If Branch has no install link data
     * yet, it blocks until the data is available, or until {@link #LATCH_WAIT_UNTIL} milliseconds
     * elapse. Returns the same install-time referring parameters as {@link #getFirstReferringParams()}.</p>
     *
     * @return A {@link JSONObject} containing the install-time parameters as configured locally.
     */
    public JSONObject getFirstReferringParamsSync() {
        getFirstReferringParamsLatch = new CountDownLatch(1);
        if (prefHelper_.getInstallParams().equals(PrefHelper.NO_STRING_VALUE)) {
            try {
                getFirstReferringParamsLatch.await(LATCH_WAIT_UNTIL, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
            }
        }
        JSONObject firstReferringParams = getFirstReferringParams();
        getFirstReferringParamsLatch = null;
        return firstReferringParams;
    }


    
    /**
     * <p>This function must be called from a non-UI thread! If Branch has no install link data,
     * and this func is called, it will return data upon initializing, or until LATCH_WAIT_UNTIL.
     * Returns the parameters associated with the link that referred the user. This is only set once,
     * the first time the user is referred by a link. Think of this as the user referral parameters.
     * It is also only set if isReferrable is equal to true, which by default is only true
     * on a fresh install (not upgrade or reinstall). This will change on setUserAlias (if the
     * user already exists from a previous device) and logout.</p>
     *
     * @return A {@link JSONObject} containing the install-time parameters as configured
     * locally.
     */

    
    /**
     * Returns the parameters of the link that opened the app, as saved by the latest
     * {@link #requestDeepLinkData} call. They are cleared when the app goes to the background.
     *
     * @return A {@link JSONObject} containing the latest referring parameters.
     */
    public JSONObject getLatestReferringParams() {
        String storedParam = prefHelper_.getSessionParams();
        JSONObject latestParams = convertParamsStringToDictionary(storedParam);
        latestParams = appendDebugParams(latestParams);
        return latestParams;
    }

    /**
     * <p>This function must be called from a non-UI thread! If Branch has not been initialized
     * yet, it blocks until initialization completes, or until {@link #LATCH_WAIT_UNTIL}
     * milliseconds elapse. Returns the same latest referring parameters as
     * {@link #getLatestReferringParams()}.</p>
     *
     * @return A {@link JSONObject} containing the latest referring parameters as configured locally.
     */
    public JSONObject getLatestReferringParamsSync() {
        getLatestReferringParamsLatch = new CountDownLatch(1);
        try {
            if (!(getInitState() instanceof BranchSessionState.Initialized)) {
                getLatestReferringParamsLatch.await(LATCH_WAIT_UNTIL, TimeUnit.MILLISECONDS);
            }
        } catch (InterruptedException ignored) {
        }
        JSONObject latestParams = getLatestReferringParams();
        getLatestReferringParamsLatch = null;
        return latestParams;
    }
    


    /**
     * Add a Partner Parameter for Facebook.
     * Once set, this parameter is attached to installs, opens and events until cleared or the app restarts.
     *
     * See Facebook's documentation for details on valid parameters
     */
    public void addFacebookPartnerParameterWithName(@NonNull String key, @NonNull String value) {
        if (!trackingController.isTrackingDisabled()) {
            prefHelper_.partnerParams_.addFacebookParameter(key, value);
        }
    }

    /**
     * Add a Partner Parameter for Snap.
     * Once set, this parameter is attached to installs, opens and events until cleared or the app restarts.
     *
     * See Snap's documentation for details on valid parameters
     */
    public void addSnapPartnerParameterWithName(@NonNull String key, @NonNull String value) {
        if (!trackingController.isTrackingDisabled()) {
            prefHelper_.partnerParams_.addSnapParameter(key, value);
        }
    }

    /**
     * Clears all Partner Parameters
     */
    public void clearPartnerParameters() {
        prefHelper_.partnerParams_.clearAllParameters();
    }

    /**
     * Append the deep link debug params to the original params
     *
     * @param originalParams A {@link JSONObject} original referrer parameters
     * @return A new {@link JSONObject} with debug params appended.
     */
    private JSONObject appendDebugParams(JSONObject originalParams) {
        try {
            if (originalParams != null && deeplinkDebugParams_ != null) {
                if (deeplinkDebugParams_.length() > 0) {

                }
                Iterator<String> keys = deeplinkDebugParams_.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    originalParams.put(key, deeplinkDebugParams_.get(key));
                }
            }
        } catch (Exception e) {
            BranchLogger.d(e.getMessage());
        }
        return originalParams;
    }



    
    //-----------------Generate Short URL      -------------------------------------------//
    
    /**
     * <p> Generates a shorl url for the given {@link ServerRequestCreateUrl} object </p>
     *
     * @param req An instance  of {@link ServerRequestCreateUrl} with parameters create the short link.
     * @return A url created with the given request if the request is synchronous else null.
     * Note : This method can be used only internally. Use {@link BranchUrlBuilder} for creating short urls.
     */
    String generateShortLinkInternal(ServerRequestCreateUrl req) {
        if (!req.constructError_ && !req.handleErrors(context_)) {
            if (linkCache_.containsKey(req.getLinkPost())) {
                String url = linkCache_.get(req.getLinkPost());
                req.onUrlAvailable(url);
                return url;
            }
            // The link generators below bypass the queue, which is what normally stamps these.
            req.addClientRequestParameters();
            if (req.isAsync()) {
                // Use modern link generator for async requests when available
                if (modernLinkGenerator_ != null) {
                    BranchLogger.v("MODERNIZATION_TRACE: Using ModernLinkGenerator for async link creation");
                    modernLinkGenerator_.generateShortLinkAsyncFromJava(req.getLinkPost(), req.getCallback());
                } else {
                    // Fallback to request queue for backward compatibility
                    BranchLogger.v("MODERNIZATION_TRACE: Falling back to legacy requestQueue for async link creation");
                    requestQueue_.handleNewRequest(req);
                }
            } else {
                return generateShortLinkSync(req);
            }
        }
        return null;
    }


    /**
     * <p>Creates a link with given attributes and shares with the
     * user selected clients using native android share sheet</p>
     *
     * @param activity          The {@link Activity} to show native share sheet chooser dialog.
     * @param buo               A {@link BranchUniversalObject} value containing the deep link params.
     * @param linkProperties    An object of {@link LinkProperties} specifying the properties of this link
     * @param callback          A {@link Branch.BranchNativeLinkShareListener } instance for getting sharing status.
     * @param title             A {@link String } for setting title in native chooser dialog.
     * @param subject           A {@link String } for setting subject in native chooser dialog.
     */
    @RequiresApi(api = Build.VERSION_CODES.LOLLIPOP_MR1)
    public void share(@NonNull Activity activity, @NonNull BranchUniversalObject buo, @NonNull LinkProperties linkProperties, @Nullable BranchNativeLinkShareListener callback, String title, String subject){
        NativeShareLinkManager.getInstance().shareLink(activity, buo, linkProperties, callback, title, subject);
    }

    /**
     * <p>Creates options for sharing a link with other Applications. Creates a link with given attributes and shares with the
     * user selected clients.</p>
     *
     * @param builder A {@link BranchShareSheetBuilder} instance to build share link.
     */

    // PRIVATE FUNCTIONS
    
    /**
     * Generate short link synchronously using modern and legacy fallback strategies.
     *
     * This method serves as a facade for link generation, coordinating between the modern
     * coroutine-based approach and legacy fallback implementations to ensure maximum
     * compatibility and reliability.
     *
     * <h3>Generation Strategy</h3>
     * <ol>
     * <li><strong>Primary</strong>: Modern coroutine-based generation via {@link ModernLinkGenerator}</li>
     * <li><strong>Fallback</strong>: Legacy AsyncTask-based generation via {@link BranchLegacyLinkGenerator}</li>
     * <li><strong>Final</strong>: Return long URL if configured, or null</li>
     * </ol>
     *
     * <h3>Error Handling</h3>
     * <ul>
     * <li>Network failures automatically trigger fallback to next strategy</li>
     * <li>Timeout exceptions are handled gracefully with appropriate logging</li>
     * <li>JSON parsing errors result in fallback behavior</li>
     * <li>All exceptions are logged for debugging purposes</li>
     * </ul>
     *
     * <h3>Caching</h3>
     * Generated URLs are cached using the {@code linkCache_} to improve performance
     * for repeated requests with identical parameters.
     *
     * @param req The server request containing link generation parameters
     * @return Generated short URL, fallback long URL, or null on complete failure
     * @since 5.3.0 (refactored to use facade pattern)
     * @see ModernLinkGenerator#generateShortLinkSyncFromJava
     * @see BranchLegacyLinkGenerator#generateShortLinkSyncLegacy
     */
    private String generateShortLinkSync(ServerRequestCreateUrl req) {
        // Use modern link generator with existing Java-compatible method
        if (modernLinkGenerator_ != null) {
            return modernLinkGenerator_.generateShortLinkSyncFromJava(
                req.getLinkPost(),
                req.isDefaultToLongUrl(),
                req.getLongUrl(),
                prefHelper_.getTimeout()
            );
        } else if (legacyLinkGenerator_ != null) {
            // Fallback to dedicated legacy implementation
            return legacyLinkGenerator_.generateShortLinkSyncLegacy(req, linkCache_);
        } else {
            // Final fallback - return long URL if configured
            return req.isDefaultToLongUrl() ? req.getLongUrl() : null;
        }
    }
    
    private JSONObject convertParamsStringToDictionary(String paramString) {
        if (paramString.equals(PrefHelper.NO_STRING_VALUE)) {
            return new JSONObject();
        } else {
            try {
                return new JSONObject(paramString);
            } catch (JSONException e) {
                byte[] encodedArray = Base64.decode(paramString.getBytes(), Base64.NO_WRAP);
                try {
                    return new JSONObject(new String(encodedArray));
                } catch (JSONException ex) {
                    ex.printStackTrace();
                    return new JSONObject();
                }
            }
        }
    }

    public TrackingController getTrackingController() {
        return trackingController;
    }

    public DeviceInfo getDeviceInfo() {
        return deviceInfo_;
    }



    public BranchQRCodeCache getBranchQRCodeCache() {
        return branchQRCodeCache_;
    }

    public BranchConfigurationController getConfigurationController() {
        return branchConfigurationController_;
    }

    PrefHelper getPrefHelper() {
        return prefHelper_;
    }



    void setInitState(BranchSessionState initState) {
        synchronized (sessionStateLock) {
            initState_ = initState;
        }

        // Update the StateFlow-based session state manager with proper error handling
        try {
            if (initState instanceof BranchSessionState.Uninitialized) {
                sessionStateManager.reset();
            } else if (initState instanceof BranchSessionState.Initializing) {
                sessionStateManager.initialize();
            } else if (initState instanceof BranchSessionState.Initialized) {
                sessionStateManager.initializeComplete();
            } else if (initState instanceof BranchSessionState.Failed) {
                sessionStateManager.initializeFailed(((BranchSessionState.Failed) initState).getError());
            }
        } catch (Exception e) {
            BranchLogger.e("Error updating session state manager: " + e.getMessage());
            // Fallback to legacy state management
        }
    }

    public BranchSessionState getInitState() {
        return initState_;
    }



    /**
     * Notify Branch when network is available in order to process the next request in the queue.
     */


    /**
     * <p>An Interface class that is implemented by all classes that make use of
     * {@link BranchReferralInitListener}, defining a single method that takes a list of params in
     * {@link JSONObject} format, and an error message of {@link BranchError} format that will be
     * returned on failure of the request response.</p>
     *
     * @see JSONObject
     * @see BranchError
     */
    public interface BranchReferralInitListener {
        void onInitFinished(@Nullable JSONObject referringParams, @Nullable BranchError error);
    }
    
    /**
     * <p>An Interface class that is implemented by all classes that make use of
     * {@link BranchUniversalReferralInitListener}, defining a single method that provides
     * {@link BranchUniversalObject}, {@link LinkProperties} and an error message of {@link BranchError} format that will be
     * returned on failure of the request response.
     * In case of an error the value for {@link BranchUniversalObject} and {@link LinkProperties} are set to null.</p>
     *
     * @see BranchUniversalObject
     * @see LinkProperties
     * @see BranchError
     */
    public interface BranchUniversalReferralInitListener {
        void onInitFinished(@Nullable BranchUniversalObject branchUniversalObject, @Nullable LinkProperties linkProperties, @Nullable BranchError error);
    }
    
    
    /**
     * <p>An Interface class that is implemented by all classes that make use of

     * {@link Boolean} format, and an error message of {@link BranchError} format that will be
     * returned on failure of the request response.</p>
     *
     * @see Boolean
     * @see BranchError
     */

    
    /**
     * <p>An Interface class that is implemented by all classes that make use of
     * {@link BranchLinkCreateListener}, defining a single method that takes a URL
     * {@link String} format, and an error message of {@link BranchError} format that will be
     * returned on failure of the request response.</p>
     *
     * @see String
     * @see BranchError
     */
    public interface BranchLinkCreateListener {
        void onLinkCreate(String url, BranchError error);
    }

    /**
     * Interface for handling last attributed touch data callbacks.
     *
     * @see JSONObject
     * @see BranchError
     */
    public interface BranchLastAttributedTouchDataListener {
        /**
         * Called when last attributed touch data is successfully retrieved.
         *
         * @param jsonObject The last attributed touch data as a JSONObject
         * @param error null if successful, otherwise contains error information
         */
        void onDataFetched(JSONObject jsonObject, BranchError error);
    }

    /**
     * Interface for handling native link share callbacks.
     *
     * @see String
     * @see BranchError
     */
    public interface BranchLinkShareListener {
        /**
         * <p> Callback method to update when share link dialog is launched.</p>
         */
        void onShareLinkDialogLaunched();

        /**
         * <p> Callback method to update when sharing dialog is dismissed.</p>
         */
        void onShareLinkDialogDismissed();

        /**
         * <p> Callback method to update the sharing status. Called on sharing completed or on error.</p>
         *
         * @param sharedLink    The link shared to the channel.
         * @param sharedChannel Channel selected for sharing.
         * @param error         A {@link BranchError} to update errors, if there is any.
         */
        void onLinkShareResponse(String sharedLink, String sharedChannel, BranchError error);

        /**
         * <p>Called when user select a channel for sharing a deep link.
         * Branch will create a deep link for the selected channel and share with it after calling this
         * method. On sharing complete, status is updated by onLinkShareResponse() callback. Consider
         * having a sharing in progress UI if you wish to prevent user activity in the window between selecting a channel
         * and sharing complete.</p>
         *
         * @param channelName Name of the selected application to share the link. An empty string is returned if unable to resolve selected client name.
         */
        void onChannelSelected(String channelName);
    }

        /**
     * <p>An Interface class that is implemented by all classes that make use of

     */


    /**

     */


    /**
     * <p>An Interface class that is implemented by all classes that make use of

     */


    /**
     * <p>An interface class for customizing sharing properties with selected channel.</p>
     */

    
    /**
     * <p>An Interface class that is implemented by all classes that make use of

     * {@link JSONArray} format, and an error message of {@link BranchError} format that will be
     * returned on failure of the request response.</p>
     *
     * @see JSONArray
     * @see BranchError
     */

    
    /**
     * <p>
     * Callback interface for listening logout status
     * </p>
     */
    public interface LogoutStatusListener {
        /**
         * Called on finishing the the logout process
         *
         * @param loggedOut A {@link Boolean} which is set to true if logout succeeded
         * @param error     An instance of {@link BranchError} to notify any error occurred during logout.
         *                  A null value is set if logout succeeded.
         */
        void onLogoutFinished(boolean loggedOut, BranchError error);
    }


    // Legacy GetShortLinkTask removed - modern link generation now uses:
    // 1. ModernLinkGenerator (Kotlin coroutines) - primary strategy  
    // 2. BranchLegacyLinkGenerator (AsyncTask) - fallback strategy
    // See generateShortLinkSync() method for implementation

    //-------------------Auto deep link feature-------------------------------------------//
    
    /**
     * <p>Checks if an activity is launched by Branch auto deep link feature. Branch launches activity configured for auto deep link on seeing matching keys.
     * Keys for auto deep linking should be specified to each activity as a meta data in manifest.</p>
     * Configure your activity in your manifest to enable auto deep linking as follows
     * <!--
     * <activity android:name=".YourActivity">
     * <meta-data android:name="io.branch.sdk.auto_link" android:value="DeepLinkKey1","DeepLinkKey2" />
     * </activity>
     * -->
     *
     * @param activity Instance of activity to check if launched on auto deep link.
     * @return A {Boolean} value whose value is true if this activity is launched by Branch auto deeplink feature.
     */

    
    void checkForAutoDeepLinkConfiguration() {
        JSONObject latestParams = getLatestReferringParams();
        String deepLinkActivity = null;
        
        try {
            //Check if the application is launched by clicking a Branch link.
            if (!latestParams.has(Defines.Jsonkey.Clicked_Branch_Link.getKey())
                    || !latestParams.getBoolean(Defines.Jsonkey.Clicked_Branch_Link.getKey())) {
                BranchLogger.v("Does not have Clicked_Branch_Link or Clicked_Branch_Link is false, returning");
                return;
            }
            if (latestParams.length() > 0) {
                // Check if auto deep link is disabled.
                ApplicationInfo appInfo = context_.getPackageManager().getApplicationInfo(context_.getPackageName(), PackageManager.GET_META_DATA);
                if (appInfo.metaData != null && appInfo.metaData.getBoolean(AUTO_DEEP_LINK_DISABLE, false)) {
                    return;
                }
                PackageInfo info = context_.getPackageManager().getPackageInfo(context_.getPackageName(), PackageManager.GET_ACTIVITIES | PackageManager.GET_META_DATA);
                ActivityInfo[] activityInfos = info.activities;
                int deepLinkActivityReqCode = DEF_AUTO_DEEP_LINK_REQ_CODE;
                
                if (activityInfos != null) {
                    for (ActivityInfo activityInfo : activityInfos) {
                        if (activityInfo != null && activityInfo.metaData != null && (activityInfo.metaData.getString(AUTO_DEEP_LINK_KEY) != null || activityInfo.metaData.getString(AUTO_DEEP_LINK_PATH) != null)) {
                            if (checkForAutoDeepLinkKeys(latestParams, activityInfo) || checkForAutoDeepLinkPath(latestParams, activityInfo)) {
                                deepLinkActivity = activityInfo.name;
                                deepLinkActivityReqCode = activityInfo.metaData.getInt(AUTO_DEEP_LINK_REQ_CODE, DEF_AUTO_DEEP_LINK_REQ_CODE);
                                break;
                            }
                        }
                    }
                }
                BranchLogger.v("deepLinkActivity " + deepLinkActivity + " getCurrentActivity " + getCurrentActivity());
                if (deepLinkActivity != null && getCurrentActivity() != null) {
                    Activity currentActivity = getCurrentActivity();

                    Intent intent = new Intent(currentActivity, Class.forName(deepLinkActivity));
                    intent.putExtra(Defines.IntentKeys.AutoDeepLinked.getKey(), "true");

                    // Put the raw JSON params as extra in case need to get the deep link params as JSON String
                    intent.putExtra(Defines.Jsonkey.ReferringData.getKey(), latestParams.toString());

                    // Add individual parameters in the data
                    Iterator<?> keys = latestParams.keys();
                    while (keys.hasNext()) {
                        String key = (String) keys.next();
                        intent.putExtra(key, latestParams.getString(key));
                    }
                    currentActivity.startActivityForResult(intent, deepLinkActivityReqCode);
                } else {
                    // This case should not happen. Adding a safe handling for any corner case
                    BranchLogger.v("No activity reference to launch deep linked activity");
                }
            }
        } catch (final PackageManager.NameNotFoundException e) {
            BranchLogger.w("Warning: Please make sure Activity names set for auto deep link are correct!");
        } catch (ClassNotFoundException e) {
            BranchLogger.w("Warning: Please make sure Activity names set for auto deep link are correct! Error while looking for activity " + deepLinkActivity);
        } catch (Exception ignore) {
            // Can get TransactionTooLarge Exception here if the Application info exceeds 1mb binder data limit. Usually results with manifest merge from SDKs
        }
    }
    
    private boolean checkForAutoDeepLinkKeys(JSONObject params, ActivityInfo activityInfo) {
        if (activityInfo.metaData.getString(AUTO_DEEP_LINK_KEY) != null) {
            String[] activityLinkKeys = activityInfo.metaData.getString(AUTO_DEEP_LINK_KEY).split(",");
            for (String activityLinkKey : activityLinkKeys) {
                if (params.has(activityLinkKey)) {
                    return true;
                }
            }
        }
        return false;
    }
    
    private boolean checkForAutoDeepLinkPath(JSONObject params, ActivityInfo activityInfo) {
        String deepLinkPath = null;
        try {
            if (params.has(Defines.Jsonkey.AndroidDeepLinkPath.getKey())) {
                deepLinkPath = params.getString(Defines.Jsonkey.AndroidDeepLinkPath.getKey());
            } else if (params.has(Defines.Jsonkey.DeepLinkPath.getKey())) {
                deepLinkPath = params.getString(Defines.Jsonkey.DeepLinkPath.getKey());
            }
        } catch (JSONException e) {
            BranchLogger.d(e.getMessage());
        }
        if (activityInfo.metaData.getString(AUTO_DEEP_LINK_PATH) != null && deepLinkPath != null) {
            String[] activityLinkPaths = activityInfo.metaData.getString(AUTO_DEEP_LINK_PATH).split(",");
            for (String activityLinkPath : activityLinkPaths) {
                if (pathMatch(activityLinkPath.trim(), deepLinkPath)) {
                    return true;
                }
            }
        }
        return false;
    }
    
    private boolean pathMatch(String templatePath, String path) {
        boolean matched = true;
        String[] pathSegmentsTemplate = templatePath.split("\\?")[0].split("/");
        String[] pathSegmentsTarget = path.split("\\?")[0].split("/");
        if (pathSegmentsTemplate.length != pathSegmentsTarget.length) {
            return false;
        }
        for (int i = 0; i < pathSegmentsTemplate.length && i < pathSegmentsTarget.length; i++) {
            String pathSegmentTemplate = pathSegmentsTemplate[i];
            String pathSegmentTarget = pathSegmentsTarget[i];
            if (!pathSegmentTemplate.equals(pathSegmentTarget) && !pathSegmentTemplate.contains("*")) {
                matched = false;
                break;
            }
        }
        return matched;
    }

    /**
     * Enable logging with a specific log level, independent of Debug Mode.
     *
     * @param iBranchLogging Optional interface to receive logging from the SDK; null keeps the current one.
     * @param level The minimum log level for logging output.
     */
    public static void enableLogging(@Nullable IBranchLoggingCallbacks iBranchLogging, @NonNull BranchLogger.BranchLogLevel level) {
        if (iBranchLogging != null) {
            BranchLogger.setLoggerCallback(iBranchLogging);
        }
        BranchLogger.setLoggingLevel(level);
        BranchLogger.setLoggingEnabled(true);
        BranchLogger.i(GOOGLE_VERSION_TAG);
    }

    /**
     * Enable Logging, independent of Debug Mode. Defaults to DEBUG level, which shows network
     * request/response traffic. To also see the internal request queue and lock diagnostics
     * (for example when debugging a stuck request), call {@link #enableLogging(BranchLogger.BranchLogLevel)}
     * with {@link BranchLogger.BranchLogLevel#VERBOSE}.
     */
    public static void enableLogging() {
        enableLogging(null, BranchLogger.BranchLogLevel.DEBUG);
    }

    /**
     * Enable Logging, independent of Debug Mode. Defaults to VERBOSE level. Implement a callback
     * to receive logging from the SDK directly to your own logging solution. If null, a callback
     * set earlier is kept; with none, the default android.util.Log is used.
     *
     * @param iBranchLogging Optional interface to receive logging from the SDK.
     */
    public static void enableLogging(@Nullable IBranchLoggingCallbacks iBranchLogging) {
        enableLogging(iBranchLogging, BranchLogger.BranchLogLevel.VERBOSE);
    }

    /**
     * Enable logging with a specific log level. Use {@link BranchLogger.BranchLogLevel#DEBUG} for
     * network request/response traffic, or {@link BranchLogger.BranchLogLevel#VERBOSE} to also emit
     * the internal request queue and lock trace when diagnosing a stuck request.
     *
     * @param level The minimum log level for logging output.
     */
    public static void enableLogging(@NonNull BranchLogger.BranchLogLevel level) {
        enableLogging(null, level);

    }

    /**
     * Disable Logging, independent of Debug Mode.
     */
    public static void disableLogging() {
        BranchLogger.setLoggingEnabled(false);
        BranchLogger.setLoggerCallback(null);
    }








    private void extractSessionParamsForIDL(Uri data, Activity activity) {
        if (activity == null || activity.getIntent() == null) return;

        Intent intent = activity.getIntent();
        try {
            if (data == null || isIntentParamsAlreadyConsumed(activity)) {
                // Considering the case of a deferred install. In this case the app behaves like a cold
                // start but still Branch can do probabilistic match. So skipping instant deep link feature
                // until first Branch open happens.
                if (!prefHelper_.getInstallParams().equals(PrefHelper.NO_STRING_VALUE)) {
                    JSONObject nonLinkClickJson = new JSONObject();
                    nonLinkClickJson.put(Defines.Jsonkey.IsFirstSession.getKey(), false);
                    prefHelper_.setSessionParams(nonLinkClickJson.toString());
                }
            } else if (!TextUtils.isEmpty(intent.getStringExtra(Defines.IntentKeys.BranchData.getKey()))) {
                // If not cold start, check the intent data to see if there are deep link params
                String rawBranchData = intent.getStringExtra(Defines.IntentKeys.BranchData.getKey());
                if (rawBranchData != null) {
                    // Make sure the data received is complete and in correct format
                    JSONObject branchDataJson = new JSONObject(rawBranchData);
                    branchDataJson.put(Defines.Jsonkey.Clicked_Branch_Link.getKey(), true);
                    prefHelper_.setSessionParams(branchDataJson.toString());
                }

                // Remove Branch data from the intent once used
                intent.removeExtra(Defines.IntentKeys.BranchData.getKey());
                activity.setIntent(intent);
            } else if (data.isHierarchical() && Boolean.valueOf(data.getQueryParameter(Defines.Jsonkey.Instant.getKey()))) {
                // If instant key is true in query params, use them for instant deep linking
                JSONObject branchDataJson = new JSONObject();
                for (String key : data.getQueryParameterNames()) {
                    branchDataJson.put(key, data.getQueryParameter(key));
                }
                branchDataJson.put(Defines.Jsonkey.Clicked_Branch_Link.getKey(), true);
                prefHelper_.setSessionParams(branchDataJson.toString());
            }
        } catch (JSONException e) {
            BranchLogger.d(e.getMessage());
        }
    }

    private void extractAppLink(Uri data, Activity activity) {
        if (data == null) return;

        String scheme = data.getScheme();
        Intent intent = activity == null ? null : activity.getIntent();
        if (scheme != null &&
                (scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https")) &&
                !TextUtils.isEmpty(data.getHost()) &&
                !isIntentParamsAlreadyConsumed(activity)) {

            String strippedUrl = UniversalResourceAnalyser.getInstance(context_).getStrippedURL(data.toString());

            if (data.toString().equalsIgnoreCase(strippedUrl)) {
                // Send app links only if URL is not skipped.
                prefHelper_.setAppLink(data.toString());
            }
            if (intent != null) {
                intent.putExtra(Defines.IntentKeys.BranchLinkUsed.getKey(), true);
                activity.setIntent(intent);
            }
        }
    }


    private boolean extractClickID(Uri data, Activity activity) {
        try {
            // An intent read before has no click id left, except Android's copy of a rebuilt screen's intent.
            if (data == null || !data.isHierarchical() || isIntentParamsAlreadyConsumed(activity)) return false;

            String linkClickID = data.getQueryParameter(Defines.Jsonkey.LinkClickID.getKey());
            if (linkClickID == null) return false;

            prefHelper_.setLinkClickIdentifier(linkClickID);
            String paramString = "link_click_id=" + linkClickID;
            String uriString = data.toString();

            if (paramString.equals(data.getQuery())) {
                paramString = "\\?" + paramString;
            } else if ((uriString.length() - paramString.length()) == uriString.indexOf(paramString)) {
                paramString = "&" + paramString;
            } else {
                paramString = paramString + "&";
            }

            if (activity != null && activity.getIntent() != null) {
                Uri uriWithoutClickID = Uri.parse(uriString.replaceFirst(paramString, ""));
                activity.getIntent().setData(uriWithoutClickID);
                activity.getIntent().putExtra(Defines.IntentKeys.BranchLinkUsed.getKey(), true);
            }
            return true;
        } catch (Exception e) {
            BranchLogger.d(e.getMessage());
            return false;
        }
    }


    private boolean extractBranchLinkFromIntentExtra(Activity activity) {
        BranchLogger.v("extractBranchLinkFromIntentExtra " + activity);
        //Check for any push identifier in case app is launched by a push notification
        try {
            if (activity != null && activity.getIntent() != null && activity.getIntent().getExtras() != null) {
                if (!isIntentParamsAlreadyConsumed(activity)) {
                    Object object = activity.getIntent().getExtras().get(Defines.IntentKeys.BranchURI.getKey());
                    String branchLink = null;

                    if (object instanceof String) {
                        branchLink = (String) object;
                    } else if (object instanceof Uri) {
                        Uri uri = (Uri) object;
                        branchLink = uri.toString();
                    }

                    if (!TextUtils.isEmpty(branchLink)) {
                        prefHelper_.setPushIdentifier(branchLink);
                        Intent thisIntent = activity.getIntent();
                        thisIntent.putExtra(Defines.IntentKeys.BranchLinkUsed.getKey(), true);
                        activity.setIntent(thisIntent);
                        return true;
                    }
                }
            }
        } catch (Exception e) {
            BranchLogger.d(e.getMessage());
        }
        return false;
    }


    private void extractExternalUriAndIntentExtras(Uri data, Activity activity) {
        BranchLogger.v("extractExternalUriAndIntentExtras " + data + " " + activity);
        try {
            if (!isIntentParamsAlreadyConsumed(activity)) {
                String strippedUrl = UniversalResourceAnalyser.getInstance(context_).getStrippedURL(data.toString());
                prefHelper_.setExternalIntentUri(strippedUrl);

                if (strippedUrl.equals(data.toString())) {
                    Bundle bundle = activity.getIntent().getExtras();
                    Set<String> extraKeys = bundle.keySet();
                    if (extraKeys.isEmpty()) return;

                    JSONObject extrasJson = new JSONObject();
                    for (String key : EXTERNAL_INTENT_EXTRA_KEY_WHITE_LIST) {
                        if (extraKeys.contains(key)) {
                            extrasJson.put(key, bundle.get(key));
                        }
                    }
                    if (extrasJson.length() > 0) {
                        prefHelper_.setExternalIntentExtra(extrasJson.toString());
                    }

                }
            }
        } catch (Exception e) {
            BranchLogger.d(e.getMessage());
        }
    }

    private void extractInitialReferrer(Activity activity){
        BranchLogger.v("extractInitialReferrer " + activity);

        if(activity != null){
            Uri initialReferrer = ActivityCompat.getReferrer(activity);
            BranchLogger.v("Initial referrer: " + initialReferrer);

            if(initialReferrer != null) {
                prefHelper_.setInitialReferrer(initialReferrer.toString());
            }
        }
    }

    @Nullable Activity getCurrentActivity() {
        if (currentActivityReference_ == null) return null;
        return currentActivityReference_.get();
    }

    /**
     * Method will return the current Branch SDK version number
     * @return String value representing the current SDK version number (e.g. 4.3.2)
     */
    public static String getSdkVersionNumber() {
        return io.branch.referral.BuildConfig.VERSION_NAME;
    }


    /**
     * Stores the deprecated branch.json {@code deferInitForPluginRuntime} flag. Nothing reads it:
     * a plugin calls {@code requestDeepLinkData} once its runtime is ready.
     *
     * @param isDeferred the flag's value
     */
    static void deferInitForPluginRuntime(boolean isDeferred){
        BranchLogger.v("deferInitForPluginRuntime " + isDeferred);

        deferInitForPluginRuntime = isDeferred;
    }

    /**
     * Does nothing. A plugin calls {@code requestDeepLinkData} once its runtime is ready.
     *
     * @deprecated The SDK no longer starts a launch on its own, so there is nothing to release.
     */
    @Deprecated
    public static void notifyNativeToInit(){
    }

    public void logEventWithPurchase(@NonNull Context context, @NonNull Purchase purchase) {
        if (classExists(billingGooglePlayClass)) {
            BillingGooglePlay.Companion.getInstance().startBillingClient(succeeded -> {
                if (succeeded) {
                    BillingGooglePlay.Companion.getInstance().logEventWithPurchase(context, purchase);
                } else {
                    BranchLogger.e("Cannot log IAP event. Billing client setup failed");                }
                return null;
            });
        }
    }


    /**
     * Updates DMA consent after initialization. Configure the initial value with
     * {@link BranchConfiguration.Builder#setDMAParameters}; call this when the user's consent
     * changes, for example from a privacy settings screen.
     *
     * @param params The consent values to apply. Build with {@link DMAParameters.Builder}.
     */
    public void setDMAParameters(@NonNull DMAParameters params) {
        params.logWarnings();
        prefHelper_.setDMAParameters(
                params.getEeaRegion(), params.getAdPersonalizationConsent(), params.getAdUserDataUsageConsent());
    }

    /**
     * Sets the consumer protection attribution level.
     *
     * @param level The consumer protection attribution level {@link Defines.BranchAttributionLevel}.
     */
    public void setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel level) {
        setConsumerProtectionAttributionLevel(level, null);
    }

    private boolean isAttributionOff() {
        return prefHelper_.getConsumerProtectionAttributionLevel() == Defines.BranchAttributionLevel.NONE
                || trackingController.isTrackingDisabled();
    }

    /** An open not sent yet, with its /v3/deeplink response, which is null after a failure or without a /v3/deeplink. */
    private static final class KeptOpen {
        @Nullable final JSONObject response;
        // The launch link fields for it, or null to use the saved ones.
        @Nullable final JSONObject launchLink;
        // The ad ID and install referrer haven't been read for it.
        boolean readsNeeded;
        // The app went to the background before sending it, so it no longer waits for sendOpen.
        boolean owed;
        // The callback of the sendOpen calls that asked for it while it could not be sent, or null.
        @Nullable BranchReferralInitListener callback;
        // Another call's open credits its launch, so it sends no link_data.
        boolean sendsNoLink;
        // The visit of its call (RequestDeepLink.visit): a call in a later visit doesn't leave its link to it or fold into it.
        int visit;

        KeptOpen(@Nullable JSONObject response, @Nullable JSONObject launchLink, boolean readsNeeded) {
            this.response = response;
            this.launchLink = launchLink;
            this.readsNeeded = readsNeeded;
        }
    }

    private void sendOpenRequest(@NonNull KeptOpen open) {
        RequestOpen request = new RequestOpen(context_, open.callback, false, open.response, open.launchLink, open.sendsNoLink);
        if (open.readsNeeded) {
            enqueueLaunchRequest(request);
        } else {
            requestQueue_.handleNewRequest(request);
        }
    }

    // Under heldOpenLock_: ends every sendOpen's wait and returns their callbacks as one.
    @Nullable
    private BranchReferralInitListener takeAllOpenWaiters() {
        BranchReferralInitListener callback = null;
        for (BranchReferralInitListener waiter : openWaiters_) {
            callback = bothCallbacks(callback, waiter);
        }
        openWaiters_.clear();
        return callback;
    }

    // Under heldOpenLock_, with setAutomaticOpenEvents(false): takes the kept opens, oldest first,
    // that a sendOpen asked for or that a background left owed.
    private void takeOpensToSend(@NonNull List<KeptOpen> opens) {
        while (!keptOpens_.isEmpty()) {
            KeptOpen open = keptOpens_.peek();
            if (open.callback == null && !openWaiters_.isEmpty()) {
                open.callback = openWaiters_.remove(0);
            }
            if (open.callback == null && !open.owed) {
                return;
            }
            opens.add(keptOpens_.poll());
        }
    }

    // Under heldOpenLock_, while the kept opens can't be sent: the sendOpen asks for the oldest one no
    // sendOpen asked for. While attribution is off only the newest is kept, so a later one asks for it too.
    private void keepSendOpen(@NonNull BranchReferralInitListener callback) {
        for (KeptOpen open : keptOpens_) {
            if (open.callback == null) {
                open.callback = callback;
                return;
            }
        }
        if (isAttributionOff()) {
            KeptOpen newest = keptOpens_.peekLast();
            newest.callback = bothCallbacks(newest.callback, callback);
        } else {
            openWaiters_.add(callback);
        }
    }

    @Nullable
    private static BranchReferralInitListener bothCallbacks(@Nullable BranchReferralInitListener first,
                                                            @Nullable BranchReferralInitListener second) {
        if (first == null || second == null) {
            return first != null ? first : second;
        }
        return (params, error) -> {
            first.onInitFinished(params, error);
            second.onInitFinished(params, error);
        };
    }

    void sendHeldOpen(@NonNull BranchReferralInitListener callback) {
        List<KeptOpen> opens = new ArrayList<>();
        synchronized (heldOpenLock_) {
            // Consent off cleared the install referrer.
            for (KeptOpen open : keptOpens_) {
                open.readsNeeded = true;
            }
            if (automaticOpenEvents_) {
                if (!keptOpens_.isEmpty()) {
                    KeptOpen open = keptOpens_.poll();
                    open.callback = bothCallbacks(open.callback, takeAllOpenWaiters());
                    opens.add(open);
                }
            } else {
                // With setAutomaticOpenEvents(false), an open also waits for its sendOpen.
                takeOpensToSend(opens);
            }
        }
        // Nothing to send yet: a later response or the app's sendOpen sends it.
        if (opens.isEmpty()) {
            BranchLogger.d("sendHeldOpen: no open held");
            callback.onInitFinished(getLatestReferringParams(), null);
            return;
        }
        opens.get(0).callback = bothCallbacks(callback, opens.get(0).callback);
        for (KeptOpen open : opens) {
            sendOpenRequest(open);
        }
    }

    /**
     * Ends the visit and, with setAutomaticOpenEvents(false), sends the opens the app hasn't sent. Called at a
     * process background.
     */
    void sendOpenAtBackground() {
        int endedVisit;
        synchronized (heldOpenLock_) {
            endedVisit = visit_++;
        }
        if (automaticOpenEvents_) {
            return;
        }
        List<KeptOpen> opens = new ArrayList<>();
        synchronized (heldOpenLock_) {
            // Each /v3/deeplink still waiting sends its open when it responds.
            List<ServerRequest> waiting = requestQueue_.deepLinksWaiting();
            for (ServerRequest request : waiting) {
                ((RequestDeepLink) request).sendOpenWhenAnswered = true;
            }
            for (KeptOpen open : keptOpens_) {
                open.owed = true;
            }
            // A sendOpen that no /v3/deeplink will answer: an open without link_data or a launch link.
            for (int i = openWaiters_.size() - waiting.size(); i > 0; i--) {
                KeptOpen open = new KeptOpen(null, new JSONObject(), true);
                open.owed = true;
                open.visit = endedVisit;
                open.callback = openWaiters_.remove(0);
                keptOpens_.add(open);
            }
            if (isAttributionOff()) {
                return;
            }
            takeOpensToSend(opens);
        }
        for (KeptOpen open : opens) {
            BranchLogger.d("sendOpenAtBackground: sending the open the app hasn't sent");
            sendOpenRequest(open);
        }
    }

    /** Logs once per process when a request that needs a session comes before the app's sendOpen while the open waits. */
    void warnIfOpenWaitsForSendOpen() {
        if (automaticOpenEvents_ || sendOpenWarningLogged_) {
            return;
        }
        synchronized (heldOpenLock_) {
            if (sendOpenWarningLogged_ || !openWaiters_.isEmpty() || (keptOpens_.isEmpty() && !requestQueue_.containsDeepLink())) {
                return;
            }
            sendOpenWarningLogged_ = true;
        }
        BranchLogger.logAlways("Warning, Branch logEvent, LATD or QR code called before sendOpen. On the first launch after install it fails with -101; later it reaches Branch before the open.");
    }

    /** Sends or keeps the open after request's /v3/deeplink response, which is null after a failure. */
    void sendOpenAfterDeepLink(@NonNull RequestDeepLink request, @Nullable JSONObject response) {
        KeptOpen open;
        // Checked under the lock: opt-in saves the level before sendHeldOpen takes it, so an open
        // either sees attribution on here or is already held when sendHeldOpen runs.
        synchronized (heldOpenLock_) {
            request.responseHandled = true;
            BranchLogger.d("sendOpenAfterDeepLink BranchAttributionLevel: " + prefHelper_.getConsumerProtectionAttributionLevel());
            boolean off = isAttributionOff();
            open = new KeptOpen(response, request.launchLinkForOpen(), off);
            open.sendsNoLink = request.getSendsNoLink();
            open.visit = request.visit;
            if (off) {
                // A call that sends no link leaves the held open, which is the earlier call's and credits the
                // launch, and only adds its own sendOpen to it. A held open from an earlier visit is replaced
                // instead, as below.
                KeptOpen held = keptOpens_.peekLast();
                if (open.sendsNoLink && held != null && held.visit == open.visit) {
                    held.owed |= request.sendOpenWhenAnswered;
                    if (!openWaiters_.isEmpty()) {
                        held.callback = bothCallbacks(held.callback, openWaiters_.remove(0));
                    }
                    BranchLogger.v("sendOpenAfterDeepLink: this call sent no link, so the held open stays");
                    return;
                }
                // While attribution is off, only the newest response's open is held. It answers the
                // sendOpen calls of the opens it replaces, and the oldest sendOpen still waiting.
                open.owed = request.sendOpenWhenAnswered;
                for (KeptOpen replaced : keptOpens_) {
                    open.callback = bothCallbacks(open.callback, replaced.callback);
                }
                if (!openWaiters_.isEmpty()) {
                    open.callback = bothCallbacks(open.callback, openWaiters_.remove(0));
                }
                BranchLogger.v("sendOpenAfterDeepLink: holds this call's /v3/events/open (visit " + open.visit
                        + ", sends no link: " + open.sendsNoLink + ", /v3/deeplink response: " + (response != null) + ") in place of "
                        + (held == null ? "none" : "the held one (visit " + held.visit + ", /v3/deeplink response: " + (held.response != null) + ")"));
                keptOpens_.clear();
                keptOpens_.add(open);
                BranchLogger.d("sendOpen held until the user opts in: attribution is off");
                return;
            }
            if (automaticOpenEvents_) {
                open.callback = takeAllOpenWaiters();
            } else if (!openWaiters_.isEmpty()) {
                open.callback = openWaiters_.remove(0);
            } else if (!request.sendOpenWhenAnswered) {
                keptOpens_.add(open);
                BranchLogger.d("sendOpen kept until the app calls sendOpen");
                return;
            }
        }
        sendOpenRequest(open);
    }

    /** Callback for {@link #sendOpen}. */
    public interface SendOpenListener {
        /** @param error Null when the open was sent, or the error when it failed. */
        void onOpenSent(@Nullable BranchError error);
    }

    /**
     * Sends the open for one requestDeepLinkData call: the oldest whose open isn't sent yet. Called
     * before that call's response arrives, it waits for the response, or for the app to go to the
     * background.
     *
     * @param callback Called when the open is sent, or when it fails.
     */
    public void sendOpen(@Nullable SendOpenListener callback) {
        // Never null, so a kept open can tell that a sendOpen asked for it.
        BranchReferralInitListener appCallback = (params, error) -> {
            if (callback != null) {
                callback.onOpenSent(error);
            }
        };
        KeptOpen open;
        synchronized (heldOpenLock_) {
            open = keptOpens_.peek();
            if (open == null) {
                // Sent with the next /v3/deeplink response, or at the background.
                openWaiters_.add(appCallback);
                return;
            }
            if (isAttributionOff() || open.callback != null) {
                // Sent at opt-in.
                keepSendOpen(appCallback);
                return;
            }
            keptOpens_.poll();
            open.callback = appCallback;
        }
        sendOpenRequest(open);
    }

    /**
     * Sets the consumer protection attribution level with an optional callback.
     *
     * @param level    The consumer protection attribution level {@link Defines.BranchAttributionLevel}.
     * @param callback An optional {@link TrackingStateCallback} for receiving notifications about
     *                 the change in tracking state. This parameter can be {@code null} if no callback actions are needed.
     */
    public void setConsumerProtectionAttributionLevel(Defines.BranchAttributionLevel level, @Nullable TrackingStateCallback callback) {
        prefHelper_.setConsumerProtectionAttributionLevel(level);
        BranchLogger.v("Set Consumer Protection Preference to " + level);

        if (level == Defines.BranchAttributionLevel.NONE) {
            trackingController.disableTracking(context_, true, callback);
        } else {
            if (trackingController.isTrackingDisabled()) {
                trackingController.disableTracking(context_, false, callback);
            }
        }
    }

    /**
     * Internal method to display an in app web browser.
     * Launches default browser that supports CustomTabs.
     */
    public void openBrowserExperience(JSONObject jsonObject) {
        BranchLogger.v("openBrowserExperience JSONObject: " + String.valueOf(jsonObject));
        try {
            if (jsonObject == null) {
                BranchLogger.e("openBrowserExperience: jsonObject is null");
                return;
            }
            
            String experienceType = null;
            String weblinkUrl = null;

            if(jsonObject.has(Defines.Jsonkey.Enhanced_Web_Link_UX.getKey())){
                experienceType = jsonObject.optString(Defines.Jsonkey.Enhanced_Web_Link_UX.getKey(), null);
            }

            if(jsonObject.has(Defines.Jsonkey.Web_Link_Redirect_URL.getKey())){
                weblinkUrl = jsonObject.optString(Defines.Jsonkey.Web_Link_Redirect_URL.getKey(), null);
            }

            if(weblinkUrl == null || weblinkUrl.isEmpty()){
                BranchLogger.e("openBrowserExperience: weblinkUrl is null or empty");
                return;
            }

            boolean customTabsImported = classExists(DependencyUtilsKt.androidBrowserClass);

            if (IN_APP_WEBVIEW.getKey().equals(experienceType) && customTabsImported) {
                // If developer passed their own, use that
                if(customTabsIntentOverride != null){
                    BranchLogger.v("Using developer specified CustomTabs");
                    launchCustomTabBrowser(customTabsIntentOverride, weblinkUrl, getCurrentActivity());
                }
                else{
                    BranchLogger.v("Using default CustomTabs");
                    launchCustomTabBrowser(weblinkUrl, getCurrentActivity());
                }
            }
            // This would be executed if either experienceType.equals("EXTERNAL_BROWSER")
            // Or if the androidx.browser:browser is not imported
            else {
                BranchLogger.v("customTabsImported " + customTabsImported);
                BranchLogger.v("Opening in external browser.");
                launchExternalBrowser(weblinkUrl);
            }
        }
        catch (Exception ex){
            BranchLogger.e("openBrowserExperience caught exception: " + ex);
        }
    }

    private void launchCustomTabBrowser(String url, Activity activity) {
        androidx.browser.customtabs.CustomTabsIntent customTabsIntent =
                new androidx.browser.customtabs.CustomTabsIntent.Builder()
                        .build();
        launchCustomTabBrowser(customTabsIntent, url, activity);
    }

    /**
     * Set a CustomTabsIntent to open web urls through an in-app browser experience.
     * This allows customization of the in-app browser appearance and behavior.
     * 
     * <p>
     * Example usage:
     * <pre>
     * CustomTabsIntent customTabsIntent = new CustomTabsIntent.Builder()
     *     .setColorScheme(COLOR_SCHEME_DARK)
     *     .setShowTitle(true)
     *     .build();
     * Branch.init().setCustomTabsIntent(customTabsIntent);
     * </pre>
     * </p>
     * 
     * @param customTabsIntent A configured CustomTabsIntent instance that will be used
     *                         when opening web links in-app. If null, the default CustomTabsIntent
     *                         will be used.
     */
    public void setCustomTabsIntent(CustomTabsIntent customTabsIntent){
        this.customTabsIntentOverride = customTabsIntent;
    }

    private void launchCustomTabBrowser(CustomTabsIntent customTabsIntent, String url, Activity activity) {
        try {
            prefHelper_.setWebLinkUxTypeUsed(IN_APP_WEBVIEW.getKey());
            prefHelper_.setWebLinkLoadTime(System.currentTimeMillis());
            customTabsIntent.launchUrl(activity, Uri.parse(url));
        }
        catch (Exception ex){
            BranchLogger.e("launchCustomTabBrowser caught exception: " + ex);
        }
    }

    private void launchExternalBrowser(String url) {
        try {
            prefHelper_.setWebLinkUxTypeUsed(EXTERNAL_BROWSER.getKey());
            prefHelper_.setWebLinkLoadTime(System.currentTimeMillis());

            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context_.startActivity(intent);
        }
        catch (Exception ex){
            BranchLogger.e("launchExternalBrowser caught exception: " + ex);
        }
    }

    /**
     * Sets the referrer GCLID valid for window.
     *
     * Minimum of 0 milliseconds
     * Maximum of 3 years
     * @param window A {@link Long} value specifying the number of milliseconds to wait before
     *               deleting the locally persisted GCLID value.
     */
    public void setReferrerGclidValidForWindow(long window){
        if(prefHelper_ != null){
            prefHelper_.setReferrerGclidValidForWindow(window);
        }
    }

    public static boolean isReferringLinkAttributionForPreinstalledAppsEnabled() {
        return referringLinkAttributionForPreinstalledAppsEnabled;
    }

    public static boolean getIsUserAgentSync() {
        return userAgentSync;
    }

    /**
     * Gets the available last attributed touch data. The attribution window is set to the value last
     * saved via PreferenceHelper.setLATDAttributionWindow(). If no value has been saved, Branch
     * defaults to a 30 day attribution window (SDK sends -1 to request the default from the server).
     *
     * @param callback An instance of {@link io.branch.referral.Branch.BranchLastAttributedTouchDataListener}
     *                 to callback with last attributed touch data
     *
     */
    public void getLastAttributedTouchData(@NonNull BranchLastAttributedTouchDataListener callback) {
        if (context_ != null) {
            requestQueue_.handleNewRequest(new ServerRequestGetLATD(context_, Defines.RequestPath.GetLATD, callback));
        }
    }

    /**
     * Gets the available last attributed touch data with a custom set attribution window.
     *
     * @param callback An instance of {@link io.branch.referral.Branch.BranchLastAttributedTouchDataListener}
     *                to callback with last attributed touch data
     * @param attributionWindow An {@link int} to bound the the window of time in days during which
     *                          the attribution data is considered valid. Note that, server side, the
     *                          maximum value is 90.
     *
     */
    public void getLastAttributedTouchData(BranchLastAttributedTouchDataListener callback, int attributionWindow) {
        if (context_ != null) {
            requestQueue_.handleNewRequest(new ServerRequestGetLATD(context_, Defines.RequestPath.GetLATD, callback, attributionWindow));
        }
    }

    /**
     * <p>An Interface class that is implemented by all classes that make use of
     * {@link BranchNativeLinkShareListener}, defining methods to listen for link sharing status.</p>
     */
    public interface BranchNativeLinkShareListener {

        /**
         * <p> Callback method to report error/response.</p>
         *
         * @param sharedLink    The link shared to the channel.
         * @param error         A {@link BranchError} to update errors, if there is any.
         */
        void onLinkShareResponse(String sharedLink, BranchError error);

        /**
         * <p>Called when user select a channel for sharing a deep link.
         *
         * @param channelName Name of the selected application to share the link. An empty string is returned if unable to resolve selected client name.
         */
        void onChannelSelected(String channelName);
    }

    public static IBranchRequestTracingCallback getCallbackForTracingRequests() {
        return _iBranchRequestTracingCallback;
    }

    /**
     * Requests deep link data for the intent that launched or brought forward an Activity, and
     * reports the launch like {@link #requestDeepLinkData(Uri, BranchReferralInitListener)}.
     * With {@code setAutomaticOpenEvents(false)}, the app reports it with {@link #sendOpen}.
     *
     * @param activity The Activity that received the launch intent.
     * @param callback A {@link BranchReferralInitListener} to receive the params.
     */
    public void requestDeepLinkData(@NonNull Activity activity, @Nullable BranchReferralInitListener callback) {
        Intent intent = activity.getIntent();
        requestLaunchDeepLinkData(intent == null ? null : intent.getData(), activity, callback);
    }

    /** Saves the launch link and, with an Activity, its intent's context, and keeps them and the call's visit on request. */
    void readLaunchLink(@Nullable Uri uri, @Nullable Activity activity, @NonNull RequestDeepLink request) {
        synchronized (heldOpenLock_) {
            request.visit = visit_;
        }
        // Not while an earlier launch's request still waits to send: on a first install it reads the
        // install referrer's link_identifier from prefs at send time.
        if (launchLinkClearOwed_ && (requestQueue_ == null || !requestQueue_.containsDeepLinkOrOpen())) {
            launchLinkClearOwed_ = false;
            prefHelper_.clearLaunchLink();
        }
        if (activity != null) {
            currentActivityReference_ = new WeakReference<>(activity);
        }
        boolean earlierCallSendsLink = earlierCallSendsLaunchLink();
        boolean readsNoNewLink = false;
        // Android rebuilt the screen whose link this call carries, after it was read: not a new tap.
        if (launchScreenObserver_ != null && launchScreenObserver_.takeRebuildCall(uri)) {
            BranchLogger.v("readLaunchLink: " + uri + " is the link of a screen Android rebuilt, not a new tap");
            readsNoNewLink = true;
        } else if (earlierCallSendsLink && (carriesNoLaunchLink(uri, activity) || isSavedUriCallLink(uri, activity))) {
            // A call with no link, or a Uri call with the saved link, while an earlier call still sends the saved
            // link: another call for the same launch, as from a second lifecycle method, a rotation or a splash
            // screen. Neither has an intent marked read to tell it by. Reading it would clear the saved link,
            // which the install referrer may have set.
            BranchLogger.v("readLaunchLink: an earlier call for this launch still sends its link");
            readsNoNewLink = true;
        } else if (uri != null || activity != null) {
            // Only this launch's link: readAndStripParam saves just the fields it finds. An intent read
            // before, as after a rotation, yields none.
            readsNoNewLink = isIntentParamsAlreadyConsumed(activity);
            if (!readsNoNewLink) {
                prefHelper_.clearLaunchLink();
            }
            readAndStripParam(uri, activity);
            if (launchScreenObserver_ != null) {
                launchScreenObserver_.linkRead(uri, activity);
            }
        }
        if (readsNoNewLink && earlierCallSendsLink) {
            BranchLogger.v("readLaunchLink: an earlier call still sends the saved link, so this one sends none");
            request.keepNoLaunchLink();
        } else {
            // Also with no new link: the call that read the saved one may have been cancelled before sending it.
            request.keepLaunchLink();
        }
    }

    // Whether reading the call's link would save nothing: no Uri, and no push link in the screen's intent.
    private boolean carriesNoLaunchLink(@Nullable Uri uri, @Nullable Activity activity) {
        if (uri != null) {
            return false;
        }
        Intent intent = activity == null ? null : activity.getIntent();
        Bundle extras = intent == null ? null : intent.getExtras();
        if (extras == null) {
            return true;
        }
        try {
            Object pushLink = extras.get(Defines.IntentKeys.BranchURI.getKey());
            return pushLink == null || TextUtils.isEmpty(pushLink.toString());
        } catch (Exception e) {
            BranchLogger.d(e.getMessage());
            return true;
        }
    }

    // Whether a Uri call's link is the saved External_Intent_URI, which every clear of the saved link clears.
    private boolean isSavedUriCallLink(@Nullable Uri uri, @Nullable Activity activity) {
        if (uri == null || activity != null) {
            return false;
        }
        String strippedUrl = UniversalResourceAnalyser.getInstance(context_).getStrippedURL(uri.toString());
        return strippedUrl != null && strippedUrl.equals(prefHelper_.getExternalIntentUri());
    }

    // Whether an earlier call's request, which sends the saved launch link, is queued or executing, or its
    // open is kept for sendOpen or held while attribution is off. Also while attribution is off: the level
    // can change before either response, and the held open then stays the earlier call's. A request from an
    // earlier visit counts while it waits, because the saved link it sends isn't cleared until it finishes
    // (launchLinkClearOwed_); its open doesn't, once it is kept.
    private boolean earlierCallSendsLaunchLink() {
        synchronized (heldOpenLock_) {
            if (requestQueue_ != null && requestQueue_.containsDeepLinkOrOpen()) {
                return true;
            }
            for (KeptOpen open : keptOpens_) {
                if (open.visit == visit_) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * Enqueues a launch request, reading the install data and advertising ID first. While attribution is
     * off they are read at opt-in, except the install referrer's link, until the install has its link.
     */
    void enqueueLaunchRequest(@NonNull ServerRequestInitSession request) {
        if (isAttributionOff()) {
            if (request instanceof RequestDeepLink && request.isInstallLaunch()
                    && prefHelper_.getInstallParams().equals(PrefHelper.NO_STRING_VALUE)) {
                readInstallReferrer(request);
            }
            requestQueue_.handleNewRequest(request);
        } else {
            initTasks(request);
        }
    }

    private void initTasks(ServerRequestInitSession request) {
        BranchLogger.v("initTasks " + request);
        BranchLogger.v("Starting initTasks for request: " + request.getClass().getSimpleName());

        if (request.isInstallLaunch()) {
            readInstallReferrer(request);
        }

        request.addProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.GAID_FETCH_WAIT_LOCK);
        BranchLogger.v("Added GAID_FETCH_WAIT_LOCK");
        BranchLogger.v("Added GAID_FETCH_WAIT_LOCK for request");

        deviceInfo_.getSystemObserver().fetchAdId(context_, new SystemObserver.AdsParamsFetchEvents() {
            @Override
            public void onAdsParamsFetchFinished() {
                request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.GAID_FETCH_WAIT_LOCK);
                requestQueue_.unlockProcessWait(ServerRequest.PROCESS_WAIT_LOCK.GAID_FETCH_WAIT_LOCK);
                BranchLogger.v("GAID fetch completed, unlocking wait lock");
            }
        });

        BranchLogger.v("Calling handleNewRequest for request: " + request);
        requestQueue_.handleNewRequest(request);
    }

    private void readInstallReferrer(ServerRequestInitSession request) {
        request.addProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.INSTALL_REFERRER_FETCH_WAIT_LOCK);
        BranchLogger.v("Added INSTALL_REFERRER_FETCH_WAIT_LOCK");
        BranchLogger.v("Added INSTALL_REFERRER_FETCH_WAIT_LOCK for install request");

        deviceInfo_.getSystemObserver().fetchInstallReferrer(context_, new SystemObserver.InstallReferrerFetchEvents() {
            @Override
            public void onInstallReferrersFinished() {
                // The click id this read saved, unless a later call's link has replaced it.
                String referrerClickId = AppStoreReferrer.getInstallationID();
                if (request instanceof RequestDeepLink && referrerClickId.equals(prefHelper_.getLinkClickIdentifier())) {
                    ((RequestDeepLink) request).keepInstallReferrerClickId(referrerClickId);
                }
                request.removeProcessWaitLock(ServerRequest.PROCESS_WAIT_LOCK.INSTALL_REFERRER_FETCH_WAIT_LOCK);
                BranchLogger.v("INSTALL_REFERRER_FETCH_WAIT_LOCK removed");
                BranchLogger.v("Install referrer fetch completed, lock removed");
            }
        });
    }


    private void readAndStripParam(Uri data, Activity activity) {
        BranchLogger.v("Read params uri: " + data);

        // Capture the intent URI and extra for analytics in case started by external intents such as google app search
        extractExternalUriAndIntentExtras(data, activity);
        extractInitialReferrer(activity);

        // if branch link is detected we don't need to look for click ID or app link anymore and can terminate early
        if (extractBranchLinkFromIntentExtra(activity)) return;

        // Check for link click id or app link
        if (!isActivityLaunchedFromHistory(activity)) {
            // if click ID is detected we don't need to look for app link anymore and can terminate early
            if (extractClickID(data, activity)) return;

            // Check if the clicked url is an app link pointing to this app
            extractAppLink(data, activity);
        }
    }


    /**
     * Public API to manually request deep link data for a specific URI.
     * This is coroutine-friendly when called within a LifecycleScope or specialized dispatcher.
     * Each call also sends one open event; while attribution is off, it is sent when the user opts in.
     * With {@code setAutomaticOpenEvents(false)}, the app sends it with {@link #sendOpen}.
     * @param uri The URI (App Link or Scheme) to resolve, or null to look up a deferred deep link;
     *            from Java, pass {@code (Uri) null}.
     * @param callback A {@link BranchReferralInitListener} to receive the params.
     */
    public void requestDeepLinkData(@Nullable Uri uri, @Nullable BranchReferralInitListener callback) {
        requestLaunchDeepLinkData(uri, null, callback);
    }

    private void requestLaunchDeepLinkData(@Nullable Uri uri, @Nullable Activity activity, @Nullable BranchReferralInitListener callback) {
        BranchLogger.d("requestDeepLinkData called for URI: " + uri);
        if (requestQueue_ == null) {
            BranchLogger.e("RequestDeepLink failed: requestQueue_ is null");
            if (callback != null) {
                callback.onInitFinished(null, new BranchError("SDK not initialized", BranchError.ERR_BRANCH_NOT_INSTANTIATED));
            }
            return;
        }
        RequestDeepLink request = new RequestDeepLink(context_, callback, false);
        readLaunchLink(uri, activity, request);
        enqueueLaunchRequest(request);
    }
}
