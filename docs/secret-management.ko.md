# 벤더 독립 시크릿 관리

[English](secret-management.md) | **한국어** · [README](../README.ko.md)

시크릿 공급은 읽기 전용 `resolve(secret://provider/name)` 포트로 격리합니다. 애플리케이션 서비스는 꼭 필요한 지점에서만 해석된 자격 증명을 받으며, 어떤 HTTP·MCP 엔드포인트도 저장된 시크릿 원문을 호출자나 모델에 반환하지 않습니다. Opermand는 세 계층의 시크릿 관리를 지원합니다.

1. **보호된 서비스 환경 파일:** 부트스트랩 정적 토큰(`BRIDGE_MCP_TOKEN`, `BRIDGE_ADMIN_TOKEN`, `BRIDGE_OIDC_CLIENT_SECRET`)은 기동 시 Linux `/etc/opermand/opermand.env`(`0600`) 또는 Windows `C:\ProgramData\Opermand\config\opermand.env`(`-Dopermand.secret-env-file`, 엄격한 소유자 전용 ACL)에서 읽습니다.
2. **암호화된 런타임 보관소 (`opermand-store`):** `BRIDGE_DATA_DIR` 아래에 AES-256-GCM으로 암호화 저장되는 쓰기 전용 자격 보관소로, 인증된 관리자 UI(`/secrets` 및 `/api/vault`)에서 SSH 개인키·비밀번호·암호문·Windows RDP GUI 자격 증명을 관리합니다.
3. **외부 시크릿 참조 (`secret://local-file/...` 및 읽기 전용 `secret://vault/...`):** 설정 파일·도구 인자·로그에 원문을 남기지 않고 대상 자격 증명이나 데스크톱 `credentialRef`를 연결합니다.

## 로컬 파일 시크릿 저장소 (`secret://local-file/<name>`)

`opermand` 서비스 계정 소유의 전용 디렉터리(예: Linux `/var/lib/opermand/secrets`)에 레코드를 두고 `/etc/opermand/opermand.env`에 `BRIDGE_SECRET_STORE_DIR`을 설정합니다.

```dotenv
# 보호된 런타임 환경 설정 (Linux: /etc/opermand/opermand.env, Windows: config\opermand.env)
BRIDGE_ADMIN_TOKEN=...
BRIDGE_MCP_TOKEN=...
BRIDGE_SECRET_STORE_DIR=/var/lib/opermand/secrets
```

참조 이름 자체는 공개 메타데이터이므로 참조 이름에 비밀값을 넣지 마세요. 로컬 시크릿 레코드를 교체하거나 삭제한 뒤에는 `opermand.service`를 재시작해 변경을 반영합니다.

### 로컬 파일 저장 및 실패 경계

- POSIX 환경에서는 저장소 디렉터리와 상위 디렉터리가 서비스 UID(`opermand`) 소유의 정규 `0700` 디렉터리여야 하며, 각 레코드는 `0600` 일반 파일이어야 합니다. `/`까지의 모든 조상 경로에서 심볼릭 링크, 추가 하드링크, 느슨한 그룹·기타 권한을 거부합니다.
- NTFS/Windows 환경에서는 모든 `ALLOW` ACE가 파일 소유자와 일치하는 소유자 전용 ACL을 검증하며, 경로 체인의 심볼릭 링크·정션·재분석 지점을 거부합니다.
- 쓰기와 삭제는 직렬화되어 원자적 교체(파일 fsync, 원자적 rename, 디렉터리 fsync)로 수행되므로 독자는 이전 완전본 또는 새 완전본만 읽습니다.
- OS 파일 권한은 디스크 전체 암호화, 외부 암호화 백업, 동일 UID·root·SYSTEM 침해 격리를 제공하지 않습니다. 호스트 디스크 암호화와 백업은 운영자 시크릿 정책에 따라 관리하세요.

## 읽기 전용 HashiCorp Vault KV v2 (`secret://vault/<name>`)

Vault 관리자가 특정 KV v2 데이터 경로(예: `secret/data/windows-gui`)에 대해 `read` 권한만 허용된 최소 권한 토큰을 발급하도록 구성합니다. Opermand에는 쓰기·삭제·토큰 관리 권한을 부여하지 마세요.

Vault 읽기 토큰을 `local-file` 참조(`secret://local-file/vault-reader-token`)에 등록하고 `/etc/opermand/opermand.env`에는 비비밀 Vault 출처와 마운트만 기록합니다.

```dotenv
BRIDGE_SECRET_STORE_DIR=/var/lib/opermand/secrets
BRIDGE_VAULT_URL=https://vault.example.test
BRIDGE_VAULT_MOUNT=secret
BRIDGE_VAULT_TOKEN_REF=secret://local-file/vault-reader-token
```

- `BRIDGE_VAULT_URL`은 경로·계정·쿼리가 없는 HTTPS origin이어야 하며, `BRIDGE_VAULT_MOUNT`와 참조 이름은 단일 세그먼트 이름만 허용합니다.
- `BRIDGE_VAULT_TOKEN_REF`는 반드시 `local-file` 참조여야 합니다.
- TLS는 JVM 신뢰 저장소(truststore)와 엄격한 호스트명 검증을 사용합니다. 사설 CA는 서비스 JVM 신뢰 저장소(`-Djavax.net.ssl.trustStore=...`)로 관리하며 인증서 검증을 비활성화하지 마세요.
- 읽기는 리디렉션과 재시도 없이 단일 origin으로 제한하며 유한한 네트워크 타임아웃과 헤더·본문 크기 상한을 적용합니다.
- 최신 활성 KV 버전만 읽으며, soft-delete된 최신 버전 대신 과거 버전으로 폴백하지 않습니다. Vault 시크릿이나 토큰을 교체·폐기한 뒤에는 `opermand.service`를 재시작해 이전 메모리 상태를 비우세요. JVM 힙 메모리의 완전 소거(zeroization)는 최선 노력 수준이며 특권 호스트 메모리 검사에 대한 보장을 제공하지 않습니다.
- 공급자 오류, 권한 거부, 잘못된 응답, 누락된 키는 원문 응답이나 토큰을 오류·로그에 노출하지 않고 fail-closed로 실패합니다.
