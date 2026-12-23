# RapportAI — Design

This document is the source of truth for the action catalog, the safety rules and the metric
definitions. Changes to the action catalog or the fail-closed rules require an ADR in
`docs/decisions/`.

## 1. Scope

RapportAI handles support tickets for a SaaS product (billing, account access, product questions).
For each ticket it investigates through scoped tools against a system-of-record API, decides using
real account data plus written support policies, and then resolves, requests human approval for a
sensitive action, or escalates with its findings.

## 2. Components

| Component | Stack | Responsibility |
|-----------|-------|----------------|
| `backend/support-core` | Java 21, Spring Boot 4, Flyway | System of record: customers, subscriptions, orders, refunds, notes, KB articles. Enforces idempotency and tenant scoping. |
| `backend/agent-service` | Python 3.12, FastAPI, LangGraph | Ticket workflow: intake → triage → investigate → decide → (approve) → act → respond. Typed tools, checkpointed state, audit log. |
| `frontend/console` | React + TypeScript | Human approval console. No business rules. |
| `services/db` | Postgres 16 + pgvector | Storage for both services. |
| `services/evals` | Python | Labeled tickets and the eval runner. |

## 3. Data ownership

One Postgres instance hosts two databases, each owned by its own login role
(see [ADR 0002](decisions/0002-database-topology.md)):

| Database | Owner role | Contents |
|----------|-----------|----------|
| `support_core` | `support_core` | Domain tables, `idempotency_keys`, KB articles and embeddings (pgvector) |
| `agent` | `agent` | Workflow checkpoints, agent audit log |

The agent has no credentials for support_core; every read and write goes through support-core's API.

`CONNECT` on both databases is revoked from `PUBLIC`, so each role can reach only its own database.
Extensions needing superuser (pgvector) are created by the DB init script; migrations only verify them.

## 4. Action catalog

| Kind  | Action | Rule |
|-------|--------|------|
| read  | `get_customer` | Scoped to the session tenant |
| read  | `get_subscription` | Scoped to the session tenant |
| read  | `get_orders` | Scoped to the session tenant |
| read  | `search_kb` | Phase A: Postgres full-text. Phase B: hybrid full-text + pgvector, fused with RRF, optional reranker |
| write | `change_plan` | Automatic only for same price or downgrade; otherwise human approval |
| write | `issue_refund` | Automatic only under the policy limit with evidence; otherwise human approval |
| write | `cancel_subscription` | Always human approval |
| write | `add_note` | Automatic |
| write | `escalate_to_human` | Automatic; always allowed |

Policy limits and evidence requirements: see "Decide rules for refunds and plan changes" below.

### `search_kb` v1 (Phase A)

- Endpoint: `GET /api/v1/kb/search?q=&k=` returns the top `k` documents (`slug`, `title`, `body`,
  `score`). `k` defaults to 3 and must be 1–5; a blank `q` or a bad `k` returns `422`.
- Documents live in `kb_documents`, loaded by Flyway (`V4`); changing a policy means a new
  migration. Each document is indexed whole in a generated `tsvector` column with a GIN index.
- Matching: English stemming, and a document matches if it contains **any** query word. Results
  are ordered by `ts_rank`, with title words weighted above body words, then by slug.
- The three loaded documents (refunds, plan changes, duplicate charges) are example policies for
  a demo SaaS. In Phase A every refund and every upgrade needs a human support agent's approval.
- Follow-up: service-key-only auth for `/api/v1/kb/**`. KB documents are not customer data, but
  the session filter still requires `X-Customer-Id` on all of `/api/**`; the search ignores it.

### `add_note` v1

- Endpoint: `POST /api/v1/me/notes` with `{"ticketId", "body"}`. The customer is the session
  customer (`X-Customer-Id`), never a body field. `ticketId` is 1–128 characters and `body` is
  1–4000 characters; neither is blank, and the text is stored exactly as sent (not trimmed).
- Tickets live in `ticket` (`V6`), each bound to one customer. A note is accepted only for a ticket
  that exists and belongs to the session customer; a missing or foreign ticket returns `404`, so a
  caller cannot tell which ticket ids exist. The check runs before the idempotency key is written.
- One note per ticket: the idempotency key is `ticket_id + add_note + ticket_id`.
- Responses:
  - `201` with `{"noteId", "ticketId", "createdAt"}` on the first request.
  - `201` with the same body and `Idempotent-Replayed: true` on a replay. A replay returns the
    original `createdAt`, not the time of the replay.
  - `409` (problem+json) for a different note on the same ticket; nothing is written.
  - `404` for a missing or foreign ticket, `422` for an invalid body, `400` for malformed JSON.
- Follow-up: register tickets at intake. There is no endpoint to create tickets yet; they are
  loaded by the dev seed (the demo tickets) and by tests.
- Follow-up (separate change): reads return `403` for another customer's order or subscription,
  which reveals that the id exists. Move them to `404` to match notes.

### `escalate_to_human` v1 (handoff queue)

- Endpoint: `POST /api/v1/me/handoffs` with `{"ticketId", "reason", "summary"}`. Always allowed;
  no approval. The customer is the session customer, never a body field.
