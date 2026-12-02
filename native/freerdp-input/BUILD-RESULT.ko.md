# TEST native 입력 빌드 결과

2026-11-04, FreeRDP `3.32.1` / `bf217a504e54cc719880c228e82353382cd7d4fa`에 대한 X11 전용 패치를 TEST Ubuntu24.04 x86_64에서 빌드했다. 설치·전역 라이브러리 교체·Windows 로그오프는 수행하지 않았다.

| 항목 | 확인값 |
|---|---|
| patch SHA256 | `ee8819a551c955ad425d084a2b207e5f8ebda60276ab0849c9ba6f47ffb5e2ab` |
| 실행파일 SHA256 | `469a39e0421b5947c84a1d4602069d69c81a05517cb5053ae806bcb2e59e49d3` |
| vendor bundle SHA256 | `91ae43e00d67bbf7581950043b167232061857bae4a75b093a74b7702d01a578` |
| 압축 / 확장 일반파일 합계 | 17,694,051 / 29,078,654 bytes |
| runtime 일반파일 | manifest 제외 11개, 17,607,870 bytes |
| 원시 근거 archive SHA256 | `31bc7520b804c1d1db9bda2a41a57c3560ed7d8ba5dca032e74820a43863ae2b` |

전용 격리 빌드 컨테이너는 CPU1 / RAM2GiB / pids512로 제한했다. 최종 실행은 컨테이너 안에서 다음 명령으로 진행했고 빌드 종료 코드는 `0`이다.

```sh
python3 scripts/build-freerdp-input.py --archive /work/build-r1/upstream.tar.gz --output /work/build-r3
```

CMake/Ninja는 `cmake --build build --parallel 1 --target xfreerdp`를 실행했다. protocol runner는 GCC13의 ASan+UBSan과 `--wrap=send`를 사용하여 partial header/body, strict UTF8, BE oracle, short/EAGAIN ACK, native guards, callback FALSE, 순서, 소유 release, sequence/EOF와 noReplay를 검사했다. **110 cases PASS / exit0**이다. 같은 테스트를 격리 사본에서 BE writer→LE 변이로 실행한 red는 oracle assertion으로 **exit134**, 원본 green은 **exit0**이다. 계획·후보·동일 runner의 로컬 consistency 검사는 `CONSISTENT`이며 독립 감사는 아니다.

첫 빌드는 upstream의 XInput 설정과 `WITH_CHANNELS=OFF` 조합에서 `rdpClientContext.rdpei` 컴파일 오류로 exit1이었다. 원시 로그를 보존했고 client channels 활성화로 원인을 수정했다. r2와 최종 r3 빌드는 각각 exit0이다. 실패를 sanitizer PASS로 바꾸어 집계하지 않았다.

검증 호스트에서 DISPLAY·자격 없이 capability 프로브 옵션을 실행해 프로토콜 및 upstream/patch digest 일치를 확인했다(exit0). 호스트 `ldd`도 exit0이며 세 FreeRDP/WinPR family는 bundle private `lib/`를 사용하고 `not found`가 없었다. bundle의 모든 manifest size/SHA와 일반파일 조건을 검사했다. 전용 컨테이너는 `docker rm -f`로 정리했고 잔존 없음 상태를 확인했다.

빌드·검증 과정에서 생성된 원시 근거 archive와 candidate C 소스/테스트는 위 체크섬(SHA-256)으로 결속되어 있습니다.

배포 archive의 최상위는 `runtime/`와 `source/`다. `runtime/manifest.json`의 files는 runtime 상대 경로 `bin/`, `lib/`, `licenses/`의 일반파일만 나열하며 자신은 제외한다. SONAME은 일반파일로 복사했다. `source/`는 upstream archive, license, 적용 patch, overlay, build script/options/cache 및 compiler/packages/protocol 로그를 포함하며 별도 manifest 없이 outer archive SHA로 결속된다.

ACK는 native callback의 전송 결과일 뿐 Windows 앱의 소비를 증명하지 않는다. 실제 Windows의 긴 혼합 문자열 저장 SHA, 시스템키·포인터 순서 및 종료 통합시험은 이 작업에서 실행하지 않았으며 root 통합 검증 범위다. apt 저장소 snapshot은 고정하지 않아 bit-for-bit 재빌드를 주장하지 않는다.

## r4 archive 권한 수정

root의 실제 strict prepare에서 위 r3 archive의 `source/overlay` 디렉터리 한 개가 `0775`여서 `FREERDP_UNSAFE_ARCHIVE_MODE`로 거절됐다. r3의 protocol/build 통과가 archive guard 통과를 뜻하지 않는다. 실패 archive는 로컬 `evidence/repack-r4/old-91ae.tgz` 및 기존 TEST r3 경로에 보존했다.

`write_bundle`에서 tar metadata를 명시해 모든 디렉터리는 `0755`, source 일반파일과 runtime manifest는 `0644`, runtime 일반파일은 그 manifest mode를 사용한다. symlink는 따라가지 않고 거절한다. 새 TEST `python3 native/freerdp-input/test_bundle.py -v`는 source 디렉터리0775/파일0777 및 symlink 사례 2개를 통과했다(exit0).

기존 r3 build 산출물을 그대로 재포장해 새 bundle SHA256 `7154f69e580483763a38e9552ef5f872c037b6c8fe2c4c07f94e770b2886ba32`, 크기17,695,062 bytes를 얻었다. 40 entries 중 group/world writable mode는 0개다. binary SHA256 `469a39e0421b5947c84a1d4602069d69c81a05517cb5053ae806bcb2e59e49d3`와 patch SHA256 `ee8819a551c955ad425d084a2b207e5f8ebda60276ab0849c9ba6f47ffb5e2ab`는 직접 비교해 동일했다. 컴파일은 반복하지 않았다.

수정하지 않은 strict prepare 모듈을 사용해 이전 archive의 같은 오류를 재확인하고, 새 archive는 fixture pin을 새 SHA로 결속했다. `prepared`와 후속 `reused`, capability probe exit0을 확인했다. 첫 시도는 fixture 루트 디렉터리 권한이 umask로 0775가 되어 `FREERDP_UNSAFE_DIRECTORY`로 종료했으나, 테스트 fixture 디렉터리를 0755로 정렬한 뒤 재포장본 검사를 통과했으며 제품 guard는 완화하지 않았다.
