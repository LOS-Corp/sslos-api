package com.laundry.issue;

import com.laundry.common.AssignedIdEntity;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.Immutable;

import java.time.Instant;
import java.util.UUID;

/**
 * Khoản hoàn tiền / bồi thường chủ cửa hàng ghi trên một phiếu báo lỗi gửi cửa hàng (bảng issue_compensations, V51). Mỗi
 * phiếu đúng một khoản, ghi xong không sửa: cộng ví thì có dòng sổ cái COMPENSATION trỏ về đây ({@code claim_id}).
 */
@Entity
@Table(name = "issue_compensations")
@Immutable
@Getter
@Setter
public class IssueCompensation extends AssignedIdEntity<UUID> {

    /** WALLET: cộng vào ví tài khoản người gửi. BANK_TRANSFER: chủ cửa hàng tự chuyển khoản ngoài hệ thống. CASH: trả tiền mặt tại cửa hàng (V55). */
    public enum Method { WALLET, BANK_TRANSFER, CASH }

    @Id
    private UUID id = UUID.randomUUID();
    private UUID issueId;
    private long amount;
    @Enumerated(EnumType.STRING)
    private Method method;
    private String note;
    private String transferReference;
    private UUID proofAttachmentId;
    /** Người nhận tiền mặt; chỉ có với {@link Method#CASH}. */
    private String recipientName;
    private UUID decidedBy;
    private Instant decidedAt;
}
