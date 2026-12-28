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
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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

    /** Vé tủ trong danh sách của nhân viên: phần của {@link TicketView} mà danh sách hiện. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class TicketRow {
        private final boolean active;
        private final LockerAssignment.Purpose purpose;
        private final String compartment;

        public TicketRow(boolean active, LockerAssignment.Purpose purpose, String compartment) {
            this.active = active;
            this.purpose = purpose;
            this.compartment = compartment;
        }
    }

    /** Một dòng trong danh sách của nhân viên: cùng tên và giá trị với {@link LaundryView}, chỉ các trường danh sách hiện. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class LaundryRow {
        private final LaundryJob.Stage stage;
        private final String acceptedByName;
        private final Instant droppedOffAt;
        private final Instant dueAt;
        private final List<TicketRow> tickets;

        public LaundryRow(LaundryJob.Stage stage, String acceptedByName, Instant droppedOffAt, Instant dueAt, List<TicketRow> tickets) {
            this.stage = stage;
            this.acceptedByName = acceptedByName;
            this.droppedOffAt = droppedOffAt;
            this.dueAt = dueAt;
            this.tickets = tickets;
        }
    }

    /** Dòng danh sách theo mã đơn, đọc vé, ngăn và người tiếp nhận một lần cho cả trang. */
    @Transactional(readOnly = true)
    public Map<UUID, LaundryRow> rows(List<LaundryJob> list) {
        Map<UUID, List<LockerAssignment>> ticketsOf = new HashMap<>();
        Set<UUID> compartmentIds = new HashSet<>();
        for (LockerAssignment a : assignments.findByOrderIdInOrderByCreatedAt(list.stream().map(LaundryJob::getOrderId).toList())) {
            ticketsOf.computeIfAbsent(a.getOrderId(), k -> new ArrayList<>()).add(a);
            compartmentIds.add(a.getCompartmentId());
        }
        Map<UUID, String> labels = allocator.labels(compartmentIds);
        Map<UUID, String> names = names(list);
        Map<UUID, LaundryRow> result = new HashMap<>();
        for (LaundryJob j : list) {
            List<TicketRow> tickets = new ArrayList<>();
            for (LockerAssignment a : ticketsOf.getOrDefault(j.getOrderId(), List.of())) {
                tickets.add(new TicketRow(a.isActive(), a.getPurpose(), labels.get(a.getCompartmentId())));
            }
            result.put(j.getOrderId(), new LaundryRow(j.getStage(), names.get(j.getAcceptedBy()), j.getDroppedOffAt(), j.getDueAt(), tickets));
        }
        return result;
    }

    /**
     * @param withTickets kèm nội dung QR của vé (chỉ chủ đơn)
     * @param withStaffNote kèm ghi chú nội bộ của nhân viên
     */
    @Transactional(readOnly = true)
    public LaundryView view(UUID orderId, boolean withTickets, boolean withStaffNote) {
        return views(List.of(orderId), withTickets, withStaffNote).get(orderId);
    }

    /** Như {@link #view} cho nhiều đơn, theo mã đơn; đơn không phải giặt hộ thì không có trong kết quả. */
    @Transactional(readOnly = true)
    public Map<UUID, LaundryView> views(Collection<UUID> orderIds, boolean withTickets, boolean withStaffNote) {
        Map<UUID, LaundryView> result = new HashMap<>();
        if (orderIds.isEmpty()) return result;
        List<LaundryJob> list = jobs.findAllById(orderIds);
        if (list.isEmpty()) return result;
        List<UUID> ids = list.stream().map(LaundryJob::getOrderId).toList();
        Map<UUID, List<ItemView>> items = items(ids);
        Map<UUID, List<TicketView>> tickets = tickets(ids, withTickets);
        Map<UUID, List<PhotoView>> photos = photos(ids);
        Map<UUID, List<MachineRunView>> machineRuns = machineRuns(ids);
        Map<UUID, String> names = names(list);
        for (LaundryJob j : list) {
            UUID id = j.getOrderId();
            result.put(id, new LaundryView(j.getStage(), j.getProcessingStep(), j.isExpress(), j.isIroningRequested(),
                    j.getCustomerNote(), j.getDropOffDeadlineAt(), j.getDroppedOffAt(), j.getReceivedAt(),
                    j.getMeasuredWeightKg(), j.getBillableWeightKg(), j.getPricePerKg(), j.getExpressSurchargePercent(), j.getExpressFeeAmount(),
                    j.getMinimumAmount(), j.getQuotedAmount(), j.getDueAt(), j.getReadyAt(), j.getFreeStorageUntil(),
                    j.getStorageFeePerDay(), j.getStorageFeeAmount(), j.getPickedUpAt(), j.getComplaintDeadlineAt(),
                    withStaffNote ? j.getStaffNote() : null, j.getConditionNote(), j.getAcceptedAt(),
                    names.get(j.getAcceptedBy()),
                    items.getOrDefault(id, List.of()), tickets.getOrDefault(id, List.of()), photos.getOrDefault(id, List.of()),
                    machineRuns.getOrDefault(id, List.of()),
                    withStaffNote ? Long.valueOf(j.getVersion()) : null, withStaffNote ? j.getAcceptedBy() : null));
        }
        return result;
    }

    /** Tên người tiếp nhận, theo mã tài khoản. */
    private Map<UUID, String> names(List<LaundryJob> list) {
        Map<UUID, String> names = new HashMap<>();
        for (User u : users.findAllWithRoles(list.stream().map(LaundryJob::getAcceptedBy).filter(Objects::nonNull).distinct().toList())) {
            names.put(u.getId(), u.getFullName());
        }
        return names;
    }

    private Map<UUID, List<ItemView>> items(List<UUID> orderIds) {
        Map<UUID, List<ItemView>> result = new HashMap<>();
        String sql = "select order_id, line_type, description, quantity, unit_price, amount from laundry_job_items\n"
                + "where order_id in (" + String.join(",", Collections.nCopies(orderIds.size(), "?")) + ") order by created_at, id\n";
        jdbc.query(sql, (RowCallbackHandler) rs -> result.computeIfAbsent(rs.getObject(1, UUID.class), k -> new ArrayList<>())
                .add(new ItemView(rs.getString(2), rs.getString(3), rs.getBigDecimal(4), rs.getLong(5), rs.getLong(6))), orderIds.toArray());
        return result;
    }

    private Map<UUID, List<TicketView>> tickets(List<UUID> orderIds, boolean withTickets) {
        List<LockerAssignment> list = assignments.findByOrderIdInOrderByCreatedAt(orderIds);
        Set<UUID> compartmentIds = new HashSet<>();
        for (LockerAssignment a : list) compartmentIds.add(a.getCompartmentId());
        Map<UUID, String> labels = allocator.labels(compartmentIds);
        Map<UUID, com.laundry.locker.LockerCompartment> doors = new HashMap<>();
        for (com.laundry.locker.LockerCompartment c : compartments.findAllById(compartmentIds)) {
            if (c.getStateUpdatedAt() != null) doors.put(c.getId(), c);
        }
        Map<UUID, List<TicketView>> result = new HashMap<>();
        for (LockerAssignment a : list) {
            String token = withTickets && a.isActive() ? qr.lockerTicketToken(a.getId()) : null;
            String otp = withTickets && a.isActive() ? qr.lockerOtpOf(a.getId(), a.getOtpHash()) : null;
            com.laundry.locker.LockerCompartment door = doors.get(a.getCompartmentId());
            result.computeIfAbsent(a.getOrderId(), k -> new ArrayList<>()).add(new TicketView(a.getId(), a.getPurpose(),
                    labels.get(a.getCompartmentId()), a.getValidFrom(), a.getValidUntil(), a.isActive(), a.getUsedAt(),
                    token, a.getOpenCount(), a.getLastOpenedAt(),
                    door == null ? null : door.getDoorClosed(), door == null ? null : door.getUnlocked(),
                    door == null ? null : door.getStateUpdatedAt(), otp));
        }
        return result;
    }

    private Map<UUID, List<MachineRunView>> machineRuns(List<UUID> orderIds) {
        List<LaundryMachineRun> runList = runs.findByOrderIdInOrderByCreatedAt(orderIds);
        Map<UUID, Machine> used = new HashMap<>();
        for (Machine m : machines.findAllById(runList.stream().map(LaundryMachineRun::getMachineId).distinct().toList())) {
            used.put(m.getId(), m);
        }
        Map<UUID, List<MachineRunView>> result = new HashMap<>();
        for (LaundryMachineRun r : runList) {
            Machine m = used.get(r.getMachineId());
            result.computeIfAbsent(r.getOrderId(), k -> new ArrayList<>()).add(new MachineRunView(r.getId(), r.getStep(), r.getMachineId(),
                    m == null ? "?" : m.getCode(),
                    m == null ? null : m.getDisplayName(), m == null ? null : m.getCapacityKg(), r.getStatus(), r.getCycleMinutes(), r.getAuthorizedUntil(),
                    r.getStartedAt(), r.getExpectedEndAt(), r.getFinishedAt(), r.getFailureReason()));
        }
        return result;
    }

    private Map<UUID, List<PhotoView>> photos(List<UUID> orderIds) {
        Map<UUID, List<PhotoView>> result = new HashMap<>();
        for (Attachment a : attachments.of(LaundryPhotoService.OWNER_TYPE, orderIds)) {
            if (LaundryPhotoService.PURPOSES.contains(a.getPurpose())) {
                result.computeIfAbsent(a.getOwnerId(), k -> new ArrayList<>()).add(new PhotoView(a.getId(), a.getPurpose(), a.getNote(),
                        a.getContentType(), a.getCreatedAt(), attachments.directUrl(a)));
            }
        }
        return result;
    }
}
