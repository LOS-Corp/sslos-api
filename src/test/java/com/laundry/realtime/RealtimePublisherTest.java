package com.laundry.realtime;

import com.laundry.locker.Locker;
import com.laundry.locker.LockerRepository;
import com.laundry.machine.Machine;
import com.laundry.machine.MachineRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Tin realtime chỉ gửi sau commit, mỗi máy / tủ một tin trong một transaction; tin theo đơn không bị mất. */
class RealtimePublisherTest {

    final SimpMessagingTemplate broker = mock(SimpMessagingTemplate.class);
    final MachineRepository machines = mock(MachineRepository.class);
    final LockerRepository lockers = mock(LockerRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final RealtimePublisher publisher = new RealtimePublisher(broker, machines, lockers, jdbc, Clock.systemUTC());
    final UUID machineId = UUID.randomUUID(), lockerId = UUID.randomUUID(), orderId = UUID.randomUUID();

    RealtimePublisherTest() {
        Machine m = new Machine();
        m.setCode("W01");
        when(machines.findById(machineId)).thenReturn(Optional.of(m));
        Locker l = new Locker();
        l.setCode("L01");
        when(lockers.findById(lockerId)).thenReturn(Optional.of(l));
    }

    @AfterEach
    void clear() {
        // Tài nguyên của publisher đã tự gỡ ở afterCompletion (commit()); chỉ còn bỏ synchronization.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static void commit() {
        List<TransactionSynchronization> syncs = TransactionSynchronizationManager.getSynchronizations();
        for (TransactionSynchronization s : syncs) {
            s.afterCommit();
        }
        for (TransactionSynchronization s : syncs) {
            s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        }
    }

    @Test
    void sendsOneMessagePerMachineAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        publisher.machineChanged(machineId, "RESERVED");
        publisher.machineChanged(machineId, "RESCHEDULED");
        verify(broker, never()).convertAndSend(anyString(), any(Object.class));
        commit();
        verify(broker, times(1)).convertAndSend(eq(RealtimeConfig.MACHINES), any(Object.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void orderChangeReachesItsMachinesAndLockersAfterCommit() {
        when(jdbc.queryForList(startsWith("select distinct machine_id"), eq(UUID.class), eq(orderId)))
                .thenReturn(List.of(machineId));
        when(jdbc.queryForList(startsWith("select distinct c.locker_id"), eq(UUID.class), eq(orderId)))
                .thenReturn(List.of(lockerId));
        TransactionSynchronizationManager.initSynchronization();
        publisher.orderChanged(orderId, "CANCELLED");
        publisher.orderChanged(orderId, "CANCELLED");
        commit();
        verify(broker, times(1)).convertAndSend(eq(RealtimeConfig.MACHINES), any(Object.class));
        verify(broker, times(1)).convertAndSend(eq(RealtimeConfig.LOCKERS), any(Object.class));
    }

    @Test
    void sendsImmediatelyWithoutTransaction() {
        publisher.machineChanged(machineId, "AVAILABLE");
        verify(broker).convertAndSend(eq(RealtimeConfig.MACHINES), any(Object.class));
    }
}
