package io.kestra.plugin.deel.documents;

import io.kestra.core.models.executions.Execution;
import io.kestra.core.models.executions.LogEntry;
import io.kestra.core.models.executions.TaskRun;
import io.kestra.core.models.flows.Flow;
import io.kestra.core.models.flows.State;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.queues.QueueFactoryInterface;
import io.kestra.core.queues.QueueInterface;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.tenant.TenantService;
import io.kestra.core.utils.IdUtils;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A task-bound RunContext whose logs go through the worker task log queue, as in a real run, so a test
 * can assert on every line the task and the HTTP clients it uses wrote (DEBUG included).
 */
final class CapturedTaskLogs implements AutoCloseable {

    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final Runnable stopReceiving;
    private final RunContext runContext;

    CapturedTaskLogs(RunContextFactory factory, QueueInterface<LogEntry> logQueue, Task task) {
        this.stopReceiving = logQueue.receive(either -> {
            if (either.isLeft()) {
                messages.add(either.getLeft().getMessage());
            }
        });

        var flow = Flow.builder()
            .id("download-flow")
            .namespace("company.team")
            .tenantId(TenantService.MAIN_TENANT)
            .revision(1)
            .tasks(List.of(task))
            .build();
        var execution = Execution.builder()
            .id(IdUtils.create())
            .tenantId(TenantService.MAIN_TENANT)
            .namespace(flow.getNamespace())
            .flowId(flow.getId())
            .flowRevision(1)
            .state(new State())
            .build();
        var taskRun = TaskRun.builder()
            .id(IdUtils.create())
            .tenantId(TenantService.MAIN_TENANT)
            .executionId(execution.getId())
            .namespace(flow.getNamespace())
            .flowId(flow.getId())
            .taskId(task.getId())
            .state(new State())
            .build();
        this.runContext = factory.of(flow, task, execution, taskRun);
    }

    RunContext runContext() {
        return runContext;
    }

    List<String> messages() {
        return messages;
    }

    @Override
    public void close() {
        stopReceiving.run();
    }
}
