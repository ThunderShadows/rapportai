#!/usr/bin/env bash
# Start the compose stack (unless SKIP_COMPOSE=1) and run every black-box suite.
# Measured k6 numbers are printed by k6 and written to automation/k6/reports/summary.json.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

set -a
# shellcheck disable=SC1091
source "$ROOT/automation/stack.env"
set +a

cleanup() {
  local status=$?
  if [[ $status -ne 0 ]]; then
    echo "Suite failed (exit ${status}). Recent compose logs:"
    docker compose --env-file "$ROOT/automation/stack.env" logs --tail 80 || true
  fi
  exit "$status"
}
trap cleanup EXIT

mkdir -p \
  "$ROOT/automation/playwright/reports" \
  "$ROOT/automation/postman/reports" \
  "$ROOT/automation/api-python/reports" \
  "$ROOT/automation/k6/reports"

if [[ "${SKIP_COMPOSE:-0}" != "1" ]]; then
  echo "==> docker compose up"
  docker compose --env-file "$ROOT/automation/stack.env" up -d --build --wait
fi

echo "==> playwright"
(
  cd "$ROOT/automation/playwright"
  npm ci
  if [[ "${CI:-}" == "true" ]]; then
    npx playwright install --with-deps chromium
  else
    npx playwright install chromium
  fi
  npx tsc --noEmit
  npx playwright test
  npm run newman
)

echo "==> rest assured and cucumber"
(
  cd "$ROOT/automation/api-java"
  # Reuse support-core's wrapper so CI does not need a system mvn.
  "$ROOT/backend/support-core/mvnw" -B -ntp test
)

echo "==> pytest"
(
  cd "$ROOT/automation/api-python"
  python3 -m venv .venv
  .venv/bin/pip install -q -r requirements.txt
  .venv/bin/pytest --junitxml=reports/pytest.xml
)

echo "==> k6"
k6 run "$ROOT/automation/k6/read-load.js"

echo "==> suites passed"
