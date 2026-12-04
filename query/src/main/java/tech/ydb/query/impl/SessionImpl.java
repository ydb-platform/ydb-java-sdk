package tech.ydb.query.impl;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.annotation.Nullable;

import com.google.protobuf.TextFormat;
import io.grpc.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tech.ydb.common.transaction.TxMode;
import tech.ydb.common.transaction.VirtualTimestamp;
import tech.ydb.common.transaction.impl.YdbTransactionImpl;
import tech.ydb.core.Issue;
import tech.ydb.core.Result;
import tech.ydb.core.Status;
import tech.ydb.core.StatusCode;
import tech.ydb.core.grpc.GrpcReadStream;
import tech.ydb.core.grpc.GrpcRequestSettings;
import tech.ydb.core.operation.StatusExtractor;
import tech.ydb.core.settings.BaseRequestSettings;
import tech.ydb.core.tracing.Scope;
import tech.ydb.core.tracing.Span;
import tech.ydb.core.utils.URITools;
import tech.ydb.proto.ValueProtos;
import tech.ydb.proto.common.CommonProtos;
import tech.ydb.proto.formats.YdbFormats;
import tech.ydb.proto.query.YdbQuery;
import tech.ydb.query.QuerySession;
import tech.ydb.query.QueryStream;
import tech.ydb.query.QueryTransaction;
import tech.ydb.query.result.QueryInfo;
import tech.ydb.query.result.QueryStats;
import tech.ydb.query.settings.ApacheArrowFormat;
import tech.ydb.query.settings.AttachSessionSettings;
import tech.ydb.query.settings.BeginTransactionSettings;
import tech.ydb.query.settings.CommitTransactionSettings;
import tech.ydb.query.settings.CreateSessionSettings;
import tech.ydb.query.settings.DeleteSessionSettings;
import tech.ydb.query.settings.ExecuteQuerySettings;
import tech.ydb.query.settings.QueryExecMode;
import tech.ydb.query.settings.QueryStatsMode;
import tech.ydb.query.settings.RollbackTransactionSettings;
import tech.ydb.table.impl.pool.PoolMetrics;
import tech.ydb.table.query.Params;

/**
 *
 * @author Aleksandr Gorshenin
 */
abstract class SessionImpl implements QuerySession {
    private static final String SERVER_BALANCER_HINT = "session-balancer";
    private static final Logger logger = LoggerFactory.getLogger(QuerySession.class);

    private static final StatusExtractor<YdbQuery.CreateSessionResponse> CREATE_SESSION = StatusExtractor.of(
            YdbQuery.CreateSessionResponse::getStatus, YdbQuery.CreateSessionResponse::getIssuesList
    );

    private static final StatusExtractor<YdbQuery.DeleteSessionResponse> DELETE_SESSION = StatusExtractor.of(
            YdbQuery.DeleteSessionResponse::getStatus, YdbQuery.DeleteSessionResponse::getIssuesList
    );

    private static final Status CANCELLED = Status.of(
            StatusCode.CLIENT_CANCELLED,
            Issue.of("Stream was cancelled by client, session will be removed", Issue.Severity.WARNING)
    );

    private final QueryServiceRpc rpc;
    private final String sessionId;
    private final long nodeID;
    private final AtomicReference<PoolMetrics.Reason> firstProblem = new AtomicReference<>(PoolMetrics.Reason.UNKNOWN);
    private final AtomicReference<TransactionImpl> transaction;

    SessionImpl(QueryServiceRpc rpc, YdbQuery.CreateSessionResponse response) {
        this.rpc = rpc;
        this.sessionId = response.getSessionId();
        this.nodeID = getNodeBySessionId(response.getSessionId(), response.getNodeId());
        this.transaction = new AtomicReference<>(new TransactionImpl(TxMode.SERIALIZABLE_RW, null));
    }

    private static Long getNodeBySessionId(String sessionId, long defaultValue) {
        try {
            Map<String, List<String>> params = URITools.splitQuery(new URI(sessionId));
            List<String> nodeParam = params.get("node_id");
            if (nodeParam != null && !nodeParam.isEmpty()) {
                return Long.parseUnsignedLong(nodeParam.get(0));
            }
        } catch (URISyntaxException | RuntimeException e) {
//            logger.debug("Failed to parse session_id for node_id: {}", e.toString());
        }
        return defaultValue;
    }

