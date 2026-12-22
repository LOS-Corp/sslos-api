package com.laundry.auth;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.notification.EmailContent;
import com.laundry.notification.EmailSender;
import com.laundry.security.Role;
import com.laundry.user.User;
import com.laundry.user.UserDtos;
import com.laundry.user.UserDtos.UserView;
import com.laundry.user.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** TK-21 qua HTTP với JWT và PostgreSQL thật, mỗi yêu cầu một giao dịch: khách xóa tài khoản rồi đăng ký lại. Tự dọn sau mỗi bài. */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@AutoConfigureMockMvc
class AccountDeletionFlowTest {

    private static final String EMAIL = "xoa@tk21.test";
    private static final String PHONE = "0987650021";
    private static final String PASSWORD = "Abcdef12@";

    @MockitoBean
    EmailSender email;
    /** Hai nhật ký chỉ ghi thêm: có dòng nào là không xóa được tài khoản thử. */
    @MockitoBean
    LoginEventService loginEvents;
    @MockitoBean
    AuditService audit;
    @Autowired
    AuthService auth;
    @Autowired
    UserService userService;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    MockMvc mvc;

    final List<UUID> created = new ArrayList<>();
    UUID id;
    AuthService.AuthTokens tokens;

    @BeforeEach
    void signIn() {
        id = account("Nguyễn An", EMAIL, PHONE, Role.CUSTOMER);
        tokens = auth.login(EMAIL, PASSWORD, "ua", "1.1.1.1");
    }

    @AfterEach
    void cleanUp() {
        for (UUID u : created) {
            jdbc.update("delete from wallets where user_id = ?", u);
            jdbc.update("delete from users where id = ?", u);
        }
    }

    private UUID account(String name, String address, String phone, Role role) {
        UUID u = userService.create(name, address, phone, PASSWORD, EnumSet.of(role)).getId();
        created.add(u);
        return u;
    }

    private static String bearer(AuthService.AuthTokens t) {
        return "Bearer " + t.getAccessToken();
    }

    private org.springframework.test.web.servlet.ResultActions delete(AuthService.AuthTokens t, String password) throws Exception {
        return mvc.perform(post("/api/me/deletion").header("Authorization", bearer(t))
                .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"" + password + "\"}"));
    }

    private static ErrorCode code(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        BusinessException e = catchThrowableOfType(BusinessException.class, call);
        return e == null ? null : e.code();
    }

    @Test
    void aDeletedCustomerIsSignedOutForGoodAndCanStartOver() throws Exception {
        mvc.perform(get("/api/me/deletion").header("Authorization", bearer(tokens)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.allowed").value(true)).andExpect(jsonPath("$.blockers").isEmpty());
        delete(tokens, "Sai12345@").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("WRONG_PASSWORD"));
        delete(tokens, "").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        delete(tokens, PASSWORD).andExpect(status().isNoContent());

        // Phiên cũ chết ngay, không đợi token hết hạn.
        mvc.perform(get("/api/me").header("Authorization", bearer(tokens))).andExpect(status().isUnauthorized());
        assertThat(code(() -> auth.refresh(tokens.getRefreshToken(), "ua", "1.1.1.1"))).isEqualTo(ErrorCode.INVALID_TOKEN);
        assertThat(code(() -> auth.login(EMAIL, PASSWORD, "ua", "1.1.1.1"))).isEqualTo(ErrorCode.INVALID_CREDENTIALS);
        assertThat(code(() -> auth.login("deleted-" + id + "@deleted.invalid", PASSWORD, "ua", "1.1.1.1")))
                .isEqualTo(ErrorCode.INVALID_CREDENTIALS);
        ArgumentCaptor<EmailContent> sent = ArgumentCaptor.forClass(EmailContent.class);
        verify(email).sendAsync(eq(EMAIL), sent.capture());
        assertThat(sent.getValue().getSubject()).contains("Đã xóa tài khoản");
        verify(audit).user(eq("USER_DELETED"), eq("user"), eq(id.toString()), any(), eq(null), eq(null));

        // Email và số cũ đăng ký được thành tài khoản mới.
        UserView again = auth.register("An Mới", EMAIL, PHONE, PASSWORD);
        created.add(again.getId());
        assertThat(again.getId()).isNotEqualTo(id);
        assertThat(jdbc.queryForObject("select count(*) from orders where customer_id = ?", Integer.class, again.getId())).isZero();
        assertThat(userService.get(id).getFullName()).isEqualTo(User.DELETED_NAME);
    }

    @Test
    void anAdminCannotBringItBack() throws Exception {
        delete(tokens, PASSWORD).andExpect(status().isNoContent());
        account("Quản trị thử", "admin@tk21.test", "0987650022", Role.ADMIN);
        AuthService.AuthTokens admin = auth.login("admin@tk21.test", PASSWORD, "ua", "1.1.1.1");
        String[][] calls = {
                {"/status", "{\"status\":\"ACTIVE\",\"reason\":\"mở lại\"}"},
                {"/password", "{\"password\":\"Moi123456@\",\"reason\":\"đặt lại\"}"},
                {"/roles", "{\"roles\":[\"CUSTOMER\",\"STAFF\"],\"reason\":\"đổi quyền\"}"},
                {"", "{\"fullName\":\"An\",\"phone\":\"0987650023\",\"reason\":\"sửa\"}"},
                {"/booking-ban", "{\"until\":\"" + Instant.now().plusSeconds(3600) + "\",\"reason\":\"khóa\"}"}};
        for (String[] call : calls) {
            mvc.perform(put("/api/admin/users/" + id + call[0]).header("Authorization", bearer(admin))
                            .contentType(MediaType.APPLICATION_JSON).content(call[1]))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ACCOUNT_DELETED"));
        }
        // Khách sửa hồ sơ bằng yêu cầu gửi trước lúc xóa.
        assertThat(code(() -> userService.updateProfile(id, new UserDtos.UpdateProfile("An", PHONE)))).isEqualTo(ErrorCode.ACCOUNT_DELETED);
        // Sửa thẳng DB cũng không mở lại được.
        assertThat(catchThrowableOfType(org.springframework.dao.DataIntegrityViolationException.class,
                () -> jdbc.update("update users set status = 'ACTIVE' where id = ?", id))).isNotNull();

        mvc.perform(get("/api/admin/users").param("q", "tài khoản đã xóa").param("size", "100").header("Authorization", bearer(admin)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id=='" + id + "')].deletedAt").isNotEmpty())
                .andExpect(jsonPath("$.items[?(@.id=='" + id + "')].fullName").value("Tài khoản đã xóa"));
    }

    @Test
    void unfinishedBusinessIsListedAndNothingChanges() throws Exception {
        jdbc.update("update wallets set balance = 5000 where user_id = ?", id);
        jdbc.update("update users set booking_banned_until = now() + interval '1 day', booking_ban_reason = 'x' where id = ?", id);
        delete(tokens, PASSWORD).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACCOUNT_DELETE_BLOCKED"))
                .andExpect(jsonPath("$.details.blockers[0].code").value("WALLET_BALANCE"))
                .andExpect(jsonPath("$.details.blockers[1].code").value("BOOKING_BANNED"));
        mvc.perform(get("/api/me").header("Authorization", bearer(tokens))).andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(EMAIL));
    }

    @Test
    void aStaffAccountCannotDeleteItself() throws Exception {
        account("Nhân viên thử", "staff@tk21.test", "0987650024", Role.STAFF);
        AuthService.AuthTokens staff = auth.login("staff@tk21.test", PASSWORD, "ua", "1.1.1.1");
        delete(staff, PASSWORD).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}
