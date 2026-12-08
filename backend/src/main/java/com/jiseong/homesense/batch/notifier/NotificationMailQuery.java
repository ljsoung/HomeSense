package com.jiseong.homesense.batch.notifier;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.jiseong.homesense.notification.entity.MailStatus;
import com.jiseong.homesense.notification.entity.NotificationType;

import lombok.RequiredArgsConstructor;

/**
 * BAT-MAIL-01 전용 쿼리. 알림 ⨝ 회원 ⨝ 관심 매물/지역 ⨝ 알림 설정의 교차 조회라 BAT-NTF-01의 {@link WatchConditionQuery}와
 * 같이 batch.notifier가 소유한다(CLAUDE.md "도메인 간 접근" 표).
 *
 * <p>알림에는 설정 ID가 없어, 이메일 수신 여부는 알림의 딥링크 필드로 그 대상의 설정을 다시 찾는다(BAT-NTF-01 D7) — 관심
 * 매물 알림은 (회원, complex_id) → favorite_property, 관심 지역 알림은 complex_id 없이 (회원, legal_dong_cd) →
 * favorite_region. 두 쪽 모두 (회원, 대상) UNIQUE라 많아야 한 행이 붙는다. 발송 시점의 설정을 쓰므로, 알림이 생긴 뒤
 * 이메일을 끄면 그 알림은 보내지 않는다.
 *
 * <p>상태 갱신은 모두 {@code mail_status = 'PENDING'} 조건부라, 다른 실행이 먼저 처리한 알림을 덮지 않는다.
 */
@Component
@RequiredArgsConstructor
class NotificationMailQuery {

    private final NamedParameterJdbcTemplate jdbc;

    /** 발송 기한이 지난 대기 알림을 SKIPPED로 정리한다. */
    int skipExpired(LocalDateTime cutoff) {
        return jdbc.update("""
                UPDATE notification SET mail_status = 'SKIPPED'
                WHERE mail_status = 'PENDING' AND created_at < :cutoff
                """, new MapSqlParameterSource("cutoff", cutoff));
    }

    /** 기한 안의 대기 알림이 있는 회원 ID(오름차순, keyset). */
    List<Long> findPendingUserIds(LocalDateTime cutoff, long afterUserId, int limit) {
        return jdbc.queryForList("""
                SELECT DISTINCT n.user_id FROM notification n
                WHERE n.mail_status = 'PENDING' AND n.created_at >= :cutoff AND n.user_id > :after
                ORDER BY n.user_id
                LIMIT :limit
                """, new MapSqlParameterSource()
                .addValue("cutoff", cutoff)
                .addValue("after", afterUserId)
                .addValue("limit", limit), Long.class);
    }

    /** 그 회원들의 기한 안 대기 알림(회원·알림 ID 순). */
    List<PendingMailRow> findPendingRows(Collection<Long> userIds, LocalDateTime cutoff) {
        if (userIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT n.notification_id, n.user_id, u.email, u.status, n.notification_type, n.title, n.message,
                       n.complex_id, n.legal_dong_cd, n.created_at,
                       COALESCE(sp.email_alert_yn, sr.email_alert_yn, FALSE) AS email_alert
                FROM notification n
                JOIN user u ON u.user_id = n.user_id
                LEFT JOIN favorite_property fp
                       ON n.complex_id IS NOT NULL AND fp.user_id = n.user_id AND fp.complex_id = n.complex_id
                LEFT JOIN notification_setting sp ON sp.favorite_property_id = fp.favorite_property_id
                LEFT JOIN favorite_region fr
                       ON n.complex_id IS NULL AND fr.user_id = n.user_id AND fr.legal_dong_cd = n.legal_dong_cd
                LEFT JOIN notification_setting sr ON sr.favorite_region_id = fr.favorite_region_id
                WHERE n.user_id IN (:userIds) AND n.mail_status = 'PENDING' AND n.created_at >= :cutoff
                ORDER BY n.user_id, n.notification_id
                """, new MapSqlParameterSource()
                .addValue("userIds", userIds)
                .addValue("cutoff", cutoff), (rs, i) -> new PendingMailRow(
                rs.getLong("notification_id"),
                rs.getLong("user_id"),
                rs.getString("email"),
                rs.getString("status"),
                NotificationType.valueOf(rs.getString("notification_type")),
                rs.getString("title"),
                rs.getString("message"),
                rs.getObject("complex_id") == null ? null : rs.getLong("complex_id"),
                rs.getString("legal_dong_cd"),
                rs.getObject("created_at", LocalDateTime.class),
                rs.getBoolean("email_alert")));
    }

    /** 대기 중인 것만 상태를 바꾼다. {@code sentAt}은 SENT일 때만 넘긴다(그 밖에는 null). */
    int markStatus(Collection<Long> notificationIds, MailStatus status, LocalDateTime sentAt) {
        if (notificationIds.isEmpty()) {
            return 0;
        }
        return jdbc.update("""
                UPDATE notification SET mail_status = :status, sent_at = :sentAt
                WHERE notification_id IN (:ids) AND mail_status = 'PENDING'
                """, new MapSqlParameterSource()
                .addValue("status", status.name())
                .addValue("sentAt", sentAt)
                .addValue("ids", notificationIds));
    }

    /** dry-run용 — 기한 안 대기 알림 수와 기한이 지나 정리될 알림 수. */
    long countPending(LocalDateTime cutoff, boolean expired) {
        String condition = expired ? "created_at < :cutoff" : "created_at >= :cutoff";
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE mail_status = 'PENDING' AND " + condition,
                new MapSqlParameterSource("cutoff", cutoff), Long.class);
        return count == null ? 0 : count;
    }
}
