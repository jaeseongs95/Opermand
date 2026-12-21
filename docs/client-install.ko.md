# 클라이언트 설치 및 호스트 등록

[English](client-install.md) | **한국어** · [README](../README.ko.md)

`opermand-client.jar`와 Java 25 런타임만으로 호스트 hook(Claude Code, Codex, Antigravity)과 로컬 완료 수신함을 구성할 수 있습니다. Python·Node·npm 설치는 필요하지 않습니다.

## 준비 및 구성

미리 설치된 Java 25(JDK/JRE 25)가 필요합니다. 공개 릴리즈 자산의 `SHA256SUMS.txt`와 대조해 내려받은 `opermand-client.jar`의 SHA-256을 확인한 뒤 안전한 전용 디렉터리(예: Windows `%LOCALAPPDATA%/Programs/opermand-client`, Linux/macOS `~/.local/share/opermand-client`)에 배치합니다.

내장 매니페스트(`hooks/claude-code.json`, `hooks/codex.json`, `hooks/antigravity.json`, `hooks/antigravity-sidecar.json`, `hooks/claude-plugin.json`, `hooks/codex-plugin.json`)를 기준으로 각 호스트 hook을 연결하며, 기존 다른 hook·인증 설정을 덮어쓰지 않습니다.

Codex는 `~/.codex/hooks.json`에 `java -jar ... opermand-client.jar --host codex` handler를 등록하고(`codex-plugin.json`은 `extensions["com.openai"].hooks` 사용) 같은 그룹의 다른 handler를 보존하며, 완료 공지가 기록되면 워처 또는 상주 데몬이 `codex queue --thread <session> --message <marker> --resume`으로 유휴 세션을 불투명 마커로 깨웁니다. Antigravity는 [공식 Native hook 경로](https://antigravity.google/docs/hooks)인 `~/.gemini/config/hooks.json`의 `ssh-completion-inbox` 항목에 `java -jar ... opermand-client.jar --host antigravity --event ...`를 등록하며, `PostToolUse`는 `matcher`(`call_mcp_tool|mcp[:_].*(ssh|opermand).*`)와 `hooks` 그룹 구조를, `SessionStart`·`PreInvocation`·`PostInvocation`·`Stop`은 평탄 배열을 사용합니다. Antigravity에서 `PostToolUse`는 camelCase `conversationId`와 `toolCall.args`(`submit`·`observe` 및 `files` `copy`/`move`의 `operationKey`)를 읽어 실행 중인 상주 데몬에 감시를 등록하거나(미실행 시 유한 백그라운드 워처로 폴백) `{}`를 반환하며, 작업 완료 후 기록되면 `PreInvocation`이 `injectSteps`(`systemMessage`)로 완료 알림을 주입합니다(`Stop`은 `continuationActive`·종료 사유 가드 아래 1회 `{"decision":"continue","reason":"..."}` 반환). Antigravity 데스크톱 앱의 유휴 대화를 다음 사용자 입력 없이 즉시 깨우려면 선택적 Pattern S1 App Sidecar 릴레이(`hooks/antigravity-sidecar.json`)를 활성화합니다. 이 릴레이는 Antigravity 앱이 주입하는 `ANTIGRAVITY_AGENTAPI_EXE`·`ANTIGRAVITY_LS_ADDRESS`·`ANTIGRAVITY_CSRF_TOKEN` 환경 안에서만 동작하며, Opermand 토큰과 외부 네트워크 소켓을 전혀 보유하지 않은 채 로컬 상주 데몬에서 깨우기 임대를 받아 `agentapi send-message`로 불투명 마커를 전달합니다. Claude Code는 `claude-plugin.json` / `hooks/claude-code.json`의 `java -jar ... opermand-client.jar --host claude-code [--wait]` 구성을 사용하며, `SessionStart`와 `PostToolUse`가 세션당 단일 유한 `asyncRewake` 대기 프로세스를 유지합니다(상주 데몬 실행 시 단조 증가 `afterSeq` 커서를 사용해 미ACK 건의 무한 재깨우기를 방지).

Claude Code는 기존 marketplace identity `ssh-mcp-client-local`을 사용해 버전 디렉터리의 로컬 wrapper를 등록합니다. [공식 marketplace 등록](https://code.claude.com/docs/en/plugin-marketplaces)과 qualified plugin 명령을 사용합니다. 같은 marketplace 이름의 source 변경에는 `install --marketplace NEW`가 충돌할 수 있으므로 삭제 없이 공식 `marketplace add NEW --scope user`로 source를 추가·교체하고 기존 user 설치에는 `update`, 새 설치에는 `install`을 실행합니다. 기존 플러그인 권한과 조직 정책을 우회하지 않습니다.

```sh
claude plugin marketplace add /installed/VERSION/.claude-marketplace --scope user --json
claude plugin update ssh-completion-client@ssh-mcp-client-local --scope user --json
# 새 user 설치에는 update 대신 다음 명령을 사용합니다.
claude plugin install ssh-completion-client@ssh-mcp-client-local --scope user --json
```

source를 교체하기 전 기존 directory source가 같은 설치 루트의 `<버전>/.claude-marketplace`에 있고 SSH plugin 하나만 담은 catalog인지 확인합니다. 같은 이름의 foreign source, catalog의 다른 plugin 또는 다른 scope 등록이 있으면 `CLAUDE_MARKETPLACE_CONFLICT`·`CLAUDE_SCOPE_CONFLICT`로 변경 전에 중단합니다. 무관한 marketplace는 교체하지 않으며 marketplace remove나 raw registry 편집은 사용하지 않습니다. 생성 wrapper에는 간단한 README와 원본 배포 LICENSE를 포함합니다.

설정 변경 전 `INSTALL_ROOT/backups/<시각-고유ID>/`에 해당 Codex·Antigravity hook JSON 원문을 백업합니다. Claude는 공식 `plugin list --json`의 해당 user 플러그인 `id`, `version`, `scope`, `enabled`, `readFromFolder`, `folderVersion`과 marketplace의 name/source/path를 선택해 `claude-plugin.before.json`에 저장합니다. 다른 plugin의 선택 메타데이터는 비교용 SHA-256으로 보존합니다. Claude의 `settings.json`·플러그인 registry·인증·토큰 저장소 원문은 열거나 복사하지 않습니다. Claude 복구가 필요하면 보존한 이전 source에 공식 `plugin marketplace add PREVIOUS_SOURCE --scope user`, 이어 qualified `plugin update ... --scope user --json`을 실행하고 이전 enabled 상태를 확인합니다. 백업에는 사용자 hook 설정이 들어 있을 수 있으므로 설치 루트의 개인 권한을 유지합니다. 기존 hook 설정은 쓰기 직전 원본 해시를 다시 확인한 뒤 같은 디렉터리의 임시 파일을 원자 rename해 교체합니다. 한 설치 루트에 설치기 잠금을 두어 중복 실행을 차단합니다.

같은 버전의 기존 설치 파일이 정확히 일치하면 재사용하고 hook 중복을 만들지 않습니다. Claude는 공식 inventory의 user scope·version·folderVersion(제공되는 경우)·`readFromFolder`·marketplace source가 설치 wrapper와 같으면 변경 명령을 생략합니다. 기존 disabled 선택도 보존하며 upgrade에는 공식 qualified update를 사용합니다. 기존 파일이 다르면 `TARGET_CONFLICT`로 중단합니다. manifest 밖 파일은 재귀 탐색하거나 정리하지 않습니다. 설정·옵션을 바꿔 같은 버전의 생성 launcher가 달라져도 충돌하므로 새 설치 루트나 새 버전을 사용해 구분합니다.

## 확인 및 재적재

적용 결과는 설치 파일과 hook JSON을 다시 읽어 검증합니다. Claude는 공식 명령 exit0 이후에도 inventory를 다시 조회해 기대 version·folderVersion(제공되는 경우)·source·user scope·기존 enabled 상태·무관한 plugin 메타데이터 보존을 전부 확인해야 설치 성공을 보고합니다. 일치하지 않으면 `CLAUDE_POST_INSTALL_MISMATCH`로 실패합니다. 이 inventory 확인은 실제 hook 실행 성공과 구별합니다. `claude plugin details ssh-completion-client@ssh-mcp-client-local`과 실제 호스트에서 completion hook을 확인합니다. 구성된 각 route 또는 생성된 launcher로 `doctor`를 실행해 기존 owner 인증을 확인합니다. 설치기는 로그인이나 비밀 변경을 대신 수행하지 않습니다.

Codex는 새 세션에서 확인합니다. Claude Code의 열린 세션은 `/reload-plugins` 또는 새 세션에서 확인합니다. Antigravity Native는 앱을 재적재하거나 새 세션에서 Settings > Customizations > Hooks를 확인합니다. 호스트의 hook enable·trust 요구는 그대로 유지하며 자동 재시작·권한 우회는 하지 않습니다.

다중 오리진 설치는 `completion-watch.json`을 만들고 기존 hook 명령에 `--watch-config`(또는 `OPERMAND_WATCH_CONFIG` 환경 변수)로 연결합니다. 도구 완료 경계에서 같은 작업의 완료 관찰을 자동 시작하므로 에이전트에게 별도 watcher 실행을 요구하지 않습니다. 기본 MCP 별칭과 다른 연결 이름이면 각 route의 `servers`와 `tools` 배열에 실제 서버·도구 이름을 지정합니다. 응답 본문과 리터럴 자격 증명은 구성에 저장하지 않으며(`token`, `bearerToken`, `secret` 키는 거부), 각 route는 소유자 전용 `tokenFile` 경로 또는 환경 변수 이름(`tokenEnv`, 표준 `OPERMAND_`/`BRIDGE_` 토큰 이름 또는 권한·내부 세그먼트를 제외한 `^(?:OPERMAND|BRIDGE)_[A-Z0-9]+(?:_[A-Z0-9]+)*_(?:DEVICE|ROUTE)_TOKEN$`·`^(?:OPERMAND|BRIDGE)_ROUTE_[A-Z0-9]+(?:_[A-Z0-9]+)*_TOKEN$` 패턴)만 참조합니다. route에 `tokenFile`이나 `tokenEnv`가 명시된 경우 전역 토큰 환경 변수로 폴백하지 않아 오리진 간 자격 혼선을 차단합니다. 설정의 origin은 관리자 HTTPS origin이며 MCP endpoint URL이 아닙니다. 기본 동작은 상주 서비스 없이 작업별 유한 백그라운드 워처를 사용하며, 다중 작업 일괄 감시와 유휴 세션 깨우기가 필요하면 아래의 선택적 상주 데몬(`daemon`)과 Antigravity App Sidecar 릴레이(`relay`)를 실행할 수 있습니다.

`completion-watch.json` 예시:

```json
{
  "version": 1,
  "cloudflared": "/path/to/cloudflared",
  "routes": [
    {
      "name": "staging",
      "origin": "https://staging-approve.example.test",
      "tokenFile": "/path/to/owner-only/tokens/staging.tok",
      "tokenEnv": "OPERMAND_STAGING_DEVICE_TOKEN",
      "servers": ["opermand-staging", "my-staging-ssh"],
      "tools": ["opermand-staging_submit", "opermand-staging_observe", "mcp__opermand-staging__submit"]
    },
    {
      "name": "production",
      "origin": "https://approve.example.test",
      "tokenFile": "/path/to/owner-only/tokens/production.tok",
      "tokenEnv": "OPERMAND_PROD_DEVICE_TOKEN",
      "servers": ["opermand", "my-ssh-server"],
      "tools": ["opermand_submit", "mcp__opermand__submit"]
    }
  ]
}
```

Opermand 오리진 앞단에 Cloudflare Access가 적용된 경우, 선택적 `cloudflared` 실행 파일 경로(`completion-watch.json` 최상위 또는 route별 `cloudflared`, `--cloudflared`, 또는 `OPERMAND_CLOUDFLARED`)를 지정하면 기존 `cloudflared access login <origin>` 캐시를 읽어 `cf-access-token` 헤더로 전달합니다(JWT를 로그나 프로세스 인자에 노출하지 않음). 헤드리스 자동화 환경에서는 `CF_ACCESS_CLIENT_ID`·`CF_ACCESS_CLIENT_SECRET` 환경 변수도 지원합니다.

비밀 값을 출력하지 않고 다중 오리진 라우팅과 토큰 설정을 확인합니다:

```sh
java -jar opermand-client.jar --watch-config /path/to/completion-watch.json doctor
```

수동 감시 실행 시 특정 route를 명시해 지정할 수도 있습니다:

```sh
java -jar opermand-client.jar --watch-config /path/to/completion-watch.json --route production --host claude-code --session <session-id> watch <request-id>
```

## 상주 데몬 및 Antigravity App Sidecar (선택 기능)

대기 작업마다 단기 JVM을 띄우는 대신 사용자 계정당 단일 OS 상주 완료 데몬을 실행할 수 있습니다:

1. 정적 `completion-watch.json`을 지정해 상주 데몬을 시작합니다(필요 시 `autostart register`로 OS 로그인 자동 시작 등록; `SessionStart`에 `--watch-config`가 연결된 경우 미기동 시 Windows `javaw.exe` 무창 백그라운드로 데몬을 자동 기동하며, JAR 교체 전에는 `daemon --stop`으로 인증된 정상 종료를 요청할 수 있습니다):

```sh
java -jar opermand-client.jar --watch-config /path/to/completion-watch.json daemon
# JAR 교체 전 인증된 로컬 IPC로 실행 중인 데몬을 정상 종료합니다:
java -jar opermand-client.jar --watch-config /path/to/completion-watch.json daemon --stop
```

   데몬은 OS `daemon.lock` 단일 인스턴스 잠금을 유지하고, 소유자 전용 상태 디렉터리에 CRC32C 추가 전용 WAL 및 fsync 스냅샷으로 감시·완료 공지를 영속화합니다. route당 최대 64개 활성 감시를 `POST /api/operations/watch` 하나로 다중화하며(구버전 서버에서는 작업별 엔드포인트로 자동 폴백), route에 명시된 `tokenFile`/`tokenEnv`가 실패하더라도 전역 토큰으로 폴백하지 않아 오리진 간 자격을 격리하고, 인증된 로컬 IPC 소켓(`AF_UNIX`, OS 경로 길이 제한 초과 시 임시 `127.0.0.1` 폴백)에서 동적 origin·토큰·실행 파일 덮어쓰기를 거부합니다.

2. Antigravity 데스크톱 앱에서 유휴 대화를 즉시 깨우려면 내장 `hooks/antigravity-sidecar.json` 템플릿(`"restart_policy": "always"`, `"has_web_ui": false`)의 `${OPERMAND_CLIENT_JAR}`를 검증된 `opermand-client.jar` 경로로 지정해 [Antigravity App Sidecar](https://antigravity.google/docs/sidecars)로 등록합니다:

```sh
java -Xmx64m -jar /path/to/opermand-client.jar relay --host antigravity
```

   Sidecar 릴레이는 Opermand 토큰을 일절 보유하지 않으며 외부 네트워크 소켓을 열지 않습니다. 인증된 로컬 IPC 소켓을 조건변수 기반으로 long-poll하여 완료 공지 발생 즉시 깨우기 임대를 수령하고(예기치 못한 오류 시 임대를 즉시 반납하며 일시적 발송 실패는 제한된 백오프로 재시도), Antigravity 앱이 자체 주입한 `ANTIGRAVITY_AGENTAPI_EXE`·`ANTIGRAVITY_LS_ADDRESS`·`ANTIGRAVITY_CSRF_TOKEN` 환경으로 `agentapi send-message`를 호출합니다.

3. 상주 데몬과 Sidecar 릴레이 상태를 확인합니다:

```sh
java -jar opermand-client.jar --watch-config /path/to/completion-watch.json doctor
```

   출력 JSON에서 `"daemonRunning": true`, `"daemonTransport"`(`"unix"` 또는 `"loopback"`), 그리고 Antigravity Sidecar 활성화 시 `"sidecarRelayConnected": true`를 확인합니다.

## 실패와 복구 경계

잘못된 핀은 `MANIFEST_HASH_MISMATCH`, 손상된 배포 파일은 `FILE_INTEGRITY_MISMATCH`, 바뀐 호스트 설정은 `HOST_SOURCE_CHANGED`, 바뀐 Claude 선택 메타데이터는 `CLAUDE_SOURCE_CHANGED`, 중복 실행은 `INSTALL_BUSY`로 구별합니다. 오류는 종료 코드 1과 JSON으로 출력하며 외부 CLI의 stdout/stderr 원문은 비밀 노출을 막기 위해 출력하지 않습니다. 공식 JSON의 `failureCode` 또는 `code`가 소스에 고정한 안전한 식별자 허용 목록에 있으면 `hostCode`로 보존해 `name_taken` 같은 원인을 구별합니다. 알 수 없는 값은 그대로 출력하지 않습니다.

설치 파일·여러 호스트 설정·Claude 공식 CLI를 아우르는 전체 트랜잭션은 지원하지 않습니다. 적용 중 실패하면 `partialApply`에 설치·완료된 설정·진행 중 Claude 단계·완료 단계 배열·백업 경로를 남기고 자동 rollback하지 않습니다. 예를 들어 source add 성공 뒤 update 실패는 `claude:plugin-update-started`와 완료 배열의 `marketplace-added`로 구별합니다. Claude CLI가 일부만 반영한 실패나 시간 초과는 공식 CLI로 현재 상태를 먼저 확인합니다. 새 버전 디렉터리·백업을 보존하고 완료 단계를 대조한 뒤 복구합니다. 부분 복사된 버전 디렉터리는 충돌로 보호되므로 자동 재시도로 덮어쓰지 않습니다.

호스트가 이 설치기 잠금에 참여하지 않으므로 마지막 원본 검사 직후 동시에 설정을 쓰는 경쟁까지 잠그지는 못합니다. 호스트 설정 편집·동시 설치를 멈추고 적용합니다. 강제 종료 후 `.install-client.lock`이 남으면 잠금 JSON의 PID와 대상에서 실제 실행이 끝났는지 확인한 뒤 해당 잠금 파일만 수동 복구합니다. 설치기는 기존 버전·백업·잠금을 임의 삭제하지 않습니다. OS별 실호스트 시험을 수행하지 않은 결과는 지원 검증 완료로 보고하지 않습니다.
