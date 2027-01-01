# Unreleased changes

See [Mongoose 1.4.0](release-notes-1.4.0.md) for the Fluxtion upgrade, audit boundaries and committed-feed progress correction.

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
