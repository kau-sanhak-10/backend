package com.ilro.backend.domain.admin.service;

import com.ilro.backend.domain.admin.dto.UsageStatsResponse;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.Ai;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.OwnerUsage;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.Tokens;
import com.ilro.backend.domain.admin.dto.UsageStatsResponse.Usage;
import com.ilro.backend.domain.admin.repository.UsageStatsQueries;
import com.ilro.backend.domain.admin.repository.UsageStatsQueries.Row;
import com.ilro.backend.domain.ai.entity.AiStage;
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
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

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
        var byOwner = rows.stream().collect(Collectors.groupingBy(Row::ownerId, LinkedHashMap::new, Collectors.toList()));
        List<OwnerUsage> owners = byOwner.values().stream()
                .map(group -> new OwnerUsage(group.getFirst().ownerId(), group.getFirst().businessName(),
                        usage(List.of(group.getFirst()), group)))
                .toList();
        List<Row> unique = byOwner.values().stream().map(List::getFirst).toList();
        return new UsageStatsResponse(first, last, clock.instant(), usage(unique, rows), owners);
    }

    private static Usage usage(List<Row> owners, List<Row> stages) {
        var byStage = new EnumMap<AiStage, Ai>(AiStage.class);
        for (AiStage stage : AiStage.values()) {
            byStage.put(stage, ai(stages.stream().filter(row -> row.stage() == stage).toList()));
        }
        return new Usage(sum(owners, Row::inquiries), sum(owners, Row::reservations),
                sum(owners, Row::confirmed), sum(owners, Row::completed), sum(owners, Row::canceled),
                sum(owners, Row::handoffs), sum(owners, Row::followUps), sum(owners, Row::interventions),
                sum(owners, Row::autoBooked), ai(stages), byStage);
    }

    private static long sum(List<Row> rows, ToLongFunction<Row> field) {
        return rows.stream().mapToLong(field).sum();
    }

    // 호출시간이 기록된 행의 합계와 개수로 계산한다. 업체·단계별 평균을 다시 평균 내지 않는다.
    private static Ai ai(List<Row> rows) {
        long count = sum(rows, Row::latencyCount);
        long avg = count == 0 ? 0 : Math.round((double) sum(rows, Row::latencySum) / count);
        return new Ai(sum(rows, Row::calls), sum(rows, Row::firstCalls), sum(rows, Row::retries),
                sum(rows, Row::failed), sum(rows, Row::timeout), sum(rows, Row::invalidOutput), sum(rows, Row::stale),
                new Tokens(sum(rows, Row::firstInput), sum(rows, Row::firstOutput)),
                new Tokens(sum(rows, Row::retryInput), sum(rows, Row::retryOutput)),
                sum(rows, Row::retryLatency), avg, rows.stream().mapToLong(Row::latencyMax).max().orElse(0));
    }
}
