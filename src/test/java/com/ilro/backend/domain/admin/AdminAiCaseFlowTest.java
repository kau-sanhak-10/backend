package com.ilro.backend.domain.admin;

import com.ilro.backend.domain.inquiry.service.IntakeTerms;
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

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 운영 AI 오류 사례 검토 (O-10, 명세 4.8, BE-23)
// 사례: AI 판단 기록 가운데 실패 / 사람에게 넘김 / AI가 적은 값이 나중에 바뀐 것. 원문·개인정보는 응답에 없음
// 검토: 판단 기록 1건에 1개만 저장하고 다시 조회됨. 저장해도 문의·접수 항목·예약·알림은 그대로
@SpringBootTest
@Import(TestSmsConfig.class)
class AdminAiCaseFlowTest {

    private static final String CASES = "/api/v1/admin/ai-cases";

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private IntakeTerms intakeTerms;

    private MockMvc mockMvc;
    private TestAccounts accounts;
    private long ownerId;
    private long adminId;
    private String staff;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        accounts = new TestAccounts(jdbc);
        ownerId = accounts.approvedOwner(accounts.newPhone());
        adminId = accounts.admin(accounts.newPhone());
        staff = accounts.adminToken(adminId, "STAFF");
    }

    @AfterEach
    void tearDown() {
        accounts.cleanUp();
    }

    @Test
    @DisplayName("사례 목록 - 실패·사람 전달만 사례, 처리 단계·결과·적용 버전을 보여 주고 원문은 없음 (STAFF도 조회)")
    void listsCases() throws Exception {
        long inquiryId = inquiry();
        long messageId = message(inquiryId);
        long timeout = jdbc.queryForObject("INSERT INTO ai_decision (inquiry_id, message_id, stage, failed_stage, "
                + "decided_by, status, error_message, prompt_version, rule_version, manual_version, latency_ms, "
                + "input_snapshot, input_version, request_id) VALUES (?, ?, 'DECIDE', 'EXTRACT', 'EXTERNAL_API', "
                + "'TIMEOUT', 'AI_MODEL_TIMEOUT', 'intake-ai05-v5', 'rules-ai05-v5', 'manual@9f1c', 30000, "
                + "'{\"messages\":[{\"content\":\"온수가 안 나와요\"}]}'::jsonb, 1, ?) RETURNING id", Long.class,
                inquiryId, messageId, UUID.randomUUID().toString());
        // 단계·버전을 모르는 실패 (연결 실패 등 AI 서버 답을 못 받은 경우)
        long unknown = decision(inquiryId, messageId, "FAILED", null, "CONNECTION_FAILED");
        long stale = decision(inquiryId, messageId, "STALE", null, "INPUT_SUPERSEDED");
        long asked = decision(inquiryId, messageId, "SUCCESS", "ASK_MORE_INFO", null);
        long handoff = decision(inquiryId, messageId, "SUCCESS", "ESCALATE_TO_OWNER", null);

        String body = list("?ownerId=" + ownerId)
                .andExpect(jsonPath("$.result.totalElements").value(3))
                .andExpect(jsonPath("$.result.content[*].decisionId")
                        .value(contains((int) handoff, (int) unknown, (int) timeout)))
                .andExpect(jsonPath(item(timeout, "caseTypes[*]")).value(contains("FAILURE")))
                .andExpect(jsonPath(item(timeout, "ownerId")).value(contains((int) ownerId)))
                .andExpect(jsonPath(item(timeout, "inquiryId")).value(contains((int) inquiryId)))
                .andExpect(jsonPath(item(timeout, "stage")).value(contains("DECIDE")))
                .andExpect(jsonPath(item(timeout, "failedStage")).value(contains("EXTRACT")))
                .andExpect(jsonPath(item(timeout, "status")).value(contains("TIMEOUT")))
                .andExpect(jsonPath(item(timeout, "errorCode")).value(contains("AI_MODEL_TIMEOUT")))
                .andExpect(jsonPath(item(timeout, "promptVersion")).value(contains("intake-ai05-v5")))
                .andExpect(jsonPath(item(timeout, "ruleVersion")).value(contains("rules-ai05-v5")))
                .andExpect(jsonPath(item(timeout, "manualVersion")).value(contains("manual@9f1c")))
                .andExpect(jsonPath(item(timeout, "modelName")).value(contains(nullValue())))
                .andExpect(jsonPath(item(timeout, "latencyMs")).value(contains(30000)))
                .andExpect(jsonPath(item(timeout, "createdAt")).isNotEmpty())
                .andExpect(jsonPath(item(timeout, "reviewStatus")).value(contains("UNREVIEWED")))
                .andExpect(jsonPath(item(timeout, "review")).value(contains(nullValue())))
                .andExpect(jsonPath(item(timeout, "corrections[*]")).value(empty()))
                // 모르는 값은 null로 그대로 보여 줌
                .andExpect(jsonPath(item(unknown, "failedStage")).value(contains(nullValue())))
                .andExpect(jsonPath(item(unknown, "manualVersion")).value(contains(nullValue())))
                .andExpect(jsonPath(item(unknown, "errorCode")).value(contains("CONNECTION_FAILED")))
                .andExpect(jsonPath(item(handoff, "caseTypes[*]")).value(contains("HANDOFF")))
                .andExpect(jsonPath(item(handoff, "status")).value(contains("SUCCESS")))
                .andExpect(jsonPath(item(handoff, "action")).value(contains("ESCALATE_TO_OWNER")))
                .andExpect(jsonPath(item(handoff, "ruleReason")).value(contains("LOW_CONFIDENCE")))
                .andExpect(jsonPath(item(handoff, "failedStage")).value(contains(nullValue())))
                // 새 입력에 밀린 결과(STALE)와 평범한 성공은 사례가 아님
                .andExpect(jsonPath(item(stale, "status")).isEmpty())
                .andExpect(jsonPath(item(asked, "status")).isEmpty())
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("온수").doesNotContain("inputSnapshot").doesNotContain("outputRaw");

        list("?ownerId=" + ownerId + "&caseType=FAILURE")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) unknown, (int) timeout)));
        list("?ownerId=" + ownerId + "&caseType=HANDOFF")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) handoff)));
        list("?ownerId=" + ownerId + "&caseType=CORRECTED")
                .andExpect(jsonPath("$.result.content").value(empty()));

        // 쪽 나누기 - 최근 것부터
        list("?ownerId=" + ownerId + "&size=2")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) handoff, (int) unknown)))
                .andExpect(jsonPath("$.result.totalPages").value(2))
                .andExpect(jsonPath("$.result.isLast").value(false));
        list("?ownerId=" + ownerId + "&size=2&page=1")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) timeout)))
                .andExpect(jsonPath("$.result.isLast").value(true));
    }

    @Test
    @DisplayName("고쳐진 값 - AI가 적은 값이 바뀌면 사례, 검토 전에는 정답으로 표시하지 않음 (증상 원문은 싣지 않음)")
    void correctedValuesAreNotAnswersUntilReviewed() throws Exception {
        long inquiryId = inquiry();
        long messageId = message(inquiryId);
        long decisionId = decision(inquiryId, messageId, "SUCCESS", "ASK_MORE_INFO", null);
        aiField(inquiryId, decisionId, messageId, "model", "L20-22HFN", "CONFIRMED");
        aiField(inquiryId, decisionId, messageId, "symptom", "온수가 안 나와요", "CONFIRMED");
        aiField(inquiryId, decisionId, messageId, "manufacturer", "귀뚜라미", "CONFIRMED");
        // AI가 미확인으로 둔 값은 나중에 채워져도 고친 것이 아님
        aiField(inquiryId, decisionId, messageId, "error_code", "E29?", "UNCONFIRMED");

        list("?ownerId=" + ownerId).andExpect(jsonPath("$.result.content").value(empty()));

        // 사장님이 실제 수정 API로 모델·증상·오류코드를 고침 (제조사는 그대로)
        ownerSets(inquiryId, field("model", "E11-20H"), field("symptom", "난방이 안 돼요"),
                field("error_code", "E297"));

        String body = list("?ownerId=" + ownerId + "&caseType=CORRECTED")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) decisionId)))
                .andExpect(jsonPath(item(decisionId, "caseTypes[*]")).value(contains("CORRECTED")))
                .andExpect(jsonPath(item(decisionId, "corrections[*].fieldKey"))
                        .value(containsInAnyOrder("model", "symptom")))
                .andExpect(jsonPath(correction(decisionId, "model", "aiValue")).value(contains("L20-22HFN")))
                .andExpect(jsonPath(correction(decisionId, "model", "correctedValue")).value(contains("E11-20H")))
                .andExpect(jsonPath(correction(decisionId, "model", "correctedBy")).value(contains("OWNER")))
                .andExpect(jsonPath(correction(decisionId, "model", "confirmedAsAnswer")).value(contains(false)))
                .andExpect(jsonPath(correction(decisionId, "model", "valueHidden")).value(contains(false)))
                // 증상은 고객이 쓴 문장이라 고쳐졌다는 사실만
                .andExpect(jsonPath(correction(decisionId, "symptom", "valueHidden")).value(contains(true)))
                .andExpect(jsonPath(correction(decisionId, "symptom", "aiValue")).value(contains(nullValue())))
                .andExpect(jsonPath(correction(decisionId, "symptom", "correctedValue")).value(contains(nullValue())))
                .andExpect(jsonPath(correction(decisionId, "symptom", "confirmedAsAnswer")).value(contains(false)))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("온수").doesNotContain("난방");

        // 더 봐야 함 - 아직 정답이 아님
        review(decisionId, "{\"reviewStatus\":\"NEEDS_REVIEW\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.corrections[*].confirmedAsAnswer").value(contains(false, false)));
        // AI 오류로 확정해야 고친 값을 정답으로 표시
        review(decisionId, "{\"reviewStatus\":\"CONFIRMED_ERROR\",\"errorCategory\":\"EXTRACTION\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.corrections[*].confirmedAsAnswer").value(contains(true, true)));
        list("?ownerId=" + ownerId)
                .andExpect(jsonPath(correction(decisionId, "model", "confirmedAsAnswer")).value(contains(true)));
        // 오류가 아니라고 판단하면(고친 값이 틀렸을 수 있음) 다시 정답이 아님
        review(decisionId, "{\"reviewStatus\":\"NOT_ERROR\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.corrections[*].confirmedAsAnswer").value(contains(false, false)));
    }

    @Test
    @DisplayName("고쳐진 값 - AI 값을 그대로 다시 확인한 행은 건너뛰고, 그 뒤에 바뀐 값을 찾음")
    void findsChangeAfterRepeatedValue() throws Exception {
        long inquiryId = inquiry();
        long messageId = message(inquiryId);
        long decisionId = decision(inquiryId, messageId, "SUCCESS", "ASK_MORE_INFO", null);
        aiField(inquiryId, decisionId, messageId, "model", "L20-22HFN", "CONFIRMED");

        // 사장님이 AI 값을 그대로 저장 (새 행이 생김) - 아직 고친 것이 아님
        ownerSets(inquiryId, field("model", "L20-22HFN"));
        list("?ownerId=" + ownerId + "&caseType=CORRECTED").andExpect(jsonPath("$.result.content").value(empty()));

        // 그 뒤에 다른 값으로 바꿈 - AI 값이 고쳐진 것
        ownerSets(inquiryId, field("model", "E11-20H"));
        list("?ownerId=" + ownerId + "&caseType=CORRECTED")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) decisionId)))
                .andExpect(jsonPath(correction(decisionId, "model", "aiValue")).value(contains("L20-22HFN")))
                .andExpect(jsonPath(correction(decisionId, "model", "correctedValue")).value(contains("E11-20H")))
                .andExpect(jsonPath(correction(decisionId, "model", "correctedBy")).value(contains("OWNER")));
    }

    @Test
    @DisplayName("정답 표시 - 확정한 검토 뒤에 새로 고쳐진 값은 다시 검토할 때까지 정답이 아님")
    void laterCorrectionsNeedNewReview() throws Exception {
        long inquiryId = inquiry();
        long messageId = message(inquiryId);
        long decisionId = decision(inquiryId, messageId, "SUCCESS", "ASK_MORE_INFO", null);
        aiField(inquiryId, decisionId, messageId, "model", "L20-22HFN", "CONFIRMED");
        aiField(inquiryId, decisionId, messageId, "error_code", "E2", "CONFIRMED");
        ownerSets(inquiryId, field("model", "E11-20H"));

        review(decisionId, "{\"reviewStatus\":\"CONFIRMED_ERROR\",\"errorCategory\":\"EXTRACTION\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.corrections[*].confirmedAsAnswer").value(contains(true)));

        // 검토 뒤에 사장님이 오류코드도 고침 - 운영자가 본 적 없는 값
        ownerSets(inquiryId, field("error_code", "E297"));
        list("?ownerId=" + ownerId)
                .andExpect(jsonPath(correction(decisionId, "model", "confirmedAsAnswer")).value(contains(true)))
                .andExpect(jsonPath(correction(decisionId, "error_code", "correctedValue")).value(contains("E297")))
                .andExpect(jsonPath(correction(decisionId, "error_code", "confirmedAsAnswer")).value(contains(false)));

        // 다시 확정하면 그때까지 고친 값 모두 정답
        review(decisionId, "{\"reviewStatus\":\"CONFIRMED_ERROR\",\"errorCategory\":\"EXTRACTION\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.corrections[*].confirmedAsAnswer").value(contains(true, true)));
    }

    @Test
    @DisplayName("개인정보 가림 - 고객 이름·전화번호나 전화번호처럼 보이는 값이 들어간 항목은 값 없이 가렸다는 표시만")
    void hidesValuesWithPersonalData() throws Exception {
        long inquiryId = inquiry();
        long customerId = jdbc.queryForObject("INSERT INTO customer (owner_id, name, phone) "
                + "VALUES (?, '홍길동', '01098765432') RETURNING id", Long.class, ownerId);
        jdbc.update("UPDATE inquiry SET customer_id = ? WHERE id = ?", customerId, inquiryId);
        long messageId = message(inquiryId);
        long decisionId = decision(inquiryId, messageId, "SUCCESS", "ASK_MORE_INFO", null);
        // AI가 고객 이름을 모델 칸에 잘못 옮겨 적음
        aiField(inquiryId, decisionId, messageId, "model", "홍 길동 보일러", "CONFIRMED");
        // 사장님이 고친 값에 고객 번호가 들어감 / 전화번호처럼 보이는 값
        aiField(inquiryId, decisionId, messageId, "controller_model", "CTR-5700", "CONFIRMED");
        aiField(inquiryId, decisionId, messageId, "manufacturer", "귀뚜라미", "CONFIRMED");
        aiField(inquiryId, decisionId, messageId, "error_code", "E2", "CONFIRMED");
        ownerSets(inquiryId, field("model", "L20-22HFN"), field("controller_model", "010 9876 5432"),
                field("manufacturer", "경동나비엔 02-555-1234"), field("error_code", "E297"));

        String body = list("?ownerId=" + ownerId + "&caseType=CORRECTED")
                .andExpect(jsonPath(item(decisionId, "corrections[*].fieldKey"))
                        .value(containsInAnyOrder("model", "controller_model", "manufacturer", "error_code")))
                .andExpect(jsonPath(correction(decisionId, "model", "valueHidden")).value(contains(true)))
                .andExpect(jsonPath(correction(decisionId, "model", "aiValue")).value(contains(nullValue())))
                .andExpect(jsonPath(correction(decisionId, "model", "correctedValue")).value(contains(nullValue())))
                .andExpect(jsonPath(correction(decisionId, "controller_model", "valueHidden")).value(contains(true)))
                .andExpect(jsonPath(correction(decisionId, "manufacturer", "valueHidden")).value(contains(true)))
                // 개인정보가 없는 값은 그대로
                .andExpect(jsonPath(correction(decisionId, "error_code", "valueHidden")).value(contains(false)))
                .andExpect(jsonPath(correction(decisionId, "error_code", "aiValue")).value(contains("E2")))
                .andExpect(jsonPath(correction(decisionId, "error_code", "correctedValue")).value(contains("E297")))
                .andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("길동").doesNotContain("9876").doesNotContain("5432")
                .doesNotContain("555").doesNotContain("CTR-5700");
    }

    @Test
    @DisplayName("검토 저장 - 판단 기록 1건에 1개, 다시 저장하면 바뀌고 목록에서 다시 조회됨")
    void savesAndReadsReview() throws Exception {
        long inquiryId = inquiry();
        long messageId = message(inquiryId);
        long failed = decision(inquiryId, messageId, "INVALID_OUTPUT", null, "AI_OUTPUT_INVALID");
        long other = decision(inquiryId, messageId, "TIMEOUT", null, "READ_TIMEOUT");
        long plain = decision(inquiryId, messageId, "SUCCESS", "ASK_MORE_INFO", null);

        review(failed, "{\"reviewStatus\":\"NEEDS_REVIEW\",\"memo\":\"  형식 오류가 반복되는지 확인  \"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.decisionId").value((int) failed))
                .andExpect(jsonPath("$.result.status").value("INVALID_OUTPUT"))
                .andExpect(jsonPath("$.result.reviewStatus").value("NEEDS_REVIEW"))
                .andExpect(jsonPath("$.result.review.errorCategory").value(nullValue()))
                .andExpect(jsonPath("$.result.review.priority").value(nullValue()))
                .andExpect(jsonPath("$.result.review.memo").value("형식 오류가 반복되는지 확인"))
                .andExpect(jsonPath("$.result.review.reviewedBy").value((int) adminId))
                .andExpect(jsonPath("$.result.review.reviewedAt").isNotEmpty());

        list("?ownerId=" + ownerId + "&reviewStatus=NEEDS_REVIEW")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) failed)));
        list("?ownerId=" + ownerId + "&reviewStatus=UNREVIEWED")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) other)));

        // 다른 운영자가 다시 저장 - 보낸 값으로 전체를 바꿈 (안 보낸 메모는 비움), 행은 하나
        long superId = accounts.admin(accounts.newPhone());
        mockMvc.perform(patch(CASES + "/" + failed)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accounts.adminToken(superId, "SUPER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reviewStatus\":\"CONFIRMED_ERROR\",\"errorCategory\":\"SUMMARY\","
                                + "\"priority\":\"HIGH\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.reviewStatus").value("CONFIRMED_ERROR"))
                .andExpect(jsonPath("$.result.review.errorCategory").value("SUMMARY"))
                .andExpect(jsonPath("$.result.review.priority").value("HIGH"))
                .andExpect(jsonPath("$.result.review.memo").value(nullValue()))
                .andExpect(jsonPath("$.result.review.reviewedBy").value((int) superId));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_case_review WHERE ai_decision_id = ?",
                Integer.class, failed)).isEqualTo(1);
        list("?ownerId=" + ownerId + "&reviewStatus=NEEDS_REVIEW")
                .andExpect(jsonPath("$.result.content").value(empty()));
        list("?ownerId=" + ownerId + "&reviewStatus=CONFIRMED_ERROR&caseType=FAILURE")
                .andExpect(jsonPath("$.result.content[*].decisionId").value(contains((int) failed)))
                .andExpect(jsonPath(item(failed, "review.errorCategory")).value(contains("SUMMARY")));

        // 사례로 잡히지 않은 기록도 검토를 남길 수 있고, 남기면 목록에 나옴 (이유는 비어 있음)
        review(plain, "{\"reviewStatus\":\"NOT_ERROR\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.result.caseTypes").value(empty()));
        list("?ownerId=" + ownerId)
                .andExpect(jsonPath("$.result.content[*].decisionId")
                        .value(contains((int) plain, (int) other, (int) failed)))
                .andExpect(jsonPath(item(plain, "reviewStatus")).value(contains("NOT_ERROR")));
    }

    @Test
    @DisplayName("검토는 기록일 뿐 - 저장해도 문의·접수 항목·알림·예약·판단 기록은 그대로 (사장님 확인 업무를 만들지 않음)")
    void reviewChangesNothingElse() throws Exception {
        long inquiryId = inquiry();
        long messageId = message(inquiryId);
        long decisionId = decision(inquiryId, messageId, "SUCCESS", "ASK_MORE_INFO", null);
        aiField(inquiryId, decisionId, messageId, "model", "L20-22HFN", "CONFIRMED");
        // 참고정보(모델 줄 이름)가 미확인인 상태
        aiField(inquiryId, decisionId, messageId, "controller_model", null, "UNCONFIRMED");
        ownerSets(inquiryId, field("model", "E11-20H"));
        Map<String, Object> before = snapshot(inquiryId, decisionId);

        review(decisionId, "{\"reviewStatus\":\"NEEDS_REVIEW\",\"memo\":\"참고정보 미확인 사례\"}")
                .andExpect(status().isOk());
        assertThat(snapshot(inquiryId, decisionId)).isEqualTo(before);

        review(decisionId, "{\"reviewStatus\":\"CONFIRMED_ERROR\",\"errorCategory\":\"MANUAL_SEARCH\","
                + "\"priority\":\"LOW\"}").andExpect(status().isOk());
        assertThat(snapshot(inquiryId, decisionId)).isEqualTo(before);
        // 고친 값을 정답으로 표시해도 접수 항목의 현재 값은 사장님이 넣은 그대로
        assertThat(jdbc.queryForObject("SELECT field_value FROM inquiry_field WHERE inquiry_id = ? "
                + "AND field_key = 'model' AND is_current", String.class, inquiryId)).isEqualTo("E11-20H");
    }

    @Test
    @DisplayName("잘못된 요청 - 상태 없음·UNREVIEWED·확정인데 단계 없음·오류 아님인데 단계 있음·긴 메모 400, 없는 기록 404, 사장님 403")
    void rejectsBadRequests() throws Exception {
        long inquiryId = inquiry();
        long decisionId = decision(inquiryId, message(inquiryId), "TIMEOUT", null, "READ_TIMEOUT");

        review(decisionId, "{}").andExpect(status().isBadRequest());
        review(decisionId, "{\"reviewStatus\":\"UNREVIEWED\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.result[0].field").value("reviewStatus"));
        review(decisionId, "{\"reviewStatus\":\"DONE\"}").andExpect(status().isBadRequest());
        review(decisionId, "{\"reviewStatus\":\"CONFIRMED_ERROR\"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.result[0].field").value("errorCategory"));
        review(decisionId, "{\"reviewStatus\":\"NOT_ERROR\",\"errorCategory\":\"SUMMARY\",\"priority\":\"LOW\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.result[*].field").value(contains("errorCategory", "priority")));
        review(decisionId, "{\"reviewStatus\":\"NEEDS_REVIEW\",\"memo\":\"" + "가".repeat(501) + "\"}")
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_case_review WHERE ai_decision_id = ?",
                Integer.class, decisionId)).isZero();

        review(Long.MAX_VALUE, "{\"reviewStatus\":\"NEEDS_REVIEW\"}").andExpect(status().isNotFound());

        getAs(staff, CASES + "?caseType=RETRY").andExpect(status().isBadRequest());
        getAs(staff, CASES + "?reviewStatus=DONE").andExpect(status().isBadRequest());
        getAs(staff, CASES + "?size=0").andExpect(status().isBadRequest());
        getAs(staff, CASES + "?size=101").andExpect(status().isBadRequest());
        getAs(staff, CASES + "?page=-1").andExpect(status().isBadRequest());

        String owner = accounts.ownerToken(ownerId);
        getAs(owner, CASES).andExpect(status().isForbidden());
        mockMvc.perform(patch(CASES + "/" + decisionId).header(HttpHeaders.AUTHORIZATION, "Bearer " + owner)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reviewStatus\":\"NEEDS_REVIEW\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(CASES)).andExpect(status().isUnauthorized());
    }

    // 검토와 상관없는 것들 - 문의 상태·담당·버전, 접수 항목, 알림, 예약, 메시지, 판단 기록
    private Map<String, Object> snapshot(long inquiryId, long decisionId) {
        Map<String, Object> inquiry = jdbc.queryForMap("SELECT status, handler_mode, version, ai_input_seq, "
                + "updated_at FROM inquiry WHERE id = ?", inquiryId);
        List<Map<String, Object>> fields = jdbc.queryForList("SELECT id, field_key, field_value, source, status, "
                + "is_current FROM inquiry_field WHERE inquiry_id = ? ORDER BY id", inquiryId);
        Map<String, Object> decision = jdbc.queryForMap("SELECT status, action, rule_reason, failed_stage "
                + "FROM ai_decision WHERE id = ?", decisionId);
        return Map.of("inquiry", inquiry, "fields", fields, "decision", decision,
                "notifications", jdbc.queryForObject("SELECT count(*) FROM notification WHERE owner_id = ?",
                        Integer.class, ownerId),
                "reservations", jdbc.queryForObject("SELECT count(*) FROM reservation WHERE owner_id = ?",
                        Integer.class, ownerId),
                "messages", jdbc.queryForObject("SELECT count(*) FROM message WHERE inquiry_id = ?",
                        Integer.class, inquiryId),
                "handoffs", jdbc.queryForObject("SELECT count(*) FROM handoff_request WHERE inquiry_id = ?",
                        Integer.class, inquiryId));
    }

    private ResultActions list(String query) throws Exception {
        return getAs(staff, CASES + query).andExpect(status().isOk());
    }

    private ResultActions review(long decisionId, String json) throws Exception {
        return mockMvc.perform(patch(CASES + "/" + decisionId)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + staff)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private static String item(long decisionId, String field) {
        return "$.result.content[?(@.decisionId == " + decisionId + ")]." + field;
    }

    private static String correction(long decisionId, String fieldKey, String field) {
        return item(decisionId, "corrections[?(@.fieldKey == '" + fieldKey + "')]." + field);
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

    private long message(long inquiryId) {
        return jdbc.queryForObject("INSERT INTO message (inquiry_id, sender, content, delivery_status) "
                + "VALUES (?, 'CUSTOMER', '온수가 안 나와요', 'SENT') RETURNING id", Long.class, inquiryId);
    }

    // 성공이면 action 필수 (사람 전달은 이유도), 실패면 errorMessage
    private long decision(long inquiryId, long messageId, String status, String action, String errorMessage) {
        return jdbc.queryForObject("INSERT INTO ai_decision (inquiry_id, message_id, stage, decided_by, status, "
                + "action, rule_reason, error_message, input_snapshot, input_version, request_id) "
                + "VALUES (?, ?, 'DECIDE', 'EXTERNAL_API', ?, ?, ?, ?, "
                + "'{\"messages\":[{\"content\":\"온수가 안 나와요\"}]}'::jsonb, 1, ?) RETURNING id", Long.class,
                inquiryId, messageId, status, action,
                "ESCALATE_TO_OWNER".equals(action) ? "LOW_CONFIDENCE" : null, errorMessage,
                UUID.randomUUID().toString());
    }

    // AI 판단이 적은 접수 항목 (고객 설명 근거)
    private void aiField(long inquiryId, long decisionId, long messageId, String fieldKey, String value,
                         String status) {
        jdbc.update("INSERT INTO inquiry_field (inquiry_id, field_key, field_value, source, status, "
                + "ai_decision_id, message_id, unconfirmed_reason) VALUES (?, ?, ?, 'CUSTOMER', ?, ?, ?, ?)",
                inquiryId, fieldKey, value, status, decisionId, messageId,
                "UNCONFIRMED".equals(status) ? "LOW_CONFIDENCE" : null);
    }

    private void ownerSets(long inquiryId, String... fields) throws Exception {
        Integer version = jdbc.queryForObject("SELECT version FROM inquiry WHERE id = ?", Integer.class, inquiryId);
        mockMvc.perform(patch("/api/v1/owner/inquiries/" + inquiryId)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accounts.ownerToken(ownerId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":" + version + ",\"fields\":[" + String.join(",", fields) + "]}"))
                .andExpect(status().isOk());
    }

    private static String field(String fieldKey, String value) {
        return "{\"fieldKey\":\"" + fieldKey + "\",\"value\":\"" + value + "\"}";
    }

    private ResultActions getAs(String token, String path) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }
}
