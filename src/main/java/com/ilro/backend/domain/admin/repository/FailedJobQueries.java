package com.ilro.backend.domain.admin.repository;

import com.ilro.backend.domain.admin.dto.FailedJobListResponse.Item;
import com.ilro.backend.domain.admin.dto.FailedJobType;
import com.ilro.backend.domain.ai.entity.AiDecisionStatus;
import com.ilro.backend.domain.inquiry.entity.MessageDeliveryStatus;
import com.ilro.backend.domain.inquiry.entity.PhotoUploadStatus;
import com.ilro.backend.domain.notification.entity.NotificationChannel;
import com.ilro.backend.domain.notification.entity.NotificationRefType;
import com.ilro.backend.domain.notification.entity.NotificationSendStatus;
import com.ilro.backend.global.common.util.KstTime;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import jakarta.persistence.TypedQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

// 실패 작업 목록·연동 상태 조회 (O-07, 명세 4.8) - 네 테이블의 실패 행에서 화면에 쓸 칸만 골라 읽음
// 엔티티를 통째로 읽지 않음: 대화 원문(message.content)·AI 입출력(input_snapshot·output_raw)은 메모리에도 올리지 않음
// 최근 것부터 (id 내림차순)
@Repository
@RequiredArgsConstructor
public class FailedJobQueries {

    // AI 실패로 보는 상태 - STALE은 새 입력에 밀려 버린 결과라 뺌
    public static final List<AiDecisionStatus> AI_FAILURES =
            List.of(AiDecisionStatus.FAILED, AiDecisionStatus.TIMEOUT, AiDecisionStatus.INVALID_OUTPUT);

    // 실패한 알림 - FAILED, 또는 운영자 재처리가 잡아 둔 채(PENDING·시도 1번 이상) 잡아 둔 시간이 지난 것
    // 뒤의 것은 보내는 도중 서버가 꺼져 결과를 못 적은 경우 (Notification.claimForAdminRetry) - 다시 누를 수 있음
    private static final String NOTIFICATION_FAILED = "(n.sendStatus = :failed or (n.sendStatus = :pending "
            + "and n.attemptCount > 0 and n.nextAttemptAt <= :now))";

    private final EntityManager entityManager;

    // 이번 쪽의 행과 전체 개수
    public record Found(List<Item> content, long total) {
    }

    // now: 알림 - 운영자 재처리가 잡아 둔 채 시간이 지난 것(보내다 서버가 꺼짐)도 실패로 보여 주려고
    public Found find(FailedJobType type, int page, int size, Instant now) {
        return switch (type) {
            case MESSAGE -> query(
                    "select m.id as jobId, i.owner.id as ownerId, i.id as inquiryId, m.deliveryStatus as status, "
                            + "m.createdAt as createdAt "
                            + "from Message m join m.inquiry i where m.deliveryStatus = :status order by m.id desc",
                    "select count(m) from Message m where m.deliveryStatus = :status",
                    Map.of("status", MessageDeliveryStatus.FAILED), page, size,
                    row -> new Item(row.get("jobId", Long.class), row.get("ownerId", Long.class),
                            row.get("inquiryId", Long.class), null, name(row), null, null, null, null, null, null,
                            at(row, "createdAt")));
            case AI -> query(
                    "select d.id as jobId, i.owner.id as ownerId, i.id as inquiryId, d.status as status, "
                            + "d.errorMessage as errorCode, d.createdAt as createdAt "
                            + "from AiDecision d join d.inquiry i where d.status in :statuses order by d.id desc",
                    "select count(d) from AiDecision d where d.status in :statuses",
                    Map.of("statuses", AI_FAILURES), page, size,
                    row -> new Item(row.get("jobId", Long.class), row.get("ownerId", Long.class),
                            row.get("inquiryId", Long.class), null, name(row), row.get("errorCode", String.class),
                            null, null, null, null, null, at(row, "createdAt")));
            case NOTIFICATION -> query(
                    "select n.id as jobId, n.owner.id as ownerId, n.refType as refType, n.refId as refId, "
                            + "n.sendStatus as status, n.channel as channel, n.eventType as eventType, "
                            + "n.recipient as recipient, n.attemptCount as attemptCount, "
                            + "n.nextAttemptAt as nextAttemptAt, n.createdAt as createdAt "
                            + "from Notification n where " + NOTIFICATION_FAILED + " order by n.id desc",
                    "select count(n) from Notification n where " + NOTIFICATION_FAILED,
                    Map.of("failed", NotificationSendStatus.FAILED, "pending", NotificationSendStatus.PENDING,
                            "now", now), page, size,
                    FailedJobQueries::notification);
            case PHOTO -> query(
                    "select p.id as jobId, i.owner.id as ownerId, i.id as inquiryId, p.uploadStatus as status, "
                            + "p.createdAt as createdAt "
                            + "from Photo p join p.inquiry i where p.uploadStatus = :status order by p.id desc",
                    "select count(p) from Photo p where p.uploadStatus = :status",
                    Map.of("status", PhotoUploadStatus.FAILED), page, size,
                    row -> new Item(row.get("jobId", Long.class), row.get("ownerId", Long.class),
                            row.get("inquiryId", Long.class), null, name(row), null, null, null, null, null, null,
                            at(row, "createdAt")));
        };
    }

