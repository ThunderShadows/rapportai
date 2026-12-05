# Test Plan — RapportAI

This plan covers the black-box automation added for the support console, support-core, and agent-service. It does not replace the existing unit and Testcontainers suites. Those stay the fast check that the code compiles and the domain rules hold without a shared stack.

## 1. Purpose

Show that a ticket can be investigated against real account data, that the system of record refuses the wrong caller and the wrong customer, and that a refund recommendation is never treated as a completed refund. The agent path under test uses a deterministic fake model so a run does not depend on a provider or a secret.

## 2. Scope

In scope:

- support-core session reads: customer, subscriptions, orders.
- Authentication and tenant boundary: missing or wrong service key, malformed customer id, unknown ids, cross-tenant order and subscription reads.
- Database workflow: API rows match `customer` and `customer_order`, a forbidden read does not change ownership, the dev seed and Flyway history are present.
- agent-service liveness, the fake-LLM ticket route, and the read-only console that proxies those reads.
- A short load smoke of the read API and agent health.
- The optional edge-case proposer, which is specified here and left out of the default run.

Out of scope:

- Writes (`issue_refund`, `change_plan`, `cancel_subscription`, `add_note`) and idempotency keys. The design describes them. The services do not expose them yet, so the suite does not invent clients for them.
- Real LLM quality, cost, or latency. The fake model is a test double, not an evaluation.
- A production capacity test. k6 on this stack is a regression smoke with explicit thresholds.
- Browser coverage beyond Chromium.

## 3. System under test

| Component | What the suite calls |
|-----------|----------------------|
| support-core | `GET /actuator/health` and `GET /api/v1/me/...` with `X-Service-Key` and `X-Customer-Id` |
| Postgres `support_core` | Seeded customers, plans, subscriptions, orders. Queried as the `support_core` role |
| agent-service | `GET /healthz`. With `LLM_PROVIDER=fake`: `POST /api/v1/tickets/run`. With `DEMO_CONSOLE=true`: `/console/` and `/api/v1/demo/...` |
| Console | Static page served by the agent. It displays account data and an investigation. It does not contain business rules |

The compose stack sets `LLM_PROVIDER=fake` and `DEMO_CONSOLE=true`. Without those variables the agent process still exposes only `/healthz`.

Dev seed identities used as fixtures:

| Customer | Id | What the data is for |
|----------|----|----------------------|
| Priya Shah | `00000000-0000-4000-8000-000000000101` | Two identical PAID Pro charges |
| Arjun Mehta | `00000000-0000-4000-8000-000000000102` | Past-due subscription; the cross-tenant order |
| Lena Fischer | `00000000-0000-4000-8000-000000000103` | Two different charge amounts |
| Sam Okafor | `00000000-0000-4000-8000-000000000104` | Control |
| Mei Tanaka | `00000000-0000-4000-8000-000000000105` | Canceled subscription |

Priya's later duplicate order is `00000000-0000-4000-8000-000000000402`. Arjun's failed order is `00000000-0000-4000-8000-000000000404`.

## 4. Strategy

Test at the boundary the caller actually uses.

- Contract and negative tests hit HTTP and assert status, problem documents, and the fields a client depends on.
- The database is the oracle for reads: the API email and the order count must match the tables, and a 403 must leave `customer_order.customer_id` where it was.
- The console is exercised through page objects. Traces and screenshots are kept on failure.
- The agent workflow is deterministic. `DeterministicFakeLlm` reads the ticket text (not the instructions around it), calls the real read tools, and drafts a reply that does not claim an action was taken. The graph, not the model, sets `needs_approval` on a refund. Tests can inject another `LlmPort` into `create_app`.
- Load is a five-user, thirty-second smoke of successful reads. Functional 4xx cases stay in the functional suites, because k6 treats them as failed requests.
- One pipeline runs the same compose file locally and in GitHub Actions. Reports are files, not log scraps.

## 5. Test types

| Type | Tool | Where |
|------|------|--------|
| Unit and in-process workflow | pytest, including the fake model | `backend/agent-service/tests` |
| Integration with Postgres | JUnit, Testcontainers, Failsafe | `backend/support-core/src/test` |
| API contract and negatives | Playwright `request`, REST Assured, Newman | `automation/playwright/tests/api`, `automation/api-java`, `automation/postman` |
| API workflow, Python service | pytest + httpx | `automation/api-python` |
| BDD scenarios | Cucumber-JVM, same client and database helpers | `automation/api-java/src/test/resources/features` |
| Database workflow | JDBC beside REST Assured | `DatabaseWorkflowTest`, Cucumber steps |
| UI | Playwright, Chromium, page object | `automation/playwright/tests/e2e`, `pages/support-console.page.ts` |
| Load | k6 | `automation/k6/read-load.js` |
| Edge-case ideas | optional script, not a test run | `automation/ai/propose_edge_cases.py` |

