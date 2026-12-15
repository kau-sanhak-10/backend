package com.ilro.backend.domain.ai;

import com.ilro.backend.domain.ai.service.AiAnalysisService;
import com.ilro.backend.domain.ai.service.AiAnalysisQueue;
import com.ilro.backend.domain.ai.service.AiAnalysisRequested;
import com.ilro.backend.domain.ai.service.AiAnalysisStore;
import com.ilro.backend.domain.inquiry.entity.HandlerMode;
import com.ilro.backend.domain.inquiry.entity.InquiryFieldSource;
import com.ilro.backend.domain.inquiry.entity.MessageSender;
import com.ilro.backend.domain.inquiry.repository.InquiryRepository;
import com.ilro.backend.domain.owner.entity.WorkCategory;
import com.ilro.backend.infra.ai.AiCallResult;
import com.ilro.backend.infra.ai.AiCallResult.Outcome;
import com.ilro.backend.infra.ai.AnalyzeRequest;
import com.ilro.backend.infra.ai.AnalyzeResult;
import com.ilro.backend.infra.ai.AnalyzeResult.Evidence;
import com.ilro.backend.infra.ai.AnalyzeResult.Fact;
import com.ilro.backend.infra.ai.HttpAiAnalyzeClient;
import com.ilro.backend.support.ScriptedAiClient;
import com.ilro.backend.support.TestAccounts;
import com.ilro.backend.support.TestAiConfig;
import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import tools.jackson.databind.json.JsonMapper;
import com.ilro.backend.infra.storage.LocalPhotoStorage;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// AI 분석 결과 적용·재시도 (BE-05 완료 기준, 명세 6장) - 정해 둔 AI 답으로 분석 작업을 바로 부름
// 시도당 2초·전체 3초로 줄여서 확인 (운영 30초·60초와 같은 규칙)
@SpringBootTest(properties = {"app.ai.attempt-timeout=PT2S", "app.ai.total-budget=PT3S"})
@Import(TestAiConfig.class)
class AiAnalysisFlowTest {

    private static final String ALL_CONSENTS = """
            {"consents":[{"type":"PRIVACY_REQUIRED","termsVersion":"2026-10-v1"},
                         {"type":"PHOTO","termsVersion":"2026-10-v1"}]}""";

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private JsonMapper jsonMapper;
    @Autowired
    private AiAnalysisService analysisService;
    @Autowired
    private AiAnalysisStore store;
    @Autowired
    private InquiryRepository inquiryRepository;
    @Autowired
    private ScriptedAiClient ai;
    @Autowired
    private LocalPhotoStorage photoStorage;

    private MockMvc mockMvc;
    private TestAccounts accounts;
    private long ownerId;
    private String ownerPhone;

    private record Session(long inquiryId, String token) {

        String path(String suffix) {
            return "/api/v1/customer/inquiries/" + inquiryId + suffix;
        }
    }

    @BeforeEach
    void setUp() {
        ai.reset();
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        accounts = new TestAccounts(jdbc);
        ownerPhone = accounts.newPhone();
        ownerId = accounts.approvedOwner(ownerPhone);
        jdbc.update("INSERT INTO owner_work_type (owner_id, work_category, duration_minutes, is_active) "
                + "VALUES (?, 'REPAIR', 60, true), (?, 'INSPECTION', 60, true), (?, 'LEAK', 90, false)",
                ownerId, ownerId, ownerId);
    }

    @AfterEach
    void tearDown() {
        ai.reset();
        accounts.cleanUp();
    }

    @Test
    @DisplayName("성공 - 사실·작업·AI 답변·판단을 한 번에 저장, version 1 오름·AI 입력 순번 그대로")
    void applySuccess() throws Exception {
        Session session = startInquiry();
        long messageId = send(session, "보일러 밑에서 물이 새요");
        Map<String, Object> before = inquiry(session);
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE").fact("symptom", "보일러 밑 누수", messageId).category("REPAIR")));

        analysisService.analyze(session.inquiryId());

        AnalyzeRequest sent = ai.requests().getFirst();
        assertThat(sent.inquiryId()).isEqualTo(session.inquiryId());
        assertThat(sent.ownerId()).isEqualTo(ownerId);
        assertThat(sent.inputVersion()).isEqualTo(((Number) before.get("ai_input_seq")).longValue());
        assertThat(sent.handlerMode()).isEqualTo(HandlerMode.AI);
        assertThat(sent.business().activeWorkCategories()).containsExactly(WorkCategory.INSPECTION,
                WorkCategory.REPAIR);
        assertThat(sent.business().autoBookingEnabled()).isFalse();
        // 첫인사도 대화의 일부로 함께 보냄
        assertThat(sent.messages()).hasSize(2);
        assertThat(sent.messages().getFirst().sender()).isEqualTo(MessageSender.AI);
        assertThat(sent.messages().getLast()).satisfies(message -> {
            assertThat(message.messageId()).isEqualTo(messageId);
            assertThat(message.sender()).isEqualTo(MessageSender.CUSTOMER);
            assertThat(message.content()).isEqualTo("보일러 밑에서 물이 새요");
        });
        assertThat(sent.fields()).isEmpty();
        assertThat(sent.askCounts()).isEmpty();
        assertThat(sent.photos()).isEmpty();
        assertThat(ai.timeouts()).containsExactly(Duration.ofSeconds(2));

        Map<String, Object> decision = jdbc.queryForMap("SELECT id, message_id, stage, status, action, rule_reason, "
                + "decided_by, model_name, prompt_version, rule_version, intent, confidence, latency_ms, input_tokens, "
                + "output_tokens, input_version, request_id, output_raw::text AS output_raw FROM ai_decision "
                + "WHERE inquiry_id = ?", session.inquiryId());
        assertThat(decision).containsEntry("message_id", messageId)
                .containsEntry("stage", "DECIDE")
                .containsEntry("status", "SUCCESS")
                .containsEntry("action", "CHECK_SCHEDULE")
                .containsEntry("rule_reason", "DONE")
                .containsEntry("decided_by", "EXTERNAL_API")
                .containsEntry("model_name", "claude-haiku-4-5")
                .containsEntry("prompt_version", "v5.2")
                .containsEntry("rule_version", "rules@abc123")
                .containsEntry("intent", "ANSWER")
                .containsEntry("confidence", new BigDecimal("0.88"))
                .containsEntry("latency_ms", 1200)
                .containsEntry("input_tokens", 900)
                .containsEntry("output_tokens", 120)
                .containsEntry("input_version", sent.inputVersion())
                .containsEntry("request_id", sent.requestId());
        assertThat((String) decision.get("output_raw")).contains("\"success\"").contains("보일러 밑 누수");

        assertThat(jdbc.queryForMap("SELECT field_key, field_value, source, status, message_id, ai_decision_id "
                + "FROM inquiry_field WHERE inquiry_id = ? AND is_current", session.inquiryId()))
                .containsEntry("field_key", "symptom")
                .containsEntry("field_value", "보일러 밑 누수")
                .containsEntry("source", "CUSTOMER")
                .containsEntry("status", "CONFIRMED")
                .containsEntry("message_id", messageId)
                .containsEntry("ai_decision_id", decision.get("id"));
        assertThat(inquiry(session))
                .containsEntry("status", "SCHEDULING")
                .containsEntry("symptom", "보일러 밑 누수")
                .containsEntry("version", (Integer) before.get("version") + 1)
                .containsEntry("ai_input_seq", before.get("ai_input_seq"))
                .containsEntry("work_type_id", workTypeId("REPAIR"));
        assertThat(jdbc.queryForMap("SELECT delivery_status, ai_decision_id FROM message WHERE inquiry_id = ? "
                + "AND sender = 'AI' AND ai_decision_id IS NOT NULL", session.inquiryId()))
                .containsEntry("delivery_status", "SENT")
                .containsEntry("ai_decision_id", decision.get("id"));
        getAs(session.token(), session.path("/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.messages", hasSize(3)))
                .andExpect(jsonPath("$.result.messages[2].sender").value("AI"))
                .andExpect(jsonPath("$.result.messages[2].content").value("확인했어요."));

        // 이미 답한 메시지 - 다시 부르지 않음. 접수정보만 바뀌어도 새로 답하지 않음
        analysisService.analyze(session.inquiryId());
        patchAs(session.token(), session.path("/fields"), "{\"version\":" + inquiry(session).get("version")
                + ",\"fields\":[{\"fieldKey\":\"manufacturer\",\"value\":\"린나이\"}]}")
                .andExpect(status().isOk());
        analysisService.analyze(session.inquiryId());
        assertThat(ai.requests()).hasSize(1);
    }

