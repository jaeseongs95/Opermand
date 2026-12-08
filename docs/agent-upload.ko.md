# 에이전트 파일 업로드

> 이 문서는 1.x의 계약과 검증 기록입니다. 2.0.0에서는 [공개 MCP 도구 계약](mcp-tools.ko.md), [에이전트 연결](agent-clients.ko.md), [PC 파일 전송 클라이언트](client-files.ko.md)를 사용하세요. 아래의 예전 도구 이름과 한도를 2.0.0 호출에 적용하지 마세요.

AI 제품 이름으로 전송 가능 여부를 판단하지 않습니다. 먼저 `get-client-capabilities`를 조회하고 [공통 에이전트 연결](agent-clients.ko.md)에서 현재 클라이언트의 파일 접근·로컬 실행·stdio·카드 지원에 맞는 경로를 선택합니다. 아래 첫 부분의 `openai/fileParams` 제한은 원격 `request-upload` 어댑터에만 적용하며, 로컬 CLI와 stdio 도구에는 적용하지 않습니다.

`request-upload`는 지원되는 클라이언트가 전달한 파일을 중계기에 임시 저장하고, 실측 크기와 SHA-256을 확정해 업로드 승인 대기에 등록합니다. 에이전트가 파일 선택 단계를 대신할 수 있지만 서버 경로에 반영하려면 소유자의 카드 또는 웹 승인이 필요합니다. 파일 실행과 ZIP 압축 해제는 하지 않습니다.

