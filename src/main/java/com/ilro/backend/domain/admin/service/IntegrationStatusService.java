package com.ilro.backend.domain.admin.service;

import com.ilro.backend.domain.admin.dto.IntegrationStatusResponse;
import com.ilro.backend.domain.admin.dto.IntegrationStatusResponse.Item;
import com.ilro.backend.domain.admin.repository.FailedJobQueries;
import com.ilro.backend.domain.admin.repository.FailedJobQueries.Counts;
import com.ilro.backend.domain.notification.entity.NotificationChannel;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.util.KstTime;
import com.ilro.backend.infra.ai.AiAnalyzeClient;
import com.ilro.backend.infra.map.KakaoMapClient;
import com.ilro.backend.infra.map.MapClient;
import com.ilro.backend.infra.map.MapHealth;
import com.ilro.backend.infra.push.VapidWebPushSender;
import com.ilro.backend.infra.push.WebPushSender;
import com.ilro.backend.infra.sms.RealSmsSender;
import com.ilro.backend.infra.sms.SmsSender;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

// 연동 상태 (O-07, 명세 4.8, BE-20) - 문자·AI·지도·푸시가 요즘 잘 되는지 한 화면에
// AI만 지금 불러 봄(/health, 2초) - 나머지는 외부 서비스를 새로 부르지 않고 남은 기록으로 셈 (화면을 열 때마다 비용이 들지 않게)
// 트랜잭션 없이: AI 상태 확인을 기다리는 동안 DB 연결을 잡고 있지 않게 (조회는 쿼리마다 따로)
@Service
@RequiredArgsConstructor
public class IntegrationStatusService {

    static final Duration WINDOW = Duration.ofHours(24);
    static final Duration AI_HEALTH_TIMEOUT = Duration.ofSeconds(2);

    private final AdminAccess adminAccess;
    private final FailedJobQueries queries;
    private final AiAnalyzeClient aiClient;
    private final MapClient mapClient;
    private final MapHealth mapHealth;
    private final SmsSender smsSender;
    private final WebPushSender pushSender;
    private final Clock clock;

    public IntegrationStatusResponse status(AuthPrincipal principal) {
        adminAccess.require(principal);
        Instant now = clock.instant();
        Instant since = now.minus(WINDOW);

        boolean aiUp = aiClient.isHealthy(AI_HEALTH_TIMEOUT);
        Counts ai = queries.aiCalls(since);
        Counts sms = queries.deliveries(NotificationChannel.SMS, since);
        Counts push = queries.deliveries(NotificationChannel.WEB_PUSH, since);
        MapHealth.Snapshot map = mapHealth.snapshot();

        return new IntegrationStatusResponse(KstTime.of(now), List.of(
                item("AI", aiUp ? "UP" : "DOWN", aiClient.isFake(), ai, since),
                item("SMS", statusOf(sms.calls(), sms.failures()), !(smsSender instanceof RealSmsSender), sms, since),
                item("WEB_PUSH", statusOf(push.calls(), push.failures()), !(pushSender instanceof VapidWebPushSender),
                        push, since),
                new Item("MAP", statusOf(map.calls(), map.failures()), mode(!(mapClient instanceof KakaoMapClient)),
                        map.calls(), map.failures(), KstTime.of(map.since()), KstTime.of(map.lastFailureAt()))));
    }

    // 호출 결과로 정하는 상태 - 센 호출이 없으면 정상이라고 하지 않음 (명세 1.9)
    static String statusOf(long calls, long failures) {
        if (calls == 0) {
            return "UNKNOWN";
        }
        if (failures == 0) {
            return "UP";
        }
        return failures >= calls ? "DOWN" : "DEGRADED";
    }

    private static Item item(String name, String status, boolean fake, Counts counts, Instant since) {
        return new Item(name, status, mode(fake), counts.calls(), counts.failures(), KstTime.of(since),
                KstTime.of(counts.lastFailureAt()));
    }

    private static String mode(boolean fake) {
        return fake ? "FAKE" : "REAL";
    }
}