    // ---------- 연동 상태 (O-07 integrations/status) ----------

    // since 뒤에 만든 행 기준 - calls: 호출(시도) 수, failures: 그중 실패, lastFailureAt: 마지막 실패 (모르면 null)
    public record Counts(long calls, long failures, Instant lastFailureAt) {
    }

    // AI 호출 - ai_decision 한 행이 AI 서버 호출 한 번 (STALE도 부른 것이라 호출 수에는 넣음)
    public Counts aiCalls(Instant since) {
        long calls = entityManager.createQuery(
                        "select count(d) from AiDecision d where d.createdAt >= :since", Long.class)
                .setParameter("since", since)
                .getSingleResult();
        long failures = entityManager.createQuery(
                        "select count(d) from AiDecision d where d.createdAt >= :since and d.status in :failures",
                        Long.class)
                .setParameter("since", since)
                .setParameter("failures", AI_FAILURES)
                .getSingleResult();
        Instant lastFailureAt = entityManager.createQuery(
                        "select max(d.createdAt) from AiDecision d where d.createdAt >= :since and d.status in :failures",
                        Instant.class)
                .setParameter("since", since)
                .setParameter("failures", AI_FAILURES)
                .getSingleResult();
        return new Counts(calls, failures, lastFailureAt);
    }

    // 채널(문자·푸시)별 발송 시도 - 알림 행이 아니라 보낸 횟수(attempt_count)로 셈
    //   재시도는 같은 행의 횟수만 올리므로: 시도 = 횟수의 합, 성공 = SENT 행 수(행마다 마지막 한 번만 성공),
    //   실패 = 시도 - 성공. 예) 두 번 실패하고 세 번째에 보낸 문자 → 시도 3·실패 2
    // 시도마다 시각이 남지 않아 기간은 알림을 만든 시각(createdAt)으로 자름 - 그래서 lastFailureAt도 비움
    public Counts deliveries(NotificationChannel channel, Instant since) {
        long calls = entityManager.createQuery(
                        "select coalesce(sum(n.attemptCount), 0) from Notification n where n.channel = :channel "
                                + "and n.createdAt >= :since", Long.class)
                .setParameter("channel", channel)
                .setParameter("since", since)
                .getSingleResult();
        long sent = entityManager.createQuery(
                        "select count(n) from Notification n where n.channel = :channel and n.createdAt >= :since "
                                + "and n.sendStatus = :sent and n.attemptCount > 0", Long.class)
                .setParameter("channel", channel)
                .setParameter("since", since)
                .setParameter("sent", NotificationSendStatus.SENT)
                .getSingleResult();
        return new Counts(calls, calls - sent, null);
    }

    // 알림은 ref_id가 문의 또는 예약 - 종류에 맞는 칸에 넣음
    private static Item notification(Tuple row) {
        Long refId = row.get("refId", Long.class);
        NotificationRefType refType = row.get("refType", NotificationRefType.class);
        return new Item(row.get("jobId", Long.class), row.get("ownerId", Long.class),
                refType == NotificationRefType.INQUIRY ? refId : null,
                refType == NotificationRefType.RESERVATION ? refId : null,
                name(row), null,
                ((Enum<?>) row.get("channel")).name(),
                ((Enum<?>) row.get("eventType")).name(),
                ((Enum<?>) row.get("recipient")).name(),
                row.get("attemptCount", Integer.class),
                at(row, "nextAttemptAt"), at(row, "createdAt"));
    }

    private Found query(String select, String count, Map<String, Object> params, int page, int size,
                        Function<Tuple, Item> mapper) {
        TypedQuery<Tuple> rows = entityManager.createQuery(select, Tuple.class)
                .setFirstResult(page * size)
                .setMaxResults(size);
        TypedQuery<Long> total = entityManager.createQuery(count, Long.class);
        params.forEach((key, value) -> {
            rows.setParameter(key, value);
            total.setParameter(key, value);
        });
        return new Found(rows.getResultList().stream().map(mapper).toList(), total.getSingleResult());
    }

    private static String name(Tuple row) {
        return ((Enum<?>) row.get("status")).name();
    }

    private static OffsetDateTime at(Tuple row, String alias) {
        return KstTime.of(row.get(alias, Instant.class));
    }
}
