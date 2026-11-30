package dev.buildprogress;

import com.intellij.build.BuildViewManager;
import com.intellij.build.events.FinishBuildEvent;
import com.intellij.build.events.SkippedResult;
import com.intellij.build.events.SuccessResult;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskId;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.StatusBar;
import com.intellij.openapi.wm.WindowManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@Service(Service.Level.PROJECT)
public final class BuildProgressService implements Disposable {
    public static final String WIDGET_ID = "BuildProgress";

    private final Project project;
    private final Map<ExternalSystemTaskId, TaskProgressTracker> active = new LinkedHashMap<>();
    private final AtomicBoolean refreshPending = new AtomicBoolean();
    private TaskProgressTracker latestStarted;
    private TaskProgressTracker.Snapshot retained;
    private volatile boolean disposed;

    public BuildProgressService(Project project) {
        this.project = project;
        project.getService(BuildViewManager.class).addListener((buildId, event) -> {
            if (buildId instanceof ExternalSystemTaskId id && event instanceof FinishBuildEvent finish) {
                TaskProgressTracker.State outcome = TaskProgressTracker.State.FAILED;
                if (finish.getResult() instanceof SuccessResult) {
                    outcome = TaskProgressTracker.State.SUCCEEDED;
                } else if (finish.getResult() instanceof SkippedResult
                        && "cancelled".equalsIgnoreCase(finish.getMessage())) {
                    // Android Studio's build invoker emits this pair specifically from onCancel.
                    outcome = TaskProgressTracker.State.CANCELLED;
                }
                finish(id, outcome);
            }
        }, this);
    }

    public TaskProgressTracker begin(ExternalSystemTaskId id) {
        TaskProgressTracker tracker;
        synchronized (active) {
            tracker = active.get(id);
            if (tracker != null) return tracker;
            tracker = new TaskProgressTracker(ignored -> refresh());
            if (disposed) return tracker;
            active.put(id, tracker);
            latestStarted = tracker;
            retained = null;
        }
        refresh();
        return tracker;
    }

    public List<TaskProgressTracker.Snapshot> activeSnapshots() {
        synchronized (active) {
            return active.values().stream().map(TaskProgressTracker::snapshot).toList();
        }
    }

    public TaskProgressTracker.Snapshot snapshot() {
        synchronized (active) {
            TaskProgressTracker newestActive = null;
            for (TaskProgressTracker tracker : active.values()) newestActive = tracker;
            return newestActive == null ? retained : newestActive.snapshot();
        }
    }

    private void finish(ExternalSystemTaskId id, TaskProgressTracker.State outcome) {
        TaskProgressTracker tracker;
        synchronized (active) {
            tracker = active.get(id);
        }
        if (tracker == null) return;
        tracker.finish(outcome);
        synchronized (active) {
            active.remove(id, tracker);
            if (latestStarted == tracker) {
                retained = tracker.snapshot();
                latestStarted = null;
            }
        }
        refresh();
    }

    private void refresh() {
        if (disposed || project.isDisposed() || !refreshPending.compareAndSet(false, true)) return;
        ApplicationManager.getApplication().invokeLater(() -> {
            refreshPending.set(false);
            if (disposed || project.isDisposed()) return;
            StatusBar statusBar = WindowManager.getInstance().getStatusBar(project);
            if (statusBar != null) statusBar.updateWidget(WIDGET_ID);
        });
    }

    @Override
    public void dispose() {
        synchronized (active) {
            disposed = true;
            active.clear();
            latestStarted = null;
            retained = null;
        }
    }
}
