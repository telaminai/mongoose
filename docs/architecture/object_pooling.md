# Object pooling architecture

A pool limits the number of reusable objects, not how long a caller can wait or how much memory a feed can retain.
Each borrow starts with one reference. Keep it local and release it, or transfer it to the publisher. A handler
may still be reading the message after the sender returns.

For working examples, see [How to publish pooled events](../example/how-to/how-to-object-pool.md).
The behaviour below describes the built-in registry (`Pools.SHARED`) and `EventToQueuePublisher`.
If you supply your own pool or registry, check support for the new operations first. Interface defaults
can throw `UnsupportedOperationException` or return empty settings.

## Choose an acquisition policy

| Call | Can run the factory? | If no object is available |
| --- | --- | --- |
| `tryAcquire()` | No | One probe of existing stock; returns `null` on a miss. Use on an agent. |
| `tryAcquireOrCreate()` | Yes | Returns `null` if it cannot borrow or create. The factory itself can stall or throw. |
| `acquire(timeout, unit)` | No | Waits within the supplied budget, then throws `PoolExhaustedException`. |
| `acquire()` | Yes | Spins and yields without a deadline. Never returns `null`; interruption does not cancel the wait. |

A new pool starts empty. Even a long timed wait cannot populate it. Call `prefill(n)` off the agent thread
to create up to **n additional objects**, spares first. `replenish()` tries to fill all unused capacity,
including spent spares and retired objects' slots. Both return the number created. Schedule this work yourself.

A zero timeout makes one non-creating attempt; a negative timeout is invalid. An observed interrupt takes
priority over timeout, sets `PoolExhaustedException.interrupted()` to `true` and leaves the thread interrupted.
The budget limits waiting for supply, not scheduling or scan time. Do not wait on a thread needed to return
an object. Pool exhaustion is separate from [subscriber overload](../guide/overload-configuration.md).

### How a probe finds an object

The pool reserves capacity before calling the factory. Live objects plus creations in progress cannot exceed
capacity. A slot holds the free object's tracker; an atomic claim of the slot takes it out of circulation.
When capacity allows eight slots per partition, the first eight slots of each partition form a directly
probed stripe. A borrower starts at a rotating position in its thread's home stripe. The cursor only
chooses where to look: it never grants ownership. Returning one of these objects publishes its slot
without also updating a shared free counter or queue. The same stamped tracker checks apply to all slots.

Hints hold slot numbers, never payloads. A return publishes the slot before recording its hint.
For slots outside the direct stripes:

- With direct stripes and up to 256 slots per partition, each partition keeps a bounded history of
  returned slot numbers. Slot number determines the partition. A borrower checks at most one history
  window, even if a cursor wraps. Concurrent readers and writers can lose, duplicate or overwrite hints.
- Smaller pools without direct stripes and pools above that limit use partitioned MPMC queues chosen
  by object identity. A full queue can lose a hint without losing the object.

After a direct miss the borrower checks home hints. When all capacity is allocated, a history pool
can also check up to seven neighbouring histories before scanning the remaining home stripe.
Each history takes at most one window to check. With 2–256 partitions these history pools also
remember the last direct return in each partition's cursor padding. If no history yielded a slot,
the borrower tries at most one such hint per checked partition, including home. A stale hint adds
a probe but cannot bypass the slot claim or tracker checks. This can favour a remote return over a local
slot, even if the pool was just prefilled. Below capacity, a creating call checks for missed home
history entries before allocating but can still create **before** checking other partitions.
The lookahead does not limit the remaining search. Lost hints can still require a full slot scan;
a miss is not proof of a leak. More partitions do not increase capacity. The history is not a
delivery queue and does not guarantee FIFO reuse.

## Registration and capacity

The registry keeps one unnamed pool per class. `getOrCreate(name, type, config)` creates a separate pool
per class and non-blank name. The first registration wins, including its factory and reset hook.

- The unnamed defaults are capacity 256, no spares and a 30-second wait diagnostic interval. Default partitions
  round the processor count (capped at eight) up to a power of two, then cap it at the largest power of two
  that fits the capacity.
