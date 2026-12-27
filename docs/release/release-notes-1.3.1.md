# Mongoose 1.3.1

Fixes feed subscriptions that change while the server runs (#113). Nothing else changes from
[Mongoose 1.3.0](release-notes-1.3.0.md).

## What was wrong

- **Leaving one feed left them all.** When a processor unsubscribed from one named feed, it was unsubscribed from every
  feed it read.
- **Removing a feed did not stop it.** A feed removed from the server, or from one processor, kept delivering to the
  processors that had subscribed to it.
- **A stopped processor was not detached** from the feeds it read.

## What changes

- **Unsubscribing** from a feed now affects only that feed. The processor's other feeds, and other processors reading
  the same feed, are left alone.
- **Removing a feed** from a processor now stops that feed delivering to the processor.
  - Each feed undoes only the subscriptions it made itself.
  - A feed removed late, after a new feed has taken its name, does not cut the processor off from the new one.
  - Removing a feed twice does nothing the second time.
- **Stopping a processor** detaches it from its feeds, and nothing is delivered twice.

## Fluxtion runtime

- This release still uses Fluxtion runtime 1.1.4, as 1.3.0 did.
- Two older faults remain with runtime 1.1.4 and 1.1.5. Both are in the runtime and both existed before this release:
  - subscribing to a named feed again, after the last unsubscribe from it, is not passed on to the feed, so nothing is
    delivered;
  - a feed registered later under a name the processor has already left still picks up that subscription.
- Fluxtion runtime 1.1.6 fixes both. This release was tested with runtime 1.1.4, 1.1.5 and 1.1.6. To use 1.1.6 with
  this release, declare `com.telamin.fluxtion:fluxtion-runtime:1.1.6` in your build.
- **If you import `fluxtion-bom` 1.0.85 through 1.0.93, do not override only the runtime version.** These BOMs
  manage Mongoose at 1.1.2 and the runtime at 1.1.4. Set `com.telamin:mongoose` to **1.3.1** as well as
  `com.telamin.fluxtion:fluxtion-runtime` to **1.1.6**, on the dependencies or in your own `dependencyManagement`.
- **Do not use Fluxtion runtime 1.1.6 with Mongoose 1.3.0 or earlier.** With those versions, runtime 1.1.6 makes a
  processor that unsubscribes from one named feed lose all of its named feeds every time, not only the first time.
  Upgrade Mongoose to 1.3.1 first, or both together.
- A late deregistration of an old feed, after a new feed has taken its name, must not detach the processor from the
  new feed. Runtimes 1.1.4 and 1.1.5 never detach a feed on deregistration, and runtime 1.1.6 ignores a deregistration
  that names a feed other than the one registered under that name. Mongoose itself sends each deregistration only
  once; the case matters for code that drives a processor's subscription manager directly, and the test
  `NamedFeedSubscriptionTest#aLateDeregistrationOfAnOldFeedInstanceKeepsTheNewOne` checks it.

## If you extend `AbstractEventSourceService`

A feed now counts the subscriptions it made through `subscribe()`, per processor, and `unSubscribe` and
`removeAllSubscriptions` undo only those. If you override `subscribe()` without calling `super.subscribe()`, they will
no longer remove anything for your feed. Call `super.subscribe()`, or override those two methods as well.
