package com.ilro.backend.domain.admin.controller;

import com.ilro.backend.domain.admin.service.AdminRulesService;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.ApiResponse;
import com.ilro.backend.infra.ai.AiRulesClient.RulesCurrent;
import com.ilro.backend.infra.ai.AiRulesClient.RulesHistory;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

// 업무 규칙 조회·이력 (O-11·O-13, 명세 5.7, BE-24) - 조회만. 수정·적용·복구 API는 없음 (같은 경로 POST·PUT·DELETE는 405)
@RestController
@RequestMapping("/api/v1/admin/rules")
@RequiredArgsConstructor
public class AdminRulesController {

    private final AdminRulesService adminRulesService;

    // 지금 AI 서버에 실제로 배포된 규칙·버전
    @GetMapping("/current")
    public ApiResponse<RulesCurrent> current(AuthPrincipal principal) {
        return ApiResponse.onSuccess(adminRulesService.current(principal));
    }

    // 규칙 변경·배포 이력 - 병합만 되고 배포 안 된 변경은 deployed=false
    @GetMapping("/history")
    public ApiResponse<RulesHistory> history(AuthPrincipal principal,
                                             @RequestParam(required = false) Integer page,
                                             @RequestParam(required = false) Integer size) {
        return ApiResponse.onSuccess(adminRulesService.history(principal, page, size));
    }
}
