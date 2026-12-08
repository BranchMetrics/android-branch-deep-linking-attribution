package io.branch.referral;

import android.content.Intent;
import android.net.Uri;

import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ConcurrentModificationException;

import io.branch.referral.test.mock.MockActivity;

/**
 * When another thread changes the Intent's extras while Branch writes "branch_used", the write throws.
 * Branch must not crash, and must still treat that Intent as handled on later resumes.
 */
@RunWith(AndroidJUnit4.class)
public class IntentMarkerWriteFailureTest extends BranchTest {
    private static final String APP_LINK = "https://branch-test.app.link/intent-marker";
    private static final String BRANCH_USED = Defines.IntentKeys.BranchLinkUsed.getKey();

    // Throws on the "branch_used" write, as ArrayMap does when another thread changes the extras mid-write.
    private static class CollidingIntent extends Intent {
        CollidingIntent(String action, Uri uri) {
            super(action, uri);
        }

        @Override
        public Intent putExtra(String name, boolean value) {
            if (BRANCH_USED.equals(name)) {
                throw new ConcurrentModificationException();
            }
            return super.putExtra(name, value);
        }
    }

    private PrefHelper prefHelper;
    private Intent launchIntent;

    @Before
    public void initBranch() {
        initBranchInstance();
        prefHelper = PrefHelper.getInstance(getTestContext());
        activityScenario.onActivity(new ActivityScenario.ActivityAction<MockActivity>() {
            @Override
            public void perform(MockActivity activity) {
                launchIntent = activity.getIntent();
            }
        });
    }

    // ActivityScenario finds its Activity by the launch Intent, so put it back before BranchTest closes the scenario.
    @After
    public void restoreLaunchIntent() {
        activityScenario.onActivity(new ActivityScenario.ActivityAction<MockActivity>() {
            @Override
            public void perform(MockActivity activity) {
                activity.setIntent(launchIntent);
            }
        });
    }

    // Runs Branch's resume handling for the given Intent, as onActivityResumed does before the session is initialized.
    private void resumeWith(final Intent intent) {
        activityScenario.onActivity(new ActivityScenario.ActivityAction<MockActivity>() {
            @Override
            public void perform(MockActivity activity) {
                branch.setInitState(Branch.SessionState.UNINITIALISED);
                prefHelper.setAppLink(PrefHelper.NO_STRING_VALUE);
                activity.setIntent(intent);
                branch.onIntentReady(activity);
            }
        });
    }

    @Test
    public void failedMarkerWriteDoesNotCrashAndStillReadsTheLink() {
        resumeWith(new CollidingIntent(Intent.ACTION_VIEW, Uri.parse(APP_LINK)));

        Assert.assertEquals(APP_LINK, prefHelper.getAppLink());
    }

    @Test
    public void failedMarkerWriteIsNotReadAgainOnNextResume() {
        Intent intent = new CollidingIntent(Intent.ACTION_VIEW, Uri.parse(APP_LINK));
        resumeWith(intent);
        Assert.assertEquals(APP_LINK, prefHelper.getAppLink());

        // Same Intent object, as after background -> foreground.
        resumeWith(intent);

        Assert.assertEquals(PrefHelper.NO_STRING_VALUE, prefHelper.getAppLink());
    }

    @Test
    public void newIntentAfterFailedMarkerWriteIsRead() {
        resumeWith(new CollidingIntent(Intent.ACTION_VIEW, Uri.parse(APP_LINK)));

        Intent newIntent = new Intent(Intent.ACTION_VIEW, Uri.parse(APP_LINK));
        resumeWith(newIntent);

        Assert.assertEquals(APP_LINK, prefHelper.getAppLink());
        Assert.assertTrue(newIntent.getBooleanExtra(BRANCH_USED, false));
    }

    @Test
    public void successfulMarkerWriteStillAddsBranchUsed() {
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(APP_LINK));
        resumeWith(intent);

        Assert.assertEquals(APP_LINK, prefHelper.getAppLink());
        Assert.assertTrue(intent.getBooleanExtra(BRANCH_USED, false));

        resumeWith(intent);

        Assert.assertEquals(PrefHelper.NO_STRING_VALUE, prefHelper.getAppLink());
    }
}
