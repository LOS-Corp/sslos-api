package com.laundry.assisted;

import com.laundry.order.QrCodes;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Dữ liệu giặt hộ của một đơn, gắn vào {@code OrderView.laundry}. */
@Component
@RequiredArgsConstructor
public class LaundryViews {

    private final LaundryJobRepository jobs;
    private final LockerAssignmentRepository assignments;
    private final LockerAllocator allocator;
    private final QrCodes qr;
    private final JdbcTemplate jdbc;
    private final com.laundry.attachment.AttachmentService attachments;
    private final com.laundry.user.UserRepository users;
    private final LaundryMachineRunRepository runs;
    private final com.laundry.machine.MachineRepository machines;

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class ItemView {
        private final String type;
        private final String description;
        private final BigDecimal quantity;
        private final long unitPrice;
        private final long amount;

        public ItemView(String type, String description, BigDecimal quantity, long unitPrice, long amount) {
            this.type = type;
            this.description = description;
            this.quantity = quantity;
            this.unitPrice = unitPrice;
            this.amount = amount;
        }
    }

    /**
     * Ảnh đồ giặt hộ. {@code url}: đọc trực tiếp ngắn hạn (R2 presigned); {@code null} thì đọc qua
     * {@code /api/laundry/orders/{orderId}/photos/{id}} (khách) hoặc {@code /api/staff/laundry-jobs/{orderId}/photos/{id}}.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class PhotoView {
        private final UUID id;
        private final String purpose;
        private final String note;
        private final String contentType;
        private final Instant createdAt;
        private final String url;

        public PhotoView(UUID id, String purpose, String note, String contentType, Instant createdAt, String url) {
            this.id = id;
            this.purpose = purpose;
            this.note = note;
            this.contentType = contentType;
            this.createdAt = createdAt;
            this.url = url;
        }
    }

    /** Vé locker. {@code ticketToken} (nội dung QR) chỉ trả cho chủ đơn. */
    /** {@code openCount} / {@code lastOpenedAt}: ngăn đã được mở bao nhiêu lần, lần gần nhất lúc nào. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TicketView {
        private final UUID id;
        private final LockerAssignment.Purpose purpose;
        private final String compartment;
        private final Instant validFrom;
        private final Instant validUntil;
        private final boolean active;
        private final Instant usedAt;
        private final String ticketToken;
        private final int openCount;
        private final Instant lastOpenedAt;

        public TicketView(UUID id, LockerAssignment.Purpose purpose, String compartment, Instant validFrom, Instant validUntil, boolean active, Instant usedAt, String ticketToken, int openCount, Instant lastOpenedAt) {
            this.id = id;
            this.purpose = purpose;
            this.compartment = compartment;
            this.validFrom = validFrom;
            this.validUntil = validUntil;
            this.active = active;
            this.usedAt = usedAt;
            this.ticketToken = ticketToken;
            this.openCount = openCount;
            this.lastOpenedAt = lastOpenedAt;
        }
    }

    /** Một lần chạy máy giặt / sấy thật của đơn. {@code authorizedUntil}: hạn bấm START khi còn AUTHORIZED. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class MachineRunView {
        private final UUID id;
        private final LaundryJob.Step step;
        private final UUID machineId;
        private final String machineCode;
        private final String machineName;
        private final BigDecimal capacityKg;
        private final LaundryMachineRun.Status status;
        private final int cycleMinutes;
        private final Instant authorizedUntil;
        private final Instant startedAt;
        private final Instant expectedEndAt;
        private final Instant finishedAt;
        private final String failureReason;

        public MachineRunView(UUID id, LaundryJob.Step step, UUID machineId, String machineCode, String machineName, BigDecimal capacityKg, LaundryMachineRun.Status status, int cycleMinutes, Instant authorizedUntil, Instant startedAt, Instant expectedEndAt, Instant finishedAt, String failureReason) {
            this.id = id;
            this.step = step;
            this.machineId = machineId;
            this.machineCode = machineCode;
            this.machineName = machineName;
            this.capacityKg = capacityKg;
            this.status = status;
            this.cycleMinutes = cycleMinutes;
            this.authorizedUntil = authorizedUntil;
            this.startedAt = startedAt;
            this.expectedEndAt = expectedEndAt;
            this.finishedAt = finishedAt;
            this.failureReason = failureReason;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LaundryView {
        private final LaundryJob.Stage stage;
        private final LaundryJob.Step processingStep;
        private final boolean express;
        private final boolean ironingRequested;
        private final String customerNote;
        private final Instant dropOffDeadlineAt;
        private final Instant droppedOffAt;
        private final Instant receivedAt;
        private final BigDecimal measuredWeightKg;
        private final BigDecimal billableWeightKg;
        private final long pricePerKg;
        private final int expressSurchargePercent;
        private final long minimumAmount;
        private final Long quotedAmount;
        private final Instant dueAt;
        private final Instant readyAt;
        private final Instant freeStorageUntil;
        private final long storageFeeAmount;
        private final Instant pickedUpAt;
        private final Instant complaintDeadlineAt;
        private final String staffNote;
        private final String conditionNote;
        private final Instant acceptedAt;
        private final String acceptedByName;
        private final List<ItemView> items;
        private final List<TicketView> tickets;
        private final List<PhotoView> photos;
        private final List<MachineRunView> machineRuns;

        public LaundryView(LaundryJob.Stage stage, LaundryJob.Step processingStep, boolean express, boolean ironingRequested, String customerNote, Instant dropOffDeadlineAt, Instant droppedOffAt, Instant receivedAt, BigDecimal measuredWeightKg, BigDecimal billableWeightKg, long pricePerKg, int expressSurchargePercent, long minimumAmount, Long quotedAmount, Instant dueAt, Instant readyAt, Instant freeStorageUntil, long storageFeeAmount, Instant pickedUpAt, Instant complaintDeadlineAt, String staffNote, String conditionNote, Instant acceptedAt, String acceptedByName, List<ItemView> items, List<TicketView> tickets, List<PhotoView> photos, List<MachineRunView> machineRuns) {
            this.stage = stage;
            this.processingStep = processingStep;
            this.express = express;
            this.ironingRequested = ironingRequested;
            this.customerNote = customerNote;
            this.dropOffDeadlineAt = dropOffDeadlineAt;
            this.droppedOffAt = droppedOffAt;
            this.receivedAt = receivedAt;
            this.measuredWeightKg = measuredWeightKg;
            this.billableWeightKg = billableWeightKg;
            this.pricePerKg = pricePerKg;
            this.expressSurchargePercent = expressSurchargePercent;
            this.minimumAmount = minimumAmount;
            this.quotedAmount = quotedAmount;
            this.dueAt = dueAt;
            this.readyAt = readyAt;
            this.freeStorageUntil = freeStorageUntil;
            this.storageFeeAmount = storageFeeAmount;
            this.pickedUpAt = pickedUpAt;
            this.complaintDeadlineAt = complaintDeadlineAt;
            this.staffNote = staffNote;
            this.conditionNote = conditionNote;
            this.acceptedAt = acceptedAt;
            this.acceptedByName = acceptedByName;
            this.items = items;
            this.tickets = tickets;
            this.photos = photos;
            this.machineRuns = machineRuns;
        }
    }

    /**
     * @param withTickets kèm nội dung QR của vé (chỉ chủ đơn)
     * @param withStaffNote kèm ghi chú nội bộ của nhân viên
     */
    @Transactional(readOnly = true)
    public LaundryView view(UUID orderId, boolean withTickets, boolean withStaffNote) {
        LaundryJob j = jobs.findById(orderId).orElse(null);
        if (j == null) return null;
        List<ItemView> items = jdbc.query("""
                select line_type, description, quantity, unit_price, amount from laundry_job_items
                where order_id = ? order by created_at, id
                """, (rs, i) -> new ItemView(rs.getString(1), rs.getString(2), rs.getBigDecimal(3), rs.getLong(4),
                rs.getLong(5)), orderId);
        List<TicketView> tickets = assignments.findByOrderIdOrderByCreatedAt(orderId).stream()
                .map(a -> new TicketView(a.getId(), a.getPurpose(), allocator.place(a.getCompartmentId()).label(),
                        a.getValidFrom(), a.getValidUntil(), a.isActive(), a.getUsedAt(),
                        withTickets && a.isActive() ? qr.lockerTicketToken(a.getId()) : null, a.getOpenCount(),
                        a.getLastOpenedAt()))
                .toList();
        return new LaundryView(j.getStage(), j.getProcessingStep(), j.isExpress(), j.isIroningRequested(),
                j.getCustomerNote(), j.getDropOffDeadlineAt(), j.getDroppedOffAt(), j.getReceivedAt(),
                j.getMeasuredWeightKg(), j.getBillableWeightKg(), j.getPricePerKg(), j.getExpressSurchargePercent(),
                j.getMinimumAmount(), j.getQuotedAmount(), j.getDueAt(), j.getReadyAt(), j.getFreeStorageUntil(),
                j.getStorageFeeAmount(), j.getPickedUpAt(), j.getComplaintDeadlineAt(),
                withStaffNote ? j.getStaffNote() : null, j.getConditionNote(), j.getAcceptedAt(),
                j.getAcceptedBy() == null ? null : users.findById(j.getAcceptedBy()).map(u -> u.getFullName()).orElse(null),
                items, tickets, photos(orderId), machineRuns(orderId));
    }

    private List<MachineRunView> machineRuns(UUID orderId) {
        return runs.findByOrderIdOrderByCreatedAt(orderId).stream().map(r -> {
            var m = machines.findById(r.getMachineId()).orElse(null);
            return new MachineRunView(r.getId(), r.getStep(), r.getMachineId(), m == null ? "?" : m.getCode(),
                    m == null ? null : m.getDisplayName(), m == null ? null : m.getCapacityKg(), r.getStatus(), r.getCycleMinutes(), r.getAuthorizedUntil(),
                    r.getStartedAt(), r.getExpectedEndAt(), r.getFinishedAt(), r.getFailureReason());
        }).toList();
    }

    private List<PhotoView> photos(UUID orderId) {
        return attachments.of(LaundryPhotoService.OWNER_TYPE, orderId).stream()
                .filter(a -> LaundryPhotoService.PURPOSES.contains(a.getPurpose()))
                .map(a -> new PhotoView(a.getId(), a.getPurpose(), a.getNote(), a.getContentType(), a.getCreatedAt(),
                        attachments.directUrl(a)))
                .toList();
    }
}
