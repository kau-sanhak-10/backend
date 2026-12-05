package com.ilro.backend.infra.ai;

import com.ilro.backend.global.common.util.KstTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

// 실제 AI 서버에서 규칙 읽기 - 헤더 X-Internal-Key (명세 1.1), 응답 본문·내부 키는 로그에 남기지 않음
// 대기 시간: current 3초(AI가 자기 파일만 읽음), history 12초(AI가 GitHub를 최대 10초 조회 - 그보다 길게 기다려야
// AI가 돌려주는 503을 받을 수 있음)
@Component
@ConditionalOnProperty(name = "app.ai.mode", havingValue = "http")
public class HttpAiRulesClient implements AiRulesClient {

    static final String CURRENT_PATH = "/internal/v1/rules/current";
    static final String HISTORY_PATH = "/internal/v1/rules/history";
    private static final Pattern COMMIT_SHA = Pattern.compile("[0-9a-fA-F]{7,40}");

    private final HttpClient httpClient;
    private final JsonMapper jsonMapper;
    private final String baseUrl;
    private final String internalKey;
    private final Duration currentTimeout;
    private final Duration historyTimeout;

    public HttpAiRulesClient(JsonMapper jsonMapper,
                             @Value("${app.ai.base-url}") String baseUrl,
                             @Value("${app.ai.internal-key}") String internalKey,
                             @Value("${app.ai.connect-timeout:3s}") Duration connectTimeout,
                             @Value("${app.ai.rules-current-timeout:3s}") Duration currentTimeout,
                             @Value("${app.ai.rules-history-timeout:12s}") Duration historyTimeout) {
        // AI 응답에 칸이 늘어나도 읽을 수 있게 (모르는 칸은 무시 - 응답에도 안 나감)
        this.jsonMapper = jsonMapper.rebuild().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.internalKey = internalKey;
        this.currentTimeout = currentTimeout;
        this.historyTimeout = historyTimeout;
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connectTimeout)
                .build();
    }

    @Override
    public RulesCurrent current() {
        RulesCurrent found = read(URI.create(baseUrl + CURRENT_PATH), currentTimeout, RulesCurrent.class);
        if (blank(found.version()) || !isCommitSha(found.commitSha()) || found.deployedAt() == null
                || found.files() == null || found.files().isEmpty()
                || found.files().stream().anyMatch(file -> file == null || blank(file.path()) || file.content() == null)) {
            throw new AiRulesUnavailableException("INVALID_RESULT");
        }
        return new RulesCurrent(found.version(), found.commitSha(), KstTime.of(found.deployedAt().toInstant()),
                List.copyOf(found.files()));
    }

    @Override
    public RulesHistory history(int page, int size) {
        URI uri = URI.create(baseUrl + HISTORY_PATH + "?page=" + page + "&size=" + size);
        RulesHistory found = read(uri, historyTimeout, RulesHistory.class);
        // 요청한 쪽이 아닌 답, 칸이 빠진 답, 쪽 계산이 안 맞는 답은 믿지 않음
        // (isLast가 틀리면 화면이 다음 쪽을 안 불러 이력이 빠짐 - AI 계산 (page+1)*size >= total과 같은 식으로 확인)
        if (found.content() == null || found.page() == null || found.page() != page
                || found.size() == null || found.size() != size
                || found.totalElements() == null || found.totalElements() < 0
                || found.totalPages() == null || found.totalPages() != (found.totalElements() + size - 1) / size
                || found.isLast() == null || found.isLast() != (page + 1 >= found.totalPages())
                || found.content().stream().anyMatch(HttpAiRulesClient::invalid)) {
            throw new AiRulesUnavailableException("INVALID_RESULT");
        }
        List<HistoryEntry> content = found.content().stream()
                .map(entry -> new HistoryEntry(entry.commitSha(), entry.message(), entry.author(),
                        KstTime.of(entry.committedAt().toInstant()), entry.deployed(), entry.isCurrent()))
                .toList();
        return new RulesHistory(content, found.page(), found.size(), found.totalElements(), found.totalPages(),
                found.isLast());
    }

    // message·author는 AI 계약상 항상 문자열 (빈 문자열은 허용 - GitHub 커밋 정보 그대로)
    private static boolean invalid(HistoryEntry entry) {
        return entry == null || !isCommitSha(entry.commitSha()) || entry.committedAt() == null
                || entry.message() == null || entry.author() == null
                || entry.deployed() == null || entry.isCurrent() == null;
    }

    // 응답 본문을 다 받을 때까지 timeout만 기다림 - 요청의 timeout은 응답 헤더까지만 막으므로 (HttpAiAnalyzeClient와 같음)
    private <T> T read(URI uri, Duration timeout, Class<T> type) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(timeout)
                .header("X-Internal-Key", internalKey)
                .GET()
                .build();
        CompletableFuture<HttpResponse<String>> pending =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        HttpResponse<String> response;
        try {
            response = pending.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new AiRulesUnavailableException("READ_TIMEOUT");
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw new AiRulesUnavailableException("INTERRUPTED");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            // 연결 시간 초과도 HttpTimeoutException이라 먼저 나눔
            String reason = cause instanceof HttpConnectTimeoutException ? "CONNECT_TIMEOUT"
                    : cause instanceof HttpTimeoutException ? "READ_TIMEOUT" : "CONNECTION_FAILED";
            throw new AiRulesUnavailableException(reason);
        }

        // 공통 응답 {success, code, message, result} - 실패면 AI 오류 코드(RULES_UNAVAILABLE 등)를 사유로
        JsonNode root = readTree(response.body());
        int status = response.statusCode();
        if (status / 100 != 2) {
            JsonNode code = root == null ? null : root.path("code");
            throw new AiRulesUnavailableException(code != null && code.isString() ? code.asString() : "HTTP_" + status);
        }
        if (root == null || !root.path("success").asBoolean(false) || !root.path("result").isObject()) {
            throw new AiRulesUnavailableException("UNREADABLE_RESPONSE");
        }
        try {
            return jsonMapper.treeToValue(root.path("result"), type);
        } catch (JacksonException e) {
            throw new AiRulesUnavailableException("UNREADABLE_RESULT");
        }
    }

    private JsonNode readTree(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(body);
        } catch (JacksonException e) {
            return null;
        }
    }

    private static boolean isCommitSha(String value) {
        return value != null && COMMIT_SHA.matcher(value).matches();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
