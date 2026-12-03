package com.laundry.order;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MachineSwitchRepository extends JpaRepository<MachineSwitch, UUID> {

    Optional<MachineSwitch> findByPaymentIntentId(UUID paymentIntentId);

    List<MachineSwitch> findByOrderLegIdAndStatus(UUID orderLegId, MachineSwitch.Status status);
}
