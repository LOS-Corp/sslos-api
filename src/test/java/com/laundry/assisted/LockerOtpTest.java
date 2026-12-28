package com.laundry.assisted;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.locker.LockerCompartmentRepository;
import com.laundry.notification.NotificationService;
import com.laundry.order.BookingSupport;
import com.laundry.order.Order;
import com.laundry.order.OrderEventLog;
import com.laundry.order.OrderRepository;
import com.laundry.order.QrCodes;
import com.laundry.payment.PaymentService;
import com.laundry.realtime.RealtimePublisher;
import com.laundry.store.StoreService;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P3: mã mở tủ 6 số của vé gửi / nhận đồ, tra mã tại kiosk và chặn đoán mã theo kiosk. */
class LockerOtpTest {
    private static final Instant NOW = Instant.parse("2026-12-19T03:00:00Z");

    private final QrCodes qr = new QrCodes("bi-mat-test");
    private final UUID kiosk = UUID.randomUUID();

    /** Đồng hồ chỉnh được để thử hết hạn khóa. */
    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(NOW);

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        void advance(Duration d) {
            now.set(now.get().plus(d));
        }
    }

    // ---------------------------------------------------------------- sinh mã

    @Test
    void otpIsSixDigitsAndStablePerTicket() {
        for (int i = 0; i < 200; i++) {
            UUID id = UUID.randomUUID();
            String otp = qr.lockerOtp(id, 0);
            assertThat(otp).matches("\\d{6}");
            assertThat(qr.lockerOtp(id, 0)).isEqualTo(otp);
            assertThat(new QrCodes("bi-mat-test").lockerOtp(id, 0)).isEqualTo(otp);
        }
        UUID id = UUID.randomUUID();
        assertThat(new QrCodes("bi-mat-khac").lockerOtp(id, 0)).isNotEqualTo(qr.lockerOtp(id, 0));
    }

    @Test
    void storedHashGivesBackPlainCodeIncludingVariants() {
        UUID id = UUID.randomUUID();
        String v2 = qr.lockerOtp(id, 2);
        assertThat(qr.lockerOtpOf(id, qr.lockerOtpHash(v2))).isEqualTo(v2);
        assertThat(qr.lockerOtpOf(id, null)).isNull();
        assertThat(qr.lockerOtpHash(v2)).isNotEqualTo(QrCodes.hash(v2)).hasSize(64);
        assertThat(QrCodes.groupOtp("012345")).isEqualTo("012 345");
    }

    @Test
    void allocatorIssuesCodeForDropOffAndPickUpButNotFoundItem() {
        LockerAssignmentRepository assignments = mock(LockerAssignmentRepository.class);
        LockerAllocator allocator = new LockerAllocator(mock(JdbcTemplate.class), assignments, qr,
                mock(RealtimePublisher.class), mock(DeviceCommandService.class), Clock.fixed(NOW, ZoneOffset.UTC));
        LockerAssignment found = new LockerAssignment();
        found.setPurpose(LockerAssignment.Purpose.FOUND_ITEM);
        allocator.issueOtp(found);
        assertThat(found.getOtpHash()).isNull();

        LockerAssignment pickUp = new LockerAssignment();
        pickUp.setPurpose(LockerAssignment.Purpose.PICK_UP);
        // Mã biến thể 0 trùng một vé đang hiệu lực khác: lấy biến thể 1.
        String taken = qr.lockerOtpHash(qr.lockerOtp(pickUp.getId(), 0));
        when(assignments.existsByOtpHashAndActiveTrue(anyString())).thenAnswer(inv -> taken.equals(inv.getArgument(0)));
        allocator.issueOtp(pickUp);
        assertThat(pickUp.getOtpHash()).isEqualTo(qr.lockerOtpHash(qr.lockerOtp(pickUp.getId(), 1)));
        assertThat(qr.lockerOtpOf(pickUp.getId(), pickUp.getOtpHash())).isEqualTo(qr.lockerOtp(pickUp.getId(), 1));
    }

    // ---------------------------------------------------------------- chặn đoán mã

    @Test
    void throttleLocksAfterFiveFailuresAndUnlocksLater() {
        MutableClock clock = new MutableClock();
        LockerCodeThrottle t = new LockerCodeThrottle(clock);
        for (int i = 0; i < LockerCodeThrottle.MAX_FAILURES - 1; i++) t.failed(kiosk, otp());
        t.check(kiosk);
        t.failed(kiosk, otp());
        assertThatThrownBy(() -> t.check(kiosk)).isInstanceOf(BusinessException.class)
                .hasMessageStartingWith("Nhập sai mã mở tủ nhiều lần, chờ 10 phút rồi thử lại.")
                .hasMessageContaining("mã đơn và 4 số cuối")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        t.check(UUID.randomUUID());
        clock.advance(Duration.ofMinutes(9).plusSeconds(30));
        assertThatThrownBy(() -> t.check(kiosk)).hasMessageContaining("chờ 1 phút");
        clock.advance(Duration.ofSeconds(31));
        t.check(kiosk);
    }

    @Test
    void theOrderCodeListIsBounded() {
        LockerCodeThrottle t = new LockerCodeThrottle(Clock.fixed(NOW, ZoneOffset.UTC));
        for (int i = 0; i < 4; i++) t.failedAtCheckIn(kiosk, "ABC234", "0000");
        for (int i = 0; i < LockerCodeThrottle.MAX_ORDER_CODES; i++) t.failedAtCheckIn(kiosk, "X" + i, "0000");
        assertThat(t.failedAtCheckIn(kiosk, "ABC234", "0000")).isEqualTo(4);
    }

    @Test
    void throttleForgetsOldFailuresAndSuccessClearsCount() {
        MutableClock clock = new MutableClock();
        LockerCodeThrottle t = new LockerCodeThrottle(clock);
        for (int i = 0; i < 4; i++) t.failed(kiosk, otp());
        clock.advance(LockerCodeThrottle.WINDOW.plusSeconds(1));
        t.failed(kiosk, otp());
        t.check(kiosk);
        for (int i = 0; i < 3; i++) t.failed(kiosk, otp());
        t.succeeded(kiosk);
        for (int i = 0; i < 4; i++) t.failed(kiosk, otp());
        t.check(kiosk);
    }

    // ---------------------------------------------------------------- kiosk tra mã

    private final OrderRepository orders = mock(OrderRepository.class);
    private final LaundryJobRepository jobs = mock(LaundryJobRepository.class);
    private final LockerAssignmentRepository assignments = mock(LockerAssignmentRepository.class);
    private final LockerAllocator allocator = mock(LockerAllocator.class);
    private final KioskCodeAlert codeAlert = mock(KioskCodeAlert.class);
    private LaundryService service;
    private LockerAssignment ticket;
    private Order order;

    @BeforeEach
    void setUp() {
        service = new LaundryService(orders, jobs, mock(LaundryPriceItemRepository.class), mock(LaundryMachineRunRepository.class),
                assignments, allocator, mock(BookingSupport.class), mock(StoreService.class), mock(PaymentService.class),
                mock(NotificationService.class), mock(OrderEventLog.class), mock(AuditService.class),
                mock(DeviceCommandService.class), mock(LockerCompartmentRepository.class), mock(UserRepository.class), qr,
                mock(JdbcTemplate.class), mock(ObjectMapper.class), Clock.fixed(NOW, ZoneOffset.UTC),
                new LockerCodeThrottle(Clock.fixed(NOW, ZoneOffset.UTC)), codeAlert,
                new KioskPayWatch(Clock.fixed(NOW, ZoneOffset.UTC)), com.laundry.issue.TestRefunds.saying(""));
        order = new Order();
        order.setId(UUID.randomUUID());
        order.setService(Order.Service.LAUNDRY);
        order.setStatus(Order.Status.CONFIRMED);
        LaundryJob job = new LaundryJob();
        job.setOrderId(order.getId());
        job.setStage(LaundryJob.Stage.READY);
        ticket = new LockerAssignment();
        ticket.setOrderId(order.getId());
        ticket.setCompartmentId(UUID.randomUUID());
        ticket.setPurpose(LockerAssignment.Purpose.PICK_UP);
        ticket.setOtpHash(qr.lockerOtpHash(qr.lockerOtp(ticket.getId(), 0)));
        // Vé đã hết hiệu lực ngay sau khi tra: dừng ở "Vé đã hết hiệu lực", không cần giả lập lệnh mở tủ.
        ticket.setActive(false);
        when(assignments.findByOtpHashAndActiveTrue(any())).thenAnswer(inv ->
                ticket.getOtpHash().equals(inv.getArgument(0)) ? Optional.of(ticket) : Optional.empty());
        when(assignments.findByTicketTokenHash(any())).thenAnswer(inv ->
                QrCodes.hash(qr.lockerTicketToken(ticket.getId())).equals(inv.getArgument(0)) ? Optional.of(ticket)
                        : Optional.empty());
        when(assignments.lock(ticket.getId())).thenReturn(Optional.of(ticket));
        when(orders.lock(order.getId())).thenReturn(Optional.of(order));
        when(jobs.locked(order.getId())).thenReturn(job);
        when(allocator.place(ticket.getCompartmentId())).thenReturn(new LockerAllocator.Place(UUID.randomUUID(), "L01", 4));
    }

    private int typed;

    /** Mỗi lần một mã khác: cùng mã gửi lại không bị đếm thêm (L2-02). */
    private String otp() {
        return String.format("%06d", ++typed);
    }

    private String wrong() {
        String code = otp();
        return code.equals(qr.lockerOtp(ticket.getId(), 0)) ? otp() : code;
    }

    private void wrongOtp() {
        wrongOtp(wrong());
    }

    private void wrongOtp(String code) {
        wrongOtp(code, ErrorCode.NOT_FOUND);
    }

    private void wrongOtp(String code, ErrorCode expected) {
        assertThatThrownBy(() -> service.scan(kiosk, null, null, null, code))
                .isInstanceOf(BusinessException.class).hasMessageContaining("ã mở tủ")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(expected);
    }

    @Test
    void kioskFindsTicketByOtp() {
        String grouped = QrCodes.groupOtp(qr.lockerOtp(ticket.getId(), 0));
        LaundryService.LockerScan r = service.scan(kiosk, null, null, null, grouped);
        assertThat(r.getOrder()).isSameAs(order);
        assertThat(r.getCompartment()).isEqualTo("L01-4");
        assertThatThrownBy(() -> service.scan(kiosk, null, null, null, "12ab56"))
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    }

    @Test
    void fiveWrongCodesLockTheKioskButQrStillWorks() {
        for (int i = 0; i < LockerCodeThrottle.MAX_FAILURES - 1; i++) wrongOtp();
        verify(codeAlert, never()).otpLocked(any());
        wrongOtp(wrong(), ErrorCode.TOO_MANY_REQUESTS); // lần làm khóa đã là lỗi khóa (T9-01)
        verify(codeAlert).otpLocked(kiosk);
        String right = qr.lockerOtp(ticket.getId(), 0);
        assertThatThrownBy(() -> service.scan(kiosk, null, null, null, right))
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        // Mã đơn + 4 số cuối vẫn dùng được (HT2-02): sai thì đếm riêng cho mã đơn đó.
        order.setGuestPhone("+84901231234");
        when(orders.findByCode("ABC234")).thenReturn(Optional.of(order));
        LaundryJob job = jobs.locked(order.getId());
        when(jobs.findById(order.getId())).thenReturn(Optional.of(job));
        when(assignments.findFirstByOrderIdAndPurposeAndActiveTrue(order.getId(), LockerAssignment.Purpose.PICK_UP))
                .thenReturn(Optional.of(ticket));
        assertThatThrownBy(() -> service.scan(kiosk, null, "ABC234", "0000", null))
                .hasMessageContaining("Còn 4 lần thử")
                .extracting(e -> ((BusinessException) e).code()).isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(service.scan(kiosk, null, "ABC234", "1234", null).getOrder()).isSameAs(order);
        // Mã đơn sai lần thứ năm ở màn tủ: lỗi khóa ngay ở lần đó.
        for (int i = 0; i < LockerCodeThrottle.MAX_FAILURES; i++) {
            ErrorCode expected = i < LockerCodeThrottle.MAX_FAILURES - 1 ? ErrorCode.NOT_FOUND : ErrorCode.TOO_MANY_REQUESTS;
            assertThatThrownBy(() -> service.scan(kiosk, null, "ABC234", "0000", null))
                    .extracting(e -> ((BusinessException) e).code()).isEqualTo(expected);
        }
        // Quét QR không bị chặn; kiosk khác không bị ảnh hưởng.
        assertThat(service.scan(kiosk, qr.lockerTicketToken(ticket.getId()), null, null, null).getOrder()).isSameAs(order);
        assertThat(service.scan(UUID.randomUUID(), null, null, null, right).getOrder()).isSameAs(order);
    }

    /** L2-02: màn tự gửi khi đủ 6 số rồi khách bấm "Mở tủ" là một lần sai, không phải hai. */
    @Test
    void resendingTheSameWrongCodeCountsOnce() {
        String code = wrong();
        for (int i = 0; i < 8; i++) wrongOtp(code);
        wrongOtp(code.substring(0, 3) + " " + code.substring(3));
        assertThatThrownBy(() -> service.scan(kiosk, null, null, null, code)).hasMessageContaining("Còn 4 lần thử");
        // Xen mã khác thì tính tiếp; đủ 5 lần vẫn khóa.
        String other = wrong();
        wrongOtp(other);
        wrongOtp(code);
        wrongOtp(other);
        verify(codeAlert, never()).otpLocked(any());
        wrongOtp(code, ErrorCode.TOO_MANY_REQUESTS);
        verify(codeAlert).otpLocked(kiosk);
    }

    @Test
    void theSameWrongCodeCountsAgainAfterTheWindow() {
        MutableClock clock = new MutableClock();
        LockerCodeThrottle t = new LockerCodeThrottle(clock);
        assertThat(t.failed(kiosk, "123456")).isEqualTo(4);
        assertThat(t.failed(kiosk, "123456")).isEqualTo(4);
        assertThat(t.failed(UUID.randomUUID(), "123456")).isEqualTo(4);
        clock.advance(LockerCodeThrottle.WINDOW.plusSeconds(1));
        assertThat(t.failed(kiosk, "123456")).isEqualTo(4);
        assertThat(t.failed(kiosk, "654321")).isEqualTo(3);
    }

    @Test
    void rightCodeClearsFailureCount() {
        for (int i = 0; i < LockerCodeThrottle.MAX_FAILURES - 1; i++) wrongOtp();
        service.scan(kiosk, null, null, null, qr.lockerOtp(ticket.getId(), 0));
        for (int i = 0; i < LockerCodeThrottle.MAX_FAILURES - 1; i++) wrongOtp();
        assertThat(service.scan(kiosk, null, null, null, qr.lockerOtp(ticket.getId(), 0)).getOrder()).isSameAs(order);
    }

    @Test
    void foundItemCompartmentCannotBeOpenedByCode() {
        ticket.setPurpose(LockerAssignment.Purpose.FOUND_ITEM);
        assertThatThrownBy(() -> service.scan(kiosk, null, null, null, qr.lockerOtp(ticket.getId(), 0)))
                .hasMessageStartingWith("Mã mở tủ không đúng hoặc đã hết hạn. Còn 4 lần thử.");
    }

    @Test
    void notificationCarriesGroupedCode() {
        ticket.setActive(true);
        assertThat(service.otpNote(Optional.of(ticket))).isEqualTo(" Mã mở tủ: "
                + QrCodes.groupOtp(qr.lockerOtp(ticket.getId(), 0)) + " (nhập tại kiosk nếu không quét được QR).");
        ticket.setOtpHash(null);
        assertThat(service.otpNote(Optional.of(ticket))).isEmpty();
        assertThat(service.otpNote(Optional.empty())).isEmpty();
    }

    // ---------------------------------------------------------------- chỉ chủ đơn thấy mã

    @Test
    void ticketViewShowsCodeOnlyToOwner() {
        ticket.setActive(true);
        LaundryJob job = new LaundryJob();
        job.setOrderId(order.getId());
        job.setStage(LaundryJob.Stage.READY);
        when(jobs.findAllById(List.of(order.getId()))).thenReturn(List.of(job));
        when(assignments.findByOrderIdInOrderByCreatedAt(List.of(order.getId()))).thenReturn(List.of(ticket));
        LaundryViews views = new LaundryViews(jobs, assignments, allocator, qr, mock(JdbcTemplate.class),
                mock(com.laundry.attachment.AttachmentService.class), mock(UserRepository.class),
                mock(LaundryMachineRunRepository.class), mock(com.laundry.machine.MachineRepository.class),
                mock(LockerCompartmentRepository.class));
        assertThat(views.view(order.getId(), true, false).getTickets().get(0).getOtp())
                .isEqualTo(qr.lockerOtp(ticket.getId(), 0));
        assertThat(views.view(order.getId(), false, true).getTickets().get(0).getOtp()).isNull();
        ticket.setActive(false);
        assertThat(views.view(order.getId(), true, false).getTickets().get(0).getOtp()).isNull();
    }
}
