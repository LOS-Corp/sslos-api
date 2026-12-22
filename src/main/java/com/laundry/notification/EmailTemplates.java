package com.laundry.notification;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Mẫu email của LaundryOS. HTML viết theo kiểu email (Gmail, Outlook, ứng dụng thư điện thoại): bảng lồng nhau, CSS
 * inline, rộng tối đa 560px, font hệ thống (ứng dụng thư không tải web font). Màu lấy từ web khách để email và web là
 * một nhận diện; dấu nhận diện là cửa lồng giặt tròn cạnh chữ LaundryOS. Mọi chữ đưa vào đều được escape.
 */
public final class EmailTemplates {

    static final String BRAND = "LaundryOS";

    private static final String FONT = "'Segoe UI',Roboto,'Helvetica Neue',Arial,sans-serif";
    private static final String PAGE = "#eef2f7";
    private static final String INK = "#0f172a";
    private static final String TEXT = "#334155";
    private static final String MUTED = "#64748b";
    private static final String PRIMARY = "#1d4ed8";
    private static final String PRIMARY_SOFT = "#eff4ff";
    private static final String BORDER = "#e2e8f0";
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("HH:mm, dd/MM/yyyy");

    private static final String TICKET_HELP = "Không quét được? Nhập mã đơn và 4 số cuối điện thoại tại kiosk."
            + " Không chia sẻ vé này cho người khác.";

    private EmailTemplates() {
    }

    /** Email đặt lại mật khẩu: một nút, giờ hết hạn cụ thể, liên kết dự phòng và lời nhắn khi không phải chính chủ. */
    public static EmailContent passwordReset(String name, String url, Instant expiresAt, ZoneId zone) {
        String until = WHEN.withZone(zone).format(expiresAt);
        String text = "Chào " + name + ",\n\n"
                + "Bạn vừa yêu cầu đặt lại mật khẩu tài khoản LaundryOS. Mở liên kết sau để đặt mật khẩu mới"
                + " (dùng được một lần, hết hạn lúc " + until + "):\n" + url
                + "\n\nKhông phải bạn yêu cầu? Bỏ qua email này, mật khẩu hiện tại vẫn giữ nguyên.";
        StringBuilder b = new StringBuilder();
        paragraph(b, "Chào " + esc(name) + ",");
        paragraph(b, "Bạn vừa yêu cầu đặt lại mật khẩu tài khoản LaundryOS. Bấm nút dưới đây để đặt mật khẩu mới.");
        button(b, "Đặt mật khẩu mới", url);
        small(b, "Liên kết dùng được một lần, hết hạn lúc " + esc(until) + ".");
        fallbackLink(b, url);
        note(b, "Không phải bạn yêu cầu? Bỏ qua email này, mật khẩu hiện tại vẫn giữ nguyên.");
        String html = layout("Liên kết đặt mật khẩu mới, dùng được tới " + until + ".", "Đặt lại mật khẩu", b.toString());
        return new EmailContent(BRAND + " - Đặt lại mật khẩu", text, html);
    }

    /** Email xác thực khi khách tự đăng ký: chưa bấm nút thì chưa đăng nhập được. */
    public static EmailContent verifyEmail(String name, String url, Instant expiresAt, ZoneId zone) {
        String until = WHEN.withZone(zone).format(expiresAt);
        String text = "Chào " + name + ",\n\n"
                + "Cảm ơn bạn đã đăng ký LaundryOS. Mở liên kết sau để xác thực email, sau đó đăng nhập để đặt máy"
                + " (hết hạn lúc " + until + "):\n" + url
                + "\n\nKhông phải bạn đăng ký? Bỏ qua email này, tài khoản sẽ không dùng được.";
        StringBuilder b = new StringBuilder();
        paragraph(b, "Chào " + esc(name) + ",");
        paragraph(b, "Cảm ơn bạn đã đăng ký LaundryOS. Bấm nút dưới đây để xác thực email, sau đó đăng nhập để đặt máy.");
        button(b, "Xác thực email", url);
        small(b, "Liên kết hết hạn lúc " + esc(until) + ". Hết hạn thì đăng nhập lại, hệ thống sẽ gửi liên kết mới.");
        fallbackLink(b, url);
        note(b, "Không phải bạn đăng ký? Bỏ qua email này, tài khoản sẽ không dùng được.");
        String html = layout("Bấm để xác thực email, dùng được tới " + until + ".", "Xác thực email", b.toString());
        return new EmailContent(BRAND + " - Xác thực email", text, html);
    }

