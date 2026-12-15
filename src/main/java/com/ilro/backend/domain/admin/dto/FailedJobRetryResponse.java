package com.ilro.backend.domain.admin.dto;

// 실패 작업 재처리 결과 (O-08, 명세 4.8)
// status: 다시 보낸 뒤의 상태 - SENT(보냄) · FAILED(또 실패, 실패를 성공처럼 표시하지 않음) · SKIPPED(받을 기기가 없어짐)
// attemptCount: 지금까지 시도한 횟수 (자동 재시도 포함)
public record FailedJobRetryResponse(FailedJobType type, Long jobId, String status, int attemptCount) {
}
