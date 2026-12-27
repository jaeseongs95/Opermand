# FreeRDP 전용 입력 경계

[English](README.md) | **한국어**

> **유지 상태:** 3.0 이후 보류된 Windows RDP 후속 도입을 위해 보관하는 선택적 격리 네이티브 참조·빌더입니다. 표준 JAR·Debian·RPM·Windows Opermand 릴리즈에는 포함되지 않으며, 현행 운영 원격 데스크톱 세션은 `opermand-desktop`의 순수 Java RFB 3.8 전송을 사용합니다.

FreeRDP 3.32.2 업스트림 `97eff6ddfbbfaa8e42a126d362686bd001ff8bdc`의 X11 클라이언트만 패치합니다. 공개 FreeRDP/WinPR ABI와 RDP 와이어 형식은 변경하지 않습니다. 표준 X11 동작은 그대로 유지되며, `/opermand-input-fd:<n>` 모드에서만 렌더링과 `MappingNotify`를 유지한 채 X11 키·포인터·포커스 동기화를 차단합니다. 클립보드 리다이렉션과 자동 재연결은 비활성화됩니다.

`agni.c`는 별도 입력 스레드나 로컬 리스너를 생성하지 않고 RDP 메인 루프에서만 실행됩니다. 상속된 `AF_UNIX` `SOCK_STREAM` 파일 디스크립터는 논블로킹 및 `FD_CLOEXEC`로 설정되며, 페이로드를 실행 전에 완전히 검증한 뒤 턴당 최대 32개의 네이티브 호출을 디스패치합니다. 프레임/ACK 기한은 5초, 배치 디스패치 기한은 10초입니다. 관리 모드에서 메인 루프는 최소 10ms마다 제어 채널을 폴링합니다. EOF 또는 취소 시 미전송 입력을 폐기하고, 소유 중인 눌린 키/버튼만 최선 노력으로 해제하며 OS 세션은 로그아웃하지 않습니다.

ACK 범위는 **nativeSend**입니다. 세션 상태, `SuspendInput`, 연결 해제 여부, 필수 콜백, 협상된 유니코드/포인터 기능을 확인한 뒤 건너뛴 경로에서 `TRUE`를 반환하는 일반 래퍼 헬퍼에 의존하지 않고 실제 네이티브 콜백 결과만 집계합니다. `TRUE`는 Windows 애플리케이션의 문자 소비를 증명하지 않으며, `FALSE`는 불확실한 결과를 보고하고 자동 재전송하지 않습니다.

## 고정 와이어 v1

모든 정수 필드는 메모리 구조체 직접 직렬화 없이 부호 없는 빅엔디안으로 인코딩됩니다.

| 헤더 오프셋 | 형식 | 의미 |
| --- | --- | --- |
| 0 | 4B | `AGNI` |
| 4 | U8 | 버전 `1` |
| 5 | U8 | `1` HELLO / `2` INPUT / `3` ACK / `4` CLOSE |
| 6 | U16 | 플래그 `0` |
| 8 | U32 | 본문 바이트 길이, 최대 `9856` |
| 12 | U64 | `HELLO` `0`, `INPUT`/`CLOSE`는 `1`부터 단조 증가, `ACK`는 요청 시퀀스 반영 |

디스크립터당 동시에 처리 중인 `INPUT`은 하나만 허용되며, 중복·시퀀스 공백·래핑 발생 시 정상 종료합니다. ACK가 누락되면 재전송 없이 `unknown`으로 종료합니다.

- **HELLO (88바이트)**: capabilities `U32=0x1f`, maxPayload `U32=9856`, maxActions `U16=128`, maxHeld `U16=256`, maxTextUnits `U32=2048`, maxPublicCost `U32=4096`, maxNativeCalls `U32=9344`, scope `U8=1 + reserved3`, 버전 `(3, 32, 2) + reservedU16`, 업스트림 SHA-1 (`20B`), 패치 SHA-256 (`32B`).
- **INPUT (1..128 TLV)**: `type:U8 / flags:U8=0 / reserved:U16=0 / valueLength:U32`. type `1` `TEXT`(엄격 UTF-8, `1..6144B` / `1..2048` UTF-16 단위), type `2` `KEY`(`keysym:U32 + down:U8`), type `3` `POINTER`(`x:U16 + y:U16 + RFB buttons:U8`), type `4` 내부 `RELEASE`(`0x01`)를 지원합니다. `TEXT`는 한글과 서로게이트 쌍을 보존하고 LF/Tab을 Return/Tab down/up으로 매핑하며, NUL/CR/제어 문자(`error=19`)와 수정자 키 눌림 상태의 텍스트(`error=14`), 미협상 수평 휠(`error=9`)을 거부합니다.
- **ACK (24바이트)**: `status:U8`(`0=native`, `1=notStarted`, `2=partialUnknown`), `scope:U8=1`, `error:U16`, `callsSucceeded:U32`, `callsAttempted:U32`, `actionIndex:U16`, `elementIndex:U16`, `phase:U8`, `resultFlags:U8`, `ownedHeldKeys:U16`, `ownedButtons:U8`, `reserved3`.

## 격리 빌드 및 런타임 번들

네이티브 컨테이너 빌드는 호스트 전역에 설치하지 않고 격리된 빌드 환경에서만 실행합니다:

```sh
docker build -t opermand-freerdp-input-build -f native/freerdp-input/Dockerfile .
docker run --rm --cpus=1 --memory=2g --pids-limit=512 \
  --mount type=bind,src="$PWD",dst=/repo,readonly \
  --mount type=bind,src="$OUT",dst=/work \
  opermand-freerdp-input-build --output /work/result
```

빌드 스크립트(`native/freerdp-input/build_freerdp_input.py`)는 고정된 업스트림 아카이브를 다운로드해 SHA-256을 검증하고, `apply_patch.py`를 적용한 뒤 `agni_build.h`에 패치 다이제스트를 내장합니다. 이어서 CMake/Ninja로 `xfreerdp`와 ASan/UBSan 프로토콜 하네스(`-Wall -Wextra -Werror`)를 컴파일하고, 심볼릭 링크 없이 전용 `lib/` 라이브러리를 평탄화해 `runtime/manifest.json`(`portal.freerdp-native.v1`)을 생성합니다. `/opermand-input-capabilities`는 `DISPLAY` 없이 프로토콜 식별자, 업스트림 커밋, 패치 다이제스트를 출력합니다.