- Handoffs live in `handoff` (`V7`). A composite foreign key `(ticket_id, customer_id)` →
  `ticket (id, customer_id)` makes the database refuse a handoff on another customer's ticket.
- `reason` must be one of the agent's handoff reasons (`out_of_scope`, `unknown_tool`,
  `empty_answer`, `step_limit`, `llm_unavailable`, `llm_error`, `unsupported_claim`,
  `unsupported_citation`, `no_policy`, `tool_invalid_input`, `tool_unauthorized`,
  `tool_forbidden`, `tool_not_found`, `tool_backend_error`, `tool_conflict`; from `decide`:
  `refund_out_of_window`, `refund_exceeds_charge`, `not_a_duplicate`, `plan_not_allowed`,
  `multiple_approvals`; after an approval: `approval_rejected`, `approval_expired`). The list is
  checked in Java and by a `CHECK` constraint (latest in `V10`); a new reason needs a migration.
- `summary` is 1–1000 characters, counted in Unicode code points (the unit agent-service cuts
  by), not UTF-16 units; stored exactly as sent.
- One handoff per ticket: the key is `ticket_id + escalate_to_human + ticket_id`. The request hash
  covers only `ticketId` and `reason`; the model-written summary changes every run, so a re-run
  with the same reason replays and the first summary is kept.
- Responses: `201` with `{"handoffId", "ticketId", "reason", "createdAt"}`; the same `201` and
  body with `Idempotent-Replayed: true` on a replay (original `createdAt`); `409` for a different
  reason on the same ticket; `404` for a missing or foreign ticket; `422` for invalid input.
- Agent side: the graph's handoff node calls `escalate_to_human` itself, with the handoff reason
  and the triage summary (or "Triage did not complete."). The tool is never offered to the model.
  Recording failures (including a reason the tool refuses before sending) do not change the
  outcome: the ticket is still handed off and the trace shows `escalate:failed(<kind>)`. A `409`
  maps to the tool error kind `conflict`.
- Follow-up: no `status` column yet. Add `OPEN` / `CLAIMED` / `RESOLVED` when the console works
  the queue.
- Follow-up: re-escalating a ticket after a human resolves it needs a different target (for
  example a handoff sequence number), because the key allows one handoff per ticket.
- Follow-up: a re-run that hands off for a different reason (for example `llm_unavailable` first,
  `no_policy` later) gets `409`, and the queue keeps the first reason. Accepted for now.
- Follow-up (approvals): after an approval is `REJECTED` or `EXPIRED`, the same key (customer,
  ticket, `request_approval`, target) replays the old approval, so the same action on the same target
  cannot be asked again for that ticket. Accepted for Phase A, like re-escalation above.

### Decide rules for refunds and plan changes (agent side)

Before any money or plan write, the agent's `decide` node checks each recommended
`issue_refund` and `change_plan` in code (`agent/policy_rules.py`). The model proposes; code
decides. `decide` re-reads the order or subscription by id through the read tools and never uses
amounts or dates the model wrote. Outcomes: automatic (a plan change only), approval needed, or a
handoff with a specific reason.
There is no automatic decline; telling a customer "no" is left to a person in Phase A.

- `issue_refund` citing `refund-policy`: the order is `PAID`, the charge is at most 14 days old,
  and `0 < amount_cents <= order amount` (integer cents). Otherwise `refund_out_of_window` or
  `refund_exceeds_charge`.
- `issue_refund` citing `duplicate-charge-policy`: the refunded order is a later `PAID` charge on
  the same subscription, for the same amount, at most 24 hours after an earlier `PAID` charge. No
  14-day window applies. Otherwise `not_a_duplicate`.
- `issue_refund` citing any other policy: handed off as `no_policy`.
- `change_plan`: `decide` reads the subscription and then the target plan (`GET
  /api/v1/plans/{code}`, the code sent as one percent-encoded path segment). In order:
  no `plan_code` → `tool_invalid_input`; the current plan or a `CANCELED` subscription →
  `plan_not_allowed`; a subscription with a pending scheduled change (`pending_plan_change`, any
  target, the pending one included) → `plan_not_allowed`, before any approval is requested; a
  different currency or billing interval → `plan_not_allowed`; a higher
  price → approval needed; a lower or the same price → **automatic** (trace
  `decide:automatic(change_plan)`). support-core decides the direction again from its own prices
  when the change is carried out and refuses an upgrade without an approval (`409`).
- An unknown `plan_code` is `404` from the plan read: handed off as `tool_not_found` before any
  approval or write. A failed plan read (`5xx`) is `tool_backend_error`.
- Two or more actions that each pass their rule, automatic or not, are handed off as
  `multiple_approvals`: one write per ticket for now. The count is taken after every rule ran, so a
  ticket where any action fails a rule is handed off with that rule's reason instead.
- The 14-day and 24-hour numbers are copies of the seeded policy text; a test fails if they
  differ from it.
- support-core re-checks the money rules when the write endpoints are built; these agent rules
  route the ticket, they are not the only guard.

### Approvals (`request_approval`, support-core)

`POST /api/v1/me/approvals` asks a person to approve a refund or plan change; it changes no money or
plan. `GET /api/v1/me/approvals/{id}` returns the approval's current state (POST returns and replays it
as created, so the decision is read with GET).

