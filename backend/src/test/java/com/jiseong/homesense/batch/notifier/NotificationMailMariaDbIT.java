package com.jiseong.homesense.batch.notifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.jiseong.homesense.batch.notifier.NotificationMailSender.Result;
import com.jiseong.homesense.batch.notifier.NotificationMailSender.StopReason;
import com.jiseong.homesense.common.mail.MailSendException;
import com.jiseong.homesense.common.mail.MailSender;
import com.jiseong.homesense.notification.service.NotificationService;
import com.jiseong.homesense.support.RedisContainerSupport;
import com.jiseong.homesense.user.service.WithdrawalTestSeed;

/**
 * BAT-MAIL-01 — 실제 MariaDB 위에서 대기 알림 조회(알림 ⨝ 회원 ⨝ 관심 매물/지역 ⨝ 알림 설정으로 이메일 수신 여부를 다시 찾는
 * LEFT JOIN), 조건부 상태 갱신, 기한 정리, 실행 잠금(Testcontainers Redis)이 의도대로 동작하는지 검증한다. 조인이 맞는 설정을
 * 고르는지는 Mockito로 증명할 수 없다. SES는 {@link MailSender} 목으로 대신한다.
 *
 * <p>픽스처(지금 = 2026-12-07 08:00):
 * <ul>
 *   <li>A(ACTIVE): 관심 매물 C1(이메일 켬) 알림 2건, 관심 지역 숭인동(이메일 끔) 알림 1건, 3일 전 C1 알림 1건(기한 지남)</li>
 *   <li>B(WITHDRAWN): 관심 매물 C1(이메일 켬) 알림 1건</li>
 *   <li>C(ACTIVE): 관심 해제된 단지 C2 알림 1건(설정 없음), 관심 지역 창신동(이메일 켬) 알림 1건</li>
 *   <li>D(ACTIVE): 관심 매물 C1(이메일 켬) 알림 1건 — SES가 거부(재시도 불가)</li>
 * </ul>
 * DDL은 {@code testcontainers/withdrawn-user-purge-schema.sql}(schema_all.sql 원문, mail_status 포함).
 * Docker가 필요해 {@code ./gradlew integrationTest}로만 실행된다.
 */