- `PoolConfig` accepts capacity 1–16,777,215 and partitions 1–65,536. Partitions round **up** to a power of
  two and must then fit capacity. Spares range from zero to capacity minus one. A zero diagnostic interval
  disables long-wait notices, not counters; negative intervals are invalid.
- Conflicts compare capacity, normalised partitions, spare count, diagnostic interval, reset **presence**
  and `configId`, not callback identities. Change the ID when callback semantics change. By default the
  registry warns once and keeps the original pool. A conflicting request with `strictRegistration=true`
  or JVM property `-Dmongoose.pool.strictRegistration=true` throws `IllegalStateException`.
- `effectiveSettings(type)` or `effectiveSettings(type, name)` returns an optional `PoolSettings` with
  capacity, partitions, reset presence and configuration ID. Removing the matching registration closes that
  pool: waiting and later acquisitions fail with `IllegalStateException`, free stock is retired and
  outstanding borrows retire on return.
  A new registration does not inherit them.

### Size for simultaneous borrows

Budget for **distinct** messages held by producers (including paused sends), queues, active callbacks and
other owners. Add burst headroom and reserved spares. A fan-out to four queues costs four queue references
but only one payload slot until the slowest reader finishes. Count an independent mapped output against
its own pool. For example, 40 distinct queued or processing messages, two being prepared, six burst slots
and two spares require capacity 50. Only 48 slots are borrowable, even before the spares are populated.

## Ownership and reset

The factory must return a fresh non-null object with its own stable `PoolTracker`. Extend `BasePoolAware`
or implement `PoolAware.getPoolTracker()` as a non-blocking, allocation-free, side-effect-free field read.
Never share a tracker between instances or replace it during reset.

1. Borrowing gives the caller one live reference. For local work, release it once with `releaseReference()`
   or close an `AutoCloseablPoolAware` borrow. Plain `PoolAware` has no `close()`.
2. On a normal publish the publisher takes the sender's reference. It retains one more per target **before**
   offering, keeps it across offer retries and releases it if the offer is abandoned. It holds its own
   reference through fan-out, even if an early consumer finishes immediately.
3. Each accepting queue owns its reference until the agent finishes dispatch to all its processors or
   discards the item during cleanup. Handlers read only. Copy values for later use, including asynchronous
   callbacks, logging and persistence. Copy mutable contents, not just their enclosing object.
4. The last release runs the optional reset hook once before reuse, on whichever thread released last.
   Clear references, lengths and flags; keep reset fast, non-blocking and safe across concurrent objects.
   A failed reset retires the object instead of exposing dirty state. Ordinary failures are counted and
   logged at a limited rate; a `VirtualMachineError` propagates after retirement. Never retry release.

For a separate shared handoff, capture the tracker and its `stamp()` while owning the borrow. Store both
outside the reusable object. Call `retain(stamp)` **before** handing it off, undo that retain on failed
handoff and have the recipient `release(stamp)` once on success. Keep the original reference balanced too.
A stale retain throws; a stale release returns `false` without decrementing a later borrow. A stamp identifies
a borrow on one tracker, not a holder: it cannot catch a double release while another holder is still live.
An exhausted stamp retires the instance rather than wrapping.

Legacy `acquireReference()`, `releaseReference()` and `close()` cannot detect reuse through an old alias.
`returnToPool()` does nothing for a bound tracker. Direct `ObjectPool.release` and `ObjectPool.removeFromPool`
throw; use the tracker. Do not wrap a transfer in automatic close or an unconditional release.

