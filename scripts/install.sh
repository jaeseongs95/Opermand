#!/usr/bin/env bash
set -euo pipefail
[[ $(id -u) == 0 ]] || { echo 'Run as root.' >&2; exit 1; }
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd -P)
. "$source_dir/scripts/maintenance-owner.sh"
admin_origin=
while [[ $# -gt 0 ]]; do
  case "$1" in
    --admin-origin) admin_origin=${2:?}; shift 2 ;;
    *) echo 'Usage: sudo bash scripts/install.sh [--admin-origin https://your-admin-domain]' >&2; exit 1 ;;
  esac
done
read_os_release() {
  local os_file=${1:-/etc/os-release}
  ID=
  VERSION_ID=
  [[ -f "$os_file" && ! -L "$os_file" ]] || { echo "Missing os-release file: $os_file" >&2; return 1; }
  local key raw
  while IFS='=' read -r key raw || [[ -n "$key" ]]; do
    [[ -n "$key" && "$key" != \#* ]] || continue
    raw=${raw%$'\r'}
    if [[ "$raw" == \"*\" && "$raw" == *\" ]]; then
      raw=${raw#\"}; raw=${raw%\"}
    elif [[ "$raw" == \'*\' && "$raw" == *\' ]]; then
      raw=${raw#\'}; raw=${raw%\'}
    fi
    case "$key" in
      ID) ID=$raw ;;
      VERSION_ID) VERSION_ID=$raw ;;
    esac
  done < "$os_file"
  [[ "$ID" =~ ^[a-z0-9._-]+$ && "$VERSION_ID" =~ ^[A-Za-z0-9._-]+$ ]] || {
    echo 'Unsupported or malformed /etc/os-release metadata' >&2; return 1
  }
}
parse_safe_env_var() {
  local env_path=$1 target_key=$2
  [[ -f "$env_path" && ! -L "$env_path" && "$target_key" =~ ^BRIDGE_[A-Z0-9_]+$ ]] || return 1
  local line key raw
  while IFS= read -r line || [[ -n "$line" ]]; do
    [[ -n "$line" && "$line" != \#* && "$line" == *=* ]] || continue
    key=${line%%=*}
    raw=${line#*=}
    [[ "$key" == "$target_key" ]] || continue
    raw=${raw%$'\r'}
    if [[ "$raw" == \"*\" && "$raw" == *\" ]]; then
      raw=${raw#\"}; raw=${raw%\"}
    elif [[ "$raw" == \'*\' && "$raw" == *\' ]]; then
      raw=${raw#\'}; raw=${raw%\'}
    fi
    [[ "$raw" != *$'\n'* && "$raw" != *$'\r'* ]] || return 1
    printf '%s' "$raw"
    return 0
  done < "$env_path"
  return 1
}
detect_distro() {
  local major=${VERSION_ID%%.*}
  case "$ID" in
    ubuntu)
      [[ "$VERSION_ID" =~ ^(22\.04|24\.04)$ ]] || { echo "Supported Ubuntu versions: 22.04, 24.04 (found $VERSION_ID)" >&2; return 1; }
      PKG_MANAGER=apt ;;
    debian)
      [[ "$major" =~ ^(12|13)$ ]] || { echo "Supported Debian versions: 12, 13 (found $VERSION_ID)" >&2; return 1; }
      PKG_MANAGER=apt ;;
    rocky|rhel|almalinux)
      [[ "$major" =~ ^(8|9)$ ]] || { echo "Supported RHEL-family major versions: 8, 9 (found $VERSION_ID)" >&2; return 1; }
      PKG_MANAGER=dnf ;;
    fedora)
      [[ "$major" =~ ^[0-9]+$ && "$major" -ge 39 ]] || { echo "Supported Fedora versions: 39+ (found $VERSION_ID)" >&2; return 1; }
      PKG_MANAGER=dnf ;;
    *)
      echo "Unsupported Linux distribution: $ID ($VERSION_ID). Supported: Ubuntu 22.04/24.04, Debian 12/13, Rocky/RHEL/Alma 8/9, Fedora 39+." >&2
      return 1 ;;
  esac
}
read_os_release /etc/os-release
detect_distro
case "$(uname -m)" in x86_64) architecture=x64;; aarch64) architecture=arm64;; *) echo 'Unsupported CPU' >&2; exit 1;; esac
base=/var/lib/ssh-mcp
app=$base/app
active=$app/approval-bridge
env_file=/etc/ssh-mcp-approval-bridge.env
unit=/etc/systemd/system/ssh-approval-bridge.service
helper=/usr/local/libexec/ssh-approval-file-helper
runtime=/opt/ssh-approval/node
origin_preflight_pending=0
preflight_admin_origin() {
  if [[ ! -e "$env_file" && ! -L "$env_file" && -z "$admin_origin" ]]; then
    echo 'Fresh installation requires --admin-origin https://your-admin-domain before any system changes.' >&2
    return 1
  fi
  if [[ -n "$admin_origin" ]]; then
    if command -v python3 >/dev/null; then
      # Reuse the lifecycle CLI shape check without executing an installation.
      python3 -B "$source_dir/scripts/portal.py" install --admin-origin "$admin_origin" --dry-run >/dev/null || {
        echo 'Invalid --admin-origin: use an HTTPS origin without credentials, path, query, or fragment.' >&2
        return 1
      }
      origin_preflight_pending=0
    else
      # Python remains an installer-provided prerequisite on a fresh host.
      origin_preflight_pending=1
    fi
  fi
}
preflight_admin_origin
. "$source_dir/scripts/install-state-guard.sh"
if ! systemctl is-active --quiet ssh-approval-bridge.service; then
  require_fresh_installation "$active" "$unit" "$env_file"
fi
for executable in curl xz python3 ssh-keygen sshd sudo flock; do
  if ! command -v "$executable" >/dev/null; then
    if [[ "$PKG_MANAGER" == apt ]]; then
      apt-get update
      DEBIAN_FRONTEND=noninteractive apt-get install -y ca-certificates curl xz-utils python3 openssh-server sudo util-linux
    else
      dnf install -y ca-certificates curl xz python3 openssh-server sudo util-linux
    fi
    break
  fi
done
if [[ "$origin_preflight_pending" == 1 ]]; then preflight_admin_origin; fi
for secret_file in "$env_file" /etc/ssh-approval-portal/docker-secrets.env; do
  probe_port=$(python3 "$source_dir/scripts/settings_contract.py" port "$secret_file" mcp)
  if ! systemctl is-active --quiet ssh-approval-bridge.service && curl -fsS "http://127.0.0.1:$probe_port/health" >/dev/null 2>&1; then
    echo 'A non-native bridge is running. Reserve maintenance and stop Compose before native installation.' >&2; exit 1
  fi
done
if command -v docker >/dev/null && [[ -n $(docker ps --filter label=com.docker.compose.project=ssh-approval-portal --filter label=com.docker.compose.service=bridge -q) ]]; then
  echo 'Compose bridge is running: stop it safely before native installation.' >&2; exit 1
fi
install -d -m 0755 "$app" /opt/ssh-approval
exec 9>"$base/.portal-install.lock"
flock -n 9 || { echo 'An installation is already in progress' >&2; exit 1; }
maintenance_reserved=0
source "$source_dir/scripts/ensure-node-runtime.sh"
maintenance_node=$runtime/bin/node
release_maintenance() {
  if [[ "$maintenance_reserved" == 1 ]]; then
    "$maintenance_node" "$source_dir/scripts/maintenance.mjs" release < "$maintenance_owner_file" || return 1
    maintenance_forget_owner
    maintenance_reserved=0
  fi
}
if systemctl is-active --quiet ssh-approval-bridge.service; then
  [[ -x "$maintenance_node" ]] || { echo 'Stop the legacy service in the administrator terminal before updating' >&2; exit 1; }
  maintenance_new_owner
  if ! "$maintenance_node" "$source_dir/scripts/maintenance.mjs" reserve < "$maintenance_owner_file"; then
    maintenance_recover_retained "$maintenance_node" "$source_dir/scripts/maintenance.mjs" &&
      "$maintenance_node" "$source_dir/scripts/maintenance.mjs" reserve < "$maintenance_owner_file" || exit 1
  fi
  maintenance_reserved=1
  # A lost/failed capture is not followed by an automatic release or rollback.
  "$maintenance_node" "$source_dir/scripts/maintenance.mjs" capture < "$maintenance_owner_file" || {
    echo "Preservation capture unconfirmed; maintenance retained. Recover as root: sudo bash -c '\"$maintenance_node\" \"$source_dir/scripts/maintenance.mjs\" release < \"$maintenance_owner_file\"'" >&2
    exit 1
  }
else
  # Recheck under the installation lock in case the existing service stopped meanwhile.
  require_fresh_installation "$active" "$unit" "$env_file"
fi
trap 'release_maintenance || echo "Maintenance release not confirmed; retain recovery file." >&2' EXIT
node "$source_dir/scripts/verify.mjs" "$source_dir"
stamp=$(date -u +%Y%m%dT%H%M%SZ)-$$
backup=$app/backups/$stamp
release=$app/releases/$(node "$source_dir/scripts/release-id.mjs" "$source_dir")
install -d -m 0700 "$app/backups" "$backup"
for path in "$env_file" "$unit" "$helper"; do
  if [[ -e "$path" ]]; then [[ -f "$path" && ! -L "$path" ]] || { echo 'Expected a regular managed file' >&2; exit 1; }; cp -a -- "$path" "$backup/$(basename "$path")"; fi
done
old_active=
if [[ -L "$active" ]]; then old_active=$(readlink -f -- "$active");
elif [[ -d "$active" ]]; then old_active=$app/approval-bridge.legacy.$stamp;
elif [[ -e "$active" ]]; then echo 'Unexpected active path' >&2; exit 1; fi
printf '%s\n' "$old_active" > "$backup/previous-active"
systemctl is-enabled --quiet ssh-approval-bridge.service && touch "$backup/was-enabled" || true
systemctl is-active --quiet ssh-approval-bridge.service && touch "$backup/was-running" || true
activated=0
wait_healthy() {
  local mcp_port
  mcp_port=$(python3 "$source_dir/scripts/settings_contract.py" port "$env_file" mcp) || return 1
  for attempt in {1..20}; do
    if curl -fsS "http://127.0.0.1:$mcp_port/health" >/dev/null 2>&1 && systemctl is-active --quiet ssh-approval-bridge.service; then return 0; fi
    sleep 1
  done
  return 1
}
restore() {
  rc=$?
  [[ "$rc" == 0 ]] && return
  set +e
  failed=0
  if [[ "$activated" == 1 ]]; then
    rm -f -- "$active"
    if [[ -n "$old_active" ]]; then ln -s -- "$old_active" "$active" || failed=1; fi
  fi
  for path in "$env_file" "$unit" "$helper"; do
    saved=$backup/$(basename "$path")
    if [[ -f "$saved" ]]; then cp -a -- "$saved" "$path" || failed=1; else rm -f -- "$path" || failed=1; fi
  done
  systemctl daemon-reload || failed=1
  if [[ -f "$backup/was-running" ]]; then
    if [[ -n "$old_active" && -f "$old_active/scripts/maintenance.mjs" ]] && grep -Fq 'durable-v1' "$old_active/scripts/maintenance.mjs"; then
      systemctl restart ssh-approval-bridge.service && wait_healthy || failed=1
    else
      systemctl stop ssh-approval-bridge.service || true
      echo 'Previous release cannot enforce durable maintenance; service stopped for manual recovery.' >&2
      failed=1
    fi
  else systemctl stop ssh-approval-bridge.service || true; fi
  if [[ -f "$backup/was-enabled" ]]; then systemctl enable ssh-approval-bridge.service || failed=1; else systemctl disable ssh-approval-bridge.service || true; fi
  if [[ "$failed" == 0 && "$maintenance_reserved" == 1 ]]; then
    "$maintenance_node" "$source_dir/scripts/maintenance.mjs" compare < "$maintenance_owner_file" || failed=1
  fi
  if [[ "$failed" == 0 ]]; then release_maintenance || failed=1; fi
  echo "Installation failed. Restore attempted; failures=$failed; backup=$backup" >&2
  exit "$rc"
}
trap restore EXIT
if ! id mcpbridge >/dev/null 2>&1; then useradd --system --home-dir "$base" --shell /usr/sbin/nologin mcpbridge; fi
if ! id mcpops >/dev/null 2>&1; then useradd --create-home --shell /bin/bash --password '*' mcpops; fi
install -d -o mcpbridge -g mcpbridge -m 0700 "$base/.config/ssh-mcp" "$base/.ssh" "$base/.local/share/ssh-mcp" "$base/transfers"
install -d -o root -g root -m 0755 /var/lib/ssh-approval-transfer /usr/local/libexec
install -d -o root -g root -m 1777 /tmp /tmp/.X11-unix
install -d -o mcpops -g mcpops -m 0700 /var/lib/ssh-approval-transfer/incoming
config=$base/.config/ssh-mcp/config.toml
if [[ ! -e "$config" ]]; then
  if [[ ! -e "$base/.ssh/id_ed25519" ]]; then sudo -u mcpbridge ssh-keygen -q -t ed25519 -N '' -f "$base/.ssh/id_ed25519"; fi
  ssh-keygen -A
  pin=$(ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub | awk '{print $2}')
  cp -- "$source_dir/config/config.example.toml" "$config"
  sed -i "s|HOST_KEY_FINGERPRINT|$pin|g" "$config"
  chown mcpbridge:mcpbridge "$config"; chmod 0600 "$config"
  home_ops=$(getent passwd mcpops | cut -d: -f6)
  install -d -o mcpops -g mcpops -m 0700 "$home_ops/.ssh"
  public_key=$(cat "$base/.ssh/id_ed25519.pub")
  auth_keys=$home_ops/.ssh/authorized_keys
  if [[ -e "$auth_keys" && (! -f "$auth_keys" || -L "$auth_keys") ]]; then echo 'Unsafe authorized_keys' >&2; exit 1; fi
  touch "$auth_keys"; chown mcpops:mcpops "$auth_keys"; chmod 0600 "$auth_keys"
  grep -Fqx -- "$public_key" "$auth_keys" || printf '%s\n' "$public_key" >> "$auth_keys"
fi
node "$source_dir/scripts/generate-secrets.mjs" "$env_file" "$admin_origin"
prepare_private_gui() {
  local tree=$1 native missing
  python3 "$tree/scripts/prepare-freerdp-input.py"
  # The pinned optional GUI client targets Ubuntu 24.04 x64; other bridge hosts remain supported.
  native=$tree/native/freerdp-input/runtime/bin/xfreerdp3
  if [[ "$architecture" == x64 && "$VERSION_ID" == 24.04 && -f "$native" ]]; then
    missing=$(ldd "$native" 2>&1 || true)
    if [[ "$missing" == *'not found'* ]]; then
      if ! (apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
          libx11-6 libxext6 libxinerama1 libxcursor1 libxi6 libxrender1 libxrandr2 libxfixes3 \
          libxkbfile1 libssl3t64 libicu74 libstdc++6); then
        echo 'Optional native GUI dependencies unavailable; bridge installation continues.' >&2
      fi
    fi
  fi
}
if [[ ! -d "$release" ]]; then
  stage=$(mktemp -d "$app/.portal-release.XXXXXXXX")
  cp -a -- "$source_dir"/. "$stage"/
  (cd "$stage"; npm ci --omit=dev --ignore-scripts)
  chown -R root:mcpbridge "$stage"
  find "$stage" -type d -exec chmod 0750 {} +
  find "$stage" -type f -exec chmod 0640 {} +
  prepare_private_gui "$stage"
  node --check "$stage/bridge.mjs"
  node "$stage/scripts/check-package-imports.mjs"
  install -d -m 0755 "$app/releases"
  mv -- "$stage" "$release"
else
  prepare_private_gui "$release"
fi
if [[ -d "$active" && ! -L "$active" ]]; then mv -- "$active" "$old_active"; fi
next=$app/.approval-bridge-next.$stamp
ln -s -- "$release" "$next"
mv -Tf -- "$next" "$active"
activated=1
install -o root -g root -m 0755 "$source_dir/helper/file-helper.py" "$helper"
if [[ -e "$unit" ]]; then
  grep -Fqx 'ExecStart=/usr/bin/node /var/lib/ssh-mcp/app/approval-bridge/bridge.mjs' "$unit" || grep -Fqx "ExecStart=$runtime/bin/node /var/lib/ssh-mcp/app/approval-bridge/bridge.mjs" "$unit" || { echo 'Custom ExecStart: update the unit explicitly' >&2; exit 1; }
  sed -i "s|^ExecStart=/usr/bin/node |ExecStart=$runtime/bin/node |" "$unit"
else install -o root -g root -m 0644 "$source_dir/config/ssh-approval-bridge.service" "$unit"; fi
systemd-analyze verify "$unit"
systemctl daemon-reload
systemctl enable --now ssh.service 2>/dev/null || systemctl enable --now sshd.service
systemctl enable ssh-approval-bridge.service
systemctl restart ssh-approval-bridge.service
wait_healthy
trap - EXIT
if [[ "$maintenance_reserved" == 1 ]]; then
  "$maintenance_node" "$source_dir/scripts/maintenance.mjs" compare < "$maintenance_owner_file" || {
    echo "Post-restart preservation unconfirmed; maintenance retained. Recover as root: sudo bash -c '\"$maintenance_node\" \"$source_dir/scripts/maintenance.mjs\" release < \"$maintenance_owner_file\"'" >&2
    exit 1
  }
else
  echo 'Post-restart preservation was not verified: no running durable predecessor was captured.' >&2
fi
release_maintenance || {
  echo "Installation succeeded but maintenance release is unconfirmed; manual recovery required: sudo bash -c '\"$maintenance_node\" \"$source_dir/scripts/maintenance.mjs\" release < \"$maintenance_owner_file\"'" >&2
  exit 1
}
echo "Installed release: $release"
echo "Rollback backup: $backup"
echo 'UI approval remains governed by BRIDGE_UI_ENABLED. Run the harmless host probe before enabling it.'
