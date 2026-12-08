package com.jiseong.homesense.common.security;

import com.jiseong.homesense.user.entity.UserStatus;

/**
 * 회원 상태를 바꾼 트랜잭션이 발행한다. {@link UserStatusCacheListener}가 커밋 뒤 {@code user:status} 캐시를 맞춘다.
 *
 * @param status 커밋된 새 상태. ACTIVE면 캐시를 지우고(다음 요청이 DB에서 다시 채운다), 그 밖의 상태면 그 값을 쓴다.
 */
public record UserStatusChangedEvent(Long userId, UserStatus status) {
}
