package com.laundry.order;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

/** Một đơn dùng mã khuyến mãi (mỗi đơn tối đa một dòng). Bỏ mã / đơn hủy được trả mã thì dòng bị xoá, trả lại lượt. */
@Entity
@Table(name = "promotion_redemptions")
@Getter
@Setter
public class PromotionRedemption extends AssignedIdEntity<UUID> {

    @Id
    private UUID id = UUID.randomUUID();
    private UUID promotionId;
    private UUID orderId;
    /** Khách của đơn: tài khoản và / hoặc số điện thoại, để giới hạn số lượt mỗi khách. */
    private UUID customerId;
    /** Khách đã xóa tài khoản thì là {@link QrCodes#phoneMark}, không còn là số điện thoại. */
    private String phone;
    private long discountAmount;
    private Instant redeemedAt;
}
