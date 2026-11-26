#!/usr/bin/env bash
# Runs once, on first start of an empty data volume.
# One database per service, each owned by its own login role.
# PUBLIC loses CONNECT so a role can only reach the database it owns:
# the agent role cannot connect to support_core, and vice versa.
# Extensions that need superuser (vector) are created at the end of this script.
set -euo pipefail

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
  -v core_pw="$SUPPORT_CORE_DB_PASSWORD" \
  -v agent_pw="$AGENT_DB_PASSWORD" <<'SQL'
CREATE ROLE support_core LOGIN PASSWORD :'core_pw';
CREATE ROLE agent        LOGIN PASSWORD :'agent_pw';

CREATE DATABASE support_core OWNER support_core;
CREATE DATABASE agent        OWNER agent;

REVOKE CONNECT, TEMPORARY ON DATABASE support_core FROM PUBLIC; 
REVOKE CONNECT, TEMPORARY ON DATABASE agent        FROM PUBLIC;
SQL

# pgvector is not a trusted extension: only a superuser can create it.
# Create it here, inside support_core (extensions are per database);
# support-core's migrations only verify it exists.
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname support_core \
  -c 'CREATE EXTENSION IF NOT EXISTS vector;'
