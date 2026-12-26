# 기여 정책

[English](CONTRIBUTING.md) | **한국어**

## 외부 코드 기여 미수령

Opermand는 **AGPL-3.0-or-later**([LICENSE](LICENSE) 및 [ADDITIONAL-TERMS.ko.md](ADDITIONAL-TERMS.ko.md))로 공개 배포하며, 저작권자(**Jaeseong Song**)가 별도의 상용 라이선스도 제공합니다.

듀얼 라이선스를 위한 단독 저작권을 유지하기 위해 **이 저장소는 외부 pull request와 제3자 코드 기여를 받지 않으며**, 별도의 기여자 라이선스 계약(CLA)도 두지 않습니다. 사전 협의 없이 제출된 외부 pull request는 병합하지 않고 닫습니다.

## 환영하는 참여

- **버그 제보 및 기능 피드백**: [GitHub Issues](https://github.com/jaeseongs95/Opermand/issues)에 재현 절차, 실행 환경, 기대 동작과 실제 동작을 적어 제보해 주세요.
- **보안 취약점 신고**: 공개 이슈에 보안 결함을 올리지 마세요. [SECURITY.ko.md](SECURITY.ko.md)의 비공개 제보 절차를 따라 주세요.
- **AGPL-3.0-or-later 기반 포크**: [LICENSE](LICENSE)와 [ADDITIONAL-TERMS.ko.md](ADDITIONAL-TERMS.ko.md)(제7조 출처·수정·명칭 표시 및 제13조 대응 소스 제공 의무 포함)를 준수하는 범위에서 자유롭게 포크하고 수정해 사용할 수 있습니다.

## 유지관리자 검증 명령

유지관리자 변경 사항은 병합 전에 다음 명령으로 검증합니다.

```bash
cd java
./gradlew --no-daemon check checkDependencyLicenses :opermand-ssh:compileRealOpenSshJava
```

기본 `check`는 `@Tag("scale")` 및 `@Tag("stress")` 테스트를 제외하며, JaCoCo 바이트코드 계측은 커버리지/Sonar 태스크가 요청되었거나 `-Pportal.test.coverage=true`가 지정된 경우에만 활성화됩니다. 대용량·스트레스 스위트는 필요할 때 별도로 실행합니다.

```bash
cd java
./gradlew --no-daemon scaleTest stressTest
```

### 자원 예산 및 호스트 응답성 프리셋

저장소는 `build.gradle.kts`에 힙 크기·CPU 수·포크 수를 하드코딩하지 않습니다. 실행 명령이나 프로젝트 전용 `GRADLE_USER_HOME/gradle.properties`에서 다음 속성을 지정합니다.

- `-Pportal.test.cpus=<n>`: 테스트 JVM당 `-XX:ActiveProcessorCount=<n>`(및 JS `--test-concurrency=<n>`)을 지정합니다.
- `-Pportal.test.heap=<size>`: 테스트 JVM당 `maxHeapSize`(예: `512m`, `1g`)를 지정합니다.
- `-Pportal.test.forks=<n>`: Gradle 테스트 태스크당 `maxParallelForks`를 지정합니다.
- `-Pportal.test.require=posix,links,acl`: 지정한 파일 시스템 기능이 없을 때 제외하지 않고 실패시킵니다.
- `-Pportal.test.coverage=true`: `sonar` 호출 없이도 JaCoCo 실행 데이터 수집을 켭니다.

전체 동시 실행 예산은 $W \times F \times P \le \max(1, C - \text{headroom})$을 지킵니다($W$=`--max-workers`, $F$=`-Pportal.test.forks`, $P$=`-Pportal.test.cpus` 또는 순수 단위 모듈 `opermand-domain`/`opermand-app`의 JUnit 고정 상한 `2`, $C$=호스트 논리 코어 수). 로컬 PC에서 화면 버벅임 없이 검증하려면 Gradle 우선순위를 낮추고 여유 코어(`headroom = max(2, C/4)`)를 확보합니다.

```bash
cd java
./gradlew --no-daemon -Dorg.gradle.priority=low --parallel --max-workers=2 check -Pportal.test.forks=2 -Pportal.test.cpus=1 -Pportal.test.heap=512m
```

로컬 Playwright 브라우저 캐시를 사용하는 선택형 헤드리스 Chromium 관리자 UI 통합 테스트:

```bash
cd java
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

선택형 PostgreSQL 18 통합 검증(제품 JAR과 `./gradlew check`는 계속 H2 전용): [로컬 PostgreSQL 시험 DB](docs/local-test-db.ko.md)를 참고하세요.

`java/` SonarQube 프로젝트 루트 외부에 있는 비-Java 패키징·네이티브 도구(`packaging/release/*.mjs`, `packaging/windows/*.ps1`, `native/freerdp-input/*.py`)는 로컬 및 CI(`Packaging & Install Smoke`, `Release` 워크플로)의 전용 구문·단위·스모크 검사로 검증합니다.

```bash
node --check packaging/release/assemble-release-notes.mjs
node --test packaging/release/*.test.mjs
python3 native/freerdp-input/test_bundle.py -v
```

## 의존성 검증 메타데이터

`java/gradle/verification-metadata.xml`은 PGP 서명(`<verify-signatures>true</verify-signatures>`)을 검증하고, 빌드가 내려받는 모든 산출물(빌드 플러그인 클래스패스와 각 모듈의 컴파일·런타임·테스트 의존성)에 `sha256` 체크섬도 함께 고정합니다. Gradle은 온라인 빌드에서 서명 파일을 다시 확인하는데, 그 요청이 하나라도 실패하면(예: Maven Central의 HTTP 429) 고정된 체크섬으로 산출물을 검증해 검증 실패로 빌드가 멈추지 않게 합니다.

`<verify-signatures>true</verify-signatures>`가 활성화된 상태에서 온라인으로 `--write-verification-metadata sha256`만 실행하면 PGP 서명이 통과한 산출물의 `<sha256>` 항목은 기록되지 않습니다. 의존성이나 Gradle 플러그인을 추가하거나 올릴 때는 격리된 임시 `GRADLE_USER_HOME`에서 전체 CI 작업 집합으로 키와 체크섬을 갱신합니다.

1. 격리된 `GRADLE_USER_HOME`에서 전체 CI 작업 산출물을 온라인으로 해석해 PGP 서명을 검증하고 필요한 경우 신뢰 키를 내보냅니다.

   ```bash
   cd java
   TMP_GRADLE_HOME="$(mktemp -d)"
   GRADLE_USER_HOME="$TMP_GRADLE_HOME" ./gradlew --no-daemon --write-verification-metadata pgp,sha256 --export-keys \
     tasks buildEnvironment check checkDependencyLicenses jacocoRootReport \
     uiPlaywrightClasses realOpenSshClasses sonarResolver \
     :opermand-server:bootJar :opermand-client:bootJar :opermand-migrate:bootJar
   ```

2. Gradle의 `caches/modules-2/metadata-*`는 `--offline` 실행 시 이전 PGP 검증 결과를 기억해 체크섬 기록을 건너뛰므로, `$TMP_GRADLE_HOME/caches/modules-2/files-2.1`에서 검증된 비-`.asc` 파일만 `.asc` 없는 임시 로컬 Maven 미러(`$TMP_MIRROR`)로 복사한 뒤 완전히 빈 `GRADLE_USER_HOME`(`$TMP_COLD_HOME`)과 임시 `--init-script`로 `--write-verification-metadata sha256`을 실행합니다.

   ```bash
   TMP_MIRROR="$(mktemp -d)"
   TMP_COLD_HOME="$(mktemp -d)"
   TMP_INIT="$(mktemp --suffix=.gradle)"
   # 비-.asc 파일만 Maven 레이아웃(<group/as/path>/<name>/<version>/<file>)으로 미러링
   python3 -c '
   import os, shutil, sys
   src, dst = sys.argv[1], sys.argv[2]
   for r, _, fs in os.walk(src):
       for f in fs:
           if f.endswith(".asc"): continue
           p = os.path.relpath(os.path.join(r, f), src).split(os.sep)
           if len(p) >= 4:
               d = os.path.join(dst, *p[0].split("."), p[1], p[2])
               os.makedirs(d, exist_ok=True)
               shutil.copy2(os.path.join(r, f), os.path.join(d, f))
   ' "$TMP_GRADLE_HOME/caches/modules-2/files-2.1" "$TMP_MIRROR"
   cat > "$TMP_INIT" <<EOF
   def mirrorUrl = 'file://$TMP_MIRROR'
   beforeSettings { s -> s.pluginManagement.repositories.clear(); s.pluginManagement.repositories.maven { url = mirrorUrl } }
   allprojects { buildscript { repositories.clear(); repositories.maven { url = mirrorUrl } }; repositories.clear(); repositories.maven { url = mirrorUrl } }
   EOF
   GRADLE_USER_HOME="$TMP_COLD_HOME" ./gradlew --no-daemon --init-script "$TMP_INIT" --write-verification-metadata sha256 \
     tasks buildEnvironment compileJava compileTestJava testClasses uiPlaywrightClasses realOpenSshClasses \
     sonarResolver checkDependencyLicenses jacocoRootReport \
     :opermand-server:bootJar :opermand-client:bootJar :opermand-migrate:bootJar
   ```

3. 커밋 전에 메타데이터를 검증합니다.
   - `$TMP_COLD_HOME/caches`를 비운 뒤 `--write-verification-metadata` 없이 같은 명령을 `$TMP_MIRROR` 대상으로 실행해 `.asc`가 0건인 콜드 캐시에서도 검증이 통과하는지 확인하고, `$TMP_GRADLE_HOME/caches/modules-2/files-2.1`의 모든 비-`.asc` 파일(`.module` 리다이렉트 `.pom` 포함)에 `<sha256>`이 기록되었는지 확인한 다음 임시 경로(`$TMP_GRADLE_HOME`, `$TMP_MIRROR`, `$TMP_COLD_HOME`, `$TMP_INIT`)를 모두 삭제합니다.
   - `git diff java/gradle/verification-metadata.xml`로 `<verify-signatures>true</verify-signatures>`와 `<trusted-keys>`가 유지되었는지 확인하고, 새로 추가된 `<sha256>` 값마다 원본 저장소가 공개한 해시와 일치하는지 대조합니다.

## 릴리즈 발행

GitHub Release는 CI가 완료되기 전에 수동으로 생성·편집하지 않고, `Release` GitHub Actions 워크플로(`.github/workflows/release.yml`)를 통해서만 발행합니다.

1. 버전 갱신(`java/gradle.properties` 및 패키징 매니페스트)과 영문·한글 릴리즈 노트(`docs/releases/vX.Y.Z.md`, `docs/releases/vX.Y.Z.ko.md`)를 커밋하고 `main`에 병합합니다.
2. `main`에 annotated tag `vX.Y.Z`를 푸시하거나, `main` 브랜치에서 `Release` 워크플로를 `publish_release=true`로 수동 실행합니다(`publish_release=false`로 두면 발행 없이 검증·빌드 드라이런만 수행합니다).
3. CI가 테스트·의존성 라이선스·이중언어 릴리즈 노트(`packaging/release/assemble-release-notes.mjs`)를 검증하고 3종 boot JAR, `.deb`, `.rpm`, `SHA256SUMS.txt`, SLSA 빌드 출처 증명을 생성한 뒤, 모든 산출물과 영문·한글 노트를 **드래프트 릴리즈**에 먼저 올려 파일 크기와 UTF-8 본문을 검증하고 통과한 경우에만 원자적으로 공개(`draft=false`)한 뒤 최종 Read-Back 검증까지 완료합니다.