    @Override
    public String getId() {
        return this.sessionId;
    }

    @Override
    public String toString() {
        return "QuerySessionStream[" + sessionId + "]";
    }

    @Override
    public QueryTransaction currentTransaction() {
        return transaction.get();
    }

    @Override
    public QueryTransaction createNewTransaction(TxMode txMode) {
        return updateTransaction(new TransactionImpl(txMode, null));
    }

    public abstract void updateSessionState(Status status);

    PoolMetrics.Reason getProblem() {
        return firstProblem.get();
    }

    void updateProblem(PoolMetrics.Reason reason) {
        firstProblem.compareAndSet(PoolMetrics.Reason.UNKNOWN, reason);
    }

    @Override
    public CompletableFuture<Result<QueryTransaction>> beginTransaction(TxMode tx, BeginTransactionSettings settings) {
        YdbQuery.BeginTransactionRequest request = YdbQuery.BeginTransactionRequest.newBuilder()
                .setSessionId(sessionId)
                .setTxSettings(TxControl.txSettings(tx))
                .build();

        Span span = startSpan("ydb.BeginTransaction");
        try (Scope ignored = span.makeCurrent()) {
            return Span.endOnResult(span, rpc.beginTransaction(request, makeOptions(settings, span).build()))
                    .thenApply(result -> {
                        updateSessionState(result.getStatus());
                        return result.map(resp -> updateTransaction(new TransactionImpl(tx, resp.getTxMeta().getId())));
                    });
        }
    }

    private QueryTransaction updateTransaction(TransactionImpl newTx) {
        TransactionImpl oldTx = transaction.getAndSet(newTx);
        if (oldTx != null && oldTx.isActive()) {
            logger.warn("{} lost active transaction {}!!", this, oldTx);
        }
        return newTx;
    }

    GrpcReadStream<Status> attach(AttachSessionSettings settings) {
        YdbQuery.AttachSessionRequest request = YdbQuery.AttachSessionRequest.newBuilder()
                .setSessionId(sessionId)
                .build();
        // Execute attachSession call outside current context to avoid cancellation and deadline propagation
        Context ctx = Context.ROOT.fork();
        Context previous = ctx.attach();
        try {
            AtomicBoolean pessimizationHook = new AtomicBoolean(false);

            GrpcRequestSettings grpcSettings = makeOptions(settings)
                    .withPessimizationHook(pessimizationHook::get)
                    .disableDeadline()
                    .build();
            GrpcReadStream<YdbQuery.SessionState> origin = rpc.attachSession(request, grpcSettings);
            return new GrpcReadStream<Status>() {
                @Override
                public CompletableFuture<Status> start(GrpcReadStream.Observer<Status> observer) {
                    return origin.start(message -> {
                        if (logger.isTraceEnabled()) {
                            String msg = TextFormat.shortDebugString(message);
                            logger.trace("session '{}' got attach stream message {}", sessionId, msg);
                        }
                        StatusCode code = StatusCode.fromProto(message.getStatus());
                        Status status = Status.of(code, Issue.fromPb(message.getIssuesList()));
                        updateSessionState(status);
                        // The hint is sent by the server with a success status.
                        switch (message.getSessionHintCase()) {
                            case NODE_SHUTDOWN:
                                updateProblem(PoolMetrics.Reason.NODE_SHUTDOWN);
                                pessimizationHook.set(nodeID != 0);
                                updateSessionState(Status.of(StatusCode.BAD_SESSION));
                                break;
                            case SESSION_SHUTDOWN:
                                updateProblem(PoolMetrics.Reason.SESSION_SHUTDOWN);
                                updateSessionState(Status.of(StatusCode.BAD_SESSION));
                                break;
                            default:
                                break;
                        }

                        observer.onNext(status);
                    });
                }

                @Override
                public void cancel() {
                    origin.cancel();
                }
            };
        } finally {
            ctx.detach(previous);
        }
    }

    private GrpcRequestSettings.Builder makeOptions(BaseRequestSettings settings) {
        return makeOptions(settings, null);
    }

    Span startSpan(String spanName) {
        return rpc.startSpan(spanName);
    }

    private GrpcRequestSettings.Builder makeOptions(BaseRequestSettings settings, Span span) {
        String traceId = settings.getTraceId() == null ? UUID.randomUUID().toString() : settings.getTraceId();
        return GrpcRequestSettings.newBuilder()
                .withDeadline(settings.getRequestTimeout())
                .withPreferredNodeID((int) nodeID)
                .withTraceId(traceId)
                .withSpan(span);
    }

