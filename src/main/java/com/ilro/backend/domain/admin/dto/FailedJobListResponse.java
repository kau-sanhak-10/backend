package com.ilro.backend.domain.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.List;

// 실패 작업 목록 (O-07, 명세 4.8) - 최근 것부터
// 목록 공통 형식 (명세 1.2) - page는 0부터, isLast가 아니면 page+1로 다음 쪽을 요청
public record FailedJobListResponse(FailedJobType type, List<Item> content, int page, int size, long totalElements,
                                    int totalPages, boolean isLast) {

    // 종류마다 쓰는 칸만 채우고 빈 칸은 응답에서 뺌
    // 대화·AI 입출력 원문, 사진 저장 위치, 전화번호는 넣지 않음 (명세 1.8) - ID·상태·오류 코드·횟수·시각만
    //   jobId: 그 테이블의 행 ID (재처리 O-08의 {jobId})
    //   errorCode: AI 실패 종류 (READ_TIMEOUT 등)
    //   channel·eventType·recipient·attemptCount·nextAttemptAt: 알림만. nextAttemptAt이 있으면 자동 재시도가 남음,
    //   없으면 한도(3회)를 다 써서 수동 확인 대상
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(Long jobId, Long ownerId, Long inquiryId, Long reservationId, String status,
                       String errorCode, String channel, String eventType, String recipient, Integer attemptCount,
                       OffsetDateTime nextAttemptAt, OffsetDateTime createdAt) {
    }
}
