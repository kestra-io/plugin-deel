package io.kestra.plugin.deel.documents;

import io.kestra.core.models.executions.Execution;
import io.kestra.core.models.executions.TaskRun;
import io.kestra.core.models.flows.Flow;
import io.kestra.core.models.flows.State;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.tenant.TenantService;
import io.kestra.core.utils.Await;
import io.kestra.core.utils.IdUtils;

import org.slf4j.Logger;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;

// Task-bound RunContext logging through the worker log queue, so tests see every line including DEBUG.
final class CapturedTaskLogs implements AutoCloseable {

    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final Runnable detach;
    private final RunContext runContext;

    CapturedTaskLogs(RunContextFactory factory, Task task) {
        var executionId = IdUtils.create();
        var flow = Flow.builder()
            .id(IdUtils.create())
            .namespace("company.team")
            .tenantId(TenantService.MAIN_TENANT)
            .revision(1)
            .tasks(List.of(task))
            .build();
        var execution = Execution.builder()
            .id(executionId)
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
        this.detach = attachCapturingAppender(runContext.logger(), messages);
    }

    // Logback is not on the test compile classpath, and the log queue API differs between Kestra 1.3 and 2.0,
    // so the appender is attached by reflection to this run's own logger: no other execution can reach it.
    private static Runnable attachCapturingAppender(Logger logger, List<String> messages) {
        try {
            var appenderType = Class.forName("ch.qos.logback.core.Appender");
            var eventType = Class.forName("ch.qos.logback.classic.spi.ILoggingEvent");
            var formattedMessage = eventType.getMethod("getFormattedMessage");
            var appender = Proxy.newProxyInstance(appenderType.getClassLoader(), new Class<?>[]{appenderType}, (proxy, method, args) -> {
                return switch (method.getName()) {
                    case "doAppend" -> {
                        messages.add((String) formattedMessage.invoke(args[0]));
                        yield null;
                    }
                    case "isStarted" -> true;
                    case "getName" -> "captured-task-logs";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "captured-task-logs";
                    default -> method.getReturnType() == boolean.class ? (Object) false : null;
                };
            });
            logger.getClass().getMethod("addAppender", appenderType).invoke(logger, appender);
            var detachAppender = logger.getClass().getMethod("detachAppender", appenderType);
            return () -> {
                try {
                    detachAppender.invoke(logger, appender);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            };
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot capture task logs", e);
        }
    }

    RunContext runContext() {
        return runContext;
    }

    void awaitMessage(String fragment) throws TimeoutException {
        Await.until(() -> messages.stream().anyMatch(m -> m.contains(fragment)), Duration.ofMillis(50), Duration.ofSeconds(10));
    }

    List<String> messages() {
        return messages;
    }

    @Override
    public void close() {
        detach.run();
    }
}
