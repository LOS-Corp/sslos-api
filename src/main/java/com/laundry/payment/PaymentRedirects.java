package com.laundry.payment;

import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Trang mà SePay / payOS chuyển về sau khi khách trả xong, gặp lỗi hoặc bấm Huỷ (UAT B8c).
 *
 * <p>Mặc định là trang /payment/* của web khách (cấu hình PAYOS_* / SEPAY_*). Phiếu do kiosk tạo hiển thị trang thanh toán
 * trong khung nhúng của kiosk; web khách cấm bị nhúng nên khung thành trắng và kiosk không biết khách đã huỷ. Vì vậy phiếu
 * kiosk dùng trang {@code <KIOSK_WEB_URL>/pay-done.html?status=…} của chính kiosk: trang này hiện được trong khung và báo
 * cho màn kiosk. Chưa cấu hình KIOSK_WEB_URL thì giữ địa chỉ mặc định.
 */
@Component
public class PaymentRedirects {

    private final String kioskUrl;

    public PaymentRedirects(@Value("${app.kiosk-web-url:}") String kioskUrl) {
        this.kioskUrl = kioskUrl == null ? "" : kioskUrl.trim().replaceAll("/+$", "");
    }

    /** Địa chỉ riêng cho phiếu này, hoặc null để dùng địa chỉ mặc định của cổng. */
    public Urls forIntent(PaymentIntent intent) {
        if (intent == null || intent.getKioskId() == null || kioskUrl.isEmpty()) return null;
        String page = kioskUrl + "/pay-done.html?status=";
        return new Urls(page + "success", page + "error", page + "cancel");
    }

    @Getter
    public static final class Urls {
        private final String success;
        private final String error;
        private final String cancel;

        public Urls(String success, String error, String cancel) {
            this.success = success;
            this.error = error;
            this.cancel = cancel;
        }
    }
}
