# Object pooling architecture


This document describes how the Mongoose Server object pool works under the hood. It is intended for developers who need
a deeper understanding of reference counting, pooling queues, partitions, and integration points with the runtime.


- PoolAware: marker interface implemented by pooled objects. Implementations must expose a PoolTracker via getPoolTracker(). The framework manages lifecycle; event authors do not need to use try-with-resources.

- PoolTracker: manages reference counting for a pooled object and coordinates return to the originating pool.
    - acquireReference(): increment the reference count.
    - releaseReference(): decrement the reference count; the release that takes it to zero returns the object to its pool. The count never goes negative: a release with no reference held, while the object is out of the pool, throws IllegalStateException; a late release after the return is a no-op.
    - returnToPool(): compatibility no-op. The last release owns the return; this optional legacy call never changes a later borrower's ownership.
- ObjectPool<T extends PoolAware>: creates and recycles instances of T. When an instance is acquired, its PoolTracker is initialised with the originating pool and the reset hook, and ref count is set. When returned, an optional reset hook is invoked and the instance is placed on the pool’s free list.
- ObjectPools: a shared registry mapping a class to a single ObjectPool instance. Provides convenient getOrCreate overloads to configure capacity and partitions.

## Diagram of object pooling flow 

```mermaid
flowchart TB
  subgraph Publisher[Event feed]
    EV[Manually acquires<br>pooled msg]
  end

  subgraph Server[Handler processor agent]
    direction LR
    Q[(SPSC Queue)]
    DISP[Event handler dispatcher]
    HND[Handler<br>Process msg in event cycle]
  end

  POOL[[ObjectPoolsRegistry]]

  EV -- acquire pooled msg --> POOL
  DISP -- auto release pooled msg --> POOL
  EV -- publish --> Q
  Q --> DISP --> HND
```

## Capacity, partitions, and queues

- Capacity bounds managed instances, not lifetime factory calls or objects retained outside the pool. A failed creation restores its reservation. A factory must supply a fresh instance with its own stable tracker.
- Partitions: the pool’s free list is partitioned to reduce cross-thread contention; each partition is a bounded, lock-free MPMC queue using org.agrona.concurrent.ManyToManyConcurrentArrayQueue.
- Default partitions: by default, partitions ~= min(available processors, 8) rounded to a power of two. You can specify both capacity and partitions explicitly via ObjectPools.getOrCreate(type, factory, reset, capacity, partitions).

### Free list
- The pool maintains an array of MPMC queues (freePartitions). The current thread computes a home partition index and tries to poll/offer there first, then steals from others under pressure.
- Offer never blocks permanently: if a partition is temporarily full, the pool rotates to the next partition to avoid stalls.

## Lifecycle and reference counting

- Acquire: pool.acquire() returns a pooled instance. Internally, if a free instance is available it is used; otherwise, the pool may create a new instance up to capacity. The instance’s tracker.init(...) sets refCount to 1 and clears the returned flag.
- Additional references: any component that intends to hold a reference (e.g., a queue, cache, or consumer) must call acquireReference() and later releaseReference().
- Origin release: no action is required by the sender. The reference acquire() handed out passes to the publisher on publish; the publisher holds it until every target queue holds its own reference, then releases it.
- Returning to pool: the release that takes the count to zero returns the instance, exactly once per cycle. returnToPool() is retained as a safe no-op for legacy callers; it never attempts a second return, including after another thread has acquired the instance again.
- Exhaustion: at capacity, acquire() waits (spin, then yield) until an instance is returned and never returns null. A leaked reference therefore shows as a publisher waiting in acquire() for good once the pool has run dry.
- Exhaustion without waiting: the built-in pool's `tryAcquire()` scans the partitions once and makes at most one creation reservation attempt. Null means retry later, not proof the pool is empty. It may run the supplied factory; keep that callback bounded. Third-party implementations must opt in or the default throws `UnsupportedOperationException`.
- Reset: if the reset hook throws, the final release retires the dirty instance and restores capacity. Ordinary failures are reported; errors propagate. Do not retry a consumed reference.

## Integration with dispatch/pipeline

