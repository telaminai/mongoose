# Mongoose 1.3.0

See [Mongoose 1.2.0](release-notes-1.2.0.md) for pool and positioned feed migration and [Mongoose 1.1.4](release-notes-1.1.4.md) for Chronicle analytics changes.

## Optional co-hosted service groups

- See the [threading model](../architecture/threading-model.md#optional-co-hosting) for
  placement, push overload and shutdown restrictions. Existing groups keep separate
  threads by default. A shared owner does not spin on full queues.
- At boot, co-hosted and strict feeds are available for subscriptions before
  their owner calls `startComplete()`. Fluxtion boot subscribers receive cached
  input and completion-time events. General service injection waits for successful
  completion. Custom subscription managers need their own early binding. The local reader barrier covers readers pending
  at the first guest turn. Later subscriptions and remote readers are outside it.
- If shutdown arrives during startup after the processor groups are active,
  managed feeds finish their completion callbacks on the owner and drain under
  the existing deadline. If even one processor group is still starting, shutdown can
  discard and report staged boot input, including input for an active reader.
- Recoverable completion failures withdraw the affected feeds. The owner
  attempts remaining callbacks before reporting the first failure. Boot can
  already have returned. An `Error` can end the entire group.
- Managed workers complete before publication. A strict source may start before
  an ordinary sibling registered earlier. Avoid dependencies on later siblings.
- Keep ordinary readers that require `stop()` to unblock away from strict groups.
  An owner blocked in such a reader cannot acknowledge shutdown, even on retry.
- An initial full-mailbox refusal discards staged input and fences the source.
  Retry through managed registration. Ordinary aliases of a pending, managed
  or fenced in-memory feed are rejected.
- Interrupted strict owners closing before input drain confirmation now report
  unconfirmed replies, on both dedicated and shared threads.
- Plain co-hosted in-memory feeds attempt publication for half the shutdown removal
  budget, then discard and count unpublished staging;
  published queues still drain. Use `StagedInput.of(source).tryOffer(item)` to handle refusal without an exception.
  `DrainingEventSource` retains strict input draining.
- During shutdown, co-hosted `HandlerPipe` sources stay open while processors
  drain. As with a dedicated pipe, an outside thread calling
  `pipe.getSource().offer(item)` can now submit until the owner closes.
  Stop external producers before shutdown. An empty queue can still have a
  handler processing the last event. Late submissions from that handler or
  an outside producer can miss delivery. For tracked co-hosted pipes,
  `shutdownReport()` flags writes accepted after the last drain check as
  delivery unconfirmed. A warning does not establish that a message was lost.
  Dedicated pipes retain their previous behaviour without this warning.
  Use `pipe.sink().accept(item)` for processor writes. A closed co-hosted
  pipe counts refused sink writes and releases their pooled references.
  Shutdown warnings include refusals observed after failed activation up to
  the time the report is collected.
  A plain co-hosted feed still throws on a fenced non-null `offer()`, even
  when the caller is a processor.
- Dedicated strict in-memory feeds now publish up to 64 staged items per turn
  so the owner can process shutdown requests under continuous input. They
  continue draining across turns. Ordinary dedicated feeds still drain to empty.
- Runtime exceptions from custom counters or health services during standard
  counter and health-check setup or service gauge updates are now logged as
  warnings. Registration and lifecycle operations continue.
- Co-hosted feeds require owner acknowledgement before teardown. Explicit
  removal of a live co-hosted feed is refused. Hot replacement is deferred.
  Ordinary workers keep Agrona activation and error reporting. See the
  [threading model](../architecture/threading-model.md#optional-co-hosting)
  for inherited limitations and the ordinary removal timeout.
- Ordinary mixed groups keep the five-second removal cap. A timeout logs a warning
  and shutdown proceeds, allowing a blocking reader to be released by `stop()`.
  Mixed removals precede waits for feed-only groups. Groups containing a
  strict feed require confirmation and can need a retry.
- Changes visible to ordinary applications include logging recoverable counter
  setup and health-gauge failures while continuing registration and retirement.
  Ordinary groups preserve Agrona’s original close exception and suppressed causes.
- A configuration failure now triggers cleanup of the partially configured server.
  If cleanup cannot finish, `BootFailedException` exposes the server and stop result
  for retry. This also applies without co-hosting.
- The generated Fluxtion control processor and its XML model include co-host rules.
  Use the matching generated sources and model together.
- `StopResult` keeps its six components. Use `shutdownReport()` to check completion
  and warnings together. Repeated calls after stop retain the final outcome.
- Control enums and the sealed control-effect hierarchy gained co-host variants.
  Recompile and update exhaustive switches. Control audit traces can include the new
  co-host rules, even when no service shares a thread.
- Two inherited ordinary lifecycle limitations remain. An explicitly removed
  feed can receive another stop at shutdown, and an ordinary worker can start
  after its initialization threw.
