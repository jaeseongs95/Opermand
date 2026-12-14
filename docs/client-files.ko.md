# PC 파일 전송 클라이언트

[English](client-files.md) | **한국어** · [README](../README.ko.md)

## 완료 알림을 hook으로 받기

기존 원격 MCP 연결은 그대로 사용합니다. 로컬 Java 클라이언트(`opermand-client.jar`)가 완료 metadata를 로컬 JSONL 수신함에 먼저 저장하고, 같은 세션의 네이티브 hook이 본문을 인수해 에이전트 문맥에 넣습니다. Claude Code는 공식 `asyncRewake` 백그라운드 hook이 새 본문을 stderr에 출력하고 exit 2로 종료해 유휴 세션을 깨웁니다. 별도 외부 에이전트 런타임이나 추가 MCP 연결은 필요하지 않습니다.

배포본에는 `opermand-client.jar`와 호스트별 `hooks/*.json`(`hooks/antigravity-sidecar.json` 및 플러그인 매니페스트 `claude-plugin.json`, `codex-plugin.json` 포함)이 포함됩니다. 호스트가 실행할 로컬 hook 정의를 신뢰·재적재해야 하며, 파일을 압축 해제한 것만으로 현재 세션에 적재됐다고 판단하지 않습니다. 기존 다른 hook·인증 설정을 덮어쓰지 마세요.

`completion-watch.json`에 환경별 origin과 선택적 `cloudflared` 경로를 구성하고 호스트 hook에 `--watch-config`로 연결하면, 등록된 SSH MCP의 `submit`·`observe` 또는 `files`(`copy`/`move`) 호출이 끝날 때 훅이 실행 중인 상주 데몬(`daemon`)에 인증된 로컬 IPC로 감시를 등록하거나, 데몬이 실행 중이지 않으면 유한한 백그라운드 워처로 폴백해 관찰을 시작합니다. 에이전트는 별도 watch 명령이나 추가 MCP 연결 없이 다른 일을 계속합니다. 관찰은 원격 명령을 다시 실행하지 않습니다.

Codex·Claude Code는 호스트가 전달한 MCP 응답의 ID를 사용합니다. Antigravity는 도구 응답을 제공하지 않으므로 원래 입력의 operationKey 또는 observe ID를 사용하며, operationKey 관찰은 서버의 `/api/operations/by-key` 지원이 필요합니다. 서버나 도구 이름이 기본 별칭과 다르면 `completion-watch.json`의 각 route `servers`·`tools` 배열에 실제 이름을 지정합니다. origin·실행 파일은 로컬 설치 설정에서만 읽고 도구 응답에서 가져오지 않습니다.

각 호스트 hook을 등록한 다음 실제 `SessionStart` 또는 도구 경계에서 세션 결속을 만듭니다. 세션은 호스트가 제공한 현재 세션 ID만 사용합니다. 다른 세션의 기록을 탐색해 ID를 찾거나 임의 세션을 대신 등록하지 않습니다. 아래 명령은 자동 연결을 지원하지 않는 호스트에서 사용하는 명시적 대체 경로입니다.

```bash
java -jar opermand-client.jar --origin https://YOUR-PORTAL watch REQUEST_ID --notify-hook --host codex --session EXACT_SESSION_ID
```

이 명령은 호스트의 백그라운드 실행 기능으로 시작하고 에이전트는 다른 작업을 계속합니다. Claude Code는 `--host claude-code`, agy는 `--host antigravity`를 사용합니다. Claude socket/token을 읽거나 복사하지 않습니다. agy의 project/LS 환경은 해당 호스트가 자식 프로세스에 제공한 현재 환경만 사용합니다. 다른 설정·인증 파일을 찾아 복사하지 않습니다.

Claude Code는 같은 client 폴더를 `claude --plugin-dir /absolute/path/to/client`로 해당 실행에 적재할 수 있습니다. `.claude-plugin/plugin.json`은 hook만 등록합니다. `SessionStart`와 `PostToolUse`는 대기 감시를 등록하고 유한한 `asyncRewake: true` 대기 훅을 시작합니다(세션별 PID 슬롯으로 중복 대기를 억제하며, 상주 데몬 활성화 시 단조 증가 `afterSeq` 커서를 사용해 미ACK 항목의 반복 깨우기 루프를 차단). `SessionEnd`는 미처리 metadata를 자동 ACK 없이 보존합니다.

