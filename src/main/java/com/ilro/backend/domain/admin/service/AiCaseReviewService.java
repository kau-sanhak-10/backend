package com.ilro.backend.domain.admin.service;

import com.ilro.backend.domain.admin.dto.AiCaseListResponse;
import com.ilro.backend.domain.admin.dto.AiCaseReviewRequest;
import com.ilro.backend.domain.admin.entity.AiCaseReviewStatus;
import com.ilro.backend.domain.admin.dto.AiCaseType;
import com.ilro.backend.domain.admin.entity.Admin;
import com.ilro.backend.domain.admin.repository.AiCaseQueries;
import com.ilro.backend.global.common.response.FieldErrorResponse;
import com.ilro.backend.global.exception.BusinessException;
import com.ilro.backend.global.exception.CommonErrorCode;
import com.ilro.backend.global.auth.AuthPrincipal;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

// 운영 AI 오류 사례 검토 (O-10, 명세 4.8, BE-23) - 운영자 전체(STAFF 포함)
// 사례는 AI 판단 기록에서 골라 보여 주고, 운영자가 남긴 검토 결과만 따로 저장함
// 검토는 품질 개선용 기록 - 저장해도 문의 상태·접수 항목·예약·알림·운영 규칙은 그대로
//   (참고정보 미확인이나 '더 봐야 함' 표시가 사장님 확인 업무·알림을 만들지 않음)
// 고객·사장님이 고친 값을 정답으로 단정하지 않음 - 운영자가 실제 확인한 수정 항목만 정답으로 표시
// 목록에는 ID·상태·코드·버전과 공식 자료에 등록된 접수 항목 값만 보냄
@Slf4j
@Service
@RequiredArgsConstructor
public class AiCaseReviewService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final AiCaseQueries queries;
    private final AdminAccess adminAccess;
    private final Clock clock;

    // 총 개수·현재 페이지·수정 내용을 모두 같은 PostgreSQL 스냅샷으로 읽음.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AiCaseListResponse list(AuthPrincipal principal, AiCaseType caseType, AiCaseReviewStatus reviewStatus,
                                   Long ownerId, Integer page, Integer size) {
        adminAccess.require(principal);
        int pageNumber = page == null ? 0 : page;
        int pageSize = size == null ? DEFAULT_PAGE_SIZE : size;

        List<FieldErrorResponse> errors = new ArrayList<>();
        if (pageNumber < 0 || (long) pageNumber * pageSize > Integer.MAX_VALUE) {
            errors.add(new FieldErrorResponse("page", "0 이상의 쪽 번호를 보내 주세요"));
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            errors.add(new FieldErrorResponse("size", "1 ~ " + MAX_PAGE_SIZE + " 사이여야 합니다"));
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(CommonErrorCode.INVALID_INPUT, errors);
        }

        AiCaseQueries.Found found = queries.find(caseType, reviewStatus, ownerId, pageNumber, pageSize);
        int totalPages = (int) Math.ceil(found.total() / (double) pageSize);
        boolean isLast = (long) (pageNumber + 1) * pageSize >= found.total();
        return new AiCaseListResponse(found.content(), pageNumber, pageSize, found.total(), totalPages, isLast);
    }

    // 검토 결과 저장 - 보낸 값으로 검토 전체를 바꾸고, 저장된 사례를 다시 읽어 돌려줌
    @Transactional
    public AiCaseListResponse.Item review(AuthPrincipal principal, long decisionId, AiCaseReviewRequest request) {
        Admin admin = adminAccess.require(principal);
        validate(request);
        if (!queries.exists(decisionId)) {
            throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        }
        Set<String> reviewedRefs = request.reviewedCorrectionRefs() == null
                ? Set.of() : Set.copyOf(request.reviewedCorrectionRefs());
        if (!reviewedRefs.isEmpty()) {
            // 화면에서 실제로 본 수정 행만 저장. 생략된 항목 또는 그 후에 추가된 수정은 정답이 아님.
            var available = queries.findOne(decisionId)
                    .orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND))
                    .corrections().stream().map(AiCaseListResponse.Correction::correctionRef).toList();
            if (!available.containsAll(reviewedRefs)) {
                throw new BusinessException(CommonErrorCode.DATA_CONFLICT);
            }
        }
        String memo = request.memo() == null || request.memo().isBlank() ? null : request.memo().strip();
        queries.save(decisionId, request, memo, reviewedRefs, admin.getId(), clock.instant());
        // 메모 내용은 로그에 남기지 않음
        log.info("AI case reviewed: adminId={}, decisionId={}, reviewStatus={}, errorCategory={}, priority={}",
                admin.getId(), decisionId, request.reviewStatus(), request.errorCategory(), request.priority());
        return queries.findOne(decisionId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
    }

    private static void validate(AiCaseReviewRequest request) {
        List<FieldErrorResponse> errors = new ArrayList<>();
        if (request.reviewStatus() != AiCaseReviewStatus.CONFIRMED_ERROR && request.reviewedCorrectionRefs() != null
                && !request.reviewedCorrectionRefs().isEmpty()) {
            errors.add(new FieldErrorResponse("reviewedCorrectionRefs", "AI 오류를 확정할 때만 수정 항목을 확인할 수 있습니다"));
        }
        switch (request.reviewStatus()) {
            case UNREVIEWED -> errors.add(new FieldErrorResponse("reviewStatus",
                    "NEEDS_REVIEW·CONFIRMED_ERROR·NOT_ERROR 중 하나여야 합니다"));
            case CONFIRMED_ERROR -> {
                if (request.errorCategory() == null) {
                    errors.add(new FieldErrorResponse("errorCategory", "오류로 확정하려면 오류 단계를 골라 주세요"));
                }
            }
            case NOT_ERROR -> {
                if (request.errorCategory() != null) {
                    errors.add(new FieldErrorResponse("errorCategory", "오류가 아니면 오류 단계를 보낼 수 없습니다"));
                }
                if (request.priority() != null) {
                    errors.add(new FieldErrorResponse("priority", "오류가 아니면 우선순위를 보낼 수 없습니다"));
                }
            }
            case NEEDS_REVIEW -> {
            }
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(CommonErrorCode.INVALID_INPUT, errors);
        }
    }
}
