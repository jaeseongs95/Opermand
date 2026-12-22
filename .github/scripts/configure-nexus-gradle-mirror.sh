#!/usr/bin/env bash
set -euo pipefail

if [ -z "${NEXUS_MIRROR_URL:-}" ] || [ -z "${NEXUS_MIRROR_USER:-}" ] || [ -z "${NEXUS_MIRROR_PASSWORD:-}" ]; then
  echo "Nexus Gradle mirror secrets not configured; using upstream repositories."
  exit 0
fi

case "$NEXUS_MIRROR_URL" in
  https://*) ;;
  *)
    echo "Error: NEXUS_MIRROR_URL must use https://" >&2
    exit 1
    ;;
esac
if [[ "$NEXUS_MIRROR_URL" == *[[:space:][:cntrl:]]* ]]; then
  echo "Error: NEXUS_MIRROR_URL must not contain whitespace or control characters" >&2
  exit 1
fi
mirror_authority="${NEXUS_MIRROR_URL#https://}"
mirror_authority="${mirror_authority%%/*}"
mirror_authority="${mirror_authority%%\?*}"
mirror_authority="${mirror_authority%%#*}"
if [[ "$mirror_authority" == *@* ]]; then
  echo "Error: NEXUS_MIRROR_URL must not contain userinfo" >&2
  exit 1
fi
mirror_host="$mirror_authority"
if [[ "$mirror_host" == \[*\]* ]]; then
  mirror_host="${mirror_host#\[}"
  mirror_host="${mirror_host%%\]*}"
else
  mirror_host="${mirror_host%%:*}"
fi
if [ -z "$mirror_host" ]; then
  echo "Error: NEXUS_MIRROR_URL must include a non-empty host" >&2
  exit 1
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
    require(baseUrl.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) {
        "NEXUS_MIRROR_URL must not contain whitespace or control characters"
    }
    val mirrorUri = java.net.URI(baseUrl)
    require(!mirrorUri.host.isNullOrBlank() && mirrorUri.rawUserInfo == null) {
        "NEXUS_MIRROR_URL must include a non-empty host without userinfo"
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
