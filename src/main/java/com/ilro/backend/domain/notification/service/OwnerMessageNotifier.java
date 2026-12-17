package com.ilro.backend.domain.notification.service;

import com.ilro.backend.domain.inquiry.entity.Inquiry;
import com.ilro.backend.domain.notification.entity.Notification;
import com.ilro.backend.domain.notification.entity.NotificationChannel;
import com.ilro.backend.domain.notification.entity.NotificationEventType;
import com.ilro.backend.domain.notification.entity.NotificationRecipient;
import com.ilro.backend.domain.notification.entity.NotificationRefType;
import com.ilro.backend.domain.notification.repository.NotificationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

// 사장님 상담 메시지 고객 문자 (#95) - 사장님 답변 저장과 같은 트랜잭션에서 PENDING 행만, 보내는 일은 발송기
// 메시지마다 보내면 문자가 몰리므로 고객이 마지막으로 말한 뒤 첫 사장님 메시지에만 한 건
//   중복 키: INQUIRY:{문의ID}:OWNER_MESSAGE:{고객 마지막 메시지 ID, 없으면 0}:CUSTOMER:SMS
// 휴대전화 인증을 마친 문의만 - 문자 링크로 돌아와도 상담 복구는 인증된 문의만 되고, 확인 안 된 번호로 보내지 않음
//   (보내기 직전에 다시 봄, DeliveryPlanner)
@Component
@RequiredArgsConstructor
public class OwnerMessageNotifier {

    private final NotificationRepository notificationRepository;

    public void notify(Inquiry inquiry, Long lastCustomerMessageId) {
        if (inquiry.getCustomer() == null || inquiry.getPhoneVerifiedAt() == null) {
            return;
        }
        String dedupeKey = "INQUIRY:" + inquiry.getId() + ":" + NotificationEventType.OWNER_MESSAGE + ":"
                + (lastCustomerMessageId == null ? 0 : lastCustomerMessageId) + ":" + NotificationRecipient.CUSTOMER
                + ":" + NotificationChannel.SMS;
        if (notificationRepository.existsByDedupeKey(dedupeKey)) {
            return;
        }
        notificationRepository.save(Notification.builder()
                .owner(inquiry.getOwner())
                .recipient(NotificationRecipient.CUSTOMER)
                .eventType(NotificationEventType.OWNER_MESSAGE)
                .refType(NotificationRefType.INQUIRY)
                .refId(inquiry.getId())
                .channel(NotificationChannel.SMS)
                .dedupeKey(dedupeKey)
                .build());
    }
}
