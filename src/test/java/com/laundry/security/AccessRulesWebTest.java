package com.laundry.security;

import com.laundry.kiosk.KioskAuthService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Kiểm thử API mức web (MockMvc) cho luật phân quyền của SecurityConfig: mỗi vai trò chỉ gọi được nhóm đường dẫn
 * của mình, thiếu quyền trả 403, chưa đăng nhập trả 401. Controller thăm dò thay cho controller thật để test chỉ
 * phụ thuộc vào luật quyền, không phụ thuộc cơ sở dữ liệu.
 */
@WebMvcTest(controllers = AccessRulesWebTest.Probe.class)
@Import({SecurityConfig.class, AccessRulesWebTest.Probe.class})
class AccessRulesWebTest {

    @RestController
    static class Probe {
        @GetMapping({"/api/public/probe", "/api/orders/probe", "/api/staff/probe", "/api/owner/probe",
                "/api/admin/probe", "/api/kiosk/probe", "/api/admin/machines/{code}/provisioning",
                "/api/owner/machines/{id}/price", "/api/owner/payments/rejected",
                "/api/owner/payments/rejected/summary"})
        String get() {
            return "ok";
        }

        @PostMapping({"/api/admin/machines/{code}/pairing", "/api/admin/machines/{code}/commission",
                "/api/payments/payos/webhook", "/api/auth/reset-password/check",
                "/api/owner/payments/rejected/{id}/settle", "/api/dev/payments/{id}/simulate"})
        String post() {
            return "ok";
        }
    }

    @Autowired
    MockMvc mvc;
    @MockitoBean
    JwtService jwt;
    @MockitoBean
    KioskAuthService kioskAuth;
    @MockitoBean
    TokenGate tokenGate;

    private int code(MockHttpServletRequestBuilder req) throws Exception {
        return mvc.perform(req).andReturn().getResponse().getStatus();
    }

    private void expect(MockHttpServletRequestBuilder req, int status) throws Exception {
        mvc.perform(req).andExpect(status().is(status));
    }

