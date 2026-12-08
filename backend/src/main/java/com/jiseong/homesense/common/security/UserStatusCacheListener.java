package com.jiseong.homesense.common.security;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 회원 상태 변경이 커밋된 뒤 {@code user:status:{userId}}를 무효화한다(키 삭제 + 세대 증가 — {@link UserStatusCacheService#invalidate}).
 *
 * <p><b>상태 값을 쓰지 않고 지우기만 한다.</b> 커밋 뒤 콜백은 행 잠금이 풀린 뒤라 커밋 순서대로 온다는 보장이 없다. 처음엔 탈퇴 콜백이
 * WITHDRAWN을 다시 썼는데, 그 콜백이 늦어지면 뒤이은 철회의 삭제가 끝난 다음에 WITHDRAWN을 되살려 철회한 회원의 새 토큰이 TTL까지
 * 막혔다(코드리뷰 P2). 지우기는 순서와 무관해 판단이 항상 DB로 돌아가고, 세대 증가가 커밋 전에 DB를 읽은 캐시 미스 복구의 늦은
 * 쓰기를 막는다({@link UserStatusResolver}).
 *
 * <p>커밋 전에 지우지 않는 이유: 그 사이 다른 요청이 아직 커밋되지 않은 DB를 읽어 다시 채울 수 있다(세대도 이미 올라간 뒤라 막지 못한다).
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
            userStatusCacheService.invalidate(event.userId());
        } catch (RuntimeException e) {
            log.warn("COM-SEC-01 회원 상태 캐시 무효화 실패 — 캐시는 TTL까지 이전 값일 수 있다: userId={}, cause={}",
                    event.userId(), e.getClass().getSimpleName());
        }
    }
}
