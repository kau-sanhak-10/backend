package com.ilro.backend.domain.admin;

import com.ilro.backend.domain.inquiry.service.IntakeTerms;
import com.ilro.backend.domain.notification.service.NotificationDispatcher;
import com.ilro.backend.infra.map.MapHealth;
import com.ilro.backend.support.CapturingSmsSender;
import com.ilro.backend.support.TestAccounts;
import com.ilro.backend.support.TestSmsConfig;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 연동 운영 (O-07·O-08·O-12, 명세 4.8, BE-20)
// 실패 작업: 작업 테이블 없이 메시지·AI 판단·알림·사진의 실패 상태를 종류별로 모아 보여줌. 원문·번호는 응답에 없음
// 재처리: 알림만 실제로 다시 보냄 (문자는 캡처 발송기가 받음 - 실제로 나가지 않음)
@SpringBootTest
@Import(TestSmsConfig.class)
class AdminOperationsFlowTest {

    private static final String FAILED_JOBS = "/api/v1/admin/failed-jobs";
    private static final OffsetDateTime VISIT = OffsetDateTime.of(2026, 12, 7, 14, 0, 0, 0, ZoneOffset.ofHours(9));

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private IntakeTerms intakeTerms;
    @Autowired
    private CapturingSmsSender smsSender;
    @Autowired
    private MapHealth mapHealth;
    @Autowired
    private NotificationDispatcher dispatcher;

