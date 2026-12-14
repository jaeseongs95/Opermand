# Native 입력 패치 및 번들 검증 Summary

[English](BUILD-RESULT.md) · [README](README.ko.md)

이 문서는 FreeRDP `3.32.2` (`97eff6ddfbbfaa8e42a126d362686bd001ff8bdc`) 대상 X11 전용 입력 패치(`AGNI`) 및 패키징 스크립트의 고정 참조값과 검증 경계를 요약합니다. 호스트 전역 라이브러리 교체나 Windows 로그오프는 수행하지 않습니다.

| 항목 | 고정 참조값 |
| --- | --- |
| Upstream 버전 / 커밋 | FreeRDP `3.32.2` / `97eff6ddfbbfaa8e42a126d362686bd001ff8bdc` |
| Upstream 아카이브 SHA-256 | `e99ebb8bbdd2608fd54fcc8b15c510f89dbc05b166c48339d1b1edea0b30f3c8` |
| 패치 SHA-256 (`freerdp-input.patch`) | `04948b54d87f8d252031c635e1d65ce543dc3b9bf64aeba74bda0fb74406ab94` |
| 프로토콜 증명 red 영수증 LF SHA-256 (`proof/red.json`) | `c14e3ddc217cd88002162a384d63f3202b8dc6917802b5721e33d8f23261d8ff` |
| 프로토콜 증명 green 영수증 LF SHA-256 (`proof/green.json`) | `935a2a72f6d91f8761fad8b53276d492323923c9d8f2d2222443b04c148cfe8e` |
| 프로토콜 테스트 증명 LF SHA-256 (`engineering-test-proof.json`) | `31057571dbbc48910540c47790282df1a2029c74ef0d2fe202b6f110caaa869d` |

## 빌드 및 패키징 계약

1. **격리 컨테이너 빌드**: `native/freerdp-input/Dockerfile`의 `python3 /repo/native/freerdp-input/build_freerdp_input.py` 엔트리포인트를 사용해 CPU/메모리 제한이 있는 Linux Ubuntu 24.04 x86_64 컨테이너에서 `cmake --build build --parallel 1 --target xfreerdp`로 빌드합니다.
2. **프로토콜 및 컴파일 경고 기준**: `agni.c`, `test_agni.c`는 `-std=c11 -O1 -g -Wall -Wextra -Werror -fsanitize=address,undefined`로 경고 억제 플래그 없이 컴파일·실행하며, `prove_protocol.py`로 바이트 순서 변이 검출을 검증합니다.
3. **번들 권한 및 심볼릭 링크 거부**: `native/freerdp-input/build_freerdp_input.py`의 `write_bundle`과 `native/freerdp-input/test_bundle.py`는 tar 메타데이터에서 모든 디렉터리를 `0755`, 일반 파일을 `0644`(또는 `runtime/manifest.json` 명시 모드)로 정규화하고 심볼릭 링크 및 NTFS 정션을 거부합니다.
4. **아카이브 구조 및 검증 한계**: 배포 아카이브 최상위는 `runtime/`(`bin/xfreerdp3`, private `lib/`, `licenses/`, `manifest.json`)과 `source/`(upstream 아카이브, 라이선스, 패치, 오버레이, 빌드 스크립트·옵션·로그)로 구성됩니다. 프로토콜 단위 검증은 실제 RDP 대상의 Windows 애플리케이션 문자 소비나 전체 OS 데스크톱 E2E 통합을 대체하지 않으므로, Linux x86_64 컨테이너 재빌드 및 실서버 통합 시험에서 별도로 검증합니다.