현재 구현은 ChatGPT의 공식 `openai/fileParams` 계약을 사용합니다. 필수 필드는 `download_url`·`file_id`, 선택 필드는 `mime_type`·`file_name`입니다. 실제 ChatGPT 파일 입력은 `upload-source-not-configured`와 공급자 hostname 반환까지 도달했지만 공급자 파일 가져오기·승인·SSH 왕복은 아직 확인되지 않았습니다. [공식 파일 입력 계약](https://developers.openai.com/plugins/reference#file-apis)

실제 원격 Claude 시험에서는 `file_uuid`와 빈 `download_url`을 보내 입력 검증에 실패했습니다. `file_uuid`를 다운로드 주소로 바꾸거나 Anthropic Files API의 `file_id`로 간주하지 않습니다. 같은 Claude 샌드박스의 대상 HTTPS 연결은 proxy CONNECT 403으로 차단됐습니다. 이 호스트 파일 입력 경로는 제공하지 않습니다. 로컬 파일 접근·명령 실행 권한이 있는 에이전트는 아래 CLI를, 로컬 stdio MCP 클라이언트는 파일 ID 도구를, 둘 다 없는 환경은 소유자의 파일 선택 카드를 사용합니다.

Claude Team·Enterprise의 조직 소유자는 `Organization settings > Capabilities`에서 코드 실행의 특정 도메인 접근을 설정할 수 있습니다. 개인 Free·Pro·Max에서 임의 도메인 추가가 가능하다고 보장하지 않습니다. MCP 연결 성공은 샌드박스 egress 허용을 뜻하지 않습니다. 도메인 접근과 실제 원본 바이트 전송이 별도로 입증되기 전에는 샌드박스 push 경로를 지원으로 표시하지 않습니다. [Claude 파일 생성과 네트워크 설정](https://support.claude.com/en/articles/12111783-create-and-edit-files-with-claude)

## 첫 연결

1. 설치한 후보의 파일 검증을 마친 뒤 Cloudflare Portal의 서버 기능을 동기화하고 ChatGPT 연결의 도구를 새로고침합니다.
2. ChatGPT에서 파일을 만들거나 첨부하고, “이 파일을 `request-upload`로 `/home/mcpops/reviewed-script.py`에 업로드 승인 요청해 줘”라고 요청합니다. 클라이언트가 파일 참조를 전달해야 하며, 임의 URL이나 쿠키를 직접 입력하지 않습니다.
3. 초기 허용 목록은 비어 있습니다. 이때 `upload-source-not-configured`와 파일 제공자의 hostname만 반환하며, 파일을 가져오거나 승인 요청을 만들지 않습니다. hostname이 실제 파일 제공자의 주소인지 관리자가 확인합니다. 서명된 전체 URL은 채팅이나 로그에 복사하지 않습니다.
4. 네이티브 서버에서는 `/etc/opermand/opermand.env`를 백업하고 관리자 화면에서 유지보수를 예약한 뒤, 확인된 **정확한 hostname 또는 앞에 `*.`가 붙은 domain 패턴**을 `BRIDGE_UPLOAD_SOURCE_HOSTS`에 설정한다. 예를 들어 `files.example.test,*.downloads.example.test`처럼 한 목록에 쉼표로 구분해 함께 입력할 수 있다. 이 주소들은 가상 예시이며 빈 입력은 이 경로를 비활성화한다. 기존 시크릿·SSH 키·인증 설정을 보존한 채 `opermand` 서비스를 재시작한다. 대기 요청·실행·전송이 있으면 먼저 끝내거나 거부해야 한다.

앞에 `*.`가 붙은 패턴은 한 단계 이상의 모든 깊이 하위 도메인에 일치하고 기준 domain 자체는 제외합니다. `*.example.com`은 `a.example.com`과 `a.b.example.com`에 일치하지만 `example.com`이나 `badexample.com`에는 일치하지 않습니다. 점 경계를 기준으로 비교하며, 단독 `*`, 다른 위치의 wildcard, URL·IP 주소·포트는 거부합니다. 관리자가 wildcard를 선택하면 포함되는 모든 하위 호스트를 신뢰 범위로 정하는 것입니다. 그 범위를 확인한 뒤 설정하고, 공유 CDN을 넓게 허용하는 패턴을 자동 권장하거나 미리 등록된 값으로 간주하지 않습니다.

5. 같은 파일을 새 파일 입력으로 다시 전달합니다. 성공 응답의 상태는 `pending`입니다. 카드에서 파일명·크기·SHA-256·목적지·덮어쓰기·sudo 설정을 확인한 뒤 승인합니다. 내려받은 파일과 원본의 해시까지 비교해야 왕복 시험이 완료됩니다.

`chatgpt.com/api/library/.../download` 같은 로그인용 원본 링크만으로는 이 기능을 대신할 수 없습니다. 클라이언트가 인증된 임시 파일 입력을 전달하지 못하거나 Library 다운로드 자체가 실패하면 업로드 완료로 보고하지 않습니다. 쿠키 전달, 임의 주소 허용, 파일 바이트를 대화에 붙이는 방법으로 우회하지 않습니다.

## 로컬 CLI에서 PC 파일 전송 (현행 3.x+/4.x: `opermand-client.jar`)

과거 1.x/2.x의 Node 기반 CLI는 Java 25 배포본 `opermand-client.jar`로 통합되었다. PC 파일 직접 업로드(`upload`), 서버 상태 확인(`status`), 환경 점검(`doctor`), 완료 감시(`watch`, `daemon`, `ack`)는 [PC 파일 전송 클라이언트 안내](client-files.ko.md)와 [클라이언트 설치 안내](client-install.ko.md)를 따르세요.

```powershell
$clientJar = 'C:\tools\opermand-client.jar'
java -jar $clientJar --origin 'https://approve.example.test' --cloudflared 'C:\tools\cloudflared.exe' doctor
java -jar $clientJar --origin 'https://approve.example.test' --cloudflared 'C:\tools\cloudflared.exe' upload --file 'C:\work\original.bin' --operation-key 'upload-key-0001'
java -jar $clientJar --origin 'https://approve.example.test' --cloudflared 'C:\tools\cloudflared.exe' status '12345678-1234-4234-8234-123456789abc'
```

토큰은 `--token-file`, `--token-stdin`, `OPERMAND_DEVICE_TOKEN` 또는 `cloudflared access token`으로 전달하며 명령 인수나 로그에 직접 노출하지 않습니다.

## 파일 API의 대상 버전 결속

관리자 파일 API에서 특정 대상 버전에 결속하려면 `/api/targets`의 해당 대상 `revision`을 확인하고, 업로드 시작 또는 다운로드 요청에 명시적인 `target`과 `expectedTargetRevision`을 함께 보냅니다. 버전이 다르거나 대상이 비활성화됐으면 새 파일 할당이나 요청 생성 전에 거절합니다. 이 값은 순서를 비교하는 번호가 아닌 같은 설정인지 확인하는 해시입니다.

이 방식으로 생성한 파일 작업은 서버가 확인한 대상 정보를 전송 데이터와 승인 대상에 함께 보관합니다. 대상 정보가 달라진 업로드나 다운로드 티켓은 거절하며, 기존 단일 서버 모드에서도 같은 검사를 적용합니다. 이 옵션을 보내지 않은 기존 전송과 명령은 기존 동작을 유지합니다. 서버 파일 준비와 PC 저장 완료는 별개이며, 로컬 MCP의 파일 선택·재시작 후 중복 방지와 실제 Claude 전송 검증은 후속 단계입니다.

## CLI 명령 실행 결과 읽기

원격 작업의 상태·출력 조회는 원격 MCP `observe` (`includeOutput=true`) 또는 관리자 UI 이력 화면을 사용합니다.

## 한도와 취소

- 파일 하나당 최대 64 MiB, 중계기 총량은 기본 512 MiB입니다. 가져오기 하나가 시작 전에 최대 파일 크기를 예약하고, 완료 후 실측 크기만 유지합니다. 외부 가져오기는 최대 두 개까지 동시에 처리합니다.
- HTTPS/443, 설정한 exact 이름 또는 앞에 wildcard가 붙은 패턴과 일치하는 hostname, 공개 DNS 주소만 사용합니다. TLS는 요청한 hostname을 계속 검증합니다. 모든 DNS 응답을 검사하고 검증한 IP에 연결을 고정합니다. redirect와 압축 응답은 거부합니다.
- 기본 전체 가져오기 제한은 60초, 유휴 제한은 15초입니다. 연결 종료·서비스 종료·오류·한도 초과 시 임시 파일과 예약 용량을 정리합니다. OS가 이미 시작한 DNS 조회 자체는 취소하지 못하지만 늦은 DNS 결과로 연결하지 않습니다.
- 이 서버는 stateless MCP를 사용하므로 별도 POST로 들어오는 논리적 취소 알림이 실행 중 요청을 찾는다고 보장하지 않습니다. 실제 HTTP 연결 종료, 서비스 종료와 시간 제한은 별도로 적용합니다.
- 승인 대기는 생성 시점부터 1시간입니다. 자동화 OFF의 메모리 큐와 ON의 명령 저널 모두 같은 만료를 사용하며, 업로드 도중 staging 제한시간은 기존 10분입니다. 재시작한 요청을 자동 복원하거나 다시 실행하지 않습니다.

## Docker 설정

컨테이너에서도 같은 `BRIDGE_UPLOAD_SOURCE_HOSTS` 설정을 읽으며 기본값은 비어 있습니다. 관리자가 보호된 `/etc/opermand/docker-secrets.env`를 백업하고 같은 쉼표 구분 목록에 확인한 정확한 hostname 또는 앞에 wildcard가 붙은 패턴을 설정한 뒤, 기존 유지보수·Compose 업데이트 절차로 컨테이너를 다시 생성합니다. 컨테이너에 Docker socket이나 추가 권한을 주지 않습니다.

exact 목록만 지원하는 이전 버전으로 복원하기 전에는 wildcard를 확인된 정확한 hostname으로 바꾸거나 해당 버전에 맞는 보호된 설정 백업을 복원합니다. `BRIDGE_UPLOAD_SOURCE_HOSTS` 키를 해석하는 이전 버전도 wildcard 값은 거부할 수 있습니다. 키 자체를 모르는 이미지로 돌아갈 때도 호환되는 보호된 설정 백업을 복원합니다. 네이티브 전용 설정 스크립트를 실행해 Docker 서비스를 변경하지 않습니다.

## 검증 범위

로컬 시험은 파일 입력 스키마, 네트워크 정책, 실제 HTTPS 가져오기, 임시 파일 정리, 승인 전 실행 없음과 승인 후 한 번 실행을 구분해 확인합니다. 실제 플랫폼 임시 주소·Library·Portal 메타데이터 전달과 각 클라이언트의 사용자 승인·파일 저장은 해당 환경에서 성공한 근거가 있어야 완료로 기록합니다. 모의 네트워크 시험이나 공개 문서 다운로드를 플랫폼 파일 업로드 성공으로 표현하지 않습니다.


## 현행 PC 파일 클라이언트 참조

구형 1.x/2.x 로컬 stdio 래퍼 스크립트는 제거되었으며, 현행 3.x/4.x 파일 스테이징 및 완료 감시는 [PC 파일 전송 클라이언트 안내](client-files.ko.md)에 문서화된 `opermand-client.jar`와 원격 MCP `files` 계약을 사용합니다.