이 백그라운드 hook은 원격 HTTP나 모델을 기다리지 않고 로컬 데몬 IPC 또는 로컬 수신함만 확인합니다. 네이티브 hook timeout은 86,400초이며 내부 대기 역시 유한합니다. 대기가 만료된 뒤 아무 호스트 이벤트도 없는 유휴 상태까지 자동 수신을 보장하지 않습니다. 다음 시작·도구 실행·턴 종료에서 다시 준비됩니다. `--wait-timeout-ms`로 더 짧은 대기 시간을 지정할 수 있습니다. host가 `asyncRewake`를 지원하고 세션을 유지해야 하며, 종료된 `claude -p` 실행은 다시 깨울 수 없습니다.

수신함 기본 위치는 Windows `%LOCALAPPDATA%/opermand-client/completion-inbox.jsonl`, POSIX `$XDG_STATE_HOME/opermand-client/completion-inbox.jsonl` 또는 `$HOME/.local/state/opermand-client/completion-inbox.jsonl`입니다(상주 데몬의 WAL·스냅샷·IPC 엔드포인트도 같은 상태 디렉터리 또는 `--state-dir`에 저장). `--inbox ABSOLUTE_PATH`를 쓰면 hook·watcher·`ack` 모두 같은 경로를 지정해야 합니다. 인증·SSH 출력·파일 내용은 저장하지 않고 완료 metadata 필드만 저장합니다. POSIX 전용 leaf는 `0700`, 상태 파일은 `0600`이며 Windows 상태 디렉터리에는 소유자 전용 상속 DACL을 적용합니다. 같은 OS 사용자 계정 내부의 격리는 보장하지 않습니다.

hook은 출력 후 자동 ACK하지 않습니다. 에이전트가 기록을 처리한 뒤 본문의 정확한 receipt·claim으로 다음 명령을 실행합니다. 다른 세션이나 오래된 claim의 ACK는 거절됩니다.

```bash
java -jar opermand-client.jar ack --host codex --session EXACT_SESSION_ID --receipt RECEIPT_UUID --claim CLAIM_UUID
```

저장 완료·wake 요청·hook 인수·모델 수신·ACK·원격 업무 완료는 각각 다릅니다. Claude의 `notification.wake.state=deferred`는 네이티브 hook이 수신함에서 처리할 예정이라는 뜻이며, 실제 모델 수신을 확인한 값이 아닙니다. 성공한 watch와 수신함 저장의 exit 0 역시 모델 수신을 보장하지 않습니다. wake 실패에도 기록은 남습니다. 중단·충돌로 ACK하지 못한 기록은 lease 뒤 다음 사용자 입력·재개 hook에서 다시 전달될 수 있습니다. Claude의 백그라운드 대기는 새 pending만 인수하므로, 같은 미ACK 건으로 계속 자동 재개하지 않습니다. 이를 원격 작업 재실행으로 해석하지 마세요. hook에는 원격 HTTP 대기·모델 호출·원격 명령 제출이 없습니다.

| 호스트 | 본문 수신 경계 | 유휴 깨우기 전제 |
| --- | --- | --- |
| Codex | SessionStart, UserPromptSubmit, PostToolUse, Stop | 선택한 실행 파일 또는 공식 managed launcher의 `codex queue --thread <session> --message <marker> --resume`; 살아 있는 같은 세션 필요 |
| Claude Code | UserPromptSubmit 및 native `asyncRewake` 본문 | `asyncRewake` 지원·실행 중인 같은 세션·활성 대기 hook(상주 데몬 `afterSeq` 커서 포함) 필요 |
| Antigravity 데스크톱 앱 | SessionStart, PreInvocation, PostToolUse, Stop | 로컬 상주 데몬과 연결된 선택적 App Sidecar 릴레이(`hooks/antigravity-sidecar.json`의 `relay --host antigravity`); Opermand 토큰 없이 Antigravity가 주입한 `agentapi send-message` 사용 |
| Antigravity CLI / IDE (App Sidecar 미사용) | SessionStart, PreInvocation, PostToolUse, Stop | `ANTIGRAVITY_AGENTAPI_EXE`·`ANTIGRAVITY_LS_ADDRESS`·`ANTIGRAVITY_CSRF_TOKEN` 환경에서 `watch`를 실행하지 않는 한 다음 hook 경계(`PreInvocation`/`Stop`)에서 전달 |

