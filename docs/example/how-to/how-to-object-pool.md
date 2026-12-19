# How to publish pooled events (for event source authors)

This guide, aimed at event source authors, shows how to publish events using the global Object Pool. The framework manages
reference counting and return-to-pool automatically across multiple threads. A Zero‑GC hot path is possible if the event
source uses the object pool as the source of event instances. In the example below, the pool is used to publish events at 
a rate of four million per second with Zero‑GC.

If you need the low-level details of the pool internals (capacity, partitions, MPMC queues, reference counting
implementation), see the Architecture and design page: [Object pooling](../../architecture/object_pooling.md).

## Quick start

1) Define your pooled message type that extends BasePoolAware:

```java
public static class PooledMessage extends BasePoolAware {
    public String value;

    @Override
    public String toString() {
        return "PooledMessage{" + value + '}';
    }
}
```

2) Create a PooledEventSource that receives an injected ObjectPoolsRegistry. Use the ObjectPoolsRegistry to create an
   ObjectPool and publish the event. The framework manages the references from then on, and the last holder to release the object returns it to the pool:


```java
public static class PooledEventSource extends AbstractEventSourceService<PooledMessage> {
    private ObjectPool<PooledMessage> pool;

    public PooledEventSource() {
        super("pooledSource");
    }

    @ServiceRegistered
    public void setObjectPoolsRegistry(
        ObjectPoolsRegistry objectPoolsRegistry, 
        String name) {
        this.pool = objectPoolsRegistry.getOrCreate(
                PooledMessage.class,
                PooledMessage::new,
                pm -> pm.value = null
        );
    }

    /**
     * Publish a message value. The framework acquires and releases references as the
     * message passes through queues and consumers; the object is returned to the pool
     * by the last release, once every queue's consumer has dispatched it.
     */
    public void publish(String value) {
        PooledMessage msg = pool.acquire();
        msg.value = value;
        output.publish(msg);
        // No manual release needed; the framework manages references after publish
    }
}
```

4) Create a main method that wires the EventSource into the server, boots the server and then calls publish:

```java
public static void main(String[] args) throws Exception {
    PooledEventSource source = new PooledEventSource();

    MongooseServerConfig cfg = new MongooseServerConfig()
            .addProcessor("thread-p1", new MyHandler(), "processor")
            .addEventSource(source, "pooledSource", true);

    MongooseServer server = MongooseServer.bootServer(cfg, rec -> {});

    // Publish a few messages; the framework handles pooling
    source.publish("hello-1");
    source.publish("hello-2");
    source.publish("hello-3");
}
```

5) Full end-to-end example with a real EventSource (this guide mirrors it):
- [PoolEventSourceServerExample.java]({{source_root}}/test/java/com/telamin/mongoose/example/objectpool/PoolEventSourceServerExample.java)
- Complete how-to example: [Object Pool Example](https://github.com/telaminai/mongoose-examples/blob/229e01e2f508bdf084a611677dc93c1174c96bdc/how-to/object-pool)

What it shows:

- A PooledMessage that extends BasePoolAware so it already has a PoolTracker.
- An EventSource (extends AbstractEventSourceService) that obtains an ObjectPool via ObjectPoolsRegistry (injected using @ServiceRegistered).
- Publishing without try-with-resources; the framework handles object pooling across threads automatically.
- A simple handler and a main() method you can run from your IDE.

## How the framework handles pooling across threads

On a thread that cannot wait for capacity, use the built-in pool's `tryAcquire()` before reading the input:

```java
var message = pool.tryAcquire();
if (message == null) {
    return; // yield; retry on a later turn without advancing the source
}
// Fill message and publish once. Release it yourself if abandoned before hand-off.
```

This is not a per-subscriber isolation guarantee. The factory can still run. Use a bounded factory and
handle exhaustion according to the feed policy. A failed reset retires the instance rather than recycling dirty data.

- When you publish a pooled object, the reference that `acquire()` gave you passes to the publisher. The publisher takes one
  reference for each queue it offers the object to, and only then drops its own. Each queue's consumer drops its reference
  after the object has been dispatched to every processor on that queue.
- The sender does not need to call releaseReference() after publishing. The object is returned to the pool by the release
  that takes the count to zero, whichever holder that is (a queue's consumer, or the publisher when no queue took it).
- When logging a live publish, a bare pooled object becomes a String snapshot. A named envelope containing pooled data
  is refused instead: pass an independent snapshot. The refused publish consumes its reference; do not release it again. An object
  given to `cache()` is detached from the pool (via removeFromPool) and cached as-is, while the pool stages a fresh
  replacement instance; a detached object's references are no longer counted.
- Calls to returnToPool() are safe and idempotent; the object is returned only once the reference count reaches zero.
- At capacity, `acquire()` waits until an instance is returned; it never returns null. A pooled object that is never
  released shows as a publisher waiting in `acquire()` once the pool has run dry.

## Important constraints (read this!)

- Publisher MAY NOT continue to use the pooled object after it has been published within the scope of the publishing
  method. If you need to keep data, copy out the fields you require before publishing.
- Receivers MAY NOT retain the event object beyond the onEvent handler or the current event cycle. The pooled instance
  may be
  reclaimed and reused by the framework after the cycle completes. If you need to keep data, copy out the fields you
  require.
- When passing ownership to an additional component, reserve its reference with `acquireReference()`
  **before** making the object visible. Release each reference exactly once, including abandoned offers.
  An old alias cannot distinguish a later borrow. Unsubscribe a reader before closing it.

## Troubleshooting tips

- If an object is not returned to the pool, check for a missing releaseReference() in one of your consumers or caches.
- For high fan-out or bursts, consider increasing capacity/partitions when creating the pool.

### Runtime metrics output in the example

The example publishes at high rate and prints progress every 1,000,000 messages, including GC and heap memory stats. 
Example output with a 250 nanosecond pause between messages, equivalent to 4 million messages per second:

```
Processed 12000000 messages in 252 ms, heap used: 23 MB, GC count: 0
Processed 13000000 messages in 254 ms, heap used: 23 MB, GC count: 0
Processed 14000000 messages in 253 ms, heap used: 23 MB, GC count: 0
Processed 15000000 messages in 251 ms, heap used: 23 MB, GC count: 0
Processed 16000000 messages in 251 ms, heap used: 23 MB, GC count: 0
Processed 17000000 messages in 250 ms, heap used: 23 MB, GC count: 0
Processed 18000000 messages in 250 ms, heap used: 23 MB, GC count: 0
```

For design and performance details, see:
- Architecture and design: [Object pooling](../../architecture/object_pooling.md)
