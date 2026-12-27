# RDP 상시 연결 없는 Windows GUI 인증 경로

[English](desktop-auth-state.md) | **한국어** · [README](../README.ko.md)

> 이 문서는 RFB 공유 화면 기반 owner 보조 인증 경로의 설계 기록입니다. 현행 Opermand 4.x(`opermand-desktop`)의 모든 운영 데스크톱 세션(Linux `xvnc` 및 `rfb`)은 고정 SSH 루프백 위의 순수 Java RFB 3.8 전송을 사용하며, `native/freerdp-input/`의 선택적 네이티브 FreeRDP 경계는 보류 상태로 표준 릴리즈에 포함되지 않습니다([데스크톱 가이드](desktop.ko.md) 참조). 사용자가 RDP 창을 열어 두거나 SAS 정책을 바꾸는 절차를 에이전트 GUI의 필수 조건으로 요구하지 않습니다.

기존 SSH→loopback RFB 전송에 owner 전용 일회성 입력과 Ctrl+Alt+Delete 요청을 연결했습니다. 실제 로그인·SAS·agent fixture 입력은 아직 실행하지 않았습니다. SSH 공개키 인증이 Windows 로그인을 대신한다고 주장하지 않으며, 자율 GUI 완료 판정도 아닙니다.

## 제품 경로

관리 포털에서 데스크톱을 열고 현재 화면이 선택한 Windows 서버의 잠금 또는 로그인 화면임을 확인합니다. 잠금화면에서는 이 확인만으로 Ctrl+Alt+Delete를 요청할 수 있으며 아직 없는 로그인 입력란 선택을 요구하지 않습니다. 로그인 화면이 나온 뒤 Windows 입력란을 직접 선택했다는 별도 확인을 체크하고 비밀번호 형식 입력란의 값을 한 번 보냅니다. 값은 전송 전에 화면에서 지웁니다. Enter는 자동 전송하지 않으며 화면 확인 후 직접 누릅니다. Ctrl+Alt+Delete 버튼도 같은 프레임·순서 검사를 거쳐 기존 RFB key event를 한 번 전송합니다. `sent`는 Windows의 SAS 수락이나 로그인 성공을 의미하지 않습니다. Windows 인증 패널은 Windows 대상으로 연 lease에만 표시하며 Linux GUI의 일반 관측·입력 경로는 유지합니다.

`/api/desktop/authenticate`는 기존 관리자 인증·Origin·owner/epoch/target revision·프레임·geometry·sequence 검사를 사용합니다. MCP 인증 도구는 추가하지 않습니다. 물리 리소스의 단일 lease 때문에 모델은 owner lease 화면을 가져갈 수 없습니다. 모델 lease를 먼저 닫으면 owner가 포털에서 열 수 있습니다. lease 종료는 OS 로그아웃이 아닙니다.

입력값을 파일·설정·작업·장부·감사 payload·브라우저 저장소에 넣지 않습니다. 최신 입력 영수증에는 값이나 값의 digest를 남기지 않고 인증 요청은 재전송하지 않습니다. 처리 후 요청 buffer를 덮고 객체의 값 참조를 제거합니다. JavaScript 문자열의 물리 메모리 즉시 소거까지 보장하지는 않습니다. 기존 포털 TLS 경로가 필요하며 프록시의 별도 요청 본문 기록 여부는 미확인입니다.

## 상태와 세션 결속의 한계

`desktop-status`와 lease 응답은 `transport_ready`, `auth_required`, `desktop_ready`, `capture_unavailable`를 구분합니다. 고정된 Windows 읽기 명령은 부팅 세대, console session ID, WTS 상태와 잠금만 조회합니다. 계정 이름·자격 파일·정책을 읽지 않습니다.

`osSessionId`는 관측한 console ID이며 RFB 캡처 세션이라는 뜻이 아닙니다. 현재 어댑터는 세션·display·입력 검증을 모두 false로 반환하므로 `desktop_ready`를 만들어 내지 않습니다. WTS 상태 generation이 바뀌면 과거 프레임을 폐기합니다. 이 검사는 WTS와 캡처의 원자적 결속이나 두 관측 사이의 전환 방지를 보장하지 않습니다. 관계없는 세션 변화도 프레임을 만료시킬 수 있습니다.

일반 로그인 화면은 모델도 볼 수 있습니다. 모든 조회 세션이 잠겼거나 세션이 없을 때 `auth_required`를 진단값으로 표시하며, console 잠금 하나로 다른 정상 세션을 인증 필요로 판단하지 않습니다. 미검증 WTS 정보나 조회 실패만으로 별개 RFB 화면의 기존 입력 경로를 차단하지 않습니다. 조회 실패는 `transport_ready`와 query blocker로 표시하며 캡처 실패라고 단정하지 않습니다.

## 검증 경계와 수동 확인 절차

자동화 테스트는 합성 전송 및 관리자 UI의 회귀 동작을 검증하며, 실제 Windows OS 로그인과 SAS 수락 여부는 실대상 호스트에서 별도로 확인해야 합니다.

1. Java 데스크톱·서버 테스트, Node 24 관리자 UI 단위 테스트, Playwright UI 테스트를 실행합니다:
   - `./gradlew --no-daemon :opermand-desktop:test :opermand-server:test`
   - `node --test java/opermand-web/src/test/js/*.mjs`
   - `./gradlew --no-daemon :opermand-server:uiPlaywrightTest`
2. `desktop.enabled: true`와 RFB 백엔드가 설정된 대상 호스트에서 전체 레지스트리를 읽지 않고 단일 SAS 정책 값과 RFB 서비스 계정·PID만 확인한 뒤, 입력 없이 잠금 화면을 먼저 관측합니다. 정책 허용과 실제 SAS 수락은 별개입니다.
3. 소유자가 화면 확인 → 필요한 SAS 1회 전송 → 일회성 자격 입력 → 직접 Enter → 일반 데스크톱 확인을 수행하며, 비밀은 모델·산출물에 노출하지 않습니다. 재부팅 후 인증은 기존 로그인 세션 유지와 구분합니다.
4. 소유자 lease를 닫은 뒤 에이전트가 새 lease를 열어 전후 프레임과 입력 결과를 확인합니다.

호스트 수준에서 별도로 판별해야 하는 항목은 secure desktop 캡처, RFB 서비스의 SAS 수락, 로그인 입력 수락, 인증 후 캡처 세션, 실제 session/display 결속입니다. 서로 다른 호스트 원인을 하나의 일반 오류로 묶지 않습니다.

공식 근거: [Microsoft SendSAS](https://learn.microsoft.com/en-us/windows/win32/api/sas/nf-sas-sendsas)는 서비스/uiAccess와 SAS 정책 조건을 설명합니다. [TightVNC Windows 서비스 설명](https://www.tightvnc.com/doc/win/TightVNC_for_Windows-Installation_and_Getting_Started.pdf)은 미로그인 접근과 Ctrl+Alt+Delete 정책을 다루지만 실제 2.8.90 설치의 성공 증거는 아닙니다. [Microsoft OpenSSH 키 인증 설명](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh_keymanagement)은 SSH 키 세션에 사용자 자격이 연결되지 않음을 설명합니다.
