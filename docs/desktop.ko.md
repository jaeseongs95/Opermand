# 실제 GUI 데스크톱

[English](desktop.md) | **한국어** · [README](../README.ko.md)

사용 주체는 에이전트다. `targets`의 `gui`를 확인한 뒤 `desktop-open` → `desktop-observe` → `desktop-input` → 결과 재관측 → `desktop-close` 순서로 사용한다. 실제 PNG 이미지와 같은 프레임의 metadata를 반환한다. 사용자가 PC의 RDP 창을 유지하거나 별도 GUI 서비스를 활성화할 필요는 없다. 클라이언트 벤더를 권한 판단에 사용하지 않는다.

## 준비 조건

- 관리자 소유 대상 설정의 `desktop.enabled:true`와 backend를 선택한다. 기본값은 비활성이다. 현재 agent 실행은 해당 대상의 테스트 서버 우회 정책과 비밀 설정으로 권한을 확인하며, 관리자 호출은 인증된 owner 권한을 사용한다.
- `opermand-desktop`의 운영 원격 데스크톱은 순수 Java RFB 3.8 클라이언트(`io.xpipe:vernacular`)만 사용하며, 인증된 SSH `direct-tcpip` 위에서 원격 Linux `xvnc` 관리 세션과 기존 루프백 `rfb` 세션을 지원한다.
- Linux `xvnc`: 대상 SSH 계정으로 전용 Xvnc·Openbox·xterm과 수명 관리 helper를 시작한다. Python3, TigerVNC, Openbox, xterm과 X11 도구가 필요하다. 별도 X11 세션이며 기존 Wayland 화면 공유 기능은 아니다.
- Windows `rdp`(선택적·보류): [`native/freerdp-input/`](../native/freerdp-input/README.ko.md)의 전용 FreeRDP 네이티브 입력 경계는 3.0 이후 보류된 Windows RDP 후속 작업을 위한 선택적 참조 빌더로 보관하며 기본 JAR·Debian·RPM·Windows 배포판에는 포함되지 않는다. 해당 보류 중계 설계를 별도로 빌드해 사용할 때 Linux 호스트에서 전용 Xvnc와 전용 FreeRDP 클라이언트를 실행해 기존 pinned SSH로 대상 Windows 호스트의 `127.0.0.1:3389`에 접속하며, Windows RDP 지원과 정상 GUI 로그온 자격이 필요하다(SSH 공개키가 GUI 로그온을 대체하지 않는다).
- 선택적·보류 Windows `rdp` 참조 런타임을 사용할 때는 실행 파일·라이브러리의 manifest와 해시, 고정 upstream·패치와 입력 프로토콜을 확인하며 시스템에 설치된 다른 FreeRDP로 대체하지 않는다. 네이티브 산출물이 없거나 맞지 않으면 원인을 구분한 `DESKTOP_RDP_NATIVE_*` 진단을 반환한다.
- 해당 보류 Windows `rdp` 백엔드에서 RDP 자격은 기존 비밀 저장소의 `credentialRef`로 읽는다. 저장값은 `{"username":"...","domain":"","password":"..."}` JSON이다. 모델·일반 로그·argv·환경변수에 넣지 않고 비공개 stdin으로 전달한다. RDP TLS는 유지하며 서버 식별은 실제 검증한 같은 호스트의 pinned SSH에 위임한다. 일반 네트워크 RDP로 전환하지 않는다.
- `rfb`는 순수 Java RFB 3.8로 기존 세션을 공유한다. 대상 loopback의 RFB3.8/None security가 필요하다. 같은 OS의 다른 로컬 사용자를 인증하지 않으므로 신뢰된 대상에서만 사용한다. OS 로그인·SAS·UAC를 자동 우회하거나 기존 세션을 생성·로그아웃하지 않는다.

대상별 설정 예:

```json
{"enabled":true,"backend":"xvnc","width":1280,"height":720}
```

```json
{"enabled":true,"backend":"rdp","credentialRef":"secret://local-file/windows-gui"}
```

```json
{"enabled":true,"backend":"rfb","port":5901}
```

