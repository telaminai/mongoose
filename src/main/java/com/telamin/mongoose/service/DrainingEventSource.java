package com.telamin.mongoose.service;

/**
 * An event source that answers what it admitted (HTTP responses, acknowledgements) while the server drains at stop.
 * <p>
 * It is not removed before the shutdown drain as other event sources are. Instead {@link #stopAdmitting()} is called
 * on the thread that runs it, and it stays hosted while the processors drain, so the replies they write still reach
 * their connections:
 * <ul>
 *   <li>co-hosted on a processor group ({@code ThreadConfig.coHostProcessorGroup}): when that group closes, after its
 *   processors have stopped, the group keeps running the source's duty cycle until {@link #drained()} or a bound
 *   ({@code DRAIN_FLUSH_MILLIS}), then closes it;</li>
 *   <li>on a thread of its own: its group keeps running through the drain and closes after every processor group.</li>
 * </ul>
 * Close what it owns (channels, the I/O loop) in the agent's {@code onClose}.
 * <p>
 * During ordered shutdown the server calls the source's {@code stop()} and {@code tearDown()} after agent closure.
 * Resolve any read-but-unpublished input inside {@code stopAdmitting()}; only queued events enter the processor drain.
 * A failed admission fence leaves shutdown incomplete and may be retried.
 */
public interface DrainingEventSource {

    /** On the owning thread, once, before the shutdown drain: stop accepting and reading new work; keep answering. */
    void stopAdmitting();

    /** On the owning thread, after it stopped admitting: true once everything it admitted is answered and written. */
    default boolean drained() { return true; }
}
