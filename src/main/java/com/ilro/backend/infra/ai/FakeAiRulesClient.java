package com.ilro.backend.infra.ai;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

// AI 서버 없이 규칙 조회 화면을 개발할 때 쓰는 고정 답 (FakeAiAnalyzeClient와 같은 조건)
// 버전·파일 내용에 "fake"를 넣어 실제 규칙으로 착각하지 않게 함. 운영(prod)에선 만들지 않음
@Component
@Profile("!prod")
@ConditionalOnProperty(name = "app.ai.mode", havingValue = "fake", matchIfMissing = true)
public class FakeAiRulesClient implements AiRulesClient {

    static final String COMMIT_SHA = "0000000000000000000000000000000000000000";
    private static final OffsetDateTime DEPLOYED_AT = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.ofHours(9));

    @Override
    public RulesCurrent current() {
        return new RulesCurrent("fake-rules", COMMIT_SHA, DEPLOYED_AT,
                List.of(new RuleFile("rules/inquiry_types.yaml", "# fake - AI 서버 연결 전 화면 개발용 규칙\n")));
    }

    @Override
    public RulesHistory history(int page, int size) {
        List<HistoryEntry> content = page == 0
                ? List.of(new HistoryEntry(COMMIT_SHA, "fake - 화면 개발용 이력", "fake", DEPLOYED_AT, true, true))
                : List.of();
        return new RulesHistory(content, page, size, 1L, 1, true);
    }
}
