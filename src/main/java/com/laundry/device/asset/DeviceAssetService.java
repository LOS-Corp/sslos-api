package com.laundry.device.asset;

import com.laundry.audit.AuditService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.device.DeviceAdminService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Tài sản của bo: model (hãng đi theo model), giá mua, hạn bảo hành, thông số — xác nhận khi duyệt hoặc sửa sau; và số
 * liệu hoàn vốn của máy đang gắn bo. Chỉ ghi các cột tài sản (V2), không đụng trạng thái liên kết của bo.
 */
@Service
@RequiredArgsConstructor
public class DeviceAssetService {

    private final NamedParameterJdbcTemplate jdbc;
    private final DeviceAdminService devices;
    private final MachineCatalogService catalog;
    private final AuditService audit;

    /** Thông tin xác nhận. warrantyUntil null = không có bảo hành. */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AssetInput {
        @NotNull
        private final UUID modelId;
        @NotNull
        @Min(0)
        @Max(10_000_000_000L)
        private final Long purchaseCost;
        private final LocalDate warrantyUntil;
        @Size(max = 500)
        private final String technicalSpecs;

        public AssetInput(UUID modelId, Long purchaseCost, LocalDate warrantyUntil, String technicalSpecs) {
            this.modelId = modelId;
            this.purchaseCost = purchaseCost;
            this.warrantyUntil = warrantyUntil;
            this.technicalSpecs = technicalSpecs;
        }
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class AssetView {
        private final String deviceId;
        private final UUID modelId;
        private final UUID brandId;
        private final String manufacturer;
        private final String model;
        private final String machineType;
        private final Long purchaseCost;
        private final LocalDate warrantyUntil;
        private final String technicalSpecs;
        private final Instant updatedAt;

        public AssetView(String deviceId, UUID modelId, UUID brandId, String manufacturer, String model, String machineType, Long purchaseCost, LocalDate warrantyUntil, String technicalSpecs, Instant updatedAt) {
            this.deviceId = deviceId;
            this.modelId = modelId;
            this.brandId = brandId;
            this.manufacturer = manufacturer;
            this.model = model;
            this.machineType = machineType;
            this.purchaseCost = purchaseCost;
            this.warrantyUntil = warrantyUntil;
            this.technicalSpecs = technicalSpecs;
            this.updatedAt = updatedAt;
        }
    }

    /**
     * Hoàn vốn tính từ lúc bo được gắn vào máy hiện tại (since). Doanh thu = giá các lượt máy đã chạy + gói sấy thêm
     * khách đã trả.
     */
    @Getter
    @EqualsAndHashCode
    @ToString
    public static final class StatsView {
        private final String deviceId;
        private final String machineCode;
        private final Instant since;
        private final int maintenanceCount;
        private final int rentalCount;
        private final long revenue;
        private final Long purchaseCost;
        private final Integer paybackPercent;
        private final Long remaining;

        public StatsView(String deviceId, String machineCode, Instant since, int maintenanceCount, int rentalCount, long revenue, Long purchaseCost, Integer paybackPercent, Long remaining) {
            this.deviceId = deviceId;
            this.machineCode = machineCode;
            this.since = since;
            this.maintenanceCount = maintenanceCount;
            this.rentalCount = rentalCount;
            this.revenue = revenue;
            this.purchaseCost = purchaseCost;
            this.paybackPercent = paybackPercent;
            this.remaining = remaining;
        }
    }

    private static final String SELECT = "select d.id, d.model_id, b.id as brand_id, b.name as brand, m.name as model, m.machine_type,\n"
            + "       d.purchase_cost_vnd, d.warranty_until, d.technical_specs, d.asset_updated_at\n"
            + "from devices d\n"
            + "left join machine_models m on m.id = d.model_id\n"
            + "left join machine_brands b on b.id = m.brand_id\n";

    /** Đọc một dòng tài sản bằng {@link #view(ResultSet)}. */
    private static final RowMapper<AssetView> ASSET_ROW = new RowMapper<AssetView>() {
        @Override
        public AssetView mapRow(ResultSet rs, int rowNum) throws SQLException {
            return view(rs);
        }
    };

    @Transactional(readOnly = true)
    public List<AssetView> list() {
        return jdbc.query(SELECT + " order by d.id", Map.of(), ASSET_ROW);
    }

    @Transactional(readOnly = true)
    public AssetView get(String deviceId) {
        List<AssetView> found = jdbc.query(SELECT + " where d.id = :id", Map.of("id", deviceId), ASSET_ROW);
        if (found.isEmpty()) {
            throw BusinessException.notFound("thiết bị");
        }
        return found.getFirst();
    }

    @Transactional
    public AssetView update(String deviceId, AssetInput input, String reason) {
        AssetView before = get(deviceId);
        MachineCatalogService.ModelView model = catalog.model(input.getModelId());
        String deviceType = jdbc.queryForObject("select device_type from devices where id = :id", Map.of("id", deviceId), String.class);
        if (model.getMachineType() != null && !model.getMachineType().equals(deviceType)) {
            String typeLabel = machineTypeLabel(model.getMachineType());
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Model " + model.getName() + " dành cho "
                    + typeLabel + ", không khớp loại thiết bị");
        }
        String specs = input.getTechnicalSpecs() == null || input.getTechnicalSpecs().isBlank() ? null : input.getTechnicalSpecs().trim();
        String sql = "update devices set model_id = :model, purchase_cost_vnd = :cost, warranty_until = :warranty,\n"
                + "                   technical_specs = :specs, asset_updated_at = now()\n"
                + "where id = :id\n";
        jdbc.update(sql, new MapSqlParameterSource("id", deviceId).addValue("model", input.getModelId())
                .addValue("cost", input.getPurchaseCost())
                .addValue("warranty", input.getWarrantyUntil() == null ? null : Date.valueOf(input.getWarrantyUntil()))
                .addValue("specs", specs));
        AssetView after = get(deviceId);
        audit.user("DEVICE_ASSET_CHANGED", "device", deviceId, reason, snapshot(before), snapshot(after));
        return after;
    }

