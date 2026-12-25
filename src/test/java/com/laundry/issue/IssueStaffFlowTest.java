package com.laundry.issue;

import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.issue.IssueReport.Category;
import com.laundry.issue.IssueReport.Status;
import com.laundry.issue.IssueReport.Target;
import com.laundry.notification.NotificationRepository;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * DX 14, 11 trên PostgreSQL thật: nhân viên chỉ thấy ticket máy / tủ / kiosk, nhận việc và ghi chú được nhưng không trả lời khách,
 * không đóng; khách không bao giờ thấy ghi chú; tìm theo mã và số điện thoại.
 */
@SpringBootTest(properties = {"app.mqtt.enabled=false", "app.jobs.enabled=false"})
@Transactional
class IssueStaffFlowTest {

    @MockitoBean
    DeviceCommandService devices;
    @Autowired
    IssueReportRepository issues;
    @Autowired
    UserRepository users;
    @Autowired
    NotificationRepository notifications;
    @Autowired
    IssueControllers.StaffIssueController store;
    @Autowired
    IssueControllers.CustomerIssueController customers;
    @Autowired
    IssueControllers.AdminTicketController admin;

    User customer, staff, otherStaff, owner;

    @BeforeEach
    void people() {
        customer = user("Khách Một");
        staff = user("Lan Nhân Viên");
        otherStaff = user("Minh Nhân Viên");
        owner = user("Chủ Cửa Hàng");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private User user(String name) {
        User u = new User();
        u.setEmail("dx-" + UUID.randomUUID() + "@test.local");
        u.setFullName(name);
        u.setPhone("+8491" + (1_000_000 + new java.util.Random().nextInt(8_999_999)));
        u.setPasswordHash("x");
        return users.saveAndFlush(u);
    }

    private static void login(User u, Role role) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.User(u.getId(), u.getFullName(), Set.of(role)), null, List.of()));
    }

    private IssueReport ticket(Category category) {
        IssueReport r = new IssueReport();
        r.setReporterId(customer.getId());
        r.setCategory(category);
        r.setTarget(IssueReport.routeFor(category, IssueReport.ReporterRole.CUSTOMER));
        r.setDescription("Thử " + category);
        return issues.saveAndFlush(r);
    }

    private static void assertError(ThrowingCallable call, ErrorCode code) {
        assertThatThrownBy(call).isInstanceOf(BusinessException.class).extracting("code").isEqualTo(code);
    }

    private List<UUID> listed(String q) {
        return store.list(null, null, q, 0, 100).getItems().stream().map(IssueControllers.IssueView::getId).toList();
    }

    /** Danh mục của các ticket test này tạo trong danh sách cửa hàng; DB có thể có sẵn ticket của khách khác. */
    private List<Category> mineListed(Set<UUID> mine) {
        return store.list(null, null, null, 0, 100).getItems().stream().filter(v -> mine.contains(v.getId()))
                .map(IssueControllers.IssueView::getCategory).toList();
    }

    @Test
    void staffSeeOnlyMachineLockerAndKioskTicketsWhileTheOwnerSeesAllStoreTickets() {
        Set<UUID> mine = new HashSet<>();
        for (Category c : Category.values()) mine.add(ticket(c).getId());
        login(staff, Role.STAFF);
        assertThat(mineListed(mine)).containsExactlyInAnyOrder(Category.MACHINE_ERROR, Category.LOCKER, Category.DEVICE);
        // Ticket có sẵn trong DB cũng không được lọt danh mục khác tới nhân viên.
        assertThat(store.list(null, null, null, 0, 100).getItems()).extracting(IssueControllers.IssueView::getCategory)
                .containsOnly(Category.MACHINE_ERROR, Category.LOCKER, Category.DEVICE);
        login(owner, Role.OWNER);
        assertThat(mineListed(mine)).containsExactlyInAnyOrder(Category.REFUND, Category.LAUNDRY, Category.SERVICE,
                Category.MACHINE_ERROR, Category.LOCKER, Category.DEVICE, Category.PAYMENT, Category.OTHER);
    }

    /** VC-19: lọc theo loại chỉ thu hẹp phần được thấy; nhân viên chọn loại ngoài phạm vi thì không ra gì. */
    @Test
    void theCategoryFilterNeverShowsMoreThanTheRoleMaySee() {
        IssueReport locker = ticket(Category.LOCKER);
        IssueReport refund = ticket(Category.REFUND);
        login(owner, Role.OWNER);
        assertThat(store.list(null, List.of(Category.REFUND), null, 0, 100).getItems()).isNotEmpty()
                .allMatch(v -> v.getCategory() == Category.REFUND).anyMatch(v -> v.getId().equals(refund.getId()));
        assertThat(store.list(null, List.of(Category.REFUND), IssueControllers.reference(locker.getId()), 0, 100).getItems()).isEmpty();
        login(staff, Role.STAFF);
        assertThat(store.list(null, List.of(Category.REFUND), null, 0, 100).getItems()).isEmpty();
        assertThat(store.list(null, List.of(Category.LOCKER, Category.REFUND), null, 0, 100).getItems())
                .extracting(IssueControllers.IssueView::getCategory).containsOnly(Category.LOCKER);
    }

    @Test
    void staffCannotReachOtherTicketsEvenWithTheirId() {
        for (Category c : new Category[]{Category.REFUND, Category.PAYMENT, Category.LAUNDRY, Category.SERVICE, Category.OTHER, Category.APP}) {
            IssueReport r = ticket(c);
            login(staff, Role.STAFF);
            assertError(() -> store.take(r.getId()), ErrorCode.NOT_FOUND);
            assertError(() -> store.note(r.getId(), new IssueControllers.StaffIssueController.NoteBody("x")), ErrorCode.NOT_FOUND);
            assertThat(listed(IssueControllers.reference(r.getId()))).as(c.name()).doesNotContain(r.getId());
            assertThat(issues.findById(r.getId()).orElseThrow().getStatus()).isEqualTo(Status.OPEN);
        }
    }

    /** Ticket máy đã gửi Quản trị viên (gửi trước khi đổi nơi nhận, hoặc do nhân viên gửi) không phải việc của cửa hàng. */
    @Test
    void ticketsSentToTheAdminStayWithTheAdmin() {
        IssueReport r = ticket(Category.MACHINE_ERROR);
        r.setTarget(Target.ADMIN);
        issues.saveAndFlush(r);
        login(staff, Role.STAFF);
        assertError(() -> store.take(r.getId()), ErrorCode.NOT_FOUND);
        assertThat(listed(null)).doesNotContain(r.getId());
    }

    @Test
    void staffCannotReplyOrClose() {
        IssueReport r = ticket(Category.MACHINE_ERROR);
        login(staff, Role.STAFF);
        for (Status s : new Status[]{Status.IN_PROGRESS, Status.RESOLVED, Status.REJECTED}) {
            assertError(() -> store.update(r.getId(), new IssueControllers.UpdateBody(s, "Đã xong")), ErrorCode.FORBIDDEN);
        }
        assertThat(issues.findById(r.getId()).orElseThrow().getStatus()).isEqualTo(Status.OPEN);
    }

    @Test
    void takingATicketTellsTheCustomerAndTheSecondPersonSeesWhoTookIt() {
        IssueReport r = ticket(Category.LOCKER);
        login(staff, Role.STAFF);
        IssueControllers.IssueView taken = store.take(r.getId());
        assertThat(taken.getStatus()).isEqualTo(Status.IN_PROGRESS);
        assertThat(taken.getHandledByName()).isEqualTo("Lan Nhân Viên");
        assertThat(notifications.findAll()).filteredOn(n -> customer.getId().equals(n.getUserId()))
                .isNotEmpty().allSatisfy(n -> assertThat(n.getPayload()).contains("đang được xử lý"));
        login(otherStaff, Role.STAFF);
        assertThatThrownBy(() -> store.take(r.getId())).isInstanceOf(BusinessException.class)
                .hasMessage("Lan Nhân Viên đã nhận yêu cầu này");
    }

    @Test
    void theOwnerSeesNotesAndEveryReplyButTheCustomerNeverSeesNotes() {
        IssueReport r = ticket(Category.MACHINE_ERROR);
        login(staff, Role.STAFF);
        store.take(r.getId());
        store.note(r.getId(), new IssueControllers.StaffIssueController.NoteBody("  Khách gắt, máy kẹt cửa  "));
        login(owner, Role.OWNER);
        // Chủ trả lời thêm: người đã nhận việc vẫn là Lan.
        assertThat(store.update(r.getId(), new IssueControllers.UpdateBody(Status.IN_PROGRESS, "Đã gọi thợ")).getHandledByName())
                .isEqualTo("Lan Nhân Viên");
        IssueControllers.IssueView closed = store.update(r.getId(), new IssueControllers.UpdateBody(Status.RESOLVED, "Máy chạy lại rồi"));

        assertThat(closed.getHistory()).extracting(IssueControllers.HistoryEntry::getBy, IssueControllers.HistoryEntry::isNote,
                        IssueControllers.HistoryEntry::getStatus, IssueControllers.HistoryEntry::getText)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("Lan Nhân Viên", false, Status.IN_PROGRESS, null),
                        org.assertj.core.groups.Tuple.tuple("Lan Nhân Viên", true, null, "Khách gắt, máy kẹt cửa"),
                        org.assertj.core.groups.Tuple.tuple("Chủ Cửa Hàng", false, Status.IN_PROGRESS, "Đã gọi thợ"),
                        org.assertj.core.groups.Tuple.tuple("Chủ Cửa Hàng", false, Status.RESOLVED, "Máy chạy lại rồi"));

        login(customer, Role.CUSTOMER);
        IssueControllers.IssueView mine = customers.mine(0, 20).getItems().get(0);
        assertThat(mine.getReplies()).extracting(IssueControllers.Reply::getResponse).containsExactly("Đã gọi thợ", "Máy chạy lại rồi");
        assertThat(mine.getHistory()).isNull();
        assertThat(mine.getHandledByName()).isNull();
        assertThat(mine.toString()).doesNotContain("kẹt cửa").doesNotContain("Lan Nhân Viên");
        assertThat(notifications.findAll()).filteredOn(n -> customer.getId().equals(n.getUserId()))
                .noneSatisfy(n -> assertThat(n.getPayload()).contains("kẹt cửa"));
    }

    @Test
    void aClosedTicketTakesNoMoreNotes() {
        IssueReport r = ticket(Category.DEVICE);
        login(owner, Role.OWNER);
        store.update(r.getId(), new IssueControllers.UpdateBody(Status.RESOLVED, "Xong"));
        assertError(() -> store.take(r.getId()), ErrorCode.ORDER_STATE);
        assertError(() -> store.note(r.getId(), new IssueControllers.StaffIssueController.NoteBody("x")), ErrorCode.ORDER_STATE);
    }

    @Test
    void searchFindsByReferenceAndPhoneInEveryStatus() {
        IssueReport open = ticket(Category.APP);
        IssueReport kiosk = ticket(Category.PAYMENT);
        kiosk.setContactPhone("+84987654321");
        kiosk.setStatus(Status.RESOLVED);
        kiosk.setResponse("Xong");
        issues.saveAndFlush(kiosk);
        login(owner, Role.ADMIN);
        assertThat(found(IssueControllers.reference(open.getId()))).contains(open.getId());
        assertThat(found(" " + IssueControllers.reference(open.getId()).toLowerCase() + " ")).contains(open.getId());
        assertThat(found("0987 654 321")).containsExactly(kiosk.getId());
        assertThat(found("+84987654321")).containsExactly(kiosk.getId());
        assertThat(found("0" + customer.getPhone().substring(3))).containsExactlyInAnyOrder(open.getId(), kiosk.getId());
        assertThat(found("khongco")).isEmpty();
        // Dưới 4 số không tìm theo số điện thoại: khớp quá nhiều.
        assertThat(found("987")).doesNotContain(kiosk.getId());
        assertThat(admin.list(List.of(Status.OPEN), null, null, "0987654321", 0, 20).getItems()).isEmpty();
    }

    /** VN-13: 4 số cuối bắt đầu bằng 0, và mã chép nguyên cả dấu # trên màn hình. */
    @Test
    void searchTakesLastDigitsStartingWithZeroAndTheReferenceWithItsHash() {
        IssueReport kiosk = ticket(Category.PAYMENT);
        kiosk.setContactPhone("+84987650401");
        issues.saveAndFlush(kiosk);
        IssueReport middle = ticket(Category.PAYMENT);
        middle.setContactPhone("+84904012345");
        issues.saveAndFlush(middle);
        login(owner, Role.ADMIN);
        // Đúng 4 chữ số là 4 số cuối: số chỉ chứa 0401 ở giữa hoặc đuôi 401 khác không ra.
        assertThat(found("0401")).contains(kiosk.getId()).doesNotContain(middle.getId());
        assertThat(found("2345")).contains(middle.getId());
        assertThat(found("04012")).contains(middle.getId());
        assertThat(found("#" + IssueControllers.reference(kiosk.getId()))).contains(kiosk.getId());
        assertThat(found("# " + IssueControllers.reference(kiosk.getId()).toLowerCase())).contains(kiosk.getId());
        // Dưới 4 số vẫn không tìm theo số điện thoại; chỉ gõ dấu # không ra mọi yêu cầu.
        assertThat(found("040")).doesNotContain(kiosk.getId());
        assertThat(found("#")).isEmpty();
    }

    private List<UUID> found(String q) {
        return admin.list(null, null, null, q, 0, 100).getItems().stream().map(IssueControllers.IssueView::getId).toList();
    }
}
