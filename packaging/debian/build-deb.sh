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

STAGE_DIR=$(mktemp -d)
trap 'rm -rf "$STAGE_DIR"' EXIT INT TERM

install -d -m 0755 "$STAGE_DIR/DEBIAN"
install -d -m 0755 "$STAGE_DIR/usr/lib/opermand"
install -d -m 0755 "$STAGE_DIR/lib/systemd/system"

# Replace only the first '-' with '~' so pre-releases sort below the final release.
# Within the pre-release segment, map '.' -> '+' (ASCII 43) and '-' -> '.' (ASCII 46)
# so Debian never interprets an internal '-' as a Debian revision separator and preserves
# SemVer ordering (e.g. a-b > a, alpha-beta.1 > alpha.1, alpha-1 > alpha.1).
case "$VERSION" in
    *-*)
        DEB_CORE="${VERSION%%-*}"
        DEB_PRE="${VERSION#*-}"
        DEB_PRE_SAFE="$(printf '%s' "$DEB_PRE" | tr '.-' '+.')"
        DEB_VERSION="${DEB_CORE}~${DEB_PRE_SAFE}"
        ;;
    *)
        DEB_VERSION="$VERSION"
        ;;
esac

sed "s/^Version:.*/Version: $DEB_VERSION/" "$SCRIPT_DIR/control" > "$STAGE_DIR/DEBIAN/control"
chmod 0644 "$STAGE_DIR/DEBIAN/control"

for script in postinst prerm postrm; do
    install -m 0755 "$SCRIPT_DIR/$script" "$STAGE_DIR/DEBIAN/$script"
done

install -m 0640 "$BUILT_JAR" "$STAGE_DIR/usr/lib/opermand/opermand.jar"
install -m 0644 "$SCRIPT_DIR/opermand.service" "$STAGE_DIR/lib/systemd/system/opermand.service"

chmod 0755 "$STAGE_DIR"
find "$STAGE_DIR/usr" "$STAGE_DIR/lib" -type d -exec chmod 0755 {} +

mkdir -p "$OUT_DIR"
DEB_FILE="$OUT_DIR/opermand_${DEB_VERSION}_all.deb"
dpkg-deb --build --root-owner-group "$STAGE_DIR" "$DEB_FILE"
printf 'Built Debian package: %s\n' "$DEB_FILE"
