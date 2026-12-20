# Unreleased changes

See [Mongoose 1.2.0](release-notes-1.2.0.md) for pool and positioned feed migration and [Mongoose 1.1.4](release-notes-1.1.4.md) for Chronicle analytics changes.

## Optional co-hosted service groups

- See the [threading model](../architecture/threading-model.md#optional-co-hosting) for
  placement, push overload and shutdown restrictions. Existing groups keep separate
  threads by default. A shared owner does not spin on full queues.
- Plain co-hosted in-memory feeds attempt publication for half the shutdown removal
  budget, then discard and count unpublished staging;
  published queues still drain. Use `tryOffer` to handle refusal without an exception.
  `DrainingEventSource` retains strict input draining.
- A non-agent feed name can be reused after successful stop and teardown.
  Explicit removal of an agent-hosted feed is refused while the group owns it.
  A pending or failed retirement prevents rebinding its publisher. A recoverable failure in
  an ordinary worker's agent `onStart` is isolated; co-host startup remains fail-fast.
- Mixed groups now require confirmed source removal before teardown. A stalled
  callback can leave the server stopping; retry shutdown once it returns.
- `StopResult` keeps its six components. Use `shutdownReport()` to check completion
  and warnings together. Repeated calls after stop retain the final outcome.
- Control enums and the sealed control-effect hierarchy gained co-host variants.
  Recompile and update exhaustive switches. Control audit traces can include the new
  co-host rules, even when no service shares a thread.
