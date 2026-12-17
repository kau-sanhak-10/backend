package com.ilro.backend.domain.reservation;

import com.ilro.backend.support.TestAccounts;
import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 희망 방문시간 조회 (#98) - 자동 예약이 안 되는 문의도 사장님 일정상 비어 보이는 시간, 조회만 하고 문의는 그대로
@SpringBootTest
class PreferredSlotsFlowTest {

    private static final String ALL_CONSENTS = """
            {"consents":[{"type":"PRIVACY_REQUIRED","termsVersion":"2026-10-v1"},
                         {"type":"PHOTO","termsVersion":"2026-10-v1"}]}""";
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String ADDRESS = "경기 고양시 덕양구 화정로 1";

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private JdbcTemplate jdbc;

    private MockMvc mockMvc;
    private TestAccounts accounts;
    private long ownerId;
    private long workTypeId;
    // 다음다음 주 월요일 - 지난 시각이 끼지 않게
    private LocalDate monday;

    private record Session(long inquiryId, String token) {

        String slots(String query) {
            return "/api/v1/customer/inquiries/" + inquiryId + "/preferred-slots" + query;
        }
    }

    // 평일 09:00~18:00, 토요일 휴무, 점심 12~13시, 하루 2건, 여유시간 15분, 자동 예약 꺼짐, 서비스 지역 없음
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
        accounts = new TestAccounts(jdbc);
        ownerId = accounts.approvedOwner(accounts.newPhone());
        jdbc.update("UPDATE owner SET address = ?, lat = 37.634, lng = 126.832, lunch_start = '12:00', "
                + "lunch_end = '13:00', max_daily_visits = 2, buffer_minutes = 15, auto_booking_enabled = false "
                + "WHERE id = ?", ADDRESS, ownerId);
        for (int day = 1; day <= 5; day++) {
            jdbc.update("INSERT INTO owner_business_hour (owner_id, day_of_week, open_time, close_time, is_closed) "
                    + "VALUES (?, ?, '09:00', '18:00', false)", ownerId, day);
        }
        jdbc.update("INSERT INTO owner_business_hour (owner_id, day_of_week, is_closed) VALUES (?, 6, true)",
                ownerId);
        workTypeId = jdbc.queryForObject("INSERT INTO owner_work_type (owner_id, work_category, duration_minutes, "
                + "is_active, auto_booking_allowed) VALUES (?, 'REPAIR', 120, true, false) RETURNING id", Long.class,
                ownerId);
        monday = LocalDate.now(KST).with(TemporalAdjusters.next(DayOfWeek.MONDAY)).plusWeeks(1);
    }

    @AfterEach
    void tearDown() {
        accounts.cleanUp();
    }

    @Test
    @DisplayName("사장님 확인 대기·자동 예약 꺼짐·작업 유형·좌표 없음 - 기본 60분, 점심·차단·기존 예약과 앞뒤 여유시간만 빼고, 문의는 그대로")
    void ownerCheckInquiry() throws Exception {
        Session session = inquiry("OWNER_CHECK", "AI");
        LocalDate tuesday = monday.plusDays(1);
        LocalDate wednesday = monday.plusDays(2);
        // 좌표 없는 예약 - 자동 예약 조회였다면 이동시간을 셀 수 없어 422
        reservation(tuesday, 10, "CONFIRMED", false);
        jdbc.update("INSERT INTO owner_block (owner_id, start_at, end_at, reason) VALUES (?, ?, ?, '개인 일정')",
                ownerId, at(tuesday, 15, 0), at(tuesday, 16, 0));
        reservation(wednesday, 9, "CONFIRMED", true);
        reservation(wednesday, 14, "COMPLETED", true);
        reservation(wednesday, 16, "CANCELED", true);
        Map<String, Object> before = snapshot(session);

        getAs(session.token(), session.slots("?from=" + monday.minusDays(2) + "&days=5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.workMinutes").value(60))
                .andExpect(jsonPath("$.result.days", hasSize(5)))
                // 토요일 휴무·일요일 영업시간 없음
                .andExpect(jsonPath("$.result.days[0].slots", empty()))
                .andExpect(jsonPath("$.result.days[0].emptyReason").value("OUTSIDE_BUSINESS_HOURS"))
                .andExpect(jsonPath("$.result.days[1].emptyReason").value("OUTSIDE_BUSINESS_HOURS"))
                .andExpect(jsonPath("$.result.days[2].date").value(monday.toString()))
                .andExpect(jsonPath("$.result.days[2].slots[*].startAt").value(contains(times(monday,
                        "09:00", "09:30", "10:00", "10:30", "11:00", "13:00", "13:30", "14:00", "14:30", "15:00",
                        "15:30", "16:00", "16:30", "17:00").toArray())))
                .andExpect(jsonPath("$.result.days[2].slots[0].endAt").value(time(monday, "10:00")))
                // 10~11시 예약 앞뒤 여유시간 15분, 15~16시 차단
                .andExpect(jsonPath("$.result.days[3].slots[*].startAt").value(contains(times(tuesday,
                        "13:00", "13:30", "14:00", "16:00", "16:30", "17:00").toArray())))
                // 취소 예약은 세지 않고 완료 예약은 셈 - 하루 한도
                .andExpect(jsonPath("$.result.days[4].slots", empty()))
                .andExpect(jsonPath("$.result.days[4].emptyReason").value("DAILY_LIMIT_REACHED"));

        assertThat(snapshot(session)).isEqualTo(before);
        assertThat(notifications(session)).isZero();
    }

    @Test
    @DisplayName("사장님 직접 응대 중·상담 중에도 조회, 정해진 작업 유형이면 그 작업시간, from 없으면 오늘부터 지난 시각 빼고")
    void ownerHandlingAndWorkType() throws Exception {
        Session owner = inquiry("OWNER_CHECK", "OWNER");
        jdbc.update("UPDATE inquiry SET work_type_id = ?, lat = 37.634, lng = 126.832 WHERE id = ?",
                workTypeId, owner.inquiryId());
        Map<String, Object> before = snapshot(owner);

        getAs(owner.token(), owner.slots("?from=" + monday + "&days=1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.workMinutes").value(120))
                .andExpect(jsonPath("$.result.days[0].slots[*].startAt").value(contains(times(monday,
                        "09:00", "09:30", "10:00", "13:00", "13:30", "14:00", "14:30", "15:00", "15:30", "16:00")
                        .toArray())))
                .andExpect(jsonPath("$.result.days[0].slots[0].endAt").value(time(monday, "11:00")));
        assertThat(snapshot(owner)).isEqualTo(before);

        Session collecting = inquiry("COLLECTING", "AI");
        String body = getAs(collecting.token(), collecting.slots("?days=1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.days[0].date").value(LocalDate.now(KST).toString()))
                .andReturn().getResponse().getContentAsString();
        List<String> starts = JsonPath.read(body, "$.result.days[0].slots[*].startAt");
        OffsetDateTime now = OffsetDateTime.now(KST);
        assertThat(starts).allSatisfy(start -> assertThat(OffsetDateTime.parse(start)).isAfter(now));
        assertThat(jdbc.queryForObject("SELECT status FROM inquiry WHERE id = ?", String.class,
                collecting.inquiryId())).isEqualTo("COLLECTING");
    }

    @Test
    @DisplayName("조회할 수 없는 문의 - 종료 409·예약 있음 409·범위 밖 days 400·남의 문의 404")
    void notAvailable() throws Exception {
        Session closed = inquiry("CLOSED", "AI");
        getAs(closed.token(), closed.slots("")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INQUIRY_CLOSED"));

        Session booked = inquiry("OWNER_CHECK", "AI");
        long reservationId = jdbc.queryForObject("INSERT INTO reservation (inquiry_id, owner_id, start_at, end_at, "
                + "address, lat, lng, status) VALUES (?, ?, ?, ?, ?, 37.634, 126.832, 'CONFIRMED') RETURNING id",
                Long.class, booked.inquiryId(), ownerId, at(monday, 10, 0), at(monday, 11, 0), ADDRESS);
        getAs(booked.token(), booked.slots("")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_ALREADY_EXISTS"))
                .andExpect(jsonPath("$.result.reservationId").value(reservationId));

        Session session = inquiry("OWNER_CHECK", "AI");
        for (String query : List.of("?days=0", "?days=15", "?from=2026-13-01")) {
            getAs(session.token(), session.slots(query)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
        }
        getAs(session.token(), closed.slots("")).andExpect(status().isNotFound());
    }

    // ---------- 도움 함수 ----------

    // 주소 글자만 있고 좌표·작업 유형 없는 상담 (자동 예약 조건이 안 맞는 흔한 경우)
    private Session inquiry(String status, String handlerMode) throws Exception {
        String body = mockMvc.perform(post("/api/v1/public/intake/" + accounts.linkToken(ownerId) + "/inquiries")
                        .contentType(MediaType.APPLICATION_JSON).content(ALL_CONSENTS))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        Session session = new Session(((Number) JsonPath.read(body, "$.result.inquiryId")).longValue(),
                JsonPath.read(body, "$.result.inquiryToken"));
        jdbc.update("UPDATE inquiry SET address = '화정동 어딘가', status = ?, handler_mode = ? WHERE id = ?",
                status, handlerMode, session.inquiryId());
        return session;
    }

    private Map<String, Object> snapshot(Session session) {
        return jdbc.queryForMap("SELECT status, handler_mode, version, updated_at FROM inquiry WHERE id = ?",
                session.inquiryId());
    }

    private int notifications(Session session) {
        return jdbc.queryForObject("SELECT count(*) FROM notification WHERE ref_type = 'INQUIRY' AND ref_id = ?",
                Integer.class, session.inquiryId());
    }

    private void reservation(LocalDate date, int hour, String status, boolean withLocation) {
        jdbc.update("INSERT INTO reservation (owner_id, start_at, end_at, address, lat, lng, status) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)", ownerId, at(date, hour, 0), at(date, hour + 1, 0), ADDRESS,
                withLocation ? 37.634 : null, withLocation ? 126.832 : null, status);
    }

    private static OffsetDateTime at(LocalDate date, int hour, int minute) {
        return date.atTime(hour, minute).atOffset(ZoneOffset.ofHours(9));
    }

    private static String time(LocalDate date, String hhmm) {
        return date + "T" + hhmm + ":00+09:00";
    }

    private static List<String> times(LocalDate date, String... hhmm) {
        return java.util.Arrays.stream(hhmm).map(value -> time(date, value)).toList();
    }

    private ResultActions getAs(String token, String path) throws Exception {
        return mockMvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }
}
