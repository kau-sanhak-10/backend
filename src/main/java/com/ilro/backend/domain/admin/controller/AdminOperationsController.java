package com.ilro.backend.domain.admin.controller;

import com.ilro.backend.domain.admin.dto.FailedJobListResponse;
import com.ilro.backend.domain.admin.dto.FailedJobRetryResponse;
import com.ilro.backend.domain.admin.dto.FailedJobType;
import com.ilro.backend.domain.admin.dto.IntegrationStatusResponse;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse;
import com.ilro.backend.domain.admin.service.FailedJobService;
import com.ilro.backend.domain.admin.service.IntegrationStatusService;
import com.ilro.backend.domain.admin.service.UsageStatsService;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

// 연동 운영 (O-07·O-08·O-12, 명세 4.8, BE-20) - 실패 작업·재처리·연동 상태·이용 집계. 운영자 전체(STAFF 포함)
@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminOperationsController {

    private final FailedJobService failedJobService;
    private final IntegrationStatusService integrationStatusService;
    private final UsageStatsService usageStatsService;

    // 연동 상태 - AI·문자·푸시·지도가 요즘 잘 되는지
    @GetMapping("/integrations/status")
    public ApiResponse<IntegrationStatusResponse> integrationStatus(AuthPrincipal principal) {
        return ApiResponse.onSuccess(integrationStatusService.status(principal));
    }

    // 실패 작업 목록 - type은 필수 (MESSAGE·AI·NOTIFICATION·PHOTO), 최근 것부터
    @GetMapping("/failed-jobs")
    public ApiResponse<FailedJobListResponse> failedJobs(AuthPrincipal principal,
                                                         @RequestParam FailedJobType type,
                                                         @RequestParam(required = false) Integer page,
                                                         @RequestParam(required = false) Integer size) {
        return ApiResponse.onSuccess(failedJobService.list(principal, type, page, size));
    }

    // 실패 작업 재처리 - 지금은 알림(NOTIFICATION)만 실제로 다시 보냄
    @PostMapping("/failed-jobs/{type}/{jobId}/retry")
    public ApiResponse<FailedJobRetryResponse> retry(AuthPrincipal principal, @PathVariable FailedJobType type,
                                                     @PathVariable Long jobId) {
        return ApiResponse.onSuccess(failedJobService.retry(principal, type, jobId));
    }

    // 이용 집계 - from·to는 한국 날짜(둘 다 포함, 한 번에 31일까지), 안 보내면 오늘까지 7일. ownerId 없으면 활동 있는 업체 전부
    @GetMapping("/stats/usage")
    public ApiResponse<UsageStatsResponse> usage(
            AuthPrincipal principal,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long ownerId) {
        return ApiResponse.onSuccess(usageStatsService.usage(principal, from, to, ownerId));
    }
}