긴 단일 도구 호출 도중에는 다음 hook 경계까지 본문 주입이 늦을 수 있습니다. hook이 없는 ChatGPT 웹·일반 MCP 클라이언트에 로컬 hook 주입이나 자동 재개가 있다고 주장하지 않습니다. 기존 MCP의 즉시 상태 조회와 해당 호스트의 지원 경로를 사용합니다. 위 표는 구현 경계이며 실제 호스트 수용 여부는 해당 릴리스의 시험 근거에서 별도로 확인합니다. 구형 `--notify-codex ... --thread ...` 직접 메시지 옵션은 호환용이고 hook 옵션과 함께 쓰지 않습니다.

이 클라이언트는 PC 파일을 직접 읽어 owner 인증 HTTPS로 서버의 임시 보관소에 올립니다. 완료되면 UUID 한 개만 반환합니다. 파일 바이트·base64·인증 토큰을 모델 인자나 대화에 넣지 않습니다. 이후 복사·이동 등은 기존 원격 MCP 연결에 UUID를 전달해 요청합니다. 원격 MCP 연결을 추가하지 않습니다.

클라이언트의 upload는 임시 보관까지만 수행합니다. SSH 대상·목적지 경로를 받지 않으며, 원격 파일 반영이나 소유자 승인을 대신하지 않습니다.

## 실행 준비

Java 25 런타임(JRE/JDK 25)이 필요합니다. 기존 owner/agent 인증 토큰을 사용하며 로그인이나 설치를 자동 실행하지 않습니다.

관리자 HTTPS origin의 인증(`token` 또는 `oidc` 소유자/디바이스 토큰)과 일치하는 유효한 인증 수단을 사용해야 합니다. `--origin`은 관리자 사이트의 origin이며, 디바이스 토큰은 `--token-file`, `--token-stdin`, `OPERMAND_DEVICE_TOKEN`, 또는 `BRIDGE_DEVICE_TOKEN`으로 전달합니다(CLI 인자로 직접 토큰을 넘기는 것은 거부됩니다). 소유자가 발급한 활성 디바이스 토큰은 자기 자신의 작업뿐 아니라 소유자, 정적 MCP(`mcp:*`), OAuth 2.1 MCP(`oauth:*`) 작업에 대해 192비트 ID 또는 정확한 `operationKey`로 메타데이터 전용 완료 상태(`observe=1`, `/api/operations/by-key`, `POST /api/operations/watch`)를 관찰할 수 있으며, 명령 원문이 포함된 전체 조회(`GET /api/{id}`)와 다른 장치의 작업은 계속 격리됩니다.

```powershell
$clientJar = 'C:/tools/opermand-client.jar'
java -jar $clientJar --origin 'https://approve.example.test' doctor
java -jar $clientJar --origin 'https://approve.example.test' upload --file 'C:/work/package.tar.gz' --operation-key 'package-upload-20261104-r1'
```

doctor는 기존 owner 인증과 연결 상태만 확인합니다. 파일 전송·SSH 실행·승인·설치를 하지 않습니다. 캐시가 만료됐다면 소유자가 해당 origin의 기존 로그인 절차를 완료해야 합니다. 토큰 값을 복사하거나 에이전트에게 전달하지 않습니다.

operation-key는 호출자가 정하는 안정된 16~128자 식별자이며 영문·숫자·점·밑줄·콜론·하이픈을 사용할 수 있습니다. 한 논리적 업로드에는 같은 키를 보존합니다. 결과가 불명확하다는 이유로 다른 키를 만들지 않습니다.

## 성공과 결과 불명

