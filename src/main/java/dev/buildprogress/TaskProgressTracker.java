package dev.buildprogress;

import org.gradle.tooling.events.OperationDescriptor;
import org.gradle.tooling.events.ProgressEvent;
import org.gradle.tooling.events.ProgressListener;
import org.gradle.tooling.events.lifecycle.BuildPhaseOperationDescriptor;
import org.gradle.tooling.events.lifecycle.BuildPhaseStartEvent;
import org.gradle.tooling.events.task.TaskFinishEvent;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

public final class TaskProgressTracker implements ProgressListener {
    public enum State { PREPARING, RUNNING, SUCCEEDED, FAILED, CANCELLED }

    public record Snapshot(State state, int completed, int total, Integer percent) { }

    private final Consumer<Snapshot> onChange;
    private final Set<OperationDescriptor> mainPhases = identitySet();
    private final Set<OperationDescriptor> workPhases = identitySet();
    private final Set<OperationDescriptor> finishedTasks = identitySet();
    private State state = State.PREPARING;
    private int completed;
    private int total;
    private boolean incompleteEvents;

    public TaskProgressTracker(Consumer<Snapshot> onChange) {
        this.onChange = Objects.requireNonNull(onChange);
    }

    public synchronized Snapshot snapshot() {
        Integer percent = null;
        if (state == State.SUCCEEDED) {
            percent = 100;
        } else if (state != State.PREPARING && !incompleteEvents && total > 0 && completed <= total) {
            // ponytail: task counts estimate work, not time; use history only if time prediction is needed.
            percent = (int) Math.min(99, (long) completed * 100 / total);
        }
        return new Snapshot(state, completed, total, percent);
    }

    @Override
    public void statusChanged(ProgressEvent event) {
        Snapshot changed;
        synchronized (this) {
            if (isTerminal(state)) return;
            Snapshot before = snapshot();
            if (event instanceof BuildPhaseStartEvent start) {
                BuildPhaseOperationDescriptor phase = start.getDescriptor();
                if ("RUN_MAIN_TASKS".equals(phase.getBuildPhase()) && mainPhases.add(phase)) {
                    state = State.RUNNING;
                    completed = 0;
                    total = 0;
                    incompleteEvents = false;
                    workPhases.clear();
                    finishedTasks.clear();
                } else if (state == State.RUNNING && "RUN_WORK".equals(phase.getBuildPhase())
                        && workPhases.add(phase)) {
                    int count = phase.getBuildItemsCount();
                    if (count < 0 || (long) total + count > Integer.MAX_VALUE) incompleteEvents = true;
                    else total += count;
                }
            } else if (state == State.RUNNING && event instanceof TaskFinishEvent finish
                    && finishedTasks.add(finish.getDescriptor())) {
                completed++;
            }
            changed = snapshot();
            if (changed.equals(before)) return;
        }
        onChange.accept(changed);
    }

    public void finish(State outcome) {
        if (!isTerminal(Objects.requireNonNull(outcome))) {
            throw new IllegalArgumentException("Build outcome must be terminal");
        }
        Snapshot changed;
        synchronized (this) {
            if (isTerminal(state)) return;
            state = outcome;
            changed = snapshot();
        }
        onChange.accept(changed);
    }

    private static boolean isTerminal(State state) {
        return state == State.SUCCEEDED || state == State.FAILED || state == State.CANCELLED;
    }

    private static Set<OperationDescriptor> identitySet() {
        return Collections.newSetFromMap(new IdentityHashMap<>());
    }
}
