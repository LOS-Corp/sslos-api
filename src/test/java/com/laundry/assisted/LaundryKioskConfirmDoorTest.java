package com.laundry.assisted;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommand;
import com.laundry.device.DeviceCommandService;
import com.laundry.device.DeviceEvents;
import com.laundry.locker.LockerCompartment;
import com.laundry.locker.LockerCompartmentRepository;
import com.laundry.notification.NotificationService;
import com.laundry.order.BookingSupport;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderRepository;
import com.laundry.order.QrCodes;
import com.laundry.payment.PaymentService;
import com.laundry.store.StoreService;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT V2 (KIO-20): xác nhận bỏ / lấy đồ ở kiosk phải khớp công tắc cửa của ngăn khi tủ đang kết nối. */
class LaundryKioskConfirmDoorTest {
    private static final Instant NOW = Instant.parse("2026-12-17T03:00:00Z");
    private static final Instant OPENED = NOW.minusSeconds(60);

    private final OrderRepository orders = mock(OrderRepository.class);
    private final LaundryJobRepository jobs = mock(LaundryJobRepository.class);
    private final LockerAssignmentRepository assignments = mock(LockerAssignmentRepository.class);
    private final LockerAllocator allocator = mock(LockerAllocator.class);
    private final DeviceCommandService devices = mock(DeviceCommandService.class);
    private final LockerCompartmentRepository compartments = mock(LockerCompartmentRepository.class);
    private final StoreService store = mock(StoreService.class);
    private final OrderEventLog events = mock(OrderEventLog.class);
    private final KioskCodeAlert codeAlert = mock(KioskCodeAlert.class);
    private LaundryService service;

    private final UUID lockerId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private Order order;
    private LaundryJob job;
    private LockerAssignment assignment;
    private LockerCompartment compartment;

    @BeforeEach
    void setUp() {
        service = new LaundryService(orders, jobs, mock(LaundryPriceItemRepository.class), mock(LaundryMachineRunRepository.class),
                assignments, allocator, mock(BookingSupport.class), store, mock(PaymentService.class),
                mock(NotificationService.class), events, mock(AuditService.class), devices, compartments,
                mock(UserRepository.class), mock(QrCodes.class), mock(JdbcTemplate.class), JsonMapper.builder().build(),
                Clock.fixed(NOW, ZoneOffset.UTC), new LockerCodeThrottle(Clock.fixed(NOW, ZoneOffset.UTC)), codeAlert,
                new KioskPayWatch(Clock.fixed(NOW, ZoneOffset.UTC)),
                com.laundry.issue.TestRefunds.saying(""));
        order = new Order();
        order.setId(UUID.randomUUID());
        order.setService(Order.Service.LAUNDRY);
        order.setStatus(Order.Status.CONFIRMED);
        order.setCustomerId(customerId);
        job = new LaundryJob();
        job.setOrderId(order.getId());
        job.setStage(LaundryJob.Stage.AWAITING_DROP_OFF);
        assignment = new LockerAssignment();
        assignment.setOrderId(order.getId());
        assignment.setCompartmentId(UUID.randomUUID());
        assignment.setPurpose(LockerAssignment.Purpose.DROP_OFF);
        assignment.setOpenCount(1);
        assignment.setLastOpenedAt(OPENED);
        compartment = new LockerCompartment();
        compartment.setId(assignment.getCompartmentId());
        compartment.setLockerId(lockerId);
        compartment.setCompartmentNo(3);
        compartment.setDoorSeenClosedAt(NOW.minusSeconds(3600));
        compartment.setStateUpdatedAt(NOW.minusSeconds(2));

        when(orders.lock(order.getId())).thenReturn(Optional.of(order));
        when(jobs.locked(order.getId())).thenReturn(job);
        when(assignments.findFirstByOrderIdAndPurposeAndActiveTrue(any(), any())).thenAnswer(inv ->
                inv.getArgument(1) == assignment.getPurpose() ? Optional.of(assignment) : Optional.empty());
        when(allocator.place(assignment.getCompartmentId())).thenReturn(new LockerAllocator.Place(lockerId, "L01", 3));
        when(compartments.findById(assignment.getCompartmentId())).thenReturn(Optional.of(compartment));
        when(devices.isLockerOnline(lockerId)).thenReturn(true);
    }

