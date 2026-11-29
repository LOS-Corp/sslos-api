package com.laundry.assisted;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LaundryPriceItemRepository extends JpaRepository<LaundryPriceItem, UUID> {

    List<LaundryPriceItem> findAllByOrderByCategoryAscDisplayOrderAscNameAsc();

    List<LaundryPriceItem> findByActiveTrueOrderByCategoryAscDisplayOrderAscNameAsc();

    Optional<LaundryPriceItem> findFirstByCategoryAndActiveTrue(LaundryPriceItem.Category category);

    boolean existsByCode(String code);
}