    private static YdbQuery.ExecMode mapExecMode(QueryExecMode mode) {
        switch (mode) {
            case EXECUTE:
                return YdbQuery.ExecMode.EXEC_MODE_EXECUTE;
            case EXPLAIN:
                return YdbQuery.ExecMode.EXEC_MODE_EXPLAIN;
            case PARSE:
                return YdbQuery.ExecMode.EXEC_MODE_PARSE;
            case VALIDATE:
                return YdbQuery.ExecMode.EXEC_MODE_VALIDATE;

            case UNSPECIFIED:
            default:
                return YdbQuery.ExecMode.EXEC_MODE_UNSPECIFIED;
        }
    }

    private static YdbQuery.StatsMode mapStatsMode(QueryStatsMode mode) {
        switch (mode) {
            case NONE:
                return YdbQuery.StatsMode.STATS_MODE_NONE;
            case BASIC:
                return YdbQuery.StatsMode.STATS_MODE_BASIC;
            case FULL:
                return YdbQuery.StatsMode.STATS_MODE_FULL;
            case PROFILE:
                return YdbQuery.StatsMode.STATS_MODE_PROFILE;

            case UNSPECIFIED:
            default:
                return YdbQuery.StatsMode.STATS_MODE_UNSPECIFIED;
        }
    }

    private static YdbFormats.ArrowFormatSettings mapApacheArrowFormat(ApacheArrowFormat mode) {
        YdbFormats.ArrowFormatSettings.CompressionCodec.Builder codecBuilder = YdbFormats.ArrowFormatSettings
                .CompressionCodec.newBuilder();

        switch (mode.getCodec()) {
            case ZSTD:
                codecBuilder.setType(YdbFormats.ArrowFormatSettings.CompressionCodec.Type.TYPE_ZSTD)
                        .setLevel(mode.getCompressionLevel());
                break;
            case LZ4_FRAME:
                codecBuilder.setType(YdbFormats.ArrowFormatSettings.CompressionCodec.Type.TYPE_LZ4_FRAME);
                break;
            case NONE:
            default:
                codecBuilder.setType(YdbFormats.ArrowFormatSettings.CompressionCodec.Type.TYPE_NONE);
                break;
        }

        return YdbFormats.ArrowFormatSettings.newBuilder().setCompressionCodec(codecBuilder).build();
    }

    CompletableFuture<Status> commitById(String txId, CommitTransactionSettings settings, Span span) {
        YdbQuery.CommitTransactionRequest request = YdbQuery.CommitTransactionRequest.newBuilder()
                .setSessionId(sessionId)
                .setTxId(txId)
                .build();
        return rpc.getMetrics().onStatus("Commit",
                rpc.commitTransaction(request, makeOptions(settings, span).build()).thenApply(Result::getStatus));
    }

    CompletableFuture<Status> rollbackById(String txId, RollbackTransactionSettings settings, Span span) {
        YdbQuery.RollbackTransactionRequest request = YdbQuery.RollbackTransactionRequest.newBuilder()
                .setSessionId(sessionId)
                .setTxId(txId)
                .build();
        return rpc.getMetrics().onStatus("Rollback",
                rpc.rollbackTransaction(request, makeOptions(settings, span).build()).thenApply(Result::getStatus));
    }

