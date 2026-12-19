package com.laundry.machine;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.UUID;

public interface PriceProfileSlotRepository extends JpaRepository<PriceProfileSlot, UUID> {

    List<PriceProfileSlot> findByProfileIdOrderByDisplayOrderAsc(UUID profileId);

    @Query("select s from PriceProfileSlot s order by s.profileId, s.displayOrder")
    List<PriceProfileSlot> listAll();
}