    /** Tin COMPARTMENT_CLOSED {opened: true} của {@code board} cho lệnh mở ngăn đã gửi tới bo ESP-TU. */
    private void closedBy(String board) {
        DeviceCommand cmd = new DeviceCommand();
        cmd.setDeviceId("ESP-TU");
        cmd.setLockerAssignmentId(assignment.getId());
        cmd.setPayload("{\"purpose\":\"DROP_OFF\"}");
        when(devices.find(cmd.getId())).thenReturn(cmd);
        when(assignments.findById(assignment.getId())).thenReturn(Optional.of(assignment));
        when(assignments.lock(assignment.getId())).thenReturn(Optional.of(assignment));
        service.onLockerAuth(new DeviceEvents.Auth(board, null, lockerId, "COMPARTMENT_CLOSED", JsonMapper.builder().build()
                .readTree("{\"accessId\":\"" + cmd.getId() + "\",\"opened\":true}")));
    }

    /** KT-24: bo khác bo đã nhận lệnh mở (bo giả, gắn nhầm) báo đóng cửa thì bỏ qua, chỉ ghi sự kiện kỹ thuật. */
    @Test
    void closedReportFromAnotherBoardIsIgnored() {
        closedBy("ESP-GIA");
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.AWAITING_DROP_OFF);
        assertThat(assignment.getLastClosedAt()).isNull();
        verify(events).device(eq(order.getId()), eq("LOCKER_AUTH_DEVICE_MISMATCH"), eq("ESP-GIA"), any());
    }

    @Test
    void closedReportFromTheRightBoardCounts() {
        closedBy("ESP-TU");
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
        assertThat(assignment.getLastClosedAt()).isEqualTo(NOW);
        verify(events, never()).device(any(), any(), any(), any());
    }

    /** KT-11: ngăn ngừng dùng vẫn mở để kiểm tra, sửa hoặc lấy đồ khách gửi; chỉ không cất đồ sạch vào. */
    @Test
    void anOutOfServiceCompartmentStillOpensExceptToStoreClothes() {
        compartment.setAdminStatus("OUT_OF_SERVICE");
        when(compartments.findByLockerIdAndCompartmentNo(lockerId, 3)).thenReturn(Optional.of(compartment));
        when(assignments.findFirstByCompartmentIdAndActiveTrue(compartment.getId())).thenReturn(Optional.of(assignment));
        assertThatThrownBy(() -> service.openCompartment(lockerId, 3, LaundryService.CompartmentAction.RETURN, null))
                .hasMessage("Ngăn đang ngừng dùng");
        verify(devices, never()).send(any(), any());

        service.openCompartment(lockerId, 3, LaundryService.CompartmentAction.INSPECT, "Sửa khóa ngăn");
        job.setStage(LaundryJob.Stage.DROPPED_OFF);
        job.setAcceptedBy(UUID.randomUUID());
        service.openCompartment(lockerId, 3, LaundryService.CompartmentAction.COLLECT, null);
        verify(devices, times(2)).send(any(), any());
    }

    private void door(boolean doorClosed, boolean unlocked) {
        compartment.setDoorClosed(doorClosed);
        compartment.setUnlocked(unlocked);
    }

    private void refused(LockerAssignment.Purpose purpose, String message) {
        assertThatThrownBy(() -> service.confirmAtKiosk(order.getId(), purpose))
                .isInstanceOf(BusinessException.class)
                .hasMessage(message)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.ORDER_STATE));
    }

    @Test
    void unlockedButDoorNeverPulledIsRefused() {
        door(true, true);
        refused(LockerAssignment.Purpose.DROP_OFF,
                "Ngăn L01-3 đang mở khóa, kéo cửa ra bỏ đồ rồi đóng lại. Kiosk tự ghi nhận khi cửa đóng.");
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.AWAITING_DROP_OFF);
    }

    @Test
    void doorStillOpenIsRefused() {
        door(false, true);
        refused(LockerAssignment.Purpose.DROP_OFF, "Cửa ngăn L01-3 còn mở. Đóng chặt cửa, kiosk tự ghi nhận.");
        door(false, false);
        refused(LockerAssignment.Purpose.DROP_OFF, "Cửa ngăn L01-3 còn mở. Đóng chặt cửa, kiosk tự ghi nhận.");
    }

    @Test
    void relockedWithoutOpeningIsRefused() {
        door(true, false);
        refused(LockerAssignment.Purpose.DROP_OFF, "Tủ không thấy cửa ngăn L01-3 được kéo ra. Chưa bỏ đồ thì bấm Mở lại ngăn;"
                + " đã bỏ đồ rồi thì gọi nhân viên.");
        // Lần mở trước đã đóng, lần mở lại sau đó thì chưa.
        assignment.setLastClosedAt(OPENED.minusSeconds(120));
        refused(LockerAssignment.Purpose.DROP_OFF, "Tủ không thấy cửa ngăn L01-3 được kéo ra. Chưa bỏ đồ thì bấm Mở lại ngăn;"
                + " đã bỏ đồ rồi thì gọi nhân viên.");
    }

    @Test
    void doorOpenedThenClosedIsAccepted() {
        door(true, false);
        assignment.setLastClosedAt(OPENED.plusSeconds(20));
        service.confirmAtKiosk(order.getId(), LockerAssignment.Purpose.DROP_OFF);
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
    }

    @Test
    void offlineLockerTrustsTheCustomer() {
        door(true, true);
        when(devices.isLockerOnline(lockerId)).thenReturn(false);
        service.confirmAtKiosk(order.getId(), LockerAssignment.Purpose.DROP_OFF);
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
    }

    @Test
    void switchNeverReportedClosedTrustsTheCustomer() {
        door(false, false);
        compartment.setDoorSeenClosedAt(null);
        service.confirmAtKiosk(order.getId(), LockerAssignment.Purpose.DROP_OFF);
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
    }

    private void refusedOnPhone(String message) {
        assertThatThrownBy(() -> service.confirmByCustomer(customerId, order.getId(), LockerAssignment.Purpose.DROP_OFF))
                .isInstanceOf(BusinessException.class).hasMessage(message);
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.AWAITING_DROP_OFF);
    }

    /** L3-01: báo đã gửi đồ trên điện thoại cũng phải khớp công tắc cửa; câu nói không nhắc kiosk. */
    @Test
    void aPhoneDropOffMustMatchTheDoorToo() {
        door(true, true);
        refusedOnPhone("Ngăn L01-3 đang mở khóa. Kéo cửa ra, bỏ đồ vào, đóng chặt cửa rồi bấm lại.");
        door(false, true);
        refusedOnPhone("Cửa ngăn L01-3 còn mở. Đóng chặt cửa rồi bấm lại.");
        door(true, false);
        refusedOnPhone("Tủ chưa thấy cửa ngăn L01-3 được kéo ra. Bấm mở lại ngăn, bỏ đồ vào, đóng chặt cửa rồi bấm lại;"
                + " đã bỏ đồ rồi thì gọi cửa hàng.");
        assignment.setLastClosedAt(OPENED.plusSeconds(20));
        service.confirmByCustomer(customerId, order.getId(), LockerAssignment.Purpose.DROP_OFF);
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
    }

    @Test
    void aPhoneDropOffIsTrustedWhenTheDoorCannotBeChecked() {
        door(false, true);
        when(devices.isLockerOnline(lockerId)).thenReturn(false);
        service.confirmByCustomer(customerId, order.getId(), LockerAssignment.Purpose.DROP_OFF);
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
        job.setStage(LaundryJob.Stage.AWAITING_DROP_OFF);
        job.setDroppedOffAt(null);
        when(devices.isLockerOnline(lockerId)).thenReturn(true);
        compartment.setDoorSeenClosedAt(null);
        service.confirmByCustomer(customerId, order.getId(), LockerAssignment.Purpose.DROP_OFF);
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.DROPPED_OFF);
    }

    @Test
    void pickUpIsCheckedToo() {
        job.setStage(LaundryJob.Stage.READY);
        job.setReadyAt(OPENED.minusSeconds(3600));
        assignment.setPurpose(LockerAssignment.Purpose.PICK_UP);
        door(true, true);
        refused(LockerAssignment.Purpose.PICK_UP,
                "Ngăn L01-3 đang mở khóa, kéo cửa ra lấy đồ rồi đóng lại. Kiosk tự ghi nhận khi cửa đóng.");
        door(true, false);
        refused(LockerAssignment.Purpose.PICK_UP, "Tủ không thấy cửa ngăn L01-3 được kéo ra. Chưa lấy đồ thì bấm Mở lại ngăn;"
                + " đã lấy đồ rồi thì gọi nhân viên.");
        assertThat(job.getStage()).isEqualTo(LaundryJob.Stage.READY);
    }
}
