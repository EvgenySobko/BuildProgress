package dev.buildprogress;

import com.intellij.build.events.FileDownloadEvent;
import com.intellij.build.events.FileDownloadedEvent;
import com.intellij.build.events.ProgressBuildEvent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskId;
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskNotificationEvent;
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskNotificationListener;
import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskType;
import com.intellij.openapi.externalSystem.model.task.event.ExternalSystemBuildEvent;
import com.intellij.openapi.externalSystem.util.ExternalSystemBundle;
import com.intellij.openapi.progress.ProgressModel;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vcs.changes.ChangesViewWorkflowManager;
import com.intellij.openapi.wm.StatusBar;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.openapi.wm.ex.StatusBarEx;
import com.intellij.util.indexing.IndexingBundle;
import com.intellij.vcs.commit.ChangesViewCommitWorkflowHandler;
import com.intellij.vcs.commit.CommitChecksResult;
import com.intellij.vcs.commit.CommitChecksTaskInfo;
import com.intellij.vcs.commit.CommitSessionInfo;
import com.intellij.vcs.commit.CommitWorkflowListener;
import org.jetbrains.plugins.gradle.util.GradleBundle;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@Service(Service.Level.PROJECT)
public final class CommitIndexProgressService implements Disposable {
    record Activity(String label, Integer percent) {}
    record Download(long received, long total) {}

    private static final class SyncState {
        private Activity phase = SYNC;
        private final Map<String, Download> downloads = new HashMap<>();
    }

    private static final Activity COMMIT = new Activity("Commit: analyzing", null);
    private static final Activity SYNC = new Activity("Gradle sync", null);
    private static final Activity SYNC_DOWNLOAD = new Activity("Gradle sync: Downloading dependencies", null);
    private final Project project;
    private final Map<ExternalSystemTaskId, SyncState> syncs = new LinkedHashMap<>();
    private final SyncLabels syncLabels = SyncLabels.load();
    private final IndexLabels indexLabels = IndexLabels.load();
    private final String commitChecksTitle = new CommitChecksTaskInfo().getTitle();
    private ChangesViewCommitWorkflowHandler handler;
    private Disposable binding;
    private CommitSessionInfo checking;
    private volatile boolean disposed;

    public CommitIndexProgressService(Project project) {
        this.project = project;
        project.getMessageBus().connect(this).subscribe(ChangesViewWorkflowManager.TOPIC, this::scheduleBind);
        scheduleBind();
    }

    private void scheduleBind() {
        // Getting the handler can itself create it and publish the same topic.
        ApplicationManager.getApplication().invokeLater(this::bind, ModalityState.any());
    }

    private void bind() {
        if (disposed || project.isDisposed()) return;
        var manager = project.getServiceIfCreated(ChangesViewWorkflowManager.class);
        if (manager == null) return;
        var next = manager.getCommitWorkflowHandler();
        if (handler == next) return;
        var previous = binding;
        binding = null;
        handler = next;
        setChecking(null);
        if (previous != null) Disposer.dispose(previous);
        if (next == null) return;
        Disposable scope = Disposer.newDisposable();
        if (!Disposer.tryRegister(this, scope)) return;
        binding = scope;
        next.getWorkflow().addListener(new CommitWorkflowListener() {
            @Override
            public void beforeCommitChecksStarted(CommitSessionInfo session) {
                inBinding(scope, () -> setChecking(session));
            }

            @Override
            public void beforeCommitChecksEnded(CommitSessionInfo session, CommitChecksResult result) {
                inBinding(scope, () -> {
                    if (checking == session) setChecking(null);
                });
            }

            @Override
            public void executionEnded() {
                inBinding(scope, () -> setChecking(null));
            }
        }, scope);
    }

    private void inBinding(Disposable scope, Runnable action) {
        Runnable run = () -> {
            if (!disposed && !project.isDisposed() && binding == scope) action.run();
        };
        var app = ApplicationManager.getApplication();
        if (app.isDispatchThread()) run.run();
        else app.invokeLater(run, ModalityState.any());
    }

    private void setChecking(CommitSessionInfo session) {
        if (checking == session) return;
        checking = session;
        StatusBar bar = WindowManager.getInstance().getStatusBar(project);
        if (bar != null) bar.updateWidget(BuildProgressService.WIDGET_ID);
    }

    Activity commitProgress() {
        return !disposed && checking != null ? COMMIT : null;
    }

    List<Activity> commitProgress(StatusBarEx statusBar) {
        if (disposed || statusBar != null && statusBar.getProject() != project) return List.of();
        List<Activity> activities = new ArrayList<>();
        if (statusBar != null) {
            for (var task : statusBar.getBackgroundProcessModels()) {
                ProgressModel progress = task.getSecond();
                // Studio's legacy-to-coroutine bridge preserves the title, not the original TaskInfo.
                if (progress.isRunning() && commitChecksTitle.equals(task.getFirst().getTitle())) {
                    activities.add(new Activity(COMMIT.label(), percent(progress)));
                }
            }
        }
        if (activities.isEmpty() && checking != null) activities.add(COMMIT);
        return List.copyOf(activities);
    }

