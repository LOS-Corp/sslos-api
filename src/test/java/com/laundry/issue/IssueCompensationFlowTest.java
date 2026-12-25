package com.laundry.issue;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.report.ReportController;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A2 trên PostgreSQL thật: cộng ví ghi sổ cái COMPENSATION có claim_id trỏ về issue_compensations (khóa ngoại V51), lần hai
 * 409, khách thấy khoản ở phiếu của mình, báo cáo trừ khoản này khỏi doanh thu (thực thu).
 */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@Transactional
class IssueCompensationFlowTest {

    @MockitoBean
    DeviceCommandService devices;
    @Autowired
    IssueReportRepository issues;
    @Autowired
    UserRepository users;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    IssueControllers.OwnerIssueCompensationController owner;
    @Autowired
    IssueControllers.CustomerIssueController customers;
    @Autowired
    IssueControllers.StaffIssueController store;
    @Autowired
    ReportController reports;

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private User user(String name) {
        User u = new User();
        u.setEmail("a2-" + UUID.randomUUID() + "@test.local");
        u.setFullName(name);
        u.setPhone("+8492" + (1_000_000 + new java.util.Random().nextInt(8_999_999)));
        u.setPasswordHash("x");
        return users.saveAndFlush(u);
    }

    private static void login(User u, Role role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(u.getId(), u.getFullName(), Set.of(role)), null, List.of()));
    }

    @Test
    void walletCompensationIsLedgeredShownAndSubtractedFromRevenue() {
        User customer = user("Khách A2");
        User boss = user("Chủ A2");
        IssueReport r = new IssueReport();
        r.setReporterId(customer.getId());
        r.setCategory(IssueReport.Category.SERVICE);
        r.setTarget(IssueReport.Target.STORE);
        r.setDescription("Nhân viên làm hỏng túi đồ");
        issues.saveAndFlush(r);

        login(boss, Role.OWNER);
        ReportController.RevenueReport before = reports.revenue(null, null);
        IssueControllers.IssueView view = owner.compensate(r.getId(), new IssueControllers.OwnerIssueCompensationController
                .CompensationBody(25_000L, IssueCompensation.Method.WALLET, "Bồi thường túi đồ", null, null, null, null));
        assertThat(view.getStatus()).isEqualTo(IssueReport.Status.RESOLVED);
        assertThat(view.getCompensation().getAmount()).isEqualTo(25_000);
        assertThat(view.getCompensation().getDecidedByName()).isEqualTo("Chủ A2");

        UUID compensationId = jdbc.queryForObject("select id from issue_compensations where issue_id = ?", UUID.class, r.getId());
        assertThat(jdbc.queryForObject("select balance from wallets where user_id = ?", Long.class, customer.getId())).isEqualTo(25_000L);
        assertThat(jdbc.queryForObject("select claim_id from wallet_transactions where user_id = ? and entry_type = 'COMPENSATION'",
                UUID.class, customer.getId())).isEqualTo(compensationId);

        assertThatThrownBy(() -> owner.compensate(r.getId(), new IssueControllers.OwnerIssueCompensationController
                .CompensationBody(1_000L, IssueCompensation.Method.WALLET, "Lần hai", null, null, null, null)))
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(ErrorCode.CONFLICT);

        ReportController.RevenueReport after = reports.revenue(null, null);
        assertThat(after.getTotals().getCompensationVnd() - before.getTotals().getCompensationVnd()).isEqualTo(25_000);
        assertThat(after.getTotals().getNetVnd())
                .isEqualTo(after.getTotals().getGrossVnd() - after.getTotals().getCompensationVnd());

        // Màn cửa hàng có người quyết; khách thấy số tiền nhưng không thấy tên người quyết.
        assertThat(store.list(List.of(IssueReport.Status.RESOLVED), null, r.getId().toString().substring(0, 6), 0, 30).getItems())
                .anySatisfy(v -> assertThat(v.getCompensation().getDecidedByName()).isEqualTo("Chủ A2"));
        login(customer, Role.CUSTOMER);
        IssueControllers.IssueView mine = customers.mine(0, 20).getItems().get(0);
        assertThat(mine.getCompensation().getAmount()).isEqualTo(25_000);
        assertThat(mine.getCompensation().getDecidedByName()).isNull();
        assertThat(mine.getReplies()).extracting(IssueControllers.Reply::getResponse).contains("Bồi thường túi đồ");
    }
}
