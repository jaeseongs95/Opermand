# 브라우저 호환성 검사

[English](browser-testing.md) | **한국어** · [README](../README.ko.md)

Java Playwright 통합 테스트(`:opermand-server:uiPlaywrightTest`)와 Node 24 관리자 UI JS 단위 테스트(`.nvmrc`)를 사용하며 별도 런타임 의존성을 추가하지 않습니다. 제품 설정을 변경하지 않고 로컬 픽스처 및 테스트 서버 엔드포인트에서 브라우저 UI 동작을 검증합니다.

Playwright 브라우저 바이너리 캐시 경로를 `PLAYWRIGHT_BROWSERS_PATH`로 지정해 실행합니다.

```powershell
$env:PLAYWRIGHT_BROWSERS_PATH = '<엔진 설치 디렉터리>'
node --test java/opermand-web/src/test/js/*.mjs
cd java
.\gradlew.bat --no-daemon :opermand-server:uiPlaywrightTest
```

지정한 브라우저 엔진 실행에 실패하면 다른 엔진으로 대체하지 않고 실패로 처리합니다. 관리자 UI 다국어, DOM 컨트롤, 모바일 카드 동작, 반응형 뷰포트, 페이지네이션 및 기간 검색 회귀는 `:opermand-web:test`와 `AdminUiPlaywrightTest`에서 검증합니다.

승인·이력·명령 관리·ENV UI 회귀와 7개 화면 크기, 페이지·목록·긴 명령·출력 스크롤을 검사합니다. 합성 요청·모델·ENV 응답을 사용하는 경계는 실제 서버 및 실제 인증 검증과 구분합니다.

WebKit은 Safari가 사용하는 엔진 계열의 Playwright 테스트 빌드이며 실제 macOS/iOS Safari 자체는 아닙니다. Firefox는 isMobile 에뮬레이션을 지원하지 않고, WebKit의 모바일 모드는 휠 입력을 지원하지 않습니다. 두 엔진은 모바일 크기의 viewport와 터치 옵션으로 배치·휠 스크롤을 검사합니다. Chromium은 isMobile 옵션도 사용합니다. 모바일 Safari의 터치 제스처를 검증했다고 주장하지 않습니다. 모바일 실기기는 이번 검사에서 제외합니다.

공식 문서: [지원 브라우저](https://playwright.dev/docs/browsers), [모바일 에뮬레이션](https://playwright.dev/docs/emulation).

휠 입력은 브라우저별 단일 입력 이동량 제한을 고려해 반복하며 끝 도달·내용 보존·고정 헤더를 판정합니다. 키보드 초점 보존 검사는 클릭 시 초점 부여가 브라우저마다 다른 점을 피하도록 초점을 먼저 두고 Enter로 실행합니다.

조회기간 검색은 요청 생성일의 현지시간 경계와 종료일 포함, 서머타임 종료일의 25시간, 한쪽 날짜 생략·기간 초기화, 역전 기간 오류, 검색·상태·대상·페이지 조합과 탭 이동·갱신 뒤 입력/출력 보존을 검사합니다. 서버 응답은 합성 fixture이며 실제 보관 데이터의 조회 검증은 서버 반영 뒤 별도로 수행합니다.