    @Test
    @DisplayName("접수 확인 사진은 새 분석을 만들지 않고 후속 대화에도 보내지 않는다")
    void ownerOnlyPhotos() throws Exception {
        Session session = startInquiry();
        long photo = uploadedPhoto(session);
        var before = inquiry(session);
        String path = session.path("/messages/owner-photos");
        String body = jsonMapper.writeValueAsString(Map.of("clientMsgId", UUID.randomUUID().toString(),
                "photoIds", List.of(photo)));
        postAs(session.token(), path, body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.result.aiStatus").value("NONE"));
        postAs(session.token(), path, body).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.aiStatus").value("NONE"));
        postAs(session.token(), session.path("/messages"), body).andExpect(status().isBadRequest());
        assertThat(inquiry(session)).isEqualTo(before);
        assertThat(store.prepare(session.inquiryId())).isEmpty();

        long next = send(session, "난방이 안 돼요");
        var request = store.prepare(session.inquiryId()).orElseThrow().request();
        assertThat(request.photos()).isEmpty();
        assertThat(request.messages().stream().filter(m -> m.sender().name().equals("CUSTOMER"))
                .map(AnalyzeRequest.MessageItem::messageId).toList()).containsExactly(next);
    }

    @Test
    @DisplayName("사진 - 이번 메시지에 붙은 업로드 완료 사진만 원본 임시 주소로 보내고, 요청 기록에는 주소를 남기지 않음")
    void photosInRequest() throws Exception {
        Session session = startInquiry();
        long attached = uploadedPhoto(session);
        uploadedPhoto(session); // 올리기만 하고 메시지에 안 붙인 사진은 보내지 않음
        long messageId = sendWithPhoto(session, "보일러 화면 사진이에요", attached);
        ai.then(reply(answer("COMPLETE", "DONE")));

        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests().getFirst().photos()).singleElement().satisfies(photo -> {
            assertThat(photo.photoId()).isEqualTo(attached);
            assertThat(photo.messageId()).isEqualTo(messageId);
            assertThat(photo.imageUrl()).contains("inquiries/" + session.inquiryId() + "/");
        });
        // DB 기록에는 사진·메시지 번호만, 주소는 비움
        String snapshot = jdbc.queryForObject("SELECT input_snapshot::text FROM ai_decision WHERE inquiry_id = ?",
                String.class, session.inquiryId());
        assertThat(((Number) JsonPath.read(snapshot, "$.photos[0].photoId")).longValue()).isEqualTo(attached);
        assertThat((Object) JsonPath.read(snapshot, "$.photos[0].imageUrl")).isNull();
        assertThat(snapshot).doesNotContain("local-photo-storage");
    }

