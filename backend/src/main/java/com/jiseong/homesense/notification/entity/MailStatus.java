package com.jiseong.homesense.notification.entity;

/**
 * 알림 한 건의 이메일 처리 상태(BAT-MAIL-01). 발송 대기열은 {@link #PENDING}이다.
 *
 * <ul>
 *   <li>{@link #SENT}: 이메일을 보냈다({@code sent_at}에 보낸 시각).</li>
 *   <li>{@link #SKIPPED}: 보내지 않기로 했다 — 이메일 알림 꺼짐·설정 없음, 회원이 ACTIVE가 아님, 발송 기한(생성 후 48시간) 지남.</li>
 *   <li>{@link #FAILED}: 재시도까지 실패했다. 다시 보내지 않는다.</li>
 * </ul>
 * 어느 상태든 알림 자체는 MY-04 이력에 그대로 보인다.
 */
public enum MailStatus {
    PENDING,
    SENT,
    SKIPPED,
    FAILED
}
