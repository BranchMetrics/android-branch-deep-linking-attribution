package io.branch.referral;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.UUID;

import io.branch.indexing.BranchUniversalObject;

@RunWith(AndroidJUnit4.class)
public class CustomVendorIdTests extends BranchTest {
    private static final String META_ANON_ID = "XZ6f1c2a3e-1111-4222-8333-944455556666";
    private static final String STORED_UUID = "70831425-43f3-4534-ab8e-41d6f326a022";
    private static final String CUSTOM_VENDOR_ID_KEY = Defines.Jsonkey.CustomVendorId.getKey();
    private static final String ANON_ID_KEY = Defines.Jsonkey.AnonID.getKey();

    private PrefHelper prefHelper;

    private void init() {
        TestFbSdkAppEventsLogger.reset();
        initBranchInstance(TEST_KEY);
        DeviceInfo.getInstance().fbSdkLoggerClassName = TestFbSdkAppEventsLogger.class.getName();
        prefHelper = PrefHelper.getInstance(getTestContext());
    }

    @After
    public void resetStub() {
        TestFbSdkAppEventsLogger.reset();
    }

    private static JSONObject sentPost(ServerRequest request) {
        request.doFinalUpdateOnBackgroundThread();
        return request.getPost();
    }

    private JSONObject installPost() {
        return sentPost(new ServerRequestRegisterInstall(getTestContext(), null, false));
    }

    private JSONObject openPost() {
        return sentPost(new ServerRequestRegisterOpen(getTestContext(), null, false));
    }

    private JSONObject eventUserData() throws Exception {
        ServerRequest event = new ServerRequestLogEvent(getTestContext(), Defines.RequestPath.TrackStandardEvent,
                "PURCHASE", new HashMap<String, Object>(), new JSONObject(), new JSONObject(), new ArrayList<BranchUniversalObject>());
        return sentPost(event).getJSONObject(Defines.Jsonkey.UserData.getKey());
    }

    @Test
    public void testIsUuid() {
        init();
        String id = SystemObserver.getCustomVendorId(getTestContext());
        Assert.assertEquals(id, UUID.fromString(id).toString());
        Assert.assertEquals(id, prefHelper.getCustomVendorId());
    }

    @Test
    public void testStableAcrossCallsAndLaunches() {
        init();
        String id = SystemObserver.getCustomVendorId(getTestContext());
        Assert.assertEquals(id, SystemObserver.getCustomVendorId(getTestContext()));

        // Simulate a relaunch: new singletons, same SharedPreferences.
        activityScenario.close();
        branch.setInitState(Branch.SessionState.UNINITIALISED);
        Branch.shutDown();
        branch = null;
        init();
        Assert.assertEquals(id, SystemObserver.getCustomVendorId(getTestContext()));
    }

    @Test
    public void testStoredValueKeptOnUpgrade() throws Exception {
        // An app upgrading from 5.21.x or earlier starts with the value that version stored, under the same Branch key.
        SharedPreferences prefs = getTestContext().getSharedPreferences("branch_referral_shared_pref", Context.MODE_PRIVATE);
        prefs.edit()
                .putString("bnc_branch_key", TEST_KEY)
                .putString(PrefHelper.KEY_ANON_ID, STORED_UUID)
                .commit();

        init();
        Assert.assertEquals(STORED_UUID, prefs.getString(PrefHelper.KEY_ANON_ID, null));
        Assert.assertEquals(STORED_UUID, installPost().getString(CUSTOM_VENDOR_ID_KEY));
        Assert.assertEquals(STORED_UUID, eventUserData().getString(CUSTOM_VENDOR_ID_KEY));
    }

    @Test
    public void testSentOnV1AndV2() throws Exception {
        init();
        String id = SystemObserver.getCustomVendorId(getTestContext());

        JSONObject install = installPost();
        Assert.assertEquals(id, install.getString(CUSTOM_VENDOR_ID_KEY));
        Assert.assertEquals(id, openPost().getString(CUSTOM_VENDOR_ID_KEY));

        JSONObject userData = eventUserData();
        Assert.assertEquals(id, userData.getString(CUSTOM_VENDOR_ID_KEY));
    }

