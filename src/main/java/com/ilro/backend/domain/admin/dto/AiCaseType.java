package com.ilro.backend.domain.admin.dto;

// AI 판단 기록이 오류 사례로 잡힌 이유 (O-10, BE-23)
//   FAILURE: 호출 실패 (FAILED·TIMEOUT·INVALID_OUTPUT) - 새 입력에 밀린 STALE은 실패가 아님
//   CORRECTED: AI가 확인됨으로 적은 접수 항목이 나중에 다른 값으로 바뀜 (사장님 수정·고객 정정·사진)
//   HANDOFF: AI가 사람에게 넘김 (ESCALATE_TO_OWNER)
public enum AiCaseType {
    FAILURE, CORRECTED, HANDOFF
}