    /** Email báo đã xóa tài khoản, gửi tới địa chỉ cũ ngay sau khi xóa. */
    public static EmailContent accountDeleted(String name, Instant at, ZoneId zone) {
        String when = WHEN.withZone(zone).format(at);
        String done = "Tài khoản LaundryOS của bạn đã được xóa lúc " + when + ".";
        String kept = "Tên, email và số điện thoại của bạn không còn gắn với tài khoản này. Cửa hàng vẫn giữ đơn và thanh toán"
                + " để đối soát, gồm cả thông tin chuyển khoản ngân hàng của giao dịch đã thực hiện.";
        String again = "Muốn dùng lại, bạn đăng ký tài khoản mới bằng email này.";
        String text = "Chào " + name + ",\n\n" + done + " " + kept + "\n\n" + again;
        StringBuilder b = new StringBuilder();
        paragraph(b, "Chào " + esc(name) + ",");
        paragraph(b, esc(done));
        paragraph(b, esc(kept));
        note(b, again);
        return new EmailContent(BRAND + " - Đã xóa tài khoản", text, layout(done, "Đã xóa tài khoản", b.toString()));
    }

    /**
     * Trang web đơn giản cùng nhận diện với email (vd kết quả bấm liên kết xác thực). {@code actionUrl} null thì không
     * có nút.
     */
    public static String page(String headline, String message, String actionLabel, String actionUrl) {
        StringBuilder b = new StringBuilder();
        paragraph(b, esc(message));
        if (actionUrl != null) {
            button(b, actionLabel, actionUrl);
        }
        return layout(message, headline, b.toString(), "LaundryOS, tiệm giặt tự phục vụ.");
    }

    /**
     * Email đi kèm một thông báo trong app (đơn, ví, báo lỗi...). {@code actionUrl} null thì không có nút.
     */
    public static EmailContent notification(String name, String title, String body, String actionLabel,
                                            String actionUrl) {
        return notification(name, title, body, actionLabel, actionUrl, null);
    }

    /** Như trên, kèm vé QR để quét ở kiosk; {@code ticket} null thì không có vé. */
    public static EmailContent notification(String name, String title, String body, String actionLabel,
                                            String actionUrl, EmailTicket ticket) {
        String text = "Chào " + name + ",\n\n" + body
                + (ticket == null ? "" : "\n\n" + ticket.getLabel() + ": mã đơn " + ticket.getOrderCode() + ". " + TICKET_HELP)
                + (actionUrl == null ? "" : "\n\n" + actionLabel + ": " + actionUrl)
                + "\n\nThông báo này cũng có trong mục Thông báo của tài khoản LaundryOS.";
        StringBuilder b = new StringBuilder();
        paragraph(b, "Chào " + esc(name) + ",");
        paragraph(b, esc(body).replace("\n", "<br>"));
        if (ticket != null) {
            ticket(b, ticket);
        }
        if (actionUrl != null) {
            button(b, actionLabel, actionUrl);
        }
        small(b, "Thông báo này cũng có trong mục Thông báo của tài khoản LaundryOS.");
        return new EmailContent(BRAND + " - " + title, text, layout(body, title, b.toString()), ticket);
    }

    /** Khung chung: dấu nhận diện, thẻ nội dung có viền xanh phía trên, dòng chân trang. */
    static String layout(String preheader, String headline, String inner) {
        return layout(preheader, headline, inner,
                "Email tự động từ LaundryOS, tiệm giặt tự phục vụ. Vui lòng không trả lời email này.");
    }