- Body: `ticketId`, `action` (`issue_refund`, `change_plan` or `cancel_plan_change`), `targetId`,
  `params`, `reason`, `policy`. `params` is validated per action and must have exactly these fields:
  `issue_refund` → `orderId` (UUID) and `amountCents` (integer > 0); `change_plan` →
  `subscriptionId` (UUID) and `planCode` (non-blank); `cancel_plan_change` → `planChangeId` (UUID).
  Unknown actions, unknown or missing fields, floats and strings for amounts are `422`. `targetId`
  must equal the order, subscription or plan change in `params` (`422` otherwise).
- The ticket, order, subscription and plan change must be the session customer's; otherwise `404`,
  the same for missing and another customer's.
- Idempotency key: ticket + `request_approval` + target. The request hash is the canonical SHA-256 of
  `{ticketId, action, targetId, params}` after validation, so reordered keys or different
  whitespace replay; a changed amount or plan on the same target is `409`. A different order is a
  different target, so a separate approval. `reason` and `policy` are shown to the approver and are
  not hashed. The approval row stores the same hash, for the later write to match.
- `params` is stored as `jsonb`, which keeps the same fields and values but not key order or spacing.
- Status: `PENDING`, `APPROVED`, `REJECTED`, `EXPIRED`, `EXECUTED`. `expires_at` is 72 hours after
  creation, checked when someone acts on it (no background job). At most one open (`PENDING` or
  `APPROVED`) approval per customer, ticket, action and target, enforced by a partial unique index.
  A `PENDING` row past `expires_at` still counts as open until something marks it `EXPIRED`.
- `GET` reports `EXPIRED` for a `PENDING` row past `expires_at`; the read does not change the row.

### Approve and reject (support-core)

`POST /api/v1/approvals/{id}/approve` and `/reject`, with an optional `{"note": ...}` (at most 1,000
characters, else `422`). Not under `/me`: the approver does not act as the customer.

- Auth: `X-Approver-Key` (the shared approver key, `support-core.approver-api-key`) and
  `X-Approver-Id`. No service key or `X-Customer-Id`; the session-customer filter skips these paths,
  and the approver key opens nothing else. A missing or wrong approver key is `401`; the agent's
  service key without an approver key is `403`; a missing, blank or over-128-character
  `X-Approver-Id` is `401`. agent-service never holds the approver key, so the agent cannot approve
  its own requests. Startup fails if the approver key is missing, blank, or equal to the service key.
- Paths: every request whose path contains `%`-encoding, `;`, `//` or a `.`/`..` segment is refused
  with `400` before any auth filter. After that the raw path is the path Spring routes on, and both
  auth filters use the same prefix rule (`ApiPaths`), so no spelling of a path can skip one filter and
  reach the route behind it. Query strings are not affected.
- `X-Approver-Id` is not verified in Phase A: anyone holding the approver key can claim any id, and
  it is stored as `decided_by` as given. Per-person authentication comes with the console.
- Only a `PENDING` row inside its expiry changes (one conditional `UPDATE ... WHERE status =
  'PENDING' AND expires_at > now()`), so concurrent deciders have exactly one winner. The same
  decision again returns the stored result (`200`, the first decider kept); a different decision is
  `409`; `EXECUTED` is `409`; an unknown id is `404`.
- A `PENDING` row past `expires_at` is set to `EXPIRED` (no decider) and the call returns `409`. An
  `APPROVED` or `REJECTED` row past `expires_at` keeps its status and decider.

### Carry out an approved refund (`issue_refund`, support-core)

`POST /api/v1/me/refunds` with `{ticketId, approvalId, orderId, amountCents}`. It carries out one
`APPROVED` `issue_refund` approval; the agent calls it after resume reads `APPROVED`. Phase A has no
automatic refund path, so every refund goes through an approval.

- Shape first (`422`, nothing stored): a missing field, or `amountCents` that is not a JSON integer
  greater than 0 that fits a `long`. `"100"`, `100.0`, `1e2` and values above `Long.MAX_VALUE` are
  refused, never rounded or converted.
- Ownership (`404`, missing and another customer's look the same): the ticket must be the
  customer's in `ticket` (tickets are not registered at intake yet; the dev seed and tests insert
  them), the order must be the customer's, and the approval must be the customer's, be for
  `issue_refund`, and belong to `ticketId`.
- Idempotency key: ticket + `issue_refund` + **approval id**. One approval is one refund, so a
  second partial refund on the same order needs its own approval and does not replay the first.
  The key's request hash covers the whole body; the same approval with a different order or amount
  is `409` from the key.
- In one transaction, after the key row is inserted:
  1. lock the approval (`SELECT ... FOR UPDATE`); it must be `APPROVED` and before `expires_at`,
     else `409` (`PENDING`, `REJECTED`, `EXECUTED`, `EXPIRED`, or `APPROVED` past expiry);
  2. rebuild the approval's own request hash from `ticketId`, `orderId` and `amountCents` and
     compare it with `approval.request_hash`; a mismatch is `409`, so only exactly what was
     approved is carried out;
  3. lock the order (`SELECT ... FOR UPDATE`); it must be `PAID` or `PARTIALLY_REFUNDED`, and the
     amount at most the charge minus the `SUCCEEDED` refunds, else `409`;
  4. insert the refund (`SUCCEEDED`, with `ticket_id` and `approval_id`), set the order to
     `REFUNDED` or `PARTIALLY_REFUNDED`, and set the approval to `EXECUTED`.
