package com.ilro.backend.domain.admin.dto;

// 실패 작업 종류 (O-07·O-08, 명세 4.8) - 작업 테이블 없이 각 테이블의 실패 상태를 모아 보여줌
public enum FailedJobType {
    // message.delivery_status = FAILED - 지금은 메시지가 저장될 때 바로 SENT라 항상 빈 목록
    MESSAGE,
    // ai_decision.status = FAILED·TIMEOUT·INVALID_OUTPUT (STALE은 새 입력에 밀려 버린 결과라 실패가 아님)
    AI,
    // notification.send_status = FAILED - 문자·푸시
    NOTIFICATION,
    // photo.upload_status = FAILED - 업로드 실패와 고객이 취소한 사진이 함께 나옴 (구분하는 칸 없음)
    PHOTO
}
