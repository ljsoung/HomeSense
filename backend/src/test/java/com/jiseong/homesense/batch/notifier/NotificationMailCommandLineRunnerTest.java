package com.jiseong.homesense.batch.notifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import com.jiseong.homesense.batch.notifier.NotificationMailSender.Result;
import com.jiseong.homesense.batch.notifier.NotificationMailSender.StopReason;

class NotificationMailCommandLineRunnerTest {

    private final NotificationMailSender sender = mock(NotificationMailSender.class);
    private final NotificationMailCommandLineRunner runner =
            new NotificationMailCommandLineRunner(sender, mock(ApplicationContext.class));

    @Test
    void 인자가_없으면_dry_run만_한다() {
        when(sender.dryRun(any())).thenReturn(result(StopReason.COMPLETED, true));

        assertThat(runner.execute(List.of())).isZero();
        verify(sender, never()).sendPending(any());
    }

    @Test
    void apply면_보내고_종료_사유로_종료_코드를_정한다() {
        when(sender.sendPending(any())).thenReturn(result(StopReason.COMPLETED, false));
        assertThat(runner.execute(List.of("--apply"))).isZero();

        when(sender.sendPending(any())).thenReturn(result(StopReason.ALREADY_RUNNING, false));
        assertThat(runner.execute(List.of("--apply"))).isZero();

        when(sender.sendPending(any())).thenReturn(result(StopReason.CONSECUTIVE_FAILURES, false));
        assertThat(runner.execute(List.of("--apply"))).isEqualTo(1);

        when(sender.sendPending(any())).thenReturn(result(StopReason.LOCK_LOST, false));
        assertThat(runner.execute(List.of("--apply"))).isEqualTo(1);

        when(sender.sendPending(any())).thenThrow(new IllegalStateException("redis down"));
        assertThat(runner.execute(List.of("--apply"))).isEqualTo(1);
    }

    private static Result result(StopReason reason, boolean dryRun) {
        return new Result(reason, dryRun, 0, 0, 0, 0, 0, 0, 0);
    }
}
