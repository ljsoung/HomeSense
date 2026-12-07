package com.jiseong.homesense.batch.notifier;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.jiseong.homesense.batch.notifier.NotificationMailComposer.MailContent;
import com.jiseong.homesense.common.config.NotificationMailProperties;
import com.jiseong.homesense.common.logging.AuditLogger;
import com.jiseong.homesense.common.mail.MailSendException;
import com.jiseong.homesense.common.mail.MailSender;
import com.jiseong.homesense.notification.entity.MailStatus;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * BAT-MAIL-01 이메일 발송 처리기. BAT-NTF-01이 만든 대기 알림({@code mail_status = 'PENDING'})을 회원별로 묶어 한 통씩 SES로
 * 보낸다(CLAUDE.md "BAT-MAIL-01 이메일 발송" 절 — 설계서 4.10절의 알림별 발송과 다르다).
 *
 * <p>한 실행의 순서:
 * <ol>
 *   <li>실행 잠금을 잡는다({@link NotificationMailLock}). 다른 실행이 잡고 있으면 아무것도 하지 않는다. 메일을 보내기 직전마다
 *     잠금이 아직 내 것인지 확인하며 연장하고, 잃었으면(TTL이 지나 다른 실행이 잡음) 더 보내지 않고 멈춘다 — 두 실행이 같은
 *     대기 알림을 함께 보내지 않게.</li>
 *   <li>생성 후 {@code sendWindowHours}가 지난 대기 알림을 SKIPPED로 정리한다(보내지 않음).</li>
 *   <li>대기 알림이 있는 회원을 {@code userChunkSize}명씩 keyset으로 읽는다. 회원마다:
 *     ACTIVE가 아니면 모두 SKIPPED, 대상의 이메일 알림이 꺼졌거나 설정이 없으면 그 알림만 SKIPPED,
 *     남은 알림을 한 통으로 보내 성공하면 SENT(+sent_at), 재시도까지 실패하면 FAILED(감사 로그).</li>
 * </ol>
 *
 * <p>재시도: {@link MailSendException#isRetryable()}이 true면 같은 실행 안에서 {@code maxRetries}번까지 다시 보낸다.
 * 최종 실패한 회원이 {@code maxConsecutiveFailures}명 연달아 나오면 SES 설정 오류·장애로 보고 그 실행을 멈춘다 — 남은 알림은
 * PENDING으로 남아 다음 실행이 보낸다.
 *
 * <p>보내는 동안 트랜잭션을 잡지 않는다. 상태 갱신은 회원마다 조건부 UPDATE 한 번(자동 커밋)이다. 메일은 보냈는데 상태
 * 갱신 전에 프로세스가 죽으면 다음 실행이 다시 보낸다(최대 한 번 더 — 기한 안일 때).
 *
 * <p>시각: 기한 경계는 알림의 created_at(JPA auditing, JVM 기본 타임존)과 같은 소스인 {@code LocalDateTime.now()}로 잡는다
 * (BAT-NTF-01 D2와 같은 이유). 호출자가 넘긴다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationMailSender {

    public enum StopReason {
        /** 대기 알림을 모두 처리했다. */
        COMPLETED,
        /** 다른 실행이 잠금을 잡고 있어 아무것도 하지 않았다. */
        ALREADY_RUNNING,
        /** 최종 실패가 연달아 나와 멈췄다. 남은 알림은 다음 실행으로 넘어간다. */
        CONSECUTIVE_FAILURES,
        /** 인터럽트로 멈췄다. */
        INTERRUPTED,
        /** 실행 잠금을 잃어(만료 후 다른 실행이 잡음) 멈췄다. 남은 알림은 잠금을 가진 실행이나 다음 실행이 보낸다. */
        LOCK_LOST
    }

    /**
     * 실행 결과. 알림 수 기준이다(메일 수는 {@code mails}). dry-run이면 {@code mails}·{@code sent}는 보냈을 수,
     * 나머지는 그렇게 처리했을 수다.
     */
    public record Result(StopReason stopReason, boolean dryRun, int users, int mails, int sent,
                         int skippedEmailOff, int skippedInactiveUser, long expired, int failed) {
    }

    private final NotificationMailQuery query;
    private final NotificationMailComposer composer;
    private final MailSender mailSender;
    private final NotificationMailLock lock;
    private final NotificationMailProperties properties;
    private final AuditLogger auditLogger;

    private long lastSentAtMillis;

    /** 대기 알림을 보낸다. */
    public Result sendPending(LocalDateTime now) {
        Optional<String> token = lock.tryAcquire(lockTtl());
        if (token.isEmpty()) {
            log.atWarn().addKeyValue("auditEvent", "NOTIFICATION_MAIL_RUN")
                    .log("NOTIFICATION_MAIL_RUN skipped: another run holds the lock");
            return new Result(StopReason.ALREADY_RUNNING, false, 0, 0, 0, 0, 0, 0, 0);
        }
        try {
            return logged(process(now, token.get()));
        } finally {
            lock.release(token.get());
        }
    }

    /** 보내지도 상태를 바꾸지도 않고, 지금 실행하면 어떻게 처리할지만 센다(잠금도 잡지 않는다). */
    public Result dryRun(LocalDateTime now) {
        return logged(process(now, null));
    }

    /** {@code lockToken}이 null이면 dry-run이다. */
    private Result process(LocalDateTime now, String lockToken) {
        boolean dryRun = lockToken == null;
        LocalDateTime cutoff = now.minusHours(properties.sendWindowHours());
        Tally tally = new Tally();
        tally.expired = dryRun ? query.countPending(cutoff, true) : query.skipExpired(cutoff);

        lastSentAtMillis = 0;
        long afterUserId = 0;
        int consecutiveFailures = 0;
        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                return tally.result(StopReason.INTERRUPTED, dryRun);
            }
            List<Long> userIds = query.findPendingUserIds(cutoff, afterUserId, properties.userChunkSize());
            if (userIds.isEmpty()) {
                return tally.result(StopReason.COMPLETED, dryRun);
            }
            afterUserId = userIds.get(userIds.size() - 1);

            for (List<PendingMailRow> rows : groupByUser(query.findPendingRows(userIds, cutoff)).values()) {
                Outcome outcome;
                try {
                    outcome = processUser(rows, lockToken, tally);
                } catch (MailInterruptedException e) {
                    Thread.currentThread().interrupt();
                    return tally.result(StopReason.INTERRUPTED, dryRun);
                } catch (LockLostException e) {
                    log.atWarn().addKeyValue("auditEvent", "NOTIFICATION_MAIL_LOCK_LOST")
                            .log("NOTIFICATION_MAIL_LOCK_LOST stopping before the next send");
                    return tally.result(StopReason.LOCK_LOST, dryRun);
                }
                if (outcome == Outcome.FAILED) {
                    consecutiveFailures++;
                    if (consecutiveFailures >= properties.maxConsecutiveFailures()) {
                        return tally.result(StopReason.CONSECUTIVE_FAILURES, dryRun);
                    }
                } else if (outcome == Outcome.SENT) {
                    consecutiveFailures = 0;
                }
            }
        }
    }

    private enum Outcome { SENT, NOTHING_TO_SEND, FAILED }

    private Outcome processUser(List<PendingMailRow> rows, String lockToken, Tally tally) {
        boolean dryRun = lockToken == null;
        long userId = rows.get(0).userId();
        tally.users++;

        if (!"ACTIVE".equals(rows.get(0).userStatus())) {
            mark(ids(rows), MailStatus.SKIPPED, null, dryRun);
            tally.skippedInactiveUser += rows.size();
            return Outcome.NOTHING_TO_SEND;
        }

        List<PendingMailRow> toSend = new ArrayList<>();
        List<Long> emailOff = new ArrayList<>();
        for (PendingMailRow row : rows) {
            if (row.emailAlert()) {
                toSend.add(row);
            } else {
                emailOff.add(row.notificationId());
            }
        }
        mark(emailOff, MailStatus.SKIPPED, null, dryRun);
        tally.skippedEmailOff += emailOff.size();
        if (toSend.isEmpty()) {
            return Outcome.NOTHING_TO_SEND;
        }

        List<Long> sendIds = ids(toSend);
        if (dryRun) {
            tally.mails++;
            tally.sent += toSend.size();
            return Outcome.SENT;
        }
        try {
            MailContent content = composer.compose(toSend);
            sendWithRetry(rows.get(0).email(), content, lockToken);
        } catch (MailInterruptedException | LockLostException e) {
            throw e;
        } catch (RuntimeException e) {
            boolean retryable = e instanceof MailSendException mse && mse.isRetryable();
            mark(sendIds, MailStatus.FAILED, null, false);
            tally.failed += toSend.size();
            auditLogger.logNotificationMailFailure(userId, toSend.size(), retryable, e);
            return Outcome.FAILED;
        }
        mark(sendIds, MailStatus.SENT, LocalDateTime.now(), false);
        tally.mails++;
        tally.sent += toSend.size();
        return Outcome.SENT;
    }

    /** 시도마다(재시도 포함) 보내기 직전에 잠금을 확인·연장한다 — 잃었으면 보내지 않고 {@link LockLostException}. */
    private void sendWithRetry(String to, MailContent content, String lockToken) {
        for (int attempt = 0; ; attempt++) {
            pace();
            ensureLockOwned(lockToken);
            try {
                mailSender.send(to, content.subject(), content.htmlBody());
                return;
            } catch (MailSendException e) {
                if (!e.isRetryable() || attempt >= properties.maxRetries()) {
                    throw e;
                }
                sleep(properties.retryBackoffMillis() * (attempt + 1));
            }
        }
    }

    /**
     * 잠금이 내 것인지 확인하며 연장한다. Redis 오류로 확인하지 못해도 잃은 것으로 본다 — 그 회원을 FAILED로 두지 않고(메일
     * 문제가 아니므로) 실행을 멈춘다. 남은 알림은 PENDING으로 남아 다음 실행이 보낸다.
     */
    private void ensureLockOwned(String lockToken) {
        boolean owned;
        try {
            owned = lock.renew(lockToken, lockTtl());
        } catch (RuntimeException e) {
            log.atWarn().addKeyValue("auditEvent", "NOTIFICATION_MAIL_LOCK_LOST").setCause(e)
                    .log("NOTIFICATION_MAIL_LOCK_LOST could not renew the lock");
            throw new LockLostException();
        }
        if (!owned) {
            throw new LockLostException();
        }
    }

    private Duration lockTtl() {
        return Duration.ofMinutes(properties.lockTtlMinutes());
    }

    private void pace() {
        long remaining = properties.sendIntervalMillis() - (System.currentTimeMillis() - lastSentAtMillis);
        if (lastSentAtMillis > 0 && remaining > 0) {
            sleep(remaining);
        }
        lastSentAtMillis = System.currentTimeMillis();
    }

    private void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new MailInterruptedException();
        }
    }

    private void mark(List<Long> ids, MailStatus status, LocalDateTime sentAt, boolean dryRun) {
        if (!dryRun && !ids.isEmpty()) {
            query.markStatus(ids, status, sentAt);
        }
    }

    private static List<Long> ids(List<PendingMailRow> rows) {
        return rows.stream().map(PendingMailRow::notificationId).toList();
    }

    private static Map<Long, List<PendingMailRow>> groupByUser(List<PendingMailRow> rows) {
        Map<Long, List<PendingMailRow>> byUser = new LinkedHashMap<>();
        for (PendingMailRow row : rows) {
            byUser.computeIfAbsent(row.userId(), k -> new ArrayList<>()).add(row);
        }
        return byUser;
    }

    private Result logged(Result result) {
        log.atInfo()
                .addKeyValue("auditEvent", "NOTIFICATION_MAIL_RUN")
                .addKeyValue("stopReason", result.stopReason())
                .addKeyValue("dryRun", result.dryRun())
                .addKeyValue("users", result.users())
                .addKeyValue("mails", result.mails())
                .addKeyValue("sent", result.sent())
                .addKeyValue("skippedEmailOff", result.skippedEmailOff())
                .addKeyValue("skippedInactiveUser", result.skippedInactiveUser())
                .addKeyValue("expired", result.expired())
                .addKeyValue("failed", result.failed())
                .log("NOTIFICATION_MAIL_RUN stopReason={} dryRun={} mails={} sent={} failed={}",
                        result.stopReason(), result.dryRun(), result.mails(), result.sent(), result.failed());
        return result;
    }

    private static final class Tally {
        int users;
        int mails;
        int sent;
        int skippedEmailOff;
        int skippedInactiveUser;
        long expired;
        int failed;

        Result result(StopReason reason, boolean dryRun) {
            return new Result(reason, dryRun, users, mails, sent, skippedEmailOff, skippedInactiveUser, expired, failed);
        }
    }

    private static final class LockLostException extends RuntimeException {
        LockLostException() {
            super(null, null, false, false);
        }
    }

    private static final class MailInterruptedException extends RuntimeException {
        MailInterruptedException() {
            super(null, null, false, false);
        }
    }
}
