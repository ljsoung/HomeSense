package com.jiseong.homesense.batch.notifier;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.jiseong.homesense.batch.notifier.NotificationMailComposer.MailContent;
import com.jiseong.homesense.common.config.FrontendProperties;
import com.jiseong.homesense.common.config.NotificationMailProperties;
import com.jiseong.homesense.notification.entity.NotificationType;

class NotificationMailComposerTest {

    private static final String BASE = "https://hmss.site";
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 7, 3, 10, 0);

    private final NotificationMailComposer composer = new NotificationMailComposer(
            new FrontendProperties(BASE), properties(2));

    @Test
    void 제목에_알림_수를_넣고_항목마다_제목_메시지_시각을_넣는다() {
        MailContent mail = composer.compose(List.of(
                row(1L, "숭인 힐스테이트 신규 실거래 2건", "2026.12.01 계약 · 전용 84.9㎡", 10L, null)));

        assertThat(mail.subject()).isEqualTo("[HomeSense] 관심 매물·지역 알림 1건");
        assertThat(mail.htmlBody())
                .contains("숭인 힐스테이트 신규 실거래 2건")
                .contains("2026.12.01 계약 · 전용 84.9㎡")
                .contains("2026.12.07 03:10")
                .contains(BASE + "/notifications\"")
                .contains(BASE + "/notifications/settings\"");
    }

    @Test
    void 링크는_단지_지역_이력_순으로_고른다() {
        assertThat(NotificationMailComposer.linkFor(BASE, row(1L, "t", null, 10L, "1111017400")))
                .isEqualTo(BASE + "/complexes/10");
        assertThat(NotificationMailComposer.linkFor(BASE, row(2L, "t", null, null, "1111017400")))
                .isEqualTo(BASE + "/search?regionCode=1111017400");
        assertThat(NotificationMailComposer.linkFor(BASE, row(3L, "t", null, null, null)))
                .isEqualTo(BASE + "/notifications");
    }

    @Test
    void 데이터에서_온_문구는_HTML_이스케이프한다() {
        MailContent mail = composer.compose(List.of(row(1L, "<script>alert(1)</script> & 단지", "\"따옴표\"", 10L, null)));

        assertThat(mail.htmlBody())
                .doesNotContain("<script>")
                .contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; 단지")
                .contains("&quot;따옴표&quot;");
    }

    @Test
    void 메시지가_없으면_그_줄을_넣지_않는다() {
        MailContent mail = composer.compose(List.of(row(1L, "제목만", null, 10L, null)));

        assertThat(mail.htmlBody()).doesNotContain("null");
    }

    @Test
    void 나열_상한을_넘으면_외_N건으로_안내하고_제목은_전체_수다() {
        List<PendingMailRow> rows = new ArrayList<>();
        for (long i = 1; i <= 5; i++) {
            rows.add(row(i, "알림 " + i, null, i, null));
        }

        MailContent mail = composer.compose(rows);

        assertThat(mail.subject()).isEqualTo("[HomeSense] 관심 매물·지역 알림 5건");
        assertThat(mail.htmlBody()).contains("알림 1").contains("알림 2").doesNotContain("알림 3")
                .contains("외 3건은 알림 이력에서 확인할 수 있습니다.");
    }

    private static PendingMailRow row(long id, String title, String message, Long complexId, String legalDongCd) {
        return new PendingMailRow(id, 1L, "a@test.com", "ACTIVE", NotificationType.NEW_TRADE, title, message,
                complexId, legalDongCd, AT, true);
    }

    static NotificationMailProperties properties(int maxItemsPerMail) {
        return new NotificationMailProperties(true, "0 0 8 * * *", 48, 2, 0, 0, 3, maxItemsPerMail, 100, 120);
    }
}