Playwright keeps a trace and a screenshot when a test fails (`trace: retain-on-failure`, `screenshot: only-on-failure`). JUnit XML is written for Playwright, Surefire, pytest, and Newman. k6 writes `automation/k6/reports/summary.json`.

k6 thresholds, as pass criteria for this stack:

- `http_req_failed` rate under 1%
- every check passes
- HTTP duration p95 under 500ms, including the tagged customer read

Those numbers are the bar. A measured p95 from a run belongs in the pull request and in the k6 summary, not in this plan.

## 6. Environments

| Environment | How it is built | Secrets |
|-------------|-----------------|---------|
| Local black-box | `docker compose --env-file automation/stack.env up -d --build --wait` | None. `automation/stack.env` holds obvious local passwords |
| GitHub Actions `Test automation` | The same compose file and env file on `ubuntu-latest` | None |
| Existing `CI` workflow | `./mvnw verify` (Testcontainers) and `uv run pytest` | None |

The console and the APIs are published on `127.0.0.1` only. support-core runs with the `dev` profile so Flyway applies `R__dev_seed.sql`.

## 7. Entry criteria

- The compose health checks are green: support-core `/actuator/health` is UP, agent `/healthz` returns ok.
- The database volume was initialized with this env file. A volume left over from another password or from extra rows will fail the seed assertions. Recreate it with `docker compose --env-file automation/stack.env down -v`.
- JDK 21, Node 22, Python 3.12, Docker, and k6 are on the path for a full local run. The GitHub Actions workflow installs them.
- No LLM API key is set for the default run.

## 8. Exit criteria

- Playwright (API and Chromium), REST Assured, Cucumber, pytest, and Newman pass.
- k6 exits 0, which means its thresholds passed.
- The existing support-core verify and agent lint, typecheck, and unit tests still pass.
- CI uploads the HTML report and the JUnit XML files.
- The AI proposer is not required. It is off unless `AI_TEST_IDEAS=1`.

A failed threshold or a failed assertion stops the suite. A skipped AI script is not a pass of an AI test; it is the script staying disabled.

## 9. Risks

| Risk | What we do about it |
|------|---------------------|
| `DEMO_CONSOLE` proxies account reads and does not ask for the service key | The flag defaults off. Compose binds the port to localhost. Do not enable it on a shared host |
| The fake model is not a quality signal | Tests assert workflow, approval, and the absence of action claims. They do not assert that the wording is good |
| Dev seed timestamps move (`now() - interval`) | Assertions use stable ids, emails, amounts, and statuses |
| A reused Docker volume hides a bad migration or extra customers | Seed-count and Flyway checks fail closed. The README says when to delete the volume |
| k6 p95 on a cold or shared runner | `setup()` warms the customer read. If a real run misses 500ms, change the threshold from that measurement and record both numbers. Do not paste a guessed latency into the docs |
| Write APIs arrive later | Add contract, idempotency, and database-delta tests in this same layout. Do not weaken the read tests to pretend writes exist |
| SonarQube is configured but not executed here | A scan needs a server and a token. CI does not invent one |
| AI proposals can be wrong | The script prints suggestions. Nothing in CI executes them as tests |

## 10. Traceability

