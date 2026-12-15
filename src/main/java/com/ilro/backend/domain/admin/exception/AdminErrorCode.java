package com.ilro.backend.domain.admin.exception;

import com.ilro.backend.global.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

// 운영 오류 코드 (명세 3.7) - 접근 기록·개인정보 삭제 (O-09, BE-19), 실패 작업 재처리 (O-08, BE-20)
@Getter
@RequiredArgsConstructor
public enum AdminErrorCode implements ErrorCode {

    // result: reason - ALREADY_SUCCEEDED(이미 보냄)
    // · STATE_CHANGED(실패 상태가 아님 - 원래 문의·예약 상태가 바뀌어 보낼 필요가 없거나(SKIPPED로 남김),
    //   아직 보내기 전(PENDING, 시도 0번)이라 자동 발송기가 보낼 차례)
    // · UNSUPPORTED_TYPE(AI·메시지·사진 - 수동 재처리를 지원하지 않는 종류, 프론트는 재처리 버튼을 안 띄움)
    JOB_NOT_RETRYABLE(HttpStatus.CONFLICT, "JOB_NOT_RETRYABLE", "다시 처리할 수 없는 작업입니다"),
    // 자동 재시도와 운영자 재처리 몫을 다 씀 - 수동 확인 (사장님이 고객에게 직접 연락 등)
    JOB_RETRY_LIMIT_EXCEEDED(HttpStatus.CONFLICT, "JOB_RETRY_LIMIT_EXCEEDED", "재시도 횟수를 넘었습니다. 직접 확인해 주세요"),

    // result: reasons [{inquiryId, reason}] - 처리 근거가 없거나 미처리 문의·진행 중 예약이 있음. 하나라도 걸리면 아무것도 지우지 않음
    PRIVACY_DELETE_NOT_ALLOWED(HttpStatus.UNPROCESSABLE_CONTENT, "PRIVACY_DELETE_NOT_ALLOWED",
            "지금은 지울 수 없는 문의가 있습니다"),
    // CloudWatch에서 접근 기록을 읽지 못함 - 0건으로 답하지 않음
    ACCESS_LOG_QUERY_FAILED(HttpStatus.BAD_GATEWAY, "ACCESS_LOG_QUERY_FAILED", "접근 기록을 불러오지 못했습니다"),

    // AI 서버에서 규칙·이력을 읽지 못함 (O-11·O-13, BE-24) - "규칙 없음"·빈 목록으로 답하지 않음
    RULES_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "RULES_UNAVAILABLE", "규칙 정보를 불러오지 못했습니다");

    private final HttpStatus status;
    private final String code;
    private final String message;
}