    GrpcReadStream<YdbQuery.ExecuteQueryResponsePart> createGrpcStream(
            String query,
            YdbQuery.TransactionControl tx,
            Params prms,
            ExecuteQuerySettings settings,
            @Nullable
            Span span
    ) {
        YdbQuery.ExecuteQueryRequest.Builder request = YdbQuery.ExecuteQueryRequest.newBuilder()
                .setSessionId(sessionId)
                .setExecMode(mapExecMode(settings.getExecMode()))
                .setStatsMode(mapStatsMode(settings.getStatsMode()))
                .setConcurrentResultSets(settings.isConcurrentResultSets())
                .setQueryContent(YdbQuery.QueryContent.newBuilder()
                        .setSyntax(YdbQuery.Syntax.SYNTAX_YQL_V1)
                        .setText(query)
                        .build()
                )
                .putAllParameters(prms.toPb());

        if (settings.getApacheArrowFormat() != null) {
            request.setResultSetFormat(ValueProtos.ResultSet.Format.FORMAT_ARROW)
                    .setArrowFormatSettings(mapApacheArrowFormat(settings.getApacheArrowFormat()));
        }

        String resourcePool = settings.getResourcePool();
        if (resourcePool != null && !resourcePool.isEmpty()) {
            request.setPoolId(resourcePool);
        }

        if (settings.getPartBytesLimit() >= 0) {
            request.setResponsePartLimitBytes(settings.getPartBytesLimit());
        }

        if (tx != null) {
            request.setTxControl(tx);
        }

        GrpcRequestSettings.Builder options = makeOptions(settings, span);
        if (settings.getGrpcFlowControl() != null) {
            options = options.withFlowControl(settings.getGrpcFlowControl());
        }

        return rpc.executeQuery(request.build(), options.build());
    }

    @Override
    public QueryStream createQuery(String query, TxMode tx, Params prms, ExecuteQuerySettings settings) {
        YdbQuery.TransactionControl tc = TxControl.txModeCtrl(tx, true);
        Span span = startSpan("ydb.ExecuteQuery");
        try (Scope ignored = span.makeCurrent()) {
            return new StreamImpl(createGrpcStream(query, tc, prms, settings, span), span) {
                @Override
                void handleTxMeta(String txID) {
                    if (txID != null && !txID.isEmpty()) {
                        logger.warn("{} got unexpected transaction id {}", SessionImpl.this, txID);
                    }
                }
            };
        }
    }

    public CompletableFuture<Result<YdbQuery.DeleteSessionResponse>> delete(DeleteSessionSettings settings) {
        YdbQuery.DeleteSessionRequest request = YdbQuery.DeleteSessionRequest.newBuilder()
                .setSessionId(sessionId)
                .build();

        return rpc.deleteSession(request, makeOptions(settings).build()).thenApply(DELETE_SESSION);
    }

    static CompletableFuture<Result<YdbQuery.CreateSessionResponse>> createSession(
            QueryServiceRpc rpc,
            CreateSessionSettings settings,
            boolean useServerBalancer,
            Span createSpan) {
        YdbQuery.CreateSessionRequest request = YdbQuery.CreateSessionRequest.newBuilder()
                .build();

        AtomicBoolean pessimizationHook = new AtomicBoolean(false);

        String traceId = settings.getTraceId() == null ? UUID.randomUUID().toString() : settings.getTraceId();
        GrpcRequestSettings.Builder grpcSettingsBuilder = GrpcRequestSettings.newBuilder()
                .withDeadline(settings.getRequestTimeout())
                .withPessimizationHook(pessimizationHook::get)
                .withTraceId(traceId)
                .withSpan(createSpan);
        if (useServerBalancer) {
            grpcSettingsBuilder.addClientCapability(SERVER_BALANCER_HINT);
        }

        return rpc.createSession(request, grpcSettingsBuilder.build()).thenApply(result -> {
            pessimizationHook.set(result.getStatus().getCode() == StatusCode.OVERLOADED);
            return CREATE_SESSION.apply(result);
        });
    }

    abstract class StreamImpl implements QueryStream {
        private final GrpcReadStream<YdbQuery.ExecuteQueryResponsePart> grpcStream;
        private final Span span;

        StreamImpl(GrpcReadStream<YdbQuery.ExecuteQueryResponsePart> grpcStream, Span operationSpan) {
            this.grpcStream = grpcStream;
            this.span = operationSpan;
        }

        abstract void handleTxMeta(String txId);

        void handleCompletion(Status status, Throwable th) { }

        @Override
        public CompletableFuture<Result<QueryInfo>> execute(PartsHandler handler) {
            Observer observer = new Observer(handler);
            CompletableFuture<Result<QueryInfo>> result = grpcStream.start(observer)
                    .whenComplete(this::handleCompletion)
                    .thenApply(streamStatus -> {
                        updateSessionState(streamStatus);
                        Status status = observer.mergedStatus(streamStatus);
                        if (status.isSuccess()) {
                            return Result.success(observer.buildQueryInfo(), status);
                        } else {
                            updateProblem(PoolMetrics.Reason.fromStatusCode(null, status.getCode()));
                            return Result.fail(status);
                        }
                    });

            return Span.endOnResult(span, rpc.getMetrics().onResult("ExecuteQuery", result));
        }

