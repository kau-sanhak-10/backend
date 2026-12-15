package com.ilro.backend.domain.admin.dto;

import com.ilro.backend.domain.admin.entity.AiCasePriority;
import com.ilro.backend.domain.admin.entity.AiCaseReviewStatus;
import com.ilro.backend.domain.admin.entity.AiErrorCategory;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

// AI 오류 사례 검토 결과 저장 (O-10, BE-23) - 보낸 값으로 검토 전체를 바꿈 (안 보낸 칸은 비움)
//   reviewStatus: NEEDS_REVIEW / CONFIRMED_ERROR / NOT_ERROR (UNREVIEWED는 저장할 수 없음)
//   errorCategory: CONFIRMED_ERROR면 필수, NOT_ERROR면 보낼 수 없음
//   priority: 개선 우선순위 (선택), NOT_ERROR면 보낼 수 없음
//   memo: 500자까지 - 고객 이름·전화번호·주소를 적지 않음
//   reviewedCorrectionRefs: 실제로 본 수정 항목만 전달 (선택). 오류 확정 유지 시 생략하면 기존 선택 유지, []는 해제.
public record AiCaseReviewRequest(
        @NotNull(message = "필수 값입니다") AiCaseReviewStatus reviewStatus,
        AiErrorCategory errorCategory,
        AiCasePriority priority,
        @Size(max = 500, message = "500자 이하여야 합니다") String memo,
        @Size(max = 100) List<@NotNull @Pattern(regexp = "[1-9][0-9]{0,18}:[1-9][0-9]{0,18}") String>
                reviewedCorrectionRefs) {
}
