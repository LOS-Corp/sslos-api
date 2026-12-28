package com.laundry.device;

import com.laundry.audit.AuditService;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineAvailabilityChanged;
import com.laundry.machine.MachineRepository;
import com.laundry.notification.NotificationService;
import com.laundry.order.ReassignmentService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Map;

/**
 * Bo đang báo lỗi thì từ chối mọi khách cho tới khi được khởi động lại, nên máy phải ngừng bán dù lỗi xảy ra lúc nào
 * (mẻ giặt hộ hỏng, máy rảnh...). Lỗi giữa lượt của khách do {@link com.laundry.order.MachineRunService} xử lý; tới đây
 * máy đã là Lỗi thì thôi.
 */
@Component
@RequiredArgsConstructor
public class BoardFaultListener {

    private final MachineRepository machines;
    private final AuditService audit;
    private final ApplicationEventPublisher publisher;
    private final Clock clock;
    private final NotificationService notifications;
    private final ReassignmentService reassignment;

    @EventListener
    @Order(Ordered.LOWEST_PRECEDENCE)
    @Transactional
    public void onSnapshot(DeviceEvents.Snapshot e) {
        if (e.getMachineId() == null || !"ERROR".equalsIgnoreCase(e.getBody().path("status").asString(""))) return;
        // Bo lặp lại trạng thái vài giây một lần: xem trước khi khóa. Chỉ hỏi có / không, không nạp máy: nạp rồi thì MachineRunService
        // khóa máy sau đó trong cùng giao dịch sẽ báo lệch version nếu nhân viên vừa đổi trạng thái máy, và tin của bo bị bỏ (F10).
        if (!machines.existsByIdAndAdminStatusAndDeploymentStatus(e.getMachineId(), Machine.AdminStatus.ACTIVE,
                Machine.DeploymentStatus.ACTIVE)) return;
        Machine m = machines.lock(e.getMachineId()).get();
        if (!m.inService()) return;
        String error = BoardErrors.text(e.getBody().path("error").asString(""));
        String reason = "Máy tự báo lỗi" + (error.isBlank() ? "" : ": " + error);
        m.setAdminStatus(Machine.AdminStatus.ERROR);
        m.requireRetest(clock.instant());
        m.setStatusReason(reason);
        m.setStatusChangedAt(clock.instant());
        audit.system("MACHINE_STATUS_CHANGED", "machine", m.getId().toString(), reason,
                Map.of("status", "ACTIVE"), Map.of("status", "ERROR"));
        publisher.publishEvent(MachineAvailabilityChanged.boardFault(m.getId(), "Máy " + m.getCode() + " báo lỗi"));
        notifications.machineFault(m, error, "Máy đã ngừng nhận khách, cần kiểm tra rồi chạy self-test."
                + reassignment.faultHoldSummary(m.getId()));
    }
}
