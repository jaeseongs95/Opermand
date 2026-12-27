# Local PostgreSQL Test Database

**English** | [한국어](local-test-db.ko.md) · [README](../README.md)

This guide explains how to run the opt-in PostgreSQL 18 integration test suite (`:opermand-store:externalDbmsTest`) against the repository's Docker Compose test database (`dev/test-db/compose.yaml`) and inspect it from IntelliJ IDEA.

The product JARs and the default unit-test suite (`./gradlew check`) remain H2-only and do not bundle or depend on the PostgreSQL JDBC driver.

## Services

`dev/test-db/compose.yaml` defines two PostgreSQL 18 services bound strictly to loopback (`127.0.0.1`):

| Service | Port | Database | Storage | Purpose |
|---|---|---|---|---|
| `postgres` | `127.0.0.1:55433` | `opermand_test` | `tmpfs` (durability off) | Ephemeral target for `:opermand-store:externalDbmsTest` |
| `inspect` | `127.0.0.1:55436` | `opermand_inspect` | Persistent volume `opermand_inspect_data` | Reference database for IntelliJ IDEA schema and query inspection (`opermand` schema, `portal_meta.expand_history`) |

## Start and Stop

Run these commands from the repository root:

```sh
docker compose -f dev/test-db/compose.yaml up -d --wait
docker compose -f dev/test-db/compose.yaml ps
# Recreate only the ephemeral test service without stopping inspect:
docker compose -f dev/test-db/compose.yaml up -d --force-recreate --wait postgres
docker compose -f dev/test-db/compose.yaml down
```

Both containers run in UTC with UTF-8 encoding and enforce `scram-sha-256` password authentication (including container-internal `local`, `127.0.0.1/32`, and `::1/128` connections) using the public test-only password files in `dev/test-db/`.

The `inspect` service initializes an empty `opermand` application schema (not `public`, with `PUBLIC` revoked and `search_path = opermand`) and `portal_meta` tracking schema via `dev/test-db/init-inspect/10-init-opermand-inspect.sh`, keeping schema changes persisted across restarts in the named volume `opermand_inspect_data`.

## Run the External DBMS Verification

From `java/`:

```sh
./gradlew :opermand-store:externalDbmsTest
```

On Windows PowerShell:

```powershell
.\gradlew.bat :opermand-store:externalDbmsTest
```

Each run creates a fresh isolated database (`opermand_it_<epoch>_<hex>`), verifies wrong-password rejection, UTC/UTF-8 configuration, idempotent execution of all expand migrations, post-migration revocation of `UPDATE`/`DELETE` on append-only tables (`audit_record`, `operation_execution_timeline`, `device_token`, `device_token_revocation`, `operation_event`) from `opermand_test_app`, `SqlBuilder` catalog queries, core JDBC stores (`JdbcAuditLog`, `JdbcDeviceTokenStore`, `DesktopLeaseStore`, `StagedRemoveStore`, `JdbcAdminSessionStore`, `JdbcRefusalStreakLog`), and SQL `CHECK` constraints, then drops the temporary database.

Override defaults when targeting another PostgreSQL instance:

| Gradle property | Default |
|---|---|
| `opermand.test.db.jdbc-url` | `jdbc:postgresql://127.0.0.1:55433/opermand_test` |
| `opermand.test.db.user` | `opermand_test` |
| `opermand.test.db.password-file` | `dev/test-db/owner.pw` (resolved from repo root) |
| `opermand.test.db.app-user` | `opermand_test_app` |
| `opermand.test.db.app-password-file` | `dev/test-db/app.pw` (resolved from repo root) |

## IntelliJ IDEA Connection

### Test DB (`postgres`)

| Setting | Value |
|---|---|
| Database type | PostgreSQL |
| Host | `127.0.0.1` |
| Port | `55433` |
| Database | `opermand_test` |
| User (owner) | `opermand_test` |
| Password (owner) | First line of `dev/test-db/owner.pw` |
| User (app, DML-only) | `opermand_test_app` |
| Password (app) | First line of `dev/test-db/app.pw` |
| JDBC URL | `jdbc:postgresql://127.0.0.1:55433/opermand_test` |

### Reference DB (`inspect`)

| Setting | Value |
|---|---|
| Database type | PostgreSQL |
| Host | `127.0.0.1` |
| Port | `55436` |
| Database | `opermand_inspect` |
| Default schema | `opermand` (metadata in `portal_meta`) |
| User (owner) | `opermand_inspect` |
| Password (owner) | First line of `dev/test-db/owner.pw` |
| User (app, DML-only) | `opermand_inspect_app` |
| Password (app) | First line of `dev/test-db/app.pw` |
| JDBC URL | `jdbc:postgresql://127.0.0.1:55436/opermand_inspect` |

Enable **Show all databases** in the IntelliJ data source settings to observe temporary `opermand_it_*` databases while paused at a debugger breakpoint. Keep **Settings > Build Tools > Gradle > Run tests using** set to **Gradle** so default system properties are passed automatically.

## Troubleshooting

- **`password authentication failed`**: Verify `dev/test-db/*.pw`, `dev/test-db/init/10-init-opermand-test.sh`, and `dev/test-db/init-inspect/10-init-opermand-inspect.sh` use LF line endings, then recreate the container (`up -d --force-recreate --wait postgres` for `postgres`, or `down` and `up -d --wait`).
- **Connection refused**: Ensure Docker Desktop is running and `docker compose -f dev/test-db/compose.yaml ps` reports `healthy`.
- **Real credentials**: Never put real passwords or production data into `dev/test-db/`.
