/*
 * SPDX-FileCopyrightText: © 2026 Gregory Higgins <greg.higgins@v12technology.com>
 * SPDX-License-Identifier: AGPL-3.0-only
 */

package com.telamin.mongoose.exception;

/**
 * A {@link com.telamin.mongoose.dispatch.OverloadPolicy#BLOCK_WITH_DEADLINE BLOCK_WITH_DEADLINE} publish was refused
 * (telaminai/mongoose#79): a queue under that policy had no room by the deadline, or the server began to stop while the
 * publish waited.
 * <p>
 * <b>The refusal is all-or-nothing.</b> No queue of the feed holds the item, no sequence number was consumed and no
 * journal entry was written, so a caller that retries does not duplicate it.
 * <p>
 * <b>Pooled items.</b> Refusal consumes the submitted reference. Do not read, close or retry that borrow.
 * Other holders may still own references, or the pool may already have reissued the object. Save the payload
 * before publishing and rebuild from it in a fresh borrow. This differs from a false return from
 * {@code tryPublish}, which leaves the caller's reference intact.
 */
public class PublishRefusedException extends FluxtionServerException {

    /** Why the publish was refused. */
    public enum Reason {
        /** A queue under BLOCK_WITH_DEADLINE still had no room when the deadline passed. */
        DEADLINE,
        /** The server began to stop (the feed's publisher was closed) while the publish waited, or before it. */
        SHUTDOWN,
        /** The publishing thread was interrupted while it waited; its interrupt status is left set. */
        INTERRUPTED,
        /** An intended subscriber was fenced by group death or processor quarantine while this publish waited. */
        TARGET_UNAVAILABLE
    }

    private final String feed;
    private final String queue;
    private final Reason reason;
    private final long waitedNanos;
    private final String item;
    private final com.telamin.mongoose.control.event.EvidenceStatus evidence;

    public PublishRefusedException(String feed, String queue, Reason reason, long waitedNanos, String item) {
        this(feed, queue, reason, waitedNanos, item, com.telamin.mongoose.control.event.EvidenceStatus.NOT_DEGRADED);
    }

    public PublishRefusedException(String feed, String queue, Reason reason, long waitedNanos, String item,
                                    com.telamin.mongoose.control.event.EvidenceStatus evidence) {
        super("publish refused on feed '" + feed + "': queue '" + queue + "' " + (reason == Reason.DEADLINE
                ? "had no room after " + (waitedNanos / 1_000_000) + " ms"
                : reason == Reason.SHUTDOWN ? "is closing (server stopping)"
                : reason == Reason.TARGET_UNAVAILABLE ? "is fenced (subscriber unavailable)" : "wait was interrupted") + "; the item was delivered to no queue: " + item);
        this.feed = feed;
        this.queue = queue;
        this.reason = reason;
        this.waitedNanos = waitedNanos;
        this.item = item;
        this.evidence = java.util.Objects.requireNonNull(evidence);
    }

    public com.telamin.mongoose.control.event.FailureKind kind() {
        return switch (reason) {
            case DEADLINE -> com.telamin.mongoose.control.event.FailureKind.REFUSED_DEADLINE;
            case SHUTDOWN, TARGET_UNAVAILABLE -> com.telamin.mongoose.control.event.FailureKind.REFUSED_STATE;
            case INTERRUPTED -> com.telamin.mongoose.control.event.FailureKind.REFUSED_ADMISSION;
        };
    }

    public com.telamin.mongoose.control.event.EvidenceStatus evidence() { return evidence; }

    public String feed() {
        return feed;
    }

    /** The first blocking queue found without room. */
    public String queue() {
        return queue;
    }

    public Reason reason() {
        return reason;
    }

    public long waitedNanos() {
        return waitedNanos;
    }

    /** The queue publisher supplies the mapped item's class name, not the payload or its string representation. */
    public String item() {
        return item;
    }
}
