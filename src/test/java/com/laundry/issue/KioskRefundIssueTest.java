package com.laundry.issue;

import com.laundry.assisted.LockerCodeThrottle;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.machine.MachineRepository;
import com.laundry.order.Order;
import com.laundry.order.OrderRepository;
import com.laundry.security.Actor;
import com.laundry.user.User;
import com.laundry.user.UserRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** UAT A2 (KIO-08, OWN-01): yêu cầu hoàn tiền ở kiosk phải có số điện thoại, gắn được vào đơn, và có mã để cửa hàng tìm. */
class KioskRefundIssueTest {

    final IssueReportRepository issues = mock(IssueReportRepository.class);
    final OrderRepository orders = mock(OrderRepository.class);
    final RefundTickets refunds = mock(RefundTickets.class);
    final UserRepository users = mock(UserRepository.class);
    final MovableClock clock = new MovableClock();
    final IssueControllers.KioskIssueController controller =
            new IssueControllers.KioskIssueController(issues, mock(MachineRepository.class), orders,
                    mock(IssueControllers.IssueWorkflow.class), refunds, users, new LockerCodeThrottle(clock));

    static final class MovableClock extends Clock {
        Instant now = Instant.parse("2026-12-25T03:00:00Z");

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
            return now;
        }
    }

    @BeforeEach
    void kiosk() {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new Actor.Kiosk(UUID.randomUUID(), "UAT-K1"), null, List.of()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void refundWithoutPhoneIsRefused() {
        assertThatThrownBy(() -> controller.create(new IssueControllers.KioskIssueController.CreateBody(
                IssueReport.Category.REFUND, null, "Đặt nhầm", " ", null)))
                .isInstanceOf(BusinessException.class);
        verify(issues, never()).saveAndFlush(any());
    }

    @Test
    void refundIsLinkedToTheOrderTheCustomerTyped() {
        Order order = new Order();
        when(orders.findByCode("27CTP3")).thenReturn(Optional.of(order));
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));

        IssueControllers.KioskIssueController.Created created = controller.create(new IssueControllers.KioskIssueController.CreateBody(
                IssueReport.Category.REFUND, null, "Máy không chạy", "0900000001", " 27ctp3 "));

        org.mockito.ArgumentCaptor<IssueReport> saved = org.mockito.ArgumentCaptor.forClass(IssueReport.class);
        verify(issues).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getOrderId()).isEqualTo(order.getId());
        assertThat(saved.getValue().getContactPhone()).isEqualTo("+84900000001");
        verify(refunds).requireNoOpenRequest(order.getId());
        assertThat(created.getReference()).isEqualTo(IssueControllers.reference(saved.getValue().getId()));
    }

    private static final String MISMATCH = "Số điện thoại không khớp với đơn này. Nhập số đã dùng khi đặt đơn, hoặc gọi nhân viên.";

    private IssueControllers.KioskIssueController.Created send(IssueReport.Category category, String phone, String code) {
        return controller.create(new IssueControllers.KioskIssueController.CreateBody(category, null, "Máy không chạy", phone, code));
    }

    private Order walkIn(String code, String phone) {
        Order order = new Order();
        order.setCode(code);
        order.setGuestPhone(phone);
        when(orders.findByCode(code)).thenReturn(Optional.of(order));
        return order;
    }

    /** VO-01: xin hoàn tiền phải đúng số của đơn kiosk; sai thì không tạo phiếu và không lộ đơn đã có phiếu nào. */
    @Test
    void refundNeedsThePhoneOfTheWalkInOrder() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        walkIn("27CTP3", "+84900000001");
        assertThatThrownBy(() -> send(IssueReport.Category.REFUND, "0900000002", "27CTP3"))
                .isInstanceOf(BusinessException.class).hasMessage(MISMATCH);
        verify(issues, never()).saveAndFlush(any());
        verify(refunds, never()).requireNoOpenRequest(any());
        send(IssueReport.Category.REFUND, "0900 000 001", "27CTP3");
        verify(issues).saveAndFlush(any());
    }

    @Test
    void refundOfAnAccountOrderNeedsTheAccountPhone() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        User user = new User();
        user.setPhone("+84907654321");
        when(users.findById(user.getId())).thenReturn(Optional.of(user));
        walkIn("27CTP3", null).setCustomerId(user.getId());
        assertThatThrownBy(() -> send(IssueReport.Category.REFUND, "0900000002", "27CTP3")).hasMessage(MISMATCH);
        send(IssueReport.Category.REFUND, "0907654321", "27CTP3");
        verify(issues).saveAndFlush(any());
    }

    @Test
    void tooManyWrongPhonesLockTheOrderForAWhile() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        walkIn("27CTP3", "+84900000001");
        walkIn("28CTP3", "+84900000001");
        for (int i = 1; i < LockerCodeThrottle.MAX_FAILURES; i++) {
            assertThatThrownBy(() -> send(IssueReport.Category.REFUND, "0900000002", "27CTP3")).hasMessage(MISMATCH);
        }
        assertThatThrownBy(() -> send(IssueReport.Category.REFUND, "0900000002", "27CTP3"))
                .hasMessage("Nhập sai mã đơn hoặc số điện thoại nhiều lần nên mã 27CTP3 tạm khóa. Chờ 10 phút rồi thử lại, hoặc gọi nhân viên.")
                .extracting("code").isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        // Đang khóa thì số đúng cũng bị chặn; đơn khác không bị ảnh hưởng.
        assertThatThrownBy(() -> send(IssueReport.Category.REFUND, "0900000001", "27CTP3"))
                .isInstanceOf(BusinessException.class).extracting("code").isEqualTo(ErrorCode.TOO_MANY_REQUESTS);
        verify(issues, never()).saveAndFlush(any());
        send(IssueReport.Category.REFUND, "0900000001", "28CTP3");
        clock.now = clock.now.plus(LockerCodeThrottle.LOCKOUT);
        send(IssueReport.Category.REFUND, "0900000001", "27CTP3");
        verify(issues, times(2)).saveAndFlush(any());
    }

    @Test
    void refundWithoutAnOrderCodeIsStillTaken() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        send(IssueReport.Category.REFUND, "0900000002", null);
        verify(issues).saveAndFlush(any());
    }

    /** VO-02: lỗi thanh toán phải để số, gắn được mã đơn, không đối chiếu số với đơn. */
    @Test
    void paymentIssueNeedsAPhoneAndTakesTheOrderCodeWithoutComparingPhones() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        Order order = walkIn("27CTP3", "+84900000001");
        assertThatThrownBy(() -> send(IssueReport.Category.PAYMENT, " ", "27CTP3"))
                .isInstanceOf(BusinessException.class).hasMessage("Để lại số điện thoại để cửa hàng liên hệ về khoản thanh toán");
        send(IssueReport.Category.PAYMENT, "0900000002", "27ctp3");
        org.mockito.ArgumentCaptor<IssueReport> saved = org.mockito.ArgumentCaptor.forClass(IssueReport.class);
        verify(issues).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getOrderId()).isEqualTo(order.getId());
    }

    /** UAT E1: cùng quy tắc số điện thoại với đặt máy (Phones.normalize). */
    @Test
    void phoneFollowsTheSharedRule() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        for (String wrong : new String[]{"0123456789", "09012345678", "090"}) {
            assertThatThrownBy(() -> controller.create(new IssueControllers.KioskIssueController.CreateBody(
                    IssueReport.Category.SERVICE, null, "Bẩn", wrong, null)))
                    .isInstanceOf(BusinessException.class).hasMessage(com.laundry.common.Phones.INVALID);
        }
        verify(issues, never()).saveAndFlush(any());
        controller.create(new IssueControllers.KioskIssueController.CreateBody(
                IssueReport.Category.SERVICE, null, "Bẩn", "006591234567", null));
        org.mockito.ArgumentCaptor<IssueReport> saved = org.mockito.ArgumentCaptor.forClass(IssueReport.class);
        verify(issues).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getContactPhone()).isEqualTo("+6591234567");
    }

    @Test
    void unknownOrderCodeIsReported() {
        when(orders.findByCode("XXXXXX")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> controller.create(new IssueControllers.KioskIssueController.CreateBody(
                IssueReport.Category.REFUND, null, "Đặt nhầm", "0900000001", "xxxxxx"))).isInstanceOf(BusinessException.class);
    }

    /** UAT E4: mô tả ít nhất 3 ký tự, không tính khoảng trắng hai đầu. */
    @Test
    void descriptionNeedsThreeCharacters() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        assertThatThrownBy(() -> controller.create(new IssueControllers.KioskIssueController.CreateBody(
                IssueReport.Category.SERVICE, null, " ab ", null, null)))
                .isInstanceOf(BusinessException.class).hasMessage("Mô tả sự cố cần ít nhất 3 ký tự");
        verify(issues, never()).saveAndFlush(any());
        controller.create(new IssueControllers.KioskIssueController.CreateBody(IssueReport.Category.SERVICE, null, "Bẩn", null, null));
        verify(issues).saveAndFlush(any());
    }

    @Test
    void otherIssuesStillAllowNoPhone() {
        when(issues.saveAndFlush(any())).thenAnswer(i -> i.getArgument(0));
        controller.create(new IssueControllers.KioskIssueController.CreateBody(IssueReport.Category.SERVICE, null, "Bẩn", null, null));
        verify(issues).saveAndFlush(any());
    }

    @Test
    void issueViewCarriesTheShortReference() {
        UUID id = UUID.fromString("313b9f7f-0000-0000-0000-000000000000");
        IssueControllers.IssueView view = new IssueControllers.IssueView(id, IssueReport.Category.REFUND, null, null, null, null, "x",
                IssueReport.Status.OPEN, null, null, null, null, IssueReport.ReporterRole.CUSTOMER, IssueReport.Target.STORE, "Khách", null, 50000L, false);
        assertThat(view.getReference()).isEqualTo("313B9F");
        assertThat(view.getOrderPaidAmount()).isEqualTo(50000L);
    }
}
