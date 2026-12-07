package com.jiseong.homesense.batch.notifier;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * {@link NotificationMailSender}의 수동 실행 진입점. {@code send-notification-mail} 프로필로만 활성화된다.
 * 기본은 dry-run — 메일을 보내지도 상태를 바꾸지도 않고 지금 실행하면 몇 통·몇 건을 어떻게 처리할지만 센다.
 * {@code --apply}를 붙여야 실제로 보낸다(정기 스케줄러와 같은 실행 잠금을 쓴다).
 *
 * <p>다른 유지보수 러너와 같이 웹 서버·{@code @Scheduled}를 띄우지 않고, 끝나면 종료 코드를 반환한다 —
 * 성공 0(다른 실행이 잠금을 잡고 있어 건너뜀 포함), 실패 1(최종 실패 연속으로 멈춤, 실행 중 잠금을 잃음, 인터럽트, 예외).
 */
@Slf4j
@Component
@Profile("send-notification-mail")
@RequiredArgsConstructor
public class NotificationMailCommandLineRunner implements CommandLineRunner {

    private static final String APPLY_ARG = "--apply";

    private final NotificationMailSender notificationMailSender;
    private final ApplicationContext applicationContext;

    @Override
    public void run(String... args) {
        int exitCode = execute(Arrays.asList(args));
        System.exit(SpringApplication.exit(applicationContext, () -> exitCode));
    }

    int execute(List<String> args) {
        try {
            NotificationMailSender.Result result = args.contains(APPLY_ARG)
                    ? notificationMailSender.sendPending(LocalDateTime.now())
                    : notificationMailSender.dryRun(LocalDateTime.now());
            // default를 두지 않는다 — 종료 사유가 늘면 컴파일 에러로 성공/실패 분류를 강제한다.
            return switch (result.stopReason()) {
                case COMPLETED, ALREADY_RUNNING -> 0;
                case CONSECUTIVE_FAILURES, INTERRUPTED, LOCK_LOST -> 1;
            };
        } catch (RuntimeException e) {
            log.error("[notification-mail] 실패", e);
            return 1;
        }
    }
}
