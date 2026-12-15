#!/usr/bin/env bash
set -euo pipefail

# Hardened Linux installation script for Opermand.
# Creates the unprivileged system account, private storage directories (0700),
# private environment file (0600), and systemd unit, verifying the JAR checksum
# when provided.

umask 077

JAR_SRC="${1:-}"
SHA256_EXPECTED="${SHA256_EXPECTED:-}"
DRY_RUN="${DRY_RUN:-false}"

INSTALL_JAR="/usr/lib/opermand/opermand.jar"
SYSTEMD_UNIT="/etc/systemd/system/opermand.service"
ENV_DIR="/etc/opermand"
ENV_FILE="/etc/opermand/opermand.env"
DATA_DIR="/var/lib/opermand"
SERVICE_USER="opermand"
SERVICE_GROUP="opermand"

usage() {
    cat <<'EOF'
Usage: sudo bash install-server.sh <path-to-opermand-server.jar>

Environment variables:
  SHA256_EXPECTED   Optional expected SHA-256 hex digest of the JAR (verified before install).
  DRY_RUN=true      Print actions without modifying system files or systemd state.
EOF
}

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
    usage
    exit 0
fi

if [[ -z "$JAR_SRC" ]]; then
    echo "Error: path to opermand-server JAR is required." >&2
    usage >&2
    exit 2
fi

if [[ "$JAR_SRC" == -* ]]; then
    echo "Error: JAR path must not start with '-': $JAR_SRC" >&2
    exit 2
fi

if [[ ! -f "$JAR_SRC" || -L "$JAR_SRC" ]]; then
    echo "Error: JAR must be a regular, non-symlink file: $JAR_SRC" >&2
    exit 1
fi

if [[ -n "$SHA256_EXPECTED" ]]; then
    if ! [[ "$SHA256_EXPECTED" =~ ^[A-Fa-f0-9]{64}$ ]]; then
        echo "Error: SHA256_EXPECTED must be a 64-character hex digest." >&2
        exit 1
    fi
fi

refuse_symlink() {
    if [[ -L "$1" ]]; then
        echo "Error: refusing symlink path: $1" >&2
        exit 1
    fi
}

if [[ "$DRY_RUN" == "true" ]]; then
    if [[ -n "$SHA256_EXPECTED" ]]; then
        ACTUAL_SHA="$(sha256sum -- "$JAR_SRC" | awk '{print tolower($1)}')"
        EXPECTED_LOWER="$(printf '%s' "$SHA256_EXPECTED" | tr '[:upper:]' '[:lower:]')"
        if [[ "$ACTUAL_SHA" != "$EXPECTED_LOWER" ]]; then
            echo "Error: SHA-256 verification failed for $JAR_SRC" >&2
            exit 1
        fi
    fi
    printf '[dry-run] Would ensure user/group %s:%s\n' "$SERVICE_USER" "$SERVICE_GROUP"
    printf '[dry-run] Would install JAR %s -> %s (0640)\n' "$JAR_SRC" "$INSTALL_JAR"
    printf '[dry-run] Would provision %s (0700) and %s (0750 root:%s)\n' "$DATA_DIR" "$ENV_DIR" "$SERVICE_GROUP"
    printf '[dry-run] Would ensure template %s (0600 root:root) and systemd unit %s (0644)\n' "$ENV_FILE" "$SYSTEMD_UNIT"
    exit 0
fi

if [[ "$(id -u)" -ne 0 ]]; then
    echo "Error: root privileges are required (run with sudo)." >&2
    exit 1
fi

if ! command -v java >/dev/null 2>&1; then
    echo "Error: Java runtime (JDK 25+) is required in PATH." >&2
    exit 1
fi

JAVA_VER_LINE="$(java -version 2>&1 | head -n 1 || true)"
JAVA_MAJOR="$(printf '%s\n' "$JAVA_VER_LINE" | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p')"
if [[ -z "$JAVA_MAJOR" || "$JAVA_MAJOR" -lt 25 ]]; then
    echo "Error: Java 25 or newer is required (found: ${JAVA_VER_LINE:-unknown})." >&2
    exit 1
fi

SCRIPT_DIR="$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
UNIT_SRC="$SCRIPT_DIR/../debian/opermand.service"
if [[ ! -f "$UNIT_SRC" || -L "$UNIT_SRC" ]]; then
    echo "Error: systemd service template missing: $UNIT_SRC" >&2
    exit 1
fi

