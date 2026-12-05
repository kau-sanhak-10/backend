package com.ilro.backend.infra.ai;

// AI 서버에서 규칙을 읽지 못함 - reason은 로그용 짧은 코드 (TIMEOUT, CONNECTION_FAILED, AI 오류 코드, INVALID_RESULT 등)
public class AiRulesUnavailableException extends RuntimeException {

    private final String reason;

    public AiRulesUnavailableException(String reason) {
        super("AI 규칙 조회 실패: " + reason);
        this.reason = reason;
    }

    public String reason() {
        return reason;
    }
}
