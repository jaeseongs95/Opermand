# 요청 접수와 SSH 실행 대기열

[English](request-queue.md) | **한국어** · [README](../README.ko.md)

Opermand는 단기 HTTP 접수 대기와 영속 SSH 실행 대기열을 분리합니다. HTTP 접수는 동시 유입 파싱을 제한하고, SSH 실행 대기열은 이미 정책 자동승인이나 관리자 승인을 받은 작업의 실행 순서를 관리합니다.

## SSH 실행 대기열

동일 대상의 실행 슬롯이 사용 중이거나 전체 동시 실행 슬롯(`BRIDGE_MAX_CONCURRENCY`, 기본값 `2`)이 모두 사용 중이면 승인된 작업은 `queued` 상태로 전환됩니다. 동일 대상의 작업은 대기열 진입 순서대로 실행되며, 서로 다른 대상은 가용 전역 슬롯을 병렬로 공유합니다.

전체 대상의 대기 작업 상한은 기본 `32`건(`BRIDGE_QUEUE_CAPACITY`)입니다. 상한을 초과한 신규 요청은 기존 접수 작업을 버리지 않고 `queue_full` / `execution_queue`로 거절합니다. 대기 작업은 원래 요청의 `expiresAt`까지만 유효하며 대기로 인해 만료 시각이 연장되지 않습니다.

`queued`는 **실행 슬롯 대기** 상태이며 관리자 승인 대기가 아닙니다. 동일한 작업 `id`(또는 `operationKey`)로 MCP `observe`(`waitMs` `0`~`60000`)를 호출하거나 `java -jar opermand-client.jar watch` / `daemon`으로 완료를 감시하세요([공개 MCP 도구 계약](mcp-tools.ko.md) 참조). 대기 중인 작업을 재제출하거나 다시 승인하지 마세요. 관리자는 실행 시작 전에 `cancel` 또는 관리자 콘솔에서 대기 작업을 취소할 수 있습니다.

실행 대기열은 `submit`(`kind: "command"`, `"source"`, `"download"`), `files`(`copy`/`move`), `artifact-finish`로 제출된 작업에 적용됩니다. 실행 직전 Opermand는 대상, 정책, 원본 실행 계획, 만료 시각을 재검증합니다. 유지보수나 종료가 시작되면 미시작 대기 작업은 종료되고 실행 중 작업은 정상 종료 절차를 따릅니다. 서버 재시작 시 영속화된 대기 작업은 `unknown`으로 복구되며 자동 재실행하지 않습니다. `observe` 연결을 끊어도 원격 작업은 취소되지 않습니다.

## HTTP 접수 대기열

HTTP 요청이 급증하면 인증을 통과한 요청을 도구 실행 전에 도착 순서대로 접수합니다. 접수 대기는 SSH 실행 한도나 관리자 승인 기록을 대체하지 않으며 대기가 곧 실행 승인을 의미하지 않습니다.

MCP HTTP 요청당 단일 JSON-RPC 메시지만 전송하세요. 배열 형태의 JSON-RPC 배치 요청은 동시성 회계 왜곡을 막기 위해 도구 실행 전 HTTP `400`(`MCP_BATCH_NOT_SUPPORTED`)으로 거부합니다.

| 경로 | 일반 활성 슬롯 | 접수 대기열 | 최대 접수 대기 | 분리된 장기 응답 |
| --- | ---: | ---: | ---: | ---: |
| MCP | 8 | 32 | 5초 | 64 |
| 관리자 | 4 | 16 | 5초 | 8 |

이 기본값은 보수적인 초기 상한이며 전체 처리량 보장이 아닙니다. MCP 본문 1 MiB 제한, SSH 동시성 한도, 파일 전송 예산, HTTP 수신 타임아웃(본문 30초 / 헤더 15초)은 그대로 적용됩니다.

일반 활성 슬롯이 가득 차면 요청은 유한한 접수 대기열에서 대기하며, 대기열 가득 참(`REQUEST_QUEUE_FULL`), 5초 초과(`REQUEST_QUEUE_TIMEOUT`), 종료 중(`REQUEST_QUEUE_CLOSED`) 시 HTTP `503`(`Retry-After: 1`)과 함께 `executionAttempted: false`, `requestSubmitted: false`를 반환합니다. 서버는 거절된 접수 요청을 나중에 자동 재실행하지 않습니다.

장기 대기 `observe`(`waitMs > 0`) 호출은 일반 도구 호출을 막지 않도록 분리된 응답 슬롯을 사용합니다(가득 찰 경우 `REQUEST_WAIT_LIMIT`). 관리자와 MCP 접수 풀은 독립적이며 `/health`는 대기열 밖에서 응답합니다.

시작 전 클라이언트 연결 종료, 접수 타임아웃, 서비스 종료 시 대기 항목이 제거됩니다. 이미 시작된 SSH 작업은 HTTP 연결이 끊겨도 취소되거나 자동 재시도되지 않으므로 원래 작업 `id`나 `operationKey`로 `observe`를 호출해 상태를 확인하세요. `/health`는 명령·본문·자격 증명 없이 `requestAdmission.mcp`와 `requestAdmission.admin` 카운터(`active`, `queued`, `detached`, `closed`, 상한)를 보고합니다.
