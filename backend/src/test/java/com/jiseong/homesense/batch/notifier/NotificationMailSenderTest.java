package com.jiseong.homesense.batch.notifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import com.jiseong.homesense.batch.notifier.NotificationMailSender.Result;
import com.jiseong.homesense.batch.notifier.NotificationMailSender.StopReason;
import com.jiseong.homesense.common.config.FrontendProperties;
import com.jiseong.homesense.common.config.NotificationMailProperties;
import com.jiseong.homesense.common.logging.AuditLogger;
import com.jiseong.homesense.common.mail.MailSendException;
import com.jiseong.homesense.common.mail.MailSender;
import com.jiseong.homesense.notification.entity.MailStatus;
import com.jiseong.homesense.notification.entity.NotificationType;

class NotificationMailSenderTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 7, 8, 0, 0);
    private static final LocalDateTime CUTOFF = NOW.minusHours(48);

    private final NotificationMailQuery query = mock(NotificationMailQuery.class);
    private final MailSender mailSender = mock(MailSender.class);
    private final NotificationMailLock lock = mock(NotificationMailLock.class);
    private final AuditLogger auditLogger = mock(AuditLogger.class);
    private final NotificationMailProperties properties = NotificationMailComposerTest.properties(20);

    private NotificationMailSender sender;

    @BeforeEach
    void setUp() {
        sender = new NotificationMailSender(query,
                new NotificationMailComposer(new FrontendProperties("https://hmss.site"), properties),
                mailSender, lock, properties, auditLogger);
        when(lock.tryAcquire(any())).thenReturn(Optional.of("token"));
        when(lock.renew(eq("token"), any())).thenReturn(true);
    }

    @Test
    void 다른_실행이_잠금을_잡고_있으면_아무것도_하지_않는다() {
        when(lock.tryAcquire(Duration.ofMinutes(120))).thenReturn(Optional.empty());

        Result result = sender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.ALREADY_RUNNING);
        verifyNoInteractions(query, mailSender);
        verify(lock, never()).release(anyString());
    }

    @Test
    void 기한이_지난_알림을_먼저_정리하고_회원별로_한_통씩_보낸다() {
        when(query.skipExpired(CUTOFF)).thenReturn(4);
        users(List.of(1L, 2L));
        when(query.findPendingRows(List.of(1L, 2L), CUTOFF)).thenReturn(List.of(
                row(11, 1, "ACTIVE", true), row(12, 1, "ACTIVE", true), row(21, 2, "ACTIVE", true)));

        Result result = sender.sendPending(NOW);

        assertThat(result).extracting(Result::stopReason, Result::users, Result::mails, Result::sent, Result::expired)
                .containsExactly(StopReason.COMPLETED, 2, 2, 3, 4L);
        verify(mailSender).send(eq("u1@test.com"), eq("[HomeSense] 관심 매물·지역 알림 2건"), anyString());
        verify(mailSender).send(eq("u2@test.com"), eq("[HomeSense] 관심 매물·지역 알림 1건"), anyString());
        verify(query).markStatus(eq(List.of(11L, 12L)), eq(MailStatus.SENT), any(LocalDateTime.class));
        verify(query).markStatus(eq(List.of(21L)), eq(MailStatus.SENT), any(LocalDateTime.class));
        verify(lock).release("token");
    }

    @Test
    void 이메일을_끈_대상의_알림은_SKIPPED로_두고_나머지만_보낸다() {
        users(List.of(1L));
        when(query.findPendingRows(List.of(1L), CUTOFF)).thenReturn(List.of(
                row(11, 1, "ACTIVE", true), row(12, 1, "ACTIVE", false)));

        Result result = sender.sendPending(NOW);

        assertThat(result.sent()).isEqualTo(1);
        assertThat(result.skippedEmailOff()).isEqualTo(1);
        verify(query).markStatus(eq(List.of(12L)), eq(MailStatus.SKIPPED), isNull());
        verify(query).markStatus(eq(List.of(11L)), eq(MailStatus.SENT), any(LocalDateTime.class));
        verify(mailSender).send(anyString(), eq("[HomeSense] 관심 매물·지역 알림 1건"), anyString());
    }

    @Test
    void 모든_대상의_이메일이_꺼져_있으면_메일을_보내지_않는다() {
        users(List.of(1L));
        when(query.findPendingRows(List.of(1L), CUTOFF)).thenReturn(List.of(row(11, 1, "ACTIVE", false)));

        Result result = sender.sendPending(NOW);

        assertThat(result.mails()).isZero();
        verifyNoInteractions(mailSender);
        verify(query).markStatus(List.of(11L), MailStatus.SKIPPED, null);
    }

    @Test
    void ACTIVE가_아닌_회원의_알림은_이메일_설정과_무관하게_SKIPPED다() {
        users(List.of(1L));
        when(query.findPendingRows(List.of(1L), CUTOFF)).thenReturn(List.of(
                row(11, 1, "WITHDRAWN", true), row(12, 1, "WITHDRAWN", false)));

        Result result = sender.sendPending(NOW);

        assertThat(result.skippedInactiveUser()).isEqualTo(2);
        verifyNoInteractions(mailSender);
        verify(query).markStatus(List.of(11L, 12L), MailStatus.SKIPPED, null);
    }

    @Test
    void 재시도_가능한_실패는_다시_보내_성공하면_SENT다() {
        users(List.of(1L));
        when(query.findPendingRows(List.of(1L), CUTOFF)).thenReturn(List.of(row(11, 1, "ACTIVE", true)));
        doThrow(new MailSendException("throttled", true, null)).doNothing()
                .when(mailSender).send(anyString(), anyString(), anyString());

        Result result = sender.sendPending(NOW);

        assertThat(result.sent()).isEqualTo(1);
        verify(mailSender, times(2)).send(anyString(), anyString(), anyString());
        verify(lock, times(2)).renew("token", Duration.ofMinutes(120)); // 재시도 전에도 다시 확인한다
        verify(query).markStatus(eq(List.of(11L)), eq(MailStatus.SENT), any(LocalDateTime.class));
    }

    @Test
    void 보내기_직전에_잠금을_확인하고_잃었으면_더_보내지_않고_멈춘다() {
        users(List.of(1L, 2L, 3L));
        when(query.findPendingRows(List.of(1L, 2L, 3L), CUTOFF)).thenReturn(List.of(
                row(11, 1, "ACTIVE", true), row(21, 2, "ACTIVE", true), row(31, 3, "ACTIVE", true)));
        when(lock.renew(eq("token"), any())).thenReturn(true, false); // 두 번째 메일 직전에 잃음

        Result result = sender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.LOCK_LOST);
        assertThat(result.mails()).isEqualTo(1);
        InOrder order = inOrder(lock, mailSender);
        order.verify(lock).renew(eq("token"), any());
        order.verify(mailSender).send(eq("u1@test.com"), anyString(), anyString());
        verify(mailSender, never()).send(eq("u2@test.com"), anyString(), anyString());
        verify(mailSender, never()).send(eq("u3@test.com"), anyString(), anyString());
        verify(query, never()).markStatus(eq(List.of(21L)), any(), any()); // PENDING으로 남는다
        verify(auditLogger, never()).logNotificationMailFailure(anyLong(), anyInt(), anyBoolean(), any());
        verify(lock).release("token");
    }

    @Test
    void 잠금_연장에서_Redis_오류가_나면_FAILED로_두지_않고_멈춘다() {
        users(List.of(1L));
        when(query.findPendingRows(List.of(1L), CUTOFF)).thenReturn(List.of(row(11, 1, "ACTIVE", true)));
        when(lock.renew(eq("token"), any())).thenThrow(new IllegalStateException("redis down"));

        Result result = sender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.LOCK_LOST);
        verifyNoInteractions(mailSender);
        verify(query, never()).markStatus(any(), any(), any());
    }

    @Test
    void 재시도_가능한_실패가_상한까지_이어지면_FAILED로_두고_감사_로그를_남긴다() {
        users(List.of(1L));
        when(query.findPendingRows(List.of(1L), CUTOFF)).thenReturn(List.of(row(11, 1, "ACTIVE", true)));
        MailSendException error = new MailSendException("5xx", true, null);
        doThrow(error).when(mailSender).send(anyString(), anyString(), anyString());

        Result result = sender.sendPending(NOW);

        assertThat(result.failed()).isEqualTo(1);
        verify(mailSender, times(3)).send(anyString(), anyString(), anyString()); // 첫 시도 + 재시도 2회
        verify(query).markStatus(List.of(11L), MailStatus.FAILED, null);
        verify(auditLogger).logNotificationMailFailure(1L, 1, true, error);
    }

    @Test
    void 재시도_불가능한_실패는_다시_보내지_않는다() {
        users(List.of(1L));
        when(query.findPendingRows(List.of(1L), CUTOFF)).thenReturn(List.of(row(11, 1, "ACTIVE", true)));
        MailSendException rejected = new MailSendException("not verified", false, null);
        doThrow(rejected).when(mailSender).send(anyString(), anyString(), anyString());

        sender.sendPending(NOW);

        verify(mailSender, times(1)).send(anyString(), anyString(), anyString());
        verify(query).markStatus(List.of(11L), MailStatus.FAILED, null);
        verify(auditLogger).logNotificationMailFailure(1L, 1, false, rejected);
    }

    @Test
    void 최종_실패가_연달아_상한만큼_나오면_멈추고_남은_회원은_건드리지_않는다() {
        users(List.of(1L, 2L, 3L, 4L));
        List<PendingMailRow> rows = new ArrayList<>();
        for (long u = 1; u <= 4; u++) {
            rows.add(row(u * 10, u, "ACTIVE", true));
        }
        when(query.findPendingRows(List.of(1L, 2L, 3L, 4L), CUTOFF)).thenReturn(rows);
        doThrow(new MailSendException("denied", false, null)).when(mailSender).send(anyString(), anyString(), anyString());

        Result result = sender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.CONSECUTIVE_FAILURES);
        assertThat(result.failed()).isEqualTo(3); // maxConsecutiveFailures = 3
        verify(mailSender, never()).send(eq("u4@test.com"), anyString(), anyString());
        verify(query, never()).markStatus(eq(List.of(40L)), any(), any());
        verify(lock).release("token");
    }

    @Test
    void 성공하면_연속_실패_수를_다시_센다() {
        users(List.of(1L, 2L, 3L, 4L, 5L));
        List<PendingMailRow> rows = new ArrayList<>();
        for (long u = 1; u <= 5; u++) {
            rows.add(row(u * 10, u, "ACTIVE", true));
        }
        when(query.findPendingRows(List.of(1L, 2L, 3L, 4L, 5L), CUTOFF)).thenReturn(rows);
        MailSendException denied = new MailSendException("denied", false, null);
        doThrow(denied).when(mailSender).send(eq("u1@test.com"), anyString(), anyString());
        doThrow(denied).when(mailSender).send(eq("u2@test.com"), anyString(), anyString());
        doThrow(denied).when(mailSender).send(eq("u4@test.com"), anyString(), anyString());
        doThrow(denied).when(mailSender).send(eq("u5@test.com"), anyString(), anyString());

        Result result = sender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(result.failed()).isEqualTo(4);
        assertThat(result.sent()).isEqualTo(1);
    }

    @Test
    void 조회_중_예외가_나도_잠금을_푼다() {
        when(query.skipExpired(CUTOFF)).thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> sender.sendPending(NOW)).isInstanceOf(IllegalStateException.class);
        verify(lock).release("token");
    }

    @Test
    void dry_run은_보내지도_상태를_바꾸지도_않고_잠금도_잡지_않는다() {
        when(query.countPending(CUTOFF, true)).thenReturn(7L);
        users(List.of(1L, 2L));
        when(query.findPendingRows(List.of(1L, 2L), CUTOFF)).thenReturn(List.of(
                row(11, 1, "ACTIVE", true), row(12, 1, "ACTIVE", false), row(21, 2, "SUSPENDED", true)));

        Result result = sender.dryRun(NOW);

        assertThat(result).extracting(Result::dryRun, Result::mails, Result::sent, Result::skippedEmailOff,
                Result::skippedInactiveUser, Result::expired).containsExactly(true, 1, 1, 1, 1, 7L);
        verifyNoInteractions(mailSender, lock);
        verify(query, never()).skipExpired(any());
        verify(query, never()).markStatus(any(), any(), any());
    }

    private void users(List<Long> ids) {
        when(query.findPendingUserIds(eq(CUTOFF), eq(0L), anyInt())).thenReturn(ids);
        when(query.findPendingUserIds(eq(CUTOFF), eq(ids.get(ids.size() - 1)), anyInt())).thenReturn(List.of());
    }

    private static PendingMailRow row(long notificationId, long userId, String status, boolean emailAlert) {
        return new PendingMailRow(notificationId, userId, "u" + userId + "@test.com", status, NotificationType.NEW_TRADE,
                "알림 " + notificationId, null, 100L, null, NOW.minusHours(5), emailAlert);
    }
}
