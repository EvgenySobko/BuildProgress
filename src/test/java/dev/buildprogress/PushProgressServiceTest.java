package dev.buildprogress;

import git4idea.push.GitPushRepoResult.Type;
import org.junit.Test;

import static dev.buildprogress.PushProgressService.*;
import static dev.buildprogress.PushProgressService.DetektMarker.*;
import static org.junit.Assert.*;

public class PushProgressServiceTest {
    @Test
    public void distinguishesRunningDetektFromSkippingIt() {
        assertEquals(STARTED, detektMarker("Running detekt check on changed files..."));
        assertEquals(FINISHED, detektMarker("✓ Detekt succeeded!"));
        assertEquals(NONE, detektMarker("Skipping pre-push detekt hook (detektGitHookMode=pre-commit)"));
        assertEquals(NONE, detektMarker("Writing objects: 50% (4/8)"));
    }

    @Test
    public void onlyReportsMeasuredTransferAndReservesOneHundredForTheOutcome() {
        assertNull(transferPercent(true, 0.5));
        assertNull(transferPercent(false, 0.0));
        assertNull(transferPercent(false, Double.NaN));
        assertEquals(Integer.valueOf(50), transferPercent(false, 0.5));
        assertEquals(Integer.valueOf(99), transferPercent(false, 1.0));
    }

    @Test
    public void recognizesPushCommandWithOrWithoutGitProgress() {
        String console = "12:34:56.789: [/tmp/client] git -c core.quotepath=false ";
        assertTrue(startsPushCommand(console + "push --progress --porcelain origin HEAD:refs/heads/topic"));
        assertTrue(startsPushCommand(console + "push --porcelain origin HEAD:refs/heads/topic"));
        assertFalse(startsPushCommand(console + "fetch --progress --porcelain origin"));
        assertFalse(startsPushCommand(console + "push --progress origin --porcelain"));
    }

    @Test
    public void distinguishesConfirmedPushFromRejectedAndFailedRefs() {
        assertTrue(successful(Type.NEW_BRANCH));
        assertTrue(successful(Type.UP_TO_DATE));
        assertFalse(successful(Type.REJECTED_NO_FF));
        assertFalse(successful(Type.ERROR));
        assertFalse(successful(Type.NOT_PUSHED));
    }
}
