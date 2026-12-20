#!/bin/sh
set -eu

OWNER_PW="$(head -n 1 /run/secrets/opermand_owner | tr -d '\r')"
APP_PW="$(head -n 1 /run/secrets/opermand_app | tr -d '\r')"

psql -v ON_ERROR_STOP=1 \
  --username "$POSTGRES_USER" \
  --dbname postgres \
  -v owner_pw="$OWNER_PW" \
  -v app_pw="$APP_PW" <<'EOSQL'
CREATE ROLE opermand_test LOGIN CREATEDB PASSWORD :'owner_pw';
CREATE ROLE opermand_test_app LOGIN PASSWORD :'app_pw';
CREATE DATABASE opermand_test OWNER opermand_test ENCODING 'UTF8' TEMPLATE template0 LC_COLLATE 'C.UTF-8' LC_CTYPE 'C.UTF-8';
EOSQL

psql -v ON_ERROR_STOP=1 \
  --username "$POSTGRES_USER" \
  --dbname opermand_test <<'EOSQL'
REVOKE ALL ON DATABASE opermand_test FROM PUBLIC;
GRANT CONNECT, TEMPORARY, CREATE ON DATABASE opermand_test TO opermand_test;
GRANT CONNECT, TEMPORARY ON DATABASE opermand_test TO opermand_test_app;
ALTER SCHEMA public OWNER TO opermand_test;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO opermand_test;
GRANT USAGE ON SCHEMA public TO opermand_test_app;
ALTER DEFAULT PRIVILEGES FOR ROLE opermand_test IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO opermand_test_app;
ALTER DEFAULT PRIVILEGES FOR ROLE opermand_test IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO opermand_test_app;
EOSQL
