package dev.buildprogress;

import dev.buildprogress.CommitIndexProgressService.Download;
import org.junit.Test;

import java.util.List;

import static dev.buildprogress.CommitIndexProgressService.downloadProgress;
import static dev.buildprogress.CommitIndexProgressService.syncPercent;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class GradleSyncProgressTest {
    @Test
    public void reportsPhaseProgressWithoutClaimingSyncCompletion() {
        assertEquals(Integer.valueOf(0), syncPercent(0, 8));
        assertEquals(Integer.valueOf(50), syncPercent(4, 8));
        assertEquals(Integer.valueOf(99), syncPercent(8, 8));
        assertEquals(Integer.valueOf(50), syncPercent(Long.MAX_VALUE / 2 + 1, Long.MAX_VALUE));
    }

    @Test
    public void keepsUnknownOrInvalidPhaseCountsIndeterminate() {
        assertNull(syncPercent(0, 0));
        assertNull(syncPercent(0, -1));
        assertNull(syncPercent(-1, 8));
        assertNull(syncPercent(9, 8));
    }

    @Test
    public void addsDownloadBytesAcrossFilesWithoutGuessingUnknownSizes() {
        var known = new Download(100, 200);
        var active = downloadProgress(List.of(known, new Download(100, 600)));
        assertEquals(Integer.valueOf(25), active.percent());
        assertTrue(active.label().contains("600 B left, 2 active"));

        var mixed = downloadProgress(List.of(known, new Download(50, -1)));
        assertNull(mixed.percent());
        assertTrue(mixed.label().contains("150 B received"));
        assertTrue(mixed.label().contains("1 unknown size, 100 B left from known sizes"));
        assertNull(downloadProgress(List.of()));
    }
}
