package com.jiseong.homesense.batch.notifier;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.format.DateTimeFormatter;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import com.jiseong.homesense.common.config.FrontendProperties;
import com.jiseong.homesense.common.config.NotificationMailProperties;

import lombok.RequiredArgsConstructor;

/**
 * 회원 한 명의 대기 알림을 메일 한 통으로 만든다(BAT-MAIL-01). 알림 문구는 BAT-NTF-01이 만든 title·message를 그대로 쓴다
 * (설계서 4.10절 "notification.message를 템플릿 소스로") — 유형별 문구가 이미 title에 들어 있어 유형별 템플릿을 따로 두지 않는다.
 *
 * <p>항목 링크는 MY-04와 같은 규칙이다(CLAUDE.md "SCR-MY-04" D1): complexId가 있으면 단지 상세, 없고 legalDongCd가 있으면
 * 그 지역 검색, 둘 다 없으면 알림 이력. 알림·단지 이름은 데이터에서 오므로 모두 HTML 이스케이프한다.
 */
@Component
@RequiredArgsConstructor
class NotificationMailComposer {

    private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm");

    private final FrontendProperties frontendProperties;
    private final NotificationMailProperties properties;

    record MailContent(String subject, String htmlBody) {
    }

    MailContent compose(List<PendingMailRow> rows) {
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("보낼 알림이 없습니다.");
        }
        String base = frontendProperties.baseUrl();
        int total = rows.size();
        List<PendingMailRow> shown = rows.subList(0, Math.min(total, properties.maxItemsPerMail()));

        StringBuilder html = new StringBuilder();
        html.append("<div style=\"font-family:sans-serif;font-size:14px;line-height:1.6;color:#1e2939;max-width:560px\">");
        html.append("<p>안녕하세요, HomeSense입니다.</p>");
        html.append("<p>관심 등록한 매물·지역에 새 알림이 <strong>").append(total).append("건</strong> 있습니다.</p>");
        html.append("<ul style=\"padding-left:18px\">");
        for (PendingMailRow row : shown) {
            html.append("<li style=\"margin-bottom:12px\">");
            html.append("<a href=\"").append(escape(linkFor(base, row))).append("\" style=\"color:#0f5c54\"><strong>")
                    .append(escape(row.title())).append("</strong></a>");
            if (row.message() != null && !row.message().isBlank()) {
                html.append("<br>").append(escape(row.message()));
            }
            html.append("<br><span style=\"color:#6a7282;font-size:12px\">").append(row.createdAt().format(AT))
                    .append("</span></li>");
        }
        html.append("</ul>");
        if (total > shown.size()) {
            html.append("<p>외 ").append(total - shown.size()).append("건은 알림 이력에서 확인할 수 있습니다.</p>");
        }
        html.append("<p><a href=\"").append(escape(base + "/notifications")).append("\" style=\"color:#0f5c54\">알림 이력 보기</a>")
                .append(" · <a href=\"").append(escape(base + "/notifications/settings"))
                .append("\" style=\"color:#0f5c54\">알림 설정 변경</a></p>");
        html.append("<p style=\"color:#6a7282;font-size:12px\">이메일 알림을 그만 받으려면 알림 설정에서 대상별 이메일 알림을 끄세요. ")
                .append("이 메일은 발신 전용입니다.</p>");
        html.append("</div>");

        return new MailContent("[HomeSense] 관심 매물·지역 알림 " + total + "건", html.toString());
    }

    static String linkFor(String base, PendingMailRow row) {
        if (row.complexId() != null) {
            return base + "/complexes/" + row.complexId();
        }
        if (row.legalDongCd() != null) {
            return base + "/search?regionCode=" + URLEncoder.encode(row.legalDongCd(), StandardCharsets.UTF_8);
        }
        return base + "/notifications";
    }

    private static String escape(String text) {
        return HtmlUtils.htmlEscape(text, StandardCharsets.UTF_8.name());
    }
}