    public static final class SyncNotifications implements ExternalSystemTaskNotificationListener {
        @Override
        public void onStart(ExternalSystemTaskId id) {
            Project project = findProject(id);
            if (project != null) project.getService(CommitIndexProgressService.class).startSync(id);
        }

        @Override
        public void onStatusChange(ExternalSystemTaskNotificationEvent event) {
            if (event instanceof ExternalSystemBuildEvent) {
                var service = existingService(event.getId());
                if (service != null) service.acceptSyncProgress(event);
            }
        }

        @Override
        public void onFailure(ExternalSystemTaskId id, Exception error) {
            onEnd(id);
        }

        @Override
        public void onCancel(ExternalSystemTaskId id) {
            onEnd(id);
        }

        @Override
        public void onEnd(ExternalSystemTaskId id) {
            var service = existingService(id);
            if (service != null) service.endSync(id);
        }

        private static CommitIndexProgressService existingService(ExternalSystemTaskId id) {
            Project project = findProject(id);
            return project == null ? null : project.getServiceIfCreated(CommitIndexProgressService.class);
        }

        private static Project findProject(ExternalSystemTaskId id) {
            if (id.getType() != ExternalSystemTaskType.RESOLVE_PROJECT
                    || !"GRADLE".equals(id.getProjectSystemId().getId())) return null;
            Project project = id.findProject();
            return project == null || project.isDisposed() ? null : project;
        }
    }

    private void startSync(ExternalSystemTaskId id) {
        synchronized (syncs) {
            if (!disposed) syncs.computeIfAbsent(id, key -> new SyncState());
        }
    }

    private void endSync(ExternalSystemTaskId id) {
        synchronized (syncs) {
            syncs.remove(id);
        }
    }

    void acceptSyncProgress(ExternalSystemTaskNotificationEvent event) {
        if (!(event instanceof ExternalSystemBuildEvent external)) return;
        synchronized (syncs) {
            var sync = syncs.get(event.getId());
            if (sync == null) return;
            var buildEvent = external.getBuildEvent();
            if (buildEvent instanceof FileDownloadEvent download) {
                // The path is used only to match this transfer with its completion event.
                sync.downloads.put(download.getDownloadPath(), new Download(download.getProgress(), download.getTotal()));
            } else if (buildEvent instanceof FileDownloadedEvent downloaded) {
                sync.downloads.remove(downloaded.getDownloadPath());
            } else if (buildEvent instanceof ProgressBuildEvent progress) {
                sync.phase = syncLabels.progress(progress, sync.phase);
            }
        }
    }

    List<Activity> syncProgress(StatusBarEx statusBar) {
        if (disposed || statusBar != null && statusBar.getProject() != project) return List.of();
        List<Activity> activities = observedSyncProgress();
        if (!activities.isEmpty() || statusBar == null) return activities;
        activities = new ArrayList<>();
        for (var task : statusBar.getBackgroundProcessModels()) {
            ProgressModel progress = task.getSecond();
            if (!progress.isRunning() || !syncLabels.nativeTitle().matcher(task.getFirst().getTitle()).matches()) continue;
            activities.add(new Activity(SYNC.label(), percent(progress)));
        }
        return List.copyOf(activities);
    }

    private List<Activity> observedSyncProgress() {
        List<Activity> activities = new ArrayList<>();
        synchronized (syncs) {
            for (SyncState sync : syncs.values()) {
                activities.add(sync.downloads.isEmpty() ? sync.phase : downloadProgress(sync.downloads.values()));
            }
        }
        return List.copyOf(activities);
    }

    static Activity downloadProgress(Collection<Download> downloads) {
        if (downloads.isEmpty()) return null;
        int unknown = 0;
        long received = 0;
        long knownTotal = 0;
        long remaining = 0;
        try {
            for (Download download : downloads) {
                long bytes = download.received();
                if (bytes >= 0) received = Math.addExact(received, bytes);
                if (download.total() <= 0 || bytes < 0 || bytes > download.total()) {
                    unknown++;
                    continue;
                }
                knownTotal = Math.addExact(knownTotal, download.total());
                remaining = Math.addExact(remaining, download.total() - bytes);
            }
        } catch (ArithmeticException overflow) {
            return SYNC_DOWNLOAD;
        }
        String size = StringUtil.formatFileSize(received);
        String label = "Gradle sync: Downloads " + size;
        if (unknown == 0) {
            return new Activity(label + " / " + StringUtil.formatFileSize(knownTotal)
                    + " (" + StringUtil.formatFileSize(remaining) + " left, " + downloads.size() + " active)",
                    syncPercent(received, knownTotal));
        }
        String knownRemaining = knownTotal > 0 ? ", " + StringUtil.formatFileSize(remaining) + " left from known sizes" : "";
        return new Activity(label + " received (" + unknown + " unknown size" + knownRemaining + ")", null);
    }

