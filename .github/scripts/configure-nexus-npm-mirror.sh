#!/usr/bin/env bash
set -euo pipefail

if [ -z "${NEXUS_MIRROR_URL:-}" ] || [ -z "${NEXUS_NPM_TOKEN:-}" ]; then
  echo "Nexus npm mirror secrets not configured; using default npm registry."
  exit 0
fi

LC_ALL=C
export LC_ALL

case "$NEXUS_MIRROR_URL" in
  https://*) ;;
  *)
    echo "Error: NEXUS_MIRROR_URL must use https://" >&2
    exit 1
    ;;
esac

if printf '%s' "$NEXUS_MIRROR_URL" | grep -q '[^!-~]'; then
  echo "Error: NEXUS_MIRROR_URL must contain printable ASCII characters without whitespace or control characters" >&2
  exit 1
fi

if [[ "$NEXUS_MIRROR_URL" == *'?'* || "$NEXUS_MIRROR_URL" == *'#'* || "$NEXUS_MIRROR_URL" == *'\'* ]]; then
  echo "Error: NEXUS_MIRROR_URL must not contain query, fragment, or backslash characters" >&2
  exit 1
fi

mirror_base="${NEXUS_MIRROR_URL%/}"
mirror_rest="${mirror_base#https://}"
if [[ "$mirror_rest" == */* ]]; then
  mirror_authority="${mirror_rest%%/*}"
  mirror_path="/${mirror_rest#*/}"
else
  mirror_authority="$mirror_rest"
  mirror_path=""
fi

if [[ "$mirror_authority" == *@* ]]; then
  echo "Error: NEXUS_MIRROR_URL must not contain userinfo" >&2
  exit 1
fi

if [[ -n "$mirror_path" ]]; then
  if [[ "$mirror_path" == *//* ]] || [[ "$mirror_path" =~ (^|/)\.\.(/|$) ]]; then
    echo "Error: NEXUS_MIRROR_URL path must not contain empty or parent traversal segments" >&2
    exit 1
  fi
fi

mirror_port=""
if [[ "$mirror_authority" == \[* ]]; then
  if ! [[ "$mirror_authority" =~ ^\[([0-9A-Fa-f:.]+)\](:([1-9][0-9]*))?$ ]]; then
    echo "Error: NEXUS_MIRROR_URL contains an invalid bracketed IPv6 authority" >&2
    exit 1
  fi
  mirror_host="${BASH_REMATCH[1]}"
  mirror_port="${BASH_REMATCH[3]:-}"
  if [[ "$mirror_host" != *:* ]]; then
    echo "Error: NEXUS_MIRROR_URL bracketed host must be a valid IPv6 literal" >&2
    exit 1
  fi
else
  if ! [[ "$mirror_authority" =~ ^([A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*)(:([1-9][0-9]*))?$ ]]; then
    echo "Error: NEXUS_MIRROR_URL contains an invalid host or port" >&2
    exit 1
  fi
  mirror_host="${BASH_REMATCH[1]}"
  mirror_port="${BASH_REMATCH[4]:-}"
fi

if [ -z "$mirror_host" ]; then
  echo "Error: NEXUS_MIRROR_URL must include a non-empty host" >&2
  exit 1
fi

if [[ -n "$mirror_port" ]]; then
  if [ "$mirror_port" -lt 1 ] || [ "$mirror_port" -gt 65535 ]; then
    echo "Error: NEXUS_MIRROR_URL port must be between 1 and 65535" >&2
    exit 1
  fi
fi

if printf '%s' "$NEXUS_NPM_TOKEN" | grep -q '[^!-~]'; then
  echo "Error: NEXUS_NPM_TOKEN must contain printable ASCII characters without whitespace or control characters" >&2
  exit 1
fi

registry_url="${mirror_base}/repository/npm-group/"
auth_scope="//${mirror_authority}${mirror_path}/repository/npm-group/"
npmrc_path="${NPM_CONFIG_USERCONFIG:-$HOME/.npmrc}"
mkdir -p "$(dirname "$npmrc_path")"
umask 077
{
  printf 'registry=%s\n' "$registry_url"
  printf '%s:_authToken=%s\n' "$auth_scope" "$NEXUS_NPM_TOKEN"
  printf 'always-auth=true\n'
} > "$npmrc_path"
chmod 600 "$npmrc_path"
echo "Configured npm Nexus mirror at $npmrc_path"