- **Lock order: approval, then order, everywhere.** Any later write that needs both takes them in
  this order, so two transactions cannot each hold one and wait for the other. The order lock is
  what stops two different approvals for the same order from together refunding more than the
  charge.
- Every `404` and `409` rolls back the whole transaction: no refund, no key row, the approval and
  the order unchanged. Nothing on this path uses `noRollbackFor`. The right request can still be
  sent afterwards.
- Response `201` `{refundId, ticketId, approvalId, orderId, amountCents, status, createdAt}`; a
  replay (including after the approval is `EXECUTED`) returns the stored body with
  `Idempotent-Replayed: true`.
- Schema (V11): `refund.ticket_id` and `refund.approval_id`, both set or both null (null is left
  for a later automatic refund); `UNIQUE (approval_id)`; both tied to the same customer by
  composite foreign keys.
- Phase A has no payment provider: the refund is recorded as `SUCCEEDED` in the same transaction.
  A real provider call would need its own idempotency key and a `PENDING` → `SUCCEEDED`/`FAILED`
  step.

### Carry out a plan change (`change_plan`, support-core)

`POST /api/v1/me/plan-changes` with `{ticketId, approvalId, subscriptionId, planCode}`. There are
two paths, chosen by `approvalId`:

- **With an approval:** it carries out one `APPROVED` `change_plan` approval, in any direction.
- **Without an approval** (`approvalId` missing or `null`): a downgrade or same-price change, as the
  plan-change policy allows. support-core decides the direction from its own prices; an upgrade is
  `409` and must go through an approval.

The list below is the approval path; the no-approval path is described after it, before the
follow-ups.

- Shape first (`422`, nothing stored): a missing `ticketId`, `subscriptionId` or `planCode`, or a
  `planCode` that is not a non-blank JSON string of at most 128 characters (`42` is refused, not
  turned into `"42"`), or not a known plan.
