package io.branch.referral;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadows.ShadowLog;

import java.util.ArrayList;
import java.util.List;

import io.branch.interfaces.IBranchLoggingCallbacks;
import io.branch.referral.validators.IntegrationValidator;

/** In io.branch.referral because it needs the package-private Branch.shutDown(). */
public class IntegrationValidatorTest extends BranchTestBase {

    private final Context context = RuntimeEnvironment.getApplication();

    @Before
    @Override
    public void setUpBase() {
        super.setUpBase();
        Branch.shutDown();
        ShadowLog.clear();
        BranchLogger.setLoggerCallback(null);
        BranchLogger.setLoggingLevel(BranchLogger.BranchLogLevel.DEBUG);
    }

    @After
    @Override
    public void tearDownBase() {
        super.tearDownBase();
        Branch.shutDown();
        BranchLogger.setLoggerCallback(null);
        BranchLogger.setLoggingLevel(BranchLogger.BranchLogLevel.DEBUG);
    }

    @Test
    public void validate_beforeInitialize_doesNotThrow() {
        IntegrationValidator.validate(context);
    }

    @Test
    public void validate_beforeInitialize_logsBranchNotInitialisedNotDashboardConfig() {
        IntegrationValidator.validate(context);

        boolean sawNotInitialised = false;
        boolean sawDashboardConfig = false;
        for (ShadowLog.LogItem item : ShadowLog.getLogs()) {
            if (item.msg == null) continue;
            if (item.msg.contains("Branch is not initialised")) {
                sawNotInitialised = true;
            }
            if (item.msg.contains("Unable to read Dashboard config")) {
                sawDashboardConfig = true;
            }
        }

        assertTrue("expected the 'Branch not initialised' diagnostic", sawNotInitialised);
        assertFalse("must not fall through to the dashboard-config diagnostic", sawDashboardConfig);
    }

    @Test
    public void validate_chainsToPreviousLoggerCallback_insteadOfReplacingIt() {
        final List<String> previousCallbackMessages = new ArrayList<>();
        BranchLogger.setLoggerCallback(new IBranchLoggingCallbacks() {
            @Override
            public void onBranchLog(String logMessage, String severityConstantName) {
                previousCallbackMessages.add(logMessage);
            }
        });

        IntegrationValidator.validate(context);
        BranchLogger.d("post-validate marker message");

        assertTrue(
                "validate() must chain to the previously configured logger callback, not replace it",
                previousCallbackMessages.contains("post-validate marker message"));
        assertTrue(
                "the validator's own StringBuilder sink must still receive the message too",
                IntegrationValidator.getLogs().contains("post-validate marker message"));
    }

    @Test
    public void validate_calledTwice_capturesEachLogLineOnce() {
        IntegrationValidator.validate(context);
        IntegrationValidator.validate(context);
        BranchLogger.d("repeat-validate marker");

        String logs = IntegrationValidator.getLogs();
        assertEquals(1, logs.split("repeat-validate marker", -1).length - 1);
    }

    @Test
    public void validate_doesNotLowerAnAlreadyConfiguredVerboseLevel() {
        BranchLogger.setLoggingLevel(BranchLogger.BranchLogLevel.VERBOSE);

        IntegrationValidator.validate(context);

        assertEquals(BranchLogger.BranchLogLevel.VERBOSE, BranchLogger.getLoggingLevel());
    }

    @Test
    public void validate_raisesLevelToDebugWhenBelowDebug() {
        BranchLogger.setLoggingLevel(BranchLogger.BranchLogLevel.ERROR);

        IntegrationValidator.validate(context);

        assertEquals(BranchLogger.BranchLogLevel.DEBUG, BranchLogger.getLoggingLevel());
    }
}
