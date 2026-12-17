package com.ilro.backend.domain.admin.repository;

import com.ilro.backend.domain.ai.entity.AiStage;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

// 이용 집계 (O-12, 명세 4.8, BE-20) - 업체별로 한 번에 셈 (SQL 하나)
// 첫 호출·재시도 구분: 같은 문의의 같은 요청 ID 안에서 가장 먼저 생긴 행이 첫 호출, 나머지는 재시도
//   (같은 입력을 다시 부를 때 처음 요청 ID를 이어 씀 - AiAnalysisStore.prepare) 요청 ID가 없는 예전 행은 각각 첫 호출
//   재시도의 첫 호출이 기간 바로 앞에 있을 수 있어 하루 앞까지 읽어 순번을 매긴 뒤 기간 안의 행만 셈
//   (같은 요청 ID를 다시 쓰는 건 놓친 분석 다시 하기 SWEEP_WITHIN 24시간 안)
// 기간 안에 문의·예약·AI 호출이 하나라도 있는 업체만 - ownerId를 주면 활동이 없어도 그 업체 한 줄 (0으로)
@Repository
@RequiredArgsConstructor
public class UsageStatsQueries {

    static final Duration RETRY_LOOKBACK = Duration.ofDays(1);
    // ownerId를 안 줬을 때 - 실제 업체 ID와 겹치지 않는 값
    private static final long ALL_OWNERS = -1L;

    private static final String SQL = """
            WITH ai AS (
                SELECT i.owner_id, d.stage, d.status, d.input_tokens, d.output_tokens, d.latency_ms, d.created_at,
                       ROW_NUMBER() OVER (PARTITION BY d.inquiry_id, d.stage, d.request_id,
                                          CASE WHEN d.request_id IS NULL THEN d.id END
                                          ORDER BY d.id) AS attempt
                FROM ai_decision d JOIN inquiry i ON i.id = d.inquiry_id
                WHERE d.created_at >= :scanFrom AND d.created_at < :to
                  AND (:ownerId = -1 OR i.owner_id = :ownerId)
            ), ai_stats AS (
                SELECT owner_id, stage,
                       count(*) AS calls,
                       count(*) FILTER (WHERE attempt = 1) AS first_calls,
                       count(*) FILTER (WHERE attempt > 1) AS retries,
                       count(*) FILTER (WHERE status = 'FAILED') AS failed,
                       count(*) FILTER (WHERE status = 'TIMEOUT') AS timeout,
                       count(*) FILTER (WHERE status = 'INVALID_OUTPUT') AS invalid_output,
                       count(*) FILTER (WHERE status = 'STALE') AS stale,
                       coalesce(sum(input_tokens) FILTER (WHERE attempt = 1), 0) AS first_input,
                       coalesce(sum(output_tokens) FILTER (WHERE attempt = 1), 0) AS first_output,
                       coalesce(sum(input_tokens) FILTER (WHERE attempt > 1), 0) AS retry_input,
                       coalesce(sum(output_tokens) FILTER (WHERE attempt > 1), 0) AS retry_output,
                       coalesce(sum(latency_ms) FILTER (WHERE attempt > 1), 0) AS retry_latency,
                       coalesce(sum(latency_ms), 0) AS latency_sum,
                       count(latency_ms) AS latency_count,
                       coalesce(max(latency_ms), 0) AS latency_max
                FROM ai WHERE created_at >= :from
                GROUP BY owner_id, stage
            ), cohort AS (
                SELECT id, owner_id FROM inquiry
                WHERE created_at >= :from AND created_at < :to AND (:ownerId = -1 OR owner_id = :ownerId)
            ), events AS (
                SELECT d.inquiry_id, d.created_at,
                       CASE WHEN d.action IN ('ASK_MORE_INFO','REQUEST_IMAGE') THEN 'ASK' ELSE 'HANDOFF' END AS kind
                FROM ai_decision d JOIN cohort i ON i.id = d.inquiry_id
                WHERE d.status = 'SUCCESS' AND d.stage = 'DECIDE'
                  AND d.action IN ('ASK_MORE_INFO','REQUEST_IMAGE','ESCALATE_TO_OWNER','COMPLETE')
                UNION ALL
                SELECT h.inquiry_id, h.created_at, 'HANDOFF' FROM handoff_request h JOIN cohort i ON i.id = h.inquiry_id
                UNION ALL
                SELECT n.ref_id, n.created_at, 'HANDOFF' FROM notification n
                JOIN cohort i ON i.id = n.ref_id AND i.owner_id = n.owner_id
                WHERE n.ref_type = 'INQUIRY' AND n.recipient = 'OWNER' AND n.event_type = 'NEEDS_CHECK'
                  AND n.channel = 'IN_APP' AND n.created_at >= :from
                UNION ALL
                SELECT m.inquiry_id, m.created_at, 'OWNER' FROM message m JOIN cohort i ON i.id = m.inquiry_id
                WHERE m.sender = 'OWNER' AND m.delivery_status = 'SENT'
                UNION ALL
                SELECT f.inquiry_id, f.created_at, 'OWNER' FROM inquiry_field f JOIN cohort i ON i.id = f.inquiry_id
                WHERE f.source = 'OWNER'
                UNION ALL
                SELECT r.inquiry_id, r.created_at, 'BOOKED' FROM reservation r
                JOIN cohort i ON i.id = r.inquiry_id AND i.owner_id = r.owner_id
                WHERE NOT r.is_manual AND r.status IN ('CONFIRMED','COMPLETED')
            ), first_events AS (
                SELECT inquiry_id,
                       min(created_at) FILTER (WHERE kind = 'HANDOFF') AS handoff_at,
                       min(created_at) FILTER (WHERE kind = 'OWNER') AS owner_at,
                       min(created_at) FILTER (WHERE kind = 'BOOKED') AS booked_at,
                       bool_or(kind = 'ASK') AS asked
                FROM events GROUP BY inquiry_id
            ), inq AS (
                SELECT i.owner_id, count(*) AS inquiries, count(e.handoff_at) AS handoffs,
                       count(e.owner_at) AS interventions, count(*) FILTER (WHERE e.asked) AS follow_ups,
                       count(e.booked_at) FILTER (WHERE (e.handoff_at IS NULL OR e.handoff_at > e.booked_at)
                           AND (e.owner_at IS NULL OR e.owner_at > e.booked_at)) AS auto_booked
                FROM cohort i LEFT JOIN first_events e ON e.inquiry_id = i.id
                GROUP BY owner_id
            ), res AS (
                SELECT owner_id, count(*) AS reservations,
                       count(*) FILTER (WHERE status = 'CONFIRMED') AS confirmed,
                       count(*) FILTER (WHERE status = 'COMPLETED') AS completed,
                       count(*) FILTER (WHERE status = 'CANCELED') AS canceled
                FROM reservation
                WHERE created_at >= :from AND created_at < :to AND (:ownerId = -1 OR owner_id = :ownerId)
                GROUP BY owner_id
            )
            SELECT o.id AS owner_id, o.business_name AS business_name,
                   coalesce(inq.inquiries, 0) AS inquiries, coalesce(res.reservations, 0) AS reservations,
                   coalesce(res.confirmed, 0) AS confirmed, coalesce(res.completed, 0) AS completed,
                   coalesce(res.canceled, 0) AS canceled, coalesce(inq.handoffs, 0) AS handoffs,
                   coalesce(inq.interventions, 0) AS interventions, coalesce(inq.follow_ups, 0) AS follow_ups,
                   coalesce(inq.auto_booked, 0) AS auto_booked, a.stage,
                   coalesce(a.calls, 0) AS calls, coalesce(a.first_calls, 0) AS first_calls,
                   coalesce(a.retries, 0) AS retries, coalesce(a.failed, 0) AS failed,
                   coalesce(a.timeout, 0) AS timeout, coalesce(a.invalid_output, 0) AS invalid_output,
                   coalesce(a.stale, 0) AS stale,
                   coalesce(a.first_input, 0) AS first_input, coalesce(a.first_output, 0) AS first_output,
                   coalesce(a.retry_input, 0) AS retry_input, coalesce(a.retry_output, 0) AS retry_output,
                   coalesce(a.retry_latency, 0) AS retry_latency, coalesce(a.latency_sum, 0) AS latency_sum,
                   coalesce(a.latency_count, 0) AS latency_count, coalesce(a.latency_max, 0) AS latency_max
            FROM owner o
            LEFT JOIN inq ON inq.owner_id = o.id
            LEFT JOIN res ON res.owner_id = o.id
            LEFT JOIN ai_stats a ON a.owner_id = o.id
            WHERE (:ownerId = -1 AND (inq.owner_id IS NOT NULL OR res.owner_id IS NOT NULL OR a.owner_id IS NOT NULL))
               OR o.id = :ownerId
            ORDER BY o.id, a.stage
            """;

