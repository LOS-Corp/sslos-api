package com.laundry.user;

import com.laundry.common.Search;
import com.laundry.security.Role;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface UserRepository extends JpaRepository<User, UUID> {

    /** Như findAllById nhưng quyền đọc cùng câu; findAllById đọc quyền riêng cho từng tài khoản. */
    @Query("select distinct u from User u left join fetch u.roles where u.id in :ids")
    List<User> findAllWithRoles(java.util.Collection<UUID> ids);

    /** Tài khoản đã xóa không tìm thấy được: đăng nhập, quên mật khẩu coi như email chưa có tài khoản. */
    @Query("select u from User u where lower(u.email) = lower(:email) and u.deletedAt is null")
    Optional<User> findByEmail(String email);

    Optional<User> findByPhone(String phone);

    @Query("select count(u) > 0 from User u where lower(u.email) = lower(:email)")
    boolean emailTaken(String email);

    boolean existsByPhone(String phone);

    /**
     * Khóa dòng tài khoản tới hết giao dịch: làm mới phiên và đăng xuất mọi phiên chạy lần lượt. Không chặn các bảng khác
     * trỏ tới tài khoản (nhật ký đăng nhập ghi ở giao dịch riêng).
     */
    @Query(value = "select cast(id as varchar) from users where id = :id for no key update", nativeQuery = true)
    String lockRow(UUID id);

    @Query(value = "select exists (select 1 from users where id = :id and deleted_at is not null)", nativeQuery = true)
    boolean deleted(UUID id);

    /** Tài khoản đã có đơn hoặc giao dịch ví. */
    @Query(value = "select exists (select 1 from orders where customer_id = :id)\n"
            + "    or exists (select 1 from wallet_transactions where user_id = :id)\n"
            + "    or exists (select 1 from wallet_withdrawals where user_id = :id)", nativeQuery = true)
    boolean hasActivity(UUID id);

    @Query("select distinct u from User u left join u.roles r\n"
            + "where (:role is null or r = :role) and (:status is null or u.status = :status)\n"
            + "  and (:q is null or cast(function('translate', lower(u.fullName), '" + Search.ACCENTED + "', '" + Search.PLAIN + "') as String) like concat('%', :q, '%')\n"
            + "       or lower(u.email) like lower(concat('%', :q, '%')) or u.phone like concat('%', :phone, '%'))\n")
    Page<User> search(Role role, User.Status status, String q, String phone, Pageable pageable);

    /**
     * Tài khoản đang hoạt động có ít nhất một vai trong {@code roles}: mỗi dòng {@code [id, vai]} (một tài khoản nhiều vai
     * thì nhiều dòng). Dùng cho thông báo vận hành tới nhân viên / chủ cửa hàng / quản trị viên.
     */
    @Query("select u.id, r from User u join u.roles r\n"
            + "where u.status = com.laundry.user.User.Status.ACTIVE and r in :roles")
    List<Object[]> activeWithRoles(Collection<Role> roles);
}
