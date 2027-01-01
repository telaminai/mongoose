# Unreleased changes

See [Mongoose 1.4.0](release-notes-1.4.0.md) for the Fluxtion upgrade, audit boundaries and committed-feed progress correction.

## File feeds added to a running server

`EARLIEST` and `ONCE_EARLIEST` wait when no live subscriber remains (none installed, or all
are fenced or dead), instead of reading and losing the existing lines. A healthy subscriber continues
to receive events even when another subscriber is quarantined; existing queue-loss
and status accounting for that peer is unchanged. Waiting
is nonblocking and does not add a replay backlog. A line read just as a subscriber
leaves is kept for retry. Explicit startup caching keeps its existing memory cost;
its replay cursor now also waits for a recipient.

A second subscriber receives events from the point its subscription is installed,
not earlier events already delivered to the first, even when one loader call adds
both processors. Registration acceptance is not an atomic subscription barrier.

If the last subscriber leaves, later file lines remain unread until a live subscriber
returns. A growing file can therefore stay behind for hours. `feed.status` reports
`stalled` and `admissionPending:true`; neither `settled` nor `lossless` is true during
this wait. No dropped/refused counter is fabricated: the flag means delivery is not
yet established, not that a line was lost. `COMMITED` retains its durable-pointer
semantics, including a recoverable stall with `lossless:true`. LATEST strategies
retain their intentional initial skipping. A waiting once-read feed stops normally.
