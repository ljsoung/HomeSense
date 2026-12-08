package com.jiseong.homesense.common.security;

/**
 * 회원 상태를 바꾼 트랜잭션이 발행한다. {@link UserStatusCacheListener}가 커밋 뒤 {@code user:status} 캐시를 무효화한다.
 * 새 상태 값은 싣지 않는다 — 커밋 뒤 콜백은 커밋 순서대로 온다는 보장이 없어, 값을 쓰면 늦게 온 콜백이 더 새로운 상태를 덮는다.
 */
public record UserStatusChangedEvent(Long userId) {
}
