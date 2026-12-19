# Unreleased changes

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
