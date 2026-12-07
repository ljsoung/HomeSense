-- BAT-MAIL-01(2026-12-07): notification.mail_status 추가 — 이미 테이블이 있는 DB용(재실행 안전).
-- 새로 만드는 DB는 schema_all.sql에 이미 들어 있다.
--
-- 왜 필요한가: 이메일 발송 대기열이 sent_at IS NULL에서 mail_status='PENDING'으로 바뀐다. 이메일을 끈 알림, 탈퇴·정지
-- 회원의 알림, 최종 실패한 알림은 sent_at을 채우지 않고 SKIPPED/FAILED로 대기열에서 뺀다(sent_at은 실제로 보낸 시각만).
-- 엔티티가 이 컬럼을 매핑하므로, 적용하지 않은 DB에서는 백엔드가 기동하지 않는다(spring.jpa.hibernate.ddl-auto=validate).
-- 이 프로젝트에는 자동 마이그레이션 도구가 없으므로, 이 커밋이 들어간 백엔드를 기동하기 전에 대상 DB마다 한 번 실행한다.
--
-- 실행: mysql -h <host> -P 3307 -u <user> -p homesense < backend/src/main/resources/schema/notification_mail_status.sql
-- 확인: SHOW COLUMNS FROM notification LIKE 'mail_status';  → Default = PENDING
--
-- 기존 행: 새 컬럼은 PENDING으로 채워진다. sent_at이 이미 있는 행(있다면)은 SENT로 바꾼다. 생성 후 48시간이 지난 PENDING
-- 알림은 첫 발송 실행이 보내지 않고 SKIPPED로 정리한다(homesense.notification-mail.send-window-hours) — 도입 전에 쌓인
-- 알림이 한꺼번에 나가지 않는다.
ALTER TABLE notification ADD COLUMN IF NOT EXISTS mail_status VARCHAR(10) NOT NULL DEFAULT 'PENDING' AFTER sent_at;

UPDATE notification SET mail_status = 'SENT' WHERE sent_at IS NOT NULL AND mail_status = 'PENDING';

ALTER TABLE notification
    DROP CONSTRAINT IF EXISTS ck_notification_mail_status,
    ADD CONSTRAINT ck_notification_mail_status CHECK (mail_status IN ('PENDING','SENT','SKIPPED','FAILED'));

CREATE INDEX IF NOT EXISTS idx_notification_mail_status_created ON notification (mail_status, created_at);
