# 로컬 PostgreSQL 시험 DB

[English](local-test-db.md) | **한국어** · [README](../README.ko.md)

이 문서는 저장소의 Docker Compose 시험 DB(`dev/test-db/compose.yaml`)를 사용해 선택형 PostgreSQL 18 통합 검증(`:opermand-store:externalDbmsTest`)을 실행하고, IntelliJ IDEA Database 도구로 연결하는 방법을 안내합니다.

제품 JAR과 기본 단위 테스트(`./gradlew check`)는 계속 H2 전용이며 PostgreSQL JDBC 드라이버를 포함하지 않습니다.

## 서비스 구성

`dev/test-db/compose.yaml`은 루프백(`127.0.0.1`)에만 바인딩된 두 개의 PostgreSQL 18 서비스를 정의합니다.

| 서비스 | 포트 | 데이터베이스 | 저장소 | 용도 |
|---|---|---|---|---|
| `postgres` | `127.0.0.1:55433` | `opermand_test` | `tmpfs` (내구성 끔) | `:opermand-store:externalDbmsTest` 임시 통합 검증 |
| `inspect` | `127.0.0.1:55436` | `opermand_inspect` | 영구 볼륨 `opermand_inspect_data` | IntelliJ IDEA 스키마·쿼리 점검용 레퍼런스 DB (`opermand` 스키마, `portal_meta.expand_history`) |

## 기동 및 정리

저장소 최상위에서 실행합니다.

```sh
docker compose -f dev/test-db/compose.yaml up -d --wait
docker compose -f dev/test-db/compose.yaml ps
# inspect를 유지한 채 임시 시험 DB만 재생성:
docker compose -f dev/test-db/compose.yaml up -d --force-recreate --wait postgres
docker compose -f dev/test-db/compose.yaml down
```

두 컨테이너는 UTC·UTF-8 환경에서 `dev/test-db/`의 공개 시험용 비밀번호 파일로 `scram-sha-256` 비밀번호 인증을 강제합니다(컨테이너 내부 `local`, `127.0.0.1/32`, `::1/128` 접속 포함).

`inspect` 서비스는 `dev/test-db/init-inspect/10-init-opermand-inspect.sh`를 통해 `public`이 아닌 `opermand` 앱 스키마(`PUBLIC` 권한 회수, `search_path = opermand`)와 `portal_meta` 추적 스키마를 생성하며, 영구 볼륨 `opermand_inspect_data`에 스키마 상태를 보존합니다.

## 외부 DB 검증 실행

`java/` 디렉터리에서 실행합니다.

```sh
./gradlew :opermand-store:externalDbmsTest
```

Windows PowerShell:

```powershell
.\gradlew.bat :opermand-store:externalDbmsTest
```

실행할 때마다 격리된 임시 데이터베이스(`opermand_it_<epoch>_<hex>`)를 만들고, 오비밀번호 인증 거부·UTC/UTF-8 설정·전체 expand 마이그레이션 멱등 실행·마이그레이션 후 append-only 테이블(`audit_record`, `operation_execution_timeline`, `device_token`, `device_token_revocation`, `operation_event`)에 대한 `opermand_test_app`의 `UPDATE`/`DELETE` 권한 회수·`SqlBuilder` 카탈로그 조회·핵심 JDBC 저장소(`JdbcAuditLog`, `JdbcDeviceTokenStore`, `DesktopLeaseStore`, `StagedRemoveStore`, `JdbcAdminSessionStore`, `JdbcRefusalStreakLog`)·SQL `CHECK` 제약을 검증한 뒤 임시 DB를 삭제합니다.

다른 PostgreSQL 인스턴스를 지정할 때 사용하는 Gradle 속성:

| Gradle 속성 | 기본값 |
|---|---|
| `opermand.test.db.jdbc-url` | `jdbc:postgresql://127.0.0.1:55433/opermand_test` |
| `opermand.test.db.user` | `opermand_test` |
| `opermand.test.db.password-file` | `dev/test-db/owner.pw` (저장소 루트 기준) |
| `opermand.test.db.app-user` | `opermand_test_app` |
| `opermand.test.db.app-password-file` | `dev/test-db/app.pw` (저장소 루트 기준) |

## IntelliJ IDEA 연결 정보

### 시험 DB (`postgres`)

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

### 레퍼런스 DB (`inspect`)

| 항목 | 값 |
|---|---|
| DBMS 종류 | PostgreSQL |
| 호스트 | `127.0.0.1` |
| 포트 | `55436` |
| 데이터베이스 | `opermand_inspect` |
| 기본 스키마 | `opermand` (메타데이터는 `portal_meta`) |
| 사용자 (소유자) | `opermand_inspect` |
| 비밀번호 (소유자) | `dev/test-db/owner.pw` 첫 줄 |
| 사용자 (앱, DML 전용) | `opermand_inspect_app` |
| 비밀번호 (앱) | `dev/test-db/app.pw` 첫 줄 |
| JDBC URL | `jdbc:postgresql://127.0.0.1:55436/opermand_inspect` |

디버거 중단점에서 임시 `opermand_it_*` 데이터베이스를 보려면 IntelliJ 데이터 소스 설정에서 **모든 데이터베이스 표시**를 켜고, **Settings > Build Tools > Gradle > Run tests using**은 **Gradle**로 유지합니다.

## 문제 해결

- **`password authentication failed`**: `dev/test-db/*.pw`, `dev/test-db/init/10-init-opermand-test.sh`, `dev/test-db/init-inspect/10-init-opermand-inspect.sh`가 LF 줄바꿈인지 확인한 뒤 컨테이너를 재생성합니다(`postgres`만 재생성할 때는 `up -d --force-recreate --wait postgres`).
- **Connection refused**: Docker Desktop 실행 여부와 `docker compose -f dev/test-db/compose.yaml ps`의 `healthy` 상태를 확인합니다.
- **실제 자격증명 금지**: `dev/test-db/`에는 실제 비밀번호나 운영 데이터를 넣지 않습니다.
