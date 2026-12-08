package com.jiseong.homesense.common.security;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import com.jiseong.homesense.common.config.JwtProperties;
import com.jiseong.homesense.user.entity.UserStatus;

/**
 * COM-SEC-01/02 잔여 리스크 대응 — Redis 키 {@code user:status:{userId}}에 현재 계정 상태를 캐싱해
 * {@link JwtAuthenticationFilter}가 매 요청 DB를 재조회하지 않고도 탈퇴·정지 직후의 Access Token을
 * 사실상 즉시 무효화할 수 있게 한다(CLAUDE.md 인증 절 "알려진 잔여 리스크" 참고).
 *
 * <p>TTL은 Access Token 만료 시각과 정확히 같게 잡는다 — 캐시가 먼저 만료돼도 그 시점엔 Access
 * Token 자체도 이미 만료라 안전하고, 그보다 짧으면 정상 사용자도 만료 전에 캐시미스로
 * 미인증 처리되는 조용한 회귀가 생긴다.
 *
 * <p><b>세대(generation) 키 {@code user:status:gen:{userId}}(2026-12-08).</b> 상태 변경이 커밋되면 상태 키를 지우고 세대를 1 올린다
 * ({@link #invalidate}). 캐시 미스 복구는 DB를 읽기 <i>전에</i> 세대를 읽어 두고, 쓰는 순간 세대가 그대로일 때만 쓴다
 * ({@link #setIfAbsentAtGeneration}). 그래서 (1) 커밋 뒤 콜백이 커밋 순서와 다르게 도착해도 결과가 같고(지우기는 순서와 무관하다),
 * (2) 커밋 전 DB를 읽은 복구가 커밋 뒤에 늦게 써도 세대가 바뀌어 거절된다. 콜백에 상태 값을 실어 쓰면 늦게 도착한 탈퇴 콜백이 그 뒤의
 * 철회를 WITHDRAWN으로 되돌렸다(코드리뷰 P2).
 *
 * <p>Repository를 직접 의존하지 않는다 — 이 클래스는 Redis 캐시 하나만 다루고, 계정 상태를 DB에서
 * 읽어 캐시에 써넣는 책임은 각 쓰기 지점(AuthService/UserService)에 있다(계층 원칙).
 */
@Component
public class UserStatusCacheService {

    private static final String KEY_PREFIX = "user:status:";
    private static final String GENERATION_KEY_PREFIX = "user:status:gen:";

    /** 상태 키를 지우고 세대를 1 올린다(세대 키 TTL은 다시 건다). */
    private static final RedisScript<Long> INVALIDATE_SCRIPT = new DefaultRedisScript<>("""
            redis.call('DEL', KEYS[1])
            local generation = redis.call('INCR', KEYS[2])
            redis.call('PEXPIRE', KEYS[2], ARGV[1])
            return generation
            """, Long.class);

    /** 세대가 기대값(없으면 빈 문자열)과 같을 때만 SET NX. 썼으면 1, 아니면 0. */
    private static final RedisScript<Long> SET_IF_ABSENT_AT_GENERATION_SCRIPT = new DefaultRedisScript<>("""
            if (redis.call('GET', KEYS[2]) or '') ~= ARGV[2] then
              return 0
            end
            if redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3], 'NX') then
              return 1
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final Duration ttl;

    public UserStatusCacheService(StringRedisTemplate redisTemplate, JwtProperties jwtProperties) {
        this.redisTemplate = redisTemplate;
        this.ttl = Duration.ofMillis(jwtProperties.accessTokenValidity());
    }

    /**
     * 무조건 덮어쓴다 — 탈퇴처럼 행 잠금을 쥔 트랜잭션 안에서 더 제한적인 상태를 커밋 전에 바로 반영할 때만 쓴다
     * ({@code UserService.withdraw()} — Redis 실패면 탈퇴 전체가 롤백된다). 커밋 뒤 동기화는 {@link #invalidate}다.
     */
    public void setStatus(Long userId, UserStatus status) {
        redisTemplate.opsForValue().set(key(userId), status.name(), ttl);
    }

    /**
     * 상태 변경이 커밋된 뒤 부른다 — 상태 키를 지우고 세대를 올린다. 다음 확인은 캐시 미스라 DB를 다시 읽고, 그 전에 DB를 읽은 복구는
     * 세대가 달라 쓰지 못한다. 상태 값을 쓰지 않으므로 여러 변경의 콜백이 어떤 순서로 와도 같은 결과다.
     */
    public void invalidate(Long userId) {
        redisTemplate.execute(INVALIDATE_SCRIPT, List.of(key(userId), generationKey(userId)), String.valueOf(ttl.toMillis()));
    }

    /** 지금 세대. 한 번도 무효화되지 않았거나 만료됐으면 null. 캐시 미스 복구가 DB를 읽기 전에 부른다. */
    public String generation(Long userId) {
        return redisTemplate.opsForValue().get(generationKey(userId));
    }

    /**
     * 세대가 {@code expectedGeneration}(DB를 읽기 전에 {@link #generation}으로 읽은 값)과 같고 상태 키가 없을 때만 쓴다 —
     * {@link UserStatusResolver}의 캐시 미스 복구 전용. 세대가 바뀌었다면 그 사이 상태 변경이 커밋된 것이라 읽어 둔 DB 값이 낡았을 수
     * 있다. 키가 이미 있으면(탈퇴의 커밋 전 쓰기 등) 덮어쓰지 않는다.
     *
     * @return 썼으면 true
     */
    public boolean setIfAbsentAtGeneration(Long userId, UserStatus status, String expectedGeneration) {
        Long written = redisTemplate.execute(SET_IF_ABSENT_AT_GENERATION_SCRIPT,
                List.of(key(userId), generationKey(userId)),
                status.name(), expectedGeneration == null ? "" : expectedGeneration, String.valueOf(ttl.toMillis()));
        return written != null && written == 1L;
    }

    /**
     * 캐시 미스는 empty로 표현한다 — 호출부({@link UserStatusResolver})가 DB에서 다시 읽는다.
     */
    public Optional<UserStatus> getStatus(Long userId) {
        String value = redisTemplate.opsForValue().get(key(userId));
        return Optional.ofNullable(value).map(UserStatus::valueOf);
    }

    private String key(Long userId) {
        return KEY_PREFIX + userId;
    }

    private String generationKey(Long userId) {
        return GENERATION_KEY_PREFIX + userId;
    }
}
