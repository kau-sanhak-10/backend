package com.ilro.backend.domain.admin.service;

import com.ilro.backend.domain.admin.dto.FailedJobListResponse;
import com.ilro.backend.domain.admin.dto.FailedJobRetryResponse;
import com.ilro.backend.domain.admin.dto.FailedJobType;
import com.ilro.backend.domain.admin.entity.Admin;
import com.ilro.backend.domain.admin.exception.AdminErrorCode;
import com.ilro.backend.domain.admin.repository.FailedJobQueries;
import com.ilro.backend.domain.notification.service.NotificationDispatcher;
import com.ilro.backend.domain.notification.service.NotificationDispatcher.RetryResult;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.FieldErrorResponse;
import com.ilro.backend.global.exception.BusinessException;
import com.ilro.backend.global.exception.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

// 운영 실패 작업 (O-07·O-08, 명세 4.8, BE-20) - 별도 작업 테이블 없이 각 테이블의 실패 상태를 종류별로 보여줌
// 목록에는 ID·상태·오류 코드·횟수·시각만 - 고객 정보를 열지 않으므로 접근 기록은 남기지 않음
// 재처리는 알림만 실제로 다시 보냄. 나머지는 수동 재처리를 지원하지 않아 409 JOB_NOT_RETRYABLE(UNSUPPORTED_TYPE)
//   AI: 실패하면 이미 사장님 확인으로 넘어감 (놓친 분석은 AiAnalysisQueue.sweep이 자동으로 다시 함)
//   메시지: 저장되면 바로 SENT라 실패가 남지 않음 / 사진: 파일이 고객 기기에 있어 고객이 다시 올려야 함
@Slf4j
@Service
@RequiredArgsConstructor
public class FailedJobService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final FailedJobQueries queries;
    private final AdminAccess adminAccess;
    private final NotificationDispatcher dispatcher;
    private final Clock clock;

    // 재처리 - 보내기 직전에 최신 상태를 확인 (NotificationDispatcher.retry)
    // 다시 보냈는데 또 실패해도 200 + status FAILED (재처리 요청 자체는 처리됨, 실패를 성공처럼 표시하지 않음)
    public FailedJobRetryResponse retry(AuthPrincipal principal, FailedJobType type, Long jobId) {
        Admin admin = adminAccess.require(principal);
        if (type != FailedJobType.NOTIFICATION) {
            throw notRetryable("UNSUPPORTED_TYPE");
        }
        RetryResult result = dispatcher.retry(jobId);
        log.info("Failed job retry: adminId={}, type={}, jobId={}, result={}", admin.getId(), type, jobId,
                result.kind());
        return switch (result.kind()) {
            case DONE -> new FailedJobRetryResponse(type, jobId, result.status().name(), result.attemptCount());
            case NOT_FOUND -> throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
            case ALREADY_SENT -> throw notRetryable("ALREADY_SUCCEEDED");
            // 같은 알림을 다른 요청이 지금 보내는 중 - 잠시 뒤 목록을 다시 보면 결과가 있음
            case IN_PROGRESS -> throw new BusinessException(CommonErrorCode.DATA_CONFLICT);
            case STATE_CHANGED -> throw notRetryable("STATE_CHANGED");
            case LIMIT_REACHED -> throw new BusinessException(AdminErrorCode.JOB_RETRY_LIMIT_EXCEEDED);
        };
    }

    private static BusinessException notRetryable(String reason) {
        return new BusinessException(AdminErrorCode.JOB_NOT_RETRYABLE, Collections.singletonMap("reason", reason));
    }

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

        FailedJobQueries.Found found = queries.find(type, pageNumber, pageSize, clock.instant());
        int totalPages = (int) Math.ceil(found.total() / (double) pageSize);
        boolean isLast = (long) (pageNumber + 1) * pageSize >= found.total();
        return new FailedJobListResponse(type, found.content(), pageNumber, pageSize, found.total(), totalPages,
                isLast);
    }
}
