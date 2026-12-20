# Local PostgreSQL Test Database

**English** | [한국어](local-test-db.ko.md) · [README](../README.md)

This guide explains how to run the opt-in PostgreSQL 18 integration test suite (`:opermand-store:externalDbmsTest`) against the repository's Docker Compose test database (`dev/test-db/compose.yaml`) and inspect it from IntelliJ IDEA.

The product JARs and the default unit-test suite (`./gradlew check`) remain H2-only and do not bundle or depend on the PostgreSQL JDBC driver.

## Start and Stop

Run these commands from the repository root:

```sh
docker compose -f dev/test-db/compose.yaml up -d --wait
docker compose -f dev/test-db/compose.yaml ps
docker compose -f dev/test-db/compose.yaml down
```

The container binds strictly to `127.0.0.1:55433`, stores data on `tmpfs` with durability settings turned off for test speed, runs in UTC with UTF-8 encoding, and enforces `scram-sha-256` password authentication (including container-internal `local`, `127.0.0.1/32`, and `::1/128` connections) using the public test-only password files in `dev/test-db/`.

## Run the External DBMS Verification

From `java/`:

```sh
./gradlew :opermand-store:externalDbmsTest
```

On Windows PowerShell:

```powershell
.\gradlew.bat :opermand-store:externalDbmsTest
```

Each run creates a fresh isolated database (`opermand_it_<epoch>_<hex>`), verifies wrong-password rejection, UTC/UTF-8 configuration, idempotent execution of all expand migrations, post-migration revocation of `UPDATE`/`DELETE` on append-only tables (`audit_record`, `operation_execution_timeline`) from `opermand_test_app`, `SqlBuilder` catalog queries, core JDBC stores (`JdbcAuditLog`, `JdbcDeviceTokenStore`, `DesktopLeaseStore`, `StagedRemoveStore`, `JdbcAdminSessionStore`, `JdbcRefusalStreakLog`), and SQL `CHECK` constraints, then drops the temporary database.

Override defaults when targeting another PostgreSQL instance:

| Gradle property | Default |
|---|---|
| `opermand.test.db.jdbc-url` | `jdbc:postgresql://127.0.0.1:55433/opermand_test` |
| `opermand.test.db.user` | `opermand_test` |
| `opermand.test.db.password-file` | `dev/test-db/owner.pw` (resolved from repo root) |
| `opermand.test.db.app-user` | `opermand_test_app` |
| `opermand.test.db.app-password-file` | `dev/test-db/app.pw` (resolved from repo root) |

## IntelliJ IDEA Connection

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

Enable **Show all databases** in the IntelliJ data source settings to observe temporary `opermand_it_*` databases while paused at a debugger breakpoint. Keep **Settings > Build Tools > Gradle > Run tests using** set to **Gradle** so default system properties are passed automatically.

## Troubleshooting

- **`password authentication failed`**: Verify `dev/test-db/*.pw` and `dev/test-db/init/10-init-opermand-test.sh` use LF line endings, then recreate the container with `down` and `up -d --wait`.
- **Connection refused**: Ensure Docker Desktop is running and `docker compose -f dev/test-db/compose.yaml ps` reports `healthy`.
- **Real credentials**: Never put real passwords or production data into `dev/test-db/`.
