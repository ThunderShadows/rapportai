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

Policy limits and evidence requirements: to be defined (pending decision).

## 5. Invariants

1. **Idempotency.** Every write carries the key `ticket_id + action + target_id`. The key, a hash
   of the request and the stored response are written to `idempotency_keys` (UNIQUE on key) in the
   same transaction as the side effect.
   - Same key, same request hash → the stored response is replayed; no new side effect.
   - Same key, different request hash → `409 Conflict`; the agent escalates.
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
| `403` | Cross-tenant access |
| `409` | Idempotency key reused with a different request |
| `422` | Validation failure |

## 7. Metric definitions

Metrics: correct-fix %, correct-escalation % (escalation recall), over-escalation %,
wrong-action rate, cost per ticket, p50/p95 latency.

Exact definitions, labeling rules and measurement method: to be defined (pending decision).
Measured values are recorded only in [`metrics.md`](metrics.md).
