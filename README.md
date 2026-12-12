# RapportAI

**Status: early development. Phase A is in progress.** Nothing here is production-ready.

RapportAI is a support-ticket agent for a SaaS billing team. It reads a ticket, looks up the
customer's account through a narrow, scoped API, and writes a draft for a human support agent:
what it found, what it recommends, and a suggested reply. It does not act on its own.

## What works today

Everything below is on `main` and covered by tests.

- Reads a support ticket and checks that it is a billing question.
- Looks up the customer's profile, subscriptions and orders.
- Only sees the account of the customer who sent the ticket.
- Searches the written support policies and cites the ones it uses.
- Writes a draft for a human: what it found, what it suggests, and a reply.
- Hands the ticket to a human when it is not sure, and records why.
- Saves notes and handoffs only once, even if the same request is sent twice.
- Works with Gemini or Grok, and can switch to a backup model.

In one test run on the three demo tickets (a check, not an evaluation), two drafts cited the
matching policy and the third, which no policy covers, cited none.

Not built yet: refunds, plan changes, the approval step and the review console.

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

Each ticket prints its outcome, the steps it took, each model call, and the draft with the
policies it cites (or the handoff reason).

`SPRING_PROFILES_ACTIVE=dev` loads a small demo dataset. Without it, the database starts empty.

### `.env` keys

| Key | Used by | What it is |
|---|---|---|
| `DB_PORT` | compose | Host port for Postgres (5433). support-core expects 5433 unless you set `SUPPORT_CORE_DB_URL` |
| `POSTGRES_USER`, `POSTGRES_PASSWORD` | compose | Superuser, used only by the init script |
| `SUPPORT_CORE_DB_PASSWORD` | compose, support-core | Password for the `support_core` role |
| `AGENT_DB_PASSWORD` | compose | Password for the `agent` role |
| `SUPPORT_CORE_SERVICE_API_KEY` | both services | Shared key the agent sends to support-core |
| `SUPPORT_CORE_APPROVER_API_KEY` | support-core | Key a person uses to approve or reject; must differ from the service key |
| `SUPPORT_CORE_URL` | agent-service | Where support-core runs |
| `AGENT_CHECKPOINTER` | agent-service | Where paused tickets are kept: `postgres` or `memory` (tests only); no default |
| `AGENT_DB_URL` | agent-service | The `agent` database as the `agent` role; required for `postgres` |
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

- Hybrid policy search (full-text plus pgvector) over more policy documents.
- Refunds, plan changes and cancellations, each approved by a person first.
- Letting the agent save notes itself.
- An audit log of every step, tool call and decision.
- A labeled ticket set and an eval runner. Results will go in `docs/metrics.md`.
- A web console for reviewing drafts and approvals.
- Deployment.

## Docs

- [`docs/design.md`](docs/design.md): actions, rules and invariants.
