package com.ilro.backend.domain.admin.entity;

// AI 오류 사례 검토 상태 (O-10, BE-23)
//   UNREVIEWED: 아직 검토하지 않음 (저장된 검토가 없음) - 조회 조건·응답에만 쓰고 저장할 수는 없음
//   NEEDS_REVIEW: 더 봐야 함 - 품질 검토용 표시일 뿐, 사장님 확인 업무(문의 OWNER_CHECK)와 다름
//   CONFIRMED_ERROR: AI 오류로 확정 / NOT_ERROR: 오류 아님
public enum AiCaseReviewStatus {
    UNREVIEWED, NEEDS_REVIEW, CONFIRMED_ERROR, NOT_ERROR
}
