package tech.ydb.topic.write.impl.multi;

/** The described partitions do not provide enough evidence to accept a topology. */
final class IncompleteTopologyException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    IncompleteTopologyException(String message) {
        super(message);
    }
}
