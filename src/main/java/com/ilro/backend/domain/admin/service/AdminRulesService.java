package com.ilro.backend.domain.admin.service;

import com.ilro.backend.domain.admin.exception.AdminErrorCode;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.FieldErrorResponse;
import com.ilro.backend.global.exception.BusinessException;
import com.ilro.backend.global.exception.CommonErrorCode;
import com.ilro.backend.infra.ai.AiRulesClient;
import com.ilro.backend.infra.ai.AiRulesClient.RulesCurrent;
import com.ilro.backend.infra.ai.AiRulesClient.RulesHistory;
import com.ilro.backend.infra.ai.AiRulesUnavailableException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

// 업무 규칙 조회·이력 (O-11·O-13, 명세 5.7, BE-24) - 운영자(SUPER·STAFF) 읽기 전용
// 규칙 원본은 AI 레포의 YAML, 배포 기록은 GitHub Deployments - AI 서버 내부 API를 대신 불러 그대로 전달
// GitHub 토큰은 AI 서버에만 있음. 실패는 503 RULES_UNAVAILABLE
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminRulesService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;

    private final AiRulesClient aiRulesClient;
    private final AdminAccess adminAccess;

    public RulesCurrent current(AuthPrincipal principal) {
        adminAccess.require(principal);
        try {
            return aiRulesClient.current();
        } catch (AiRulesUnavailableException e) {
            throw unavailable("current", e);
        }
    }

    public RulesHistory history(AuthPrincipal principal, Integer page, Integer size) {
        adminAccess.require(principal);
        int pageNumber = page == null ? 0 : page;
        int pageSize = size == null ? DEFAULT_PAGE_SIZE : size;
        // AI 서버와 같은 범위 - 잘못된 값을 AI까지 보내 503이 되지 않게 여기서 400으로
        List<FieldErrorResponse> errors = new ArrayList<>();
        if (pageNumber < 0) {
            errors.add(new FieldErrorResponse("page", "0 이상의 쪽 번호를 보내 주세요"));
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            errors.add(new FieldErrorResponse("size", "1 ~ " + MAX_PAGE_SIZE + " 사이여야 합니다"));
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(CommonErrorCode.INVALID_INPUT, errors);
        }
        try {
            return aiRulesClient.history(pageNumber, pageSize);
        } catch (AiRulesUnavailableException e) {
            throw unavailable("history", e);
        }
    }

    private static BusinessException unavailable(String what, AiRulesUnavailableException e) {
        log.warn("AI rules {} query failed: {}", what, e.reason());
        return new BusinessException(AdminErrorCode.RULES_UNAVAILABLE);
    }
}
