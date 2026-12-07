package com.jiseong.homesense.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * BAT-MAIL-01(NotificationMailSender) 설정. homesense.notification-mail.* 를 바인딩한다.
 *
 * <ul>
 *   <li>{@code enabled}: 정기 발송 스케줄러를 등록할지. 끄면 스케줄러 빈 자체가 없다(로컬·테스트는 끈다).</li>
 *   <li>{@code cron}: 정기 발송 시각(KST). 03:00 수집 런·05:00 탈퇴 파기와 떨어진 아침 08:00이 기본이다.</li>
 *   <li>{@code sendWindowHours}: 이 시간보다 오래된 대기 알림은 보내지 않고 SKIPPED로 정리한다 — 실행을 한 번 놓쳐도 다음 날
 *       보내고, 도입 전에 쌓인 알림이 첫 실행에 한꺼번에 나가지 않게 한다.</li>
 *   <li>{@code maxRetries}/{@code retryBackoffMillis}: 재시도 가능한 실패(네트워크·발송 한도·5xx)를 같은 실행 안에서 다시
 *       보내는 횟수와 간격(시도마다 배수로 늘림). 설계서 4.10절 "최대 2회".</li>
 *   <li>{@code sendIntervalMillis}: 메일 사이 최소 간격. SES 샌드박스의 초당 1통에 맞춘 1000이 기본이다 — 프로덕션 액세스를
 *       받으면 계정의 초당 한도에 맞춰 줄인다.</li>
 *   <li>{@code maxConsecutiveFailures}: 최종 실패한 회원이 이만큼 연달아 나오면 그 실행을 멈춘다(SES 설정 오류·장애 중에 모든
 *       회원을 FAILED로 만들지 않게). 남은 알림은 PENDING으로 남아 다음 실행이 보낸다.</li>
 *   <li>{@code maxItemsPerMail}: 메일 한 통에 나열할 알림 수. 넘는 것은 "외 N건"과 알림 이력 링크로 안내하고 모두 SENT로 본다.</li>
 *   <li>{@code userChunkSize}: 대기 알림이 있는 회원을 몇 명씩 읽을지.</li>
 *   <li>{@code lockTtlMinutes}: 실행 잠금(Redis) 유지 시간 — 스케줄러와 수동 러너가 겹쳐 같은 메일을 두 번 보내지 않게 한다.</li>
 * </ul>
 */
@ConfigurationProperties(prefix = "homesense.notification-mail")
@Validated
public record NotificationMailProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("0 0 8 * * *") @NotBlank String cron,
        @DefaultValue("48") @Min(1) int sendWindowHours,
        @DefaultValue("2") @Min(0) @Max(5) int maxRetries,
        @DefaultValue("2000") @Min(0) long retryBackoffMillis,
        @DefaultValue("1000") @Min(0) long sendIntervalMillis,
        @DefaultValue("5") @Min(1) int maxConsecutiveFailures,
        @DefaultValue("20") @Min(1) int maxItemsPerMail,
        @DefaultValue("100") @Min(1) int userChunkSize,
        @DefaultValue("120") @Min(1) int lockTtlMinutes) {
}
