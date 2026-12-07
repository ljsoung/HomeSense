package com.jiseong.homesense.common.mail;

/**
 * {@link MailSender#send} 실패. {@code retryable}은 같은 메일을 잠시 뒤 다시 보내면 성공할 수 있는지다 — 네트워크 오류·
 * 발송 한도 초과(throttling)·서버 오류(5xx)는 true, 수신 거부·검증되지 않은 주소·권한 오류 같은 요청 자체의 문제(4xx)는
 * false. 재시도 여부는 호출자가 정한다(BAT-MAIL-01은 true일 때만 다시 보낸다, AUTH-03 비밀번호 재설정은 다시 보내지 않는다).
 */
public class MailSendException extends RuntimeException {

    private final boolean retryable;

    public MailSendException(String message, boolean retryable, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
