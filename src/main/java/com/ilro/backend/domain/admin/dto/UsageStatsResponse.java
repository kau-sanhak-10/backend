package com.ilro.backend.domain.admin.dto;

import com.ilro.backend.domain.ai.entity.AiStage;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

// 이용 집계 (O-12, 명세 4.8) - 업체별 문의·예약·AI 처리량·오류·호출시간
// from·to: 한국 날짜 (둘 다 포함) / total: 아래 업체들을 모두 더한 값 / owners: 업체 ID 순
// 숫자만 - 고객 이름·번호·대화 내용은 없음
public record UsageStatsResponse(LocalDate from, LocalDate to, Instant observedAt, Usage total, List<OwnerUsage> owners) {

    public record OwnerUsage(Long ownerId, String businessName, Usage usage) {
    }

    // 기간에 생성된 문의와 예약은 별도 집계. 자동예약 분모는 신규 문의, 분자는 조회 시점까지
    // 이관·사장님 답변·정보 수정 없이 예약을 확정한 문의 (취소 제외, 방문 완료 포함).
    public record Usage(long inquiries, long reservations, long confirmedReservations, long completedReservations,
                        long canceledReservations, long handoffInquiries, long followUpInquiries,
                        long ownerInterventions, long autoBookedInquiries, Ai ai, Map<AiStage, Ai> aiByStage) {
    }

    // AI 서버 호출 (ai_decision 한 행 = 호출 한 번)
    //   calls = firstCalls + retries. 재시도: 같은 입력을 다시 부른 것 (처음 요청 ID를 이어 씀 - AiAnalysisStore.prepare)
    //   failed·timeout·invalidOutput: 실패 종류별 / stale: 새 입력이 와서 결과를 버림 (호출은 함)
    //   firstCallTokens·retryTokens: 토큰은 AI 서버가 성공 응답에만 알려 줌 - 실패한 호출의 토큰은 셀 수 없음
    //     그래서 실패한 재시도의 비용은 retries(횟수)·retryLatencyMs(시간)로 봄
    //   avgLatencyMs·maxLatencyMs: 걸린 시간이 기록된 호출만, 호출이 없으면 0
    public record Ai(long calls, long firstCalls, long retries, long failed, long timeout, long invalidOutput,
                     long stale, Tokens firstCallTokens, Tokens retryTokens, long retryLatencyMs, long avgLatencyMs,
                     long maxLatencyMs) {
    }

    public record Tokens(long input, long output) {
    }
}
