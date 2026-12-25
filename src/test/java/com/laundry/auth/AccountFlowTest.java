package com.laundry.auth;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailContent;
import com.laundry.notification.EmailSender;
import com.laundry.security.Role;
import com.laundry.user.User;
import com.laundry.user.UserDtos.UserView;
import com.laundry.user.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/** G49, G51, G77 trên PostgreSQL thật; mỗi lời gọi là một giao dịch riêng nên tự dọn tài khoản thử sau mỗi bài. */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
class AccountFlowTest {

    private static final String PHONE = "0987650001";
    private static final String PASSWORD = "Abcdef12@";

    @MockitoBean
    EmailSender email;
    /** Nhật ký đăng nhập chỉ ghi thêm, có dòng nào là không xóa được tài khoản thử. */
    @MockitoBean
    LoginEventService loginEvents;
    @Autowired
    AuthService auth;
    @Autowired
    EmailVerificationService verification;
    @Autowired
    UserService userService;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    TransactionTemplate tx;

    @AfterEach
    void cleanUp() {
        String mine = "(select id from users where email like '%@g79.test')";
        jdbc.update("delete from wallets where user_id in " + mine);
        jdbc.update("delete from users where email like '%@g79.test'");
    }

    private String linkTo(String address) {
        ArgumentCaptor<EmailContent> sent = ArgumentCaptor.forClass(EmailContent.class);
        verify(email, atLeastOnce()).sendAsync(eq(address), sent.capture());
        String text = sent.getValue().getText();
        int at = text.indexOf("?token=") + "?token=".length();
        int end = text.indexOf('\n', at);
        return text.substring(at, end < 0 ? text.length() : end).trim();
    }

    private void expireLink(UUID userId) {
        jdbc.update("update email_verification_tokens set expires_at = now() - interval '1 minute' where user_id = ?", userId);
    }

    private ErrorCode registerAgain() {
        return catchThrowableOfType(BusinessException.class,
                () -> auth.register("An", "dung@g79.test", PHONE, "Khac12345@")).code();
    }

    // ---- G49 ----

    @Test
    void aMistypedEmailFreesThePhoneOnceTheLinkExpires() {
        UserView typo = auth.register("An", "sai@g79.test", PHONE, PASSWORD);
        String oldLink = linkTo("sai@g79.test");
        assertThat(registerAgain()).isEqualTo(ErrorCode.PHONE_TAKEN); // liên kết còn hạn: chưa được thay

        expireLink(typo.getId());
        UserView again = auth.register("An Đúng", "dung@g79.test", PHONE, "Khac12345@");
        assertThat(again.getEmail()).isEqualTo("dung@g79.test");
        assertThat(again.isEmailVerified()).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from users where phone = '+84987650001'", Integer.class)).isEqualTo(1);

        // Liên kết gửi tới email sai không xác thực được tài khoản mới; mật khẩu cũ không vào được.
        assertThat(verification.verify(oldLink)).isEqualTo(EmailVerificationService.Result.INVALID);
        assertThat(verification.verify(linkTo("dung@g79.test"))).isEqualTo(EmailVerificationService.Result.VERIFIED);
        assertThatThrownBy(() -> auth.login("dung@g79.test", PASSWORD, "ua", "1.1.1.1")).isInstanceOf(BusinessException.class);
        assertThat(auth.login("dung@g79.test", "Khac12345@", "ua", "1.1.1.1").getAccessToken()).isNotBlank();
    }

    @Test
    void aVerifiedAccountIsNeverReplaced() {
        UserView real = auth.register("An", "that@g79.test", PHONE, PASSWORD);
        verification.verify(linkTo("that@g79.test"));
        expireLink(real.getId());
        assertThat(registerAgain()).isEqualTo(ErrorCode.PHONE_TAKEN);
    }

    @Test
    void aLockedOrStaffAccountIsNeverReplaced() {
        UserView u = auth.register("An", "sai@g79.test", PHONE, PASSWORD);
        expireLink(u.getId());
        jdbc.update("update users set status = 'LOCKED' where id = ?", u.getId());
        assertThat(registerAgain()).isEqualTo(ErrorCode.PHONE_TAKEN);
        jdbc.update("update users set status = 'ACTIVE' where id = ?", u.getId());
        jdbc.update("insert into user_roles (user_id, role) values (?, 'STAFF')", u.getId());
        assertThat(registerAgain()).isEqualTo(ErrorCode.PHONE_TAKEN);
    }

