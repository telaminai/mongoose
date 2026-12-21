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
 * Once fenced, finish publishing previously admitted input on the owner thread. The processor queue drain
 * cannot begin until {@link #inputDrained()} is true. A source with no staged input needs no extra work.
 * Input drain confirms publication attempts. A full target queue on a shared owner can still
 * cause a counted drop so that the owner remains free to run its readers.
 * A failed admission fence leaves shutdown incomplete and may be retried.
 */
public interface DrainingEventSource {

    /** On the owning thread, once, before the shutdown drain: stop accepting and reading new work; keep answering. */
    void stopAdmitting();

    /**
     * On the owner thread after the admission fence. False keeps ordinary duty cycles running within the
     * shutdown bound. Once true, this source must not publish any more requests, including during response flush.
     */
    default boolean inputDrained() { return true; }

    /** On the owning thread, after it stopped admitting: true once everything it admitted is answered and written. */
    default boolean drained() { return true; }
}
