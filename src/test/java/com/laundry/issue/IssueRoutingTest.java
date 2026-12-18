package com.laundry.issue;

import org.junit.jupiter.api.Test;

import static com.laundry.issue.IssueReport.Category.*;
import static com.laundry.issue.IssueReport.ReporterRole.*;
import static com.laundry.issue.IssueReport.Target.ADMIN;
import static com.laundry.issue.IssueReport.Target.STORE;
import static org.assertj.core.api.Assertions.assertThat;

/** Ticket tới đúng bộ phận theo danh mục và người gửi. */
class IssueRoutingTest {

    @Test
    void whatTheStoreCanFixGoesToTheStore() {
        for (IssueReport.Category c : new IssueReport.Category[]{REFUND, LAUNDRY, SERVICE, MACHINE_ERROR, LOCKER, DEVICE, PAYMENT, OTHER}) {
            assertThat(IssueReport.routeFor(c, CUSTOMER)).as(c.name()).isEqualTo(STORE);
        }
    }

    @Test
    void appAndAccountMattersGoToTheAdmin() {
        for (IssueReport.Category c : new IssueReport.Category[]{APP, ACCOUNT}) {
            assertThat(IssueReport.routeFor(c, CUSTOMER)).as(c.name()).isEqualTo(ADMIN);
        }
    }

    /** Nhân viên chỉ thấy việc tại chỗ: không tiền, không góp ý về nhân viên. */
    @Test
    void staffOnlySeeMachineLockerAndKioskTickets() {
        assertThat(IssueReport.STAFF_CATEGORIES).containsExactlyInAnyOrder(MACHINE_ERROR, LOCKER, DEVICE);
    }

    /** V9 (UAT ADM-14): nhân viên / chủ cửa hàng báo máy lỗi thì chủ cửa hàng nhận; việc khác lên Quản trị viên. */
    @Test
    void staffAndOwnerMachineFaultsGoToTheStoreEverythingElseToTheAdmin() {
        for (IssueReport.Category c : IssueReport.Category.values()) {
            IssueReport.Target expected = c == MACHINE_ERROR ? STORE : ADMIN;
            assertThat(IssueReport.routeFor(c, STAFF)).as("STAFF " + c).isEqualTo(expected);
            assertThat(IssueReport.routeFor(c, OWNER)).as("OWNER " + c).isEqualTo(expected);
        }
    }
}