기본 Opermand 배포판에서는 `xvnc`와 `rfb`가 `opermand-desktop`의 순수 Java RFB 3.8 클라이언트로 동작하며, `rdp`는 보류된 선택적 `native/freerdp-input/` 참조 경로에만 해당한다. 관리 backend의 포트·실행 명령은 제품이 정한다. `configured`는 실제 로그온 성공을 뜻하지 않고 `backend_unavailable`은 필요한 네이티브 기능이 없다는 뜻이다. Windows 세션 결속을 확인하기 전에는 `desktop_ready`로 광고하지 않는다. 같은 Windows 계정의 재접속은 기존 사람 세션에 영향을 줄 수 있으므로 전용 시험 계정·서버를 사용한다.

### Windows 입력과 결과 확인

아래 프로토콜은 기본 JAR·Debian·RPM·Windows 릴리즈에 포함되지 않는 선택적·보류 Windows `rdp` 참조 경계([`native/freerdp-input/`](../native/freerdp-input/README.ko.md))를 설명하며, 운영 `opermand-desktop` 세션은 순수 Java RFB 3.8 클라이언트만 사용한다. 화면은 RFB로 관측하고 텍스트·키·포인터·release·close는 인증 stdin과 분리된 단일 네이티브 입력 채널로 보낸다. 숫자 필드는 BE로 직렬화하고 UTF-8을 UTF-16으로 엄격히 변환한다. ASCII·한글·surrogate pair를 보존하며 LF와 Tab은 각각 Return·Tab 입력으로 보낸다. NUL·CR·나머지 제어 문자와 modifier를 누른 상태의 텍스트는 전송 전에 거부한다. 클립보드는 사용하지 않는다.

네이티브 ACK의 `nativeSend`는 호출 순서와 전송 결과를 확인한 것이며 Windows 앱의 문자 소비나 파일 저장 성공을 뜻하지 않는다. 입력 후 화면이나 앱 결과를 다시 관측한다. 부분 실패·ACK 유실은 결과 불명으로 보존하고 자동 재전송하지 않는다. 정상 close는 native release·detach 확인 뒤 소유한 중계기 프로세스를 정리한다. 입력 detach와 프로세스 정리 결과는 구분하며 Windows 계정에서 로그아웃하지 않는다.

### Windows 전용 계정 준비 조건

관리형 Windows RDP 대상에는 관리자 그룹이나 자동 로그온, 기존 사용자 세션이 아닌 전용 저권한 `Remote Desktop Users` 계정을 구성하고, 자격 증명은 `opermand-store`의 쓰기 전용 암호화 보관소 또는 외부 비밀 참조(`{"username":"...","domain":"","password":"..."}`)로 관리하세요. 비밀번호는 비공개 stdin으로만 전달하며 argv·환경변수·일반 로그에 남기지 않습니다.