upload는 파일의 불변 스냅샷·전체 크기·SHA-256을 먼저 확정하고, 최대 262,144바이트의 raw HTTP 청크를 보냅니다. 서버가 임시 보관 완료를 반환하고 같은 UUID의 ready 상태·전체 해시·수신 바이트 수까지 확인하면 stdout은 아래 JSON 한 줄뿐입니다.

```json
{"uuid":"12345678-1234-4234-8234-123456789abc"}
```

초기에 UUID를 받으면 stderr에도 해당 UUID와 staging 단계만 기록합니다. 성공 stdout을 보존해 기존 원격 MCP의 UUID 파일 처리에 전달합니다. status 출력의 원래 파일명·내부 경로·파일 바이트·owner 쿠키는 모델에게 전달되지 않습니다.

중간 응답이 끊기거나 청크 확인에 실패하면 성공 UUID를 stdout에 쓰지 않습니다. stderr에는 에러 코드·알고 있는 같은 UUID·단계와 확인 가능한 수신 상태만 남습니다. 클라이언트는 새 업로드를 만들거나 청크·complete 요청을 자동 반복하지 않습니다.

서버가 명시적인 안전 코드를 반환하면 기존 오류 코드와 별도로 serverCode를 표시합니다. 예를 들어 PORTAL_REQUEST_REFUSED의 원인이 ARTIFACT_QUOTA인지 CHUNK_HASH_MISMATCH인지 구분할 수 있습니다. 응답 원문·스택·경로는 전달하지 않으며, 잘못된 JSON이나 네트워크 결과 불명에서 원인을 만들어 넣지 않습니다. 401은 기존 OWNER_REAUTH_REQUIRED로 처리합니다.

```powershell
java -jar $clientJar --origin 'https://approve.example.test' status '12345678-1234-4234-8234-123456789abc'
```

status는 같은 UUID의 state·size·sha256·expiresAt·received·sequence만 읽습니다. staging은 수신 중, ready는 서버 임시 보관 완료, expired는 만료입니다. 후속 파일 동작의 consuming·moved·removed도 상태로 관측할 수 있습니다. ready는 PC나 SSH 목적지에 저장됐다는 뜻이 아닙니다.

이미 일부를 받은 staging 업로드는 자동 재개하지 않습니다. ARTIFACT_ALREADY_STAGING이면 같은 UUID의 상태와 원본을 유지합니다. 시작 응답 자체가 유실되어 UUID를 모르면 원래 operation-key와 오류 기록을 유지하고 서버에서 해당 업로드를 확인해야 합니다. 다른 키로 새 요청을 만들어 결과를 추측하지 않습니다.

동일한 키가 이미 ready인 동일 크기·해시의 파일을 가리키면 그 UUID를 관측해 반환하며 파일 청크나 완료 요청을 다시 보내지 않습니다. 파일 바이트·크기·해시가 다르면 중지합니다.

## 기존 원격 MCP에서 UUID 사용

