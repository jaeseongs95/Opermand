#!/bin/sh
set -eu

SCRIPT_DIR=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH='' cd -- "$SCRIPT_DIR/../.." && pwd)
GRADLE_PROPS="$REPO_ROOT/java/gradle.properties"

VERSION="4.5.4"
if [ -f "$GRADLE_PROPS" ]; then
    PARSED_VERSION=$(sed -n 's/^version=//p' "$GRADLE_PROPS" | head -n 1 | tr -d '\r')
    if [ -n "$PARSED_VERSION" ]; then
        VERSION="$PARSED_VERSION"
    fi
fi
if ! sh "$REPO_ROOT/packaging/release/validate-semver.sh" "$VERSION"; then
    echo "Error: invalid SemVer version '$VERSION' in $GRADLE_PROPS" >&2
    exit 1
fi

# Use RPM native '~' for pre-releases so they sort strictly below the final release.
# Map '.' -> '^' and '-' -> '.' within the pre-release segment so internal hyphens never collide
# with dots (4.5.4-alpha-1 -> 4.5.4~alpha.1 vs 4.5.4-alpha.1 -> 4.5.4~alpha^1) and RPM vercmp
# preserves SemVer precedence (a-b > a, alpha-beta.1 > alpha.1, alpha-1 > alpha.1).
RPM_RELEASE="1"
case "$VERSION" in
    *-*)
        RPM_CORE="${VERSION%%-*}"
        RPM_PRE="${VERSION#*-}"
        RPM_PRE_SAFE="$(printf '%s' "$RPM_PRE" | tr '.-' '^.')"
        RPM_VERSION="${RPM_CORE}~${RPM_PRE_SAFE}"
        ;;
    *)
        RPM_VERSION="$VERSION"
        ;;
esac

OUT_DIR="${1:-$REPO_ROOT/build/packages}"
JAR_PATH="${JAR_PATH:-}"

find_jar() {
    libs_dir="$REPO_ROOT/java/opermand-server/build/libs"
    if [ -n "$JAR_PATH" ] && [ -f "$JAR_PATH" ]; then
        printf '%s\n' "$JAR_PATH"
        return 0
    fi
    if [ -f "$libs_dir/opermand-server.jar" ]; then
        printf '%s\n' "$libs_dir/opermand-server.jar"
        return 0
    fi
    for candidate in "$libs_dir"/opermand-server-*-exec.jar; do
        if [ -f "$candidate" ]; then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

if ! BUILT_JAR=$(find_jar); then
    if [ -x "$REPO_ROOT/java/gradlew" ]; then
        (cd "$REPO_ROOT/java" && ./gradlew --no-daemon --console=plain :opermand-server:bootJar)
        BUILT_JAR=$(find_jar)
    else
        echo "Error: executable JAR not found and java/gradlew is unavailable." >&2
        exit 1
    fi
fi

SERVICE_UNIT="$REPO_ROOT/packaging/debian/opermand.service"
if [ ! -f "$SERVICE_UNIT" ]; then
    echo "Error: systemd unit not found at $SERVICE_UNIT" >&2
    exit 1
fi

RPM_TOPDIR=$(mktemp -d)
trap 'rm -rf "$RPM_TOPDIR"' EXIT INT TERM

for dir in BUILD RPMS SOURCES SPECS SRPMS; do
    install -d -m 0755 "$RPM_TOPDIR/$dir"
done

install -m 0644 "$BUILT_JAR" "$RPM_TOPDIR/SOURCES/opermand.jar"
install -m 0644 "$SERVICE_UNIT" "$RPM_TOPDIR/SOURCES/opermand.service"
install -m 0644 "$SCRIPT_DIR/opermand.spec" "$RPM_TOPDIR/SPECS/opermand.spec"

rpmbuild -bb \
    --define "_topdir $RPM_TOPDIR" \
    --define "_opermand_version $RPM_VERSION" \
    --define "_opermand_release $RPM_RELEASE" \
    "$RPM_TOPDIR/SPECS/opermand.spec"

mkdir -p "$OUT_DIR"
BUILT_COUNT=0
for rpm_file in "$RPM_TOPDIR/RPMS/noarch/"*.rpm; do
    if [ -f "$rpm_file" ]; then
        install -m 0644 "$rpm_file" "$OUT_DIR/"
        printf 'Built RPM package: %s/%s\n' "$OUT_DIR" "$(basename "$rpm_file")"
        BUILT_COUNT=$((BUILT_COUNT + 1))
    fi
done

if [ "$BUILT_COUNT" -eq 0 ]; then
    echo "Error: rpmbuild produced no noarch RPM output." >&2
    exit 1
fi
