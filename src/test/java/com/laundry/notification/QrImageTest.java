package com.laundry.notification;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.laundry.order.QrCodes;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Ảnh vé QR đọc ngược ra đúng mã, và đi cùng thư dưới dạng ảnh gắn trong HTML. */
class QrImageTest {

    static String read(byte[] png) throws Exception {
        BufferedImage i = ImageIO.read(new ByteArrayInputStream(png));
        int[] rgb = i.getRGB(0, 0, i.getWidth(), i.getHeight(), null, 0, i.getWidth());
        return new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(
                new RGBLuminanceSource(i.getWidth(), i.getHeight(), rgb)))).getText();
    }

    @Test
    void everyTicketDecodesBackToItsToken() throws Exception {
        QrCodes qr = new QrCodes("secret");
        for (int i = 0; i < 100; i++) {
            String token = qr.orderToken(new UUID(0, i));
            assertThat(read(QrImage.png(token, 660))).isEqualTo(token);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void ticketTravelsInsideTheMessage() throws Exception {
        JavaMailSender smtp = mock(JavaMailSender.class);
        when(smtp.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(smtp);
        EmailSender sender = new EmailSender(provider);
        ReflectionTestUtils.setField(sender, "enabled", true);
        ReflectionTestUtils.setField(sender, "from", "noreply@example.com");

        assertThat(sender.send("a@example.com", EmailTemplates.notification("An", "Đặt lượt thành công", "Đơn U6J3PH",
                "Xem đơn", "http://x/orders", new EmailTicket("Vé check-in", "U6J3PH", QrImage.png("token", 660))))).isTrue();

        ArgumentCaptor<MimeMessage> sent = ArgumentCaptor.forClass(MimeMessage.class);
        verify(smtp).send(sent.capture());
        sent.getValue().saveChanges();
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        sent.getValue().writeTo(raw);
        assertThat(raw.toString(StandardCharsets.UTF_8)).contains("Content-ID: <laundryos-ticket>")
                .contains("Content-Type: image/png").contains("ve-U6J3PH.png").contains("multipart/related");
    }
}
