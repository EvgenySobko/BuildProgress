package dev.buildprogress;

import com.intellij.execution.filters.ConsoleDependentInputFilterProvider;
import com.intellij.execution.filters.InputFilter;
import com.intellij.execution.ui.ConsoleView;
import com.intellij.execution.ui.ConsoleViewContentType;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.ProgressManagerListener;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Pair;
import com.intellij.psi.search.GlobalSearchScope;
import git4idea.push.GitPushListener;
import git4idea.push.GitPushRepoResult;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

@Service(Service.Level.PROJECT)
public final class PushProgressService implements Disposable {
    private static final String PUSH_DIALOG = "com.intellij.dvcs.push.ui.VcsPushDialog";
    private static final String VCS_CONSOLE = "com.intellij.vcs.console.VcsConsoleView";

    private final Map<Task, Invocation> invocations = new IdentityHashMap<>();
    private long latestStarted;
    private String retained;
    private boolean disposed;

    public PushProgressService(Project project) {
        project.getMessageBus().connect(this).subscribe(GitPushListener.getTOPIC(),
                (repository, result) -> recordResult(
                        ProgressManager.getInstance().getProgressIndicator(), result.getType()));
    }

    private void start(Task task, ProgressIndicator indicator, boolean push) {
        synchronized (invocations) {
            if (disposed || invocations.containsKey(task)) return;
            // VCS console output has no command ID. Clear Detekt attribution on overlap.
            if (push) {
                for (Invocation active : invocations.values()) {
                    if (!active.detekt) continue;
                    active.detekt = false;
                    active.resetProgress();
                }
            }
            invocations.put(task, new Invocation(indicator, push, ++latestStarted));
            retained = null;
        }
    }

    private void finish(Task task) {
        synchronized (invocations) {
            Invocation invocation = invocations.remove(task);
            if (invocation == null) return;
            if (invocation.sequence == latestStarted) {
                if (invocation.indicator.isCanceled()) retained = "Push: cancelled";
                else if (invocation.push) {
                    retained = invocation.failed ? "Push: failed"
                            : invocation.sawResult ? "Push: 100%" : "Push: result unavailable";
                }
            }
        }
    }

    private void recordResult(ProgressIndicator indicator, GitPushRepoResult.Type result) {
        synchronized (invocations) {
            Invocation matched = matchPush(indicator);
            if (matched != null) {
                matched.sawResult = true;
                matched.failed |= !successful(result);
            }
        }
    }

    private void startCommand(ProgressIndicator indicator) {
        synchronized (invocations) {
            Invocation matched = matchPush(indicator);
            if (matched == null) return;
            matched.detekt = false;
            matched.resetProgress();
        }
    }

    // Call with invocations locked. Do not fall back to an unrelated task or shared indicator.
    private Invocation matchPush(ProgressIndicator indicator) {
        Invocation matched = null;
        for (Invocation active : invocations.values()) {
            if (!active.push || active.indicator != indicator) continue;
            if (matched != null) return null;
            matched = active;
        }
        return matched;
    }

    private void handleMarker(DetektMarker marker) {
        synchronized (invocations) {
            Invocation matched = null;
            for (Invocation active : invocations.values()) {
                if (!active.push) continue;
                if (matched != null) return;
                matched = active;
            }
            boolean detekt = marker == DetektMarker.STARTED;
            if (matched == null || matched.detekt == detekt) return;
            matched.detekt = detekt;
            matched.resetProgress();
        }
    }

    record Activity(String label, @Nullable Integer percent) { }

    @NotNull List<Activity> activeProgress() {
        synchronized (invocations) {
            return invocations.values().stream()
                    .sorted(Comparator.comparingLong(active -> active.sequence))
                    .map(active -> {
                        if (!active.push) return new Activity("Push: checking commits", null);
                        if (active.detekt) return new Activity("Push: Detekt", null);
                        Integer percent = active.transferProgress();
                        return new Activity(percent == null ? "Push: running Git" : "Push: sending", percent);
                    }).toList();
        }
    }

    @Nullable String lastOutcome() {
        synchronized (invocations) {
            return retained;
        }
    }

