# 기여 정책

[English](CONTRIBUTING.md) | **한국어**

## 외부 코드 기여 미수령

Opermand는 **AGPL-3.0-or-later**([LICENSE](LICENSE) 및 [ADDITIONAL-TERMS.ko.md](ADDITIONAL-TERMS.ko.md))로 공개 배포하며, 저작권자(**Jaeseong Song**)가 별도의 상용 라이선스도 제공합니다.

듀얼 라이선스를 위한 단독 저작권을 유지하기 위해 **이 저장소는 외부 pull request와 제3자 코드 기여를 받지 않으며**, 별도의 기여자 라이선스 계약(CLA)도 두지 않습니다. 사전 협의 없이 제출된 외부 pull request는 병합하지 않고 닫습니다.

## 환영하는 참여

- **버그 제보 및 기능 피드백**: [GitHub Issues](https://github.com/jaeseongs95/Opermand/issues)에 재현 절차, 실행 환경, 기대 동작과 실제 동작을 적어 제보해 주세요.
- **보안 취약점 신고**: 공개 이슈에 보안 결함을 올리지 마세요. [SECURITY.ko.md](SECURITY.ko.md)의 비공개 제보 절차를 따라 주세요.
- **AGPL-3.0-or-later 기반 포크**: [LICENSE](LICENSE)와 [ADDITIONAL-TERMS.ko.md](ADDITIONAL-TERMS.ko.md)(제7조 출처·수정·명칭 표시 및 제13조 대응 소스 제공 의무 포함)를 준수하는 범위에서 자유롭게 포크하고 수정해 사용할 수 있습니다.

## 유지관리자 검증 명령

유지관리자 변경 사항은 병합 전에 다음 명령으로 검증합니다.

```bash
cd java
./gradlew --no-daemon check checkDependencyLicenses :opermand-ssh:compileRealOpenSshJava
```

로컬 Playwright 브라우저 캐시를 사용하는 선택형 헤드리스 Chromium 관리자 UI 통합 테스트:

```bash
cd java
./gradlew --no-daemon :opermand-server:uiPlaywrightTest
```

## 의존성 검증 메타데이터

`java/gradle/verification-metadata.xml`은 서명을 검증하고, 빌드가 내려받는 모든 산출물(빌드 플러그인 클래스패스와 각 모듈의 컴파일·런타임·테스트 의존성)에 sha256 체크섬도 고정합니다. Gradle은 온라인 빌드에서 서명 파일을 다시 확인하는데, 그 요청이 하나라도 실패하면(예: Maven Central의 HTTP 429) 체크섬으로 산출물을 검증해 검증 실패로 빌드가 멈추지 않게 합니다. 의존성이나 Gradle 플러그인을 추가하거나 올릴 때는 CI가 돌리는 작업으로 체크섬을 갱신하고, 커밋 전에 새 값마다 저장소가 공개한 해시와 같은지 확인합니다.

```bash
cd java
./gradlew --no-daemon --write-verification-metadata sha256 check checkDependencyLicenses jacocoRootReport :opermand-server:bootJar :opermand-client:bootJar :opermand-migrate:bootJar
```