A paused `tryPublish` returns `false` and leaves the borrow with the source. A deadline refusal from
`publish` consumes it, even though no queue accepted the item. See
[Retry the right thing](../example/how-to/how-to-object-pool.md#3-retry-the-right-thing).

## Mapping and replay

The publisher follows one payload through `NamedFeedEvent.data()`, `BroadcastEvent`, `ReplayRecord`,
`JournalledItem` and `PositionedItem`. It does not search arbitrary fields or collections. Never hide a
borrow there. Keep wrapper chains shallow and acyclic. Envelope snapshots isolate readers from changes to
the wrapper, not from writes to the shared payload.

| Mapper result | Ownership |
| --- | --- |
| The input itself | The publisher continues with the original reference. |
| `null` or an ordinary mapper exception | The publisher releases the input and skips delivery. Mapper failures are reported. |
| Independent value or different pooled borrow | The publisher releases the input and takes the result. The mapper must clean up any borrow it never returns. |
| Different envelope with the same tracker | Use `OwnershipTransferringMapper`. It transfers the existing reference without retaining or releasing it. An ordinary mapper's alias is rejected before transfer; the caller still owns the input. |

For example, to wrap a live message for delivery with an `EventToQueuePublisher<Message>`:

```java
publisher.setDataMapper((OwnershipTransferringMapper<Message, Object>)
        message -> new NamedFeedEventImpl<Message>("prices", message));
```

Use independent, unpooled data for `publishReplay`. A pooled payload, even nested in a recognised wrapper
or already detached, causes `IllegalArgumentException` before any replay offer. No reference transfers:
the caller must release any live borrow. A top-level `ReplayRecord` submitted for mapping is also checked.
Encode journal data into independent bytes before returning from the codec. Never save a live event for replay.

### Custom event envelopes

The exact `NamedFeedEventImpl` type supports a pooled payload on live dispatch. Its envelope is copied,
including event time.
**Custom implementations of `NamedFeedEvent` and subclasses of `NamedFeedEventImpl`, `BroadcastEvent`
or `ReplayRecord` must implement `RetentionCopy` even for unpooled data.** This applies inside other
envelopes and during synthetic replay. Neither the custom carrier nor its payload may be pooled.
Each `copyForRetention()` call
must return a fresh, independent instance of the same runtime class with the payload, metadata and custom
fields preserved. Copies may themselves be copied per reader. Do not return `this`, mutate the original
or rely on a base-class clone. Invalid custom envelopes are rejected, not flattened. For a rejected direct
pooled input the caller still owns the borrow. Migrate to the exact standard envelope or copy to unpooled
values before building a custom event.

## Event log and allocation costs

**Live publication** and **explicit caching** have different lifetimes:

- With `setCacheEventLog(true)`, published items are logged before startup completes. Continuing afterwards
  requires `setRetainEventLogAfterStart(true)`; this can grow without bound. To log a live pooled item,
  the **whole mapped event** must implement `RetentionCopy` and return an independent, non-null, unpooled
  value. A copier on a nested payload alone is insufficient. A missing, invalid or failing copy normally
  produces a warning and skips that log entry; live dispatch continues. There is no automatic `toString()`
  fallback. An ordinary unpooled value may be retained as-is, so keep it immutable.
- With logging enabled, `cache(item)` instead tries to **detach** the mapped pooled item before numbering or
  journalling. Pre-start `publishOrCache` and `tryPublish` also use the cache path. With logging disabled,
  the cache path consumes and releases a live mapped borrow without retaining it.
- `tracker.detach(stamp)` requires sole ownership. On an agent it needs a ready spare, which becomes regular
  stock. Replenish off-thread. Elsewhere it may call the factory synchronously; a replacement failure does
  **not** undo detachment. A detached object is permanently outside reference counting. Never release it.
- A synchronous detach refusal (`false` from the tracker) makes `cache` throw `IllegalStateException`.
  For the same borrow the caller keeps its reference. The publisher cleans up an independent mapped output
  or an already accepted deferred submission instead. Do not infer ownership from an exception alone.
- `InMemoryEventSource.offer` transfers ownership to the source. If a pre-start cache cannot detach the
  mapped borrow, the agent holds it at the head without running the mapper again. Later offers wait behind
  it. After startup the agent publishes it live, so it is not in the pre-start log. If pre-start history is
  required, map to an independent unpooled value or supply enough spares and sole references. Closing the
  agent releases the held borrow and queued inputs. An offer rejected after close leaves ownership with
  the caller. `publishNow` also rejects after close; otherwise it bypasses that queue and follows the
  synchronous rules above.

Pooling reduces payload allocation. Creation, replacement, wrapper snapshots at mapping and per
target, custom copies, log entries, positioning, journal encoding and diagnostics can allocate. Profile the
configured path, including fan-out. Detached data and retained copies live outside the pool's capacity limit.

## Exclusive service moves

In a move, the sender transfers its one reference without an extra retain. If a handoff fails before
transfer, the sender still owes cleanup. Never use a moved reference, even to check its stamp.
`ServiceJobRing` is a separate bounded single-sender, single-writer channel, not publisher fan-out.
Begin one batch with a positive increasing ID. Stage sole, unretained borrows with their stamps, using
consecutive job ordinals from one. Once staged, stop accessing every alias. A rejected stage adds nothing;
a successfully staged borrow cannot be staged twice.

- `trySend` moves ownership when the slot is published, possibly **before the call returns**. On success,
  keep only the token. The writer may read chunks only inside `write`. The winning receiver, cancellation
  or shutdown path handles cleanup. Never reclaim a sent chunk on timeout.
- On `NOT_SENT`, the sender still owns staging. Call `discardStaged(batch, ordinal)` once for unsent work,
  including during shutdown. A full ring abandons the batch. `abandon(batch)` alone does not clean staging.
- Poll `tryComplete(batch)` to drain replies. Only `true` permits publication, not a write or a single reply.
  On failure or timeout abandon the batch, discard unsent staging and retry with fresh borrows and a higher
  batch ID. Treat partial writes as uncommitted. The channel does not provide storage durability.

## Diagnose exhaustion

Reuse a caller-owned `PoolStats` and call `pool.stats(stats)` from a monitoring thread. Only `live` and
`creating` are sampled atomically together. `availableCount()` is an observation, never a reservation.
It adds the hinted counts to a scan of up to eight direct cells per partition. Multi-partition
history pools count returns against the slot's partition, even if another thread returns the object.
Other pools use one counter. A return can be counted just before publication. Only a successful
slot claim followed by the tracker checks gives a borrower ownership. An exhausted probe can read
one count per partition to decide whether a recovery scan is needed. Keep monitoring off the
per-message path.

| Signal | What to check |
| --- | --- |
| `available`, `live`, `creating`, `spares` | Live includes borrowed, free and spare objects. Low availability below capacity may mean cold stock, spent spares or retirement. Check prefill and replenish. |
| `probeMisses`, `waiters`, `waits`, `timeouts`, `interruptions` | Compare failed probes, current waiters and cumulative waits with queue backlogs and paused sends. If stock stays low after draining, trace outstanding references. |
| `factoryFailures`, `resetFailures`, `retired` | Repair the factory or reset hook before replenishing. Removal also retires inventory. |
| `rejectedStale`, `lateRelease`, `rejectedDirectRelease`, `invariantFaults` | Investigate stale aliases, duplicate cleanup, direct returns and tracker identity. |
| `configConflicts`, `capacity`, `partitions`, `queueSlots`, `spillSlots` | Check the winning registration. The conflict flag counts the first warning; `queueSlots` counts physical history or queue positions, not extra objects. |

## Related APIs

- [ObjectPool]({{source_root}}/main/java/com/telamin/mongoose/service/pool/ObjectPool.java) and
  [ObjectPoolsRegistry]({{source_root}}/main/java/com/telamin/mongoose/service/pool/ObjectPoolsRegistry.java)
- [PoolAware]({{source_root}}/main/java/com/telamin/mongoose/service/pool/PoolAware.java) and
  [PoolTracker]({{source_root}}/main/java/com/telamin/mongoose/service/pool/impl/PoolTracker.java)
- [EventToQueuePublisher]({{source_root}}/main/java/com/telamin/mongoose/dispatch/EventToQueuePublisher.java)
  and [mapping examples](../example/how-to/how-to-data-mapping.md)
