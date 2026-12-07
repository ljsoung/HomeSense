package com.jiseong.homesense.batch.notifier;

import java.time.LocalDateTime;

import com.jiseong.homesense.notification.entity.NotificationType;

/**
 * 이메일 발송 대기 알림 한 건과 받을 회원(BAT-MAIL-01). {@code emailAlert}는 그 알림의 대상(관심 매물·지역)에 걸린
 * 지금의 알림 설정 값이다 — 설정이 없으면(관심 해제로 함께 지워짐 등) false다.
 */
record PendingMailRow(
        long notificationId,
        long userId,
        String email,
        String userStatus,
        NotificationType notificationType,
        String title,
        String message,
        Long complexId,
        String legalDongCd,
        LocalDateTime createdAt,
        boolean emailAlert) {
}
