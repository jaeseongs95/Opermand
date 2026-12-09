# 이력 마이그레이션 불변식 (2.x → 3.0+)

[English](deployment-180.md) | **한국어** · [README](../README.ko.md)

> **역사적 아카이브 (`3.0.0`+):** 이 문서는 `2.0.0` 이력 이전 단계에서 수립되어 현행 `opermand-migrate`와 `opermand-store`로 계승된 마이그레이션·롤백 안전 불변식을 기록합니다. 현행 Java 25 설치와 업그레이드는 [설치 워크플로](install-workflow.ko.md), `packaging/linux/install-server.sh`, `packaging/windows/install-service.ps1`, Debian/RPM 패키지 또는 `docker/Dockerfile.java`를 사용하세요.

## 현행 Java 3.x / 4.x 업그레이드 및 마이그레이션 구조

- **서버·클라이언트 산출물:** Java 25 실행 가능 Spring Boot JAR(`./gradlew bootJar`)로 빌드되며 `packaging/`과 `docker/Dockerfile.java`를 통해 Debian·RPM·Windows(`prunsrv`)·컨테이너 패키지로 배포됩니다.
- **Linux 서비스·데이터 구조:** 비특권 `opermand` 사용자로 실행되는 `opermand.service`, `/etc/opermand/opermand.env` 환경 파일, `/var/lib/opermand`(`BRIDGE_DATA_DIR`) 아래 H2/PostgreSQL 마이그레이션으로 구성됩니다.
- **구형 2.x 이전 (`opermand-migrate`):** `SettingsContract`로 구형 환경 키를 검증(제거된 2.x 키는 `LegacyKeyGuard`가 기동 시 거부)하고, 구형 2.x SQLite 저장소를 읽기 전용으로 읽어(`sqlite-jdbc`를 포함하는 유일한 모듈) `opermand-store`의 내장 ANSI SQL 마이그레이션 러너(`db/expand`)가 관리하는 표준 DB 스키마로 호환 이력을 이전합니다.

## 계승된 마이그레이션 및 내구성 불변식

1. **읽기 전용 원본 검사 및 아카이브 고정:** 원본 DB는 읽기 전용으로 열고 SHA-256 검증된 보관본을 먼저 생성하며 원본 파일을 변조하거나 임의로 삭제하지 않습니다.
2. **보존 이력 용량 상한:** 과거 이력 가져오기에 명시적 행·UTF-8 바이트 상한을 적용해 보존 이력이 신규 작업 저장 예산을 고갈시키거나 무제한 메모리 파싱을 유발하지 않도록 차단합니다.
3. **전역 `operationKey` 유일성:** 원본 또는 기존 표준 행 간 키 충돌이 발견되면 임의로 키를 바꾸거나 기존 결과를 덮어쓰지 않고 fail-closed(`OPERATION_KEY_CONFLICT`)로 중단합니다.
4. **이전된 이력의 재실행 금지:** 종료 상태(`completed`, `failed`, `cancelled`, `expired`, `denied`, `unknown`)는 원래 상태를 유지하고, 비종료 과거 항목은 `unknown` 증거로만 가져오며 대기열에 넣거나 재실행하지 않습니다.
5. **기동 후 쓰기 발생 시 다운마이그레이션 차단 (`DOWNMIGRATION_FORBIDDEN_AFTER_WRITES`):** 새 릴리스가 기동해 영속 저장소에 기록을 남긴 뒤에는 구 스키마로의 자동 롤백을 거부하며, 수정된 릴리스로 전진 복구합니다.
6. **트랜잭션 및 크래시 내구성:** 실패한 이전 배치는 이전 커밋 데이터를 손상하지 않고 롤백하며 다음 Gradle 테스트로 검증합니다.

```bash
./gradlew --no-daemon :opermand-migrate:test :opermand-store:test
```
