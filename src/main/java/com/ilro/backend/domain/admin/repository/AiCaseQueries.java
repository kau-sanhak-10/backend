package com.ilro.backend.domain.admin.repository;

import com.ilro.backend.domain.admin.dto.AiCaseListResponse.Correction;
import com.ilro.backend.domain.admin.dto.AiCaseListResponse.Item;
import com.ilro.backend.domain.admin.dto.AiCaseListResponse.Review;
import com.ilro.backend.domain.admin.entity.AiCasePriority;
import com.ilro.backend.domain.admin.dto.AiCaseReviewRequest;
import com.ilro.backend.domain.admin.entity.AiCaseReviewStatus;
import com.ilro.backend.domain.admin.dto.AiCaseType;
import com.ilro.backend.domain.admin.entity.AiErrorCategory;
import com.ilro.backend.domain.inquiry.entity.InquiryFieldKey;
import com.ilro.backend.global.common.util.KstTime;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

// AI 오류 사례 조회·검토 저장 (O-10, 명세 4.8, BE-23)
// 화면에 쓸 칸만 골라 읽음 - 대화·AI 입출력 원문(input_snapshot·output_raw)은 메모리에도 올리지 않음
// 사례로 잡는 기록: 실패 / AI가 사람에게 넘김 / AI가 적은 값이 나중에 바뀜 / 이미 검토를 저장한 기록
@Repository
@RequiredArgsConstructor
public class AiCaseQueries {

    // 실패 - STALE은 새 입력에 밀려 버린 결과라 뺌 (FailedJobQueries.AI_FAILURES와 같은 기준)
    private static final String FAILURE = "d.status IN ('FAILED', 'TIMEOUT', 'INVALID_OUTPUT')";
    private static final String HANDOFF = "(d.status = 'SUCCESS' AND d.action = 'ESCALATE_TO_OWNER')";

    // AI가 확인됨으로 적은 값(f) 다음에 확인된 값(g)이 다르면 고쳐진 것
    //   미확인으로 둔 행(값 충돌 등)은 건너뜀 - AI가 그 값이라고 한 적이 없거나, 아직 누가 고친 것이 아니라서
    private static final String CORRECTION_ROWS = "FROM inquiry_field f JOIN LATERAL ("
            + "SELECT n.field_value, n.source FROM inquiry_field n "
            + "WHERE n.inquiry_id = f.inquiry_id AND n.field_key = f.field_key AND n.id > f.id "
            + "AND n.status = 'CONFIRMED' ORDER BY n.id LIMIT 1) g ON true "
            + "WHERE f.status = 'CONFIRMED' AND f.field_value IS NOT NULL "
            + "AND g.field_value IS DISTINCT FROM f.field_value";
    private static final String CORRECTED = "EXISTS (SELECT 1 " + CORRECTION_ROWS + " AND f.ai_decision_id = d.id)";

    private static final String COLUMNS = "SELECT d.id, i.owner_id, d.inquiry_id, d.stage, d.failed_stage, d.status, "
            + "d.error_message, d.action, d.rule_reason, d.decided_by, d.model_name, d.prompt_version, "
            + "d.rule_version, d.manual_version, d.latency_ms, d.created_at, "
            + FAILURE + " AS is_failure, " + HANDOFF + " AS is_handoff, " + CORRECTED + " AS is_corrected, "
            + "r.review_status, r.error_category, r.priority, r.memo, r.reviewed_by, r.reviewed_at ";
    private static final String TABLES = "FROM ai_decision d JOIN inquiry i ON i.id = d.inquiry_id "
            + "LEFT JOIN ai_case_review r ON r.ai_decision_id = d.id ";

    private final NamedParameterJdbcTemplate jdbc;

    // 이번 쪽의 행과 전체 개수
    public record Found(List<Item> content, long total) {
    }

