package tech.ydb.table.impl;

import java.util.concurrent.CompletableFuture;

import tech.ydb.core.Result;
import tech.ydb.core.Status;
import tech.ydb.core.StatusCode;
import tech.ydb.core.metrics.Attr;
import tech.ydb.core.metrics.LongCounter;
import tech.ydb.core.metrics.Meter;

public final class OperationMetrics {
    private final LongCounter failed;
    private final Attr database;
    private final Attr endpoint;

    public OperationMetrics(Meter meter, String database, String endpoint) {
        this.failed = meter.createCounter("ydb.client.operation.failed", "{operation}",
                "The number of unsuccessful operation attempts.");
        this.database = Attr.of("database", database);
        this.endpoint = Attr.of("endpoint", endpoint);
    }

    public <T> CompletableFuture<Result<T>> onResult(String operation, CompletableFuture<Result<T>> future) {
        return future.whenComplete((result, th) -> onComplete(operation, result != null ? result.getStatus() : null,
                th));
    }

    public CompletableFuture<Status> onStatus(String operation, CompletableFuture<Status> future) {
        return future.whenComplete((status, th) -> onComplete(operation, status, th));
    }

    private void onComplete(String operation, Status status, Throwable th) {
        if (th == null && status.isSuccess()) {
            return;
        }
        StatusCode code = th == null ? status.getCode() : StatusCode.CLIENT_INTERNAL_ERROR;
        failed.add(1, database, endpoint, Attr.of("operation.name", operation), Attr.of("status_code", code.name()));
    }
}
