# RapportAI

**Status: early development. Phase A is in progress.** Nothing here is production-ready.

RapportAI is a support-ticket agent for a SaaS billing team. It reads a ticket, looks up the
customer's account through a narrow, scoped API, and writes a draft for a human support agent:
what it found, what it recommends, and a suggested reply. It does not act on its own.

## What works today

Everything below is on `main` and covered by tests.

- **Two services.**
  - `support-core` (Java 21, Spring Boot) is the system of record: customers, plans,
    subscriptions, orders, refunds and notes in Postgres, with Flyway migrations.
  - `agent-service` (Python 3.12, LangGraph) runs the agent.
- **Session-scoped read endpoints.** `GET /api/v1/me/customer`, `/subscriptions`, `/orders` and
  their by-id variants. The customer comes from the session headers, not the request path.
  Asking for another customer's order or subscription returns 403.
- **Typed tool layer.** The agent's tools (`get_customer`, `get_subscriptions`, `get_orders`)
  take validated inputs with no customer field. The customer is taken from the ticket, so the
  model cannot choose it.
- **The agent flow.** intake → triage → investigate (read tools, a fixed step limit) → draft,
  or a handoff to a human with a recorded reason. Non-billing tickets, tool errors, unknown
  tools and the step limit all end in a handoff.
- **Drafts, not actions.** A draft has findings, recommended actions and a suggested reply.
  Refunds, plan changes and cancellations are always marked as needing approval. A guard
  checks that the reply doesn't claim an action was taken. If it does, the draft is rewritten
  once, and if it still does, the ticket is handed off.
- **Swappable LLM provider.** Gemini or Grok, chosen in `.env`. Timeouts, 429s and
  502/503/504s are retried with backoff inside a time budget. An optional fallback model takes
  over for the rest of the ticket if the main one fails. If no model is available, the ticket
  is handed off.

There is no approval flow, no write action and no UI yet. A human reads the draft and decides.

## Quickstart

Needs Docker, JDK 21 and [uv](https://docs.astral.sh/uv/). `java -version` must show 21; if
another JDK is the default, point `JAVA_HOME` at JDK 21 (for example
`export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64`).

```bash
cp .env.example .env
# Edit .env: set the passwords, the service key, LLM_PROVIDER, LLM_MODEL and that
# provider's API key (GOOGLE_API_KEY or XAI_API_KEY). The fallback model is optional.

docker compose up -d --wait db
```

Start support-core with the demo data (terminal 1):

```bash
cd backend/support-core
set -a && . ../../.env && set +a
SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run
```

Run the three demo tickets in `backend/agent-service/demo/tickets.json` (terminal 2):

```bash
cd backend/agent-service
set -a && . ../../.env && set +a
uv run python -m agent_service.demo
```

Each ticket prints its outcome, the steps it took, each model call, and the draft (or the
handoff reason).

`SPRING_PROFILES_ACTIVE=dev` loads a small demo dataset. Without it, the database starts empty.

### `.env` keys

| Key | Used by | What it is |
|---|---|---|
| `DB_PORT` | compose | Host port for Postgres (5433). support-core expects 5433 unless you set `SUPPORT_CORE_DB_URL` |
| `POSTGRES_USER`, `POSTGRES_PASSWORD` | compose | Superuser, used only by the init script |
| `SUPPORT_CORE_DB_PASSWORD` | compose, support-core | Password for the `support_core` role |
| `AGENT_DB_PASSWORD` | compose | Password for the `agent` role (the agent doesn't use a database yet) |
| `SUPPORT_CORE_SERVICE_API_KEY` | both services | Shared key the agent sends to support-core |
| `SUPPORT_CORE_URL` | agent-service | Where support-core runs |
| `LLM_PROVIDER`, `LLM_MODEL` | agent-service | `google` or `xai`, and the exact model id |
| `GOOGLE_API_KEY`, `XAI_API_KEY` | agent-service | Key for the provider you use |
| `LLM_FALLBACK_PROVIDER`, `LLM_FALLBACK_MODEL` | agent-service | Optional second model; leave both empty for none |

### Tests

```bash
cd backend/support-core && ./mvnw verify        # needs Docker (Testcontainers)
cd backend/agent-service && uv run pytest -q && uv run ruff check . && uv run mypy src tests
```

## Roadmap

Planned, not built:

- `search_kb`: search written support policies (Postgres full-text first, then hybrid search).
- Write actions (`add_note`, `issue_refund`, `change_plan`, `cancel_subscription`,
  `escalate_to_human`) with idempotency keys, so a retried write happens only once.
- A handoff queue and an approval flow for sensitive actions.
- An audit log of every step, tool call and decision.
- A labeled ticket set and an eval runner. Results will go in `docs/metrics.md`.
- A web console for reviewing drafts and approvals.
- Deployment.

## Docs

- [`docs/design.md`](docs/design.md): actions, rules and invariants.
