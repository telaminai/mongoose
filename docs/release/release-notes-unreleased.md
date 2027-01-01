# Unreleased changes

See [Mongoose 1.4.0](release-notes-1.4.0.md) for the Fluxtion upgrade, audit boundaries and committed-feed progress correction.

## File feeds at startup and on a running server

`EARLIEST` and `ONCE_EARLIEST` hold unread input when no live subscriber remains (none installed, or all
are fenced or dead), both at server startup and when added later, instead of reading and losing the existing lines. A healthy subscriber continues
to receive events even when another subscriber is quarantined; existing queue-loss
and status accounting for that peer is unchanged. Waiting
is nonblocking and does not add a replay backlog. A line read just as a subscriber
leaves is kept for retry. Explicit startup caching keeps its existing memory cost;
its replay cursor now also waits for a recipient.

A second subscriber receives events from the point its subscription is installed,
not earlier events already delivered to the first, even when one loader call adds
both processors. Registration acceptance is not an atomic subscription barrier.

A completed once-read feed remains complete after its subscribers leave or it stops.
A tailing feed at a known EOF also stays caught up; its next poll can detect growth
without consuming bytes. A retained retry line or unreplayed cache still counts as
outstanding work, even at EOF. Status queries use the source observation and do not
read files. If the last subscriber leaves, later file lines remain unread until a live subscriber
returns. A growing file can therefore stay behind for hours. `feed.status` reports
`stalled` and `admissionPending:true`; neither `settled` nor `lossless` is true during
this wait. No dropped/refused counter is fabricated: the flag means delivery is not
yet established, not that a line was lost. `COMMITED` retains its durable-pointer
semantics, including a recoverable stall with `lossless:true`. LATEST strategies
retain their intentional initial skipping. An explicit stop returns promptly for a waiting
once-read feed; the feed does not finish by itself while unread work has no recipient.
An unused boot-configured feed can therefore keep an all-feeds completion wait pending indefinitely.

## Missing scheduler is an error when scheduling

`com.telamin.mongoose.service.scheduler.ScheduledTriggerNode.triggerAfterDelay`
now throws `IllegalStateException` if its matching Mongoose `SchedulerService`
has not been registered under the default service name. The message names the
required interface and the registration remedy. Previously the request silently
did nothing. Construction and an unused node do not require a scheduler.

Applications that schedule before service registration, register the runtime's
different scheduler type, use a non-default service name, or intentionally relied
on the no-op must correct their wiring/order. A later valid registration permits
new scheduling requests; failed requests are never queued or replayed. Existing
callback timing and processor-owned timer cancellation are unchanged.

If the request is made inside a handler and the application does not catch the
exception, the normal processor failure path applies: the rest of that event is
skipped, queued events are discarded, and existing state changes or outputs are
not undone. Mongoose then applies its configured processor failure policy. This
is not a promise that the hosting group stops or continues in every configuration.
Register the matching scheduler first if the application previously scheduled
before registration.
