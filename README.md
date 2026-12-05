# RapportAI

[![CI](https://github.com/ThunderShadows/rapportai/actions/workflows/ci.yml/badge.svg)](https://github.com/ThunderShadows/rapportai/actions/workflows/ci.yml)
[![Test automation](https://github.com/ThunderShadows/rapportai/actions/workflows/test-automation.yml/badge.svg)](https://github.com/ThunderShadows/rapportai/actions/workflows/test-automation.yml)

RapportAI is an AI support agent that resolves routine billing and account tickets by investigating real account data and written policy, then resolving, explaining, asking a human, or escalating. It's built to fail safe: the model never picks the customer, every write is idempotent and audited, refunds need approval, and a 200-ticket eval suite tracks the wrong-action rate on every change.

Design and invariants: [docs/design.md](docs/design.md). Test strategy: [TEST_PLAN.md](TEST_PLAN.md).

## Local stack

The compose file starts Postgres, support-core (dev seed), and agent-service. The agent uses `LLM_PROVIDER=fake`, so no model API key is required. The read-only console is served only because the stack sets `DEMO_CONSOLE=true`.

```bash
docker compose --env-file automation/stack.env up -d --build --wait
```

- support-core: http://127.0.0.1:8080/actuator/health
- agent: http://127.0.0.1:8000/healthz
- console: http://127.0.0.1:8000/console/

`automation/stack.env` is a set of obvious local passwords, not production secrets. If a previous database volume was created with different passwords, or you need a clean seed:

```bash
docker compose --env-file automation/stack.env down -v
```

A real provider still runs through `backend/agent-service` on the host (`python -m agent_service.demo`) with the variables in `.env.example`. That path is not part of the automated suite.

## Tests

Black-box suites (Playwright, REST Assured, Cucumber, pytest, Newman, k6) against the stack:

```bash
bash automation/run-suite.sh
```

The script builds and waits for compose, then runs each suite. `SKIP_COMPOSE=1` reuses a stack that is already up. k6 prints its summary and writes `automation/k6/reports/summary.json`. Pass criteria include p95 under 500ms and an HTTP error rate under 1%. Copy measured numbers from that summary; do not treat the threshold as a measurement.

Individual suites, with the stack already up:

```bash
# Playwright API + console. Traces and screenshots are kept on failure.
cd automation/playwright && npm ci && npx playwright install chromium && npx playwright test

# Newman collection
cd automation/playwright && npm run newman

# REST Assured and Cucumber, including database checks
backend/support-core/mvnw -B -ntp -f automation/api-java/pom.xml test

# agent-service HTTP checks, and the check that the AI proposer stays off
cd automation/api-python && python3 -m venv .venv && .venv/bin/pip install -r requirements.txt && .venv/bin/pytest

# load smoke, from the repository root
k6 run automation/k6/read-load.js
```

Unit and integration tests that do not need the compose stack:

```bash
# support-core: Surefire unit tests and Failsafe tests on Testcontainers Postgres
cd backend/support-core && ./mvnw -B -ntp verify

# agent-service: lint, types, and offline tests (fake model, no network)
cd backend/agent-service && uv sync --frozen && uv run ruff check . && uv run ruff format --check . && uv run mypy src tests && uv run pytest
```

GitHub Actions runs both. `CI` is the Maven and pytest job. `Test automation` starts compose and uploads the Playwright HTML report plus JUnit XML.

## Optional

Edge-case ideas from the OpenAPI documents. This does not run in CI:

```bash
AI_TEST_IDEAS=1 GOOGLE_API_KEY=... python3 automation/ai/propose_edge_cases.py
```

`XAI_API_KEY` works the same way. Set `AI_TEST_MODEL` to choose the model. With the flag unset the script prints `skipped` and exits 0.

SonarQube is described by `sonar-project.properties`. Run `sonar-scanner` when `SONAR_HOST_URL` and `SONAR_TOKEN` are available. The workflows here do not call it.