- EventToQueuePublisher and caches: an item given to cache() is detached from the pool (via PoolTracker.removeFromPool), replaced by a fresh instance in the pool, and cached as-is; a detached item's references are not counted. For each queue write, a reference is acquired before the offer and released if the offer is abandoned.
- Publisher: holds the origin reference until every queue has its reference, then releases it (telaminai/mongoose#54: released first, the first consumer to finish could recycle the item while it was still being offered to the next queue).
- Consumers: EventQueueToEventProcessorAgent releases its queue's reference after the event has been dispatched to every processor on that queue, never before; the last release returns the event to its pool.
- Mapping: a mapper may wrap or unwrap the same pooled payload. The publisher transfers the existing reference, not another one. A filter, failed mapping or different owner releases the input. When a publish would append a named envelope with pooled data to the log, it throws `IllegalArgumentException` before sequencing or offering it and consumes the transferred reference. Do not release it again. Publish an independent snapshot for retention. Bare pooled publishes still log a String.
- `PoolTracker.lateReleaseCount()` counts calls observed after return across pools in this class loader. Detached no-ops are excluded. It cannot detect a stale release after re-borrow.
- Each item must have a single pooled owner, accessible through stable getters. Named, broadcast, replay, positioned and journal envelopes may nest up to 64 levels. Do not change a wrapper or its payload after hand-off. A pooled replay passes its reference to the publisher just like a live event; each accepted queue takes a reference before the offer, and a failed offer releases it.
- Closing a removed reader must leave a shared queue to its remaining readers. Stop or unsubscribe the producer before the last reader discards the backlog.
- Detach requires a live reference. Holders caching the same object trigger one replacement, not one per cache. If the replacement factory fails, the original stays detached and the next acquisition can create lazily. Detached data is shared, not deep-copied.

## Threading model and safety

- Multi-producer/multi-consumer: the pool’s free list is MPMC with partitioning to reduce cache contention.
- Reserve a new reference **before** handing it to a second thread, while you still own yours. Do not race an unowned alias with the last release. A late release after re-acquisition can release the next owner's reference.
- Unsubscribe or stop the producer before closing and draining a reader. A still-bound queue can refill after close. Size for simultaneous queue backlogs and in-flight references: one slow reader can exhaust a shared pool even when other readers keep up.
- Legacy return: returnToPool() is always a no-op; final return occurs when the last holder releases.

## Configuration notes

- Default capacity is 256. Busy pipelines with multiple queues may benefit from 1024+, or higher for very high fan-out. Using powers of two is recommended.
- Example configuration:

```java
ObjectPool<MyType> pool = Pools.SHARED.getOrCreate(
    MyType.class,
    MyType::new,
    obj -> obj.reset(),
    1024, // capacity
    8     // partitions (power of two recommended)
);
```

## Related source

- [PoolAware]({{source_root}}/main/java/com/telamin/mongoose/service/pool/PoolAware.java)
- [PoolTracker]({{source_root}}/main/java/com/telamin/mongoose/service/pool/impl/PoolTracker.java)
- [ObjectPool]({{source_root}}/main/java/com/telamin/mongoose/service/pool/ObjectPool.java)
- [ObjectPoolsRegistry]({{source_root}}/main/java/com/telamin/mongoose/service/pool/ObjectPoolsRegistry.java)
- End-to-end example using a pooled EventSource: [PoolEventSourceServerExample.java]({{source_root}}/test/java/com/telamin/mongoose/example/objectpool/PoolEventSourceServerExample.java)


## Where object pooling interjects (sequence)

```mermaid
sequenceDiagram
    autonumber
    participant Src as EventSource 
    participant Pool as ObjectPool
    participant Msg as Pooled object 
    participant Pub as EventToQueuePublisher
    participant Q as Queues/Cache
    participant C as Consumers

    note over Src: Manual: src acquires pooled object
    Src->>Pool: acquire
    Pool-->>Src: Msg tracker.init, refCount=1

    note over Src: Manual: mutate and publish
    Src->>Pub: publish Msg

    note over Pub,Q: Automatic: the publisher holds the reference acquire handed over
    loop each target queue
        Pub->>Msg: tracker.acquireReference (the queue's reference)
        Pub->>Q: offer Msg
        alt offer dropped (queue full past the spin bound)
            Pub->>Msg: tracker.releaseReference (the queue's reference)
        end
    end
    Pub->>Msg: tracker.releaseReference (the publisher's own, in a finally)

    note over Src: After publish the sender holds no reference<br> and must not touch the object again

    note over C: Automatic: each queue's agent releases after dispatch to every processor
    Q-->>C: deliver Msg
    C->>Msg: tracker.releaseReference (in a finally)

    alt this release took refCount to 0 (the last holder)
        Msg->>Pool: release to pool, resetHook (exactly once)
        Pool-->>Pool: resetHook.apply  [optional]
        Pool-->>Pool: offer to free list
    else refCount still > 0
        note over Msg: other holders still read it, it stays out of the pool
    end
```

## Manual vs automatic checklist

- Manual (EventSource author):
    - Acquire from pool: pool.acquire()
    - Set fields on the pooled object
    - Publish to the framework (publisher.publish(msg))
    - The publisher MAY NOT continue to use the object after it has been published within its method scope; the framework manages references from the point of publish onward.
    - No explicit release is required from the origin after publish: the reference acquire handed over passes to the publisher, which releases it once every queue holds its own (or at once, if nothing took the object). There is no end-of-cycle return: the object goes back to the pool on the release that takes the count to zero, whichever holder makes it. A publish whose data mapper throws, or maps the input to something else, releases the input's reference.
    - Do not retain the object beyond the event cycle; copy data if needed.

- Manual (any out-of-band holder):
    - If you take ownership outside the normal pipeline, call tracker.acquireReference() and later tracker.releaseReference().

- Automatic (framework):
    - Publisher acquires a reference for each queue offer, releases it on abandonment, and releases the origin reference after the last queue.
    - Consumers release their reference after dispatch completes.
    - The last release returns the object to the pool.
    - Reset hook executes before the object is placed back on the free list.

## Return-to-pool decision (flow)

```mermaid
flowchart TD
    A[A holder calls releaseReference
    publisher after the last offer, a dropped offer, a consumer after dispatch] --> B{Did this release take refCount to 0?}
    B -- No --> C[Object stays out of the pool
    the remaining holders release later]
    C --> A
    B -- Yes --> E[Execute resetHook if provided]
    E --> F[Offer object to pool free list partitioned MPMC]
    F --> G[Object available for reuse]
```