        @Override
        public void cancel() {
            updateSessionState(CANCELLED);
            grpcStream.cancel();
        }

        private class Observer implements GrpcReadStream.Observer<YdbQuery.ExecuteQueryResponsePart> {
            private final PartsHandler handler;

            private volatile Status queryStatus = null;
            private volatile QueryStats stats = null;
            private volatile VirtualTimestamp commitVt = null;
            private volatile VirtualTimestamp snapshotVt = null;

            Observer(PartsHandler handler) {
                this.handler = handler;
            }

            public Status mergedStatus(Status streamStatus) {
                return (streamStatus.isSuccess() && queryStatus != null) ? queryStatus : streamStatus;
            }

            public QueryInfo buildQueryInfo() {
                return new QueryInfo(stats, commitVt, snapshotVt);
            }

            @Override
            public void onNext(YdbQuery.ExecuteQueryResponsePart msg) {
                if (logger.isTraceEnabled()) {
                    logger.trace("{} got stream message {}", SessionImpl.this, TextFormat.shortDebugString(msg));
                }

                Issue[] issues = Issue.fromPb(msg.getIssuesList());
                Status status = Status.of(StatusCode.fromProto(msg.getStatus()), issues);

                updateSessionState(status);

                if (!status.isSuccess()) {
                    handleTxMeta(null);
                    queryStatus = status;
                    return;
                }

                if (msg.hasTxMeta()) {
                    handleTxMeta(msg.getTxMeta().getId());
                }
                if (issues.length > 0) {
                    if (handler != null) {
                        handler.onIssues(issues);
                    } else {
                        logger.trace("{} lost issues message", SessionImpl.this);
                    }
                }
                if (msg.hasExecStats()) {
                    stats = new QueryStats(msg.getExecStats());
                }

                if (msg.hasCommitTimestamp()) {
                    CommonProtos.VirtualTimestamp vt = msg.getCommitTimestamp();
                    commitVt = new VirtualTimestamp(vt.getPlanStep(), vt.getTxId());
                }

                if (msg.hasSnapshotTimestamp()) {
                    CommonProtos.VirtualTimestamp vt = msg.getSnapshotTimestamp();
                    snapshotVt = new VirtualTimestamp(vt.getPlanStep(), vt.getTxId());
                }

                if (msg.hasResultSet()) {
                    long index = msg.getResultSetIndex();
                    if (handler != null) {
                        handler.onNextRawPart(index, msg.getResultSet());
                    } else {
                        logger.trace("{} lost result set part with index {}", SessionImpl.this, index);
                    }
                }
            }
        }
    }

    class TransactionImpl extends YdbTransactionImpl implements QueryTransaction {

        TransactionImpl(TxMode txMode, String txId) {
            super(txMode, txId);
        }

        @Override
        public String getSessionId() {
            return sessionId;
        }

        @Override
        public QuerySession getSession() {
            return SessionImpl.this;
        }

        @Override
        public QueryStream createQuery(String query, boolean commitAtEnd, Params prms, ExecuteQuerySettings settings) {
            // If we intend to commit, statusFuture is reset to reflect only future actions in transaction
            CompletableFuture<Status> currentStatusFuture = commitAtEnd
                    ? statusFuture.getAndSet(new CompletableFuture<>())
                    : statusFuture.get();
            final String currentId = txId.get();
            YdbQuery.TransactionControl tc = currentId != null
                    ? TxControl.txIdCtrl(currentId, commitAtEnd)
                    : TxControl.txModeCtrl(txMode, commitAtEnd);

            Span span = startSpan("ydb.ExecuteQuery");
            try (Scope ignored = span.makeCurrent()) {
                return new StreamImpl(createGrpcStream(query, tc, prms, settings, span), span) {
                    @Override
                    void handleTxMeta(String txID) {
                        String newId = txID == null || txID.isEmpty() ? null : txID;
                        if (!txId.compareAndSet(currentId, newId)) {
                            logger.warn("{} lost transaction meta id {}", SessionImpl.this, newId);
                        }
                    }

                    @Override
                    void handleCompletion(Status status, Throwable th) {
                        if (th != null) {
                            currentStatusFuture.completeExceptionally(
                                    new RuntimeException("Query on transaction failed with exception ", th));
                        }
                        if (status.isSuccess()) {
                            if (commitAtEnd) {
                                currentStatusFuture.complete(Status.SUCCESS);
                            }
                        } else {
                            if (txId.compareAndSet(currentId, null)) {
                                logger.warn("{} transaction with id {} was failed", SessionImpl.this, currentId);
                            }
                            currentStatusFuture.complete(Status
                                    .of(StatusCode.ABORTED)
                                    .withIssues(Issue.of("Query on transaction failed with status "
                                            + status, Issue.Severity.ERROR)));
                        }
                    }

                    @Override
                    public void cancel() {
                        super.cancel();
                        if (txId.compareAndSet(currentId, null)) {
                            logger.warn("{} transaction with id {} was cancelled", SessionImpl.this, currentId);
                        }
                    }
                };
            }
        }

