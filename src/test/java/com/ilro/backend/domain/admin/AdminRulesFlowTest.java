package com.ilro.backend.domain.admin;

import com.ilro.backend.infra.ai.AiRulesClient;
import com.ilro.backend.infra.ai.AiRulesUnavailableException;
import com.ilro.backend.support.TestAccounts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 업무 규칙 조회·이력 (O-11·O-13, 명세 5.7, BE-24)
// AI 서버 대신 StubAiRulesClient가 답함 - 성공·실패를 테스트마다 바꿈
@SpringBootTest
@Import(AdminRulesFlowTest.StubConfig.class)
class AdminRulesFlowTest {

    private static final String CURRENT = "/api/v1/admin/rules/current";
    private static final String HISTORY = "/api/v1/admin/rules/history";
    private static final String SHA = "a".repeat(40);
    private static final OffsetDateTime AT = OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.ofHours(9));

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private StubAiRulesClient stub;

    private MockMvc mockMvc;
    private TestAccounts accounts;
    private String staff;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        accounts = new TestAccounts(jdbc);
        staff = accounts.adminToken(accounts.admin(accounts.newPhone()), "STAFF");
        stub.failing = false;
        stub.lastPage = null;
        stub.lastSize = null;
    }

    @AfterEach
    void tearDown() {
        accounts.cleanUp();
    }

    @Test
    @DisplayName("현재 규칙 - STAFF도 조회, AI 답을 그대로 전달")
    void current() throws Exception {
        getAs(staff, CURRENT)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.version").value("rules-v1"))
                .andExpect(jsonPath("$.result.commitSha").value(SHA))
                .andExpect(jsonPath("$.result.deployedAt").value("2026-12-01T10:00:00+09:00"))
                .andExpect(jsonPath("$.result.files[0].path").value("rules/inquiry_types.yaml"));
    }

    @Test
    @DisplayName("이력 - 기본 0쪽·20개, 보낸 쪽 번호·크기는 그대로 AI에 넘김")
    void history() throws Exception {
        getAs(staff, HISTORY)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.content[0].deployed").value(true))
                .andExpect(jsonPath("$.result.content[0].isCurrent").value(true))
                .andExpect(jsonPath("$.result.isLast").value(true));
        assertThat(stub.lastPage).isZero();
        assertThat(stub.lastSize).isEqualTo(20);

        getAs(staff, HISTORY + "?page=2&size=5").andExpect(status().isOk());
        assertThat(stub.lastPage).isEqualTo(2);
        assertThat(stub.lastSize).isEqualTo(5);
    }

    @Test
    @DisplayName("이력 쪽 번호·크기가 범위 밖이면 400 - AI까지 보내지 않음")
    void historyInvalidPaging() throws Exception {
        getAs(staff, HISTORY + "?page=-1&size=101")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        getAs(staff, HISTORY + "?size=0").andExpect(status().isBadRequest());
        assertThat(stub.lastPage).isNull();
    }

    @Test
    @DisplayName("AI에서 못 읽으면 503 RULES_UNAVAILABLE - 빈 목록·규칙 없음으로 답하지 않음")
    void unavailable() throws Exception {
        stub.failing = true;

        getAs(staff, CURRENT)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RULES_UNAVAILABLE"))
                .andExpect(jsonPath("$.result").doesNotExist());
        getAs(staff, HISTORY)
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("RULES_UNAVAILABLE"));
    }

    @Test
    @DisplayName("사장님 토큰은 403, 토큰 없으면 401")
    void adminsOnly() throws Exception {
        long ownerId = accounts.approvedOwner(accounts.newPhone());
        getAs(accounts.ownerToken(ownerId), CURRENT).andExpect(status().isForbidden());
        mockMvc.perform(get(HISTORY)).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("조회만 - 같은 경로에 POST·DELETE는 405")
    void readOnly() throws Exception {
        mockMvc.perform(post(CURRENT).header(HttpHeaders.AUTHORIZATION, "Bearer " + staff))
                .andExpect(status().isMethodNotAllowed());
        mockMvc.perform(delete(HISTORY).header(HttpHeaders.AUTHORIZATION, "Bearer " + staff))
                .andExpect(status().isMethodNotAllowed());
    }

    private ResultActions getAs(String token, String path) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    @TestConfiguration
    static class StubConfig {

        @Bean
        @Primary
        StubAiRulesClient stubAiRulesClient() {
            return new StubAiRulesClient();
        }
    }

    static class StubAiRulesClient implements AiRulesClient {

        volatile boolean failing;
        volatile Integer lastPage;
        volatile Integer lastSize;

        @Override
        public RulesCurrent current() {
            if (failing) {
                throw new AiRulesUnavailableException("RULES_UNAVAILABLE");
            }
            return new RulesCurrent("rules-v1", SHA, AT, List.of(new RuleFile("rules/inquiry_types.yaml", "x")));
        }

        @Override
        public RulesHistory history(int page, int size) {
            lastPage = page;
            lastSize = size;
            if (failing) {
                throw new AiRulesUnavailableException("READ_TIMEOUT");
            }
            return new RulesHistory(List.of(new HistoryEntry(SHA, "규칙 보완", "원민재", AT, true, true)),
                    page, size, 1L, 1, true);
        }
    }
}
