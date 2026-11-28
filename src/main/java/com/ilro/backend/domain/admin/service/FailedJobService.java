package com.ilro.backend.domain.admin.service;

import com.ilro.backend.domain.admin.dto.FailedJobListResponse;
import com.ilro.backend.domain.admin.dto.FailedJobType;
import com.ilro.backend.domain.admin.repository.FailedJobQueries;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.FieldErrorResponse;
import com.ilro.backend.global.exception.BusinessException;
import com.ilro.backend.global.exception.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

// 운영 실패 작업 (O-07, 명세 4.8, BE-20) - 별도 작업 테이블 없이 각 테이블의 실패 상태를 종류별로 보여줌
// 목록에는 ID·상태·오류 코드·횟수·시각만 - 고객 정보를 열지 않으므로 접근 기록은 남기지 않음
@Service
@RequiredArgsConstructor
public class FailedJobService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final FailedJobQueries queries;
    private final AdminAccess adminAccess;

    @Transactional(readOnly = true)
    public FailedJobListResponse list(AuthPrincipal principal, FailedJobType type, Integer page, Integer size) {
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

        FailedJobQueries.Found found = queries.find(type, pageNumber, pageSize);
        int totalPages = (int) Math.ceil(found.total() / (double) pageSize);
        boolean isLast = (long) (pageNumber + 1) * pageSize >= found.total();
        return new FailedJobListResponse(type, found.content(), pageNumber, pageSize, found.total(), totalPages,
                isLast);
    }
}
