package com.ilro.backend.infra.ai;

import com.ilro.backend.infra.ai.AiRulesClient.RulesCurrent;
import com.ilro.backend.infra.ai.AiRulesClient.RulesHistory;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// AI 규칙 조회 내부 API 호출 - 실제 HTTP로 헤더·경로·시각 변환·실패 처리 확인 (명세 4.9·5.7, BE-24)
class HttpAiRulesClientTest {

    private static final String KEY = "test-internal-key";
    private static final String SHA = "a".repeat(40);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("현재 규칙 - 내부 키를 보내고, 배포 시각은 한국 시간(+09:00)으로, 모르는 칸은 무시")
    void current() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> key = new AtomicReference<>();
        start(exchange -> {
            path.set(exchange.getRequestURI().getPath());
            key.set(exchange.getRequestHeaders().getFirst("X-Internal-Key"));
            respond(exchange, 200, """
                    {"success":true,"code":"OK","message":"요청 성공","result":{
                      "version":"rules-ai05-v5","commitSha":"%s","deployedAt":"2026-12-01T01:00:00Z",
                      "files":[{"path":"rules/inquiry_types.yaml","content":"version: rules-ai05-v5"}],
                      "extra":"무시"}}
                    """.formatted(SHA));
        });

        RulesCurrent current = client(Duration.ofSeconds(2)).current();

