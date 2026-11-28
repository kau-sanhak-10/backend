package com.ilro.backend.domain.admin.controller;

import com.ilro.backend.domain.admin.dto.FailedJobListResponse;
import com.ilro.backend.domain.admin.dto.FailedJobType;
import com.ilro.backend.domain.admin.service.FailedJobService;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// 연동 운영 (O-07·O-08·O-12, 명세 4.8, BE-20) - 실패 작업·재처리·연동 상태·이용 집계. 운영자 전체(STAFF 포함)
@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
public class AdminOperationsController {

    private final FailedJobService failedJobService;

    // 실패 작업 목록 - type은 필수 (MESSAGE·AI·NOTIFICATION·PHOTO), 최근 것부터
    @GetMapping("/failed-jobs")
    public ApiResponse<FailedJobListResponse> failedJobs(AuthPrincipal principal,
                                                         @RequestParam FailedJobType type,
                                                         @RequestParam(required = false) Integer page,
                                                         @RequestParam(required = false) Integer size) {
        return ApiResponse.onSuccess(failedJobService.list(principal, type, page, size));
    }
}