    @Test
    @DisplayName("적용된 사진만 다음 턴에서 재분석 제외, 미완료·새 사진 및 사장님 화면의 근거는 유지")
    void skipsOnlyAppliedPhotosOnNextTurn() throws Exception {
        Session session = startInquiry();
        long completed = uploadedPhoto(session);
        long pending = uploadedPhoto(session);
        long photoMessage = sendWithPhoto(session, "", completed);
        sendWithPhoto(session, "", pending);
        AiAnalysisStore.Snapshot stale = store.prepare(session.inquiryId()).orElseThrow();
        send(session, "사진을 먼저 확인해 주세요");
        assertThat(store.apply(stale, ok(answer("ASK_MORE_INFO", "MISSING_FIELD").analyzed(pending)
                .build(stale.request())))).isEqualTo(AiAnalysisStore.State.NEW_INPUT);

        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("symptom")
                .fact(new Fact("model", "NCB-500", "PHOTO", "CONFIRMED", null, new Evidence(null, completed)))
                .analyzed(completed)));
        analysisService.analyze(session.inquiryId());
        assertThat(ai.requests().getFirst().processedPhotoIds()).isEmpty();

        long newPhoto = uploadedPhoto(session);
        sendWithPhoto(session, "", newPhoto);
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("symptom")
                .fact(new Fact("controller_model", "CTRL-1", "PHOTO", "CONFIRMED", null,
                        new Evidence(null, newPhoto)))
                .analyzed(pending, newPhoto)));
        analysisService.analyze(session.inquiryId());

        AnalyzeRequest next = ai.requests().getLast();
        assertThat(next.processedPhotoIds()).containsExactly(completed);
        assertThat(next.photos()).extracting(AnalyzeRequest.PhotoItem::photoId)
                .containsExactly(completed, pending, newPhoto);
        assertThat(next.messages()).anySatisfy(message -> {
            assertThat(message.messageId()).isEqualTo(photoMessage);
            assertThat(message.content()).isEmpty();
        });
        assertThat(decisionStatuses(session)).containsExactly("STALE", "SUCCESS", "SUCCESS");
        getAs(accounts.ownerToken(ownerId), "/api/v1/owner/inquiries/" + session.inquiryId())
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.fields[1].value").value("NCB-500"))
                .andExpect(jsonPath("$.result.fields[1].source").value("PHOTO"))
                .andExpect(jsonPath("$.result.fields[5].fieldKey").value("controller_model"))
                .andExpect(jsonPath("$.result.fields[5].value").value("CTRL-1"))
                .andExpect(jsonPath("$.result.fields[5].photoId").value(newPhoto))
                .andExpect(jsonPath("$.result.photos[0].photoId").value(completed));
    }


    @Test
    @DisplayName("이름·전화번호·주소는 AI 서버에 보내지 않음 - 요청 기록(input_snapshot)에도 없음")
    void noPersonalInfoInRequest() throws Exception {
        Session session = startInquiry();
        putAs(session.token(), session.path("/visit-info"), """
                {"version":0,"name":"홍길동","phone":"010-1111-2222","address":"경기 고양시 덕양구 화정로 1",
                 "addressDetail":"101동 202호","lat":37.634,"lng":126.832,"accessNote":"주차는 지하 2층",
                 "workCategory":null}""")
                .andExpect(status().isOk());
        send(session, "화면에 E1이 떠요");
        ai.then(reply(answer("COMPLETE", "DONE")));

        analysisService.analyze(session.inquiryId());

        String snapshot = jdbc.queryForObject("SELECT input_snapshot::text FROM ai_decision WHERE inquiry_id = ?",
                String.class, session.inquiryId());
        assertThat(snapshot).contains("화면에 E1이 떠요")
                .doesNotContain("홍길동", "01011112222", "010-1111-2222", "화정로", "101동", "주차", ownerPhone);
        // 정리 완료(COMPLETE)는 자동 예약이 아니면 사장님 확인 + 알림
        assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK");
        long inputVersion = ai.requests().getFirst().inputVersion();
        assertThat(jdbc.queryForMap("SELECT owner_id, recipient, event_type, ref_type, channel, send_status "
                + "FROM notification WHERE dedupe_key = ?", "NEEDS_CHECK:INQUIRY:" + session.inquiryId() + ":"
                + inputVersion))
                .containsEntry("owner_id", ownerId)
                .containsEntry("recipient", "OWNER")
                .containsEntry("event_type", "NEEDS_CHECK")
                .containsEntry("ref_type", "INQUIRY")
                .containsEntry("channel", "IN_APP")
                .containsEntry("send_status", "PENDING");
        // 같은 사건의 사장님 푸시 - 발송기가 보냄 (BE-14)
        assertThat(jdbc.queryForMap("SELECT owner_id, recipient, event_type, ref_type, ref_id, channel, send_status "
                + "FROM notification WHERE dedupe_key = ?", "NEEDS_CHECK:INQUIRY:" + session.inquiryId() + ":"
                + inputVersion + ":WEB_PUSH"))
                .containsEntry("owner_id", ownerId)
                .containsEntry("recipient", "OWNER")
                .containsEntry("event_type", "NEEDS_CHECK")
                .containsEntry("ref_type", "INQUIRY")
                .containsEntry("ref_id", session.inquiryId())
                .containsEntry("channel", "WEB_PUSH")
                .containsEntry("send_status", "PENDING");
    }

    @Test
    @DisplayName("보완 질문 수 - 항목별 최초 질문은 빼고 세어 다음 요청에 보냄(1번 → 0, 2번 → 1), 대화는 오래된 순")
    void askCounts() throws Exception {
        Session session = startInquiry();
        long first = send(session, "보일러가 안 켜져요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("error_code", "model")
                .fact("symptom", "전원 안 켜짐", first)));
        analysisService.analyze(session.inquiryId());
        assertThat(inquiry(session)).containsEntry("status", "COLLECTING");

        send(session, "에러코드는 잘 모르겠어요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("error_code")));
        analysisService.analyze(session.inquiryId());
        send(session, "03이에요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE")));
        analysisService.analyze(session.inquiryId());

        List<AnalyzeRequest> requests = ai.requests();
        assertThat(requests).hasSize(3);
        assertThat(requests.get(0).askCounts()).isEmpty();
        assertThat(requests.get(1).askCounts()).containsOnly(Map.entry("error_code", 0), Map.entry("model", 0));
        assertThat(requests.get(2).askCounts()).containsOnly(Map.entry("error_code", 1), Map.entry("model", 0));
        assertThat(requests.get(1).fields()).singleElement().satisfies(field -> {
            assertThat(field.fieldKey()).isEqualTo("symptom");
            assertThat(field.source()).isEqualTo(InquiryFieldSource.CUSTOMER);
            assertThat(field.messageId()).isEqualTo(first);
        });
        assertThat(requests.get(2).messages()).extracting(AnalyzeRequest.MessageItem::sender)
                .containsExactly(MessageSender.AI, MessageSender.CUSTOMER, MessageSender.AI, MessageSender.CUSTOMER,
                        MessageSender.AI, MessageSender.CUSTOMER);
        assertThat(inquiry(session)).containsEntry("status", "SCHEDULING");
    }

    @Test
    @DisplayName("보완 질문 수 - 문자 질문·사진 요청·재촬영 요청을 항목별로 합침 (3번 물었으면 2)")
    void askCountsSumAllKinds() throws Exception {
        Session session = startInquiry();
        send(session, "보일러가 안 켜져요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("model", "error_code")));
        analysisService.analyze(session.inquiryId());
        send(session, "모델명은 모르겠어요");
        ai.then(reply(answer("REQUEST_IMAGE", "MISSING_FIELD").targets("model")));
        analysisService.analyze(session.inquiryId());
        send(session, "사진이 흐리게 찍혔어요");
        ai.then(reply(answer("REQUEST_IMAGE", "MISSING_FIELD").targets("model")));
        analysisService.analyze(session.inquiryId());
        // 질문이 아닌 답(다른 질문 답변)은 세지 않음
        send(session, "출장비는 얼마예요?");
        ai.then(reply(answer("ANSWER_SIDE_QUESTION", null).targets("model")));
        analysisService.analyze(session.inquiryId());
        send(session, "다시 찍어 볼게요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE")));
        analysisService.analyze(session.inquiryId());

        List<AnalyzeRequest> requests = ai.requests();
        assertThat(requests).hasSize(5);
        assertThat(requests.get(0).askCounts()).isEmpty();
        assertThat(requests.get(1).askCounts()).containsOnly(Map.entry("model", 0), Map.entry("error_code", 0));
        assertThat(requests.get(2).askCounts()).containsOnly(Map.entry("model", 1), Map.entry("error_code", 0));
        assertThat(requests.get(3).askCounts()).containsOnly(Map.entry("model", 2), Map.entry("error_code", 0));
        assertThat(requests.get(4).askCounts()).containsOnly(Map.entry("model", 2), Map.entry("error_code", 0));
    }

    @Test
    @DisplayName("보완 질문 수 - 실패·STALE 결과와 같은 결과를 다시 적용한 것으로는 늘지 않음")
    void askCountsOnlyApplied() throws Exception {
        Session session = startInquiry();
        send(session, "보일러가 안 켜져요");
        // 시간 초과 뒤 성공 - 적용된 질문은 하나
        ai.then(failure(Outcome.TIMEOUT, true, "AI_MODEL_TIMEOUT"))
                .then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("model")));
        analysisService.analyze(session.inquiryId());

        // 분석 중 새 메시지 - 앞 결과(질문)는 STALE로만 남고 뒤 결과만 적용
        send(session, "모델명은 모르겠어요");
        ai.then(request -> {
            send(session, "스티커가 지워졌어요");
            return ok(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("model").build(request));
        }).then(reply(answer("REQUEST_IMAGE", "MISSING_FIELD").targets("model")));
        analysisService.analyze(session.inquiryId());

        // 같은 요청의 결과를 두 번 적용
        send(session, "사진은 조금 뒤에 보낼게요");
        AiAnalysisStore.Snapshot snapshot = store.prepare(session.inquiryId()).orElseThrow();
        AiCallResult call = ok(answer("REQUEST_IMAGE", "MISSING_FIELD").targets("model").build(snapshot.request()));
        assertThat(store.apply(snapshot, call)).isEqualTo(AiAnalysisStore.State.DONE);
        assertThat(store.apply(snapshot, call)).isEqualTo(AiAnalysisStore.State.DONE);
        send(session, "여기요");
        AnalyzeRequest next = store.prepare(session.inquiryId()).orElseThrow().request();

        assertThat(decisionStatuses(session)).containsExactly("TIMEOUT", "SUCCESS", "STALE", "SUCCESS", "SUCCESS");
        List<AnalyzeRequest> requests = ai.requests();
        assertThat(requests).hasSize(4);
        assertThat(requests.get(0).askCounts()).isEmpty();
        assertThat(requests.get(1).askCounts()).isEmpty();
        assertThat(requests.get(2).askCounts()).containsOnly(Map.entry("model", 0));
        assertThat(requests.get(3).askCounts()).containsOnly(Map.entry("model", 0));
        assertThat(snapshot.request().askCounts()).containsOnly(Map.entry("model", 1));
        assertThat(next.askCounts()).containsOnly(Map.entry("model", 2));
    }

    @Test
    @DisplayName("질문 한도 전 - 정보가 확인되면 남은 횟수와 상관없이 바로 방문 시간 고르기로")
    void proceedBeforeAskLimit() throws Exception {
        Session session = startInquiry();
        long first = send(session, "물이 새요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("model").fact("symptom", "누수", first)));
        analysisService.analyze(session.inquiryId());
        long second = send(session, "NCB-500이에요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE").fact("model", "NCB-500", second)));
        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests().getLast().askCounts()).containsOnly(Map.entry("model", 0));
        assertThat(inquiry(session)).containsEntry("status", "SCHEDULING");
        assertThat(notifications(session)).isZero();
        assertThat(fieldStates(session)).containsExactly("model/CONFIRMED/null", "symptom/CONFIRMED/null");
    }

    @ParameterizedTest(name = "{0} 미확인 → {1} → {2}")
    @DisplayName("질문 한도 뒤 - 필수 항목이 미해결이면 사장님 확인, 참고 항목만 미확인이면 '미확인'으로 남기고 진행")
    @CsvSource({
            "symptom, ESCALATE_TO_OWNER, LOW_CONFIDENCE, OWNER_CHECK, 1",
            "model, CHECK_SCHEDULE, DONE, SCHEDULING, 0"
    })
    void afterAskLimit(String fieldKey, String action, String ruleReason, String expectedStatus,
                       int expectedNotifications) throws Exception {
        Session session = startInquiry();
        long first = send(session, "보일러가 이상해요");
        Answer firstAsk = answer("ASK_MORE_INFO", "MISSING_FIELD").targets(fieldKey);
        if (!fieldKey.equals("symptom")) {
            firstAsk.fact("symptom", "작동 이상", first);
        }
        ai.then(reply(firstAsk));
        analysisService.analyze(session.inquiryId());
        send(session, "잘 모르겠어요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets(fieldKey)));
        analysisService.analyze(session.inquiryId());
        send(session, "그것도 모르겠어요");
        ai.then(reply(answer("REQUEST_IMAGE", "MISSING_FIELD").targets(fieldKey)));
        analysisService.analyze(session.inquiryId());
        long last = send(session, "사진을 못 찍겠어요");
        ai.then(reply(answer(action, ruleReason).fact(new Fact(fieldKey, null, "CUSTOMER", "UNCONFIRMED",
                "ASK_LIMIT_REACHED", new Evidence(last, null)))));
        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests()).hasSize(4);
        assertThat(ai.requests().getLast().askCounts()).containsOnly(Map.entry(fieldKey, 2));
        assertThat(inquiry(session)).containsEntry("status", expectedStatus);
        assertThat(notifications(session)).isEqualTo(expectedNotifications);
        assertThat(fieldStates(session)).contains(fieldKey + "/UNCONFIRMED/ASK_LIMIT_REACHED");
    }

    @Test
    @DisplayName("분석 중 새 메시지가 오면 결과는 STALE로만 남기고 최신 입력으로 다시 분석")
    void newMessageDuringCall() throws Exception {
        Session session = startInquiry();
        long first = send(session, "물이 새요");
        ai.then(request -> {
            send(session, "아 그리고 소리도 나요");
            return ok(answer("CHECK_SCHEDULE", "DONE").fact("symptom", "오래된 결과", first).build(request));
        }).then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("model").fact("symptom", "누수·소음", first)));

        analysisService.analyze(session.inquiryId());

        List<AnalyzeRequest> requests = ai.requests();
        assertThat(requests).hasSize(2);
        assertThat(requests.get(1).inputVersion()).isEqualTo(requests.get(0).inputVersion() + 1);
        assertThat(requests.get(1).requestId()).isNotEqualTo(requests.get(0).requestId());
        assertThat(requests.get(1).messages()).hasSize(3);
        assertThat(decisionStatuses(session)).containsExactly("STALE", "SUCCESS");
        assertThat(jdbc.queryForList("SELECT field_value FROM inquiry_field WHERE inquiry_id = ?", String.class,
                session.inquiryId())).containsExactly("누수·소음");
        assertThat(aiMessages(session)).isEqualTo(1);
        assertThat(inquiry(session)).containsEntry("status", "COLLECTING");
    }

    @Test
    @DisplayName("사진 응답이 늦어도 같은 문의의 새 안전 신고를 먼저 저장하고 이전 결과는 폐기")
    void newSafetyTextDoesNotWaitForPhotoResponse() throws Exception {
        Session session = startInquiry();
        long photo = uploadedPhoto(session);
        sendWithPhoto(session, "", photo);
        var photoCallStarted = new CountDownLatch(1);
        var releasePhotoCall = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var serverThreads = Executors.newVirtualThreadPerTaskExecutor();
             var queueThread = Executors.newSingleThreadExecutor()) {
            server.setExecutor(serverThreads);
            server.createContext("/internal/v1/inquiries/analyze", exchange -> {
                try (exchange) {
                    var request = jsonMapper.readValue(exchange.getRequestBody(), AnalyzeRequest.class);
                    boolean safety = request.messages().stream().anyMatch(msg -> msg.content().contains("가스 냄새"));
                    Answer response;
                    if (safety) {
                        response = answer("ESCALATE_TO_OWNER", "SAFETY").safety().byRule();
                    } else {
                        photoCallStarted.countDown();
                        releasePhotoCall.await(10, TimeUnit.SECONDS);
                        response = answer("ASK_MORE_INFO", "MISSING_FIELD").analyzed(photo);
                    }
                    byte[] body = ok(response.build(request)).rawBody().getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
            var client = new HttpAiAnalyzeClient(jsonMapper, "http://127.0.0.1:" + server.getAddress().getPort(),
                    "test-key", Duration.ofSeconds(2));
            var service = new AiAnalysisService(store, client, Clock.systemUTC(), Duration.ofSeconds(8),
                    Duration.ofSeconds(12));
            var queue = new AiAnalysisQueue(service, inquiryRepository, queueThread::execute, Clock.systemUTC(), true);
            try {
                queue.request(session.inquiryId());
                assertThat(photoCallStarted.await(3, TimeUnit.SECONDS)).isTrue();
                long report = send(session, "가스 냄새가 나요.");
                queue.on(new AiAnalysisRequested(session.inquiryId(), report));

                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                while (!Boolean.TRUE.equals(inquiry(session).get("safety_flag")) && System.nanoTime() < until) {
                    Thread.sleep(25);
                }
                assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK").containsEntry("safety_flag", true);
                assertThat(releasePhotoCall.getCount()).isEqualTo(1);
                assertThat(decisionStatuses(session)).containsExactly("STALE", "SUCCESS");
                assertThat(jdbc.queryForObject("SELECT error_message FROM ai_decision WHERE inquiry_id = ? AND status = 'STALE'",
                        String.class, session.inquiryId())).isEqualTo("INPUT_SUPERSEDED");
                assertThat(aiMessages(session)).isEqualTo(1);
                assertThat(notifications(session)).isEqualTo(1);
                assertThat(jdbc.queryForList("SELECT id FROM message WHERE inquiry_id = ? AND sender = 'CUSTOMER' ORDER BY id",
                        Long.class, session.inquiryId())).contains(report).hasSize(2);
            } finally {
                releasePhotoCall.countDown();
                server.stop(0);
            }
        }
    }

    @Test
    @DisplayName("분석 중 사장님 응대로 바뀌면 결과를 적용하지 않고 더 부르지 않음")
    void ownerTakesOverDuringCall() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        Map<String, Object> before = inquiry(session);
        ai.then(request -> {
            jdbc.update("UPDATE inquiry SET handler_mode = 'OWNER' WHERE id = ?", session.inquiryId());
            return ok(answer("CHECK_SCHEDULE", "DONE").build(request));
        });

        analysisService.analyze(session.inquiryId());
        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests()).hasSize(1);
        assertThat(decisionStatuses(session)).containsExactly("STALE");
        assertThat(aiMessages(session)).isZero();
        assertThat(inquiry(session)).containsEntry("status", "COLLECTING")
                .containsEntry("version", before.get("version"));
        assertThat(notifications(session)).isZero();
    }

    @Test
    @DisplayName("분석 중 사장님이 직접 응대를 시작하면(API) 결과는 STALE, 그 뒤 고객 메시지에도 AI가 답하지 않음")
    void takeoverApiDuringCall() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        String ownerToken = accounts.ownerToken(ownerId);
        long seqBefore = ((Number) inquiry(session).get("ai_input_seq")).longValue();
        ai.then(request -> {
            try {
                postAs(ownerToken, "/api/v1/owner/inquiries/" + session.inquiryId() + "/takeover", "")
                        .andExpect(status().isOk());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return ok(answer("CHECK_SCHEDULE", "DONE").build(request));
        });

        analysisService.analyze(session.inquiryId());
        send(session, "언제 와요?");
        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests()).hasSize(1);
        assertThat(decisionStatuses(session)).containsExactly("STALE");
        assertThat(aiMessages(session)).isZero();
        // 직접 응대 시작 +1, 고객 메시지 +1
        assertThat(inquiry(session)).containsEntry("status", "COLLECTING")
                .containsEntry("ai_input_seq", seqBefore + 2);
    }

    @Test
    @DisplayName("시간 초과 뒤 두 번째 시도에서 성공 - 같은 요청 ID, 실패 기록엔 판단값 없이")
    void retryAfterTimeout() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        ai.then(failure(Outcome.TIMEOUT, true, "AI_MODEL_TIMEOUT"))
                .then(reply(answer("CHECK_SCHEDULE", "DONE")));

        analysisService.analyze(session.inquiryId());

        List<AnalyzeRequest> requests = ai.requests();
        assertThat(requests).hasSize(2);
        assertThat(requests.get(1).requestId()).isEqualTo(requests.get(0).requestId());
        assertThat(requests.get(1).inputVersion()).isEqualTo(requests.get(0).inputVersion());
        assertThat(ai.timeouts()).allSatisfy(timeout -> assertThat(timeout).isLessThanOrEqualTo(Duration.ofSeconds(2)));
        assertThat(decisionStatuses(session)).containsExactly("TIMEOUT", "SUCCESS");
        assertThat(jdbc.queryForMap("SELECT decided_by, action, model_name, error_message, request_id "
                + "FROM ai_decision WHERE inquiry_id = ? AND status = 'TIMEOUT'", session.inquiryId()))
                .containsEntry("decided_by", "EXTERNAL_API")
                .containsEntry("action", null)
                .containsEntry("model_name", null)
                .containsEntry("error_message", "AI_MODEL_TIMEOUT")
                .containsEntry("request_id", requests.get(0).requestId());
        assertThat(aiMessages(session)).isEqualTo(1);
        assertThat(inquiry(session)).containsEntry("status", "SCHEDULING");
    }

    @Test
    @DisplayName("같은 입력으로 두 번 실패하면 사장님 확인 + 알림 하나, 그 뒤로는 부르지 않음")
    void giveUpAfterTwoFailures() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        Map<String, Object> before = inquiry(session);
        ai.then(failure(Outcome.TIMEOUT, true, "AI_MODEL_TIMEOUT"))
                .then(request -> AiCallResult.failure(Outcome.INVALID_OUTPUT, true,
                        "{\"success\":false,\"code\":\"AI_OUTPUT_INVALID\",\"message\":\"x\",\"result\":null}",
                        "AI_OUTPUT_INVALID", 15));

        analysisService.analyze(session.inquiryId());
        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests()).hasSize(2);
        assertThat(decisionStatuses(session)).containsExactly("TIMEOUT", "INVALID_OUTPUT");
        assertThat(jdbc.queryForObject("SELECT output_raw::text FROM ai_decision WHERE inquiry_id = ? "
                + "AND status = 'INVALID_OUTPUT'", String.class, session.inquiryId())).contains("AI_OUTPUT_INVALID");
        assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK")
                .containsEntry("version", (Integer) before.get("version") + 1);
        assertThat(notifications(session)).isEqualTo(1);
        assertThat(aiMessages(session)).isZero();
    }

    @Test
    @DisplayName("AI 서버가 알려 준 실패 단계·버전을 기록에 남김, 성공이면 쓴 매뉴얼 버전 (AI-08)")
    void storesFailedStageAndVersions() throws Exception {
        Session failed = startInquiry();
        send(failed, "물이 새요");
        ai.then(request -> AiCallResult.failure(Outcome.TIMEOUT, true, null, "AI_MODEL_TIMEOUT", 30,
                        new AiCallResult.Failure("EXTRACT", "intake-ai05-v5", "rules-ai05-v5", "manual@9f1c", null)))
                // 모르는 단계 이름은 버리고, 알려 주지 않은 버전은 비워 둠 (기록 자체는 남김)
                .then(request -> AiCallResult.failure(Outcome.FAILED, false, null, "AI_MODEL_ERROR", 30,
                        new AiCallResult.Failure("PLAN", null, null, null, "claude-haiku-4-5")));

        analysisService.analyze(failed.inquiryId());
        analysisService.analyze(failed.inquiryId());

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, stage, failed_stage, prompt_version, "
                + "rule_version, manual_version, model_name FROM ai_decision WHERE inquiry_id = ? ORDER BY id",
                failed.inquiryId());
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("status", "TIMEOUT").containsEntry("stage", "DECIDE")
                .containsEntry("failed_stage", "EXTRACT").containsEntry("prompt_version", "intake-ai05-v5")
                .containsEntry("rule_version", "rules-ai05-v5").containsEntry("manual_version", "manual@9f1c")
                .containsEntry("model_name", null);
        assertThat(rows.get(1)).containsEntry("status", "FAILED").containsEntry("failed_stage", null)
                .containsEntry("prompt_version", null).containsEntry("rule_version", null)
                .containsEntry("manual_version", null).containsEntry("model_name", "claude-haiku-4-5");

        // 성공 - 매뉴얼을 썼으면 그 버전, 안 썼으면 null. 실패 단계는 늘 비어 있음
        Session withManual = startInquiry();
        send(withManual, "E297이 떠요");
        ai.then(reply(answer("COMPLETE", "DONE").manual("manual@9f1c")));
        analysisService.analyze(withManual.inquiryId());
        assertThat(jdbc.queryForMap("SELECT status, failed_stage, manual_version FROM ai_decision "
                + "WHERE inquiry_id = ?", withManual.inquiryId()))
                .containsEntry("status", "SUCCESS").containsEntry("failed_stage", null)
                .containsEntry("manual_version", "manual@9f1c");

        Session withoutManual = startInquiry();
        send(withoutManual, "물이 새요");
        ai.then(reply(answer("COMPLETE", "DONE")));
        analysisService.analyze(withoutManual.inquiryId());
        assertThat(jdbc.queryForMap("SELECT status, manual_version FROM ai_decision WHERE inquiry_id = ?",
                withoutManual.inquiryId())).containsEntry("status", "SUCCESS").containsEntry("manual_version", null);
    }

    @Test
    @DisplayName("다시 불러도 같은 실패(권한·크레딧·할당량 등)는 한 번만 부르고 사장님 확인")
    void noRetryForPermanentFailure() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        ai.then(failure(Outcome.FAILED, false, "AI_MODEL_ERROR"));

        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests()).hasSize(1);
        assertThat(decisionStatuses(session)).containsExactly("FAILED");
        assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK");
        assertThat(notifications(session)).isEqualTo(1);
    }

    @Test
    @DisplayName("사진 분석 실패는 이전 예약 안내를 닫고 사진·원문을 보존한 채 상담을 계속한다")
    void failedChatPhotoDoesNotBlockNextTurn() throws Exception {
        Session session = startInquiry();
        long messageId = send(session, "온수가 나오지 않아요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE").fact("symptom", "온수가 나오지 않아요", messageId)));
        analysisService.analyze(session.inquiryId());
        getAs(session.token(), session.path("")).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.nextAction").value("CHECK_SCHEDULE"));

        long photoId = uploadedPhoto(session);
        sendWithPhoto(session, "추가 사진을 보냅니다", photoId);
        ai.then(failure(Outcome.FAILED, false, "AI_MODEL_ERROR"));
        analysisService.analyze(session.inquiryId());

        analysisService.analyze(session.inquiryId());
        assertThat(decisionStatuses(session)).containsExactly("SUCCESS", "FAILED", "SUCCESS");
        assertThat(notifications(session)).isZero();
        String owner = accounts.ownerToken(ownerId);
        String path = "/api/v1/owner/inquiries/" + session.inquiryId();
        getAs(owner, path).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("COLLECTING"))
                .andExpect(jsonPath("$.result.photos[0].photoId").value(photoId));
        getAs(session.token(), session.path("")).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("COLLECTING"))
                .andExpect(jsonPath("$.result.nextAction").value("ASK_MORE_INFO"));
        String conversation = getAs(owner, path + "/messages").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(conversation).contains("온수가 나오지 않아요", "추가 사진을 보냅니다", "사진을 분석하지 못했어요");

        send(session, "온수 수리 부탁해요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE")));
        analysisService.analyze(session.inquiryId());
        assertThat(ai.requests().getLast().processedPhotoIds()).containsExactly(photoId);
        assertThat(ai.requests().getLast().askCounts()).isEmpty();
        assertThat(inquiry(session)).containsEntry("status", "SCHEDULING");

        send(session, "다시 확인할게요");
        ai.then(failure(Outcome.FAILED, false, "AI_MODEL_ERROR"));
        analysisService.analyze(session.inquiryId());
        getAs(owner, path).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("OWNER_CHECK"))
                .andExpect(jsonPath("$.result.aiSummary.nextAction").value(nullValue()))
                .andExpect(jsonPath("$.result.aiSummary.nextActionReason")
                        .value("이번 AI 분석을 완료하지 못했어요. 고객이 보낸 대화와 사진을 확인해 주세요."));
    }

    @Test
    @DisplayName("직접 상담으로 이관하면 기존 예약 안내만 숨기고 상담 원문과 판단 기록은 보존")
    void directHandoffHidesPriorBookingAction() throws Exception {
        Session session = startInquiry();
        long messageId = send(session, "온수가 나오지 않아요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE").fact("symptom", "온수가 나오지 않아요", messageId)));
        analysisService.analyze(session.inquiryId());
        getAs(session.token(), session.path("")).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.nextAction").value("CHECK_SCHEDULE"));
        postAs(session.token(), session.path("/handoff-requests"), "").andExpect(status().isCreated());
        getAs(session.token(), session.path("")).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.status").value("OWNER_CHECK"))
                .andExpect(jsonPath("$.result.nextAction").value(nullValue()));
        String owner = accounts.ownerToken(ownerId);
        String path = "/api/v1/owner/inquiries/" + session.inquiryId();
        getAs(owner, path).andExpect(status().isOk())
                .andExpect(jsonPath("$.result.aiSummary.nextAction").value(nullValue()))
                .andExpect(jsonPath("$.result.aiSummary.nextActionReason").value(nullValue()));
        assertThat(getAs(owner, path + "/messages").andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).contains("온수가 나오지 않아요");
        assertThat(decisionStatuses(session)).containsExactly("SUCCESS");
        assertThat(notifications(session)).isEqualTo(1);
    }

    @Test
    @DisplayName("작업이 중간에 끊겨도 같은 입력은 기록된 실패까지 세어 최대 2회 - 같은 요청 ID로 이어서")
    void attemptsSurviveInterruptedJob() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        ai.then(failure(Outcome.TIMEOUT, true, "AI_MODEL_TIMEOUT"))
                .then(request -> {
                    throw new IllegalStateException("작업 중단 흉내");
                });
        assertThatThrownBy(() -> analysisService.analyze(session.inquiryId()))
                .isInstanceOf(IllegalStateException.class);

        ai.then(failure(Outcome.TIMEOUT, true, "AI_MODEL_TIMEOUT"));
        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests()).hasSize(3)
                .extracting(AnalyzeRequest::requestId).containsOnly(ai.requests().getFirst().requestId());
        assertThat(decisionStatuses(session)).containsExactly("TIMEOUT", "TIMEOUT");
        assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK");
    }

    @Test
    @DisplayName("전체 시간 예산을 넘기면 더 부르지 않고 사장님 확인")
    void stopWhenBudgetRunsOut() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        ai.then(request -> {
            sleep(Duration.ofMillis(1_500));
            return failure(Outcome.TIMEOUT, true, "READ_TIMEOUT").apply(request);
        });

        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests()).hasSize(1);
        assertThat(decisionStatuses(session)).containsExactly("TIMEOUT");
        assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK");
    }

    @Test
    @DisplayName("규칙 위반 결과(사장님 출처 사실)는 적용하지 않고 출력 오류로 기록한 뒤 다시")
    void ruleViolationIsInvalidOutput() throws Exception {
        Session session = startInquiry();
        long messageId = send(session, "물이 새요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE")
                        .fact(new Fact("symptom", "사장님 값", "OWNER", "CONFIRMED", null, new Evidence(messageId, null)))))
                .then(reply(answer("CHECK_SCHEDULE", "DONE").fact("symptom", "누수", messageId)));

        analysisService.analyze(session.inquiryId());

        assertThat(decisionStatuses(session)).containsExactly("INVALID_OUTPUT", "SUCCESS");
        assertThat(jdbc.queryForMap("SELECT action, error_message, output_raw IS NOT NULL AS has_raw FROM ai_decision "
                + "WHERE inquiry_id = ? AND status = 'INVALID_OUTPUT'", session.inquiryId()))
                .containsEntry("action", null)
                .containsEntry("error_message", "RULE_VIOLATION facts[0].source·evidence")
                .containsEntry("has_raw", true);
        assertThat(jdbc.queryForList("SELECT field_value FROM inquiry_field WHERE inquiry_id = ?", String.class,
                session.inquiryId())).containsExactly("누수");
    }

    @Test
    @DisplayName("사장님이 정한 항목은 AI가 덮어쓰지 않음, 업체가 제공하지 않는 작업은 채우지 않음")
    void ownerValuesStay() throws Exception {
        Session session = startInquiry();
        jdbc.update("INSERT INTO inquiry_field (inquiry_id, field_key, field_value, source, status) "
                + "VALUES (?, 'model', 'NCB-500', 'OWNER', 'CONFIRMED')", session.inquiryId());
        jdbc.update("UPDATE inquiry SET model = 'NCB-500' WHERE id = ?", session.inquiryId());
        long messageId = send(session, "모델은 NCB-700 같아요, 물도 새요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE").fact("model", "NCB-700", messageId)
                .fact("symptom", "누수", messageId).category("LEAK")));

        analysisService.analyze(session.inquiryId());

        assertThat(ai.requests().getFirst().fields()).singleElement().satisfies(field -> {
            assertThat(field.fieldKey()).isEqualTo("model");
            assertThat(field.source()).isEqualTo(InquiryFieldSource.OWNER);
            assertThat(field.value()).isEqualTo("NCB-500");
        });
        assertThat(jdbc.queryForList("SELECT field_key || '=' || field_value || '/' || source FROM inquiry_field "
                + "WHERE inquiry_id = ? AND is_current ORDER BY field_key", String.class, session.inquiryId()))
                .containsExactly("model=NCB-500/OWNER", "symptom=누수/CUSTOMER");
        assertThat(inquiry(session)).containsEntry("model", "NCB-500")
                .containsEntry("work_type_id", null);
    }

    @Test
    @DisplayName("사장님 값을 고객이 다르게 고친 충돌은 AI가 풀지 못함 - 사장님이 정할 때까지 그대로")
    void customerConflictStays() throws Exception {
        Session session = startInquiry();
        jdbc.update("INSERT INTO inquiry_field (inquiry_id, field_key, field_value, source, status, unconfirmed_reason) "
                + "VALUES (?, 'manufacturer', '귀뚜라미', 'CUSTOMER', 'UNCONFIRMED', 'CONFLICT')", session.inquiryId());
        long messageId = send(session, "경동나비엔이에요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").fact("manufacturer", "경동나비엔", messageId)));

        analysisService.analyze(session.inquiryId());

        assertThat(jdbc.queryForList("SELECT field_value || '/' || status || '/' || unconfirmed_reason "
                + "FROM inquiry_field WHERE inquiry_id = ? AND field_key = 'manufacturer' AND is_current", String.class,
                session.inquiryId())).containsExactly("귀뚜라미/UNCONFIRMED/CONFLICT");
    }

    @Test
    @DisplayName("AI가 찾은 충돌 - 그 항목은 미확인(CONFLICT), 이전 값은 이력. 고객이 다시 답하면 확인됨")
    void aiConflictIsUnconfirmed() throws Exception {
        Session session = startInquiry();
        long first = send(session, "난방이 안 돼요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").fact("symptom", "난방이 안 돼요", first)));
        analysisService.analyze(session.inquiryId());
        long second = send(session, "아니 온수가 안 나와요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("symptom")
                .conflict("symptom", candidate("난방이 안 돼요", "CUSTOMER", first),
                        candidate("온수가 안 나와요", "CUSTOMER", second))));

        analysisService.analyze(session.inquiryId());

        long decisionId = jdbc.queryForObject("SELECT max(id) FROM ai_decision WHERE inquiry_id = ?", Long.class,
                session.inquiryId());
        assertThat(jdbc.queryForMap("SELECT field_value, source, status, unconfirmed_reason, message_id, "
                + "ai_decision_id FROM inquiry_field WHERE inquiry_id = ? AND field_key = 'symptom' AND is_current",
                session.inquiryId()))
                .containsEntry("field_value", "온수가 안 나와요")
                .containsEntry("source", "CUSTOMER")
                .containsEntry("status", "UNCONFIRMED")
                .containsEntry("unconfirmed_reason", "CONFLICT")
                .containsEntry("message_id", second)
                .containsEntry("ai_decision_id", decisionId);
        assertThat(jdbc.queryForList("SELECT field_value || '/' || status FROM inquiry_field WHERE inquiry_id = ? "
                + "AND field_key = 'symptom' AND NOT is_current", String.class, session.inquiryId()))
                .containsExactly("난방이 안 돼요/CONFIRMED");
        // 고객에게 다시 묻는 중 - 사장님 확인·알림은 AI가 질문 한도에 닿을 때
        assertThat(inquiry(session)).containsEntry("status", "COLLECTING");
        assertThat(notifications(session)).isZero();

        long third = send(session, "온수가 안 나와요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE").fact("symptom", "온수가 안 나와요", third)));
        analysisService.analyze(session.inquiryId());

        AnalyzeRequest asked = ai.requests().get(2);
        assertThat(asked.fields()).singleElement().satisfies(field -> {
            assertThat(field.fieldKey()).isEqualTo("symptom");
            assertThat(field.unconfirmedReason()).isEqualTo("CONFLICT");
        });
        assertThat(jdbc.queryForList("SELECT field_value || '/' || status FROM inquiry_field WHERE inquiry_id = ? "
                + "AND field_key = 'symptom' AND is_current", String.class, session.inquiryId()))
                .containsExactly("온수가 안 나와요/CONFIRMED");
    }

    @Test
    @DisplayName("사장님 값과 부딪힌 충돌 - 사장님 값은 그대로 (명세 6.4), 고객이 다르게 말한 내용은 판단 기록에")
    void conflictWithOwnerValue() throws Exception {
        Session session = startInquiry();
        jdbc.update("INSERT INTO inquiry_field (inquiry_id, field_key, field_value, source, status) "
                + "VALUES (?, 'symptom', '누수', 'OWNER', 'CONFIRMED')", session.inquiryId());
        long messageId = send(session, "물은 안 새고 온수가 안 나와요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("symptom")
                .conflict("symptom", new AnalyzeResult.Candidate("누수", "OWNER", null),
                        candidate("온수가 안 나와요", "CUSTOMER", messageId))));

        analysisService.analyze(session.inquiryId());

        assertThat(decisionStatuses(session)).containsExactly("SUCCESS");
        assertThat(jdbc.queryForList("SELECT field_value || '/' || source || '/' || status FROM inquiry_field "
                + "WHERE inquiry_id = ? AND field_key = 'symptom'", String.class, session.inquiryId()))
                .containsExactly("누수/OWNER/CONFIRMED");
        assertThat(jdbc.queryForObject("SELECT output_raw::text LIKE '%온수가 안 나와요%' FROM ai_decision "
                + "WHERE inquiry_id = ?", Boolean.class, session.inquiryId())).isTrue();
        assertThat(inquiry(session)).containsEntry("status", "COLLECTING");
        assertThat(notifications(session)).isZero();
        assertThat(aiMessages(session)).isEqualTo(1);
    }

    @Test
    @DisplayName("충돌 규칙 위반 - 다른 문의의 근거·후보 하나·필수 충돌 중 방문 시간 고르기는 출력 오류")
    void conflictViolations() throws Exception {
        Session session = startInquiry();
        long messageId = send(session, "온수가 안 나와요");
        ai.then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD")
                        .conflict("symptom", candidate("난방", "CUSTOMER", messageId),
                                candidate("온수", "CUSTOMER", messageId + 100_000))))
                .then(reply(answer("ASK_MORE_INFO", "MISSING_FIELD")
                        .conflict("symptom", candidate("온수", "CUSTOMER", messageId))));

        analysisService.analyze(session.inquiryId());

        assertThat(decisionStatuses(session)).containsExactly("INVALID_OUTPUT", "INVALID_OUTPUT");
        assertThat(jdbc.queryForList("SELECT error_message FROM ai_decision WHERE inquiry_id = ? ORDER BY id",
                String.class, session.inquiryId()))
                .containsExactly("RULE_VIOLATION conflicts[0].candidates", "RULE_VIOLATION conflicts[0].candidates");

        Session scheduling = startInquiry();
        long other = send(scheduling, "온수가 안 나와요");
        Function<AnalyzeRequest, AiCallResult> toSchedule = reply(answer("CHECK_SCHEDULE", "DONE")
                .conflict("symptom", candidate("난방", "CUSTOMER", other), candidate("온수", "CUSTOMER", other)));
        ai.then(toSchedule).then(toSchedule);
        analysisService.analyze(scheduling.inquiryId());
        assertThat(jdbc.queryForList("SELECT error_message FROM ai_decision WHERE inquiry_id = ? ORDER BY id",
                String.class, scheduling.inquiryId()))
                .containsExactly("RULE_VIOLATION nextAction", "RULE_VIOLATION nextAction");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM inquiry_field WHERE inquiry_id = ?", Integer.class,
                scheduling.inquiryId())).isZero();
    }

    @Test
    @DisplayName("안전 신호 - 다음 행동과 상관없이 안전 표시·사장님 확인·알림")
    void safetyFlag() throws Exception {
        Session session = startInquiry();
        send(session, "가스 냄새가 나요");
        ai.then(reply(answer("CHECK_SCHEDULE", "DONE").safety()));

        analysisService.analyze(session.inquiryId());

        assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK")
                .containsEntry("safety_flag", true);
        assertThat(notifications(session)).isEqualTo(1);
        assertThat(aiMessages(session)).isEqualTo(1);

        long alertId = jdbc.queryForObject(
                "SELECT id FROM notification WHERE ref_id = ? AND channel = 'IN_APP'", Long.class, session.inquiryId());
        // 앞선 일반 알림은 동일 문의가 안전 상태가 되더라도 안전 알림으로 바꾸지 않는다.
        jdbc.update("""
                INSERT INTO notification(owner_id, recipient, event_type, ref_type, ref_id, channel, dedupe_key)
                VALUES (?, 'OWNER', 'NEEDS_CHECK', 'INQUIRY', ?, 'IN_APP', ?)
                """, ownerId, session.inquiryId(), "NEEDS_CHECK:INQUIRY:" + session.inquiryId() + ":0");
        String ownerToken = accounts.ownerToken(ownerId);
        getAs(ownerToken, "/api/v1/owner/notifications")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.content[0].refId").value(session.inquiryId()))
                .andExpect(jsonPath("$.result.content[0].safety").value(false))
                .andExpect(jsonPath("$.result.content[1].notificationId").value(alertId))
                .andExpect(jsonPath("$.result.content[1].safety").value(true));
        postAs(ownerToken, "/api/v1/owner/notifications/" + alertId + "/read", "{}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.safety").value(true));
        assertThat(inquiry(session)).containsEntry("status", "OWNER_CHECK");
    }

    @ParameterizedTest(name = "{0} → {2}")
    @DisplayName("다음 행동별 진행 단계 - 서버 규칙(RULE) 판단엔 모델명을 저장하지 않음")
    @CsvSource({
            "ASK_MORE_INFO, MISSING_FIELD, COLLECTING, 0",
            "REQUEST_IMAGE, MISSING_FIELD, COLLECTING, 0",
            "ANSWER_SIDE_QUESTION, , COLLECTING, 0",
            "CHECK_SCHEDULE, DONE, SCHEDULING, 0",
            "COMPLETE, DONE, OWNER_CHECK, 1",
            "ESCALATE_TO_OWNER, LOW_CONFIDENCE, OWNER_CHECK, 1",
            "UNSERVICEABLE, OUT_OF_AREA, UNSERVICEABLE, 0"
    })
    void statusByAction(String action, String ruleReason, String expectedStatus, int expectedNotifications)
            throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        ai.then(reply(answer(action, ruleReason).byRule()));

        analysisService.analyze(session.inquiryId());

        assertThat(inquiry(session)).containsEntry("status", expectedStatus);
        assertThat(notifications(session)).isEqualTo(expectedNotifications);
        assertThat(jdbc.queryForMap("SELECT decided_by, model_name, action FROM ai_decision WHERE inquiry_id = ?",
                session.inquiryId()))
                .containsEntry("decided_by", "RULE")
                .containsEntry("model_name", null)
                .containsEntry("action", action);
    }

    @Test
    @DisplayName("같은 요청 ID의 결과는 한 번만 적용")
    void applyOncePerRequest() throws Exception {
        Session session = startInquiry();
        send(session, "물이 새요");
        AiAnalysisStore.Snapshot snapshot = store.prepare(session.inquiryId()).orElseThrow();
        AiCallResult call = ok(answer("ASK_MORE_INFO", "MISSING_FIELD").targets("model").build(snapshot.request()));

        assertThat(store.apply(snapshot, call)).isEqualTo(AiAnalysisStore.State.DONE);
        assertThat(store.apply(snapshot, call)).isEqualTo(AiAnalysisStore.State.DONE);

        assertThat(decisionStatuses(session)).containsExactly("SUCCESS");
        assertThat(aiMessages(session)).isEqualTo(1);
        assertThat(store.prepare(session.inquiryId())).isEmpty();
    }

    // 정해 둔 AI 답 - 기본은 판단 주체 EXTERNAL_API, 작업 미확인, 안전 신호 없음
    private static final class Answer {

        private final String action;
        private final String ruleReason;
        private final List<Fact> facts = new ArrayList<>();
        private final List<AnalyzeResult.Conflict> conflicts = new ArrayList<>();
        private List<String> targets = List.of();
        private List<Long> analyzed = List.of();
        private String category;
        private boolean safety;
        private String decidedBy = "EXTERNAL_API";
        private String manualVersion;

        private Answer(String action, String ruleReason) {
            this.action = action;
            this.ruleReason = ruleReason;
        }

        Answer targets(String... fieldKeys) {
            this.targets = List.of(fieldKeys);
            return this;
        }

        Answer fact(String fieldKey, String value, long messageId) {
            return fact(new Fact(fieldKey, value, "CUSTOMER", "CONFIRMED", null, new Evidence(messageId, null)));
        }

        Answer fact(Fact fact) {
            facts.add(fact);
            return this;
        }

        Answer analyzed(Long... photoIds) {
            analyzed = List.of(photoIds);
            return this;
        }

        // 실제 AI 서버처럼 facts 없이 충돌만 - 후보는 기존 값 → 새 값 순서
        Answer conflict(String fieldKey, AnalyzeResult.Candidate... candidates) {
            conflicts.add(new AnalyzeResult.Conflict(fieldKey, List.of(candidates)));
            return this;
        }

        Answer category(String workCategory) {
            this.category = workCategory;
            return this;
        }

        Answer safety() {
            this.safety = true;
            return this;
        }

        Answer byRule() {
            this.decidedBy = "RULE";
            return this;
        }

        // 매뉴얼을 쓴 답 (AI-08) - 안 부르면 null
        Answer manual(String manualVersion) {
            this.manualVersion = manualVersion;
            return this;
        }

        AnalyzeResult build(AnalyzeRequest request) {
            return new AnalyzeResult(request.requestId(), request.inquiryId(), request.inputVersion(), "rules@abc123",
                    "v5.2", decidedBy, "claude-haiku-4-5", new AnalyzeResult.Usage(1200, 900, 120), facts,
                    conflicts, List.of(),
                    new AnalyzeResult.WorkCategoryDecision(category, category == null ? "UNCONFIRMED" : "CONFIRMED"),
                    new AnalyzeResult.Safety(safety, safety ? List.of("GAS_SMELL") : List.of()), "ANSWER",
                    new AnalyzeResult.NextAction(action, ruleReason, targets, "test"),
                    new AnalyzeResult.Reply("확인했어요."), new BigDecimal("0.876"), analyzed, manualVersion);
        }
    }

    private static Answer answer(String action, String ruleReason) {
        return new Answer(action, ruleReason);
    }

    private static AnalyzeResult.Candidate candidate(String value, String source, long messageId) {
        return new AnalyzeResult.Candidate(value, source, new Evidence(messageId, null));
    }

    private Function<AnalyzeRequest, AiCallResult> reply(Answer answer) {
        return request -> ok(answer.build(request));
    }

    private AiCallResult ok(AnalyzeResult result) {
        return AiCallResult.success(result, jsonMapper.writeValueAsString(
                Map.of("success", true, "code", "OK", "message", "요청 성공", "result", result)), 30);
    }

    private static Function<AnalyzeRequest, AiCallResult> failure(Outcome outcome, boolean retryable, String code) {
        return request -> AiCallResult.failure(outcome, retryable, null, code, 30);
    }

    private Session startInquiry() throws Exception {
        String body = mockMvc.perform(post("/api/v1/public/intake/" + accounts.linkToken(ownerId) + "/inquiries")
                        .contentType(MediaType.APPLICATION_JSON).content(ALL_CONSENTS))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return new Session(((Number) JsonPath.read(body, "$.result.inquiryId")).longValue(),
                JsonPath.read(body, "$.result.inquiryToken"));
    }

    // 고객 메시지 보내기 - AI 답을 정하는 함수 안에서도 쓰므로 검사 예외를 감쌈
    private long send(Session session, String content) {
        try {
            String body = postAs(session.token(), session.path("/messages"),
                    "{\"clientMsgId\":\"" + UUID.randomUUID() + "\",\"content\":\"" + content + "\"}")
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            return ((Number) JsonPath.read(body, "$.result.messageId")).longValue();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // 업로드를 마친(DONE) 사진 하나 - 가짜 저장소에 파일이 올라간 것으로 만듦
    private long uploadedPhoto(Session session) throws Exception {
        String body = postAs(session.token(), session.path("/photos"),
                "{\"contentType\":\"image/jpeg\",\"sizeBytes\":1000}")
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long photoId = ((Number) JsonPath.read(body, "$.result.photoId")).longValue();
        String key = jdbc.queryForObject("SELECT s3_key_original FROM photo WHERE id = ?", String.class, photoId);
        photoStorage.putForTest(key, 1000, "image/jpeg");
        postAs(session.token(), session.path("/photos/" + photoId + "/complete"), "")
                .andExpect(jsonPath("$.result.uploadStatus").value("DONE"));
        return photoId;
    }

    private long sendWithPhoto(Session session, String content, long photoId) throws Exception {
        Map<String, Object> request = new HashMap<>(Map.of(
                "clientMsgId", UUID.randomUUID().toString(), "photoIds", List.of(photoId)));
        if (!content.isEmpty()) {
            request.put("content", content);
        }
        String body = postAs(session.token(), session.path("/messages"), jsonMapper.writeValueAsString(request))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return ((Number) JsonPath.read(body, "$.result.messageId")).longValue();
    }


    private Map<String, Object> inquiry(Session session) {
        return jdbc.queryForMap("SELECT status, version, ai_input_seq, safety_flag, symptom, model, work_type_id "
                + "FROM inquiry WHERE id = ?", session.inquiryId());
    }

    private Long workTypeId(String workCategory) {
        return jdbc.queryForObject("SELECT id FROM owner_work_type WHERE owner_id = ? AND work_category = ?",
                Long.class, ownerId, workCategory);
    }

    private List<String> decisionStatuses(Session session) {
        return jdbc.queryForList("SELECT status FROM ai_decision WHERE inquiry_id = ? ORDER BY id", String.class,
                session.inquiryId());
    }

    // 지금 값인 접수 항목 - "항목/상태/미확인 이유" (항목 이름 순)
    private List<String> fieldStates(Session session) {
        return jdbc.queryForList("SELECT field_key || '/' || status || '/' || coalesce(unconfirmed_reason, 'null') "
                + "FROM inquiry_field WHERE inquiry_id = ? AND is_current ORDER BY field_key", String.class,
                session.inquiryId());
    }

    // AI 판단으로 저장한 답변 수 - 상담 시작 때 저장하는 첫인사(판단 기록 없음)는 뺌
    private int aiMessages(Session session) {
        return jdbc.queryForObject("SELECT count(*) FROM message WHERE inquiry_id = ? AND sender = 'AI' "
                + "AND ai_decision_id IS NOT NULL",
                Integer.class, session.inquiryId());
    }

    private int notifications(Session session) {
        return jdbc.queryForObject("SELECT count(*) FROM notification WHERE ref_type = 'INQUIRY' AND ref_id = ? "
                + "AND event_type = 'NEEDS_CHECK' AND channel = 'IN_APP'", Integer.class, session.inquiryId());
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ResultActions getAs(String token, String path) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private ResultActions postAs(String token, String path, String json) throws Exception {
        return mockMvc.perform(post(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions putAs(String token, String path, String json) throws Exception {
        return mockMvc.perform(put(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    private ResultActions patchAs(String token, String path, String json) throws Exception {
        return mockMvc.perform(patch(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }
}
