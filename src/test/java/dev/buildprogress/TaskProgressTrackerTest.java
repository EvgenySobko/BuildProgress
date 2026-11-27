package dev.buildprogress;

import org.gradle.tooling.events.OperationDescriptor;
import org.gradle.tooling.events.PluginIdentifier;
import org.gradle.tooling.events.lifecycle.BuildPhaseOperationDescriptor;
import org.gradle.tooling.events.lifecycle.BuildPhaseStartEvent;
import org.gradle.tooling.events.task.TaskFinishEvent;
import org.gradle.tooling.events.task.TaskOperationDescriptor;
import org.gradle.tooling.events.task.TaskOperationResult;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static dev.buildprogress.TaskProgressTracker.State.*;
import static org.junit.Assert.*;

public class TaskProgressTrackerTest {
    @Test
    public void ignoresPreparationAndUsesWorkCountsAcrossBuilds() {
        var tracker = tracker();
        tracker.statusChanged(phase("RUN_WORK", 50));
        tracker.statusChanged(task(":buildSrc:compileJava"));
        assertEquals(new TaskProgressTracker.Snapshot(PREPARING, 0, 0, null), tracker.snapshot());

        var main = phase("RUN_MAIN_TASKS", 999);
        tracker.statusChanged(main);
        assertNull(tracker.snapshot().percent());
        tracker.statusChanged(phase("RUN_WORK", 2));
        tracker.statusChanged(task(":app:compileJava"));
        assertEquals(new TaskProgressTracker.Snapshot(RUNNING, 1, 2, 50), tracker.snapshot());

        tracker.statusChanged(phase("RUN_WORK", 2));
        assertEquals(new TaskProgressTracker.Snapshot(RUNNING, 1, 4, 25), tracker.snapshot());
        tracker.statusChanged(main);
        assertEquals(1, tracker.snapshot().completed());
    }

    @Test
    public void deduplicatesDescriptorsWithoutCollapsingEqualTaskPaths() {
        var tracker = tracker();
        tracker.statusChanged(phase("RUN_MAIN_TASKS", 0));
        var work = phase("RUN_WORK", 2);
        tracker.statusChanged(work);
        tracker.statusChanged(work);
        var task = task(":compileJava");
        tracker.statusChanged(task);
        tracker.statusChanged(task);
        assertEquals(new TaskProgressTracker.Snapshot(RUNNING, 1, 2, 50), tracker.snapshot());

        // Included builds can have equal task paths but distinct operation identities.
        tracker.statusChanged(task(":compileJava"));
        assertEquals(new TaskProgressTracker.Snapshot(RUNNING, 2, 2, 99), tracker.snapshot());
    }

    @Test
    public void missingZeroNegativeOverflowAndInsufficientTotalsStayIndeterminate() {
        for (int[] counts : new int[][] {{}, {0}, {-1, 2}, {Integer.MAX_VALUE, 1}, {1}}) {
            var tracker = tracker();
            tracker.statusChanged(phase("RUN_MAIN_TASKS", 0));
            for (int count : counts) tracker.statusChanged(phase("RUN_WORK", count));
            tracker.statusChanged(task(":one"));
            tracker.statusChanged(task(":two"));
            assertNull(tracker.snapshot().percent());
        }
    }

    @Test
    public void failureAndCancellationNeverShowOneHundredAndIgnoreLateEvents() {
        for (var outcome : new TaskProgressTracker.State[] {FAILED, CANCELLED}) {
            var tracker = tracker();
            tracker.statusChanged(phase("RUN_MAIN_TASKS", 0));
            tracker.statusChanged(phase("RUN_WORK", 1));
            tracker.statusChanged(task(":compile"));
            tracker.finish(outcome);
            var terminal = new TaskProgressTracker.Snapshot(outcome, 1, 1, 99);
            assertEquals(terminal, tracker.snapshot());
            tracker.statusChanged(task(":late"));
            tracker.finish(SUCCEEDED);
            assertEquals(terminal, tracker.snapshot());
        }
    }

    @Test
    public void successPublishesOneHundredOnceAndIgnoresLateEvents() {
        var changes = new ArrayList<TaskProgressTracker.Snapshot>();
        var tracker = new TaskProgressTracker(changes::add);
        tracker.finish(SUCCEEDED);
        tracker.statusChanged(phase("RUN_MAIN_TASKS", 0));
        tracker.statusChanged(task(":late"));
        tracker.finish(FAILED);
        assertEquals(new TaskProgressTracker.Snapshot(SUCCEEDED, 0, 0, 100), tracker.snapshot());
        assertEquals(1, changes.size());
    }

    @Test
    public void publishesChangesOutsideTheTrackerLock() {
        var reference = new AtomicReference<TaskProgressTracker>();
        var changes = new ArrayList<TaskProgressTracker.Snapshot>();
        var tracker = new TaskProgressTracker(snapshot -> {
            assertFalse(Thread.holdsLock(reference.get()));
            changes.add(snapshot);
        });
        reference.set(tracker);
        tracker.statusChanged(phase("RUN_MAIN_TASKS", 0));
        tracker.statusChanged(phase("RUN_WORK", 1));
        tracker.statusChanged(task(":compile"));
        tracker.finish(SUCCEEDED);
        assertEquals(4, changes.size());
    }

    private static TaskProgressTracker tracker() {
        return new TaskProgressTracker(snapshot -> { });
    }

    // Native TASK + BUILD_PHASE subscriptions do not expose descriptor parents.
    private record Phase(String getBuildPhase, int getBuildItemsCount)
            implements BuildPhaseOperationDescriptor {
        public String getName() { return getBuildPhase; }
        public String getDisplayName() { return getName(); }
        public OperationDescriptor getParent() { return null; }
    }

    private record PhaseStart(BuildPhaseOperationDescriptor getDescriptor) implements BuildPhaseStartEvent {
        public long getEventTime() { return 0; }
        public String getDisplayName() { return getDescriptor.getDisplayName(); }
    }

    private record Task(String getTaskPath) implements TaskOperationDescriptor {
        public String getName() { return getTaskPath; }
        public String getDisplayName() { return getName(); }
        public OperationDescriptor getParent() { return null; }
        public Set<? extends OperationDescriptor> getDependencies() { return Set.of(); }
        public PluginIdentifier getOriginPlugin() { return null; }
    }

    private record TaskFinish(TaskOperationDescriptor getDescriptor) implements TaskFinishEvent {
        public long getEventTime() { return 0; }
        public String getDisplayName() { return getDescriptor.getDisplayName(); }
        public TaskOperationResult getResult() { return null; }
    }

    private static PhaseStart phase(String name, int count) {
        return new PhaseStart(new Phase(name, count));
    }

    private static TaskFinish task(String path) {
        return new TaskFinish(new Task(path));
    }
}
