package com.laundry.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderLegRepository extends JpaRepository<OrderLeg, UUID> {

    /** Lượt gián đoạn mà máy không hỏng, đã qua giờ giữ máy: đồ có thể còn trong lồng (UAT G4). */
    @Query(value = "select l.id from order_legs l join machine_reservations r on r.id = l.reservation_id"
            + " where l.status = 'INTERRUPTED' and l.started_at is not null and l.drum_check_due_at is null"
            + " and r.active and r.ends_at <= :now", nativeQuery = true)
    List<UUID> interruptedHoldOver(Instant now);

    /** Lượt hết giờ lấy đồ trên máy này mà nhân viên chưa xem lồng. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from OrderLeg l where l.machineId = :machineId and l.drumCheckDueAt is not null"
            + " and l.drumCheckedAt is null")
    List<OrderLeg> lockDrumChecks(UUID machineId);

    /**
     * Máy (trong {@code machineIds}) còn lượt chờ xem lồng: lồng có thể còn đồ của khách trước (UAT A3d). Cùng điều kiện với
     * {@link DrumCheckService#pending}: trong 24 giờ và chưa có khách sau chạy máy, nếu không nhân viên không thấy để bấm.
     */
    default List<UUID> machinesAwaitingDrumCheck(Collection<UUID> machineIds) {
        return machineIds.isEmpty() ? List.of()
                : machinesAwaitingDrumCheck(machineIds, Instant.now().minus(java.time.Duration.ofHours(24)));
    }

    @Query("select distinct l.machineId from OrderLeg l where l.machineId in :machineIds and l.drumCheckDueAt is not null"
            + " and l.drumCheckedAt is null and l.doneAt > :since"
            + " and not exists (select x.id from OrderLeg x where x.machineId = l.machineId and x.startedAt > l.doneAt)")
    List<UUID> machinesAwaitingDrumCheck(Collection<UUID> machineIds, Instant since);

    List<OrderLeg> findByOrderIdOrderByLegNo(UUID orderId);

    List<OrderLeg> findByOrderIdInOrderByLegNo(Collection<UUID> orderIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from OrderLeg l where l.id = :id")
    Optional<OrderLeg> lock(UUID id);

    /**
     * Chặng số {@code legNo} của đơn, khóa thẳng (không đọc thường trước): đọc rồi mới khóa thì Hibernate kiểm version lúc
     * nâng khóa và báo xung đột khi bo vừa ghi giờ xong (UAT KIO-18).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from OrderLeg l where l.orderId = :orderId and l.legNo = :legNo")
    Optional<OrderLeg> lockByOrderAndLegNo(UUID orderId, int legNo);

    /** Như {@link #onMachine} nhưng khóa thẳng các lượt (UAT KIO-18). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from OrderLeg l where l.machineId = :machineId and l.status in :statuses order by l.plannedStartAt")
    List<OrderLeg> lockOnMachine(UUID machineId, Collection<OrderLeg.Status> statuses);

    /** Đơn của chặng, để khóa đơn trước rồi mới khóa chặng. */
    @Query("select l.orderId from OrderLeg l where l.id = :id")
    Optional<UUID> orderIdOf(UUID id);

    @Query("select l from OrderLeg l where l.machineId = :machineId and l.status in :statuses order by l.plannedStartAt")
    List<OrderLeg> onMachine(UUID machineId, Collection<OrderLeg.Status> statuses);

    @Query("select l from OrderLeg l where l.status = :status")
    List<OrderLeg> withStatus(OrderLeg.Status status);

    @Query("select l from OrderLeg l where l.status = com.laundry.order.OrderLeg.Status.ACTIVATED\n"
            + "  and l.activationExpiresAt < :now\n")
    List<OrderLeg> activationExpired(Instant now);

    @Query("select l from OrderLeg l where l.status = com.laundry.order.OrderLeg.Status.AWAITING_UNLOAD\n"
            + "  and l.finishedAt < :before\n")
    List<OrderLeg> unloadOver(Instant before);

    /** Đơn giặt + sấy có máy giặt đã xong, đồ chưa sang máy sấy. */
    @Query("select w.orderId from OrderLeg w, OrderLeg d where d.orderId = w.orderId and w.legNo = 1 and d.legNo = 2"
            + " and w.status = com.laundry.order.OrderLeg.Status.AWAITING_UNLOAD and d.startDeadlineAt is not null"
            + " and d.status in (com.laundry.order.OrderLeg.Status.SCHEDULED, com.laundry.order.OrderLeg.Status.ACTIVATED)")
    List<UUID> washersAwaitingTransfer();

    /** Lượt chưa chạy của đơn đã trả tiền còn mở, máy không nhận khách được, khoảng giữ máy bắt đầu trước {@code before} ({@link FaultHold}). */
    @Query("select l.id from OrderLeg l, Order o, Machine m, MachineReservation r where o.id = l.orderId and m.id = l.machineId"
            + " and r.id = l.reservationId and l.status = com.laundry.order.OrderLeg.Status.SCHEDULED"
            + " and o.status in (com.laundry.order.Order.Status.CONFIRMED, com.laundry.order.Order.Status.IN_PROGRESS)"
            + " and (m.adminStatus <> com.laundry.machine.Machine.AdminStatus.ACTIVE"
            + " or m.deploymentStatus <> com.laundry.machine.Machine.DeploymentStatus.ACTIVE)"
            + " and r.startsAt <= :before order by r.startsAt")
    List<UUID> onStoppedMachineBefore(Instant before);

    /** Chặng sắp tới (chưa chạy) trong [from, to): dùng để chuyển máy khi máy mất kết nối. */
    @Query("select l from OrderLeg l where l.status = com.laundry.order.OrderLeg.Status.SCHEDULED\n"
            + "  and l.plannedStartAt < :to and l.plannedStartAt >= :from\n")
    List<OrderLeg> upcoming(Instant from, Instant to);
}