성공 UUID를 받은 에이전트는 `targets`로 대상 ID와 revision을 확인하고 `files`를 호출합니다. `stat`는 metadata를 조회합니다. `copy`·`move`에는 UUID와 안정된 `operationKey`, `target`, `expectedTargetRevision`, `remotePath`가 필요하며 `overwrite`·`elevate`는 선택 사항입니다. `data.request`가 있으면 그 `id`를 `observe`합니다. request가 null이거나 결과가 불명확하면 같은 UUID의 `file.operations`를 먼저 확인합니다. copy는 임시 원본을 유지하고 move는 대상 publication 성공을 확인한 뒤 소비합니다. `remove`는 임시 원본만 제거하며 이미 배치된 대상 파일을 삭제하지 않습니다. UUID 자체가 승인이나 OS 권한을 부여하지 않습니다. 자세한 필드는 [UUID files 계약](mcp-tools.ko.md#모델-밖-파일-전송과-uuid-files-계약)을 따릅니다.

현재 standalone 클라이언트에는 다운로드 요청·PC 저장 명령이 없습니다. 원격 MCP의 `submit`의 `download` 요청과 `artifact-read`는 승인된 서버 스냅샷을 읽는 공통 계약이며 PC 저장 완료를 뜻하지 않습니다. 실제 PC 저장은 허용된 모델 밖 코드나 지원 호스트의 파일 저장 UI에서 수행하고 결과를 확인해야 합니다. 모델 답변에 대량 base64를 재출력하지 않습니다.

## 작업 완료를 모델 밖에서 기다리기

원격 MCP의 `submit`에서 받은 요청 ID를 `watch`에 전달합니다. UUID 파일 ID와는 다릅니다. 이 명령은 기존 owner 인증을 재사용하고 상태만 기다리며, 작업을 제출·승인·취소·재실행하지 않습니다. 서버도 2.1.0 이상이어야 합니다.

```powershell
java -jar $clientJar --host codex --session EXACT_SESSION_ID watch 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' --wait-timeout-ms 600000
```

에이전트는 위 명령을 **호스트의 백그라운드 프로세스 실행 도구**로 시작한 뒤 독립 작업을 계속합니다. 일반 포그라운드 실행이나 모델의 반복 `observe` 호출로 대체하면 대기 문제가 해결되지 않습니다. 클라이언트가 25초 단위 상태 대기를 수행하며, 완료 시 stdout에 `operation.finished` JSON 한 줄과 원래 요청 ID·대상 revision·상태·종료 코드·출력 준비 상태만 반환합니다. 명령 본문·출력 본문·서버 내부 경로·인증 정보는 포함하지 않습니다. 필요한 출력은 이후 원격 MCP `observe`에서 같은 ID와 `includeOutput=true`로 읽습니다.

완료 프로세스 통지와 에이전트의 다음 턴 예약은 호스트 기능입니다. 해당 기능을 지원하고 설정된 호스트에서는 완료 알림을 소비합니다. 지원 여부를 확인하지 못한 호스트에서는 자동 재개를 보장하지 않습니다. 기본 stdout 관찰에는 별도 로컬 MCP나 상주 서비스를 요구하지 않습니다. native hook 전달에는 해당 호스트 완료 플러그인 적재가 필요합니다.

관찰 제한시간은 기본 600,000ms이며 `--timeout-ms`로 1~600,000ms를 지정할 수 있습니다. 실행 자체의 시간 제한과 다릅니다. `completed`이며 실패·감사 오류가 없으면 exit 0, 실패·거부·만료·취소·결과 불명은 exit 1입니다. 인증 만료·연결 유실·관찰 만료도 원래 ID를 보존한 채 exit 1로 종료합니다. watcher를 멈춰도 SSH 작업은 취소되지 않습니다. 다시 확인할 때는 같은 ID를 사용하며 새 작업 키를 만들지 않습니다.

Codex에서 백그라운드 프로세스의 완료 통지를 지원하지 않는 실행 경로라면, 설치된 Codex 실행 파일의 절대경로와 **현재 자신의 세션 UUID**를 명시해 선택적으로 전달할 수 있습니다.

```powershell
java -jar C:\tools\opermand-client.jar watch REQUEST_ID --notify-hook --host codex --session CURRENT_SESSION_UUID
```

이 옵션도 호스트의 백그라운드 실행으로 시작합니다. 다른 세션 UUID로 보내지 마세요.

Claude Code처럼 백그라운드 작업 완료를 자체적으로 통지하는 호스트는 공통 `watch` 및 hook 명령을 그 기능으로 받으면 됩니다. 호스트별 동작을 확인하기 전에는 자동 재개를 가정하지 않습니다. 파일 업로드와 기본 관찰 기능에는 Codex가 필요하지 않습니다.

## 배포 파일

실행 진입점은 `opermand-client.jar`(내장 hook/플러그인/사이드카 매니페스트 `hooks/*.json`, `hooks/antigravity-sidecar.json`, `hooks/claude-plugin.json`, `hooks/codex-plugin.json`)이며 하위 명령은 `doctor`·`upload`·`status`·`record`·`watch`·`daemon`·`relay`·`ack`·`autostart`입니다. 서버 설치 파일이나 인증 캐시는 포함하지 않습니다.

자동 설치·호스트 등록은 [클라이언트 설치 안내](client-install.ko.md)를 따릅니다. background watch·native 수신·receipt/claim ACK 순서는 [완료 훅 안내](mcp-tools.ko.md#완료-훅으로-다른-작업과-병행하기)를 참고하세요.