    static Integer syncPercent(long progress, long total) {
        if (total <= 0 || progress < 0 || progress > total) return null;
        int percent = BigInteger.valueOf(progress).multiply(BigInteger.valueOf(100))
                .divide(BigInteger.valueOf(total)).intValue();
        return Math.min(99, percent);
    }

    private record SyncLabels(List<String> phases, Pattern nativeTitle, Map<String, String> aliases) {
        private static final String PROJECT_NAME = "__build_progress_project__";

        static SyncLabels load() {
            String title = ExternalSystemBundle.message("progress.refresh.text", PROJECT_NAME, "Gradle");
            int name = title.indexOf(PROJECT_NAME);
            Pattern nativeTitle = name < 0 ? Pattern.compile("(?!)")
                    : Pattern.compile(Pattern.quote(title.substring(0, name)) + ".+"
                            + Pattern.quote(title.substring(name + PROJECT_NAME.length())));
            String configure = GradleBundle.message("progress.title.configure.build");
            String configureProjects = GradleBundle.message("progress.title.configure.projects");
            String runTask = GradleBundle.message("progress.title.run.task");
            String runTasks = GradleBundle.message("progress.title.run.tasks");
            return new SyncLabels(List.of(
                    configure,
                    configureProjects,
                    GradleBundle.message("progress.title.build.model"),
                    runTask,
                    runTasks,
                    GradleBundle.message("progress.title.build")), nativeTitle,
                    Map.of(configureProjects, configure, runTasks, runTask));
        }

        Activity progress(ProgressBuildEvent progress, Activity current) {
            String unit = progress.getUnit();
            if ("bytes".equals(unit)) return SYNC_DOWNLOAD;
            boolean items = "items".equals(unit);
            if (!items && !"".equals(unit)) return current;
            String message = progress.getMessage();
            for (String phase : phases) {
                // Gradle publishes the localized phase followed by the item name, which may be private.
                if (!message.equals(phase) && !message.startsWith(phase + ": '")
                        && !message.equals(phase + "...")) continue;
                String label = SYNC.label() + ": " + phase;
                Integer percent = items ? syncPercent(progress.getProgress(), progress.getTotal()) : null;
                if (percent == null && current.percent() != null && (!items || progress.getTotal() <= 0)) {
                    // Gradle's legacy notifications use alternate wording for these same phases.
                    String countedPhase = aliases.getOrDefault(phase, phase);
                    if (current.label().startsWith(SYNC.label() + ": " + countedPhase + " (")) return current;
                }
                if (percent != null) label += " (" + progress.getProgress() + "/" + progress.getTotal() + ")";
                return new Activity(label, percent);
            }
            return items ? SYNC : current;
        }
    }

    List<Activity> indexingProgress(StatusBarEx statusBar) {
        if (disposed || statusBar == null || statusBar.getProject() != project) return List.of();
        List<Activity> activities = new ArrayList<>();
        for (var task : statusBar.getBackgroundProcessModels()) {
            ProgressModel progress = task.getSecond();
            if (!progress.isRunning()) continue;
            String label = indexLabels.label(task.getFirst().getTitle(), progress.getText());
            if (label != null) activities.add(new Activity(label, percent(progress)));
        }
        return List.copyOf(activities);
    }

    private static Integer percent(ProgressModel progress) {
        double fraction = progress.getFraction();
        return progress.isIndeterminate() || !Double.isFinite(fraction) || fraction < 0 || fraction > 1
                ? null : Math.min(99, (int) (fraction * 100));
    }

    private record IndexLabels(String scanning, String queue, String updating, String waiting) {
        static IndexLabels load() {
            try {
                return new IndexLabels(IndexingBundle.message("progress.indexing.scanning"),
                        IndexingBundle.message("progress.indexing"), IndexingBundle.message("progress.indexing.updating"),
                        IndexingBundle.message("progress.indexing.waiting.for.scanning.to.complete"));
            } catch (LinkageError ignored) {
                // ponytail: English fallback if this SDK does not expose the localized bundle.
                return new IndexLabels("Scanning files…", "Analyzing project to enable smart features",
                        "Analyzing project…", "Waiting for \"Scanning\" to complete…");
            }
        }

        String label(String title, String text) {
            if (scanning.equals(title)) return "Scanning files";
            // This title also covers other dumb-mode tasks; require a text set by the actual indexer.
            return queue.equals(title) && (updating.equals(text) || waiting.equals(text)) ? "Indexing" : null;
        }
    }

    @Override
    public void dispose() {
        disposed = true;
        synchronized (syncs) {
            syncs.clear();
        }
    }
}
