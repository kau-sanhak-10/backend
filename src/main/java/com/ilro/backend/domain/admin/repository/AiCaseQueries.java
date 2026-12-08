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
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

// AI 오류 사례 조회·검토 저장 (O-10, 명세 4.8, BE-23)
// 화면에 쓸 칸만 골라 읽음 - 대화·AI 입출력 원문(input_snapshot·output_raw)은 메모리에도 올리지 않음
// 사례로 잡는 기록: 실패 / AI가 사람에게 넘김 / AI가 적은 값이 나중에 바뀜 / 이미 검토를 저장한 기록
@Repository
@RequiredArgsConstructor
public class AiCaseQueries {

    // 실패 - STALE은 새 입력에 밀려 버린 결과라 뺌 (FailedJobQueries.AI_FAILURES와 같은 기준)
    private static final String FAILURE = "d.status IN ('FAILED', 'TIMEOUT', 'INVALID_OUTPUT')";
    private static final String HANDOFF = "(d.status = 'SUCCESS' AND d.action = 'ESCALATE_TO_OWNER')";

    // AI가 확인됨으로 적은 값(f) 뒤에 확인된 값 가운데 처음으로 다른 값(g)이 있으면 고쳐진 것
    //   같은 값을 다시 확인한 행(사장님이 AI 값 그대로 저장 등)은 건너뜀 - 그 뒤에 바뀐 값을 놓치지 않게
    //   미확인으로 둔 행(값 충돌 등)은 건너뜀 - AI가 그 값이라고 한 적이 없거나, 아직 누가 고친 것이 아니라서
    //   접수 항목 행은 지우거나 바꾸지 않고 새로 쌓이므로, 한 번 정해진 g는 뒤에 행이 늘어도 그대로임
    private static final String NEXT_DIFFERENT = "JOIN LATERAL ("
            + "SELECT n.id, n.field_value, n.source FROM inquiry_field n "
            + "WHERE n.inquiry_id = f.inquiry_id AND n.field_key = f.field_key AND n.id > f.id "
            + "AND n.status = 'CONFIRMED' AND n.field_value IS DISTINCT FROM f.field_value "
            + "ORDER BY n.id LIMIT 1) g ON true ";
    private static final String AI_CONFIRMED = "WHERE f.status = 'CONFIRMED' AND f.field_value IS NOT NULL";
    private static final String CORRECTION_ROWS = "FROM inquiry_field f " + NEXT_DIFFERENT + AI_CONFIRMED;
    private static final String CORRECTED = "EXISTS (SELECT 1 " + CORRECTION_ROWS + " AND f.ai_decision_id = d.id)";

    private static final String COLUMNS = "SELECT d.id, i.owner_id, d.inquiry_id, d.stage, d.failed_stage, d.status, "
            + "d.error_message, d.action, d.rule_reason, d.decided_by, d.model_name, d.prompt_version, "
            + "d.rule_version, d.manual_version, d.latency_ms, d.created_at, "
            + FAILURE + " AS is_failure, " + HANDOFF + " AS is_handoff, " + CORRECTED + " AS is_corrected, "
            + "r.review_status, r.error_category, r.priority, r.memo, r.reviewed_by, r.reviewed_at, "
            + "r.reviewed_field_id ";
    private static final String TABLES = "FROM ai_decision d JOIN inquiry i ON i.id = d.inquiry_id "
            + "LEFT JOIN ai_case_review r ON r.ai_decision_id = d.id ";

    // 전화번호처럼 보이는 숫자 (010-1234-5678, 02 123 4567, 01012345678 등)
    private static final Pattern PHONE_LIKE = Pattern.compile("0\\d{1,2}[\\s.)-]*\\d{3,4}[\\s.-]*\\d{4}");

    private final NamedParameterJdbcTemplate jdbc;

    // 이번 쪽의 행과 전체 개수
    public record Found(List<Item> content, long total) {
    }

    // caseType이 없으면 사례로 잡힌 기록 전부, reviewStatus가 없으면 검토 여부와 상관없이
    // 개수·쪽·고쳐진 항목을 따로 읽으므로 같은 시점에서 읽도록 부르는 쪽 트랜잭션을 REPEATABLE READ로 둠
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
    // reviewed_field_id: 저장할 때 그 문의에 있던 마지막 접수 항목 행 - 이 뒤에 고쳐진 값은 운영자가 본 적이 없음
    // 이 테이블만 씀 - 문의·접수 항목·예약·알림은 건드리지 않음
    public void save(long decisionId, AiCaseReviewRequest request, String memo, long adminId, Instant now) {
        jdbc.update("INSERT INTO ai_case_review (ai_decision_id, review_status, error_category, priority, memo, "
                        + "reviewed_by, reviewed_at, reviewed_field_id) VALUES (:decisionId, :status, :category, "
                        + ":priority, :memo, :adminId, :now, (SELECT max(f.id) FROM inquiry_field f "
                        + "JOIN ai_decision d ON d.inquiry_id = f.inquiry_id WHERE d.id = :decisionId)) "
                        + "ON CONFLICT (ai_decision_id) DO UPDATE SET "
                        + "review_status = EXCLUDED.review_status, error_category = EXCLUDED.error_category, "
                        + "priority = EXCLUDED.priority, memo = EXCLUDED.memo, reviewed_by = EXCLUDED.reviewed_by, "
                        + "reviewed_at = EXCLUDED.reviewed_at, reviewed_field_id = EXCLUDED.reviewed_field_id",
                new MapSqlParameterSource("decisionId", decisionId)
                        .addValue("status", request.reviewStatus().name())
                        .addValue("category", request.errorCategory() == null ? null : request.errorCategory().name())
                        .addValue("priority", request.priority() == null ? null : request.priority().name())
                        .addValue("memo", memo)
                        .addValue("adminId", adminId)
                        .addValue("now", Timestamp.from(now)));
    }

