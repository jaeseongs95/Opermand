# Linux 서버 설치 및 운영 안내

[English](install-workflow.md) | **한국어** · [README](../README.ko.md)

Opermand 4.x는 Java 25 기반 실행 JAR, Debian/Ubuntu(`.deb`), RPM(`.rpm`) 패키지 및 systemd 서비스를 통해 설치할 수 있습니다.

## 1. 사전 요구 사항

- Java 런타임 환경 (Java 25 이상 필수)
- `systemd` 기반 Linux 배포판 (Ubuntu 22.04/24.04, Debian 12, RHEL 9 등)
- 원격 대상 호스트 키 사전 등록 파일 (`known_hosts`): 기본 호스트 키 정책(`BRIDGE_HOST_KEY_MODE=strict`)을 사용하므로 대상 호스트의 공개 키를 `/var/lib/opermand/known_hosts`에 미리 등록하거나 명시적으로 신뢰 설정을 구성해야 합니다.

## 2. 패키지 또는 스크립트 설치

### A. `.deb` 패키지 빌드 및 설치 (Debian / Ubuntu)

```bash
./packaging/debian/build-deb.sh
sudo dpkg -i build/packages/opermand_*.deb
```

### B. `.rpm` 패키지 빌드 및 설치 (RHEL / Rocky / Fedora)

```bash
./packaging/rpm/build-rpm.sh
sudo dnf install build/packages/opermand-*.rpm
```

### C. 일반 Linux 배포판용 통합 설치 스크립트

```bash
sudo SHA256_EXPECTED="<64자리-sha256>" bash packaging/linux/install-server.sh java/opermand-server/build/libs/opermand-server.jar
```

`SETENV` 권한이 없는 제한된 `sudoers` 환경에서는 인라인 환경 변수 지정이 거부될 수 있으므로 `env` 명령을 통해 전달합니다.

```bash
sudo env SHA256_EXPECTED="<64자리-sha256>" bash packaging/linux/install-server.sh java/opermand-server/build/libs/opermand-server.jar
```

사전 검증만 실행하려면 `DRY_RUN=true`를 지정합니다.

```bash
DRY_RUN=true bash packaging/linux/install-server.sh java/opermand-server/build/libs/opermand-server.jar
```

설치 스크립트는 다음 보안 구성을 적용합니다.
- 비권한 시스템 계정(`opermand:opermand`, `/usr/sbin/nologin`) 생성
- 데이터 디렉터리(`/var/lib/opermand`)를 소유자 전용(`0700`, `opermand:opermand`)으로, 설정 디렉터리(`/etc/opermand`)를 `0750`(`root:opermand`) 권한으로 생성
- 환경 변수 파일(`/etc/opermand/opermand.env`)을 소유자 전용(`0600`)으로 생성
- [systemd 서비스 정의](../packaging/debian/opermand.service)를 `/etc/systemd/system/opermand.service`에 설치 (`NoNewPrivileges=yes`, `ProtectSystem=strict`, `PrivateTmp=yes` 적용)

## 3. 필수 환경 변수 설정 (`/etc/opermand/opermand.env`)

서비스를 시작하기 전에 `/etc/opermand/opermand.env`에 최소 16자 이상의 고유 토큰과 대상 설정을 입력합니다.

- `BRIDGE_MCP_TOKEN`: MCP 클라이언트 기본 Bearer 토큰
- `BRIDGE_MCP_AGENT_TOKENS`: 에이전트별 독립 MCP 토큰 목록 (`agentId=token,...` 형식)
- `BRIDGE_ADMIN_TOKEN`: 관리자 전체 권한 Bearer 토큰 또는 토큰 로그인 키
- `BRIDGE_OPERATOR_TOKEN` *(선택)*: 승인/거부/재조정/데스크톱 제어 전용 운영자 토큰
- `BRIDGE_VIEWER_TOKEN` *(선택)*: 조회 전용 뷰어 토큰 (`/api/environment`, `/api/maintenance/**` 및 상태 변경 요청 차단)
- `BRIDGE_STEP_UP_WINDOW_SECONDS`: 브라우저 세션에서 고위험 승인 시 재인증 요구 창(기본 `900`초)
- `BRIDGE_HOST_KEY_MODE`: 호스트 키 검증 모드 (기본 `strict`, 선택 `tofu`)
- `BRIDGE_CONFIG_PATH`: SSH 프로필 TOML 파일 경로
- `BRIDGE_TARGETS`: 대상 호스트 JSON 배열 (Linux 대상은 선택적으로 `"allowedRoot"` 경로 제한 지정 가능)

## 4. 서비스 시작 및 상태 확인

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now opermand.service
sudo systemctl status opermand.service
```

로컬 헬스 확인:

```bash
curl -fsS http://127.0.0.1:39124/health
```

정상 응답 예시:

```json
{"status":"UP"}
```
