package com.laundry.assisted;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface LaundryPriceItemRepository extends JpaRepository<LaundryPriceItem, UUID> {

    List<LaundryPriceItem> findAllByOrderByCategoryAscDisplayOrderAscNameAsc();

    List<LaundryPriceItem> findByActiveTrueOrderByCategoryAscDisplayOrderAscNameAsc();

    /** Nhóm theo kg đang dùng, giá cơ bản trước (dùng khi chưa đánh dấu giá cơ bản: lấy mục đầu tiên). */
    List<LaundryPriceItem> findByCategoryAndActiveTrueOrderByBaseDescDisplayOrderAscNameAsc(LaundryPriceItem.Category category);

    List<LaundryPriceItem> findByBaseTrue();

    boolean existsByCode(String code);
}
