package dev.buildprogress;

import com.intellij.openapi.externalSystem.model.task.ExternalSystemTaskType;
import org.gradle.tooling.LongRunningOperation;
import org.gradle.tooling.events.OperationType;
import org.gradle.util.GradleVersion;
import org.jetbrains.plugins.gradle.service.execution.GradleExecutionContext;
import org.jetbrains.plugins.gradle.service.execution.GradleExecutionProgressMapper;
import org.jetbrains.plugins.gradle.service.project.GradleExecutionHelperExtension;

import java.util.EnumSet;

public final class BuildProgressExtension implements GradleExecutionHelperExtension {
    @Override
    public void configureOperation(LongRunningOperation operation, GradleExecutionContext context) {
        var id = context.getTaskId();
        GradleVersion version = context.getGradleVersion();
        if (version == null || version.getBaseVersion().compareTo(GradleVersion.version("7.6")) < 0) return;

        if (id.getType() == ExternalSystemTaskType.EXECUTE_TASK) {
            TaskProgressTracker tracker = context.getProject().getService(BuildProgressService.class).begin(id);
            operation.addProgressListener(tracker, EnumSet.of(OperationType.TASK, OperationType.BUILD_PHASE));
        } else if (id.getType() == ExternalSystemTaskType.RESOLVE_PROJECT) {
            var service = context.getProject().getService(CommitIndexProgressService.class);
            var mapper = new GradleExecutionProgressMapper();
            operation.addProgressListener(event -> {
                var progress = mapper.map(id, event);
                if (progress != null) service.acceptSyncProgress(progress);
            }, EnumSet.of(OperationType.TASK, OperationType.BUILD_PHASE, OperationType.PROJECT_CONFIGURATION));
        }
    }
}
