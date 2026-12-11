# Maintenance Reservations, Cutover, and Recovery

**English** | [한국어](maintenance-test-and-recovery.ko.md) · [README](../README.md)

Opermand provides persistent maintenance reservations through the Admin API (`/api/maintenance`) so upgrades, configuration edits, and restarts can drain active work safely without launching new remote operations mid-cutover.

## Automated Verification

Verify maintenance reservation ownership, conflict rejection, startup failure guards, and recovery logic against isolated test fixtures without touching any running server:

```bash
./gradlew --no-daemon :opermand-server:test
```

Confirm in test coverage that:

- New remote submissions and transfers are rejected while a maintenance reservation is active.
- Incompatible capability or revision checks prevent unsafe reservation mutations.
- Owner identifiers and administrative tokens never appear in logs or error responses.
- Startup failure recovery (`StartupFailureGuard`) restores recorded ENV backups on failed boot without overwriting unrelated data.

## Service Cutover Procedure (Linux & Windows)

1. **Inspect active state:** Over an independent administrator terminal, confirm there are no pending approvals, running commands, or active file transfers across all targets, then reserve maintenance in the Admin Console or via `/api/maintenance`.
2. **Stop the service cleanly:**
   - Linux: `sudo systemctl stop opermand.service` and confirm `systemctl is-active opermand.service` reports inactive.
   - Windows: `packaging/windows/install-service.ps1` automatically stops the running service (`prunsrv //SS//Opermand`) and waits for `Stopped` before swapping `opermand.jar`.
3. **Install or upgrade with checksum verification:** Deploy the SHA-256 verified JAR (`packaging/linux/install-server.sh` on Linux, `packaging/windows/install-service.ps1 -ExpectedJarSha256 ...` on Windows, or Debian/RPM package upgrade).
4. **Verify health before releasing maintenance:** Confirm `opermand.service` (or Windows service) health, target listings, preserved policies, and unauthenticated `401` rejection before releasing maintenance. If startup fails or state is uncertain, do not loop restarts—inspect logs and restore verified backups manually.

## Container Upgrade & Image Provenance Boundaries

- Run Opermand containers (`docker/Dockerfile.java`) with a read-only root filesystem, non-root user, dropped capabilities, and `no-new-privileges`. Never mount the Docker socket into the service container.
- Verify the build provenance and SHA-256 digest of both the running image and the candidate image before cutover. When pinning trusted image digests on host storage (`/etc/opermand/trusted-images/<64-hex>.sha256`), keep parent directories `root`-owned (`0700` for `trusted-images`, `0600` for digest files).
- Keep the host environment file and its parent directory `root`-owned and non-writable by others. If the environment file hash changes unexpectedly between pre-check and replacement, retain the maintenance reservation and abort the swap.
- Never automatically roll back persistent storage to an older schema after a newer release has started and written data; recover forward with a verified release instead.

## Recovery Rules

- Never place administrator tokens, bearer secrets, or reservation tokens in chat, shell command arguments, or logs.
- On lost HTTP responses during maintenance reserve/release or service restart, never auto-retry state-changing POST requests blindly; query current reservation and service status over an independent management path first.
- Restarting the service never automatically re-executes in-flight operations whose remote outcome became `unknown`.
