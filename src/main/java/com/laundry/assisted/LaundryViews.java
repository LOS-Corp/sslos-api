package com.laundry.assisted;

import com.laundry.attachment.Attachment;
import com.laundry.machine.Machine;
import com.laundry.order.QrCodes;
import com.laundry.user.User;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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
    private final com.laundry.locker.LockerCompartmentRepository compartments;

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

    /**
     * Vé locker. {@code ticketToken} (nội dung QR) và {@code otp} (mã mở tủ 6 số, nhập tay tại kiosk) chỉ trả cho chủ đơn,
     * khi vé còn hiệu lực; vé đồ bỏ quên không có mã.
     */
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
        /** Trạng thái ngăn tủ báo gần nhất (UAT V2); null khi tủ chưa gửi trạng thái ngăn. */
        private final Boolean doorClosed;
        private final Boolean unlocked;
        private final Instant doorStateAt;
        private final String otp;

        public TicketView(UUID id, LockerAssignment.Purpose purpose, String compartment, Instant validFrom, Instant validUntil, boolean active, Instant usedAt, String ticketToken, int openCount, Instant lastOpenedAt, Boolean doorClosed, Boolean unlocked, Instant doorStateAt, String otp) {
            this.otp = otp;
            this.doorClosed = doorClosed;
            this.unlocked = unlocked;
            this.doorStateAt = doorStateAt;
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
        /** Phụ phí giặt nhanh cố định của đơn (đơn cũ tính theo %: 0, xem expressSurchargePercent). */
        private final long expressFeeAmount;
        private final long minimumAmount;
        private final Long quotedAmount;
        private final Instant dueAt;
        private final Instant readyAt;
        private final Instant freeStorageUntil;
        /** Phí giữ đồ mỗi ngày đang áp dụng; 0 = không tính phí, freeStorageUntil chỉ là mốc nên lấy đồ (UAT CU1-04). */
        private final long storageFeePerDay;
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
        /** Chỉ cho nhân viên: phiên bản đơn (gửi lại khi báo giá / ghi tình trạng) và người tiếp nhận (UAT A7a). */
        private final Long version;
        private final UUID acceptedById;

        public LaundryView(LaundryJob.Stage stage, LaundryJob.Step processingStep, boolean express, boolean ironingRequested, String customerNote, Instant dropOffDeadlineAt, Instant droppedOffAt, Instant receivedAt, BigDecimal measuredWeightKg, BigDecimal billableWeightKg, long pricePerKg, int expressSurchargePercent, long expressFeeAmount, long minimumAmount, Long quotedAmount, Instant dueAt, Instant readyAt, Instant freeStorageUntil, long storageFeePerDay, long storageFeeAmount, Instant pickedUpAt, Instant complaintDeadlineAt, String staffNote, String conditionNote, Instant acceptedAt, String acceptedByName, List<ItemView> items, List<TicketView> tickets, List<PhotoView> photos, List<MachineRunView> machineRuns, Long version, UUID acceptedById) {
            this.version = version;
            this.acceptedById = acceptedById;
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
            this.expressFeeAmount = expressFeeAmount;
            this.minimumAmount = minimumAmount;
            this.quotedAmount = quotedAmount;
            this.dueAt = dueAt;
            this.readyAt = readyAt;
            this.freeStorageUntil = freeStorageUntil;
            this.storageFeePerDay = storageFeePerDay;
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
        Optional<LaundryJob> foundJob = jobs.findById(orderId);
        if (!foundJob.isPresent()) return null;
        LaundryJob j = foundJob.get();
        String itemSql = "select line_type, description, quantity, unit_price, amount from laundry_job_items\n"
                + "where order_id = ? order by created_at, id\n";
        List<ItemView> items = jdbc.query(itemSql, new RowMapper<ItemView>() {
            @Override
            public ItemView mapRow(ResultSet rs, int rowNum) throws SQLException {
                String type = rs.getString(1);
                String description = rs.getString(2);
                BigDecimal quantity = rs.getBigDecimal(3);
                long unitPrice = rs.getLong(4);
                long amount = rs.getLong(5);
                return new ItemView(type, description, quantity, unitPrice, amount);
            }
        }, orderId);
        List<LockerAssignment> assignmentList = assignments.findByOrderIdOrderByCreatedAt(orderId);
        List<TicketView> tickets = new ArrayList<>();
        for (LockerAssignment a : assignmentList) {
            String compartment = allocator.place(a.getCompartmentId()).label();
            String token = withTickets && a.isActive() ? qr.lockerTicketToken(a.getId()) : null;
            String otp = withTickets && a.isActive() ? qr.lockerOtpOf(a.getId(), a.getOtpHash()) : null;
            Optional<com.laundry.locker.LockerCompartment> comp = compartments.findById(a.getCompartmentId());
            boolean known = comp.isPresent() && comp.get().getStateUpdatedAt() != null;
            tickets.add(new TicketView(a.getId(), a.getPurpose(), compartment,
                    a.getValidFrom(), a.getValidUntil(), a.isActive(), a.getUsedAt(),
                    token, a.getOpenCount(),
                    a.getLastOpenedAt(),
                    known ? comp.get().getDoorClosed() : null, known ? comp.get().getUnlocked() : null,
                    known ? comp.get().getStateUpdatedAt() : null, otp));
        }
        String acceptedByName = null;
        if (j.getAcceptedBy() != null) {
            Optional<User> acceptedBy = users.findById(j.getAcceptedBy());
            if (acceptedBy.isPresent()) {
                acceptedByName = acceptedBy.get().getFullName();
            }
        }
        return new LaundryView(j.getStage(), j.getProcessingStep(), j.isExpress(), j.isIroningRequested(),
                j.getCustomerNote(), j.getDropOffDeadlineAt(), j.getDroppedOffAt(), j.getReceivedAt(),
                j.getMeasuredWeightKg(), j.getBillableWeightKg(), j.getPricePerKg(), j.getExpressSurchargePercent(), j.getExpressFeeAmount(),
                j.getMinimumAmount(), j.getQuotedAmount(), j.getDueAt(), j.getReadyAt(), j.getFreeStorageUntil(),
                j.getStorageFeePerDay(), j.getStorageFeeAmount(), j.getPickedUpAt(), j.getComplaintDeadlineAt(),
                withStaffNote ? j.getStaffNote() : null, j.getConditionNote(), j.getAcceptedAt(),
                acceptedByName,
                items, tickets, photos(orderId), machineRuns(orderId),
                withStaffNote ? Long.valueOf(j.getVersion()) : null, withStaffNote ? j.getAcceptedBy() : null);
    }

    private List<MachineRunView> machineRuns(UUID orderId) {
        List<LaundryMachineRun> runList = runs.findByOrderIdOrderByCreatedAt(orderId);
        List<MachineRunView> result = new ArrayList<>();
        for (LaundryMachineRun r : runList) {
            Optional<Machine> foundMachine = machines.findById(r.getMachineId());
            Machine m = null;
            if (foundMachine.isPresent()) {
                m = foundMachine.get();
            }
            result.add(new MachineRunView(r.getId(), r.getStep(), r.getMachineId(), m == null ? "?" : m.getCode(),
                    m == null ? null : m.getDisplayName(), m == null ? null : m.getCapacityKg(), r.getStatus(), r.getCycleMinutes(), r.getAuthorizedUntil(),
                    r.getStartedAt(), r.getExpectedEndAt(), r.getFinishedAt(), r.getFailureReason()));
        }
        return result;
    }

    private List<PhotoView> photos(UUID orderId) {
        List<Attachment> all = attachments.of(LaundryPhotoService.OWNER_TYPE, orderId);
        List<PhotoView> result = new ArrayList<>();
        for (Attachment a : all) {
            if (LaundryPhotoService.PURPOSES.contains(a.getPurpose())) {
                result.add(new PhotoView(a.getId(), a.getPurpose(), a.getNote(), a.getContentType(), a.getCreatedAt(),
                        attachments.directUrl(a)));
            }
        }
        return result;
    }
}
