package ai.codecraft.infrastructure.tasks;

/** No side effect was dispatched; wait for capacity rather than count a handler failure. */
public final class OutboxDeferredException extends RuntimeException {
    public OutboxDeferredException(String reason) { super(reason); }
}