    // caseType이 없으면 사례로 잡힌 기록 전부, reviewStatus가 없으면 검토 여부와 상관없이
    public Found find(AiCaseType caseType, AiCaseReviewStatus reviewStatus, Long ownerId, int page, int size) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        StringBuilder where = new StringBuilder("WHERE ");
        where.append(caseType == null
                ? "(" + FAILURE + " OR " + HANDOFF + " OR " + CORRECTED + " OR r.id IS NOT NULL)"
                : switch (caseType) {
                    case FAILURE -> FAILURE;
                    case HANDOFF -> HANDOFF;
                    case CORRECTED -> CORRECTED;
                });
        if (reviewStatus == AiCaseReviewStatus.UNREVIEWED) {
            where.append(" AND r.id IS NULL");
        } else if (reviewStatus != null) {
            where.append(" AND r.review_status = :reviewStatus");
            params.addValue("reviewStatus", reviewStatus.name());
        }
        if (ownerId != null) {
            where.append(" AND i.owner_id = :ownerId");
            params.addValue("ownerId", ownerId);
        }
        Long total = jdbc.queryForObject("SELECT count(*) " + TABLES + where, params, Long.class);
        params.addValue("limit", size).addValue("offset", (long) page * size);
        List<Row> rows = jdbc.query(COLUMNS + TABLES + where + " ORDER BY d.id DESC LIMIT :limit OFFSET :offset",
                params, AiCaseQueries::row);
        return new Found(items(rows), total == null ? 0 : total);
    }

    // 판단 기록 1건 - 사례로 잡히지 않은 기록도 돌려줌 (검토를 저장한 직후 다시 읽을 때 씀)
    public Optional<Item> findOne(long decisionId) {
        List<Row> rows = jdbc.query(COLUMNS + TABLES + "WHERE d.id = :id",
                new MapSqlParameterSource("id", decisionId), AiCaseQueries::row);
        return items(rows).stream().findFirst();
    }

    public boolean exists(long decisionId) {
        Boolean found = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM ai_decision WHERE id = :id)",
                new MapSqlParameterSource("id", decisionId), Boolean.class);
        return Boolean.TRUE.equals(found);
    }

    // 검토 저장 - 판단 기록 1건에 1개, 다시 저장하면 그 행을 바꿈 (동시에 두 번 와도 한 행만 남음)
    // 이 테이블만 씀 - 문의·접수 항목·예약·알림은 건드리지 않음
    public void save(long decisionId, AiCaseReviewRequest request, String memo, long adminId, Instant now) {
        jdbc.update("INSERT INTO ai_case_review (ai_decision_id, review_status, error_category, priority, memo, "
                        + "reviewed_by, reviewed_at) VALUES (:decisionId, :status, :category, :priority, :memo, "
                        + ":adminId, :now) ON CONFLICT (ai_decision_id) DO UPDATE SET "
                        + "review_status = EXCLUDED.review_status, error_category = EXCLUDED.error_category, "
                        + "priority = EXCLUDED.priority, memo = EXCLUDED.memo, reviewed_by = EXCLUDED.reviewed_by, "
                        + "reviewed_at = EXCLUDED.reviewed_at",
                new MapSqlParameterSource("decisionId", decisionId)
                        .addValue("status", request.reviewStatus().name())
                        .addValue("category", request.errorCategory() == null ? null : request.errorCategory().name())
                        .addValue("priority", request.priority() == null ? null : request.priority().name())
                        .addValue("memo", memo)
                        .addValue("adminId", adminId)
                        .addValue("now", Timestamp.from(now)));
    }

    // 목록 한 줄 - 고쳐진 항목은 따로 읽어 붙임
    private record Row(long decisionId, Item item) {
    }

    private List<Item> items(List<Row> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, List<Correction>> corrections = new HashMap<>();
        Map<Long, Boolean> confirmed = new HashMap<>();
        rows.forEach(row -> confirmed.put(row.decisionId(),
                row.item().reviewStatus() == AiCaseReviewStatus.CONFIRMED_ERROR));
        jdbc.query("SELECT f.ai_decision_id, f.field_key, f.field_value AS ai_value, "
                        + "g.field_value AS corrected_value, g.source " + CORRECTION_ROWS
                        + " AND f.ai_decision_id IN (:ids) ORDER BY f.id",
                new MapSqlParameterSource("ids", rows.stream().map(Row::decisionId).toList()),
                rs -> {
                    long decisionId = rs.getLong("ai_decision_id");
                    String fieldKey = rs.getString("field_key");
                    // 증상은 고객이 쓴 문장 그대로라 값을 싣지 않음
                    boolean freeText = InquiryFieldKey.SYMPTOM.getKey().equals(fieldKey);
                    corrections.computeIfAbsent(decisionId, id -> new ArrayList<>()).add(new Correction(fieldKey,
                            freeText ? null : rs.getString("ai_value"),
                            freeText ? null : rs.getString("corrected_value"),
                            rs.getString("source"), confirmed.get(decisionId)));
                });
        return rows.stream().map(row -> {
            Item item = row.item();
            return new Item(item.decisionId(), item.ownerId(), item.inquiryId(), item.caseTypes(), item.stage(),
                    item.failedStage(), item.status(), item.errorCode(), item.action(), item.ruleReason(),
                    item.decidedBy(), item.modelName(), item.promptVersion(), item.ruleVersion(),
                    item.manualVersion(), item.latencyMs(), item.createdAt(),
                    corrections.getOrDefault(row.decisionId(), List.of()), item.reviewStatus(), item.review());
        }).toList();
    }

    private static Row row(ResultSet rs, int rowNum) throws SQLException {
        List<AiCaseType> caseTypes = new ArrayList<>();
        if (rs.getBoolean("is_failure")) {
            caseTypes.add(AiCaseType.FAILURE);
        }
        if (rs.getBoolean("is_corrected")) {
            caseTypes.add(AiCaseType.CORRECTED);
        }
        if (rs.getBoolean("is_handoff")) {
            caseTypes.add(AiCaseType.HANDOFF);
        }
        String reviewStatus = rs.getString("review_status");
        Review review = reviewStatus == null ? null : new Review(
                enumOf(AiErrorCategory.class, rs.getString("error_category")),
                enumOf(AiCasePriority.class, rs.getString("priority")),
                rs.getString("memo"), rs.getLong("reviewed_by"), at(rs, "reviewed_at"));
        long decisionId = rs.getLong("id");
        return new Row(decisionId, new Item(decisionId, rs.getLong("owner_id"), rs.getLong("inquiry_id"),
                List.copyOf(caseTypes), rs.getString("stage"), rs.getString("failed_stage"), rs.getString("status"),
                rs.getString("error_message"), rs.getString("action"), rs.getString("rule_reason"),
                rs.getString("decided_by"), rs.getString("model_name"), rs.getString("prompt_version"),
                rs.getString("rule_version"), rs.getString("manual_version"),
                rs.getObject("latency_ms", Integer.class), at(rs, "created_at"), List.of(),
                reviewStatus == null ? AiCaseReviewStatus.UNREVIEWED : AiCaseReviewStatus.valueOf(reviewStatus),
                review));
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String name) {
        return name == null ? null : Enum.valueOf(type, name);
    }

    private static java.time.OffsetDateTime at(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : KstTime.of(value.toInstant());
    }
}