        assertThat(path.get()).isEqualTo(HttpAiRulesClient.CURRENT_PATH);
        assertThat(key.get()).isEqualTo(KEY);
        assertThat(current.version()).isEqualTo("rules-ai05-v5");
        assertThat(current.commitSha()).isEqualTo(SHA);
        assertThat(current.deployedAt()).isEqualTo(OffsetDateTime.of(2026, 12, 1, 10, 0, 0, 0, ZoneOffset.ofHours(9)));
        assertThat(current.files()).singleElement()
                .satisfies(file -> assertThat(file.path()).isEqualTo("rules/inquiry_types.yaml"));
    }

    @Test
    @DisplayName("이력 - 쪽 번호·크기를 그대로 넘기고 deployed·isCurrent를 그대로 받음")
    void history() throws Exception {
        AtomicReference<String> query = new AtomicReference<>();
        start(exchange -> {
            query.set(exchange.getRequestURI().getQuery());
            respond(exchange, 200, """
                    {"success":true,"code":"OK","message":"요청 성공","result":{
                      "content":[
                        {"commitSha":"%s","message":"안전 안내 문구 보완","author":"원민재",
                         "committedAt":"2026-12-01T10:00:00+09:00","deployed":true,"isCurrent":true},
                        {"commitSha":"%s","message":"아직 배포 전","author":"원민재",
                         "committedAt":"2026-12-02T10:00:00+09:00","deployed":false,"isCurrent":false}],
                      "page":1,"size":2,"totalElements":4,"totalPages":2,"isLast":true}}
                    """.formatted(SHA, "b".repeat(40)));
        });

        RulesHistory history = client(Duration.ofSeconds(2)).history(1, 2);

        assertThat(query.get()).isEqualTo("page=1&size=2");
        assertThat(history.content()).hasSize(2);
        assertThat(history.content().getFirst().isCurrent()).isTrue();
        assertThat(history.content().get(1).deployed()).isFalse();
        assertThat(history.totalElements()).isEqualTo(4L);
        assertThat(history.isLast()).isTrue();
    }

    @Test
    @DisplayName("AI가 503 RULES_UNAVAILABLE이면 그 코드를 사유로 실패 (빈 결과로 바꾸지 않음)")
    void aiUnavailable() throws Exception {
        start(exchange -> respond(exchange, 503, """
                {"success":false,"code":"RULES_UNAVAILABLE","message":"규칙을 불러오지 못했습니다","result":null}
                """));

        assertThatThrownBy(() -> client(Duration.ofSeconds(2)).current())
                .isInstanceOf(AiRulesUnavailableException.class)
                .satisfies(e -> assertThat(((AiRulesUnavailableException) e).reason()).isEqualTo("RULES_UNAVAILABLE"));
    }

    @Test
    @DisplayName("200이어도 칸이 빠졌거나 커밋 번호가 아니면 실패 - 현재 규칙·이력 모두")
    void invalidResult() throws Exception {
        start(exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/current")) {
                respond(exchange, 200, """
                        {"success":true,"code":"OK","message":"요청 성공","result":{
                          "version":"rules-v1","commitSha":"not-a-commit","deployedAt":"2026-12-01T10:00:00+09:00",
                          "files":[{"path":"rules/inquiry_types.yaml","content":"x"}]}}
                        """);
            } else {
                // 요청은 0쪽인데 1쪽이 옴 + isLast 빠짐
                respond(exchange, 200, """
                        {"success":true,"code":"OK","message":"요청 성공","result":{
                          "content":[],"page":1,"size":20,"totalElements":0,"totalPages":0}}
                        """);
            }
        });
        HttpAiRulesClient client = client(Duration.ofSeconds(2));

        assertThatThrownBy(client::current).isInstanceOf(AiRulesUnavailableException.class)
                .satisfies(e -> assertThat(((AiRulesUnavailableException) e).reason()).isEqualTo("INVALID_RESULT"));
        assertThatThrownBy(() -> client.history(0, 20)).isInstanceOf(AiRulesUnavailableException.class)
                .satisfies(e -> assertThat(((AiRulesUnavailableException) e).reason()).isEqualTo("INVALID_RESULT"));
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("이력 - 쪽 계산이 안 맞거나 커밋 메시지·작성자가 빠지면 실패 (CodeRabbit #81)")
    @CsvSource(delimiter = '|', value = {
            // 21건·20개씩이면 2쪽인데 0쪽을 마지막이라고 함 → 화면이 1쪽을 안 불러 이력이 빠짐
            "isLast가 틀림 | 21 | 2 | true | \"message\":\"m\",\"author\":\"a\"",
            "totalPages가 틀림 | 21 | 1 | true | \"message\":\"m\",\"author\":\"a\"",
            "message 없음 | 1 | 1 | true | \"author\":\"a\"",
            "author 없음 | 1 | 1 | true | \"message\":\"m\""
    })
    void invalidHistory(String name, int totalElements, int totalPages, boolean isLast, String entryFields)
            throws Exception {
        start(exchange -> respond(exchange, 200, """
                {"success":true,"code":"OK","message":"요청 성공","result":{
                  "content":[{"commitSha":"%s",%s,"committedAt":"2026-12-01T10:00:00+09:00",
                              "deployed":true,"isCurrent":true}],
                  "page":0,"size":20,"totalElements":%d,"totalPages":%d,"isLast":%b}}
                """.formatted(SHA, entryFields, totalElements, totalPages, isLast)));

        assertThatThrownBy(() -> client(Duration.ofSeconds(2)).history(0, 20))
                .isInstanceOf(AiRulesUnavailableException.class)
                .satisfies(e -> assertThat(((AiRulesUnavailableException) e).reason()).isEqualTo("INVALID_RESULT"));
    }

    @Test
    @DisplayName("이력이 0건이면 0쪽이 마지막 - 빈 목록 그대로 성공 (실패가 아니라 정말 이력이 없음)")
    void emptyHistory() throws Exception {
        start(exchange -> respond(exchange, 200, """
                {"success":true,"code":"OK","message":"요청 성공","result":{
                  "content":[],"page":0,"size":20,"totalElements":0,"totalPages":0,"isLast":true}}
                """));

        RulesHistory history = client(Duration.ofSeconds(2)).history(0, 20);

        assertThat(history.content()).isEmpty();
        assertThat(history.isLast()).isTrue();
    }

    @Test
    @DisplayName("정해진 시간 안에 답이 없으면 READ_TIMEOUT으로 끊음")
    void timeout() throws Exception {
        start(exchange -> {
            try {
                Thread.sleep(2_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{}");
        });

        long started = System.nanoTime();
        assertThatThrownBy(() -> client(Duration.ofMillis(300)).current())
                .isInstanceOf(AiRulesUnavailableException.class)
                .satisfies(e -> assertThat(((AiRulesUnavailableException) e).reason()).isEqualTo("READ_TIMEOUT"));
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1_500));
    }

    @Test
    @DisplayName("AI 서버에 연결이 안 되면 CONNECTION_FAILED")
    void connectionFailed() throws Exception {
        // 아무도 듣지 않는 포트 - ServerSocket은 close()가 바로 끝나서 포트가 확실히 닫힘 (HttpAiAnalyzeClientTest와 같은 방식)
        // (HttpServer.stop은 닫기가 늦어 연결이 받아진 채 답이 없어 시간 초과가 났음)
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        HttpAiRulesClient client = new HttpAiRulesClient(JSON, "http://127.0.0.1:" + closedPort, KEY,
                Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(2));

        assertThatThrownBy(client::current).isInstanceOf(AiRulesUnavailableException.class)
                .satisfies(e -> assertThat(((AiRulesUnavailableException) e).reason()).isEqualTo("CONNECTION_FAILED"));
    }

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private void start(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                handler.handle(exchange);
            }
        });
        server.start();
    }

    private HttpAiRulesClient client(Duration timeout) {
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        return new HttpAiRulesClient(JSON, baseUrl, KEY, Duration.ofSeconds(1), timeout, timeout);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
