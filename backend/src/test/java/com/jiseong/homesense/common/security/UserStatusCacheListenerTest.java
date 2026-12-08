package com.jiseong.homesense.common.security;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;

import com.jiseong.homesense.user.entity.UserStatus;

@ExtendWith(MockitoExtension.class)
class UserStatusCacheListenerTest {

    @Mock
    private UserStatusCacheService userStatusCacheService;
    @InjectMocks
    private UserStatusCacheListener listener;

    @Test
    void ACTIVE로_바뀌면_캐시를_지우고_ACTIVE를_쓰지_않는다() {
        listener.onStatusChanged(new UserStatusChangedEvent(1L, UserStatus.ACTIVE));

        verify(userStatusCacheService).evict(1L);
        verify(userStatusCacheService, never()).setStatus(any(), any());
        verify(userStatusCacheService, never()).setIfAbsent(any(), any());
    }

    @Test
    void WITHDRAWN이면_그_값을_무조건_쓴다() {
        listener.onStatusChanged(new UserStatusChangedEvent(1L, UserStatus.WITHDRAWN));

        verify(userStatusCacheService).setStatus(1L, UserStatus.WITHDRAWN);
        verify(userStatusCacheService, never()).evict(any());
    }

    @Test
    void 캐시_장애는_흡수한다() {
        doThrow(new RedisConnectionFailureException("down")).when(userStatusCacheService).evict(1L);

        listener.onStatusChanged(new UserStatusChangedEvent(1L, UserStatus.ACTIVE));
    }
}
