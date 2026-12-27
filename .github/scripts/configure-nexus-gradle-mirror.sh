#!/usr/bin/env bash
set -euo pipefail

if [ -z "${NEXUS_MIRROR_URL:-}" ] || [ -z "${NEXUS_MIRROR_USER:-}" ] || [ -z "${NEXUS_MIRROR_PASSWORD:-}" ]; then
  echo "Nexus Gradle mirror secrets not configured; using upstream repositories."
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

mirror_rest="${NEXUS_MIRROR_URL#https://}"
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

gradle_home="${GRADLE_USER_HOME:-$HOME/.gradle}"
mkdir -p "$gradle_home/init.d"
cat <<'EOF' > "$gradle_home/init.d/nexus-mirror.gradle.kts"
import org.gradle.api.artifacts.dsl.RepositoryHandler
import org.gradle.api.artifacts.repositories.MavenArtifactRepository

val baseUrl = (System.getenv("NEXUS_MIRROR_URL") ?: "").trimEnd('/')
val nexusUser = (System.getenv("NEXUS_MIRROR_USER") ?: "").trim()
val nexusPassword = (System.getenv("NEXUS_MIRROR_PASSWORD") ?: "").trim()

if (baseUrl.isNotEmpty() && nexusUser.isNotEmpty() && nexusPassword.isNotEmpty()) {
    require(baseUrl.startsWith("https://")) { "NEXUS_MIRROR_URL must use https://" }
    require(baseUrl.all { it.code in 0x21..0x7E }) {
        "NEXUS_MIRROR_URL must contain printable ASCII characters without whitespace or control characters"
    }
    require('?' !in baseUrl && '#' !in baseUrl && '\\' !in baseUrl) {
        "NEXUS_MIRROR_URL must not contain query, fragment, or backslash characters"
    }
    val rawAuthority = baseUrl.removePrefix("https://").substringBefore('/')
    require('@' !in rawAuthority) {
        "NEXUS_MIRROR_URL must not contain userinfo"
    }
    val portSuffix = if (rawAuthority.startsWith("[")) {
        require(rawAuthority.contains("]")) { "NEXUS_MIRROR_URL contains an invalid bracketed IPv6 authority" }
        rawAuthority.substringAfter("]")
    } else {
        rawAuthority.substringAfter(":", missingDelimiterValue = "").let { if (rawAuthority.contains(":")) ":$it" else "" }
    }
    if (portSuffix.isNotEmpty()) {
        val portDigits = portSuffix.removePrefix(":")
        require(portSuffix.startsWith(":") && Regex("^[1-9][0-9]*$").matches(portDigits)) {
            "NEXUS_MIRROR_URL contains an invalid port"
        }
        val parsedPort = portDigits.toIntOrNull()
        require(parsedPort != null && parsedPort in 1..65535) {
            "NEXUS_MIRROR_URL port must be between 1 and 65535"
        }
    }
    val mirrorUri = java.net.URI(baseUrl)
    require("https".equals(mirrorUri.scheme, ignoreCase = true)) { "NEXUS_MIRROR_URL must use https://" }
    require(!mirrorUri.host.isNullOrBlank() && mirrorUri.rawUserInfo == null) {
        "NEXUS_MIRROR_URL must include a non-empty host without userinfo"
    }
    require(mirrorUri.rawQuery == null && mirrorUri.rawFragment == null) {
        "NEXUS_MIRROR_URL must not contain query or fragment components"
    }
    require(mirrorUri.port == -1 || mirrorUri.port in 1..65535) {
        "NEXUS_MIRROR_URL port must be between 1 and 65535"
    }
    val rawPath = mirrorUri.rawPath ?: ""
    require(!rawPath.contains("//") && rawPath.split('/').none { it == ".." }) {
        "NEXUS_MIRROR_URL path must not contain empty or parent traversal segments"
    }
    val mavenMirrorUrl = "$baseUrl/repository/maven-public/"
    val gradlePluginsMirrorUrl = "$baseUrl/repository/gradle-plugins/"

    fun RepositoryHandler.rewriteToNexus() {
        all {
            if (this is MavenArtifactRepository) {
                val current = url.toString().trimEnd('/')
                val target = when (current) {
                    "https://repo.maven.apache.org/maven2",
                    "https://repo1.maven.org/maven2" -> mavenMirrorUrl
                    "https://plugins.gradle.org/m2" -> gradlePluginsMirrorUrl
                    else -> null
                }
                if (target != null) {
                    setUrl(target)
                    credentials {
                        username = nexusUser
                        password = nexusPassword
                    }
                }
            }
        }
    }

    gradle.settingsEvaluated {
        pluginManagement.repositories.rewriteToNexus()
        dependencyResolutionManagement.repositories.rewriteToNexus()
    }
    gradle.allprojects {
        buildscript.repositories.rewriteToNexus()
        repositories.rewriteToNexus()
    }
}
EOF
echo "Configured Gradle Nexus mirror init script at $gradle_home/init.d/nexus-mirror.gradle.kts"
