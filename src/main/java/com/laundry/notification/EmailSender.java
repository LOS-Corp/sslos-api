package com.laundry.notification;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Gửi email qua SMTP: mỗi thư có bản HTML và bản chữ thường ({@link EmailContent}, mẫu ở {@link EmailTemplates}).
 * EMAIL_ENABLED=false thì chỉ ghi log bản chữ thường (môi trường dev).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class EmailSender {

    private final ObjectProvider<JavaMailSender> mailSender;

    @Value("${app.email.enabled:false}")
    private boolean enabled;
    @Value("${app.email.from:noreply@sslos.com}")
    private String from;

    /** true khi đã gửi (hoặc đã ghi log ở chế độ dev). */
    public boolean send(String to, EmailContent email) {
        if (!enabled) {
            log.info("[EMAIL disabled] to={} subject={}\n{}", to, email.getSubject(), email.getText());
            return true;
        }
        JavaMailSender sender = mailSender.getIfAvailable();
        if (sender == null) {
            log.warn("EMAIL_ENABLED=true but no mail sender is configured");
            return false;
        }
        try {
            MimeMessage message = sender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, "UTF-8");
            helper.setFrom(from, EmailTemplates.BRAND);
            helper.setTo(to);
            helper.setSubject(email.getSubject());
            helper.setText(email.getText(), email.getHtml());
            if (email.getTicket() != null) {
                // Sau setText: ảnh nằm cùng phần related với bản HTML.
                helper.addInline(EmailTicket.CONTENT_ID, "ve-" + email.getTicket().getOrderCode() + ".png",
                        new ByteArrayResource(email.getTicket().getPng()), "image/png");
            }
            sender.send(message);
            return true;
        } catch (MessagingException | java.io.UnsupportedEncodingException | RuntimeException e) {
            log.warn("Cannot send email to {}: {}", to, e.getMessage());
            return false;
        }
    }

    @Async
    public void sendAsync(String to, EmailContent email) {
        send(to, email);
    }
}
