package com.ilro.backend.domain.admin.service;

import com.ilro.backend.domain.admin.dto.UsageStatsResponse;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.Ai;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.OwnerUsage;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.Tokens;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.Usage;
import com.ilro.backend.domain.admin.repository.UsageStatsQueries;
import com.ilro.backend.domain.admin.repository.UsageStatsQueries.Row;
import com.ilro.backend.domain.owner.repository.OwnerRepository;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.response.FieldErrorResponse;
import com.ilro.backend.global.common.util.KstTime;
import com.ilro.backend.global.exception.BusinessException;
import com.ilro.backend.global.exception.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

// 이용 집계 (O-12, 명세 4.8, BE-20) - 업체별 문의·예약·AI 처리량·오류·호출시간, 운영자 전체(STAFF 포함)
// 기간: 한국 날짜 from~to (둘 다 포함, 한 번에 31일까지), 안 보내면 오늘까지 7일 (접근 기록 조회와 같은 규칙)
// 없는 업체 ID는 404 - 0으로 채운 한 줄을 돌려주면 "활동 없음"으로 읽힘
@Service
@RequiredArgsConstructor
public class UsageStatsService {

    static final int MAX_DAYS = 31;
    private static final int DEFAULT_DAYS = 7;

    private final AdminAccess adminAccess;
    private final UsageStatsQueries queries;
    private final OwnerRepository ownerRepository;
    private final Clock clock;

    @Transactional(readOnly = true)
    public UsageStatsResponse usage(AuthPrincipal principal, LocalDate from, LocalDate to, Long ownerId) {
        adminAccess.require(principal);
        LocalDate last = to != null ? to : LocalDate.now(clock.withZone(KstTime.ZONE));
        LocalDate first = from != null ? from : last.minusDays(DEFAULT_DAYS - 1L);

        List<FieldErrorResponse> errors = new ArrayList<>();
        if (first.isAfter(last)) {
            errors.add(new FieldErrorResponse("from", "to보다 늦을 수 없습니다"));
        } else if (ChronoUnit.DAYS.between(first, last) + 1 > MAX_DAYS) {
            errors.add(new FieldErrorResponse("to", "한 번에 " + MAX_DAYS + "일까지 조회할 수 있습니다"));
        }
        if (ownerId != null && ownerId < 1) {
            errors.add(new FieldErrorResponse("ownerId", "업체 ID 형식이 아닙니다"));
        }
        if (!errors.isEmpty()) {
            throw new BusinessException(CommonErrorCode.INVALID_INPUT, errors);
        }
        if (ownerId != null && !ownerRepository.existsById(ownerId)) {
            throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
        }

        List<Row> rows = queries.find(first.atStartOfDay(KstTime.ZONE).toInstant(),
                last.plusDays(1).atStartOfDay(KstTime.ZONE).toInstant(), ownerId);
        List<OwnerUsage> owners = rows.stream()
                .map(row -> new OwnerUsage(row.ownerId(), row.businessName(), usage(row)))
                .toList();
        return new UsageStatsResponse(first, last, usage(total(rows)), owners);
    }

    // 업체 줄을 모두 더함 - 최대 호출시간은 가장 큰 값, 평균은 합계/개수로 다시 냄
    private static Row total(List<Row> rows) {
        return rows.stream().reduce(new Row(null, null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                (a, b) -> new Row(null, null, a.inquiries() + b.inquiries(), a.reservations() + b.reservations(),
                        a.calls() + b.calls(), a.firstCalls() + b.firstCalls(), a.retries() + b.retries(),
                        a.failed() + b.failed(), a.timeout() + b.timeout(), a.invalidOutput() + b.invalidOutput(),
                        a.stale() + b.stale(), a.firstInput() + b.firstInput(), a.firstOutput() + b.firstOutput(),
                        a.retryInput() + b.retryInput(), a.retryOutput() + b.retryOutput(),
                        a.retryLatency() + b.retryLatency(), a.latencySum() + b.latencySum(),
                        a.latencyCount() + b.latencyCount(), Math.max(a.latencyMax(), b.latencyMax())));
    }

    private static Usage usage(Row row) {
        long avgLatency = row.latencyCount() == 0 ? 0 : Math.round((double) row.latencySum() / row.latencyCount());
        return new Usage(row.inquiries(), row.reservations(), new Ai(row.calls(), row.firstCalls(), row.retries(),
                row.failed(), row.timeout(), row.invalidOutput(), row.stale(),
                new Tokens(row.firstInput(), row.firstOutput()), new Tokens(row.retryInput(), row.retryOutput()),
                row.retryLatency(), avgLatency, row.latencyMax()));
    }
}