@SpringBootTest
@Testcontainers
@Tag("integration")
class NotificationMailMariaDbIT extends RedisContainerSupport {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 7, 8, 0, 0);
    private static final LocalDateTime RECENT = NOW.minusHours(5);
    private static final String SUNGIN = "1111017400";
    private static final String CHANGSIN = "1111017500";

    @Container
    static final MariaDBContainer<?> MARIADB = new MariaDBContainer<>("mariadb:10.11")
            .withDatabaseName("homesense_it")
            .withUsername("homesense")
            .withPassword("homesense");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MARIADB::getJdbcUrl);
        registry.add("spring.datasource.username", MARIADB::getUsername);
        registry.add("spring.datasource.password", MARIADB::getPassword);
        registry.add("spring.datasource.driver-class-name", MARIADB::getDriverClassName);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.sql.init.mode", () -> "always");
        registry.add("spring.sql.init.schema-locations", () -> "classpath:testcontainers/withdrawn-user-purge-schema.sql");
        registry.add("homesense.scheduling.enabled", () -> "false");
        registry.add("homesense.notification-mail.send-interval-millis", () -> "0");
        registry.add("homesense.notification-mail.retry-backoff-millis", () -> "0");
    }

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private NotificationMailSender notificationMailSender;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private NotificationService notificationService;
    @Autowired
    private TransactionTemplate transactionTemplate;
    @Autowired
    private NotificationMailLock notificationMailLock;
    @MockitoBean
    private MailSender mailSender;

    private long a1;
    private long a2;
    private long aRegionOff;
    private long aExpired;
    private long b1;
    private long cUnwatched;
    private long cRegion;
    private long d1;

    @BeforeEach
    void setUp() {
        redis.delete(NotificationMailLock.KEY);
        WithdrawalTestSeed seed = new WithdrawalTestSeed(jdbc);
        seed.wipeAll();
        jdbc.update("INSERT INTO legal_district_code (legal_dong_cd, legal_dong_name, is_active, data_version) "
                + "VALUES (?, '서울특별시 종로구 숭인동', TRUE, '2026-09-01'), (?, '서울특별시 종로구 창신동', TRUE, '2026-09-01')",
                SUNGIN, CHANGSIN);
        long c1 = seed.complex("C1");
        long c2 = seed.complex("C2");

        long userA = seed.user("a@test.com", "pw", "ACTIVE", null);
        long userB = seed.user("b@test.com", "pw", "WITHDRAWN", NOW.minusDays(1));
        long userC = seed.user("c@test.com", "pw", "ACTIVE", null);
        long userD = seed.user("d@test.com", "pw", "ACTIVE", null);

        seed.notificationSettingForProperty(userA, seed.favoriteProperty(userA, c1));
        long aRegionSetting = seed.notificationSettingForRegion(userA, seed.favoriteRegion(userA, SUNGIN));
        jdbc.update("UPDATE notification_setting SET email_alert_yn = FALSE WHERE notification_setting_id = ?", aRegionSetting);
        seed.notificationSettingForProperty(userB, seed.favoriteProperty(userB, c1));
        seed.notificationSettingForRegion(userC, seed.favoriteRegion(userC, CHANGSIN));
        seed.notificationSettingForProperty(userD, seed.favoriteProperty(userD, c1));

        a1 = notification(userA, c1, null, "A 매물 알림 1", RECENT);
        a2 = notification(userA, c1, null, "A 매물 알림 2", RECENT.plusMinutes(1));
        aRegionOff = notification(userA, null, SUNGIN, "A 지역 알림(이메일 끔)", RECENT);
        aExpired = notification(userA, c1, null, "A 오래된 알림", NOW.minusDays(3));
        b1 = notification(userB, c1, null, "B 알림", RECENT);
        cUnwatched = notification(userC, c2, null, "C 해제한 단지 알림", RECENT);
        cRegion = notification(userC, null, CHANGSIN, "C 지역 알림", RECENT);
        d1 = notification(userD, c1, null, "D 알림", RECENT);

        doThrow(new MailSendException("not verified", false, null)).when(mailSender)
                .send(eq("d@test.com"), anyString(), anyString());
    }

    @Test
    void 회원별로_한_통씩_보내고_보내지_않은_알림은_이유대로_정리한다() {
        Result result = notificationMailSender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.COMPLETED);
        assertThat(result).extracting(Result::mails, Result::sent, Result::skippedEmailOff, Result::skippedInactiveUser,
                Result::expired, Result::failed).containsExactly(2, 3, 2, 1, 1L, 1);

        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        verify(mailSender).send(eq("a@test.com"), eq("[HomeSense] 관심 매물·지역 알림 2건"), body.capture());
        assertThat(body.getValue()).contains("A 매물 알림 1").contains("A 매물 알림 2")
                .doesNotContain("이메일 끔").doesNotContain("오래된");
        verify(mailSender).send(eq("c@test.com"), eq("[HomeSense] 관심 매물·지역 알림 1건"), anyString());
        verify(mailSender, never()).send(eq("b@test.com"), anyString(), anyString());

        assertStatus(a1, "SENT", true);
        assertStatus(a2, "SENT", true);
        assertStatus(aRegionOff, "SKIPPED", false);
        assertStatus(aExpired, "SKIPPED", false);
        assertStatus(b1, "SKIPPED", false);
        assertStatus(cUnwatched, "SKIPPED", false);
        assertStatus(cRegion, "SENT", true);
        assertStatus(d1, "FAILED", false);
        assertThat(redis.hasKey(NotificationMailLock.KEY)).isFalse();
    }

    @Test
    void 다시_실행하면_보낼_것이_없다() {
        notificationMailSender.sendPending(NOW);

        Result second = notificationMailSender.sendPending(NOW.plusDays(1));

        assertThat(second).extracting(Result::users, Result::mails, Result::expired).containsExactly(0, 0, 0L);
        verify(mailSender).send(eq("a@test.com"), anyString(), anyString());
    }

    @Test
    void 다른_실행이_잠금을_잡고_있으면_보내지_않는다() {
        redis.opsForValue().set(NotificationMailLock.KEY, "other-run");

        Result result = notificationMailSender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.ALREADY_RUNNING);
        verify(mailSender, never()).send(anyString(), anyString(), anyString());
        assertStatus(a1, "PENDING", false);
        assertThat(redis.opsForValue().get(NotificationMailLock.KEY)).isEqualTo("other-run");
    }

    /**
     * 실행이 잠금 TTL보다 길어져 잠금이 만료되고 다른 실행이 잡은 상황 — A에게 보낸 직후 키를 다른 실행의 토큰으로 바꾼다.
     * 다음 메일 직전 확인에서 잃은 것을 알고 멈춰, 남은 알림은 PENDING으로 두고 다른 실행의 잠금은 지우지 않는다.
     */
    @Test
    void 실행_중_잠금을_잃으면_더_보내지_않고_남의_잠금을_지우지_않는다() {
        doAnswer(invocation -> {
            redis.opsForValue().set(NotificationMailLock.KEY, "other-run");
            return null;
        }).when(mailSender).send(eq("a@test.com"), anyString(), anyString());

        Result result = notificationMailSender.sendPending(NOW);

        assertThat(result.stopReason()).isEqualTo(StopReason.LOCK_LOST);
        assertStatus(a1, "SENT", true);
        assertStatus(cRegion, "PENDING", false);
        assertStatus(d1, "PENDING", false);
        verify(mailSender, never()).send(eq("c@test.com"), anyString(), anyString());
        verify(mailSender, never()).send(eq("d@test.com"), anyString(), anyString());
        assertThat(redis.opsForValue().get(NotificationMailLock.KEY)).isEqualTo("other-run");
    }

    @Test
    void 잠금_연장은_내_토큰일_때만_만료를_늘린다() {
        String token = notificationMailLock.tryAcquire(Duration.ofSeconds(5)).orElseThrow();

        assertThat(notificationMailLock.renew(token, Duration.ofMinutes(120))).isTrue();
        assertThat(redis.getExpire(NotificationMailLock.KEY)).isGreaterThan(60L * 100);
        assertThat(notificationMailLock.renew("someone-else", Duration.ofMinutes(120))).isFalse();

        redis.opsForValue().set(NotificationMailLock.KEY, "other-run", Duration.ofSeconds(5));
        assertThat(notificationMailLock.renew(token, Duration.ofMinutes(120))).isFalse();
        assertThat(redis.getExpire(NotificationMailLock.KEY)).isLessThanOrEqualTo(5L);
    }

    @Test
    void dry_run은_보내지도_상태를_바꾸지도_않는다() {
        Result result = notificationMailSender.dryRun(NOW);

        assertThat(result).extracting(Result::mails, Result::sent, Result::skippedEmailOff, Result::skippedInactiveUser,
                Result::expired).containsExactly(3, 4, 2, 1, 1L); // D도 보냈을 것으로 센다
        verify(mailSender, never()).send(anyString(), anyString(), anyString());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification WHERE mail_status <> 'PENDING'", Long.class))
                .isZero();
    }

    /**
     * 읽음 처리(SVC-NTF-01.markAsRead, JPA 더티 체킹)가 배치보다 먼저 알림을 읽고 배치가 SENT로 바꾼 뒤에 커밋해도,
     * 배치가 쓴 mail_status·sent_at을 읽어 둔 옛 값(PENDING·NULL)으로 덮지 않아야 한다 — 덮으면 다음 실행이 다시 보낸다.
     * 배치 갱신은 트랜잭션에 묶이지 않은 별도 커넥션으로 흉내 낸다(실제 배치도 자동 커밋 JDBC다).
     */
    @Test
    void 읽음_처리는_그사이_배치가_쓴_발송_상태를_덮지_않는다() {
        transactionTemplate.executeWithoutResult(status -> {
            notificationService.markAsRead(userIdOf(a1), a1); // 엔티티를 PENDING·sent_at NULL 상태로 읽어 둔다
            try (Connection other = dataSource.getConnection()) {
                other.setAutoCommit(true);
                try (PreparedStatement ps = other.prepareStatement(
                        "UPDATE notification SET mail_status = 'SENT', sent_at = ? WHERE notification_id = ?")) {
                    ps.setObject(1, NOW);
                    ps.setLong(2, a1);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }); // 여기서 읽음 처리가 flush·커밋된다

        Map<String, Object> row = jdbc.queryForMap(
                "SELECT is_read, mail_status, sent_at FROM notification WHERE notification_id = ?", a1);
        assertThat(row.get("is_read")).isEqualTo(true);
        assertThat(row.get("mail_status")).isEqualTo("SENT");
        assertThat(row.get("sent_at")).isNotNull();
    }

    @Test
    void 기존_DB_마이그레이션은_재실행해도_같은_스키마를_만들고_보낸_행은_SENT로_바꾼다() {
        jdbc.execute("ALTER TABLE notification DROP CONSTRAINT ck_notification_mail_status");
        jdbc.execute("ALTER TABLE notification DROP INDEX idx_notification_mail_status_created");
        jdbc.execute("ALTER TABLE notification DROP COLUMN mail_status");
        jdbc.update("UPDATE notification SET sent_at = ? WHERE notification_id = ?", NOW.minusDays(1), a1);

        ResourceDatabasePopulator migration =
                new ResourceDatabasePopulator(new ClassPathResource("schema/notification_mail_status.sql"));
        migration.execute(dataSource);
        migration.execute(dataSource);

        Map<String, Object> column = jdbc.queryForMap("""
                SELECT COLUMN_DEFAULT, IS_NULLABLE FROM information_schema.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'notification' AND COLUMN_NAME = 'mail_status'
                """);
        assertThat(String.valueOf(column.get("COLUMN_DEFAULT"))).contains("PENDING");
        assertThat(column.get("IS_NULLABLE")).isEqualTo("NO");
        assertStatus(a1, "SENT", true);
        assertStatus(a2, "PENDING", false);
        assertThatThrownBy(() -> jdbc.update("UPDATE notification SET mail_status = 'BOGUS' WHERE notification_id = ?", a2))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = DATABASE()
                AND TABLE_NAME = 'notification' AND INDEX_NAME = 'idx_notification_mail_status_created'
                """, Long.class)).isEqualTo(2L); // (mail_status, created_at) 두 열
    }

    private long notification(long userId, Long complexId, String legalDongCd, String title, LocalDateTime createdAt) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("INSERT INTO notification (user_id, notification_type, "
                    + "title, message, complex_id, legal_dong_cd, is_read, created_at) "
                    + "VALUES (?, 'NEW_TRADE', ?, '2026.12.01 계약 · 전용 84.9㎡', ?, ?, FALSE, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, userId);
            ps.setString(2, title);
            ps.setObject(3, complexId);
            ps.setString(4, legalDongCd);
            ps.setObject(5, createdAt);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }

    private long userIdOf(long notificationId) {
        return jdbc.queryForObject("SELECT user_id FROM notification WHERE notification_id = ?", Long.class, notificationId);
    }

    private void assertStatus(long notificationId, String status, boolean sent) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT mail_status, sent_at FROM notification WHERE notification_id = ?", notificationId);
        assertThat(row.get("mail_status")).as("mail_status of %d", notificationId).isEqualTo(status);
        assertThat(row.get("sent_at") != null).as("sent_at of %d", notificationId).isEqualTo(sent);
    }
}
