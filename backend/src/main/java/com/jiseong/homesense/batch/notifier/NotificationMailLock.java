package com.jiseong.homesense.batch.notifier;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;

/**
 * BAT-MAIL-01 실행 잠금(Redis {@value #KEY}). 정기 스케줄러와 수동 러너(별도 JVM), 또는 여러 인스턴스가 동시에 돌면 같은 대기
 * 알림을 둘 다 읽어 같은 메일을 두 번 보낸다 — 상태 갱신은 조건부라 DB는 맞아도 메일은 이미 나간 뒤다. 그래서 실행 전체를
 * 하나로 직렬화한다.
 *
 * <p>잠금 값은 실행마다 새 토큰이고, 풀 때는 내 토큰일 때만 지운다(Lua 한 번) — TTL이 지나 다른 실행이 잡은 잠금을 지우지 않게.
 * 실행이 TTL보다 길어질 수 있으므로(초당 1통이면 약 7,200통이 120분) 처리기가 메일마다 {@link #renew}로 연장하고, 잃었으면 멈춘다.
 * Redis를 쓸 수 없으면 예외가 나 그 실행은 아무것도 보내지 않는다(중복 발송보다 늦게 보내는 쪽이 낫다).
 */
@Component
@RequiredArgsConstructor
class NotificationMailLock {

    static final String KEY = "notification-mail:lock";

    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private static final DefaultRedisScript<Long> RENEW = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redis;

    /** 잡으면 토큰, 이미 다른 실행이 잡고 있으면 빈 값. */
    Optional<String> tryAcquire(Duration ttl) {
        String token = UUID.randomUUID().toString();
        Boolean acquired = redis.opsForValue().setIfAbsent(KEY, token, ttl);
        return Boolean.TRUE.equals(acquired) ? Optional.of(token) : Optional.empty();
    }

    /**
     * 잠금이 아직 내 토큰이면 만료를 {@code ttl}로 다시 늘리고 true, 이미 만료됐거나 다른 실행이 잡았으면 false(Lua 한 번 —
     * 확인과 연장 사이에 남이 끼어들지 못한다). 처리기는 메일을 보내기 직전마다 부르고, false면 더 보내지 않는다.
     */
    boolean renew(String token, Duration ttl) {
        Long renewed = redis.execute(RENEW, List.of(KEY), token, String.valueOf(ttl.toMillis()));
        return renewed != null && renewed == 1L;
    }

    void release(String token) {
        redis.execute(RELEASE, List.of(KEY), token);
    }
}