    static String layout(String preheader, String headline, String inner, String footer) {
        StringBuilder b = new StringBuilder(4096);
        b.append("<!DOCTYPE html>\n<html lang=\"vi\">\n<head>\n<meta charset=\"UTF-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<meta name=\"color-scheme\" content=\"light\">\n")
                .append("<meta name=\"supported-color-schemes\" content=\"light\">\n")
                .append("<title>").append(esc(headline)).append("</title>\n")
                .append("<style>\n")
                .append("@media (max-width:600px){.lo-card{padding:24px 20px 22px 20px !important}")
                .append(".lo-outer{padding:20px 12px !important}.lo-h1{font-size:22px !important;line-height:30px !important}}\n")
                .append("a.lo-button:focus{outline:3px solid ").append(INK).append(";outline-offset:2px}\n")
                .append("</style>\n</head>\n")
                .append("<body style=\"margin:0;padding:0;background-color:").append(PAGE).append(";\">\n")
                // Dòng xem trước trong hộp thư (ẩn khi mở thư).
                .append("<div style=\"display:none;max-height:0;overflow:hidden;opacity:0;mso-hide:all;\">")
                .append(esc(preheader)).append("</div>\n")
                .append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"")
                .append(" style=\"background-color:").append(PAGE).append(";\">\n")
                .append("<tr><td class=\"lo-outer\" align=\"center\" style=\"padding:32px 16px;\">\n")
                .append("<table role=\"presentation\" width=\"560\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"")
                .append(" style=\"width:100%;max-width:560px;\">\n");
        // Dấu nhận diện: cửa lồng giặt (vòng tròn trắng trong nền xanh) + chữ LaundryOS.
        b.append("<tr><td style=\"padding:0 4px 16px 4px;\">\n")
                .append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>\n")
                .append("<td width=\"32\" height=\"32\" align=\"center\" valign=\"middle\" style=\"width:32px;height:32px;")
                .append("background-color:").append(PRIMARY).append(";border-radius:50%;\">")
                .append("<div style=\"width:12px;height:12px;margin:0 auto;border:3px solid #ffffff;border-radius:50%;")
                .append("font-size:0;line-height:0;\">&nbsp;</div></td>\n")
                .append("<td style=\"padding-left:10px;font-family:").append(FONT).append(";font-size:18px;line-height:24px;")
                .append("font-weight:700;color:").append(INK).append(";\">").append(BRAND).append("</td>\n")
                .append("</tr></table>\n</td></tr>\n");
        b.append("<tr><td class=\"lo-card\" style=\"background-color:#ffffff;border:1px solid ").append(BORDER)
                .append(";border-top:4px solid ").append(PRIMARY).append(";border-radius:12px;")
                .append("padding:32px 36px 28px 36px;font-family:").append(FONT).append(";\">\n")
                .append("<h1 class=\"lo-h1\" style=\"margin:0 0 20px 0;font-family:").append(FONT)
                .append(";font-size:24px;line-height:32px;font-weight:600;color:").append(INK).append(";\">")
                .append(esc(headline)).append("</h1>\n")
                .append(inner)
                .append("</td></tr>\n");
        b.append("<tr><td style=\"padding:20px 4px 0 4px;font-family:").append(FONT)
                .append(";font-size:12px;line-height:18px;color:").append(MUTED).append(";\">")
                .append(esc(footer))
                .append("</td></tr>\n")
                .append("</table>\n</td></tr>\n</table>\n</body>\n</html>\n");
        return b.toString();
    }

    /** Đoạn văn; {@code html} đã escape. */
    private static void paragraph(StringBuilder b, String html) {
        b.append("<p style=\"margin:0 0 16px 0;font-family:").append(FONT).append(";font-size:15px;line-height:24px;")
                .append("color:").append(TEXT).append(";\">").append(html).append("</p>\n");
    }

    /** Dòng phụ màu xám; {@code html} đã escape. */
    private static void small(StringBuilder b, String html) {
        b.append("<p style=\"margin:0 0 24px 0;font-family:").append(FONT).append(";font-size:13px;line-height:20px;")
                .append("color:").append(MUTED).append(";\">").append(html).append("</p>\n");
    }