    @Test
    void anAccountWithAWalletTransactionIsNeverReplaced() {
        UserView u = auth.register("An", "sai@g79.test", PHONE, PASSWORD);
        expireLink(u.getId());
        tx.executeWithoutResult(s -> {
            jdbc.update("insert into wallet_transactions (user_id, entry_type, amount, balance_after, held_after, idempotency_key)"
                    + " values (?, 'REFUND', 1000, 1000, 0, 'g79-test')", u.getId());
            assertThat(registerAgain()).isEqualTo(ErrorCode.PHONE_TAKEN);
            s.setRollbackOnly();
        });
    }

    // ---- G51 ----

    @Test
    void searchingWithALeadingZeroFindsTheAccount() {
        auth.register("An", "tim@g79.test", PHONE, PASSWORD);
        assertThat(userService.search(Role.CUSTOMER, null, PHONE, 0, 10).getTotalElements()).isEqualTo(1);
        assertThat(userService.search(Role.CUSTOMER, null, "0987 650 001", 0, 10).getTotalElements()).isEqualTo(1);
        assertThat(userService.search(Role.CUSTOMER, null, "0987650009", 0, 10).getTotalElements()).isZero();
        assertThat(userService.search(null, null, "tim@g79", 0, 10).getTotalElements()).isEqualTo(1);
    }

    /** VQ-13: lọc theo trạng thái, kết hợp được với vai trò và chữ tìm. */
    @Test
    void searchFiltersByStatus() {
        UserView u = auth.register("An", "khoa@g79.test", PHONE, PASSWORD);
        assertThat(userService.search(null, User.Status.ACTIVE, "khoa@g79", 0, 10).getTotalElements()).isEqualTo(1);
        jdbc.update("update users set status = 'LOCKED' where id = ?", u.getId());
        assertThat(userService.search(null, User.Status.ACTIVE, "khoa@g79", 0, 10).getTotalElements()).isZero();
        assertThat(userService.search(Role.CUSTOMER, User.Status.LOCKED, "khoa@g79", 0, 10).getTotalElements()).isEqualTo(1);
        assertThat(userService.search(Role.STAFF, User.Status.LOCKED, "khoa@g79", 0, 10).getTotalElements()).isZero();
    }

    // ---- G77 ----

    @Test
    void aForgottenPasswordLinkDiesWhenThePasswordIsChanged() {
        UserView u = auth.register("An", "doi@g79.test", PHONE, PASSWORD);
        verification.verify(linkTo("doi@g79.test"));
        auth.forgotPassword("doi@g79.test");
        String link = linkTo("doi@g79.test");
        auth.checkResetToken(link);
        auth.changePassword(u.getId(), PASSWORD, "Moi123456@", "ua", "1.1.1.1");
        assertThatThrownBy(() -> auth.resetPassword(link, "Trom12345@")).hasMessage(AuthService.RESET_LINK_INVALID);
    }

    @Test
    void aDeviceRefreshingWhileThePasswordChangesIsSignedOutToo() throws Exception {
        UserView u = auth.register("An", "song@g79.test", PHONE, PASSWORD);
        verification.verify(linkTo("song@g79.test"));
        String old = auth.login("song@g79.test", PASSWORD, "X", "1.1.1.1").getRefreshToken();

        CountDownLatch refreshed = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<String> deviceX = CompletableFuture.supplyAsync(() -> tx.execute(s -> {
            String next = auth.refresh(old, "X", "1.1.1.1").getRefreshToken();
            refreshed.countDown();
            await(commit);
            return next;
        }));
        await(refreshed);
        CompletableFuture<Void> change = CompletableFuture.runAsync(() ->
                auth.changePassword(u.getId(), PASSWORD, "Moi123456@", "A", "2.2.2.2"));
        Thread.sleep(500); // đổi mật khẩu đang chờ khóa tài khoản
        assertThat(change.isDone()).isFalse();
        commit.countDown();
        String next = deviceX.get(10, TimeUnit.SECONDS);
        change.get(10, TimeUnit.SECONDS);

        assertThatThrownBy(() -> auth.refresh(next, "X", "1.1.1.1")).isInstanceOf(BusinessException.class);
        List<Integer> alive = jdbc.queryForList("select 1 from refresh_tokens where user_id = ? and revoked_at is null",
                Integer.class, u.getId());
        assertThat(alive).hasSize(1); // chỉ còn phiên của thiết bị vừa đổi mật khẩu
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("timeout");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