        @Override
        public CompletableFuture<Result<QueryInfo>> commit(CommitTransactionSettings settings) {
            Span span = startSpan("ydb.Commit");
            CompletableFuture<Status> currentStatusFuture = statusFuture.getAndSet(new CompletableFuture<>());
            String transactionId = txId.get();
            if (transactionId == null) {
                Issue issue = Issue.of("Transaction is not started", Issue.Severity.WARNING);
                Result<QueryInfo> res = Result.success(new QueryInfo(null), Status.of(StatusCode.SUCCESS, issue));
                return Span.endOnResult(span, CompletableFuture.completedFuture(res));
            }

            YdbQuery.CommitTransactionRequest request = YdbQuery.CommitTransactionRequest.newBuilder()
                    .setSessionId(sessionId)
                    .setTxId(transactionId)
                    .build();

            try (Scope ignored = span.makeCurrent()) {
                GrpcRequestSettings options = makeOptions(settings, span).build();
                CompletableFuture<Result<QueryInfo>> result = rpc.commitTransaction(request, options).thenApply(res -> {
                    Status status = res.getStatus();
                    currentStatusFuture.complete(status);
                    updateSessionState(status);
                    if (!txId.compareAndSet(transactionId, null)) {
                        logger.warn("{} lost commit response for transaction {}", SessionImpl.this, transactionId);
                    }

                    return res.map(resp -> {
                        VirtualTimestamp commit = null;
                        if (resp.hasCommitTimestamp()) {
                            CommonProtos.VirtualTimestamp vt = resp.getCommitTimestamp();
                            commit = new VirtualTimestamp(vt.getPlanStep(), vt.getTxId());
                        }
                        return new QueryInfo(null, commit, null);
                    });
                }).whenComplete(((status, th) -> {
                    if (th != null) {
                        currentStatusFuture.completeExceptionally(
                                new RuntimeException("Transaction commit failed with exception", th));
                    }
                }));
                return Span.endOnResult(span, rpc.getMetrics().onResult("Commit", result));
            }
        }

        @Override
        public CompletableFuture<Status> rollback(RollbackTransactionSettings settings) {
            Span span = startSpan("ydb.Rollback");
            CompletableFuture<Status> currentStatusFuture = statusFuture.getAndSet(new CompletableFuture<>());
            String transactionId = txId.get();

            if (transactionId == null) {
                Issue issue = Issue.of("Transaction is not started", Issue.Severity.WARNING);
                Status status = Status.of(StatusCode.SUCCESS, issue);
                return Span.endOnStatus(span, CompletableFuture.completedFuture(status));
            }

            YdbQuery.RollbackTransactionRequest request = YdbQuery.RollbackTransactionRequest.newBuilder()
                    .setSessionId(sessionId)
                    .setTxId(transactionId)
                    .build();
            try (Scope ignored = span.makeCurrent()) {
                return Span.endOnResult(span, rpc.getMetrics().onResult("Rollback",
                                rpc.rollbackTransaction(request, makeOptions(settings, span).build())))
                        .thenApply(result -> {
                            updateSessionState(result.getStatus());
                            if (!txId.compareAndSet(transactionId, null)) {
                                logger.warn("{} lost rollback response for transaction {}", SessionImpl.this,
                                        transactionId);
                            }
                            return result.getStatus();
                        })
                        .whenComplete((status, th) -> {
                            currentStatusFuture.complete(Status
                                    .of(StatusCode.ABORTED)
                                    .withIssues(Issue.of("Transaction was rolled back", Issue.Severity.ERROR)));
                        });
            }
        }
    }
}