    // 목록 한 줄 - 고쳐진 항목은 따로 읽어 붙임
    //   reviewedFieldId: 검토할 때 본 마지막 접수 항목 행 (응답에는 싣지 않음)
    private record Row(long decisionId, Item item, Long reviewedFieldId) {
    }

    private List<Item> items(List<Row> rows) {
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, List<Correction>> corrections = new HashMap<>();
        Map<Long, Row> byDecision = new HashMap<>();
        rows.forEach(row -> byDecision.put(row.decisionId(), row));
        // 고객 이름·전화번호·주소는 값을 가릴지 판단하는 데만 쓰고 응답에 싣지 않음
        jdbc.query("SELECT f.ai_decision_id, f.field_key, f.field_value AS ai_value, "
                        + "g.id AS corrected_id, g.field_value AS corrected_value, g.source, "
                        + "c.name AS customer_name, c.phone AS customer_phone, i.address, i.address_detail "
                        + "FROM inquiry_field f JOIN inquiry i ON i.id = f.inquiry_id "
                        + "LEFT JOIN customer c ON c.id = i.customer_id " + NEXT_DIFFERENT + AI_CONFIRMED
                        + " AND f.ai_decision_id IN (:ids) ORDER BY f.id",
                new MapSqlParameterSource("ids", rows.stream().map(Row::decisionId).toList()),
                rs -> {
                    long decisionId = rs.getLong("ai_decision_id");
                    String fieldKey = rs.getString("field_key");
                    String aiValue = rs.getString("ai_value");
                    String correctedValue = rs.getString("corrected_value");
                    List<String> personal = new ArrayList<>();
                    for (String column : List.of("customer_name", "customer_phone", "address", "address_detail")) {
                        personal.add(rs.getString(column));
                    }
                    // 증상은 고객이 쓴 문장 그대로라 늘 가림
                    // 다른 항목도 고객 이름·전화번호·주소가 들어 있으면 가림 (AI·사장님이 잘못 옮겨 적은 경우)
                    boolean hidden = InquiryFieldKey.SYMPTOM.getKey().equals(fieldKey)
                            || mayIdentify(aiValue, personal) || mayIdentify(correctedValue, personal);
                    Row row = byDecision.get(decisionId);
                    // 정답 표시는 운영자가 AI 오류로 확정했고, 그 검토 때 이미 있던 고친 값에만
                    boolean confirmed = row.item().reviewStatus() == AiCaseReviewStatus.CONFIRMED_ERROR
                            && row.reviewedFieldId() != null
                            && rs.getLong("corrected_id") <= row.reviewedFieldId();
                    corrections.computeIfAbsent(decisionId, id -> new ArrayList<>()).add(new Correction(fieldKey,
                            hidden ? null : aiValue, hidden ? null : correctedValue, hidden,
                            rs.getString("source"), confirmed));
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

    // 값에 전화번호처럼 보이는 숫자나 그 문의 고객의 이름·전화번호·주소가 들어 있는지 (띄어쓰기·대소문자 무시)
    static boolean mayIdentify(String value, List<String> personal) {
        if (value == null || value.isBlank()) {
            return false;
        }
        if (PHONE_LIKE.matcher(value).find()) {
            return true;
        }
        String compact = compact(value);
        String digits = value.replaceAll("\\D", "");
        for (String text : personal) {
            if (text == null) {
                continue;
            }
            String part = compact(text);
            if (part.length() >= 2 && compact.contains(part)) {
                return true;
            }
            String partDigits = text.replaceAll("\\D", "");
            if (partDigits.length() >= 7 && digits.contains(partDigits)) {
                return true;
            }
        }
        return false;
    }

    private static String compact(String text) {
        return text.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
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
                review), rs.getObject("reviewed_field_id", Long.class));
    }

    private static <E extends Enum<E>> E enumOf(Class<E> type, String name) {
        return name == null ? null : Enum.valueOf(type, name);
    }

    private static java.time.OffsetDateTime at(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : KstTime.of(value.toInstant());
    }
}
