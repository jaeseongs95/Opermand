# Historical Migration Invariants (2.x to 3.0+)

**English** | [한국어](deployment-180.ko.md) · [README](../README.md)

> **Historical Archive (`3.0.0`+):** This document records the migration and rollback safety invariants introduced during the `2.0.0` history-migration cycle and carried forward into `opermand-migrate` and `opermand-store`. For current Java 25 installation and upgrades, use [Installation Workflow](install-workflow.md), `packaging/linux/install-server.sh`, `packaging/windows/install-service.ps1`, Debian/RPM packages, or `docker/Dockerfile.java`.

## Current Java 3.x / 4.x Upgrade & Migration Architecture

- **Server & client artifacts:** Built as executable Java 25 Spring Boot JARs (`./gradlew bootJar`) with Debian, RPM, Windows (`prunsrv`), and container packaging under `packaging/` and `docker/Dockerfile.java`.
- **Linux service & data layout:** `opermand.service` running as unprivileged user `opermand`, config in `/etc/opermand/opermand.env`, data and H2/PostgreSQL migrations under `/var/lib/opermand` (`BRIDGE_DATA_DIR`).
- **Legacy 2.x import (`opermand-migrate`):** Validates legacy environment keys against `SettingsContract` (refusing removed 2.x keys via `LegacyKeyGuard`), reads legacy 2.x SQLite stores read-only (the only module bundling `sqlite-jdbc`), and migrates compatible historical records into the canonical database schema managed by `opermand-store`'s built-in ANSI SQL migration runner (`db/expand`).

## Migration & Durability Invariants Preserved

1. **Read-only source inspection & archive pinning:** Legacy source databases are opened read-only and archived with SHA-256 verification before writing canonical tables; source files are never mutated or silently deleted.
2. **Bounded retained history budgets:** Historical imports enforce explicit row and UTF-8 byte caps so imported legacy records never starve new operational storage budgets or trigger unbounded memory parsing.
3. **Global `operationKey` uniqueness:** Key collisions across sources or existing canonical rows fail closed (`OPERATION_KEY_CONFLICT`) rather than silently renaming keys or overwriting prior results.
4. **No re-execution of imported records:** Terminal states (`completed`, `failed`, `cancelled`, `expired`, `denied`, `unknown`) preserve their original status; non-terminal legacy rows import solely as `unknown` evidence and are never queued or re-executed.
5. **No down-migration after post-start writes (`DOWNMIGRATION_FORBIDDEN_AFTER_WRITES`):** Once a newer release starts and writes to persistent storage, automatic rollback to an older schema is refused. Recover forward with a fixed release instead of rolling mutated storage backward.
6. **Transaction & crash durability:** Failed migration batches roll back cleanly without corrupting previously committed data; verification suites run via:

```bash
./gradlew --no-daemon :opermand-migrate:test :opermand-store:test
```
