package com.jiseong.homesense.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.jayway.jsonpath.JsonPath;

import com.jiseong.homesense.auth.dto.LoginResponse;
import com.jiseong.homesense.auth.dto.ReactivateCommand;
import com.jiseong.homesense.auth.exception.AccountNotActiveException;
import com.jiseong.homesense.auth.exception.AccountNotWithdrawnException;
import com.jiseong.homesense.auth.exception.ReactivationPeriodExpiredException;
import com.jiseong.homesense.common.exception.InvalidCredentialsException;
import com.jiseong.homesense.common.security.UserStatusCacheListener;
import com.jiseong.homesense.common.security.UserStatusCacheService;
import com.jiseong.homesense.common.security.UserStatusChangedEvent;
import com.jiseong.homesense.user.entity.UserStatus;
import com.jiseong.homesense.user.service.WithdrawalTestSeed;
import com.jiseong.homesense.user.service.WithdrawnUserPurgeService;
import com.jiseong.homesense.support.RedisContainerSupport;

/**
 * SVC-AUTH-01.reactivate()를 실제 MariaDB 위에서 끝까지 태운다. Mockito 단위 테스트(AuthServiceTest)는 "조건부
 * UPDATE를 올바른 인자로 호출했다"까지만 증명한다 — 여기서는 (1) 벌크 UPDATE가 실제로 status/withdrawn_at/
 * updated_at을 바꾸고, (2) 그 뒤 영속성 컨텍스트가 비워진 상태에서 갱신된 행을 다시 읽어 토큰이 발급되며,
 * (3) 탈퇴 시 폐기된 refresh_token은 폐기 상태 그대로 남고 새 토큰이 추가되고, (4) 관심 매물·알림 설정 같은
 * 소유 데이터가 그대로 복구되는지를 커밋된 DB 상태로 확인한다.
 *
 * <p>로그인 시도 예약({@link LoginAttemptService})은 실제 Testcontainers Redis를 쓴다({@link RedisContainerSupport}).
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
@Tag("integration")
class AuthServiceReactivateMariaDbIT extends RedisContainerSupport {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 21, 5, 0, 0);
    private static final String PASSWORD = "Abcd1234!";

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
    }

    @TestConfiguration
    static class FixedClockConfig {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW.atZone(KST).toInstant(), KST);
        }
    }


    @Autowired
    private AuthService authService;
    @Autowired
    private WithdrawnUserPurgeService purgeService;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private StringRedisTemplate redis;
    @Autowired
    private UserStatusCacheListener statusCacheListener;
    @Autowired
    private UserStatusCacheService statusCache;

    private WithdrawalTestSeed seed;
    private String encodedPassword;

    @BeforeEach
    void setUp() {
        seed = new WithdrawalTestSeed(jdbc);
        seed.wipeAll();
        encodedPassword = passwordEncoder.encode(PASSWORD);
    }

    @Test
    void 유예기간_안이면_복구되고_새_토큰이_발급되며_폐기된_기존_토큰과_소유_데이터는_그대로다() {
        seed.legalDistrict("1111010100");
        long complexId = seed.complex("C-1");
        long tradeId = seed.trade(complexId, "1111010100", "c".repeat(64));
        long userId = seed.user("grace@test.com", encodedPassword, "WITHDRAWN", NOW.minusDays(3));
        seed.seedAllChildren(userId, complexId, "1111010100", tradeId, "old-token"); // 아래에서 폐기 상태로 만든다
        jdbc.update("UPDATE refresh_token SET revoked_yn = TRUE WHERE user_id = ?", userId); // 탈퇴 시 폐기됨
        Map<String, Long> before = seed.childCounts(userId);

        LoginResponse response = authService.reactivate(new ReactivateCommand("Grace@Test.com", PASSWORD));

        assertThat(response.accessToken()).isNotBlank();
        assertThat(response.refreshToken()).isNotBlank();
        // 상태 복구 + updated_at 직접 갱신(벌크 UPDATE는 auditing을 우회한다) + withdrawn_at 비움
        Map<String, Object> row = jdbc.queryForMap("SELECT status, withdrawn_at, updated_at FROM `user` WHERE user_id = ?", userId);
        assertThat(row.get("status")).isEqualTo("ACTIVE");
        assertThat(row.get("withdrawn_at")).isNull();
        assertThat(((java.sql.Timestamp) row.get("updated_at")).toLocalDateTime()).isEqualTo(NOW);
        // 폐기된 기존 refresh_token은 폐기 상태 그대로, 새 토큰이 하나 추가됐다.
        assertThat(seed.count("SELECT COUNT(*) FROM refresh_token WHERE user_id = ? AND revoked_yn = TRUE", userId)).isEqualTo(1);
        assertThat(seed.count("SELECT COUNT(*) FROM refresh_token WHERE user_id = ? AND revoked_yn = FALSE", userId)).isEqualTo(1);
        // 관심 매물/지역·알림 설정·조회 이력·알림은 그대로(refresh_token만 새 토큰 1건 증가).
        Map<String, Long> after = seed.childCounts(userId);
        assertThat(after.get("refresh_token")).isEqualTo(before.get("refresh_token") + 1);
        after.remove("refresh_token");
        before.remove("refresh_token");
        assertThat(after).isEqualTo(before);
    }

    @Test
    void 정확히_N일이_지난_계정은_철회할_수_없고_행은_그대로_남는다() {
        long userId = seed.user("boundary@test.com", encodedPassword, "WITHDRAWN", NOW.minusDays(7));

        assertThatThrownBy(() -> authService.reactivate(new ReactivateCommand("boundary@test.com", PASSWORD)))
                .isInstanceOf(ReactivationPeriodExpiredException.class);

        assertThat(seed.count("SELECT COUNT(*) FROM `user` WHERE user_id = ? AND status = 'WITHDRAWN'", userId)).isEqualTo(1);
        assertThat(seed.count("SELECT COUNT(*) FROM refresh_token WHERE user_id = ?", userId)).isZero();
    }

    @Test
    void 자동_파기가_먼저_끝난_계정은_자격_증명_단계에서_미존재로_거부된다() {
        seed.user("gone@test.com", encodedPassword, "WITHDRAWN", NOW.minusDays(8));
        purgeService.purgeOne(seed.count("SELECT user_id FROM `user` WHERE email = 'gone@test.com'"), NOW.minusDays(7));

        assertThatThrownBy(() -> authService.reactivate(new ReactivateCommand("gone@test.com", PASSWORD)))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void 비밀번호가_틀리면_상태와_무관하게_InvalidCredentials이고_행은_변하지_않는다() {
        long userId = seed.user("grace@test.com", encodedPassword, "WITHDRAWN", NOW.minusDays(1));

        assertThatThrownBy(() -> authService.reactivate(new ReactivateCommand("grace@test.com", "wrong-password")))
                .isInstanceOf(InvalidCredentialsException.class);

        assertThat(seed.count("SELECT COUNT(*) FROM `user` WHERE user_id = ? AND status = 'WITHDRAWN'", userId)).isEqualTo(1);
    }

    @Test
    void 정지_계정은_철회할_수_없다() {
        long userId = seed.user("suspended@test.com", encodedPassword, "SUSPENDED", null);

        assertThatThrownBy(() -> authService.reactivate(new ReactivateCommand("suspended@test.com", PASSWORD)))
                .isInstanceOfSatisfying(AccountNotActiveException.class,
                        e -> assertThat(e.errorCode()).isEqualTo("ACCOUNT_SUSPENDED"));

        assertThat(seed.count("SELECT COUNT(*) FROM `user` WHERE user_id = ? AND status = 'SUSPENDED'", userId)).isEqualTo(1);
    }

    @Test
    void 이미_ACTIVE인_계정은_409_대상이다() {
        seed.user("active@test.com", encodedPassword, "ACTIVE", null);

        assertThatThrownBy(() -> authService.reactivate(new ReactivateCommand("active@test.com", PASSWORD)))
                .isInstanceOf(AccountNotWithdrawnException.class);
    }

    @Test
    void 탈퇴한_계정은_비밀번호가_맞아도_login은_ACCOUNT_WITHDRAWN으로_거부한다() {
        seed.user("withdrawn@test.com", encodedPassword, "WITHDRAWN", NOW.minusDays(1));

        assertThatThrownBy(() -> authService.login(new com.jiseong.homesense.auth.dto.LoginCommand("withdrawn@test.com", PASSWORD)))
                .isInstanceOfSatisfying(AccountNotActiveException.class,
                        e -> assertThat(e.errorCode()).isEqualTo("ACCOUNT_WITHDRAWN"));
    }

    /**
     * 탈퇴 직후(user:status TTL 30분 안) 철회하면 탈퇴가 남긴 WITHDRAWN 캐시 때문에 새 토큰까지 막혔다. 실제 필터 체인과 Redis로
     * 탈퇴 → 철회 → 인증 요청을 이어 확인한다. 철회가 캐시 삭제 이벤트를 내지 않으면 실패한다(변형 검증).
     */
    @Test
    void 탈퇴_직후_철회하면_새_토큰으로_인증_API를_바로_쓸_수_있다() throws Exception {
        long userId = seed.user("comeback@test.com", encodedPassword, "ACTIVE", null);
        String oldToken = login("comeback@test.com");
        expectMe(oldToken, 200);

        mockMvc.perform(delete("/api/users/me").header("Authorization", "Bearer " + oldToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk());
        // 탈퇴는 커밋 전에 WITHDRAWN을 쓰고 커밋 뒤 무효화한다 — 다음 요청이 DB(WITHDRAWN)를 읽어 다시 채운다.
        expectMe(oldToken, 401);
        assertThat(redis.opsForValue().get("user:status:" + userId)).isEqualTo("WITHDRAWN");

        String response = mockMvc.perform(post("/api/auth/reactivate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"comeback@test.com\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String newToken = JsonPath.read(response, "$.data.accessToken");

        // 철회 커밋 뒤 무효화됐고, 다음 요청이 DB(ACTIVE)를 읽어 다시 채운다.
        assertThat(redis.hasKey("user:status:" + userId)).isFalse();
        expectMe(newToken, 200);
        assertThat(redis.opsForValue().get("user:status:" + userId)).isEqualTo("ACTIVE");
        // 다시 로그인해도 된다.
        expectMe(login("comeback@test.com"), 200);
    }

    /**
     * 코드리뷰 P2(2026-12-08): 커밋 뒤 콜백은 커밋 순서대로 온다는 보장이 없다. 탈퇴 콜백이 철회의 콜백보다 늦게 와도 철회한 회원이
     * 막히지 않아야 한다. 콜백이 WITHDRAWN을 다시 쓰던 처음 구현에서는 마지막 요청이 401이었다.
     */
    @Test
    void 탈퇴의_커밋_뒤_콜백이_철회보다_늦게_와도_철회한_회원은_막히지_않는다() throws Exception {
        long userId = seed.user("late@test.com", encodedPassword, "ACTIVE", null);
        String oldToken = login("late@test.com");
        withdraw(oldToken);
        String newToken = reactivate("late@test.com");
        expectMe(newToken, 200);

        statusCacheListener.onStatusChanged(new UserStatusChangedEvent(userId)); // 늦게 도착한 탈퇴 콜백

        expectMe(newToken, 200);
        assertThat(redis.opsForValue().get("user:status:" + userId)).isEqualTo("ACTIVE");
    }

    /**
     * 캐시 미스 복구가 철회 커밋 전에 DB(WITHDRAWN)를 읽고, 철회의 무효화가 끝난 뒤에야 쓰려는 경우 — 세대가 바뀌어 거절돼야 한다.
     * 세대 확인을 빼고 SET NX만 하면 WITHDRAWN이 다시 써져 새 토큰이 막힌다(실제 Redis의 Lua 스크립트를 검증한다).
     */
    @Test
    void 철회_전에_DB를_읽은_캐시_미스_복구는_철회_뒤에_쓰지_못한다() throws Exception {
        long userId = seed.user("stale@test.com", encodedPassword, "ACTIVE", null);
        withdraw(login("stale@test.com"));
        redis.delete("user:status:" + userId); // 캐시 미스 상태(재시작 등)
        String generationBeforeRead = statusCache.generation(userId); // 복구가 DB를 읽기 전에 읽은 세대 — 이때 DB는 WITHDRAWN

        String newToken = reactivate("stale@test.com");
        boolean written = statusCache.setIfAbsentAtGeneration(userId, UserStatus.WITHDRAWN, generationBeforeRead);

        assertThat(written).isFalse();
        assertThat(redis.hasKey("user:status:" + userId)).isFalse();
        expectMe(newToken, 200);
    }

    @Test
    void 세대가_같으면_비어_있는_키만_채우고_있는_값은_덮지_않는다() {
        long userId = 999_001L;
        redis.delete(java.util.List.of("user:status:" + userId, "user:status:gen:" + userId));

        assertThat(statusCache.setIfAbsentAtGeneration(userId, UserStatus.ACTIVE, null)).isTrue();
        assertThat(statusCache.setIfAbsentAtGeneration(userId, UserStatus.WITHDRAWN, null)).isFalse();
        assertThat(redis.opsForValue().get("user:status:" + userId)).isEqualTo("ACTIVE");
        assertThat(redis.getExpire("user:status:" + userId)).isPositive();

        statusCache.invalidate(userId);
        assertThat(redis.hasKey("user:status:" + userId)).isFalse();
        assertThat(statusCache.generation(userId)).isEqualTo("1");
        assertThat(redis.getExpire("user:status:gen:" + userId)).isPositive();
        assertThat(statusCache.setIfAbsentAtGeneration(userId, UserStatus.ACTIVE, null)).isFalse(); // 세대가 바뀜
        assertThat(statusCache.setIfAbsentAtGeneration(userId, UserStatus.ACTIVE, "1")).isTrue();
    }

    private void withdraw(String token) throws Exception {
        mockMvc.perform(delete("/api/users/me").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk());
    }

    private String reactivate(String email) throws Exception {
        String response = mockMvc.perform(post("/api/auth/reactivate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.data.accessToken");
    }

    private String login(String email) throws Exception {
        String response = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(response, "$.data.accessToken");
    }

    private void expectMe(String token, int expectedStatus) throws Exception {
        mockMvc.perform(get("/api/users/me").header("Authorization", "Bearer " + token))
                .andExpect(status().is(expectedStatus));
    }
}