    /** HT8-12: mật khẩu do người khác đặt thì chỉ đổi mật khẩu, xem hồ sơ, đăng xuất được. */
    @Test
    void mustChangePasswordBlocksEverythingElse() throws Exception {
        Actor.User staff = new Actor.User(UUID.randomUUID(), "s@x.vn", java.util.Set.of(Role.STAFF), 0);
        org.mockito.Mockito.when(jwt.parse("t")).thenReturn(staff);
        org.mockito.Mockito.when(tokenGate.accepts(staff)).thenReturn(true);
        org.mockito.Mockito.when(tokenGate.mustChangePassword(staff)).thenReturn(true);
        mvc.perform(get("/api/staff/probe").header("Authorization", "Bearer t")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PASSWORD_CHANGE_REQUIRED"))
                .andExpect(jsonPath("$.message").value("Mật khẩu của bạn vừa được đặt bởi quản trị viên. Hãy đổi mật khẩu để tiếp tục"));
        expect(get("/api/me").header("Authorization", "Bearer t"), 404); // Probe không có /api/me: qua được bộ lọc
        expect(post("/api/auth/reset-password/check").header("Authorization", "Bearer t"), 200);
        expect(get("/api/public/probe").header("Authorization", "Bearer t"), 200);
        org.mockito.Mockito.when(tokenGate.mustChangePassword(staff)).thenReturn(false);
        expect(get("/api/staff/probe").header("Authorization", "Bearer t"), 200);
    }

    @Test
    void anonymousMayCallPublicEndpointsAndPaymentWebhook() throws Exception {
        expect(get("/api/public/probe"), 200);
        expect(post("/api/payments/payos/webhook"), 200);
        // UAT B10c: trang đặt lại mật khẩu kiểm tra liên kết khi chưa đăng nhập.
        expect(post("/api/auth/reset-password/check"), 200);
    }

    @Test
    void anonymousIsRejectedWith401OnProtectedApi() throws Exception {
        mvc.perform(get("/api/orders/probe")).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        expect(get("/api/owner/probe"), 401);
    }

    @Test
    void customerCanUseCustomerApiButNotStaffOwnerOrAdmin() throws Exception {
        expect(get("/api/orders/probe").with(user("c").roles("CUSTOMER")), 200);
        mvc.perform(get("/api/staff/probe").with(user("c").roles("CUSTOMER"))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        expect(get("/api/owner/probe").with(user("c").roles("CUSTOMER")), 403);
        expect(get("/api/admin/probe").with(user("c").roles("CUSTOMER")), 403);
    }

    @Test
    void staffCanUseStaffApiButNotOwnerApi() throws Exception {
        expect(get("/api/staff/probe").with(user("s").roles("STAFF")), 200);
        expect(get("/api/owner/probe").with(user("s").roles("STAFF")), 403);
        expect(get("/api/owner/machines/" + UUID.randomUUID() + "/price").with(user("s").roles("STAFF")), 403);
    }

    @Test
    void ownerCanUseStaffAndOwnerApiButNotAdminApi() throws Exception {
        expect(get("/api/staff/probe").with(user("o").roles("OWNER")), 200);
        expect(get("/api/owner/probe").with(user("o").roles("OWNER")), 200);
        expect(get("/api/admin/probe").with(user("o").roles("OWNER")), 403);
    }

    @Test
    void onlyOwnerSetsPricesAndPairsOrCommissionsMachines() throws Exception {
        expect(get("/api/owner/machines/" + UUID.randomUUID() + "/price").with(user("o").roles("OWNER")), 200);
        expect(post("/api/admin/machines/W01/pairing").with(user("o").roles("OWNER")), 200);
        expect(post("/api/admin/machines/W01/commission").with(user("o").roles("OWNER")), 200);
        expect(post("/api/admin/machines/W01/pairing").with(user("a").roles("ADMIN")), 403);
        expect(get("/api/owner/machines/" + UUID.randomUUID() + "/price").with(user("a").roles("ADMIN")), 403);
    }

    /** UAT OWN-20: nhân viên xem tiền cần trả lại; chỉ chủ cửa hàng đánh dấu đã trả lại. */
    @Test
    void staffReadsRejectedPaymentsButOnlyOwnerSettles() throws Exception {
        String settle = "/api/owner/payments/rejected/" + UUID.randomUUID() + "/settle";
        expect(get("/api/owner/payments/rejected").with(user("s").roles("STAFF")), 200);
        expect(get("/api/owner/payments/rejected/summary").with(user("s").roles("STAFF")), 200);
        expect(post(settle).with(user("s").roles("STAFF")), 403);
        expect(get("/api/owner/payments/rejected").with(user("o").roles("OWNER")), 200);
        expect(post(settle).with(user("o").roles("OWNER")), 200);
        expect(get("/api/owner/payments/rejected").with(user("c").roles("CUSTOMER")), 403);
        expect(get("/api/owner/payments/rejected/summary").with(user("a").roles("ADMIN")), 403);
    }

    @Test
    void adminAndOwnerMayReadProvisioningStatus() throws Exception {
        expect(get("/api/admin/machines/W01/provisioning").with(user("a").roles("ADMIN")), 200);
        expect(get("/api/admin/machines/W01/provisioning").with(user("o").roles("OWNER")), 200);
        expect(get("/api/admin/machines/W01/provisioning").with(user("s").roles("STAFF")), 403);
    }

    /** Hạ-1 (H3a): giả lập thanh toán phải đăng nhập (người dùng hoặc kiosk có khóa); chủ phiếu kiểm ở controller. */
    @Test
    void paymentSimulationNeedsASignedInCaller() throws Exception {
        String simulate = "/api/dev/payments/" + UUID.randomUUID() + "/simulate";
        when(kioskAuth.openKiosk()).thenReturn(new Actor.Kiosk(UUID.randomUUID(), "KIOSK"));
        expect(post(simulate), 401);
        expect(post(simulate).with(user("c").roles("CUSTOMER")), 200);
        when(kioskAuth.authenticate("good-key")).thenReturn(new Actor.Kiosk(UUID.randomUUID(), "K01"));
        expect(post(simulate).header(AuthFilter.KIOSK_HEADER, "good-key"), 200);
    }

    @Test
    void kioskApiNeedsAKioskIdentity() throws Exception {
        when(kioskAuth.openKiosk()).thenReturn(null);
        expect(get("/api/kiosk/probe"), 401);
        expect(get("/api/kiosk/probe").with(user("c").roles("CUSTOMER")), 403);
        when(kioskAuth.authenticate("good-key")).thenReturn(new Actor.Kiosk(UUID.randomUUID(), "K01"));
        expect(get("/api/kiosk/probe").header(AuthFilter.KIOSK_HEADER, "good-key"), 200);
    }

    /** G45: kiosk bị tắt phải phân biệt được với khóa sai, kẻo kiosk xóa khóa và kẹt ở màn ghép. */
    @Test
    void aDisabledKioskGetsItsOwnCodeAndDoesNotFallBackToTheSharedKiosk() throws Exception {
        when(kioskAuth.openKiosk()).thenReturn(new Actor.Kiosk(UUID.randomUUID(), "KIOSK"));
        when(kioskAuth.disabled("off-key")).thenReturn(true);
        String body = mvc.perform(get("/api/kiosk/probe").header(AuthFilter.KIOSK_HEADER, "off-key"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThat(body).contains("\"code\":\"KIOSK_DISABLED\"");
    }

    @Test
    void validBearerTokenAuthenticatesButRevokedTokenIsTreatedAsAnonymous() throws Exception {
        Actor.User owner = new Actor.User(UUID.randomUUID(), "owner@sslos.test", Set.of(Role.OWNER), 1);
        when(jwt.parse("valid")).thenReturn(owner);
        when(tokenGate.accepts(any())).thenReturn(true);
        expect(get("/api/owner/probe").header("Authorization", "Bearer valid"), 200);
        when(tokenGate.accepts(any())).thenReturn(false);
        expect(get("/api/owner/probe").header("Authorization", "Bearer valid"), 401);
        when(jwt.parse("garbage")).thenReturn(null);
        expect(get("/api/orders/probe").header("Authorization", "Bearer garbage"), 401);
    }

    @Test
    void unknownPathsOutsideApiAreDenied() throws Exception {
        int status = code(get("/internal/anything").with(user("a").roles("ADMIN")));
        org.assertj.core.api.Assertions.assertThat(status).isIn(403, 404);
    }
}