if ! getent group "$SERVICE_GROUP" >/dev/null 2>&1; then
    groupadd --system "$SERVICE_GROUP"
fi
if ! getent passwd "$SERVICE_USER" >/dev/null 2>&1; then
    useradd --system --gid "$SERVICE_GROUP" \
        --home-dir "$DATA_DIR" --no-create-home \
        --shell /usr/sbin/nologin "$SERVICE_USER"
fi

refuse_symlink /usr/lib/opermand
refuse_symlink "$DATA_DIR"
refuse_symlink "$ENV_DIR"
refuse_symlink "$INSTALL_JAR"
if [[ -d "$INSTALL_JAR" ]]; then
    echo "Error: refusing directory at JAR install path: $INSTALL_JAR" >&2
    exit 1
fi
refuse_symlink "$SYSTEMD_UNIT"
refuse_symlink "$ENV_FILE"

install -d -m 0750 -o "$SERVICE_USER" -g "$SERVICE_GROUP" /usr/lib/opermand
install -d -m 0700 -o "$SERVICE_USER" -g "$SERVICE_GROUP" "$DATA_DIR"
install -d -m 0750 -o root -g "$SERVICE_GROUP" "$ENV_DIR"
chown -h "$SERVICE_USER:$SERVICE_GROUP" /usr/lib/opermand "$DATA_DIR"
chmod 0750 /usr/lib/opermand
chmod 0700 "$DATA_DIR"
chown -h root:"$SERVICE_GROUP" "$ENV_DIR"
chmod 0750 "$ENV_DIR"

refuse_symlink "$INSTALL_JAR"
if [[ -d "$INSTALL_JAR" ]]; then
    echo "Error: refusing directory at JAR install path: $INSTALL_JAR" >&2
    exit 1
fi
refuse_symlink "$SYSTEMD_UNIT"
JAR_STAGE_DIR=$(mktemp -d /usr/lib/.opermand-stage.XXXXXX)
trap 'rm -rf -- "$JAR_STAGE_DIR"' EXIT INT TERM
chown -- root:root "$JAR_STAGE_DIR"
chmod 0700 -- "$JAR_STAGE_DIR"
install -m 0640 -o "$SERVICE_USER" -g "$SERVICE_GROUP" -- "$JAR_SRC" "$JAR_STAGE_DIR/opermand.jar"
if [[ -n "$SHA256_EXPECTED" ]]; then
    ACTUAL_SHA="$(sha256sum -- "$JAR_STAGE_DIR/opermand.jar" | awk '{print tolower($1)}')"
    EXPECTED_LOWER="$(printf '%s' "$SHA256_EXPECTED" | tr '[:upper:]' '[:lower:]')"
    if [[ "$ACTUAL_SHA" != "$EXPECTED_LOWER" ]]; then
        echo "Error: SHA-256 verification failed for staged $JAR_SRC" >&2
        exit 1
    fi
fi
mv -fT -- "$JAR_STAGE_DIR/opermand.jar" "$INSTALL_JAR"
rmdir -- "$JAR_STAGE_DIR"
trap - EXIT INT TERM
install -m 0644 -o root -g root -- "$UNIT_SRC" "$SYSTEMD_UNIT"

refuse_symlink "$ENV_FILE"
if [[ ! -f "$ENV_FILE" ]]; then
    cat <<'EOF' > "$ENV_FILE"
# Opermand environment configuration
# Set distinct high-entropy tokens (minimum 16 characters each) before starting the service.
# BRIDGE_MCP_TOKEN=
# BRIDGE_ADMIN_TOKEN=
# BRIDGE_VIEWER_TOKEN=
# BRIDGE_OPERATOR_TOKEN=
# BRIDGE_MCP_AGENT_TOKENS=
BRIDGE_MCP_PORT=39124
BRIDGE_ADMIN_PORT=39125
BRIDGE_HOST_KEY_MODE=strict
BRIDGE_STEP_UP_WINDOW_SECONDS=900
BRIDGE_DATA_DIR=/var/lib/opermand
EOF
fi
refuse_symlink "$ENV_FILE"
chown -h root:root "$ENV_FILE"
chmod 0600 "$ENV_FILE"

if [[ -d /run/systemd/system ]] && command -v systemctl >/dev/null 2>&1; then
    systemctl daemon-reload
    systemctl enable opermand.service >/dev/null 2>&1 || true
fi

printf 'Installed Opermand JAR to %s\n' "$INSTALL_JAR"
printf 'Configure %s and run: systemctl start opermand.service\n' "$ENV_FILE"
