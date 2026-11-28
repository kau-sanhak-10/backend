package com.ilro.backend.domain.admin;

import com.ilro.backend.domain.inquiry.service.IntakeTerms;
import com.ilro.backend.support.TestAccounts;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 연동 운영 (O-07·O-08·O-12, 명세 4.8, BE-20)
// 실패 작업: 작업 테이블 없이 메시지·AI 판단·알림·사진의 실패 상태를 종류별로 모아 보여줌. 원문·번호는 응답에 없음
@SpringBootTest
class AdminOperationsFlowTest {

    private static final String FAILED_JOBS = "/api/v1/admin/failed-jobs";

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private IntakeTerms intakeTerms;

    private MockMvc mockMvc;
    private TestAccounts accounts;
    private long ownerId;
    private String staff;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        accounts = new TestAccounts(jdbc);
        ownerId = accounts.approvedOwner(accounts.newPhone());
        staff = accounts.adminToken(accounts.admin(accounts.newPhone()), "STAFF");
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
