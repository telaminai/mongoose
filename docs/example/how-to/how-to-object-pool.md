# How to publish pooled events

Treat each borrow as one reference you owe back. **Close it if it stays local. Hand it over if you publish.**
Closing on scope exit after a handoff can recycle the message while a slow subscriber still needs it.

## 1. Register and warm a pool

Use a fresh instance per factory call. This message extends `BaseAutoCloseablePoolAware` so we can also
show local cleanup. For publication alone, `BasePoolAware` is sufficient. Both supply a stable tracker.

```java
import com.telamin.fluxtion.runtime.annotations.runtime.ServiceRegistered;
import com.telamin.mongoose.exception.PublishRefusedException;
import com.telamin.mongoose.service.extension.AbstractEventSourceService;
import com.telamin.mongoose.service.pool.*;
import com.telamin.mongoose.service.pool.impl.BaseAutoCloseablePoolAware;
import com.telamin.mongoose.service.pool.impl.Pools;

public final class PriceSource extends AbstractEventSourceService<PriceSource.Message> {
    static final class Message extends BaseAutoCloseablePoolAware {
        String symbol;
        long ticks;

        void reset() {
            symbol = null;
            ticks = 0;
        }
    }

    private ObjectPool<Message> pool;

    PriceSource() {
        super("prices");
    }

    static ObjectPool<Message> messages(ObjectPoolsRegistry registry) {
        var config = new PoolConfig<>(Message::new, Message::reset,
                256, 4, 0, "price-v1", true, 30_000);
        return registry.getOrCreate("prices", Message.class, config);
    }

    @ServiceRegistered
    public void register(ObjectPoolsRegistry registry, String serviceName) {
        pool = messages(registry);
    }

    boolean submit(String symbol, long ticks) {
        Message message = pool.tryAcquire();
        if (message == null) return false;  // Keep the source data for later.
        message.symbol = symbol;
        message.ticks = ticks;
        output.publish(message);           // No close or release here.
        return true;                       // Submitted, not proof of delivery.
    }
}
```

Before booting the server, warm the same registry the server injects. Run this on the setup thread:

```java
ObjectPool<PriceSource.Message> prices = PriceSource.messages(Pools.SHARED);
int created = prices.prefill(256);
```

The configuration specifies capacity, partitions, reserved spares, configuration ID, strict registration
and the wait diagnostic interval in milliseconds. Here all 256 slots can serve borrowers. If explicit
caching on an agent needs two spares, reserve two and budget for only 254 ordinary borrows. Register
consistently: the first settings win. Inspect them with
`Pools.SHARED.effectiveSettings(PriceSource.Message.class, "prices")`.

Connect the source and subscribers as in
[PoolEventSourceServerExample.java]({{source_root}}/test/java/com/telamin/mongoose/example/objectpool/PoolEventSourceServerExample.java).
That example uses an unnamed pool and a dedicated publishing thread. Here, call `submit` only after
registration and startup. Its `false` means **no borrow**: yield to other work and try the source data
again later. This example bounds acquisition only; queue admission follows the feed's overload policy.

## 2. Choose how to handle an empty pool

- On an agent use `tryAcquire()`. It never creates. Do not loop until it succeeds: the same agent may
  need to drain a queue to free a message.
- Off the agent, `tryAcquireOrCreate()` can run the factory and returns `null` if no stock or creation
  permit is available. Plain `acquire()` can create and can wait indefinitely at capacity.
- To limit waiting for **existing** stock on a worker, use a timed borrow. This example decodes a
  price for local validation only, so try-with-resources releases exactly one reference:

```java
boolean fitsLimit(java.nio.ByteBuffer input, long limit) throws Exception {
    try (Message local = pool.acquire(2, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        local.ticks = input.getLong(input.position());
        return local.ticks <= limit;
    } catch (PoolExhaustedException exhausted) {
        if (exhausted.interrupted()) throw exhausted; // Interrupt flag is still set.
        return false;                                // Fail closed on timeout.
    }
}
```

The method belongs inside `PriceSource`. With plain `BasePoolAware`, use
`local.getPoolTracker().releaseReference()` in a local-only `finally` instead. If preparing a message
can fail, clean it up on **preparation** failure, before calling the publisher. Never put a publishing
call inside that cleanup scope.

## 3. Retry the right thing

