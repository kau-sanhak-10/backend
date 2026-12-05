package com.ilro.backend.infra.ai;

import java.time.OffsetDateTime;
import java.util.List;

// AI 서버의 업무 규칙 조회 (명세 4.9·5.7, AI-08 내부 API) - 읽기만, 규칙을 바꾸는 호출은 없음
// 실패(연결·시간 초과·AI 503·형식 오류)는 전부 AiRulesUnavailableException - 빈 결과로 바꾸지 않음
public interface AiRulesClient {

    // GET /internal/v1/rules/current - 지금 AI 서버에 실제로 배포된 규칙
    RulesCurrent current();

    // GET /internal/v1/rules/history - 규칙 변경·배포 이력 (최근 것부터)
    RulesHistory history(int page, int size);

    record RulesCurrent(String version, String commitSha, OffsetDateTime deployedAt, List<RuleFile> files) {
    }

    record RuleFile(String path, String content) {
    }

    // deployed: 이 환경에 성공한 배포가 있음 / isCurrent: 지금 실행 중인 버전
    record RulesHistory(List<HistoryEntry> content, Integer page, Integer size, Long totalElements,
                        Integer totalPages, Boolean isLast) {
    }

    record HistoryEntry(String commitSha, String message, String author, OffsetDateTime committedAt,
                        Boolean deployed, Boolean isCurrent) {
    }
}
