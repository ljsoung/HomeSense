package com.jiseong.homesense.common.security;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.jiseong.homesense.user.entity.UserStatus;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 회원 상태 변경이 커밋된 뒤 {@code user:status:{userId}}를 DB와 맞춘다.
 *
 * <p><b>ACTIVE로 바뀌면 캐시를 지운다(쓰지 않는다).</b> 탈퇴 직후(캐시 TTL 30분 안) 철회하면 탈퇴가 남긴 WITHDRAWN이 캐시에
 * 남아, {@link UserStatusResolver}는 캐시 히트라 DB를 다시 보지 않고 새로 발급한 토큰까지 막았다. 커밋 뒤에 지우는 이유: 커밋
 * 전에 지우면 그 사이 다른 요청이 아직 커밋되지 않은 DB(WITHDRAWN)를 읽어 {@code setIfAbsent}로 다시 채울 수 있다. ACTIVE를
 * 직접 쓰지 않는 이유는 "COM-SEC-01/02 실시간 회원 상태 체크" 절의 비대칭과 같다 — 지우면 판단을 DB에 맡겨 다른 쓰기와 경합하지
 * 않는다.
 *
 * <p><b>WITHDRAWN 등 제한 상태는 커밋 뒤 한 번 더 쓴다.</b> 탈퇴는 커밋 전에도 캐시를 쓴다(Redis 실패 시 탈퇴 전체 롤백 —
 * UserService.withdraw). 그런데 이제 철회가 캐시를 지우므로, 철회 직후 같은 회원의 탈퇴가 겹치면 철회의 삭제가 탈퇴의 커밋 전
 * 쓰기를 지우고, 탈퇴 커밋 전에 DB(ACTIVE)를 읽은 요청이 ACTIVE를 채울 수 있다. 커밋 뒤 무조건 쓰기가 그 값을 덮는다.
 *
 * <p>실패는 흡수한다(WARN) — 상태 변경과 토큰 발급은 이미 커밋됐다. 이 경우 캐시가 TTL까지 이전 값일 수 있다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UserStatusCacheListener {

    private final UserStatusCacheService userStatusCacheService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onStatusChanged(UserStatusChangedEvent event) {
        try {
            if (event.status() == UserStatus.ACTIVE) {
                userStatusCacheService.evict(event.userId());
            } else {
                userStatusCacheService.setStatus(event.userId(), event.status());
            }
        } catch (RuntimeException e) {
            log.warn("COM-SEC-01 회원 상태 캐시 갱신 실패 — 캐시는 TTL까지 이전 값일 수 있다: userId={}, status={}, cause={}",
                    event.userId(), event.status(), e.getClass().getSimpleName());
        }
    }
}
