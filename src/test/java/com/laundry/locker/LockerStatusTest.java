package com.laundry.locker;

import com.laundry.assisted.LockerAssignment;
import com.laundry.assisted.LockerAssignmentRepository;
import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceCommandService;
import com.laundry.order.BookingSupport;
import com.laundry.realtime.RealtimePublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** KT-11: nhân viên ngừng dùng từng ngăn, chủ cửa hàng đổi trạng thái tủ; bắt buộc lý do, có nhật ký. */
class LockerStatusTest {
    private final LockerRepository lockers = mock(LockerRepository.class);
    private final LockerCompartmentRepository compartments = mock(LockerCompartmentRepository.class);
    private final LockerAssignmentRepository assignments = mock(LockerAssignmentRepository.class);
    private final AuditService audit = mock(AuditService.class);
    private final LockerAdminController controller = new LockerAdminController(lockers, compartments, audit,
            mock(DeviceCommandService.class), assignments, mock(BookingSupport.class), mock(RealtimePublisher.class), mock(org.springframework.jdbc.core.JdbcTemplate.class));
    private final Locker locker = new Locker();
    private final LockerCompartment first = new LockerCompartment();

    @BeforeEach
    void setUp() {
        locker.setCode("L1");
        first.setLockerId(locker.getId());
        first.setCompartmentNo(1);
        when(lockers.findById(locker.getId())).thenReturn(Optional.of(locker));
        when(compartments.findByLockerIdOrderByCompartmentNo(locker.getId())).thenReturn(List.of(first));
        when(compartments.findByLockerIdAndCompartmentNo(locker.getId(), 1)).thenReturn(Optional.of(first));
        // Ngăn 1 đang giữ đồ của khách.
        when(assignments.findFirstByCompartmentIdAndActiveTrue(first.getId())).thenReturn(Optional.of(new LockerAssignment()));
    }

    private LockerAdminController.LockerView compartment(String status, String reason) {
        return controller.compartmentStatus(locker.getId(), 1, new LockerAdminController.CompartmentStatusBody(status, reason));
    }

    private LockerAdminController.LockerView cabinet(String status) {
        return controller.lockerStatus(locker.getId(), new LockerAdminController.LockerStatusBody(status, "Khóa điện bị kẹt"));
    }

    @Test
    void aCompartmentHoldingLaundryCanStillBeMarked() {
        assertThat(compartment("OUT_OF_SERVICE", " Khóa điện bị kẹt ").getCompartments().get(0).getAdminStatus()).isEqualTo("OUT_OF_SERVICE");
        verify(audit).user("LOCKER_COMPARTMENT_STATUS_CHANGED", "locker", locker.getId().toString(), "Khóa điện bị kẹt",
                Map.of("compartment", 1, "status", "ACTIVE"), Map.of("compartment", 1, "status", "OUT_OF_SERVICE"));
    }

    @Test
    void aReasonIsRequiredAndRepeatingTheSameStatusLeavesNoAudit() {
        assertThatThrownBy(() -> compartment("OUT_OF_SERVICE", " "))
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.REASON_REQUIRED));
        compartment("ACTIVE", "Đã sửa xong");
        verifyNoInteractions(audit);
    }

    @Test
    void aLockerHoldingLaundryCanBeMaintainedButNotRetired() {
        assertThatThrownBy(() -> cabinet("RETIRED")).hasMessageContaining("còn ngăn đang giữ cho khách (ngăn 1)")
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.CONFLICT));
        assertThat(locker.getAdminStatus()).isEqualTo("ACTIVE");
        assertThat(cabinet("MAINTENANCE").getAdminStatus()).isEqualTo("MAINTENANCE");
        when(assignments.findFirstByCompartmentIdAndActiveTrue(any())).thenReturn(Optional.empty());
        assertThat(cabinet("RETIRED").getAdminStatus()).isEqualTo("RETIRED");
    }
}
