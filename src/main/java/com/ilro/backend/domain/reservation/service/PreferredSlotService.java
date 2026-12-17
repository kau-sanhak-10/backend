package com.ilro.backend.domain.reservation.service;

import com.ilro.backend.domain.inquiry.entity.Inquiry;
import com.ilro.backend.domain.inquiry.service.InquiryAccess;
import com.ilro.backend.domain.owner.entity.OwnerWorkType;
import com.ilro.backend.domain.reservation.dto.AvailableSlotsResponse;
import com.ilro.backend.domain.reservation.dto.AvailableSlotsResponse.Day;
import com.ilro.backend.domain.reservation.dto.AvailableSlotsResponse.Slot;
import com.ilro.backend.domain.reservation.entity.ReservationStatus;
import com.ilro.backend.domain.reservation.exception.ReservationErrorCode;
import com.ilro.backend.domain.reservation.exception.SlotUnavailableReason;
import com.ilro.backend.domain.reservation.repository.ReservationRepository;
import com.ilro.backend.domain.reservation.service.ScheduleDay.Visit;
import com.ilro.backend.global.auth.AuthPrincipal;
import com.ilro.backend.global.common.util.KstTime;
import com.ilro.backend.global.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

// 희망 방문시간 조회 (#98) - 자동 예약이 안 되는 문의도 고객이 사장님 일정상 비어 보이는 시간을 골라 희망 시간으로 보냄
// 조회만 함: 문의 상태·처리 주체를 바꾸지 않고, 자동 예약 조건(422)·사장님 응대 중(409)으로 막지 않음
// 이동시간은 보지 않음 (지도 호출 없음) - 영업시간·점심·차단·하루 한도·기존 예약과 앞뒤 여유시간만 봄
// 작업 유형이 정해지지 않았으면 기본 60분 - 정확한 빈 시간이 아니므로 최종 시간은 사장님이 정함 (B-18 inquiryId)
// 응답 모양은 C-12(available-slots)와 같음
@Service
@RequiredArgsConstructor
public class PreferredSlotService {

    static final int DEFAULT_WORK_MINUTES = 60;

    private final InquiryAccess inquiryAccess;
    private final ReservationRepository reservationRepository;
    private final OwnerScheduleReader scheduleReader;
    private final Clock clock;

    @Value("${app.booking.slot-step}")
    private Duration slotStep;

    // from이 없으면 오늘(한국 날짜)부터
    @Transactional(readOnly = true)
    public AvailableSlotsResponse preferredSlots(AuthPrincipal principal, Long inquiryId, LocalDate from, int days) {
        Inquiry inquiry = inquiryAccess.find(principal, inquiryId);
        // 종료 409·업체 이용 불가 403·필수 동의 없음 403
        inquiryAccess.checkWritable(inquiry);
        reservationRepository.findByInquiryIdAndStatusNot(inquiryId, ReservationStatus.CANCELED)
                .ifPresent(reservation -> {
                    throw new BusinessException(ReservationErrorCode.RESERVATION_ALREADY_EXISTS,
                            Collections.singletonMap("reservationId", reservation.getId()));
                });

        Instant now = clock.instant();
        LocalDate start = from != null ? from : LocalDate.now(clock.withZone(KstTime.ZONE));
        int workMinutes = workMinutes(inquiry);
        List<Day> result = new ArrayList<>();
        for (ScheduleDay day : scheduleReader.read(inquiry.getOwner(), start, start.plusDays(days)).values()) {
            result.add(slotsOf(day, workMinutes, now));
        }
        return new AvailableSlotsResponse(workMinutes, result);
    }

    // 문의의 작업 유형이 이 업체의 쓰는 유형이면 그 시간, 아니면 기본 60분
    private static int workMinutes(Inquiry inquiry) {
        OwnerWorkType workType = inquiry.getWorkType();
        if (workType != null && workType.isActive()
                && workType.getOwner().getId().equals(inquiry.getOwner().getId())) {
            return workType.getDurationMinutes();
        }
        return DEFAULT_WORK_MINUTES;
    }

    private Day slotsOf(ScheduleDay day, int workMinutes, Instant now) {
        if (day.isClosed()) {
            return new Day(day.date(), List.of(), SlotUnavailableReason.OUTSIDE_BUSINESS_HOURS);
        }
        List<Slot> slots = new ArrayList<>();
        Map<SlotUnavailableReason, Integer> reasons = new EnumMap<>(SlotUnavailableReason.class);
        Instant close = day.at(day.close());
        Duration work = Duration.ofMinutes(workMinutes);
        for (Instant startAt = day.at(day.open()); !startAt.plus(work).isAfter(close);
             startAt = startAt.plus(slotStep)) {
            Instant endAt = startAt.plus(work);
            SlotCheck check = SlotChecker.checkWithoutTravel(day, startAt, workMinutes, now);
            SlotUnavailableReason reason = check.isAvailable() ? bufferConflict(day, startAt, endAt) : check.reason();
            if (reason == null) {
                slots.add(new Slot(KstTime.of(startAt), KstTime.of(endAt)));
            } else {
                reasons.merge(reason, 1, Integer::sum);
            }
        }
        if (!slots.isEmpty()) {
            return new Day(day.date(), slots, null);
        }
        SlotUnavailableReason emptyReason = reasons.entrySet().stream()
                .max(Comparator.<Map.Entry<SlotUnavailableReason, Integer>>comparingInt(Map.Entry::getValue)
                        .thenComparing(Map.Entry::getKey, Comparator.reverseOrder()))
                .map(Map.Entry::getKey)
                .orElse(SlotUnavailableReason.OUTSIDE_BUSINESS_HOURS);
        return new Day(day.date(), List.of(), emptyReason);
    }

    // 이동시간 대신 앞뒤 예약과 여유시간만큼은 띄움 - 바로 붙은 시간은 겹침으로 봄
    private static SlotUnavailableReason bufferConflict(ScheduleDay day, Instant start, Instant end) {
        Duration buffer = Duration.ofMinutes(day.bufferMinutes());
        for (Visit visit : day.visits()) {
            if (visit.startAt().isBefore(end.plus(buffer)) && start.isBefore(visit.endAt().plus(buffer))) {
                return SlotUnavailableReason.OVERLAP;
            }
        }
        return null;
    }
}