    static boolean successful(GitPushRepoResult.Type type) {
        return switch (type) {
            case SUCCESS, NEW_BRANCH, UP_TO_DATE, FORCED -> true;
            default -> false;
        };
    }

    static Integer transferPercent(boolean indeterminate, double fraction) {
        if (indeterminate || !Double.isFinite(fraction) || fraction <= 0 || fraction > 1) return null;
        return Math.min(99, (int) (fraction * 100));
    }

    static boolean startsPushCommand(String line) {
        return line.contains(" push --progress --porcelain ") || line.contains(" push --porcelain ");
    }

    enum DetektMarker { STARTED, FINISHED, NONE }

    static DetektMarker detektMarker(String line) {
        return switch (line.strip()) {
            case "Running detekt check on changed files..." -> DetektMarker.STARTED;
            case "✓ Detekt succeeded!" -> DetektMarker.FINISHED;
            default -> DetektMarker.NONE;
        };
    }

    @Override
    public void dispose() {
        synchronized (invocations) {
            disposed = true;
            invocations.clear();
        }
    }

    private static final class Invocation {
        final ProgressIndicator indicator;
        final boolean push;
        final long sequence;
        boolean detekt;
        boolean sawResult;
        boolean failed;
        double previousFraction;
        int previousTextHash;

        Invocation(ProgressIndicator indicator, boolean push, long sequence) {
            this.indicator = indicator;
            this.push = push;
            this.sequence = sequence;
            if (push) resetProgress();
        }

        void resetProgress() {
            // Studio reuses one indicator across repositories. Do not show the previous command's sample.
            previousFraction = indicator.getFraction();
            previousTextHash = textHash();
        }

        Integer transferProgress() {
            double fraction = indicator.getFraction();
            if (Double.compare(fraction, previousFraction) == 0 && textHash() == previousTextHash) return null;
            return transferPercent(indicator.isIndeterminate(), fraction);
        }

        private int textHash() {
            String text = indicator.getText2();
            return text == null ? 0 : text.hashCode();
        }
    }

    public static final class TaskListener implements ProgressManagerListener {
        @Override
        public void beforeTaskStart(Task task, ProgressIndicator indicator) {
            Project project = task.getProject();
            if (project == null || project.isDisposed()) return;
            String name = task.getClass().getName();
            // ponytail: bound to Studio 262's Push dialog tasks; recheck these names for SDK upgrades.
            boolean push = name.equals(PUSH_DIALOG + "$1") && task instanceof Task.Backgroundable;
            boolean checks = name.equals(PUSH_DIALOG + "$2") && task instanceof Task.Modal;
            if (push || checks) project.getService(PushProgressService.class).start(task, indicator, push);
        }

        @Override
        public void afterTaskFinished(Task task) {
            Project project = task.getProject();
            if (project == null || project.isDisposed()) return;
            PushProgressService service = project.getServiceIfCreated(PushProgressService.class);
            if (service != null) service.finish(task);
        }
    }

    public static final class ConsoleProvider extends ConsoleDependentInputFilterProvider {
        @Override
        public List<InputFilter> getDefaultFilters(ConsoleView console, Project project, GlobalSearchScope scope) {
            return console.getClass().getName().equals(VCS_CONSOLE)
                    ? List.of(new ConsoleFilter(project)) : List.of();
        }
    }

    private record ConsoleFilter(Project project) implements InputFilter, DumbAware {
        @Override
        public List<Pair<String, ConsoleViewContentType>> applyFilter(String text, ConsoleViewContentType type) {
            if (type == ConsoleViewContentType.SYSTEM_OUTPUT && startsPushCommand(text) && !project.isDisposed()) {
                PushProgressService service = project.getServiceIfCreated(PushProgressService.class);
                if (service != null) service.startCommand(ProgressManager.getInstance().getProgressIndicator());
            } else if (type != ConsoleViewContentType.SYSTEM_OUTPUT && type != ConsoleViewContentType.USER_INPUT) {
                DetektMarker marker = detektMarker(text);
                if (marker != DetektMarker.NONE && !project.isDisposed()) {
                    PushProgressService service = project.getServiceIfCreated(PushProgressService.class);
                    if (service != null) service.handleMarker(marker);
                }
            }
            return null;
        }
    }

}