    /** Vé QR: ảnh gắn trong thư (cid), nền trắng, kèm mã đơn để nhập tay. */
    private static void ticket(StringBuilder b, EmailTicket t) {
        b.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"")
                .append(" style=\"margin:8px 0 20px 0;\"><tr><td align=\"center\" style=\"border:1px solid ").append(BORDER)
                .append(";border-radius:12px;padding:20px 16px;font-family:").append(FONT).append(";\">\n")
                .append("<div style=\"font-size:15px;line-height:24px;font-weight:600;color:").append(INK).append(";\">")
                .append(esc(t.getLabel())).append("</div>\n")
                .append("<img src=\"cid:").append(EmailTicket.CONTENT_ID).append("\" width=\"220\" height=\"220\" alt=\"")
                .append(esc(t.getLabel() + ", mã đơn " + t.getOrderCode()))
                .append("\" style=\"display:block;margin:12px auto;width:220px;height:220px;border:0;background-color:#ffffff;\">\n")
                .append("<div style=\"font-size:20px;line-height:28px;font-weight:700;letter-spacing:2px;color:").append(INK)
                .append(";\">").append(esc(t.getOrderCode())).append("</div>\n")
                .append("<div style=\"margin-top:8px;font-size:13px;line-height:20px;color:").append(MUTED).append(";\">")
                .append(esc(TICKET_HELP)).append("</div>\n</td></tr></table>\n");
    }

    /** Nút bấm dựng bằng ô bảng (Outlook không tô nền cho thẻ a). */
    private static void button(StringBuilder b, String label, String url) {
        b.append("<table role=\"presentation\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\" style=\"margin:8px 0 12px 0;\">")
                .append("<tr><td align=\"center\" bgcolor=\"").append(PRIMARY).append("\" style=\"border-radius:8px;")
                .append("background-color:").append(PRIMARY).append(";\">")
                .append("<a class=\"lo-button\" href=\"").append(esc(url)).append("\" target=\"_blank\" style=\"display:inline-block;")
                .append("padding:13px 28px;font-family:").append(FONT).append(";font-size:15px;line-height:20px;font-weight:600;")
                .append("color:#ffffff;text-decoration:none;border-radius:8px;\">").append(esc(label)).append("</a>")
                .append("</td></tr></table>\n");
    }

    /** Liên kết dự phòng cho ứng dụng thư chặn nút. */
    private static void fallbackLink(StringBuilder b, String url) {
        b.append("<p style=\"margin:0 0 4px 0;padding-top:20px;border-top:1px solid ").append(BORDER)
                .append(";font-family:").append(FONT).append(";font-size:13px;line-height:20px;color:").append(MUTED)
                .append(";\">Nút không bấm được? Dán liên kết này vào trình duyệt:</p>\n")
                .append("<p style=\"margin:0 0 24px 0;font-family:").append(FONT).append(";font-size:13px;line-height:20px;")
                .append("word-break:break-all;\"><a href=\"").append(esc(url)).append("\" target=\"_blank\" style=\"color:")
                .append(PRIMARY).append(";text-decoration:underline;\">").append(esc(url)).append("</a></p>\n");
    }

    /** Khung nhắn nền xanh nhạt; {@code text} chưa escape. */
    private static void note(StringBuilder b, String text) {
        b.append("<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" border=\"0\"><tr>")
                .append("<td style=\"background-color:").append(PRIMARY_SOFT).append(";border-radius:8px;padding:14px 16px;")
                .append("font-family:").append(FONT).append(";font-size:13px;line-height:20px;color:").append(TEXT).append(";\">")
                .append(esc(text)).append("</td></tr></table>\n");
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&':
                    b.append("&amp;");
                    break;
                case '<':
                    b.append("&lt;");
                    break;
                case '>':
                    b.append("&gt;");
                    break;
                case '"':
                    b.append("&quot;");
                    break;
                case '\'':
                    b.append("&#39;");
                    break;
                default:
                    b.append(c);
                    break;
            }
        }
        return b.toString();
    }
}
