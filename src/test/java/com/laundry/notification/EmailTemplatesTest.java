package com.laundry.notification;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class EmailTemplatesTest {

    static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    @Test
    void passwordResetHasButtonExpiryAndPlainTextVersion() {
        EmailContent e = EmailTemplates.passwordReset("Khánh Duy", "http://localhost:5173/reset-password?token=abc",
                Instant.parse("2026-12-05T07:35:00Z"), VN);
        assertThat(e.getSubject()).isEqualTo("LaundryOS - Đặt lại mật khẩu");
        assertThat(e.getHtml())
                .contains("Chào Khánh Duy,")
                .contains("href=\"http://localhost:5173/reset-password?token=abc\"")
                .contains("Đặt mật khẩu mới")
                .contains("hết hạn lúc 14:35, 05/12/2026");
        assertThat(e.getText())
                .contains("http://localhost:5173/reset-password?token=abc")
                .contains("14:35, 05/12/2026")
                .doesNotContain("<");
    }

    @Test
    void userTextIsEscaped() {
        EmailContent e = EmailTemplates.notification("<b>An</b>", "Máy đã xong", "Lấy đồ \"ngay\" & về",
                "Xem đơn", "http://x/orders?a=1&b=2");
        assertThat(e.getHtml())
                .contains("Chào &lt;b&gt;An&lt;/b&gt;,")
                .contains("Lấy đồ &quot;ngay&quot; &amp; về")
                .contains("href=\"http://x/orders?a=1&amp;b=2\"")
                .doesNotContain("<b>An</b>");
    }

    @Test
    void notificationWithoutLinkHasNoButton() {
        EmailContent e = EmailTemplates.notification("An", "Máy đã xong", "Mời bạn lấy đồ", "Xem đơn", null);
        assertThat(e.getHtml()).doesNotContain("lo-button\" href");
        assertThat(e.getText()).doesNotContain("Xem đơn:");
    }
}
