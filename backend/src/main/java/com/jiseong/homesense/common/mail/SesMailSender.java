package com.jiseong.homesense.common.mail;

import org.springframework.stereotype.Component;

import com.jiseong.homesense.common.config.AwsSesProperties;

import lombok.RequiredArgsConstructor;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.ses.SesClient;
import software.amazon.awssdk.services.ses.model.Body;
import software.amazon.awssdk.services.ses.model.Content;
import software.amazon.awssdk.services.ses.model.Destination;
import software.amazon.awssdk.services.ses.model.Message;
import software.amazon.awssdk.services.ses.model.SendEmailRequest;

/**
 * {@link MailSender}의 AWS SES 구현체. 이 계정은 아직 SES 프로덕션 액세스가 승인되지 않은 샌드박스
 * 상태라(검증된 수신자에게만 실제 발송 가능) SES가 요청을 거부하는 일이 흔할 수 있다.
 *
 * <p>SES·SDK 예외는 {@link MailSendException}으로 감싸 던진다(원래 예외는 cause) — 호출자가 AWS SDK 타입을 몰라도
 * 다시 보낼지 판단할 수 있게 재시도 가능 여부를 함께 싣는다: 네트워크·타임아웃({@link SdkClientException}), 발송 한도 초과
 * (throttling), 5xx는 재시도 가능, 그 밖의 서비스 오류(검증되지 않은 주소·수신 거부·권한 등 4xx)는 재시도해도 같으므로 불가.
 * 어떻게 처리할지는 호출자의 책임이다 — {@link com.jiseong.homesense.auth.service.PasswordResetNotifier}는 예외를 삼키고
 * 감사 로그만 남기고, BAT-MAIL-01은 재시도 가능할 때만 다시 보낸다.
 */
@Component
@RequiredArgsConstructor
public class SesMailSender implements MailSender {

    private static final String CHARSET = "UTF-8";

    private final SesClient sesClient;
    private final AwsSesProperties awsSesProperties;

    @Override
    public void send(String to, String subject, String htmlBody) {
        SendEmailRequest request = SendEmailRequest.builder()
                .source(awsSesProperties.senderAddress())
                .destination(Destination.builder().toAddresses(to).build())
                .message(Message.builder()
                        .subject(Content.builder().data(subject).charset(CHARSET).build())
                        .body(Body.builder()
                                .html(Content.builder().data(htmlBody).charset(CHARSET).build())
                                .build())
                        .build())
                .build();
        try {
            sesClient.sendEmail(request);
        } catch (SdkException e) {
            throw new MailSendException("SES 발송 실패: " + e.getClass().getSimpleName(), isRetryable(e), e);
        }
    }

    static boolean isRetryable(SdkException e) {
        if (e instanceof SdkClientException) {
            return true;
        }
        if (e instanceof AwsServiceException service) {
            return service.isThrottlingException() || service.statusCode() >= 500;
        }
        return false;
    }
}
