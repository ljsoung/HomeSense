package com.jiseong.homesense.common.security;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;

@ExtendWith(MockitoExtension.class)
class UserStatusCacheListenerTest {

    @Mock
    private UserStatusCacheService userStatusCacheService;
    @InjectMocks
    private UserStatusCacheListener listener;

    @Test
    void 커밋된_상태_변경은_값을_쓰지_않고_무효화만_한다() {
        listener.onStatusChanged(new UserStatusChangedEvent(1L));

        verify(userStatusCacheService).invalidate(1L);
        verify(userStatusCacheService, never()).setStatus(anyLong(), any());
        verify(userStatusCacheService, never()).setIfAbsentAtGeneration(anyLong(), any(), any());
    }

    @Test
    void 캐시_장애는_흡수한다() {
        doThrow(new RedisConnectionFailureException("down")).when(userStatusCacheService).invalidate(1L);

        listener.onStatusChanged(new UserStatusChangedEvent(1L));
    }
}