    /** Duyệt bo (đối chiếu mã XT như cũ) và ghi tài sản trong cùng một giao dịch: thiếu một trong hai thì không có gì. */
    @Transactional
    public DeviceAdminService.DeviceView approve(String deviceId, String fingerprint, AssetInput input) {
        if (input != null) {
            requireWarrantyNotPast(input.getWarrantyUntil(), LocalDate.now(SHOP_ZONE));
        }
        DeviceAdminService.DeviceView approved = devices.approve(deviceId, fingerprint);
        if (input != null) {
            update(deviceId, input, "Xác nhận tài sản khi duyệt bo");
        }
        return approved;
    }

    static final ZoneId SHOP_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    static final String WARRANTY_PAST_MESSAGE =
            "Ngày hết bảo hành đã qua. Chọn ngày từ hôm nay trở đi, hoặc chọn Không có bảo hành.";

    /**
     * UAT B9d: duyệt bo mới mà ghi "còn bảo hành" thì hạn phải từ hôm nay trở đi. Sửa tài sản bo đã duyệt vẫn lưu được ngày
     * đã qua (bảo hành hết thật), nên quy tắc chỉ áp ở bước duyệt.
     */
    static void requireWarrantyNotPast(LocalDate warrantyUntil, LocalDate today) {
        if (warrantyUntil != null && warrantyUntil.isBefore(today)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, WARRANTY_PAST_MESSAGE);
        }
    }

    @Transactional(readOnly = true)
    public StatsView stats(String deviceId) {
        AssetView asset = get(deviceId);
        String linkSql = "select d.machine_id, mc.code, d.approved_at,\n"
                + "       (select max(a.occurred_at) from audit_logs a\n"
                + "         where a.entity_type = 'device' and a.entity_id = d.id and a.action = 'DEVICE_BOUND'\n"
                + "           and a.after_data ->> 'machineId' = d.machine_id::text) as bound_at\n"
                + "from devices d left join machines mc on mc.id = d.machine_id\n"
                + "where d.id = :id\n";
        Map<String, Object> link = jdbc.queryForMap(linkSql, Map.of("id", deviceId));
        UUID machineId = (UUID) link.get("machine_id");
        Timestamp boundAt = (Timestamp) link.get("bound_at");
        Timestamp approvedAt = (Timestamp) link.get("approved_at");
        Instant since = boundAt != null ? boundAt.toInstant() : approvedAt != null ? approvedAt.toInstant() : null;
        int rentals = 0, maintenance = 0;
        long revenue = 0;
        if (machineId != null) {
            MapSqlParameterSource p = new MapSqlParameterSource("machine", machineId)
                    .addValue("since", Timestamp.from(since == null ? Instant.EPOCH : since));
            String runSql = "select count(*) as runs,\n"
                    + "       coalesce(sum(l.price_amount), 0)\n"
                    + "       + coalesce((select sum(x.price_amount) from dryer_extensions x\n"
                    + "                   join order_legs l2 on l2.id = x.order_leg_id\n"
                    + "                   where l2.machine_id = :machine and l2.started_at >= :since\n"
                    + "                     and x.status in ('PAID', 'APPLIED')), 0) as revenue\n"
                    + "from order_legs l\n"
                    + "where l.machine_id = :machine and l.started_at is not null and l.status <> 'CANCELLED'\n"
                    + "  and l.started_at >= :since\n";
            Map<String, Object> run = jdbc.queryForMap(runSql, p);
            rentals = ((Number) run.get("runs")).intValue();
            revenue = ((Number) run.get("revenue")).longValue();
            String windowSql = "select count(*) from machine_reservations\n"
                    + "where machine_id = :machine and kind = 'MAINTENANCE' and active and created_at >= :since\n";
            Integer windows = jdbc.queryForObject(windowSql, p, Integer.class);
            maintenance = windows == null ? 0 : windows;
        }
        Long cost = asset.getPurchaseCost();
        Integer percent = cost == null || cost == 0 ? null : (int) Math.min(9_999, Math.floor(revenue * 100.0 / cost));
        Long remaining = cost == null ? null : Math.max(0, cost - revenue);
        return new StatsView(deviceId, (String) link.get("code"), since, maintenance, rentals, revenue, cost, percent, remaining);
    }

    /** Tên loại máy hiển thị trong thông báo lỗi. */
    private static String machineTypeLabel(String machineType) {
        switch (machineType) {
            case "DRYER":
                return "máy sấy";
            case "LOCKER":
                return "tủ đồ";
            default:
                return "máy giặt";
        }
    }

    private static AssetView view(ResultSet rs) throws SQLException {
        Date warranty = rs.getDate("warranty_until");
        Timestamp updated = rs.getTimestamp("asset_updated_at");
        long rawCost = rs.getLong("purchase_cost_vnd");
        Long cost = rs.wasNull() ? null : rawCost;
        return new AssetView(rs.getString("id"), rs.getObject("model_id", UUID.class), rs.getObject("brand_id", UUID.class),
                rs.getString("brand"), rs.getString("model"), rs.getString("machine_type"), cost,
                warranty == null ? null : warranty.toLocalDate(), rs.getString("technical_specs"),
                updated == null ? null : updated.toInstant());
    }

    private static Map<String, Object> snapshot(AssetView a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("modelId", a.getModelId() == null ? null : a.getModelId().toString());
        m.put("manufacturer", a.getManufacturer());
        m.put("model", a.getModel());
        m.put("purchaseCost", a.getPurchaseCost());
        m.put("warrantyUntil", a.getWarrantyUntil() == null ? null : a.getWarrantyUntil().toString());
        m.put("technicalSpecs", a.getTechnicalSpecs());
        return m;
    }
}
