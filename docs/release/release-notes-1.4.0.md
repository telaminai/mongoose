# Mongoose 1.4.0

This release pairs Mongoose with Fluxtion runtime 1.2.0 and compiler 1.1.0. Use Java 21. Upgrade the runtime and compiler together and regenerate application processors before adopting the new event-cycle behaviour. See the [Fluxtion upgrade guide](https://telaminai.github.io/fluxtion/release-notes/upgrade-1.2.0/).

## Dependency versions

Use Mongoose 1.4.0 and mongoose-plugins 1.4.0. Fluxtion BOM 1.1.0 selects runtime 1.2.0 and compiler 1.1.0, but still selects Mongoose 1.3.1: explicitly set Mongoose 1.4.0 in your dependencies or dependency management. Artifacts are distributed through the Fluxtion public Repsy repository.

## Event cycles and audit records

A raised event has its own audit record, including when a processor generated before runtime 1.1.0 is called inside an admin-command audit boundary. Audit consumers must not expect the raised event's values inside the command record. The raised event's separate record follows it.

For processors regenerated with compiler 1.1.0, a stop requested by a handler runs after the current event and its after-methods complete. The request returns immediately; code after the request in the handler can still execute. Check application shutdown assumptions when regenerating.

Runtime 1.2.0 also includes the named-feed subscription fixes introduced in 1.1.6: subscribing again after the last unsubscribe works, and a late feed does not acquire a subscription the processor has already left.

## Committed feed progress

The `feed.status` acknowledged sequence advances only after the source's `commit()` returns successfully. While a commit is running, or if it throws, the previous successful sequence stays visible. This closes a window where reported progress could get ahead of the file position persisted by a committed file feed. Commit errors still propagate; this change adds no automatic retry policy for custom committers.

## Audit reader limitation

With Analyser 1.42.3, binary audit logs from runtime 1.2.0 can show a failed event as a tag instead of its exception class and combine consecutive calls on one node. Text audit logs keep the calls separate. See the runtime upgrade guide for details.
