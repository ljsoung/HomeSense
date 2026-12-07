package com.jiseong.homesense.batch.scheduler;

import java.time.LocalDateTime;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.jiseong.homesense.batch.notifier.NotificationMailSender;
import com.jiseong.homesense.common.logging.AuditLogger;

import lombok.RequiredArgsConstructor;

/**
 * BAT-MAIL-01 정기 발송 진입점. 기본 매일 08:00 KST({@code homesense.notification-mail.cron}) — 03:00 수집 런(BAT-NTF-01이
 * 끝에서 알림을 만든다)과 떼어 아침에 보내고, 05:00 탈퇴 파기와도 겹치지 않는다. 수집 런이 실패해도 앞서 쌓인 알림은 이
 * 실행이 보낸다.
 *
 * <p>{@code homesense.notification-mail.enabled=false}이면 이 빈 자체가 없다(로컬·테스트는 꺼서 실제 메일이 나가지 않게
 * 한다). 손으로 돌릴 때는 {@code send-notification-mail} 프로필 러너를 쓴다. 예외는 여기서 흡수하고 CRITICAL 로그를 남긴다.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "homesense.notification-mail", name = "enabled", havingValue = "true", matchIfMissing = true)
public class NotificationMailScheduler {

    private final NotificationMailSender notificationMailSender;
    private final AuditLogger auditLogger;

    @Scheduled(cron = "${homesense.notification-mail.cron:0 0 8 * * *}", zone = "Asia/Seoul")
    public void runDaily() {
        try {
            notificationMailSender.sendPending(LocalDateTime.now());
        } catch (RuntimeException e) {
            auditLogger.logBatchFailure("BAT-MAIL-01 notification mail", e);
        }
    }
}