    @Test
    public void testOmittedOnlyAtAttributionLevelNone() throws Exception {
        init();
        String id = SystemObserver.getCustomVendorId(getTestContext());

        for (Defines.BranchAttributionLevel level : Defines.BranchAttributionLevel.values()) {
            prefHelper.setConsumerProtectionAttributionLevel(level);
            String expected = level == Defines.BranchAttributionLevel.NONE ? null : id;
            Assert.assertEquals(level.toString(), expected, installPost().optString(CUSTOM_VENDOR_ID_KEY, null));
            Assert.assertEquals(level.toString(), expected, openPost().optString(CUSTOM_VENDOR_ID_KEY, null));
            Assert.assertEquals(level.toString(), expected, eventUserData().optString(CUSTOM_VENDOR_ID_KEY, null));
        }
        // The stored value is kept at NONE.
        Assert.assertEquals(id, prefHelper.getCustomVendorId());
    }

    @Test
    public void testNonUuidStoredValueIsReplaced() throws Exception {
        // Before 5.22.0 apps could store any value with PrefHelper.setAnonID.
        init();
        prefHelper.setCustomVendorId("XZ1234-APP-SUPPLIED");

        String id = installPost().getString(CUSTOM_VENDOR_ID_KEY);
        Assert.assertEquals(id, UUID.fromString(id).toString());
        Assert.assertEquals(id, prefHelper.getCustomVendorId());
    }

    @Test
    public void testIndependentOfMetaAnonId() throws Exception {
        init();
        String id = SystemObserver.getCustomVendorId(getTestContext());

        TestFbSdkAppEventsLogger.anonymousAppDeviceGUID = META_ANON_ID;
        JSONObject install = installPost();
        Assert.assertEquals(id, install.getString(CUSTOM_VENDOR_ID_KEY));
        Assert.assertEquals(META_ANON_ID, install.getString(ANON_ID_KEY));
        JSONObject userData = eventUserData();
        Assert.assertEquals(id, userData.getString(CUSTOM_VENDOR_ID_KEY));
        Assert.assertEquals(META_ANON_ID, userData.getString(ANON_ID_KEY));

        TestFbSdkAppEventsLogger.reset();
        DeviceInfo nextLaunch = new DeviceInfo(getTestContext());
        nextLaunch.fbSdkLoggerClassName = TestFbSdkAppEventsLogger.class.getName();
        Assert.assertNull(nextLaunch.fbSdkAnonId());
        Assert.assertEquals(id, SystemObserver.getCustomVendorId(getTestContext()));
    }

    @Test
    public void testNotSentOnLinkCreation() throws Exception {
        init();
        JSONObject post = sentPost(new ServerRequestCreateUrl(Defines.RequestPath.GetURL, new JSONObject(), getTestContext()));
        Assert.assertFalse(post.has(CUSTOM_VENDOR_ID_KEY));
    }

    @Test
    public void testClearedAndOmittedWhenTrackingDisabled() throws Exception {
        init();
        String id = SystemObserver.getCustomVendorId(getTestContext());

        Branch.getInstance().disableTracking(true);
        Assert.assertEquals(PrefHelper.NO_STRING_VALUE, prefHelper.getCustomVendorId());
        Assert.assertFalse(installPost().has(CUSTOM_VENDOR_ID_KEY));
        Assert.assertFalse(openPost().has(CUSTOM_VENDOR_ID_KEY));
        Assert.assertFalse(eventUserData().has(CUSTOM_VENDOR_ID_KEY));
        // Building requests while tracking is disabled does not generate a new value.
        Assert.assertEquals(PrefHelper.NO_STRING_VALUE, prefHelper.getCustomVendorId());

        // Once tracking is back on, a new value is generated.
        prefHelper.setBool(PrefHelper.KEY_TRACKING_STATE, false);
        String next = installPost().getString(CUSTOM_VENDOR_ID_KEY);
        Assert.assertNotEquals(id, next);
        Assert.assertEquals(next, UUID.fromString(next).toString());
    }
}
