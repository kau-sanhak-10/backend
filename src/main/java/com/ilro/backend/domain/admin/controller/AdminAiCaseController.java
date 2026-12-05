package com.ilro.backend.domain.admin.controller;

import com.ilro.backend.domain.admin.dto.AiCaseListResponse;
import com.ilro.backend.domain.admin.dto.AiCaseReviewRequest;
import com.ilro.backend.domain.admin.entity.AiCaseReviewStatus;
import com.ilro.backend.domain.admin.dto.AiCaseType;
import com.ilro.backend.domain.admin.service.AiCaseReviewService;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// 운영 AI 오류 사례 검토 (O-10, 명세 4.8, BE-23) - 운영자 전체(STAFF 포함)
// 검토는 품질 개선용 기록 - 규칙 수정이 아니고, 문의·예약·알림을 바꾸지 않음
@RestController
@RequestMapping("/api/v1/admin/ai-cases")
@RequiredArgsConstructor
public class AdminAiCaseController {

    private final AiCaseReviewService aiCaseReviewService;

    // 사례 목록 - 최근 것부터. 조건은 모두 선택
    //   caseType: FAILURE(호출 실패)·CORRECTED(AI가 적은 값이 바뀜)·HANDOFF(사람에게 넘김), 없으면 사례 전부
    //   reviewStatus: UNREVIEWED·NEEDS_REVIEW·CONFIRMED_ERROR·NOT_ERROR, 없으면 검토 여부와 상관없이
    @GetMapping
    public ApiResponse<AiCaseListResponse> list(AuthPrincipal principal,
                                                @RequestParam(required = false) AiCaseType caseType,
                                                @RequestParam(required = false) AiCaseReviewStatus reviewStatus,
                                                @RequestParam(required = false) Long ownerId,
                                                @RequestParam(required = false) Integer page,
                                                @RequestParam(required = false) Integer size) {
        return ApiResponse.onSuccess(aiCaseReviewService.list(principal, caseType, reviewStatus, ownerId, page, size));
    }

    // 검토 결과 저장 - 보낸 값으로 검토 전체를 바꾸고, 저장된 사례를 돌려줌 (목록에서 다시 조회됨)
    @PatchMapping("/{decisionId}")
    public ApiResponse<AiCaseListResponse.Item> review(AuthPrincipal principal, @PathVariable Long decisionId,
                                                       @Valid @RequestBody AiCaseReviewRequest request) {
        return ApiResponse.onSuccess(aiCaseReviewService.review(principal, decisionId, request));
    }
}
