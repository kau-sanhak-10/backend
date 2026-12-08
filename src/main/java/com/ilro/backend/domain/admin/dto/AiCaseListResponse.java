package com.ilro.backend.domain.admin.dto;

import com.ilro.backend.domain.admin.entity.AiCasePriority;
import com.ilro.backend.domain.admin.entity.AiCaseReviewStatus;
import com.ilro.backend.domain.admin.entity.AiErrorCategory;

import java.time.OffsetDateTime;
import java.util.List;

// AI 오류 사례 목록 (O-10, 명세 4.8, BE-23) - 최근 것부터
// 목록 공통 형식 (명세 1.2) - page는 0부터, isLast가 아니면 page+1로 다음 쪽을 요청
public record AiCaseListResponse(List<Item> content, int page, int size, long totalElements, int totalPages,
                                 boolean isLast) {

    // 사례 1건 = AI 판단 기록(ai_decision) 1건. 비식별 - 대화·AI 입출력 원문, 사진, 이름·전화번호·주소는 넣지 않음
    //   caseTypes: 이 기록이 사례로 잡힌 이유 (여러 개일 수 있음, 검토만 남아 있으면 빈 목록)
    //   stage: 기록의 처리 단계 (지금은 늘 DECIDE) / failedStage: 실패한 단계 - 성공이거나 모르면 null
    //   status: 처리 결과 (SUCCESS·FAILED·TIMEOUT·INVALID_OUTPUT·STALE) / errorCode: 실패 종류
    //   modelName·promptVersion·ruleVersion·manualVersion: 그 호출에 적용된 버전 - null은 모름 또는 쓰지 않음
    //   corrections: AI가 적은 값이 나중에 다른 값으로 바뀐 접수 항목
    //   reviewStatus: 검토 상태 - 저장한 적이 없으면 UNREVIEWED이고 review는 null
    public record Item(Long decisionId, Long ownerId, Long inquiryId, List<AiCaseType> caseTypes, String stage,
                       String failedStage, String status, String errorCode, String action, String ruleReason,
                       String decidedBy, String modelName, String promptVersion, String ruleVersion,
                       String manualVersion, Integer latencyMs, OffsetDateTime createdAt,
                       List<Correction> corrections, AiCaseReviewStatus reviewStatus, Review review) {
    }

    // 고쳐진 접수 항목 - correctedBy는 고친 값의 출처 (OWNER: 사장님, CUSTOMER: 고객 설명, PHOTO: 사진)
    //   aiValue·correctedValue: valueHidden이면 null - 자유 입력인 증상(symptom)은 늘,
    //     다른 항목도 그 문의 고객의 이름·전화번호·주소나 전화번호처럼 보이는 숫자가 들어 있으면 가림
    //   confirmedAsAnswer: 고친 값을 평가 정답으로 써도 되는지 - 운영자가 AI 오류로 확정(CONFIRMED_ERROR)한 사례에서
    //     그 검토를 저장할 때 이미 있던 고친 값만 true (검토 뒤에 또 고쳐진 값은 다시 검토할 때까지 false)
    //     고객·사장님이 고친 값이 늘 맞는 것은 아니라서, 검토 전에는 false
    public record Correction(String fieldKey, String aiValue, String correctedValue, boolean valueHidden,
                             String correctedBy, boolean confirmedAsAnswer) {
    }

    // 운영자가 저장한 검토 결과 - reviewedBy는 마지막으로 저장한 운영자 ID
    public record Review(AiErrorCategory errorCategory, AiCasePriority priority, String memo, Long reviewedBy,
                         OffsetDateTime reviewedAt) {
    }
}
