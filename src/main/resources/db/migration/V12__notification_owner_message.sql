-- 사장님 상담 메시지 고객 문자 (#95)
-- 사장님이 채팅을 보내면 고객에게 문자로 알림 - 고객이 마지막으로 말한 뒤 첫 메시지에만 (중복 키로 1건)
ALTER TABLE notification
    DROP CONSTRAINT ck_notification_event_type,
    ADD CONSTRAINT ck_notification_event_type CHECK (event_type IN (
        'NEW_RESERVATION', 'NEEDS_CHECK', 'CHANGE', 'CANCEL', 'RESULT',
        'RESERVATION_CONFIRMED', 'CHANGE_PROPOSED', 'CHANGE_APPLIED', 'RESERVATION_CANCELED',
        'OWNER_MESSAGE'));
