# ADR 0002: Transactional outbox, at-least-once delivery, idempotent consumer

* Status: accepted
* Date: 2026-12-24

## Context

Posting a transfer must also emit an event (`transfer.posted`, `transfer.reversed` and others) for
downstream systems. Writing to PostgreSQL and Kafka in one request has no atomic commit between
them. "Publish then commit" can announce a transfer that rolled back. "Commit then publish" can lose
the event if the process dies in between. The broker can also be down for minutes. Posting must not
depend on it.

## Decision

* The event row goes into `outbox_events` in the **same transaction** as the journal. The API never
  talks to Kafka on the request path.
* A relay (a separate process role) claims `PENDING` rows with `FOR UPDATE SKIP LOCKED` and a
  30 s lease. It publishes with an idempotent producer (`acks=all`, key = transfer id). It marks a
  row `PUBLISHED` only after the broker acknowledges it.
* Retriable broker errors keep the row `PENDING`, with capped backoff, for as long as the outage
  lasts. Only non-retriable errors count towards `max-attempts` (20) and end in `DEAD`. An admin
  can requeue a `DEAD` row from the Events screen.
* The consumer records `(consumer, event_id)` in `consumer_inbox` and writes its side effect
  (receipts) in one transaction. It commits the Kafka offset afterwards. A duplicate is counted
  and skipped.
* A malformed or unsupported message is not retried. A transient consumer failure is retried
  3 times. Both end in `consumer_dead_letters`, which the Events screen shows.

## Consequences

* Delivery is at-least-once. The *effect* happens once, because of the inbox. We say exactly this,
  and never "exactly-once".
* Events can be delayed by an outage, but are never lost once the journal commits.
  `OutboxDeliveryTest.outagesDelayDeliveryButEachEffectHappensOnce` checks this with a real broker
  that is stopped and restarted. `scripts/demo-broker-outage.ps1` shows it live.
* Ordering is per transfer while there are no failures. After a retry, a later event can overtake
  an earlier one. The consumer does not depend on order.
* The outbox table grows. Pruning old `PUBLISHED` rows is not implemented (see the limitations in [STATUS.md](../STATUS.md#limitations)).