TigerVNC의 [공식 Xvnc 문서](https://tigervnc.org/doc/Xvnc.html)는 `-localhost`, `-rfbport`, `-SecurityTypes`, `-geometry`를 설명합니다. 설치된 실행 파일·데스크톱 환경·DISPLAY·X 인증 구성은 운영 환경에서 별도로 확인해야 합니다.

## 서비스 계약 (`opermand-desktop`)

Java `opermand-desktop` 모듈은 인증된 SSH `direct-tcpip` 루프백 채널(`127.0.0.1`)을 통해 소유자·대상 revision·epoch에 결속된 배타적 lease를 관리합니다. 채널을 닫아도 공유 SSH 연결은 종료하지 않으며, SSH 풀은 활성 포워딩 채널을 자원으로 추적합니다.

## RFB 라이브러리 거버넌스 (`io.xpipe:vernacular`)

`opermand-desktop`은 유지보수되는 포크 라이브러리 `io.xpipe:vernacular:1.21`(MIT, `AGPL-3.0-or-later` 호환)을 데스크톱 RFB 어댑터 내부에만 캡슐화해 사용합니다.

- **전송 및 보안 협상 통제**: 모든 RFB 트래픽은 외부 VNC 포트를 노출하지 않고 인증된 SSH `direct-tcpip` 루프백 터널(`127.0.0.1`) 안에서만 흐릅니다. 비신뢰 세션에서 의도치 않은 보안 타입 다운그레이드가 발생하지 않도록 fail-closed로 검증합니다.
- **자원 및 메모리 할당 상한**: `ServerInit` 및 수신 프레임버퍼 크기를 엄격히 제한해(최대 `4,194,304` 픽셀, 수신 청크 상한, 클립보드 폐기, 핸드셰이크/`observe` 타임아웃) 비정상 프레임에 의한 OOM·정수 오버플로를 차단합니다.
- **모니터링 및 대체 기준**: 릴리즈 주기마다 의존성 보안 권고와 Gradle SCA 검사를 추적합니다. 차단급 CVE에 대한 업스트림 패치가 지연되거나 RFB 인코딩 확장이 필요한 경우 기존 데스크톱 어댑터 인터페이스 뒤에서 독립된 경량 RFB 프레임 디코더로 교체합니다.

`targets.gui.openRequest`의 서버 발급 `requestKey`를 `desktop-open`에 전달한다. 응답을 잃으면 같은 키로 같은 세션을 회수하며 새 세션을 만들지 않는다. 키의 만료·서버 재시작 뒤에는 명시적으로 거부한다. 만료된 복구 기록은 임시 수용량에서 제거되므로 누적 사용 횟수 제한은 없다.

| 메서드 | 입력 | 주요 결과 |
| --- | --- | --- |
| `open` | binding | `sessionId`, binding, TTL, `kind: desktop` |
| `observe` | `ownerId, sessionId, epoch` | PNG `data` base64, `frameId`, 물리 `width/height`, `geometryRevision`, `nextInputSequence` |
| `input` | 동일 identity + `frameId, geometryRevision, sequence, requestKey, actions` | `state: sent`, 입력 sequence·requestKey |
| `close` | 동일 identity | `closed`, `releaseSent`, `logout: false`, 선택적 `cleanupError` |

동일 lease에서 입력 sequence는 1부터 1씩 증가한다. requestKey는 요청별로 새 ASCII 식별자(1~128자)를 사용한다. 최신 sequence의 같은 key·payload 재조회는 저장된 영수증을 반환하고 입력을 재전송하지 않는다. 같은 sequence의 다른 payload·key와 건너뛴 sequence는 거절한다. 이전 sequence 전체 기록은 보관하지 않는다. transport 실패 후 불명확한 입력을 자동 재시도하지 않고 lease를 닫는다. `sent`는 RFB 채널에 전송한 상태이며 원격 앱의 처리 완료 증거가 아니다. 결과 화면을 다시 관측한다.

actions는 `{type:'key',keysym,down}`, `{type:'pointer',x,y,buttons}`, `{type:'text',text}`다. key는 X11 keysym이며 pointer 버튼 bitmask는 RFB 정의를 따른다. 좌표는 `coordinateSpace: physical-pixels`의 framebuffer 픽셀이다. UI는 CSS 위치에 framebuffer/표시크기 비율을 적용하며 devicePixelRatio를 중복 적용하지 않는다. 최근 관측 frame은 연속 입력에 재사용할 수 있다. 입력 직전 화면을 다시 읽고 geometry가 달라졌으면 `DESKTOP_STALE_FRAME`으로 거절한다. 새 관측 후 새 frame과 geometry를 사용한다.

서버 구성은 시작 시 `maxConcurrency`를 전체·owner별 GUI lease 한도로 주입한다. GUI lease는 명령 worker와 별도 자원이며 pending open도 예약에 포함한다. Linux 전용 화면은 분리되지만 같은 기존 RFB 화면과 Windows 호스트의 RDP는 동시에 공유하지 않는다. lease 최대 수명은 15분, idle TTL은 2분이다. 같은 lease의 I/O는 직렬화하며 pending 요청은 16개까지만 받는다. 다른 owner에게 desktop이나 화면을 재할당하지 않는다.

close·TTL은 보유 key/button 해제를 전송한다. RFB는 기존 세션을 보존하고 Linux managed backend는 자신이 생성·관리하는 자손의 종료를 확인한다. 외부 사용자 서비스까지 회수한다고 보장하지 않는다. Windows 연결 해제는 OS 로그오프가 아니다. 정리 관측이 부족하면 `unknown`으로 보고한다. `releaseSent:true`는 해제 이벤트 전송 여부이며 OS 적용 보장이 아니다. `onClose`로 TTL 정리 영수증도 수집할 수 있다.

서버의 앱 logout 경로에서는 인증된 principal의 `closeOwner(ownerId)`를 호출해 open 응답 유실로 클라이언트가 ID를 모르는 lease도 정리한다. 이 메서드는 해당 owner만 닫고 다른 owner의 GUI를 유지한다. 앱 전체 종료용 `closeAll()`과 구분한다. 브라우저 비정상 종료·네트워크 단절로 logout이 도착하지 않으면 idle TTL이 정리한다.

## 설치와 native 중계 ABI

표준 Opermand 배포판(JAR·Debian·RPM·Windows 패키지)은 `opermand-desktop`의 순수 Java RFB 3.8 데스크톱 클라이언트만 포함하며 일반 설치 과정에서 `native/freerdp-input/`을 동봉하거나 빌드하지 않습니다. [`native/freerdp-input/`](../native/freerdp-input/README.ko.md)의 선택적·보류 네이티브 FreeRDP 참조 빌더는 일반 Ubuntu 22.04/24.04 서버 설치 범위보다 좁은 ABI 범위를 가집니다. 이 참조 번들은 격리된 Ubuntu 24.04 x86_64 컨테이너에서 빌드·검증했으며 glibc/OpenSSL3/ICU74와 X11 공유 라이브러리를 요구하므로 Ubuntu 22.04에서의 실행 호환성은 보장하지 않습니다. Linux ARM64에서는 번들 준비를 건너뛰며 해당 선택적 네이티브 GUI 기능은 unavailable로 남습니다. 핵심 서버·RFB 3.8 데스크톱·CLI 기능은 이 선택적 기능 때문에 중단하지 않습니다.

보류된 네이티브 참조 번들을 격리 컨테이너에서 명시적으로 빌드할 때는 `native/freerdp-input/build_freerdp_input.py`가 고정 upstream 소스·해시·패치를 검증해 번들을 생성합니다([외부 프로그램](external-programs.ko.md)). 번들 무결성 실패 시 준비가 중단되며, 네이티브 ABI나 화면 전제 조건이 없으면 무관한 기능을 중단하지 않고 typed unavailable 진단 상태를 반환합니다.

## 자원 상한과 검증

기본·최대 framebuffer는 4,194,304픽셀이다. 수신 wire buffer는 `maxPixels * 8 + 65536`바이트·8,192 chunk 이내이며 한 observe의 raw rectangle 합은 `maxPixels * 2`픽셀 이내다. rectangle 좌표, desktop 이름 4KiB, clipboard 64KiB, 메시지 256개, rectangle 4,096개를 검사한다. handshake와 observe는 각각 기본 10초 기한을 갖는다. PNG 생성 시 framebuffer·수신 buffer 외에 scanline·압축·base64 사본이 생기므로 GUI quota를 메모리에 맞게 정한다.

RFB 세부는 [RFC 6143](https://www.rfc-editor.org/rfc/rfc6143.html)의 Raw encoding, DesktopSize, KeyEvent, PointerEvent를 따른다. clipboard는 전달하지 않고 수신 길이를 제한해 버린다. 화면·입력 원문·VNC server name·비밀을 로그로 남기지 않는다.

데스크톱 단위·통합 검증은 Gradle(`./gradlew --no-daemon :opermand-desktop:test :opermand-server:test`)로 실행합니다. 실제 RFB/Xvnc 데스크톱 대상(및 선택적·보류 RDP 중계를 별도로 검증하는 경우 Windows 대상)에서는 PNG 수신, 비민감 창 키·포인터 입력, 화면 변경, 해상도 변경 후 이전 geometry 거절, graceful close·TTL·연결 단절 시 held input 해제를 별도로 확인해야 합니다. mock 시험과 구문 검사만으로 실제 양 OS GUI 지원 완료를 보고하지 마세요.