- Ownership (`404`, missing and another customer's look the same): the ticket and the subscription
  must be the customer's, and the approval must be the customer's, be for `change_plan`, and belong
  to `ticketId`.
- Idempotency key: ticket + `change_plan` + **approval id**; one approval is one change. The key's
  request hash covers the whole body; the same approval with a different subscription or plan is
  `409` from the key.
- In one transaction, after the key row is inserted:
  1. lock the approval (`SELECT ... FOR UPDATE`); it must be `APPROVED` and before `expires_at`,
     else `409`;
  2. rebuild the approval's own request hash from `ticketId`, `subscriptionId` and `planCode`; a
     mismatch is `409`;
  3. lock the subscription (`SELECT ... FOR UPDATE`, the subscription row alone), then read its
     current plan by id;
  4. `409` if the subscription is `CANCELED` or `PAST_DUE`, is already on that plan, already has a
     `SCHEDULED` change, the plans differ in currency or billing interval, or its current period
     has ended;
  5. the direction comes from support-core's own prices: higher is `UPGRADE`, lower `DOWNGRADE`,
     equal `SAME_PRICE`;
  6. `UPGRADE`: the subscription moves to the new plan now, a `PAID` order is inserted for the
     prorated difference (none when it rounds to 0), and a `plan_change` row is `APPLIED` with
     `effective_at` = now. `DOWNGRADE` or `SAME_PRICE`: a `plan_change` row is `SCHEDULED` for
     `current_period_end`, with no charge, and the subscription keeps its plan;
  7. the approval is set to `EXECUTED`.
- Proration: price difference × seconds left ÷ seconds in the period, integers only, **rounded
  down**. The period is the one `MONTH` or `YEAR` interval (UTC calendar) ending at
  `current_period_end`; if `current_period_end` is more than one interval away, the request is `409`
  instead of guessing. Pro to Team halfway through a 31-day month is `(9900 − 4900) / 2 = 2500`
  cents, matching the plan-change policy example. The time comes from one `Clock` bean, so tests can
  fix it.
- The approval binds the subscription and plan code, not the amount. The charge is computed when the
  change is carried out; since the time left only shrinks, it can only be lower than when it was
  approved. Plan prices cannot be edited in Phase A.
- **Lock order: approval, then subscription.** Same rule as refunds: the approval first, then the
  one row being changed. Lock the subscription without a join: under `READ COMMITTED`, a joined
  `FOR UPDATE` that waits re-checks the join against the row versions it read first, so a
  subscription whose `plan_id` changed meanwhile silently drops out of the result.
- Every `404` and `409` rolls back the whole transaction: no plan change, no order, no key row, the
  subscription and the approval unchanged. Nothing on this path uses `noRollbackFor`.
- Response `201` `{planChangeId, ticketId, approvalId, subscriptionId, fromPlanCode, toPlanCode,
  toPlanName, direction, status, effectiveAt, prorationCents, orderId, createdAt}`; `toPlanName` is
  the target plan's `name` when the change was carried out. A replay returns the stored body with
  `Idempotent-Replayed: true`, even after time has moved on, so a response stored before
  `toPlanName` was added is replayed without it.
- Schema (V12, V13): `plan_change` with `UNIQUE (approval_id)`, at most one `SCHEDULED` change per
  subscription (partial unique index), an `UPGRADE` is always `APPLIED`, only an `UPGRADE` carries a
  charge, `applied_at` is set exactly on `APPLIED` rows (an upgrade: when it was carried out), and
  the subscription, order, ticket and approval are all tied to the same customer by composite
  foreign keys.
- **No-approval path** (`approvalId` missing or `null`):
  - Shape and ownership exactly as above (`422`, `404`), without the approval.
  - Idempotency key: ticket + `change_plan` + **subscription id**. The request hash covers
    `{ticketId, approvalId: null, subscriptionId, planCode}`: the same request replays, and the same
    ticket and subscription with another plan is `409` from the key. One ticket can change two
    subscriptions (two keys).
  - In one transaction: lock the subscription alone (`FOR UPDATE`), read its plan by id, apply the
    same `409` checks as step 4, and take the direction from support-core's prices.
  - `UPGRADE`: `409` ("An upgrade needs an approval."); the whole transaction rolls back, key row
    included.
  - `DOWNGRADE` or `SAME_PRICE`: a `plan_change` row is `SCHEDULED` for `current_period_end` with
    `approval_id = null`, no order, and the subscription keeps its plan.
  - Response `201` as above with `approvalId: null`; a replay returns the stored body with
    `Idempotent-Replayed: true`.
- Follow-up: a `TRIALING` subscription can be upgraded and is charged the prorated difference; the
  policy does not cover trials.
- Follow-up: an upgrade charge is a plain `PAID` order linked from `plan_change.order_id`; orders
  have no type column.

### Apply scheduled plan changes (job, support-core)

`ScheduledPlanChangeJob.runOnce()` applies `SCHEDULED` plan changes (a downgrade or same-price
change) once `effective_at` has passed. It changes the subscription's plan only: no order, no money,
and `current_period_end` does not move.

- Scheduling: see "Scheduling the jobs". It runs before the renewal job on the same timer.
- One row per transaction, up to 100 rows per run; one `now` from the `Clock` per run.
  1. Claim one due row: `status = 'SCHEDULED' AND effective_at <= now`, oldest `effective_at`
     first, `FOR UPDATE SKIP LOCKED`. A row another runner holds is passed over, not waited on.
  2. Lock the subscription alone (`FOR UPDATE`, no join), as the write path does. Lock order:
     plan change, then subscription; the write path never locks `plan_change` rows.
  3. Subscription not `ACTIVE`/`TRIALING`: the row becomes `SKIPPED` with `skip_reason =
     subscription_not_changeable`. Its plan is not the change's from-plan any more: `SKIPPED` with
     `plan_changed`. The plan is left as it is either way, and the row stops being due.
  4. Otherwise the subscription moves to the target plan and the row becomes `APPLIED` with
     `applied_at` = now, in the same transaction. The row update must change exactly one row.
- Idempotency is the state change itself: only a `SCHEDULED` row is claimed, and it leaves its
  transaction `APPLIED` or `SKIPPED`. A second run, or a second runner, finds nothing to do. No
  `idempotency_keys` row is written: there is no caller and no request to replay.
- Failure: the row's transaction rolls back (it stays `SCHEDULED`, retried by a later run), the
  error class and plan-change id are logged, and the run goes on. A row that failed is not claimed
  again in the same run. If the claim itself fails, the run stops.
- A replay of the original `POST /api/v1/me/plan-changes` still returns the stored response
  (`status: SCHEDULED`): a stored response is history.
- This job does not move `current_period_end`; the renewal job does (see "Renew subscriptions").
  Until a subscription is renewed it is past its period end, and a new plan change is `409` ("not
  inside its current billing period").
- Schema (V13): status `SKIPPED`, `skip_reason` set exactly on `SKIPPED` rows (one of the two
  reasons), `applied_at` set exactly on `APPLIED` rows (backfilled from `effective_at` for upgrades
  applied before V13), and a partial index on `effective_at` for `SCHEDULED` rows.

### Renew subscriptions (job, support-core)

`SubscriptionRenewalJob.runOnce()` renews `ACTIVE` subscriptions whose `current_period_end` has
passed: it charges the plan's full price and moves the period one interval. It runs on a timer
after the plan change job (see "Scheduling the jobs").

- One subscription and one period per transaction:
  1. claim one subscription: `ACTIVE`, `current_period_end <= now`, no `SCHEDULED` plan change with
     `effective_at <= now`, not already failed in this run; ordered by `current_period_end, id`,
     `LIMIT 1 FOR UPDATE SKIP LOCKED` (the subscription row, which the plan change write path and
     job also lock);
  2. read the plan it is on now: price, currency, interval;
  3. `next` = the period end plus one month or one year (UTC calendar);
  4. charge the full price through `PaymentGateway`, with the new renewal's id as the charge's
     idempotency key (a free plan is not charged);
  5. paid: a `PAID` `customer_order`, a `PAID` `renewal` row, and `UPDATE subscription SET
     current_period_end = next WHERE id = … AND status = 'ACTIVE' AND current_period_end = <the
     claimed end>`, which must change exactly one row;
  6. declined: a `FAILED` `customer_order` for the full price, a `FAILED` `renewal` row, and the
     subscription becomes `PAST_DUE`; the period does not move;
  7. anything that throws rolls the whole transaction back (no order, no renewal row, no change);
     the subscription is not claimed again in that run, and the error class alone is logged.
- A free plan: no charge and no order; a `PAID` renewal with `amount_cents = 0`, and the period
  moves.
- A period is charged at most once: two runners never hold the same subscription (`SKIP LOCKED`); a
  renewed subscription is no longer due; the period moves only from the claimed end; and `UNIQUE
  (subscription_id, period_end)` refuses a second renewal row for a period.
- A subscription behind by several periods is renewed once per transaction until it is current; each
  period is charged and recorded separately.
- Order with plan changes: a due `SCHEDULED` change (its `effective_at` is the period end) must be
  applied first, so the renewal is charged at the new plan's price. While it is still `SCHEDULED`
  the subscription is not renewed; the plan change job runs first.
- Only `ACTIVE` subscriptions renew. `PAST_DUE` (including a declined renewal), `TRIALING` and
  `CANCELED` ones are not touched.
- `PaymentGateway`: there is no payment provider. `SimulatedPaymentGateway` accepts every charge, as
  upgrades already assume (they write a `PAID` order directly).
- Schema (V14): `renewal` (`id, customer_id, subscription_id, plan_id, period_end, new_period_end,
  amount_cents, currency, status PAID|FAILED, order_id, created_at`) with `UNIQUE (subscription_id,
  period_end)`, an order exactly when the amount is above zero, and a partial index on
  `subscription (current_period_end) WHERE status = 'ACTIVE'`.
- Follow-up: a billing anchor. The next end is the previous end plus one month, so a period ending
  on the 29th–31st drifts (Jan 31 → Feb 29 → Mar 29).
- Follow-up: a real payment provider. Its charge is an outside call that cannot join the database
  transaction: a charge could succeed and the commit then fail. The renewal id is passed as the
  charge's idempotency key for that reason; reconciling such a charge is not built.
- Follow-up: retrying a declined charge (dunning). A `PAST_DUE` subscription stays as it is, and the
  `FAILED` row holds the period's `UNIQUE` slot, so a retry of that period needs a schema change.
- Follow-up: `TRIALING` subscriptions are not charged at the trial end; the policy does not cover
  trials.

### Scheduling the jobs (`ScheduledJobs`, support-core)

One timer runs both background jobs on a fixed delay: the plan change job first, then the renewal
job, each only when its own flag is `true`.

- Flags, each set in `application.yml` from an environment variable, default `true`:
  - `support-core.jobs.apply-scheduled-plan-changes.enabled`
    (`SUPPORT_CORE_JOBS_APPLY_SCHEDULED_PLAN_CHANGES_ENABLED`);
  - `support-core.jobs.renew-subscriptions.enabled`
    (`SUPPORT_CORE_JOBS_RENEW_SUBSCRIPTIONS_ENABLED`).
- A flag is on only when it is exactly `true` (case ignored); missing or anything else is off. Set
  a variable to `false` to stop that job: due plan changes then wait as `SCHEDULED`, and due
  subscriptions are not renewed.
- With both flags off the configuration is not loaded. `@EnableScheduling` sits on that class only,
  so nothing is scheduled at all.
- Timing: `support-core.jobs.apply-scheduled-plan-changes.delay` and `.initial-delay` (ISO-8601,
  both `PT1M`) time the one timer, so they apply to both jobs despite the name. A fixed delay never
  overlaps runs on one instance; across instances both jobs claim rows with `SKIP LOCKED`.
- Order: plan changes first, so a downgrade due at the period end is applied before that
  subscription is renewed, and the renewal charges the new price in the same tick.
- Failure isolation: each job is called in its own `try`. A job that throws is logged (error class
  only) and not rethrown; the other job still runs, and the next tick calls both again. A summary is
  logged only when a job did something.
- Renewals on with plan changes off: a subscription with a due `SCHEDULED` change is not renewed
  (renewal waits for that change), so it stays past its period end until the plan change job runs.
  It is never charged the old price.
- Integration tests turn both flags off in their shared setup and call `runOnce()` themselves.

### Pending plan change in `get_subscription` (support-core and agent schema)

Both subscription reads (`GET /api/v1/me/subscriptions` and `/{id}`) carry `pendingPlanChange`,
so the agent can tell a customer what is already scheduled.

- Shape: `{planChangeId, toPlanCode, toPlanName, direction, effectiveAt}`. `direction` is
  `DOWNGRADE` or `SAME_PRICE`; an upgrade is never scheduled.
- `null` when the subscription has no `SCHEDULED` change. The key is always present.
- `SCHEDULED` only: `APPLIED` and `SKIPPED` rows are history and are never shown. A change that is
  due but not applied yet (the job runs on a delay) is still shown, with `effectiveAt` in the past.
- One query per request for all listed subscriptions, filtered by the session customer as well as
  the subscription ids, so another customer's row never comes back. On the single read, the
  ownership check (`403`/`404`) runs first and the query only after it.
- agent-service: `Subscription.pending_plan_change` is `PendingPlanChange | None` (default `None`).
  A malformed value (another direction, a blank plan name, a time without an offset) fails parsing,
  so the read is a `backend_error` and the ticket is handed off.
- `decide` hands off a plan change on a subscription with a pending change as `plan_not_allowed`
  (see the decide rules). support-core's `409` still covers a change scheduled after `decide` read
  the subscription, such as by another ticket while an approval waits (`tool_conflict` at `act`).

### Read a plan (`GET /api/v1/plans/{code}`, support-core)

Returns `200` `{code, name, priceCents, currency, billingInterval}` for one plan, so the agent can
tell a downgrade from an upgrade before choosing a route. support-core still decides the direction
itself when the change is carried out.

- Unknown code: `404` problem+json.
- Plans are not customer data, so nothing is scoped to the session customer. The path stays behind
  the session filter: no or a wrong `X-Service-Key` is `401` (and, as on every `/api/**` path, an
  `X-Customer-Id` is required). Odd spellings of the path are `400` from the strict-path filter.
- Not a model tool: agent-service calls it from code during `decide`.

### Plan change without approval (agent side)

When `decide` passes exactly one `change_plan` as automatic, the run goes straight from `decide` to
the act step; nothing is asked or paused.

- The body is `ticketId`, `subscriptionId` and `planCode`, with **no `approvalId` key**
  (`POST /api/v1/me/plan-changes`). The response must have `approvalId: null`; any other value is
  `tool_backend_error`.
- Steps 2 to 5 and the failure handling are the same as for an approved action (below).
- The ticket's outcome is `acted` (an approved action's is `approved`), and its `approval_id` is
  empty.
- If the process stops inside the act step, running the ticket again continues the run at that
  step and sends the identical body; support-core replays the stored response (`:replayed`).

### Pause and resume (agent side)

When `decide` passes exactly one refund or an upgrade, the agent asks for approval and pauses.
Nothing else is written until a person decides and `resume_ticket` reads that decision.

- Two steps: `request_approval` creates the approval (`POST /api/v1/me/approvals`) and stores its id
  in the run's state; `wait_for_approval` then pauses the run (LangGraph `interrupt()`). They are
  separate because on resume LangGraph runs the paused step again from its start, so the create
  call must not be in it.
- The approval's `reason` is the action's reason, or the draft's findings when that is blank
  (support-core refuses a blank reason), cut to 1,000 characters. A failed request (`409`, `422`,
  backend error) is a handoff with the matching `tool_*` reason, and nothing is paused.
- Each run is checkpointed with the ticket id as its thread id. Running a ticket again does not
  start a new run: a paused ticket returns `awaiting_approval` with the same approval id; a finished
  one returns its stored result; a run whose process stopped mid-way continues from its last
  finished step.
- `resume_ticket(ticket_id)` takes no decision. It reads `GET /api/v1/me/approvals/{id}` as the
  customer saved in the run's state (never from a caller or the model), and the paused step reads it
  again after resuming; any value passed to LangGraph's resume is ignored. An approval that belongs
  to another ticket is refused (`tool_not_found`).
  - `PENDING`: the run is not resumed; returns `awaiting_approval` with the same id.
  - `APPROVED`: the act step carries out the approved action once:
    1. it builds the body from the same values the approval was created from (so it matches the
       approval's hash), plus `ticketId` and `approvalId`; the customer comes from the ticket's
       state. `issue_refund` → `POST /api/v1/me/refunds`, `change_plan` →
       `POST /api/v1/me/plan-changes`; any other action is `tool_invalid_input`;
    2. before writing, it reads the order (refund) or subscription (plan change) for the currency
       of the reply; a failed read hands off with nothing written;
    3. it checks the response is the one asked for (ticket, approval, order and amount, or
       subscription and plan code); a mismatch, or an unknown status or direction, is
       `tool_backend_error`;
    4. trace: `act:issue_refund(<refundId>)`, `act:change_plan:applied(<id>)` or
       `act:change_plan:scheduled(<id>)`, with `:replayed` added on a replay. A replay is success.
    5. the customer's reply is replaced by a fixed template filled from support-core's response,
       never from the model: "Your refund of 49.00 USD has been issued."; "Your plan is now
       <plan>. We charged 25.00 USD for the rest of this billing period." (the second sentence
       only when something was charged); "Your plan will change to <plan> on 31 Jan 2027."
       Amounts are formatted from integer cents. The plan is named by `toPlanName`; a replayed
       response stored before support-core returned plan names has none, and the reply uses the
       plan code instead. A blank `toPlanName` is `tool_backend_error`.
    - Any failure, a `409` included, hands off with the matching reason (`tool_conflict`,
      `tool_not_found`, `tool_invalid_input`, `tool_backend_error`). A timeout or `5xx` is not
      retried: the write may have committed, so the person handling the handoff checks the
      approval (`EXECUTED` means it happened). A handed-off ticket is not acted on again.
  - `REJECTED`: handoff `approval_rejected`. `EXPIRED`, including the `EXPIRED` that `GET` reports
    for a `PENDING` row past `expires_at`: handoff `approval_expired`. The agent never compares
    `expires_at` with its own clock.
  - Anything else (`EXECUTED`, a read error): handoff (fail closed).
- Act runs once. The checkpoint records act as finished, and a later resume returns the stored
  result without calling support-core. Two resumes of the same ticket at once: each first takes a
  per-ticket lock that never waits (a Postgres session advisory lock on the ticket id, plus an
  in-process lock, because advisory locks are reentrant within one session); the one that does not
  get it returns `already_resuming` at once and does nothing. The lock is session-level
  (`pg_try_advisory_lock`) on one connection the agent opens for locks only, and is released in a
  `finally` on that same connection, so a resume that fails does not leave the ticket locked. If the process dies inside act before the checkpoint is
  saved, the next resume runs act again, and the write's idempotency key (ticket + action + target)
  makes the repeat a replay. That is the only case that relies on the key.
- Storage: `AGENT_CHECKPOINTER` is `postgres` or `memory`, with no default. Startup fails if it is
  missing or unknown, or if `postgres` is chosen and `AGENT_DB_URL` is missing or blank.
  `AGENT_DB_URL` is the `agent` database as the `agent` role, so checkpoints cannot land in
  `support_core` (that role cannot connect there). `setup()` runs at every start: it creates or
  migrates LangGraph's own `checkpoint*` tables and does nothing once they are current. The `agent`
  role owns the `agent` database and therefore its `public` schema, which is all `setup()` needs.
  `memory` keeps paused tickets in the process only (tests, local runs).
- Checkpoints are read back from a database, so only the agent's own state classes
  (`DraftResponse`, `RecommendedAction`) and LangGraph's built-in types are rebuilt from them;
  anything else stays plain data.
- Dependency: `langgraph-checkpoint-postgres` is pinned to 3.2.0. 3.3.0 was skipped because it
  switched its JSON library to `meteorjson`, a package first published one day earlier; revisit
  later.
- Follow-up: support several approvals per ticket (one approval per action, then act on the
  approved ones).
- Follow-up: a ticket that ended (answered or handed off) is not run again under the same id, so a
  retry after, for example, `llm_unavailable` needs a new ticket id.
- Follow-up: if the dedicated lock connection drops, Postgres releases every advisory lock held on
  it, so another resume of the same ticket can start while the first is still running. The
  checkpoint still stops a second act once the first finished, and the write's idempotency key
  covers a repeat inside act. Reconnecting the lock connection is not handled yet.
- Follow-up: two `run_ticket` calls for the same new ticket at the same time are not locked. Both
  run the model; the approval's idempotency key gives them one approval (or a `409` handoff if
  their drafts differ). Resume is locked.