| Behavior | Tests |
|----------|--------|
| support-core is up without a service key | Playwright `health is up without a service key`; REST Assured `healthIsUpWithoutAServiceKey`; Newman `health`; k6 health check |
| Session customer matches the seed | Playwright `returns the seeded customer`; REST Assured `sessionCustomerMatchesTheSeed`; Cucumber profile scenario; Newman `get customer`; console `seeded lookup shows Priya's plan and both charges`; pytest `test_demo_account_matches_the_seed` |
| Subscription list is the session plan | Playwright `lists only that customer's plan`; REST Assured `subscriptionsListTheSessionPlan`; Newman `list subscriptions` |
| Orders are newest first and both charges are 4900 | Playwright `lists orders newest first`; REST Assured `ordersListNewestFirst`; Newman `list orders` |
| Missing or wrong service key is a 401 problem | Playwright; REST Assured `missingServiceKeyIsProblem401`, `wrongServiceKeyIs401`; Cucumber missing-key scenario; Newman `missing service key` |
| Malformed `X-Customer-Id` is 401 | Playwright `malformed customer id is 401`; REST Assured `malformedCustomerHeaderIs401` |
| Unknown customer is 404 | Playwright; REST Assured `unknownCustomerIs404`; Newman `unknown customer`; console `unknown customer shows an error` |
| Cross-tenant order is 403, body hides the owner, row owner is unchanged | Playwright `cross-tenant order is 403 and hides the owner`; REST Assured `crossTenantOrderIs403AndDoesNotLeakTheOwner`; Cucumber ownership scenario; `crossTenantReadDoesNotChangeOrderOwnership`; Newman `cross-tenant order` |
| Unknown order is 404 | Playwright `unknown order is 404`; REST Assured `unknownOrderIs404` |
| Malformed order id is 400 | Playwright `malformed order id is 400`; REST Assured `malformedOrderIdIs400` |
| API customer matches `customer` | `customerApiMatchesTheCustomerRow`; Cucumber email step |
| API order count matches `customer_order` | `orderCountMatchesTheOrderTable` |
| Dev seed and Flyway | `devSeedLoadsFiveCustomers`; `flywayVersionThreeAndDevSeedSucceeded` |
| Agent liveness and demo health | Playwright `healthz is ok`; pytest `test_healthz`, `test_demo_health_sees_support_core`; Newman `healthz`, `demo health`; console `shows both services up` |
| Duplicate charge recommends a refund that still needs approval, and the reply does not say a refund was issued | Playwright API and console; pytest `test_duplicate_charge_is_deterministic_and_needs_approval`; Newman `duplicate charge ticket`; `test_billing_ticket_uses_the_read_tools_and_code_requires_approval` |
| Product question hands off `out_of_scope` without a tool call | Playwright API and console; pytest `test_product_question_hands_off`; Newman `product question`; `test_product_question_hands_off_without_reading_the_account` |
| Unknown customer on a billing ticket hands off `tool_not_found` | Playwright `unknown customer hands off on the tool error`; pytest `test_unknown_customer_hands_off` |
| Malformed ticket body is 422 | Playwright `malformed ticket is 422`; pytest `test_malformed_ticket_is_422` |
| Console validation | `empty customer id shows an error`; `invalid customer id shows an error`; `investigation before lookup explains that a customer is required` |
| Narrow layout | `lookup stays usable on a narrow viewport` |
| Hooks stay off by default | `test_hooks_are_absent_unless_enabled` |
| Injected model is the one that runs | `test_ticket_route_uses_the_injected_model` |
| Read smoke under load | `automation/k6/read-load.js` |
| AI proposer stays disabled | `test_ai_script_skips_unless_asked` |

## 11. Reporting

Local and CI both run `automation/run-suite.sh`. GitHub Actions uploads:

- Playwright HTML report and failure traces/screenshots
- Playwright, Surefire, pytest, and Newman JUnit XML
- k6 `summary.json`

Do not copy a latency or a pass count into this document from memory. Read them from that run.

## 12. Tools considered and not duplicated

The role description also names Selenium, JMeter, Jenkins, and SonarQube.

- Selenium drives the same browser flows Playwright already drives. CI keeps one browser toolchain. The page object is the part that would move.
- JMeter would express the same p95 and error-rate thresholds. k6 is the script that runs in CI.
- Jenkins would be checkout, compose up, the test stages in `run-suite.sh`, and archived JUnit/HTML. GitHub Actions is that pipeline.
- SonarQube: `sonar-project.properties` is the project file. Run `sonar-scanner` when `SONAR_HOST_URL` and `SONAR_TOKEN` exist. This repository's workflows do not call it.

## 13. AI-assisted testing

`automation/ai/propose_edge_cases.py` reads `automation/openapi/*.openapi.json` and asks a model for edge-case HTTP inputs. It exits 0 without a network call unless `AI_TEST_IDEAS=1`. With the flag, it needs `GOOGLE_API_KEY` or `XAI_API_KEY` and prints the model's text. `AI_TEST_MODEL` overrides the default model name. Proposals are not executed.

## 14. How to run

See the README. The one-shot command is `bash automation/run-suite.sh`.
