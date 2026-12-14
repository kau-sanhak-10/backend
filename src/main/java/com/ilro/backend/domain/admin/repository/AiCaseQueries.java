package com.ilro.backend.domain.admin.repository;

import com.ilro.backend.domain.admin.dto.AiCaseListResponse.Correction;
import com.ilro.backend.domain.admin.dto.AiCaseListResponse.Item;
import com.ilro.backend.domain.admin.dto.AiCaseListResponse.Review;
import com.ilro.backend.domain.admin.entity.AiCasePriority;
import com.ilro.backend.domain.admin.dto.AiCaseReviewRequest;
import com.ilro.backend.domain.admin.entity.AiCaseReviewStatus;
import com.ilro.backend.domain.admin.dto.AiCaseType;
import com.ilro.backend.domain.admin.entity.AiErrorCategory;
import com.ilro.backend.domain.boiler.service.OfficialErrorCodeLookup;
import com.ilro.backend.domain.inquiry.entity.InquiryFieldKey;
import com.ilro.backend.global.common.util.KstTime;
import com.ilro.backend.global.common.util.PhoneNumbers;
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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
    //   미확인 또는 동일한 값을 다시 확인한 행은 건너뛰고, 가장 먼저 다른 값으로 확인된 행을 고름.
    private static final String CORRECTION_ROWS = "FROM inquiry_field f JOIN LATERAL ("
            + "SELECT n.id, n.field_value, n.source FROM inquiry_field n "
            + "WHERE n.inquiry_id = f.inquiry_id AND n.field_key = f.field_key AND n.id > f.id "
            + "AND n.status = 'CONFIRMED' AND n.field_value IS NOT NULL "
            + "AND n.field_value IS DISTINCT FROM f.field_value "
            + "ORDER BY n.id LIMIT 1) g ON true "
            + "WHERE f.status = 'CONFIRMED' AND f.field_value IS NOT NULL";
    private static final String CORRECTED = "EXISTS (SELECT 1 " + CORRECTION_ROWS + " AND f.ai_decision_id = d.id)";

    private static final String COLUMNS = "SELECT d.id, i.owner_id, d.inquiry_id, d.stage, d.failed_stage, d.status, "
            + "d.error_message, d.action, d.rule_reason, d.decided_by, d.model_name, d.prompt_version, "
            + "d.rule_version, d.manual_version, d.latency_ms, d.created_at, "
            + FAILURE + " AS is_failure, " + HANDOFF + " AS is_handoff, " + CORRECTED + " AS is_corrected, "
            + "r.review_status, r.error_category, r.priority, r.memo, r.reviewed_by, r.reviewed_at, "
            + "r.reviewed_correction_refs ";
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
    public void save(long decisionId, AiCaseReviewRequest request, String memo, Set<String> reviewedRefs,
                     long adminId, Instant now) {
        jdbc.update("INSERT INTO ai_case_review (ai_decision_id, review_status, error_category, priority, memo, "
                        + "reviewed_by, reviewed_at, reviewed_correction_refs) VALUES "
                        + "(:decisionId, :status, :category, :priority, :memo, :adminId, :now, :reviewedRefs) "
                        + "ON CONFLICT (ai_decision_id) DO UPDATE SET "
                        + "review_status = EXCLUDED.review_status, error_category = EXCLUDED.error_category, "
                        + "priority = EXCLUDED.priority, memo = EXCLUDED.memo, reviewed_by = EXCLUDED.reviewed_by, "
                        + "reviewed_at = EXCLUDED.reviewed_at, reviewed_correction_refs = "
                        + "CASE WHEN :keepRefs THEN ai_case_review.reviewed_correction_refs "
                        + "ELSE EXCLUDED.reviewed_correction_refs END",
                new MapSqlParameterSource("decisionId", decisionId)
                        .addValue("status", request.reviewStatus().name())
                        .addValue("category", request.errorCategory() == null ? null : request.errorCategory().name())
                        .addValue("priority", request.priority() == null ? null : request.priority().name())
                        .addValue("memo", memo)
                        .addValue("reviewedRefs", String.join(",", reviewedRefs))
                        .addValue("keepRefs", request.reviewStatus() == AiCaseReviewStatus.CONFIRMED_ERROR
                                && request.reviewedCorrectionRefs() == null)
                        .addValue("adminId", adminId)
                        .addValue("now", Timestamp.from(now)));
    }

    // 오판독값은 매뉴얼에 없어도 비교한다. 증상 문장, 연락처, 자유 입력 문장은 노출하지 않는다.
    private static String aiValue(String field, String value) {
        InquiryFieldKey key = InquiryFieldKey.fromKey(field).orElse(null);
        if (key == null || value == null || value.isBlank() || value.length() > key.getMaxLength()
                || PhoneNumbers.normalize(value).length() >= 8) {
            return null;
        }
        String pattern = switch (key) {
            case MODEL -> "(?=.*[a-zA-Z0-9])[가-힣a-zA-Z0-9 ()/._·-]+";
            case CONTROLLER_MODEL, ERROR_CODE -> "[a-zA-Z0-9][a-zA-Z0-9 _:/.-]*";
            case MANUFACTURER, BOILER_TYPE -> "[가-힣a-zA-Z0-9·-]+";
            case SYMPTOM -> null;
        };
        return pattern != null && value.matches(pattern) ? value : null;
    }

    // 조절기 모델은 본체 규격표에 없으므로 제조사 공개 목록에서 확인한 값만 사용한다.
    // https://krb.co.kr/product9 · https://www.kdnavien.co.kr/upload/products/product-doc/20211026061012356.pdf (p.17)
    private static final Set<String> CONTROLLERS = Set.of("NCTR-60", "NCTR-60W", "NCTR-60S", "NCTR-70",
            "NCTR-100", "NCTR-100B", "NCTR-100C", "NCTR-200", "NCTR-5000", "NCTR-6000", "NCTR-6100",
            "NCTR-7100", "NR-40S", "NR-40D", "NR-40E", "NR-35D", "NR-35E", "NR-30S");

    private Map<String, String> modelNames() {
        Map<String, String> names = new HashMap<>();
        jdbc.query("SELECT manufacturer, model_key, model_name FROM official_manual_model", rs -> {
            String key = rs.getString("model_key");
            String name = rs.getString("model_name");
            names.put(key, name);
            names.put(rs.getString("manufacturer") + key, name);
        });
        return names;
    }

    // 목록 한 줄 - 고쳐진 항목은 따로 읽어 붙임
    private record Row(long decisionId, Item item, Set<String> reviewedRefs) {
    }

    private List<Item> items(List<Row> rows) {
        if (rows.stream().noneMatch(row -> row.item().caseTypes().contains(AiCaseType.CORRECTED))) {
            return rows.stream().map(Row::item).toList();
        }
        Map<String, String> models = modelNames();
        Map<Long, List<Correction>> corrections = new HashMap<>();
        Map<Long, Set<String>> confirmed = new HashMap<>();
        rows.forEach(row -> confirmed.put(row.decisionId(), row.reviewedRefs()));
        jdbc.query("SELECT f.ai_decision_id, f.field_key, f.id AS ai_row_id, g.id AS corrected_row_id, "
                        + "CASE WHEN f.field_key <> 'symptom' THEN f.field_value END AS ai_value, "
                        + "CASE f.field_key "
                        + "WHEN 'manufacturer' THEN (SELECT manufacturer FROM official_manual "
                        + "WHERE manufacturer = g.field_value LIMIT 1) "
                        + "WHEN 'error_code' THEN (SELECT code FROM official_manual_error_code "
                        + "WHERE code = upper(trim(g.field_value)) LIMIT 1) "
                        + "WHEN 'boiler_type' THEN (SELECT '가스보일러' FROM official_manual "
                        + "WHERE product_name LIKE '%가스보일러' AND replace(g.field_value, ' ', '') = '가스보일러' LIMIT 1) "
                        + "WHEN 'model' THEN g.field_value WHEN 'controller_model' THEN g.field_value "
                        + "END AS corrected_value, g.source " + CORRECTION_ROWS
                        + " AND f.ai_decision_id IN (:ids) ORDER BY f.id",
                new MapSqlParameterSource("ids", rows.stream().map(Row::decisionId).toList()),
                rs -> {
                    long decisionId = rs.getLong("ai_decision_id");
                    String fieldKey = rs.getString("field_key");
                    String correctedValue = rs.getString("corrected_value");
                    if (correctedValue != null && fieldKey.equals("model")) {
                        correctedValue = models.get(OfficialErrorCodeLookup.modelKey("", correctedValue));
                    } else if (correctedValue != null && fieldKey.equals("controller_model")) {
                        String controller = correctedValue.strip().toUpperCase(Locale.ROOT);
                        correctedValue = CONTROLLERS.contains(controller) ? controller : null;
                    }
                    String aiValue = correctedValue == null ? null : aiValue(fieldKey, rs.getString("ai_value"));
                    String ref = aiValue == null ? null
                            : rs.getLong("ai_row_id") + ":" + rs.getLong("corrected_row_id");
                    corrections.computeIfAbsent(decisionId, id -> new ArrayList<>())
                            .add(new Correction(fieldKey, aiValue, correctedValue, rs.getString("source"),
                                    ref, ref != null && confirmed.get(decisionId).contains(ref)));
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
        String reviewedRefs = rs.getString("reviewed_correction_refs");
        Set<String> confirmed = AiCaseReviewStatus.CONFIRMED_ERROR.name().equals(reviewStatus)
                && reviewedRefs != null && !reviewedRefs.isEmpty() ? Set.of(reviewedRefs.split(",")) : Set.of();
        long decisionId = rs.getLong("id");
        return new Row(decisionId, new Item(decisionId, rs.getLong("owner_id"), rs.getLong("inquiry_id"),
                List.copyOf(caseTypes), rs.getString("stage"), rs.getString("failed_stage"), rs.getString("status"),
                rs.getString("error_message"), rs.getString("action"), rs.getString("rule_reason"),
                rs.getString("decided_by"), rs.getString("model_name"), rs.getString("prompt_version"),
                rs.getString("rule_version"), rs.getString("manual_version"),
                rs.getObject("latency_ms", Integer.class), at(rs, "created_at"), List.of(),
                reviewStatus == null ? AiCaseReviewStatus.UNREVIEWED : AiCaseReviewStatus.valueOf(reviewStatus),
                review), confirmed);
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String name) {
        return name == null ? null : Enum.valueOf(type, name);
    }

    private static java.time.OffsetDateTime at(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : KstTime.of(value.toInstant());
    }
}
