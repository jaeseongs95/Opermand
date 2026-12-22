#!/bin/sh
set -eu

# Strict SemVer 2.0.0 validator (no +build metadata) shared by DEB/RPM builders and release CI.
# Rejects any byte outside [0-9A-Za-z.-] (including CR/LF to avoid grep line-by-line bypass),
# leading zeros on numeric identifiers, empty identifiers, and leading/trailing/consecutive/bare hyphens.

validate_semver() {
    val="$1"
    LC_ALL=C
    export LC_ALL
    case "$val" in
        '') return 1 ;;
        *[!0-9A-Za-z.-]*) return 1 ;;
    esac
    printf '%s\n' "$val" | grep -Eq -- '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(-(0|[1-9][0-9]*|[0-9]*[A-Za-z][0-9A-Za-z]*|[0-9A-Za-z]+(-[0-9A-Za-z]+)+)(\.(0|[1-9][0-9]*|[0-9]*[A-Za-z][0-9A-Za-z]*|[0-9A-Za-z]+(-[0-9A-Za-z]+)+))*)?$'
}

if [ "${0##*/}" = "validate-semver.sh" ]; then
    if [ "$#" -ne 1 ]; then
        echo "Usage: $0 <version>" >&2
        exit 1
    fi
    validate_semver "$1"
fi
