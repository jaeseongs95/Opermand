#!/bin/sh
set -eu

OWNER_PW="$(head -n 1 /run/secrets/opermand_owner | tr -d '\r')"
APP_PW="$(head -n 1 /run/secrets/opermand_app | tr -d '\r')"
test -n "$OWNER_PW"
test -n "$APP_PW"

OWNER_PW="$OWNER_PW" APP_PW="$APP_PW" \
psql -v ON_ERROR_STOP=1 \
  --username "$POSTGRES_USER" \
  --dbname postgres <<'EOSQL'
\getenv owner_pw OWNER_PW
\getenv app_pw APP_PW
CREATE ROLE opermand_inspect LOGIN PASSWORD :'owner_pw';
CREATE ROLE opermand_inspect_app LOGIN PASSWORD :'app_pw';
CREATE DATABASE opermand_inspect OWNER opermand_inspect ENCODING 'UTF8' TEMPLATE template0 LC_COLLATE 'C.UTF-8' LC_CTYPE 'C.UTF-8';
ALTER ROLE opermand_inspect SET search_path = opermand;
ALTER ROLE opermand_inspect_app SET search_path = opermand;
ALTER DATABASE opermand_inspect SET search_path = opermand;
EOSQL
unset OWNER_PW APP_PW

psql -v ON_ERROR_STOP=1 \
  --username "$POSTGRES_USER" \
  --dbname opermand_inspect <<'EOSQL'
REVOKE ALL ON DATABASE opermand_inspect FROM PUBLIC;
GRANT CONNECT, TEMPORARY, CREATE ON DATABASE opermand_inspect TO opermand_inspect;
GRANT CONNECT, TEMPORARY ON DATABASE opermand_inspect TO opermand_inspect_app;

REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE SCHEMA opermand AUTHORIZATION opermand_inspect;
REVOKE ALL ON SCHEMA opermand FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA opermand TO opermand_inspect;
GRANT USAGE ON SCHEMA opermand TO opermand_inspect_app;
ALTER DEFAULT PRIVILEGES FOR ROLE opermand_inspect IN SCHEMA opermand
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO opermand_inspect_app;
ALTER DEFAULT PRIVILEGES FOR ROLE opermand_inspect IN SCHEMA opermand
  GRANT USAGE, SELECT ON SEQUENCES TO opermand_inspect_app;

CREATE SCHEMA portal_meta AUTHORIZATION opermand_inspect;
REVOKE ALL ON SCHEMA portal_meta FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA portal_meta TO opermand_inspect;
EOSQL

# Append-only tables (audit_record, operation_execution_timeline, device_token,
# device_token_revocation, operation_event) are created later by schema migrations,
# so per-table REVOKE UPDATE, DELETE cannot run at empty-DB init.
# Test setups and deployments must run after migrations:
#   REVOKE UPDATE, DELETE ON TABLE opermand.audit_record, opermand.operation_execution_timeline, opermand.device_token, opermand.device_token_revocation, opermand.operation_event FROM opermand_inspect_app;

# Replace initdb's default local/loopback trust rules with scram-sha-256 before the
# real server starts (the temporary init server shuts down via signal without psql auth).
HBA_FILE="$(psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres -Atc 'SHOW hba_file')"
test -n "$HBA_FILE"
cat > "$HBA_FILE" <<'EOF'
local   all             all                                     scram-sha-256
host    all             all             127.0.0.1/32            scram-sha-256
host    all             all             ::1/128                 scram-sha-256
host    all             all             all                     scram-sha-256
EOF
