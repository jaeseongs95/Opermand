# 추가 조항 및 대응 소스 제공 고지

[English](ADDITIONAL-TERMS.en.md) · [LICENSE](LICENSE) · [README](README.ko.md)

이 문서는 영문 [ADDITIONAL-TERMS.en.md](ADDITIONAL-TERMS.en.md)의 번역입니다. 두 판의 의미가 다르면 영문판이 우선합니다.

Opermand / SSH Approval Portal(3.0.0 이상)은 **GNU Affero General Public License 3판 또는 (선택에 따라) 그 이후 판**(`AGPL-3.0-or-later`)으로 배포합니다. 전체 라이선스 본문은 [LICENSE](LICENSE)를 참고하세요. 저작권자 **Jaeseong Song**은 AGPL 제7조가 허용하는 범위에서 아래 조항을 더합니다. 이 조항은 이 저장소 중 저작권자가 저작권을 가진 모든 부분과 그 모든 복제본·수정본에 적용됩니다.

## 1. 제7조에 따른 추가 조항

GNU Affero General Public License 제3판 제7조에 따라 다음 추가 조항을 적용합니다.

1. **합리적인 법적 고지 및 저작자 표시 보존 (제7조 (b))**:
   원본과 수정본 모두에서 저작권 고지, 저작자 표시(`Jaeseong Song` 포함), 라이선스 헤더, `AGPL-3.0-or-later` SPDX 식별자, 이 파일, 그리고 관리자 웹 화면 하단·MCP `instructions`·문서·배포 manifest에 포함된 대응 소스 제공 고지를 그대로 보존해야 합니다.
2. **원본 출처 오인 방지 (제7조 (c))**:
   수정판을 배포하거나 네트워크로 제공할 때는 원본과 구별되도록 합리적인 방식으로 수정 사실과 수정 날짜를 표시해야 합니다(예: 버전 문자열, 릴리스 메타데이터, `BRIDGE_SOURCE_URL` 고지 갱신). 수정 내용이 원저작권자의 것으로 오인되어서는 안 됩니다.
3. **상표 및 프로젝트 명칭 제한 (제7조 (e))**:
   이 라이선스는 저작권자 또는 기여자의 상호·상표·서비스표·제품명(*Opermand*, *SSH Approval Portal* 등)을 사전 서면 허가 없이 수정 제품의 보증·홍보에 사용할 권리를 부여하지 않습니다. 합리적이고 통상적인 출처 표시 및 제7조 (c)의 수정 표시 목적은 예외입니다.

이 조항은 AGPL 제7조에 따른 추가 조항이며 추가 제한(further restrictions)이 아닙니다.

자체 라이선스 고지가 포함된 서드파티 파일(`native/freerdp-input/`의 Apache-2.0, `java/gradle/wrapper/`의 Apache-2.0 등)은 [README](README.ko.md)에 적힌 대로 각자의 라이선스를 유지합니다.

## 2. 제13조에 따른 대응 소스 제공 고지

프로그램을 수정해 컴퓨터 네트워크를 통해 사용자와 상호작용하도록 제공하면, AGPL-3.0 제13조에 따라 그 네트워크 사용자에게 수정판의 대응 소스 코드를 네트워크 서버를 통해 무료로 내려받을 수 있는 방법을 제공해야 합니다.

- **기본 업스트림 소스 위치**: `https://github.com/jaeseongs95/Opermand` (릴리스 태그 예: `https://github.com/jaeseongs95/Opermand/tree/v3.0.0`).
- **설정 가능한 고지 (`BRIDGE_SOURCE_URL`)**: 원본 또는 수정 빌드를 운영하는 경우 실제 실행 중인 버전의 대응 소스 저장소·아카이브를 가리키는 `https://` 주소를 `BRIDGE_SOURCE_URL`에 설정해야 합니다. 관리자 웹 화면 하단과 MCP `instructions`는 `SourceOffer`를 통해 이 주소를 함께 안내합니다.

## 3. 상용 라이선스

`AGPL-3.0-or-later` 외의 조건이 필요한 조직이나 제품을 위해 저작권자(**Jaeseong Song**)로부터 Opermand의 별도 상용 라이선스를 취득할 수 있습니다. 저장소의 저작권 및 기여 정책은 [CONTRIBUTING.ko.md](CONTRIBUTING.ko.md)를 참고하세요.
