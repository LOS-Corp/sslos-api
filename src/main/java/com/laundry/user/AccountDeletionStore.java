package com.laundry.user;

import com.laundry.order.QrCodes;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/** Đọc việc còn dở và dọn dữ liệu cá nhân ở các bảng ngoài users khi khách xóa tài khoản ({@link AccountDeletionService}). */
@Repository
@RequiredArgsConstructor
class AccountDeletionStore {

    private final JdbcTemplate jdbc;
    private final QrCodes codes;

    /** Đơn liên quan tới một việc còn dở. */
    @Getter
    @EqualsAndHashCode
    @ToString
    static final class OrderRef {
        private final UUID id;
        private final String code;
        private final String service;
        private final String status;

        OrderRef(UUID id, String code, String service, String status) {
            this.id = id;
            this.code = code;
            this.service = service;
            this.status = status;
        }
    }

    private static final RowMapper<OrderRef> ORDER = new RowMapper<OrderRef>() {
        @Override
        public OrderRef mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new OrderRef(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4));
        }
    };

    /** Đơn chưa kết thúc. Đơn giặt hộ còn mở tới khi khách lấy đồ, kể cả khi đồ đã chuyển ra kho (UNCLAIMED). */
    List<OrderRef> openOrders(UUID userId) {
        return jdbc.query("select id, code, service, status from orders\n"
                + "where customer_id = ? and status in ('HOLD', 'CONFIRMED', 'IN_PROGRESS') order by created_at", ORDER, userId);
    }

    /** Đơn có đồ bỏ quên cửa hàng đang giữ (trên kệ hoặc trong tủ). */
    List<OrderRef> foundItemOrders(UUID userId) {
        return jdbc.query("select id, code, service, status from orders o where customer_id = ?\n"
                + "  and exists (select 1 from found_items f where f.order_id = o.id and f.status = 'STORED')\n"
                + "order by created_at", ORDER, userId);
    }

    /** Đơn đã kết thúc mà ngăn tủ gửi / trả đồ vẫn còn giữ cho đơn đó. */
    List<OrderRef> closedOrdersInLocker(UUID userId) {
        return jdbc.query("select id, code, service, status from orders o where customer_id = ?\n"
                + "  and status not in ('HOLD', 'CONFIRMED', 'IN_PROGRESS')\n"
                + "  and exists (select 1 from locker_assignments a where a.order_id = o.id and a.active and a.purpose <> 'FOUND_ITEM')\n"
                + "order by created_at", ORDER, userId);
    }

    /** Đơn có khoản tiền về bị từ chối mà cửa hàng chưa chuyển trả (RejectedPaymentService): xóa rồi thì hết cách liên hệ. */
    List<OrderRef> unreturnedPaymentOrders(UUID userId) {
        return jdbc.query("select id, code, service, status from orders o where customer_id = ?\n"
                + "  and exists (select 1 from payments p where p.order_id = o.id and p.status = 'REJECTED' and p.settled_at is null)\n"
                + "order by created_at", ORDER, userId);
    }

    /** Tổng các khoản {@link #unreturnedPaymentOrders} nói tới của một đơn, đúng số biên nhận của đơn hiện (L1B-01). */
    long unreturnedAmount(UUID orderId) {
        return count("select coalesce(sum(amount), 0) from payments where order_id = ? and status = 'REJECTED' and settled_at is null", orderId);
    }

    /** Số tiền khả dụng và đang giữ trong ví: {@code [balance, held]}; chưa có ví thì 0. */
    long[] wallet(UUID userId) {
        List<long[]> rows = jdbc.query("select balance, held_balance from wallets where user_id = ?", new RowMapper<long[]>() {
            @Override
            public long[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                return new long[]{rs.getLong(1), rs.getLong(2)};
            }
        }, userId);
        return rows.isEmpty() ? new long[]{0, 0} : rows.get(0);
    }

    /** Tổng tiền các yêu cầu rút ví chưa xong; 0 = không có. */
    long pendingWithdrawals(UUID userId) {
        return count("select coalesce(sum(amount), 0) from wallet_withdrawals where user_id = ? and status = 'PENDING'", userId);
    }

    long openTickets(UUID userId) {
        return count("select count(*) from issue_reports where reporter_id = ? and status in ('OPEN', 'IN_PROGRESS')", userId);
    }

    private long count(String sql, UUID userId) {
        Long n = jdbc.queryForObject(sql, Long.class, userId);
        return n == null ? 0 : n;
    }

    /**
     * Xóa liên kết xác thực email / đặt lại mật khẩu và hộp thông báo; bỏ thiết bị, địa chỉ mạng của các phiên (dòng phiên đã
     * thu hồi giữ tới khi DataRetentionJob dọn); bỏ tài khoản ngân hàng ở yêu cầu rút không chi tiền. Yêu cầu rút đã chi giữ
     * nguyên để đối soát. Số điện thoại ở lượt dùng mã khuyến mãi đổi thành dấu một chiều.
     */
    void erase(UUID userId) {
        jdbc.update("delete from email_verification_tokens where user_id = ?", userId);
        jdbc.update("delete from password_reset_tokens where user_id = ?", userId);
        jdbc.update("delete from notifications where user_id = ?", userId);
        jdbc.update("update refresh_tokens set user_agent = null, ip_address = null where user_id = ?", userId);
        jdbc.update("update wallet_withdrawals set bank_account_number = 'Đã xóa', bank_account_name = 'Đã xóa'\n"
                + "where user_id = ? and status in ('REJECTED', 'CANCELLED')", userId);
        List<Object[]> marks = jdbc.query("select id, promotion_id, phone from promotion_redemptions\n"
                + "where customer_id = ? and phone is not null", new RowMapper<Object[]>() {
                    @Override
                    public Object[] mapRow(ResultSet rs, int rowNum) throws SQLException {
                        return new Object[]{codes.phoneMark(rs.getObject(2, UUID.class), rs.getString(3)),
                                rs.getObject(1, UUID.class)};
                    }
                }, userId);
        jdbc.batchUpdate("update promotion_redemptions set phone = ? where id = ?", marks);
    }
}
