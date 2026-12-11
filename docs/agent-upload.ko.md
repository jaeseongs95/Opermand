# 에이전트 파일 업로드

[English](agent-upload.md) | **한국어** · [README](../README.ko.md)

Opermand는 파일 전송 스테이징과 소유자 승인·원격 배치를 분리합니다. 업로드된 파일은 자동 실행되지 않으며 압축 파일도 자동 해제되지 않습니다. 클라이언트 환경에 맞는 업로드 경로를 선택하세요([공개 MCP 도구 계약](mcp-tools.ko.md), [에이전트 연결](agent-clients.ko.md), [PC 파일 전송 클라이언트](client-files.ko.md) 참조).

1. **컨텍스트 외 PC 업로드 (`opermand-client.jar` + MCP `files`):** 로컬 터미널 실행 권한이 있는 코딩 에이전트에 권장됩니다. Java 클라이언트가 소유자 인증 HTTPS로 로컬 파일 바이트를 직접 스트리밍하고 `{"uuid":"..."}`를 출력합니다. 모델은 UUID만 받아 원격 MCP `files` 도구(`action: "copy"` 또는 `"move"`, `uuid`, `operationKey`, `target`, `expectedTargetRevision`, `remotePath`)를 대상 파일 승인 정책 아래 호출합니다.
2. **청크 MCP 스테이징 (`artifact-begin` → `artifact-chunk` → `artifact-status` → `artifact-finish`):** 로컬 CLI 실행이 불가능한 원격 MCP 클라이언트용 경로입니다. 메타데이터(`operationKey`, 대상, `expectedTargetRevision`, `fileName`, `size`, `sha256`, `remotePath`)를 선언하고 디코딩 기준 최대 262,144바이트씩 base64 청크를 전송한 뒤 `artifact-finish`로 승인 정책에 제출합니다.
3. **대화형 소유자 파일 선택 카드 (`show-file-transfer`):** 로컬 파일시스템 접근이 없는 호스트용 경로입니다. 모델이 전송 카드(`show-file-transfer`)를 열면 인증된 소유자가 카드에서 로컬 파일을 직접 선택해 업로드합니다(`ui-upload-begin` / `ui-upload-chunk` / `ui-upload-finish`).

## 컨텍스트 외 로컬 CLI 예시

```powershell
$clientJar = 'C:\tools\opermand-client.jar'
java -jar $clientJar --origin 'https://approve.example.test' --token-file 'C:\secure\device.token' doctor
java -jar $clientJar --origin 'https://approve.example.test' --token-file 'C:\secure\device.token' upload --file 'C:\work\artifact.bin' --operation-key 'upload-key-0001'
java -jar $clientJar --origin 'https://approve.example.test' --token-file 'C:\secure\device.token' status '12345678-1234-4234-8234-123456789abc'
```

자격 증명은 `--token-file`, `--token-stdin`, `OPERMAND_DEVICE_TOKEN` 또는 `cloudflared` 액세스 토큰 연동으로 전달하며 명령 인수나 로그에 직접 노출하지 마세요. 플랫폼별 설치 방법은 [클라이언트 설치 안내](client-install.ko.md)를 참조하세요.

## 대상 리비전 결속

모든 업로드 요청(`files` `copy`/`move`, `artifact-begin`, 소유자 파일 API)은 `targets`(또는 `/api/targets`)에서 조회한 현재 `expectedTargetRevision`에 결속됩니다. 대상 설정이 변경되었거나 비활성화된 경우 저장소 할당이나 요청 등록 전에 거절됩니다.

## 외부 업로드 출처 허용 목록 (`BRIDGE_UPLOAD_SOURCE_HOSTS`)

호스트가 제공하는 원격 파일 URL 가져오기를 사용하는 경우 `BRIDGE_UPLOAD_SOURCE_HOSTS`에 신뢰할 정확한 호스트명 또는 선행 `*.domain` 패턴을 쉼표로 구분해 지정합니다(기본값은 비어 있으며 외부 URL 가져오기가 비활성화됨).

```dotenv
# /etc/opermand/opermand.env (Linux) 또는 config\opermand.env (Windows)
BRIDGE_UPLOAD_SOURCE_HOSTS=files.example.test,*.downloads.example.test
```

- 선행 `*.domain` 패턴은 한 단계 이상의 하위 도메인에 일치하며 기준 도메인 자체는 제외합니다(`*.example.com`은 `a.example.com`과 `a.b.example.com`에 일치하지만 `example.com`이나 `badexample.com`에는 일치하지 않음). 단독 `*`, 중간 와일드카드, URL, IP 주소, 포트는 거부됩니다.
- 공개 DNS 주소로 해석되는 HTTPS/443 엔드포인트만 허용하며, 검증된 IP에 연결을 고정하고 리디렉션과 압축 응답을 거부합니다.
- `/etc/opermand/opermand.env` 수정 후 유지보수 모드에서 기존 시크릿과 키를 보존한 채 `opermand.service`를 재시작합니다. 컨테이너 배포(`docker/Dockerfile.java`)에서는 Docker 소켓이나 추가 권한을 부여하지 않고 호스트의 보호된 ENV 파일을 수정한 뒤 컨테이너를 재생성합니다.

## 한도와 취소

- **단일 파일 상한:** 기본 64 MiB (`BRIDGE_TRANSFER_MAX_BYTES`).
- **전체 스테이징 예산:** 기본 512 MiB (`BRIDGE_TRANSFER_BUDGET_BYTES`). 시작 전 용량을 예약하고 오류·크기 불일치·만료·취소 시 즉시 해제합니다.
- **타임아웃 및 연결 종료:** HTTP 단절, 서비스 종료, 제한 시간 초과 시 미완성 스테이징 파일과 용량 예약을 정리합니다.
- **자동 재실행 금지:** 승인 대기는 정책에 따라 만료되며, 서비스 재시작 시 불명확하거나 미완성된 전송을 자동 복원·재실행하지 않습니다. 새 키로 재제출하지 말고 기존 UUID(`files` `stat`)나 작업 ID(`observe`)를 조회하세요.