    private MockMvc mockMvc;
    private TestAccounts accounts;
    private long ownerId;
    private String staff;
    private String customerPhone;
    private long customerId;
    // 같은 업체 확정 예약은 시간이 겹치면 안 돼서(ex_reservation_confirmed_overlap) 하루씩 뒤로
    private int reservations;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        accounts = new TestAccounts(jdbc);
        ownerId = accounts.approvedOwner(accounts.newPhone());
        staff = accounts.adminToken(accounts.admin(accounts.newPhone()), "STAFF");
        customerPhone = accounts.newPhone();
        customerId = jdbc.queryForObject("INSERT INTO customer (owner_id, name, phone) VALUES (?, '김고객', ?) "
                + "RETURNING id", Long.class, ownerId, customerPhone);
    }

    @AfterEach
    void tearDown() {
        accounts.cleanUp();
    }

    @Test
    @DisplayName("실패 작업 목록 - 종류마다 실패 상태만, 원문 없이 ID·상태·오류 코드·횟수만 (STAFF도 조회)")
    void listsFailedJobsByType() throws Exception {
        long inquiryId = inquiry();
        long sentMessage = message(inquiryId, "SENT");
        long failedMessage = message(inquiryId, "FAILED");

        long failedAi = decision(inquiryId, sentMessage, "TIMEOUT", "READ_TIMEOUT");
        long staleAi = decision(inquiryId, sentMessage, "STALE", null);

        long givenUp = notification(inquiryId, "FAILED", 3, false);
        long retrying = notification(inquiryId, "FAILED", 1, true);
        long sent = notification(inquiryId, "SENT", 1, false);

        long failedPhoto = photo(inquiryId, "FAILED");
        long donePhoto = photo(inquiryId, "DONE");

        String messages = list("MESSAGE")
                .andExpect(jsonPath("$.result.type").value("MESSAGE"))
                .andExpect(jsonPath(item(failedMessage, "status")).value(contains("FAILED")))
                .andExpect(jsonPath(item(failedMessage, "inquiryId")).value(contains((int) inquiryId)))
                .andExpect(jsonPath(item(failedMessage, "ownerId")).value(contains((int) ownerId)))
                .andExpect(jsonPath(item(sentMessage, "status")).isEmpty())
                .andReturn().getResponse().getContentAsString();
        assertThat(messages).doesNotContain("온수");

        // STALE은 실패가 아님 - 원문(input_snapshot·output_raw)은 응답에 없음
        String ai = list("AI")
                .andExpect(jsonPath(item(failedAi, "status")).value(contains("TIMEOUT")))
                .andExpect(jsonPath(item(failedAi, "errorCode")).value(contains("READ_TIMEOUT")))
                .andExpect(jsonPath(item(staleAi, "status")).isEmpty())
                .andReturn().getResponse().getContentAsString();
        assertThat(ai).doesNotContain("온수").doesNotContain("inputSnapshot").doesNotContain("outputRaw");

        // 다음 시도 시각이 있으면 자동 재시도가 남음, 없으면 한도를 다 씀
        list("NOTIFICATION")
                .andExpect(jsonPath(item(givenUp, "attemptCount")).value(contains(3)))
                .andExpect(jsonPath(item(givenUp, "nextAttemptAt")).isEmpty())
                .andExpect(jsonPath(item(givenUp, "channel")).value(contains("SMS")))
                .andExpect(jsonPath(item(givenUp, "recipient")).value(contains("CUSTOMER")))
                .andExpect(jsonPath(item(givenUp, "eventType")).value(contains("NEEDS_CHECK")))
                .andExpect(jsonPath(item(givenUp, "inquiryId")).value(contains((int) inquiryId)))
                .andExpect(jsonPath(item(retrying, "attemptCount")).value(contains(1)))
                .andExpect(jsonPath(item(retrying, "nextAttemptAt")).isNotEmpty())
                .andExpect(jsonPath(item(sent, "status")).isEmpty());

        // 사진 저장 위치(S3 키)는 응답에 없음
        String photos = list("PHOTO")
                .andExpect(jsonPath(item(failedPhoto, "status")).value(contains("FAILED")))
                .andExpect(jsonPath(item(donePhoto, "status")).isEmpty())
                .andReturn().getResponse().getContentAsString();
        assertThat(photos).doesNotContain("inquiries/");
    }

    @Test
    @DisplayName("실패 작업 목록 - 최근 것부터 쪽 나눔")
    void pagesNewestFirst() throws Exception {
        long inquiryId = inquiry();
        long older = message(inquiryId, "FAILED");
        long newer = message(inquiryId, "FAILED");

        getAs(staff, FAILED_JOBS + "?type=MESSAGE&size=1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.content[0].jobId").value((int) newer))
                .andExpect(jsonPath("$.result.size").value(1))
                .andExpect(jsonPath("$.result.isLast").value(false));
        getAs(staff, FAILED_JOBS + "?type=MESSAGE&size=1&page=1")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.content[0].jobId").value((int) older));
    }

    @Test
    @DisplayName("실패 작업 목록 - type 없음·모르는 type·잘못된 쪽은 400, 사장님 토큰은 403")
    void rejectsBadRequests() throws Exception {
        getAs(staff, FAILED_JOBS).andExpect(status().isBadRequest());
        getAs(staff, FAILED_JOBS + "?type=SMS").andExpect(status().isBadRequest());
        getAs(staff, FAILED_JOBS + "?type=AI&size=0").andExpect(status().isBadRequest());
        getAs(staff, FAILED_JOBS + "?type=AI&size=101").andExpect(status().isBadRequest());
        getAs(staff, FAILED_JOBS + "?type=AI&page=-1").andExpect(status().isBadRequest());
        getAs(accounts.ownerToken(ownerId), FAILED_JOBS + "?type=AI").andExpect(status().isForbidden());
    }

    // ---------- 연동 상태 (O-07) ----------

    @Test
    @DisplayName("연동 상태 - AI·문자·푸시·지도 네 가지, 로컬·테스트는 가짜(FAKE)로 표시, 호출·실패 수를 셈")
    void integrationStatus() throws Exception {
        String before = integrations().andReturn().getResponse().getContentAsString();

        // 최근 24시간 문자 - 알림 행이 아니라 보낸 횟수로 셈
        //   두 번 실패하고 세 번째에 보냄(시도 3·실패 2) + 세 번 다 실패(시도 3·실패 3) = 시도 6·실패 5
        //   보내기 전·건너뛴 것(시도 0번)은 세지 않음
        long reservationId = reservation("CONFIRMED");
        customerSms(reservationId, "SENT", 3);
        jdbc.update("INSERT INTO notification (owner_id, recipient, event_type, ref_type, ref_id, channel, dedupe_key, "
                        + "send_status, attempt_count) VALUES "
                        + "(?, 'CUSTOMER', 'CHANGE_APPLIED', 'RESERVATION', ?, 'SMS', ?, 'FAILED', 3), "
                        + "(?, 'CUSTOMER', 'CANCEL', 'RESERVATION', ?, 'SMS', ?, 'PENDING', 0), "
                        + "(?, 'CUSTOMER', 'RESULT', 'RESERVATION', ?, 'SMS', ?, 'SKIPPED', 0)",
                ownerId, reservationId, "test-" + UUID.randomUUID(), ownerId, reservationId,
                "test-" + UUID.randomUUID(), ownerId, reservationId, "test-" + UUID.randomUUID());
        // AI 호출 2번(실패 1)
        long inquiryId = inquiry();
        long messageId = message(inquiryId, "SENT");
        decision(inquiryId, messageId, "TIMEOUT", "READ_TIMEOUT");
        jdbc.update("INSERT INTO ai_decision (inquiry_id, message_id, stage, action, decided_by, status) "
                + "VALUES (?, ?, 'DECIDE', 'ASK_MORE_INFO', 'RULE', 'SUCCESS')", inquiryId, messageId);
        // 지도 실패 1번 (지도 실패는 DB에 남지 않아 메모리에서 셈)
        mapHealth.failure();

        String after = integrations()
                .andExpect(jsonPath("$.result.checkedAt").isNotEmpty())
                .andExpect(jsonPath("$.result.integrations[*].name").value(contains("AI", "SMS", "WEB_PUSH", "MAP")))
                .andExpect(jsonPath(integration("AI", "status")).value(contains("UP")))
                .andExpect(jsonPath(integration("AI", "mode")).value(contains("FAKE")))
                .andExpect(jsonPath(integration("SMS", "mode")).value(contains("FAKE")))
                .andExpect(jsonPath(integration("MAP", "mode")).value(contains("FAKE")))
                .andExpect(jsonPath(integration("MAP", "countedSince")).isNotEmpty())
                .andExpect(jsonPath(integration("MAP", "lastFailureAt")).isNotEmpty())
                .andExpect(jsonPath(integration("AI", "lastFailureAt")).isNotEmpty())
                // 알림 행에는 실패 시각이 없어 비움
                .andExpect(jsonPath(integration("SMS", "lastFailureAt")).isEmpty())
                .andReturn().getResponse().getContentAsString();

        // 다른 테스트가 남긴 행이 있어도 흔들리지 않게 늘어난 만큼만 봄
        assertThat(count(after, "SMS", "calls") - count(before, "SMS", "calls")).isEqualTo(6);
        assertThat(count(after, "SMS", "failures") - count(before, "SMS", "failures")).isEqualTo(5);
        assertThat(count(after, "AI", "calls") - count(before, "AI", "calls")).isEqualTo(2);
        assertThat(count(after, "AI", "failures") - count(before, "AI", "failures")).isEqualTo(1);
        assertThat(count(after, "MAP", "failures") - count(before, "MAP", "failures")).isEqualTo(1);
        // 일부만 실패했으면 DEGRADED 또는 (다른 테스트 기록 때문에) DOWN - 정상(UP)·모름(UNKNOWN)은 아님
        assertThat(JsonPath.<List<String>>read(after, integration("SMS", "status")).getFirst())
                .isIn("DEGRADED", "DOWN");
        assertThat(after).doesNotContain(customerPhone);
    }

    @Test
    @DisplayName("연동 상태 - 사장님 토큰은 403")
    void integrationStatusForAdminsOnly() throws Exception {
        getAs(accounts.ownerToken(ownerId), "/api/v1/admin/integrations/status").andExpect(status().isForbidden());
    }

    private ResultActions integrations() throws Exception {
        return getAs(staff, "/api/v1/admin/integrations/status").andExpect(status().isOk());
    }

    private static String integration(String name, String field) {
        return "$.result.integrations[?(@.name == '" + name + "')]." + field;
    }

    private static long count(String body, String name, String field) {
        return JsonPath.<List<Number>>read(body, integration(name, field)).getFirst().longValue();
    }

    // ---------- 이용 집계 (O-12) ----------

    @Test
    @DisplayName("이용 집계 - 업체별 문의·예약·AI 호출, 같은 요청 ID의 두 번째부터 재시도로 따로 셈 (토큰·시간)")
    void usageStats() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
        long inquiryId = inquiry();
        long messageId = message(inquiryId, "SENT");
        reservation("CONFIRMED");

        // 요청 A: 첫 호출은 시간 초과, 같은 요청 ID로 다시 불러 성공 → 첫 호출 1·재시도 1
        aiCall(inquiryId, messageId, "req-a", "TIMEOUT", null, null, 30000, "now()");
        aiCall(inquiryId, messageId, "req-a", "SUCCESS", 100, 20, 1200, "now()");
        // 요청 B: 새 입력 - 한 번에 성공
        aiCall(inquiryId, messageId, "req-b", "SUCCESS", 50, 10, 800, "now()");
        // 요청 C: 첫 호출은 기간 바로 앞(어제 밤), 오늘 다시 부른 것만 기간 안 → 재시도로 셈
        aiCall(inquiryId, messageId, "req-c", "FAILED", null, null, 500,
                "'" + today.atStartOfDay(ZoneId.of("Asia/Seoul")).minusHours(1).toOffsetDateTime() + "'");
        aiCall(inquiryId, messageId, "req-c", "STALE", 30, 5, 700, "now()");

        getAs(staff, "/api/v1/admin/stats/usage?from=" + today + "&to=" + today + "&ownerId=" + ownerId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.observedAt").isNotEmpty())
                .andExpect(jsonPath("$.result.total.aiByStage.DECIDE.retries").value(2))
                .andExpect(jsonPath("$.result.total.aiByStage.DECIDE.retryTokens.input").value(130))
                .andExpect(jsonPath("$.result.total.aiByStage.SUMMARY.calls").value(0))
                .andExpect(jsonPath("$.result.total.followUpInquiries").value(1))
                .andExpect(jsonPath("$.result.from").value(today.toString()))
                .andExpect(jsonPath("$.result.owners", hasSize(1)))
                .andExpect(jsonPath("$.result.owners[0].ownerId").value((int) ownerId))
                .andExpect(jsonPath("$.result.owners[0].businessName").isNotEmpty())
                .andExpect(jsonPath("$.result.owners[0].usage.inquiries").value(1))
                .andExpect(jsonPath("$.result.owners[0].usage.reservations").value(1))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.calls").value(4))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.firstCalls").value(2))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.retries").value(2))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.timeout").value(1))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.failed").value(0))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.stale").value(1))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.firstCallTokens.input").value(50))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.firstCallTokens.output").value(10))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.retryTokens.input").value(130))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.retryTokens.output").value(25))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.retryLatencyMs").value(1900))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.avgLatencyMs").value(8175))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.maxLatencyMs").value(30000))
                .andExpect(jsonPath("$.result.total.ai.calls").value(4));

        // 업체를 안 고르면 활동 있는 업체가 모두 - 이 업체도 들어 있음
        getAs(staff, "/api/v1/admin/stats/usage?from=" + today + "&to=" + today)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.owners[?(@.ownerId == " + ownerId + ")].usage.ai.calls")
                        .value(contains(4)));
    }

    @Test
    @DisplayName("신규 문의 기준 이관·보완은 중복 없이, 취소·수동·확정 전 개입은 자동예약에서 제외")
    void usageCohortAndStages() throws Exception {
        long auto = inquiry();
        long handoff = inquiry();
        long assisted = inquiry();
        long canceled = inquiry();
        jdbc.update("UPDATE reservation SET inquiry_id = ? WHERE id = ?", auto, reservation("COMPLETED"));
        jdbc.update("UPDATE reservation SET inquiry_id = ? WHERE id = ?", handoff, reservation("CONFIRMED"));
        jdbc.update("UPDATE reservation SET inquiry_id = ? WHERE id = ?", assisted, reservation("CONFIRMED"));
        jdbc.update("UPDATE reservation SET inquiry_id = ? WHERE id = ?", canceled, reservation("CANCELED"));
        jdbc.update("UPDATE reservation SET is_manual = true WHERE id = ?", reservation("CONFIRMED"));
        jdbc.update("INSERT INTO message (inquiry_id, sender, delivery_status, created_at) VALUES "
                + "(?, 'OWNER', 'SENT', now() + interval '1 minute'), (?, 'OWNER', 'SENT', now() - interval '1 minute')",
                auto, assisted);
        jdbc.update("INSERT INTO handoff_request (inquiry_id, request_type, status, created_at) "
                + "VALUES (?, 'DIRECT_CHAT', 'DONE', now() - interval '1 minute')", handoff);
        long msg = message(handoff, "SENT");
        aiCall(handoff, msg, "question", "SUCCESS", 12, 2, 100, "now()");
        aiCall(handoff, msg, "again", "SUCCESS", 10, 3, 200, "now()");
        jdbc.update("INSERT INTO ai_decision (inquiry_id, stage, decided_by, status, action, latency_ms) VALUES "
                + "(?, 'DECIDE', 'RULE', 'SUCCESS', 'ESCALATE_TO_OWNER', 600), "
                + "(?, 'EXTRACT', 'RULE', 'SUCCESS', 'ESCALATE_TO_OWNER', 100)", handoff, auto);

        getAs(staff, "/api/v1/admin/stats/usage?ownerId=" + ownerId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.total.inquiries").value(4))
                .andExpect(jsonPath("$.result.total.reservations").value(5))
                .andExpect(jsonPath("$.result.total.confirmedReservations").value(3))
                .andExpect(jsonPath("$.result.total.canceledReservations").value(1))
                .andExpect(jsonPath("$.result.total.completedReservations").value(1))
                .andExpect(jsonPath("$.result.total.autoBookedInquiries").value(1))
                .andExpect(jsonPath("$.result.total.handoffInquiries").value(1))
                .andExpect(jsonPath("$.result.total.ownerInterventions").value(2))
                .andExpect(jsonPath("$.result.total.followUpInquiries").value(1))
                .andExpect(jsonPath("$.result.owners[0].usage.aiByStage.DECIDE.calls").value(3))
                .andExpect(jsonPath("$.result.total.aiByStage.EXTRACT.calls").value(1))
                .andExpect(jsonPath("$.result.total.ai.avgLatencyMs").value(250));
    }

    @Test
    @DisplayName("이용 집계 - 활동 없는 업체는 0으로 한 줄, 없는 업체 404, 기간 31일 초과·거꾸로 400, 사장님 토큰 403")
    void usageStatsRequests() throws Exception {
        getAs(staff, "/api/v1/admin/stats/usage?ownerId=" + ownerId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.owners", hasSize(1)))
                .andExpect(jsonPath("$.result.owners[0].usage.inquiries").value(0))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.calls").value(0))
                .andExpect(jsonPath("$.result.owners[0].usage.ai.avgLatencyMs").value(0));
        getAs(staff, "/api/v1/admin/stats/usage?ownerId=999999999").andExpect(status().isNotFound());
        getAs(staff, "/api/v1/admin/stats/usage?from=2026-10-01&to=2026-11-01").andExpect(status().isBadRequest());
        getAs(staff, "/api/v1/admin/stats/usage?from=2026-11-10&to=2026-11-01").andExpect(status().isBadRequest());
        getAs(accounts.ownerToken(ownerId), "/api/v1/admin/stats/usage").andExpect(status().isForbidden());
    }

    private void aiCall(long inquiryId, long messageId, String requestId, String status, Integer inputTokens,
                        Integer outputTokens, int latencyMs, String createdAtSql) {
        jdbc.update("INSERT INTO ai_decision (inquiry_id, message_id, stage, action, decided_by, status, input_tokens, "
                        + "output_tokens, latency_ms, input_version, request_id, created_at) VALUES (?, ?, 'DECIDE', "
                        + ("SUCCESS".equals(status) ? "'ASK_MORE_INFO'" : "NULL") + ", 'EXTERNAL_API', ?, ?, ?, ?, 1, ?, "
                        + createdAtSql + "::timestamptz)",
                inquiryId, messageId, status, inputTokens, outputTokens, latencyMs, requestId + "-" + inquiryId);
    }

    // ---------- 재처리 (O-08) ----------

    @Test
    @DisplayName("재처리 - 자동 3회를 다 쓴 고객 문자도 지금 다시 보냄 → SENT·시도 4, 다시 누르면 409 ALREADY_SUCCEEDED")
    void retriesExhaustedSms() throws Exception {
        long id = customerSms(reservation("CONFIRMED"), "FAILED", 3);

        retry("NOTIFICATION", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.type").value("NOTIFICATION"))
                .andExpect(jsonPath("$.result.jobId").value((int) id))
                .andExpect(jsonPath("$.result.status").value("SENT"))
                .andExpect(jsonPath("$.result.attemptCount").value(4));
        assertThat(smsSender.lastMessage(customerPhone)).contains("방문 예약이 확정됐어요");

        retry("NOTIFICATION", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_NOT_RETRYABLE"))
                .andExpect(jsonPath("$.result.reason").value("ALREADY_SUCCEEDED"));
    }

    @Test
    @DisplayName("재처리 - 또 실패하면 200 + FAILED (성공처럼 표시 안 함), 운영자 몫 2번을 다 쓰면 409 JOB_RETRY_LIMIT_EXCEEDED")
    void retryLimit() throws Exception {
        smsSender.failFor(customerPhone);
        long id = customerSms(reservation("CONFIRMED"), "FAILED", 3);

        retry("NOTIFICATION", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("FAILED"))
                .andExpect(jsonPath("$.result.attemptCount").value(4));
        retry("NOTIFICATION", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.attemptCount").value(5));
        retry("NOTIFICATION", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_RETRY_LIMIT_EXCEEDED"));
        // 한도를 넘긴 뒤에는 자동 발송기도 다시 보내지 않음
        assertThat(jdbc.queryForObject("SELECT next_attempt_at IS NULL FROM notification WHERE id = ?",
                Boolean.class, id)).isTrue();
    }

    @Test
    @DisplayName("재처리 - 그사이 예약이 취소됐으면 보내지 않고 SKIPPED로 남김 → 409 STATE_CHANGED")
    void skipsWhenReservationCanceled() throws Exception {
        long id = customerSms(reservation("CANCELED"), "FAILED", 3);

        retry("NOTIFICATION", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_NOT_RETRYABLE"))
                .andExpect(jsonPath("$.result.reason").value("STATE_CHANGED"));
        assertThat(jdbc.queryForObject("SELECT send_status FROM notification WHERE id = ?", String.class, id))
                .isEqualTo("SKIPPED");
        assertThat(smsSender.hasSentTo(customerPhone)).isFalse();
    }

    @Test
    @DisplayName("재처리 - 자동 재시도를 기다리는 알림도 지금 바로 보낼 수 있음")
    void retriesBeforeAutoRetry() throws Exception {
        long id = customerSms(reservation("CONFIRMED"), "FAILED", 1);

        retry("NOTIFICATION", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("SENT"))
                .andExpect(jsonPath("$.result.attemptCount").value(2));
    }

    @Test
    @DisplayName("재처리 - AI·메시지·사진은 409 UNSUPPORTED_TYPE, 보내기 전 알림은 409 STATE_CHANGED, 없는 알림은 404")
    void refusesOtherJobs() throws Exception {
        long inquiryId = inquiry();
        long failedMessage = message(inquiryId, "FAILED");
        long failedAi = decision(inquiryId, failedMessage, "TIMEOUT", "READ_TIMEOUT");
        long failedPhoto = photo(inquiryId, "FAILED");
        long pending = customerSms(reservation("CONFIRMED"), "PENDING", 0);

        for (String[] job : new String[][]{{"AI", "" + failedAi}, {"MESSAGE", "" + failedMessage},
                {"PHOTO", "" + failedPhoto}}) {
            retry(job[0], Long.parseLong(job[1]))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("JOB_NOT_RETRYABLE"))
                    .andExpect(jsonPath("$.result.reason").value("UNSUPPORTED_TYPE"));
        }
        retry("NOTIFICATION", pending)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("JOB_NOT_RETRYABLE"))
                .andExpect(jsonPath("$.result.reason").value("STATE_CHANGED"));
        retry("NOTIFICATION", 999_999_999L).andExpect(status().isNotFound());
        mockMvc.perform(post(FAILED_JOBS + "/SMS/1/retry").header(HttpHeaders.AUTHORIZATION, "Bearer " + staff))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("재처리 - 다른 요청이 보내는 중(잡아 둔 1분 안)이면 409 DATA_CONFLICT, 문자는 다시 안 나감")
    void refusesWhileAnotherRetrySends() throws Exception {
        // 첫 요청이 ①을 마치고 ②에서 보내는 중인 상태 - 보내는 중(PENDING), 잡아 둔 시간은 1분 뒤까지
        long id = customerSms(reservation("CONFIRMED"), "FAILED", 3);
        jdbc.update("UPDATE notification SET send_status = 'PENDING', next_attempt_at = now() + interval '1 minute' "
                + "WHERE id = ?", id);

        retry("NOTIFICATION", id)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DATA_CONFLICT"));
        assertThat(smsSender.hasSentTo(customerPhone)).isFalse();
        // 보내는 중인 것은 실패 목록에도 없음
        list("NOTIFICATION").andExpect(jsonPath(item(id, "status")).isEmpty());
    }

    @Test
    @DisplayName("재처리 - 보내다 서버가 꺼져 잡아 둔 시간이 지나면 실패 목록에 다시 나오고, 다시 누르면 보냄")
    void recoversStaleClaimByAdmin() throws Exception {
        long id = customerSms(reservation("CONFIRMED"), "FAILED", 3);
        jdbc.update("UPDATE notification SET send_status = 'PENDING', next_attempt_at = now() - interval '1 minute' "
                + "WHERE id = ?", id);

        list("NOTIFICATION").andExpect(jsonPath(item(id, "status")).value(contains("PENDING")));
        retry("NOTIFICATION", id)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("SENT"))
                .andExpect(jsonPath("$.result.attemptCount").value(4));
    }

    @Test
    @DisplayName("재처리 - 자동 재시도가 남은 알림을 보내다 서버가 꺼져도, 잡아 둔 시간이 지나면 자동 발송기가 다시 보냄")
    void recoversStaleClaimByDispatcher() throws Exception {
        long id = customerSms(reservation("CONFIRMED"), "FAILED", 1);
        jdbc.update("UPDATE notification SET send_status = 'PENDING', next_attempt_at = now() - interval '1 minute' "
                + "WHERE id = ?", id);

        dispatcher.dispatchDue();

        assertThat(jdbc.queryForMap("SELECT send_status, attempt_count FROM notification WHERE id = ?", id))
                .containsEntry("send_status", "SENT").containsEntry("attempt_count", 2);
        assertThat(smsSender.lastMessage(customerPhone)).contains("방문 예약이 확정됐어요");
    }

    private ResultActions retry(String type, long jobId) throws Exception {
        return mockMvc.perform(post(FAILED_JOBS + "/" + type + "/" + jobId + "/retry")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + staff));
    }

    private long reservation(String status) {
        OffsetDateTime start = VISIT.plusDays(reservations++);
        return jdbc.queryForObject("INSERT INTO reservation (owner_id, customer_id, start_at, end_at, address, status) "
                        + "VALUES (?, ?, ?, ?, '경기 고양시 덕양구 화정로 1', ?) RETURNING id", Long.class,
                ownerId, customerId, start, start.plusHours(1), status);
    }

    // 예약 확정 고객 문자 - 이미 attempts번 시도한 상태
    private long customerSms(long reservationId, String sendStatus, int attempts) {
        return jdbc.queryForObject("INSERT INTO notification (owner_id, recipient, event_type, ref_type, ref_id, "
                        + "channel, dedupe_key, send_status, attempt_count) "
                        + "VALUES (?, 'CUSTOMER', 'RESERVATION_CONFIRMED', 'RESERVATION', ?, 'SMS', ?, ?, ?) RETURNING id",
                Long.class, ownerId, reservationId,
                "RESERVATION:" + reservationId + ":CONFIRMED:CUSTOMER:SMS", sendStatus, attempts);
    }

    private ResultActions list(String type) throws Exception {
        return getAs(staff, FAILED_JOBS + "?type=" + type + "&size=100").andExpect(status().isOk());
    }

    // 이 테스트가 만든 행만 골라 봄 - 다른 테스트가 남긴 실패 행이 있어도 흔들리지 않게
    private static String item(long jobId, String field) {
        return "$.result.content[?(@.jobId == " + jobId + ")]." + field;
    }

    private long inquiry() throws Exception {
        String body = mockMvc.perform(post("/api/v1/public/intake/" + accounts.linkToken(ownerId) + "/inquiries")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"consents\":[{\"type\":\"PRIVACY_REQUIRED\",\"termsVersion\":\""
                                + intakeTerms.version() + "\"}]}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.result.inquiryId")).longValue();
    }

    private long message(long inquiryId, String deliveryStatus) {
        return jdbc.queryForObject("INSERT INTO message (inquiry_id, sender, content, delivery_status) "
                + "VALUES (?, 'CUSTOMER', '온수가 안 나와요', ?) RETURNING id", Long.class, inquiryId, deliveryStatus);
    }

    private long decision(long inquiryId, long messageId, String status, String errorMessage) {
        return jdbc.queryForObject("INSERT INTO ai_decision (inquiry_id, message_id, stage, decided_by, status, "
                + "error_message, input_snapshot, input_version, request_id) VALUES (?, ?, 'DECIDE', 'EXTERNAL_API', ?, ?, "
                + "'{\"messages\":[{\"content\":\"온수가 안 나와요\"}]}'::jsonb, 1, ?) RETURNING id", Long.class,
                inquiryId, messageId, status, errorMessage, UUID.randomUUID().toString());
    }

    private long notification(long inquiryId, String sendStatus, int attempts, boolean retryLater) {
        return jdbc.queryForObject("INSERT INTO notification (owner_id, recipient, event_type, ref_type, ref_id, "
                + "channel, dedupe_key, send_status, attempt_count, next_attempt_at) "
                + "VALUES (?, 'CUSTOMER', 'NEEDS_CHECK', 'INQUIRY', ?, 'SMS', ?, ?, ?, "
                + (retryLater ? "CURRENT_TIMESTAMP + interval '1 minute'" : "NULL") + ") RETURNING id", Long.class,
                ownerId, inquiryId, "test-" + UUID.randomUUID(), sendStatus, attempts);
    }

    private long photo(long inquiryId, String uploadStatus) {
        return jdbc.queryForObject("INSERT INTO photo (inquiry_id, s3_key_original, mime_type, size_bytes, "
                + "upload_status) VALUES (?, ?, 'image/jpeg', 1000, ?) RETURNING id", Long.class, inquiryId,
                "inquiries/" + inquiryId + "/" + UUID.randomUUID() + ".jpg", uploadStatus);
    }

    private ResultActions getAs(String token, String path) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }
}
