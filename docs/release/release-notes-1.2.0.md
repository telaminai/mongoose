# Mongoose 1.2.0

Java 21. Available from the [Fluxtion public Repsy repository](https://repo.repsy.io/mvn/fluxtion/fluxtion-public).

## Pooled event migration from 1.1.4

**Review wrapping mappers before upgrading.** When a mapper wraps the same pooled input in a
supported envelope, its reference now moves with it. Remove any compensating `acquireReference()`
used solely to keep that input live. Otherwise each publication leaks one reference and a bounded
pool can eventually stall. Remove compensating releases when filtering, replacing or failing a
supported envelope input: the publisher releases it. Keep genuine independent retains and release each once.
Likewise, remove compensating releases after `publishReplay`, even if all offers fail.

When a publish would retain the mapped event, a named envelope containing a pooled payload now
throws `IllegalArgumentException` before sequencing, consuming the handed-over reference. This
includes direct `publish` on a caching feed before startup. Before startup, `tryPublish` and
`publishOrCache` follow explicit cache semantics instead. Other tracked envelopes (including
broadcast and positioned inputs) now log a String, not a typed replayable copy. Use an independent snapshot. See
[object pooling](../architecture/object_pooling.md) for other envelopes and explicit caching.

### Behaviour changes

- **Cached positions take priority.** If a never-drop queue blocks a cached position, a later
  push is dropped and counted once per target. The cached position stays pending. Use
  `tryPublish(item, position)` for retryable inputs. If it returns `false`, keep the item and
  its position and retry later.
- **Subscription changes must wait.** On a feed with a source committer, adding or removing a
  subscriber from a callback during a publication commit throws `IllegalStateException`.
  Schedule the change after publication returns. See [event flow](../architecture/event-flow.md).
- **Failed resets retire the instance.** The built-in pool restores capacity instead of recycling
  a dirty object. It reports ordinary reset failures; an `Error` propagates from a direct release.
  The reference has already been consumed. Do not release it again.
- **Detach only while borrowed.** Calling `removeFromPool()` after return throws
  `IllegalStateException`. Multiple holders detaching the same live instance cause only one replacement.
- **Factories must return an instance.** If the factory returns `null`, both `acquire()` and
  `tryAcquire()` throw `NullPointerException`. A failed creation restores the capacity reservation.

### New APIs

- `ObjectPool.tryAcquire()` tries once without waiting for a return. The built-in pool may still
  call the factory. A `null` result means no reference was acquired, including under contention;
  it does not prove exhaustion. Third-party pools must override the default, which throws
  `UnsupportedOperationException`.
- `PoolTracker.lateReleaseCount()` counts releases observed after return across all pools in the
  class loader. It excludes detached instances and cannot detect a stale release after re-borrow.

## Earlier release notes

The dispatch allocation patch is assigned to [Mongoose 1.1.1](release-notes-1.1.1.md).
The feed caught-up signal and the at-least-once file feed changes are described in
[Mongoose 1.1.3 (unreleased)](release-notes-1.1.3.md).
Qualification and publication status must be read from its release evidence; this pointer does not claim it has shipped.

## No Chronicle usage analytics

Chronicle Queue (used by audit capture) sends a usage event to Google Analytics each time a queue is opened,
and writes a client id file, `~/.chronicle.analytics.client.id`, in the user's home directory. Mongoose
applications now make no such calls, with no setting needed:

- Mongoose no longer brings `net.openhft:chronicle-analytics` onto the classpath (it is excluded from
  `chronicle-queue`). Without that jar Chronicle's analytics client is a no-op. A build rule fails if the jar
  comes back.
- `MongooseServer` and the audit capture service set `chronicle.analytics.disable=true` before any queue is
  opened, for applications that bring the jar back through another dependency. A value you set yourself, for
  example `-Dchronicle.analytics.disable=false`, is left as it is.