For valid messages, distinguish these outcomes. See the [mapping and replay rules](../../architecture/object_pooling.md#mapping-and-replay)
for inputs rejected before ownership transfers.

| Outcome | What the source owns | Next action |
| --- | --- | --- |
| `publish(message)` returns | No submitted reference | Do not read, close or release the message. |
| `tryPublish(message, position)` returns `true` | No submitted reference | Advance according to the feed policy. Filtering, caching or a queue drop can also return `true`. |
| `tryPublish(message, position)` returns `false` | The same borrow and position | Nothing committed for this item. Retry both later, or release once if abandoning. |
| `publish` throws `PublishRefusedException` | No submitted reference | No queue received it, but the reference was consumed. Rebuild from saved values in a fresh borrow. |

### Pause and resume

For a source that can pause, keep at most one pending message. Add these members to `PriceSource` as an
alternative to `submit`. Use one source thread after startup with the default identity mapper.

```java
private Message pending;
private Object pendingPosition;

enum Outcome { NO_STOCK, PAUSED, TAKEN }

Outcome offer(String symbol, long ticks, Object position) {
    if (pending != null) throw new IllegalStateException("Resume the pending item first");
    Message message = pool.tryAcquire();
    if (message == null) return Outcome.NO_STOCK;
    message.symbol = symbol;
    message.ticks = ticks;
    pending = message;
    pendingPosition = position;
    return resume() ? Outcome.TAKEN : Outcome.PAUSED;
}

boolean resume() {
    if (pending == null) return true;
    Message message = pending;
    Object position = pendingPosition;
    pending = null;
    pendingPosition = null;
    if (output.tryPublish(message, position)) return true;
    pending = message;                 // A pause leaves the borrow with us.
    pendingPosition = position;
    return false;
}

void abandonPending() throws Exception {
    Message local = pending;
    pending = null;
    pendingPosition = null;
    if (local != null) local.close();
}
```

On `NO_STOCK`, call `offer` later with the original input. On `PAUSED`, call `resume()` on later duty
cycles until it returns `true`. Keep the position independent of the reusable message. On shutdown or
abandonment call `abandonPending()` and leave the unprocessed position uncommitted. A drop after an
offer is **not** a pause: inspect
`output.droppedCount()` or `output.droppedCount(queueName)` to detect losses.

### Deadline refusal

For a worker using `BLOCK_WITH_DEADLINE`, keep the immutable symbol and primitive price **before** sending.
The following method uses the original `submit` method. A `false` result means schedule a bounded retry
with the same values, not with a saved message reference.

```java
boolean submitOrRetryLater(String symbol, long ticks) {
    try {
        return submit(symbol, ticks);
    } catch (PublishRefusedException refused) {
        if (refused.reason() == PublishRefusedException.Reason.DEADLINE) return false;
        throw refused;
    }
}
```

A new borrow may be the very same Java instance, already reset. Initialise every field again.
`refused.item()` describes the mapped type, not the payload. Handle shutdown, interruption and unavailable
targets explicitly. See [Configuring overload and loss](../../guide/overload-configuration.md) and
[PoolExampleTest.java]({{source_root}}/test/java/com/telamin/mongoose/dispatch/PoolExampleTest.java)
for the queue and ownership cases.

## 4. Keep data safely

A handler borrows a view for the callback. Do not release the queue's reference. Save `ticks` and the
immutable `symbol`, not the `Message`; copy any mutable buffers. For example, to keep a price in the
event log while publishing the live message, add this record to `PriceSource`, make `Message` implement
`RetentionCopy` and add the method to `Message`:

```java
record Price(String symbol, long ticks) {}

// Inside Message:
@Override
public Price copyForRetention() {
    return new Price(symbol, ticks);
}
```

Enable [event logging](../../architecture/object_pooling.md#event-log-and-allocation-costs) separately.
Consumers of the saved data must accept `Price`, not `Message`. For
synthetic replay, put only the independent value in a `ReplayRecord`. Explicit `cache` uses detachment,
not this copy hook. If mapping changes the event, retention applies to the **mapped** event. Rewrapping
the same borrow requires `OwnershipTransferringMapper`; custom named, broadcast and replay envelopes
must be unpooled and supply type-preserving `RetentionCopy` implementations. Snapshots and wrappers can allocate.

## 5. Check capacity under load

Sample `pool.stats(stats)` into a reusable `PoolStats`. If `probeMisses` or `timeouts` rise, compare
`available`, `live` and `waiters` with queue depth and paused messages. Check `resetFailures` and
`retired` before increasing capacity. Fix failed resets, then call `replenish()` off the agent thread.
If nothing is queued and borrows are still outstanding, check local cleanup and abandoned retries.

See [Object pooling architecture](../../architecture/object_pooling.md) for sizing, checked references,
exclusive service moves, mapper rejection, replay and cache compatibility.
