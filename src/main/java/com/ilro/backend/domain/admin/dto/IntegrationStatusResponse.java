package com.ilro.backend.domain.admin.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.List;

// 연동 상태 (O-07, 명세 4.8) - 문자·AI·지도·푸시가 요즘 잘 되는지
// 조회 실패를 0건으로 표시하지 않음 (명세 1.9): DB를 못 읽으면 이 응답 대신 오류, 센 적이 없으면 UNKNOWN
public record IntegrationStatusResponse(OffsetDateTime checkedAt, List<Item> integrations) {

    // name: AI · SMS · WEB_PUSH · MAP
    // status: UP(정상) · DEGRADED(일부 실패) · DOWN(전부 실패·응답 없음) · UNKNOWN(셀 호출이 없음)
    //   AI는 지금 /health를 불러 본 결과, 나머지는 countedSince 뒤의 호출 결과로 정함
    // mode: REAL(실제 외부 서비스) · FAKE(로컬·테스트용 가짜 - 정상처럼 보여도 실제로 나가지 않음)
    // calls·failures: countedSince 뒤의 호출 수와 그중 실패
    //   AI·문자·푸시는 최근 24시간(DB 기록), 지도는 서버가 켜진 뒤(메모리 - 재시작하면 0부터)
    // lastFailureAt: 마지막 실패 시각 - 알 수 있는 것만 (알림 행에는 실패 시각이 없음)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Item(String name, String status, String mode, long calls, long failures,
                       OffsetDateTime countedSince, OffsetDateTime lastFailureAt) {
    }
}
