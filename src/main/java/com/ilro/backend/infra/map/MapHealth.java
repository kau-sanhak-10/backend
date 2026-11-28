package com.ilro.backend.infra.map;

import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

// 지도 호출 결과 세기 (O-07 연동 상태, BE-20) - 지도 실패는 DB에 남지 않아 서버 메모리에서 셈
// 서버가 다시 켜지면 0부터 - since(센 시작 시각)를 같이 보여 줘 "재시작 뒤 0건"을 "문제없음"으로 읽지 않게
// 지도를 실제로 부른 것만 셈 (기억해 둔 이동시간을 쓴 경우는 세지 않음). 좌표·주소는 들고 있지 않음
// 여러 요청이 동시에 부르므로 Atomic 값으로
@Component
public class MapHealth {

    private final Clock clock;
    private final Instant since;
    private final AtomicLong calls = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();
    private final AtomicReference<Instant> lastFailureAt = new AtomicReference<>();

    public MapHealth(Clock clock) {
        this.clock = clock;
        this.since = clock.instant();
    }

    // 지도가 답함 - 셀 수 없다는 답(경로 없음·행정구역 밖)도 지도는 살아 있으니 성공
    public void success() {
        calls.incrementAndGet();
    }

    // 지도 장애 - 시간 초과·연결 실패·오류 응답·약속과 다른 값
    public void failure() {
        calls.incrementAndGet();
        failures.incrementAndGet();
        lastFailureAt.set(clock.instant());
    }

    public Snapshot snapshot() {
        return new Snapshot(since, calls.get(), failures.get(), lastFailureAt.get());
    }

    // since: 세기 시작한 시각(서버가 켜진 때) / lastFailureAt: 마지막 실패, 없으면 null
    public record Snapshot(Instant since, long calls, long failures, Instant lastFailureAt) {
    }
}
