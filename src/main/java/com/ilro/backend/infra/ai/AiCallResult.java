package com.ilro.backend.infra.ai;

// AI 서버 호출 1회 결과 - 실패도 예외가 아니라 결과로 돌려줌
// retryable: 같은 입력으로 다시 불러 볼 만한 실패 (시간 초과·출력 형식 오류·연결 실패)
//            권한·크레딧·할당량·잘못된 요청·규칙 파일 오류는 다시 불러도 같으므로 false (10/26 결정)
// rawBody: 받은 응답 본문 (JSON이 아니면 저장하지 않음) / errorCode: 실패 종류 (고객 원문·비밀값 없음)
// failure: AI 서버가 실패 응답에 붙여 준 처리 정보 (AI-08) - 응답을 못 받았거나 붙어 있지 않으면 null
public record AiCallResult(Outcome outcome, boolean retryable, AnalyzeResult result, String rawBody,
                           String errorCode, int latencyMs, Failure failure) {

    public enum Outcome {
        SUCCESS,
        TIMEOUT,
        INVALID_OUTPUT,
        SUPERSEDED,
        FAILED
    }

    // 실패 응답의 failure 칸 (AI-08 12/2 합의) - 다섯 값 모두 null일 수 있음
    //   failedStage: EXTRACT / DECIDE / SUMMARY, 그래프 시작 전 실패나 확인 불가는 null
    //   promptVersion·ruleVersion·manualVersion: AI 서버가 확인한 버전만 (모르면 null)
    //   modelName: 그 요청에서 모델을 실제로 불렀을 때만
    public record Failure(String failedStage, String promptVersion, String ruleVersion, String manualVersion,
                          String modelName) {
    }

    public static AiCallResult success(AnalyzeResult result, String rawBody, int latencyMs) {
        return new AiCallResult(Outcome.SUCCESS, false, result, rawBody, null, latencyMs, null);
    }

    public static AiCallResult failure(Outcome outcome, boolean retryable, String rawBody, String errorCode,
                                       int latencyMs) {
        return failure(outcome, retryable, rawBody, errorCode, latencyMs, null);
    }

    public static AiCallResult failure(Outcome outcome, boolean retryable, String rawBody, String errorCode,
                                       int latencyMs, Failure failure) {
        return new AiCallResult(outcome, retryable, null, rawBody, errorCode, latencyMs, failure);
    }

    public boolean isSuccess() {
        return outcome == Outcome.SUCCESS;
    }
}
