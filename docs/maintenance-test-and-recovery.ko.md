# 유지보수 예약, 전환 및 복구

[English](maintenance-test-and-recovery.md) | **한국어** · [README](../README.ko.md)

Opermand는 관리자 API(`/api/maintenance`)를 통해 영속 유지보수 예약을 제공하여 업그레이드, 환경 설정 변경, 재시작 도중 새 원격 작업이 유입되지 않도록 안전하게 작업을 비울 수 있습니다.

## 자동화 검증

운영 중인 서버를 건드리지 않고 격리된 테스트 픽스처에서 유지보수 예약 소유권, 충돌 거부, 기동 실패 가드, 복구 로직을 검증합니다.

```bash
./gradlew --no-daemon :opermand-server:test
```

테스트에서 다음 항목이 검증됩니다.

- 유지보수 예약이 활성 상태일 때 신규 원격 명령 제출 및 파일 전송 거부
- 호환되지 않는 기능·리비전 상태에서 안전하지 않은 예약 변경 차단
- 소유자 식별자 및 관리자 토큰의 로그·오류 응답 비노출
- 기동 실패 복구(`StartupFailureGuard`)가 무관한 데이터를 손상하지 않고 기록된 ENV 백업을 복원

## 서비스 전환 절차 (Linux 및 Windows)

1. **활성 상태 확인:** 독립된 관리자 터미널에서 모든 대상의 승인 대기, 실행 중 명령, 진행 중 파일 전송이 없는지 확인한 뒤 관리자 콘솔 또는 `/api/maintenance`로 유지보수를 예약합니다.
2. **서비스 안전 중지:**
   - Linux: `sudo systemctl stop opermand.service` 실행 후 `systemctl is-active opermand.service`로 완전 중지를 확인합니다.
   - Windows: `packaging/windows/install-service.ps1`가 `opermand.jar` 교체 전에 실행 중인 서비스(`prunsrv //SS//Opermand`)를 중지하고 `Stopped` 상태를 대기합니다.
3. **체크섬 검증 설치·업그레이드:** SHA-256이 검증된 JAR로 설치 또는 업그레이드합니다(Linux `packaging/linux/install-server.sh`, Windows `packaging/windows/install-service.ps1 -ExpectedJarSha256 ...`, 또는 Debian/RPM 패키지 업그레이드).
4. **유지보수 해제 전 상태 확인:** `opermand.service`(또는 Windows 서비스)의 헬스 응답, 대상 목록, 기존 정책 보존, 비인증 `401` 거부를 확인한 뒤 유지보수를 해제합니다. 기동에 실패하거나 상태가 불명확하면 재시작을 반복하지 말고 로그를 확인해 검증된 백업으로 수동 복구하세요.

## 컨테이너 업그레이드 및 이미지 출처 경계

- Opermand 컨테이너(`docker/Dockerfile.java`)는 읽기 전용 루트 파일시스템, non-root 사용자, 권한 제거(`cap-drop`), `no-new-privileges`로 실행하며 서비스 컨테이너에 Docker 소켓을 마운트하지 않습니다.
- 전환 전 현재 실행 이미지와 후보 이미지 모두의 빌드 출처와 SHA-256 다이제스트를 검증하세요. 호스트에 신뢰 이미지 다이제스트(`/etc/opermand/trusted-images/<64-hex>.sha256`)를 고정하는 경우 상위 디렉터리는 `root` 소유(`trusted-images`는 `0700`, 다이제스트 파일은 `0600`)로 유지합니다.
- 호스트 환경 파일과 상위 디렉터리는 `root` 소유이며 타 사용자 쓰기 금지 권한을 유지합니다. 사전 검사 시점과 교체 직전 사이 환경 파일 해시가 예기치 않게 달라지면 예약을 유지하고 교체를 중단하세요.
- 새 릴리스가 기동되어 영속 저장소에 쓰기를 수행한 이후에는 구 스키마로 자동 롤백하지 말고 검증된 릴리스로 전진 복구하세요.

## 복구 원칙

- 관리자 토큰, 베어러 시크릿, 예약 토큰을 채팅·셸 명령 인자·로그에 절대 남기지 마세요.
- 유지보수 예약·해제 또는 재시작 중 HTTP 응답이 유실되면 상태 변경 POST를 맹목적으로 자동 재시도하지 말고 독립 관리 경로에서 현재 예약 및 서비스 상태를 먼저 조회하세요.
- 서비스 재시작은 원격 결과가 `unknown`이 된 진행 중 작업을 자동으로 재실행하지 않습니다.
