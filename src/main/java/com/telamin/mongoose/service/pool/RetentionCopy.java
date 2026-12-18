// SPDX-License-Identifier: AGPL-3.0-only
package com.telamin.mongoose.service.pool;

/** Opt-in snapshot of an entire published event. The result must be independent,
 * safe to retain after reset, and must not contain a pooled reference.
 * A custom NamedFeedEvent, BroadcastEvent or ReplayRecord must implement this interface and return a fresh
 * envelope of the same runtime class for each copy, including its metadata.
 * Copies can be requested for each reader; the operation must be repeatable
 * without side effects. Custom envelopes cannot themselves be pooled.
 */
@FunctionalInterface
public interface RetentionCopy {
    Object copyForRetention();
}
