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
    void refundLaundryAndServiceRequestsGoToTheOwner() {
        for (IssueReport.Category c : new IssueReport.Category[]{REFUND, LAUNDRY, SERVICE}) {
            assertThat(IssueReport.routeFor(c, CUSTOMER)).as(c.name()).isEqualTo(STORE);
        }
    }

    @Test
    void technicalMattersGoToTheAdmin() {
        for (IssueReport.Category c : new IssueReport.Category[]{MACHINE_ERROR, PAYMENT, LOCKER, APP, ACCOUNT, DEVICE, OTHER}) {
            assertThat(IssueReport.routeFor(c, CUSTOMER)).as(c.name()).isEqualTo(ADMIN);
        }
    }

    @Test
    void staffAndOwnerTicketsAlwaysGoToTheAdmin() {
        for (IssueReport.Category c : IssueReport.Category.values()) {
            assertThat(IssueReport.routeFor(c, STAFF)).isEqualTo(ADMIN);
            assertThat(IssueReport.routeFor(c, OWNER)).isEqualTo(ADMIN);
        }
    }
}
