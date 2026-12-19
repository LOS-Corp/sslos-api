package com.laundry.assisted;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumSet;
import java.util.List;

/**
 * Vé gửi / nhận đồ đang hiệu lực được tạo trước khi có mã mở tủ (V47): gắn mã một lần khi ứng dụng khởi động, để chủ đơn
 * thấy mã ngay và GET đơn không phải ghi gì. Vé mới luôn có mã từ lúc tạo ({@link LockerAllocator#assign}).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class LockerOtpBackfill {

    private final LockerAssignmentRepository assignments;
    private final LockerAllocator allocator;

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void backfill() {
        List<LockerAssignment> missing = assignments.findByActiveTrueAndOtpHashIsNullAndPurposeIn(
                EnumSet.of(LockerAssignment.Purpose.DROP_OFF, LockerAssignment.Purpose.PICK_UP));
        for (LockerAssignment a : missing) {
            allocator.issueOtp(a);
            assignments.saveAndFlush(a);
        }
        if (!missing.isEmpty()) log.info("Đã gắn mã mở tủ cho {} vé đang hiệu lực", missing.size());
    }
}
