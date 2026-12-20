package com.telamin.mongoose.service;

/**
 * An event source that answers what it admitted (HTTP responses, acknowledgements) while the server drains at stop.
 * <p>
 * Co-hosted on a processor group's thread ({@code ThreadConfig.coHostProcessorGroup}), it is not removed before the
 * shutdown drain as other event sources are. Instead {@link #stopAdmitting()} is called on that thread, and the source
 * stays hosted until its processor group closes after the drain, so the replies the processors write while they drain
 * still reach their connections. Close what it owns (channels, the I/O loop) in the agent's {@code onClose}.
 * <p>
 * As for any agent-hosted source, {@code stop()} and {@code tearDown()} may still be called from the server's stop
 * thread once it has stopped admitting: they must not close or touch what the owning thread still uses.
 */
public interface DrainingEventSource {

    /** On the owning thread, once, before the shutdown drain: stop accepting and reading new work; keep answering. */
    void stopAdmitting();
}