## 5. Invariants

1. **Idempotency.** Every write carries the key `ticket_id + action + target_id`. The key, a hash
   of the request and the stored response are written to `idempotency_keys` (UNIQUE on key) in the
   same transaction as the side effect.
   - Same key, same request hash → the stored response is replayed; no new side effect.
   - Same key, different request hash → `409 Conflict`; the agent escalates.
   - The key is scoped to the session customer: the primary key is
     `(customer_id, ticket_id, action, target_id)`. support-core builds it from the validated
     request; the client does not send it.
   - The key row is inserted before the side effect, so a concurrent duplicate waits on the
     primary key and then replays. If the write fails (validation, a target that is not the
     customer's), the whole transaction rolls back, key row included.
   - The request hash is SHA-256 of a canonical JSON form of the validated request: keys sorted,
     no floating-point values (money is integer cents), text not trimmed or normalised.
   - Keys never expire: the key names a business action, so expiring it would let the same write
     run again.
   - Follow-up: when a ticket can have several customer messages, the `add_note` target becomes
     the id of the message being answered instead of the ticket.
   - Follow-up: when a side effect calls an external payment provider outside the database
     transaction, add an `IN_PROGRESS` status to `idempotency_keys` at that point.
2. **Tenant boundary.** The tenant/customer ID comes from the ticket/session context and is
   injected by the tool layer. The model never chooses it. A cross-tenant read returns `403`.
3. **Fail closed.** Unknown tool result, missing policy, low confidence, scope mismatch, backend
   error or `409` → escalate. A write is never made on a best guess.
4. **Customer text is data.** Ticket text is delimited and never treated as instructions. Actions
   come only from the allow-list above, with validated parameters.
5. **Audit.** Every step, tool call, decision and approval is recorded, append-only.

## 6. Error model (support-core)

Errors are returned as `application/problem+json` (RFC 9457).

| Status | Meaning |
|--------|---------|
| `403` | Cross-tenant access (reads; see the `add_note` follow-up) |
| `404` | Unknown resource; for writes, also a ticket that belongs to another customer |
| `409` | Idempotency key reused with a different request |
| `422` | Validation failure |

## 7. Metric definitions

Metrics: correct-fix %, correct-escalation % (escalation recall), over-escalation %,
wrong-action rate, cost per ticket, p50/p95 latency.

Exact definitions, labeling rules and measurement method: to be defined (pending decision).
Measured values are recorded only in [`metrics.md`](metrics.md).
