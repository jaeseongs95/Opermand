# 로컬 PostgreSQL 시험 DB

[English](local-test-db.md) | **한국어** · [README](../README.ko.md)

이 문서는 저장소의 Docker Compose 시험 DB(`dev/test-db/compose.yaml`)를 사용해 선택형 PostgreSQL 18 통합 검증(`:opermand-store:externalDbmsTest`)을 실행하고, IntelliJ IDEA Database 도구로 연결하는 방법을 안내합니다.

제품 JAR과 기본 단위 테스트(`./gradlew check`)는 계속 H2 전용이며 PostgreSQL JDBC 드라이버를 포함하지 않습니다.

## 기동 및 정리

저장소 최상위에서 실행합니다.

```sh
docker compose -f dev/test-db/compose.yaml up -d --wait
docker compose -f dev/test-db/compose.yaml ps
docker compose -f dev/test-db/compose.yaml down
```

컨테이너는 `127.0.0.1:55433` 루프백에만 열리며, 속도 향상을 위해 `tmpfs`와 내구성 끔 옵션을 사용하고, UTC·UTF-8 환경에서 `dev/test-db/`의 공개 시험용 비밀번호 파일로 `scram-sha-256` 비밀번호 인증을 강제합니다(컨테이너 내부 `local`, `127.0.0.1/32`, `::1/128` 접속 포함).

## 외부 DB 검증 실행

`java/` 디렉터리에서 실행합니다.

```sh
./gradlew :opermand-store:externalDbmsTest
```

Windows PowerShell:

```powershell
.\gradlew.bat :opermand-store:externalDbmsTest
```

실행할 때마다 격리된 임시 데이터베이스(`opermand_it_<epoch>_<hex>`)를 만들고, 오비밀번호 인증 거부·UTC/UTF-8 설정·전체 expand 마이그레이션 멱등 실행·마이그레이션 후 append-only 테이블(`audit_record`, `operation_execution_timeline`)에 대한 `opermand_test_app`의 `UPDATE`/`DELETE` 권한 회수·`SqlBuilder` 카탈로그 조회·핵심 JDBC 저장소(`JdbcAuditLog`, `JdbcDeviceTokenStore`, `DesktopLeaseStore`, `StagedRemoveStore`, `JdbcAdminSessionStore`, `JdbcRefusalStreakLog`)·SQL `CHECK` 제약을 검증한 뒤 임시 DB를 삭제합니다.

다른 PostgreSQL 인스턴스를 지정할 때 사용하는 Gradle 속성:

| Gradle 속성 | 기본값 |
|---|---|
| `opermand.test.db.jdbc-url` | `jdbc:postgresql://127.0.0.1:55433/opermand_test` |
| `opermand.test.db.user` | `opermand_test` |
| `opermand.test.db.password-file` | `dev/test-db/owner.pw` (저장소 루트 기준) |
| `opermand.test.db.app-user` | `opermand_test_app` |
| `opermand.test.db.app-password-file` | `dev/test-db/app.pw` (저장소 루트 기준) |

## IntelliJ IDEA 연결 정보

| 항목 | 값 |
|---|---|
| DBMS 종류 | PostgreSQL |
| 호스트 | `127.0.0.1` |
| 포트 | `55433` |
| 데이터베이스 | `opermand_test` |
| 사용자 (소유자) | `opermand_test` |
| 비밀번호 (소유자) | `dev/test-db/owner.pw` 첫 줄 |
| 사용자 (앱, DML 전용) | `opermand_test_app` |
| 비밀번호 (앱) | `dev/test-db/app.pw` 첫 줄 |
| JDBC URL | `jdbc:postgresql://127.0.0.1:55433/opermand_test` |

디버거 중단점에서 임시 `opermand_it_*` 데이터베이스를 보려면 IntelliJ 데이터 소스 설정에서 **모든 데이터베이스 표시**를 켜고, **Settings > Build Tools > Gradle > Run tests using**은 **Gradle**로 유지합니다.

## 문제 해결

- **`password authentication failed`**: `dev/test-db/*.pw`와 `dev/test-db/init/10-init-opermand-test.sh`가 LF 줄바꿈인지 확인한 뒤 `down` 후 `up -d --wait`로 다시 띄웁니다.
- **Connection refused**: Docker Desktop 실행 여부와 `docker compose -f dev/test-db/compose.yaml ps`의 `healthy` 상태를 확인합니다.
- **실제 자격증명 금지**: `dev/test-db/`에는 실제 비밀번호나 운영 데이터를 넣지 않습니다.