    private final EntityManager entityManager;

    // 단계별 한 줄. 같은 업체의 문의·예약 건수는 한 번만 합산한다.
    public record Row(Long ownerId, String businessName, long inquiries, long reservations, long confirmed,
                      long completed, long canceled, long handoffs, long followUps, long interventions,
                      long autoBooked, AiStage stage, long calls,
                      long firstCalls, long retries, long failed, long timeout, long invalidOutput, long stale,
                      long firstInput, long firstOutput, long retryInput, long retryOutput, long retryLatency,
                      long latencySum, long latencyCount, long latencyMax) {
    }

    // [from, to) - 시각 기준, ownerId가 null이면 활동 있는 업체 전부
    @SuppressWarnings("unchecked")
    public List<Row> find(Instant from, Instant to, Long ownerId) {
        List<Tuple> rows = entityManager.createNativeQuery(SQL, Tuple.class)
                .setParameter("scanFrom", from.minus(RETRY_LOOKBACK))
                .setParameter("from", from)
                .setParameter("to", to)
                .setParameter("ownerId", ownerId == null ? ALL_OWNERS : ownerId)
                .getResultList();
        return rows.stream().map(UsageStatsQueries::row).toList();
    }

    private static Row row(Tuple t) {
        String stage = t.get("stage", String.class);
        return new Row(number(t, "owner_id"), t.get("business_name", String.class), number(t, "inquiries"),
                number(t, "reservations"), number(t, "confirmed"), number(t, "completed"), number(t, "canceled"),
                number(t, "handoffs"), number(t, "follow_ups"), number(t, "interventions"), number(t, "auto_booked"),
                stage == null ? null : AiStage.valueOf(stage), number(t, "calls"), number(t, "first_calls"), number(t, "retries"),
                number(t, "failed"), number(t, "timeout"), number(t, "invalid_output"), number(t, "stale"),
                number(t, "first_input"), number(t, "first_output"), number(t, "retry_input"),
                number(t, "retry_output"), number(t, "retry_latency"), number(t, "latency_sum"),
                number(t, "latency_count"), number(t, "latency_max"));
    }

    // 네이티브 쿼리의 숫자는 종류가 제각각 (count → Long, sum → BigDecimal 등)
    private static long number(Tuple t, String alias) {
        return ((Number) t.get(alias)).longValue();
    }
}
