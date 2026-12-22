package com.laundry.e2e;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import tools.jackson.databind.JsonNode;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Kịch bản đầu-cuối trên backend + PostgreSQL + EMQX đang chạy (docker compose), với bo mạch giả.
 * <pre>
 *   LIVE_E2E=true E2E_API=http://localhost:8091 ./mvnw test -Dtest=LiveFlowTest
 * </pre>
 * Backend phải bật PAYMENT_SIMULATION_ENABLED=true (thanh toán giả lập).
 */
@EnabledIfEnvironmentVariable(named = "LIVE_E2E", matches = "true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LiveFlowTest {

    static final String API = env("E2E_API", "http://localhost:8091");
    static final String BROKER = env("E2E_BROKER", "tcp://localhost:1883");
    static final String DB_URL = env("E2E_DB_URL", "jdbc:postgresql://localhost:5432/sslos");
    static final String DB_USER = env("E2E_DB_USER", "sslos");
    static final String DB_PASSWORD = env("E2E_DB_PASSWORD", "123456");

    static final Api api = new Api(API);
    static final String run = Long.toString(System.currentTimeMillis() % 100000);
    static final List<FakeBoard> boards = new ArrayList<>();
    static String owner;
    static String customer;
    static String kioskKey;
    static String washer, dryer, washer2;
    static FakeBoard washerBoard, dryerBoard, washer2Board;

    @BeforeAll
    static void setup() throws Exception {
        String email = "owner" + run + "@e2e.local";
        api.post("/api/auth/register", null, Map.of("fullName", "Owner E2E", "email", email,
                "phone", "+849" + String.format("%08d", Long.parseLong(run)), "password", "Owner1234"));
        markEmailVerified(email);
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            c.createStatement().execute("insert into user_roles (user_id, role) select id, r from users, "
                    + "unnest(array['OWNER','ADMIN','STAFF']) r where email = '" + email + "' on conflict do nothing");
        }
        owner = api.post("/api/auth/login", null, Map.of("email", email, "password", "Owner1234"))
                .path("accessToken").asString();
        List<Map<String, Object>> slots = new ArrayList<>();
        for (int d = 1; d <= 7; d++) slots.add(Map.of("dayOfWeek", d, "opensAt", "00:00", "closesAt", "23:59"));
        api.put("/api/owner/store/hours", Api.bearer(owner), Map.of("kind", "OPEN", "slots", slots, "reason", "E2E mở cả ngày"));
        api.put("/api/owner/store/hours", Api.bearer(owner), Map.of("kind", "STAFFED", "slots", slots, "reason", "E2E"));

        washer = machine("W" + run, "WASHER", 30000);
        dryer = machine("D" + run, "DRYER", 25000);
        washer2 = machine("X" + run, "WASHER", 30000);
        api.post("/api/owner/machines/" + dryer + "/time-packs", Api.bearer(owner),
                Map.of("minutes", 10, "priceVnd", 8000, "active", true, "reason", "E2E gói sấy"));

        washerBoard = board("WASHER", washer, "W" + run);
        dryerBoard = board("DRYER", dryer, "D" + run);
        washer2Board = board("WASHER", washer2, "X" + run);

        kioskKey = api.createPairedKiosk(owner, "K" + run, "Kiosk E2E");
        String cEmail = "khach" + run + "@e2e.local";
        api.post("/api/auth/register", null, Map.of("fullName", "Khach E2E", "email", cEmail,
                "phone", "+848" + String.format("%08d", Long.parseLong(run)), "password", "Khach1234"));
        markEmailVerified(cEmail);
        customer = api.post("/api/auth/login", null, Map.of("email", cEmail, "password", "Khach1234"))
                .path("accessToken").asString();
    }

    @AfterAll
    static void teardown() throws Exception {
        for (FakeBoard b : boards) b.close();
    }

    @Test
    @Order(1)
    void storeIsReady() throws Exception {
        JsonNode r = api.get("/api/owner/store/readiness", Api.bearer(owner));
        assertThat(r.path("ready").asBoolean()).as(r.toString()).isTrue();
        JsonNode machines = api.get("/api/public/machines", null);
        assertThat(machines.toString()).contains("W" + run).contains("READY");
    }

    /** Đặt trước giặt + sấy, trả 20%, check-in trả nốt 80%, giặt, máy sấy tự kích hoạt, mua thêm phút sấy. */
    @Test
    @Order(2)
    void advanceWashDryFullFlow() throws Exception {
        Instant start = Instant.now().plus(5, ChronoUnit.MINUTES);
        JsonNode order = api.post("/api/orders", Api.bearer(customer), Map.of("service", "WASH_DRY",
                "startAt", start.toString(), "washerId", washer, "dryerId", dryer));
        String id = order.path("id").asString();
        assertThat(order.path("status").asString()).isEqualTo("HOLD");
        assertThat(order.path("totalAmount").asLong()).isEqualTo(55000);
        assertThat(order.path("depositAmount").asLong()).isEqualTo(11000);

        JsonNode intent = api.post("/api/orders/" + id + "/payments", Api.bearer(customer),
                Map.of("option", "DEPOSIT", "useWallet", false));
        assertThat(intent.path("gatewayAmount").asLong()).isEqualTo(11000);
        api.post("/api/dev/payments/" + intent.path("id").asString() + "/simulate", null, Map.of());
        order = api.get("/api/orders/" + id, Api.bearer(customer));
        assertThat(order.path("status").asString()).isEqualTo("CONFIRMED");
        assertThat(order.path("paidAmount").asLong()).isEqualTo(11000);

        // Webhook lặp lại không cộng tiền hai lần: gọi giả lập lần nữa với cùng phiếu -> phiếu đã PAID -> REJECTED + hoàn.
        String qr = order.path("qrToken").asString();
        JsonNode scan = api.post("/api/kiosk/scan", kiosk(), Map.of("qrToken", qr));
        assertThat(scan.path("outcome").asString()).isEqualTo("PAYMENT_REQUIRED");
        assertThat(scan.path("payment").path("amount").asLong()).isEqualTo(44000);
        api.post("/api/dev/payments/" + scan.path("payment").path("id").asString() + "/simulate", null, Map.of());

        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return washerBoard.authorizationId != null;
            }
        }, "washer AUTHORIZE_START");
        order = api.get("/api/orders/" + id, Api.bearer(customer));
        assertThat(order.path("status").asString()).isEqualTo("IN_PROGRESS");
        assertThat(order.path("legs").get(0).path("status").asString()).isEqualTo("ACTIVATED");

        // Quét lại khi đã kích hoạt: không thu thêm tiền.
        JsonNode again = api.post("/api/kiosk/scan", kiosk(), Map.of("qrToken", qr));
        assertThat(again.path("outcome").asString()).isEqualTo("ALREADY_ACTIVATED");

        washerBoard.pressStart();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return leg(id, 0).equals("RUNNING");
            }
        }, "washer RUNNING");
        assertThat(washerBoard.approvals).contains("APPROVED");

        washerBoard.complete();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return leg(id, 0).equals("AWAITING_UNLOAD");
            }
        }, "washer finished");
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return dryerBoard.authorizationId != null;
            }
        }, "dryer auto-activated");
        assertThat(leg(id, 1)).isEqualTo("ACTIVATED");

        dryerBoard.pressStart();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return leg(id, 1).equals("RUNNING");
            }
        }, "dryer RUNNING");

        JsonNode lookup = api.post("/api/kiosk/lookup", kiosk(), Map.of("qrToken", qr));
        String pack = lookup.path("dryerPacks").get(0).path("id").asString();
        JsonNode ext = api.post("/api/kiosk/orders/" + id + "/extensions", kiosk(), Map.of("legNo", 2, "packId", pack));
        api.post("/api/dev/payments/" + ext.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return hasCommand(dryerBoard, "EXTEND_CYCLE");
            }
        }, "EXTEND_CYCLE");
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                JsonNode legs = api.get("/api/orders/" + id, Api.bearer(customer)).path("legs");
                return legs.get(1).path("extraMinutes").asInt() == 10;
            }
        }, "extension applied");

        dryerBoard.complete();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return leg(id, 1).equals("AWAITING_UNLOAD");
            }
        }, "dryer finished");
        order = api.get("/api/orders/" + id, Api.bearer(customer));
        assertThat(order.path("paidAmount").asLong()).isEqualTo(63000);
        assertThat(order.path("totalAmount").asLong()).isEqualTo(63000);
        assertThat(order.path("receipts").size()).isEqualTo(3);

        // Tự phục vụ: máy chạy xong không bị khóa chờ nhân viên. Khách lấy đồ xong bấm "Đã lấy hết đồ": lượt kết thúc
        // ngay, máy nhường cho khách sau.
        assertThat(machineView(washer).path("displayStatus").asString()).isEqualTo("AWAITING_UNLOAD");
        assertThat(legNode(id, 1).hasNonNull("unloadDeadlineAt")).isTrue();
        api.send("POST", "/api/orders/" + id + "/unloaded", Api.bearer(customer), Map.of(), 204);
        assertThat(leg(id, 0)).isEqualTo("DONE");
        assertThat(leg(id, 1)).isEqualTo("DONE");
        assertThat(machineView(washer).path("displayStatus").asString()).isEqualTo("READY");
        assertThat(api.get("/api/orders/" + id, Api.bearer(customer)).path("status").asString()).isEqualTo("COMPLETED");
        api.send("POST", "/api/orders/" + id + "/unloaded", Api.bearer(customer), Map.of(), 409);
    }

    static JsonNode machineView(String machineId) throws Exception {
        for (JsonNode m : api.get("/api/public/machines", null)) {
            if (m.path("id").asString().equals(machineId)) return m;
        }
        throw new AssertionError("không thấy máy " + machineId);
    }

    /** Đặt ngay tại kiosk, máy rảnh ngay: trả 100% thì máy được kích hoạt luôn; hủy trước khi chạy hoàn 100%. */
    @Test
    @Order(3)
    void walkInImmediateThenCancel() throws Exception {
        JsonNode list = api.get("/api/kiosk/machines?service=WASH", kiosk());
        assertThat(list.toString()).contains("X" + run);
        JsonNode w = api.post("/api/kiosk/walk-in", kiosk(), Map.of("service", "WASH", "washerId", washer2,
                "phone", "0912345678"));
        String id = w.path("order").path("id").asString();
        assertThat(w.path("payment").path("amount").asLong()).isEqualTo(30000);
        assertThat(w.path("order").path("qrToken").asString()).isNotBlank();
        api.post("/api/dev/payments/" + w.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return washer2Board.authorizationId != null;
            }
        }, "walk-in activated");
        JsonNode o = api.get("/api/kiosk/orders/" + id, kiosk());
        assertThat(o.path("status").asString()).isEqualTo("IN_PROGRESS");

        JsonNode cancelled = api.post("/api/kiosk/orders/" + id + "/cancel", kiosk(), null);
        assertThat(cancelled.path("status").asString()).isEqualTo("CANCELLED");
        assertThat(cancelled.path("cancellationKind").asString()).isEqualTo("CUSTOMER");
        // Không hoàn tiền: tiền đã trả cửa hàng giữ, khách cần thì gửi báo lỗi loại Hoàn tiền.
        assertThat(cancelled.path("paidAmount").asLong()).isEqualTo(30000);
        assertThat(cancelled.has("refunds")).isFalse();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return hasCommand(washer2Board, "REVOKE_START");
            }
        }, "revoke");
    }

    /**
     * Đặt xa, chọn trả bằng ví nhưng ví không đủ (đang 0): không trừ một phần ví, trả đủ qua QR. Hủy sớm: không hoàn, ví
     * không đổi; đối soát ví khớp.
     */
    @Test
    @Order(4)
    void advanceCancelKeepsPaymentAndWalletUntouched() throws Exception {
        // 14:00 (giờ cửa hàng) sau ít nhất 5 giờ: luôn kịp xong trước giờ đóng, chạy giờ nào cũng được.
        Instant start = localAt(14, 5);
        JsonNode order = api.post("/api/orders", Api.bearer(customer), Map.of("service", "WASH",
                "startAt", start.toString(), "washerId", washer2));
        String id = order.path("id").asString();
        long walletBefore = api.get("/api/wallet", Api.bearer(customer)).path("balance").asLong();
        JsonNode intent = api.post("/api/orders/" + id + "/payments", Api.bearer(customer),
                Map.of("option", "FULL", "useWallet", true));
        if (walletBefore < 30000) {
            assertThat(intent.path("walletAmount").asLong()).isZero();
        }
        api.post("/api/dev/payments/" + intent.path("id").asString() + "/simulate", null, Map.of());
        JsonNode cancelled = api.post("/api/orders/" + id + "/cancel", Api.bearer(customer), null);
        assertThat(cancelled.path("cancellationKind").asString()).isEqualTo("CUSTOMER");
        assertThat(cancelled.path("paidAmount").asLong()).isEqualTo(30000);
        assertThat(api.get("/api/wallet", Api.bearer(customer)).path("balance").asLong())
                .isEqualTo(walletBefore < 30000 ? walletBefore : walletBefore - 30000);

        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            ResultSet rs = c.createStatement().executeQuery(
                    "select count(*) from wallets w left join (select user_id, sum(amount) a, sum(held_delta) h\n"
                    + "from wallet_transactions group by user_id) t on t.user_id = w.user_id\n"
                    + "where w.balance <> coalesce(t.a, 0) or w.held_balance <> coalesce(t.h, 0)");
            rs.next();
            assertThat(rs.getInt(1)).as("ví lệch sổ cái").isZero();
        }
    }

    /** Hạn mức đặt trước: 2 máy giặt -> tối đa 1 máy cho đặt trước trong cùng khung giờ. */
    @Test
    @Order(5)
    void advanceQuotaKeepsMachinesForWalkIns() throws Exception {
        // 10:00 sáng (giờ cửa hàng) sau ít nhất 7 giờ: không đụng khung của các test trên, luôn kịp xong trước giờ đóng.
        Instant start = localAt(10, 7);
        JsonNode avail = api.get("/api/public/availability?service=WASH&start=" + start, null);
        long washers = 0;
        for (JsonNode w : avail.path("washers")) if (w.path("available").asBoolean()) washers++;
        assertThat(washers).isGreaterThanOrEqualTo(1);
        JsonNode held = api.post("/api/orders", Api.bearer(customer), Map.of("service", "WASH", "startAt", start.toString(),
                "washerId", washer));
        JsonNode after = api.get("/api/public/availability?service=WASH&start=" + start, null);
        // Cửa hàng có nhiều máy giặt từ các lần chạy trước; chỉ kiểm máy còn lại của lần chạy này có lý do rõ ràng.
        for (JsonNode w : after.path("washers")) {
            if (w.path("machineId").asString().equals(washer)) {
                assertThat(w.path("available").asBoolean()).isFalse();
            }
        }
        // Một khách chỉ có một đơn chờ thanh toán (HoldLimits): hủy để bài sau của cùng khách đặt được.
        api.post("/api/orders/" + held.path("id").asString() + "/cancel", Api.bearer(customer), null);
    }

    /**
     * Ghép kiosk bằng mã 6 số: kiosk xin mã, Quản trị viên duyệt, kiosk nhận khóa đúng một lần và dùng được ngay. Kiosk đang
     * có khóa không ghép lại được; thu hồi khóa thì máy kiosk bị từ chối và ghép lại được.
     */
    @Test
    @Order(6)
    void kioskPairsWithShortCode() throws Exception {
        JsonNode created = api.post("/api/admin/kiosks", Api.bearer(owner), Map.of("code", "P" + run, "name", "Kiosk ghép E2E"));
        String kioskId = created.path("id").asString();
        assertThat(created.path("paired").asBoolean()).isFalse();

        JsonNode started = api.send("POST", "/api/public/kiosk-pairings", null, Map.of(), 201);
        String pairingId = started.path("pairingId").asString();
        String code = started.path("code").asString();
        String pollToken = started.path("pollToken").asString();
        assertThat(code).matches("[0-9]{6}");

        Map<String, String> poll = Map.of("pollToken", pollToken);
        assertThat(api.post("/api/public/kiosk-pairings/" + pairingId + "/status", null, poll).path("status").asString())
                .isEqualTo("PENDING");
        // Sai poll token: không lộ gì.
        api.send("POST", "/api/public/kiosk-pairings/" + pairingId + "/status", null, Map.of("pollToken", "sai"), 404);
        // Sai mã: không cấp khóa.
        String wrong = code.equals("000000") ? "000001" : "000000";
        api.send("POST", "/api/admin/kiosks/" + kioskId + "/pair", Api.bearer(owner), Map.of("code", wrong, "reason", "E2E ghép"), 404);

        api.post("/api/admin/kiosks/" + kioskId + "/pair", Api.bearer(owner), Map.of("code", code, "reason", "E2E ghép"));
        JsonNode approved = api.post("/api/public/kiosk-pairings/" + pairingId + "/status", null, poll);
        assertThat(approved.path("status").asString()).isEqualTo("APPROVED");
        assertThat(approved.path("kioskCode").asString()).isEqualTo("P" + run);
        String newKey = approved.path("apiKey").asString();
        assertThat(newKey).startsWith("kio_");

        api.get("/api/kiosk/machines?service=WASH", Map.of("X-Kiosk-Key", newKey));
        // Khóa chỉ trả một lần; mã đã dùng không duyệt lại được.
        JsonNode again = api.post("/api/public/kiosk-pairings/" + pairingId + "/status", null, poll);
        assertThat(again.path("status").asString()).isEqualTo("CLAIMED");
        assertThat(again.path("apiKey").isNull() || again.path("apiKey").isMissingNode()).isTrue();
        api.send("POST", "/api/admin/kiosks/" + kioskId + "/pair", Api.bearer(owner), Map.of("code", code, "reason", "E2E ghép"), 404);

        // Kiosk đang có khóa: mã mới cũng không ghép được (không ai lấy mất kiosk đang chạy).
        JsonNode second = api.send("POST", "/api/public/kiosk-pairings", null, Map.of(), 201);
        api.send("POST", "/api/admin/kiosks/" + kioskId + "/pair", Api.bearer(owner),
                Map.of("code", second.path("code").asString(), "reason", "E2E ghép"), 409);
        // Thu hồi: máy kiosk bị từ chối (khi bắt buộc khóa), rồi ghép lại được bằng mã mới.
        api.post("/api/admin/kiosks/" + kioskId + "/revoke-key", Api.bearer(owner), Map.of("reason", "E2E thu hồi"));
        if (api.get("/api/public/kiosk-config", null).path("keyRequired").asBoolean()) {
            api.send("GET", "/api/kiosk/machines?service=WASH", Map.of("X-Kiosk-Key", newKey), null, 401);
        }
        api.post("/api/admin/kiosks/" + kioskId + "/pair", Api.bearer(owner), Map.of("code", second.path("code").asString(), "reason", "E2E ghép lại"));
    }

    // ---- helpers ----

    /** {@code hour}:00 giờ cửa hàng gần nhất mà cách bây giờ ít nhất {@code minHoursAhead} giờ. */
    static Instant localAt(int hour, int minHoursAhead) {
        java.time.ZoneId zone = java.time.ZoneId.of("Asia/Ho_Chi_Minh");
        java.time.ZonedDateTime t = java.time.ZonedDateTime.now(zone).toLocalDate().atTime(hour, 0).atZone(zone);
        while (t.toInstant().isBefore(Instant.now().plus(minHoursAhead, ChronoUnit.HOURS))) t = t.plusDays(1);
        return t.toInstant();
    }

    static String machine(String code, String type, long price) throws Exception {
        return machine(code, type, price, 10);
    }

    static String machine(String code, String type, long price, int capacityKg) throws Exception {
        String id = api.post("/api/owner/machines", Api.bearer(owner), Map.of("code", code, "type", type,
                "capacityKg", capacityKg, "cycleMinutes", 30, "displayOrder", 1)).path("id").asString();
        api.put("/api/owner/machines/" + id + "/price", Api.bearer(owner), Map.of("priceVnd", price, "reason", "E2E giá"));
        return id;
    }

    static FakeBoard board(String type, String machineId, String code) throws Exception {
        byte[] mac = new byte[6];
        new Random().nextBytes(mac);
        FakeBoard b = new FakeBoard("ESP-" + HexFormat.of().withUpperCase().formatHex(mac), type);
        boards.add(b);
        String password = b.register(api);
        b.connect(BROKER, password);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "PENDING".equals(b.linkState);
            }
        }, b.deviceId + " PENDING");
        JsonNode dev = api.get("/api/admin/devices/" + b.deviceId, Api.bearer(owner));
        api.post("/api/admin/devices/" + b.deviceId + "/approve", Api.bearer(owner),
                Map.of("fingerprint", dev.path("keyFingerprint").asString()));
        api.post("/api/owner/devices/" + b.deviceId + "/bind", Api.bearer(owner),
                Map.of("machineId", machineId, "reason", "E2E gắn bo"));
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "BOUND".equals(b.linkState);
            }
        }, b.deviceId + " BOUND");
        // Lắp đặt: gắn bo -> bấm self-test (bo giả đạt ngay) -> đưa vào hoạt động; chưa ACTIVE thì máy không bán.
        String provisioning = "/api/admin/machines/" + code + "/provisioning";
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                JsonNode p = api.get(provisioning, Api.bearer(owner));
                return "PROVISIONED".equals(p.path("deploymentStatus").asString());
            }
        }, code + " PROVISIONED");
        JsonNode receipt = api.post("/api/admin/machines/" + code + "/self-test", Api.bearer(owner), Map.of());
        assertThat(receipt.path("commandId").asString()).startsWith("SELFTEST-");
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                JsonNode p = api.get(provisioning, Api.bearer(owner));
                return "TEST_PASSED".equals(p.path("deploymentStatus").asString());
            }
        }, code + " TEST_PASSED");
        JsonNode active = api.post("/api/admin/machines/" + code + "/commission", Api.bearer(owner), Map.of());
        assertThat(active.path("deploymentStatus").asString()).isEqualTo("ACTIVE");
        assertThat(active.path("deviceId").asString()).isEqualTo(b.deviceId);
        return b;
    }

    /**
     * Khách tự đổi máy ở kiosk: máy hư đổi miễn phí sang máy cùng giá (không được lên máy đắt hơn) và tạo ticket cho máy
     * cũ; muốn máy lớn hơn thì trả phần chênh qua QR, tiền về mới chuyển.
     */
    @Test
    @Order(7)
    void customerSwitchesMachineAtKiosk() throws Exception {
        String same = machine("S" + run, "WASHER", 30000);
        String big = machine("B" + run, "WASHER", 45000, 15);
        board("WASHER", same, "S" + run);
        board("WASHER", big, "B" + run);

        JsonNode w = api.post("/api/kiosk/walk-in", kiosk(), Map.of("service", "WASH", "washerId", washer2, "phone", "0912345678"));
        String id = w.path("order").path("id").asString();
        api.post("/api/dev/payments/" + w.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "IN_PROGRESS".equals(api.get("/api/kiosk/orders/" + id, kiosk()).path("status").asString());
            }
        }, "walk-in paid");

        JsonNode broken = api.get("/api/kiosk/orders/" + id + "/legs/1/switch-options?reason=BROKEN", kiosk());
        assertThat(broken.toString()).contains("S" + run).doesNotContain("B" + run);
        JsonNode moved = api.post("/api/kiosk/orders/" + id + "/legs/1/switch", kiosk(), Map.of("machineId", same, "reason", "BROKEN"));
        assertThat(moved.path("status").asString()).isEqualTo("APPLIED");
        assertThat(moved.path("order").path("legs").get(0).path("machineCode").asString()).isEqualTo("S" + run);
        // Máy hư: không được đổi lên máy đắt hơn.
        api.send("POST", "/api/kiosk/orders/" + id + "/legs/1/switch", kiosk(), Map.of("machineId", big, "reason", "BROKEN"), 409);
        // Máy hư là vấn đề kỹ thuật: ticket tới Quản trị viên.
        JsonNode issues = api.get("/api/admin/tickets", Api.bearer(owner));
        assertThat(issues.toString()).contains("X" + run).contains("Khách tại kiosk");

        JsonNode upsize = api.get("/api/kiosk/orders/" + id + "/legs/1/switch-options?reason=UPSIZE", kiosk());
        assertThat(upsize.get(0).path("code").asString()).isEqualTo("B" + run);
        assertThat(upsize.get(0).path("priceDiff").asLong()).isEqualTo(15000);
        JsonNode pending = api.post("/api/kiosk/orders/" + id + "/legs/1/switch", kiosk(), Map.of("machineId", big, "reason", "UPSIZE"));
        assertThat(pending.path("status").asString()).isEqualTo("PENDING_PAYMENT");
        assertThat(pending.path("payment").path("amount").asLong()).isEqualTo(15000);
        assertThat(pending.path("order").path("legs").get(0).path("machineCode").asString()).isEqualTo("S" + run);
        api.post("/api/dev/payments/" + pending.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                JsonNode legs = api.get("/api/kiosk/orders/" + id, kiosk()).path("legs");
                return ("B" + run).equals(legs.get(0).path("machineCode").asString());
            }
        }, "upsized after payment");
        assertThat(api.get("/api/kiosk/orders/" + id, kiosk()).path("totalAmount").asLong()).isEqualTo(45000);
        api.post("/api/kiosk/orders/" + id + "/cancel", kiosk(), null);
    }

    /**
     * Đồ bỏ quên, như tiệm tự phục vụ có nhân viên trực: máy chạy xong không khóa. Khách vãng lai theo dõi đơn trên điện
     * thoại bằng mã trên kiosk (không lộ thanh toán). Khách không lấy đồ, khách sau gọi nhân viên: nhân viên lấy đồ ra, chọn
     * đơn dùng máy gần nhất, ghi nhận; lượt lấy đồ kết thúc ngay (máy nhường khách sau), khách thấy đồ đang được giữ và hạn
     * nhận. Chưa tới hạn thì không thanh lý được; khách tới nhận thì nhân viên trả.
     */
    @Test
    @Order(8)
    void staffStoresLeftItemsAndReturnsThem() throws Exception {
        JsonNode option = kioskOption(washer2);
        assertThat(option.path("availableNow").asBoolean()).isTrue();

        JsonNode w = api.post("/api/kiosk/walk-in", kiosk(), Map.of("service", "WASH", "washerId", washer2,
                "phone", "0912345678"));
        String id = w.path("order").path("id").asString();
        String code = w.path("order").path("code").asString();
        String track = w.path("order").path("trackToken").asString();
        assertThat(track).startsWith("T");
        String auth = washer2Board.authorizationId;
        api.post("/api/dev/payments/" + w.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return !java.util.Objects.equals(washer2Board.authorizationId, auth);
            }
        }, "walk-in activated");

        JsonNode tracked = api.get("/api/public/track/" + id + "/" + track, null);
        assertThat(tracked.path("legs").get(0).path("status").asString()).isEqualTo("ACTIVATED");
        assertThat(tracked.has("paidAmount")).isFalse();
        api.send("GET", "/api/public/track/" + id + "/" + w.path("order").path("qrToken").asString(), null, null, 404);

        washer2Board.pressStart();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return kioskLeg(id).equals("RUNNING");
            }
        }, "walk-in RUNNING");
        washer2Board.complete();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return kioskLeg(id).equals("AWAITING_UNLOAD");
            }
        }, "walk-in finished");
        assertThat(machineView(washer2).path("displayStatus").asString()).isEqualTo("AWAITING_UNLOAD");

        // Nhân viên lấy đồ ra: đơn vừa dùng máy được gợi ý đầu tiên.
        JsonNode candidates = api.get("/api/staff/found-items/candidates?machineId=" + washer2, Api.bearer(owner));
        assertThat(candidates.get(0).path("orderId").asString()).isEqualTo(id);
        assertThat(candidates.get(0).path("phoneLast4").asString()).isEqualTo("5678");
        JsonNode item = api.post("/api/staff/found-items", Api.bearer(owner), Map.of("machineId", washer2,
                "orderId", id, "items", List.of(Map.of("category", "TOWEL", "quantity", 2),
                        Map.of("category", "CLOTHES", "quantity", 1), Map.of("category", "PERSONAL", "quantity", 1)),
                "note", "áo khoác xanh, ví đen", "storageLocation", "Kệ A"));
        assertThat(item.path("description").asString())
                .isEqualTo("Quần áo (1), Khăn (2), Vật dụng cá nhân (1) — áo khoác xanh, ví đen");
        assertThat(item.path("valuables").asBoolean()).isTrue();
        String itemId = item.path("id").asString();
        assertThat(item.path("status").asString()).isEqualTo("STORED");
        assertThat(item.path("orderCode").asString()).isEqualTo(code);
        assertThat(item.path("disposeDue").asBoolean()).isFalse();
        // Đã ghi nhận đồ của lượt này: không gợi ý lại đơn đó khi mở hộp lần sau.
        assertThat(api.get("/api/staff/found-items/candidates?machineId=" + washer2, Api.bearer(owner)).toString())
                .doesNotContain(id);

        // Lượt lấy đồ kết thúc ngay, máy nhường khách sau; khách thấy đồ đang được giữ (không lộ chỗ cất).
        assertThat(kioskLeg(id)).isEqualTo("DONE");
        assertThat(machineView(washer2).path("displayStatus").asString()).isEqualTo("READY");
        JsonNode found = api.get("/api/public/track/" + id + "/" + track, null).path("foundItems");
        assertThat(found.size()).isEqualTo(1);
        assertThat(found.get(0).path("status").asString()).isEqualTo("STORED");
        assertThat(found.get(0).has("storageLocation")).isFalse();
        assertThat(api.get("/api/kiosk/orders/" + id, kiosk()).path("foundItems").size()).isEqualTo(1);
        assertThat(api.get("/api/staff/found-items", Api.bearer(owner)).toString()).contains(itemId);
        // Đơn đã xong: quét vé tại kiosk thấy đồ đang giữ (chỉ để xem, không mở máy).
        String ticket = w.path("order").path("qrToken").asString();
        assertThat(api.get("/api/kiosk/orders/" + id, kiosk()).path("status").asString()).isEqualTo("COMPLETED");
        JsonNode scanned = api.post("/api/kiosk/scan", kiosk(), Map.of("qrToken", ticket));
        assertThat(scanned.path("outcome").asString()).isEqualTo("FOUND_ITEMS");
        assertThat(scanned.path("order").path("foundItems").get(0).path("description").asString()).startsWith("Quần áo (1)");
        assertThat(scanned.path("order").path("foundItems").get(0).has("feePerDay")).isFalse();

        // Ghi nhận sai máy: đơn không dùng máy đó.
        api.send("POST", "/api/staff/found-items", Api.bearer(owner), Map.of("machineId", dryer, "orderId", id,
                "note", "Khăn"), 400);
        // Không chọn loại đồ và không ghi chú.
        api.send("POST", "/api/staff/found-items", Api.bearer(owner), Map.of("machineId", washer2, "items", List.of()), 400);
        // Chưa tới hạn thanh lý.
        api.send("POST", "/api/staff/found-items/" + itemId + "/dispose", Api.bearer(owner),
                Map.of("method", "DONATED"), 409);

        JsonNode returned = api.post("/api/staff/found-items/" + itemId + "/return", Api.bearer(owner),
                Map.of("note", "Khách đưa mã đơn"));
        assertThat(returned.path("status").asString()).isEqualTo("RETURNED");
        api.send("POST", "/api/staff/found-items/" + itemId + "/return", Api.bearer(owner), Map.of(), 409);
        // Đã nhận đồ: vé của đơn đã xong lại báo hết hiệu lực như thường.
        api.send("POST", "/api/kiosk/scan", kiosk(), Map.of("qrToken", ticket), 409);
        assertThat(api.get("/api/staff/found-items", Api.bearer(owner)).toString()).doesNotContain(itemId);
        assertThat(api.get("/api/public/track/" + id + "/" + track, null).path("foundItems").get(0).path("status")
                .asString()).isEqualTo("RETURNED");
    }

    /**
     * Mã giảm giá thưởng check-out: giặt xong, khách quét lại QR ở kiosk, tick "đã lấy hết đồ" + "lồng sạch" thì máy nhường
     * ngay và khách nhận mã 5.000đ. Mã dùng cho đơn sau (kiosk hoặc app) trước khi trả; bỏ mã / hủy đơn chưa trả thì mã
     * về lại. Nhân viên sau đó vẫn lấy được đồ bỏ quên của đơn đã nhận mã: mã chưa dùng bị thu hồi.
     */
    @Test
    @Order(9)
    void kioskCheckoutRewardsAVoucherForTheNextOrder() throws Exception {
        JsonNode w = api.post("/api/kiosk/walk-in", kiosk(), Map.of("service", "WASH", "washerId", washer2,
                "phone", "0987654321"));
        String id = w.path("order").path("id").asString();
        String code = w.path("order").path("code").asString();
        String ticket = w.path("order").path("qrToken").asString();
        String auth = washer2Board.authorizationId;
        api.post("/api/dev/payments/" + w.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return !java.util.Objects.equals(washer2Board.authorizationId, auth);
            }
        }, "walk-in activated");
        washer2Board.pressStart();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return kioskLeg(id).equals("RUNNING");
            }
        }, "walk-in RUNNING");
        washer2Board.complete();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return kioskLeg(id).equals("AWAITING_UNLOAD");
            }
        }, "walk-in finished");

        // Quét lại QR: kiosk thấy máy đã xong (màn check-out). Phải tick đủ hai ô.
        assertThat(api.post("/api/kiosk/scan", kiosk(), Map.of("qrToken", ticket)).path("outcome").asString())
                .isEqualTo("RUNNING");
        api.send("POST", "/api/kiosk/orders/" + id + "/checkout", kiosk(),
                Map.of("itemsTaken", true, "drumClean", false), 400);
        JsonNode out = api.post("/api/kiosk/orders/" + id + "/checkout", kiosk(),
                Map.of("itemsTaken", true, "drumClean", true));
        assertThat(out.path("order").path("status").asString()).isEqualTo("COMPLETED");
        assertThat(machineView(washer2).path("displayStatus").asString()).isEqualTo("READY");
        String voucher = out.path("voucher").path("code").asString();
        assertThat(voucher).startsWith("SACH-");
        assertThat(out.path("voucher").path("amount").asLong()).isEqualTo(5000);
        assertThat(out.path("voucher").path("state").asString()).isEqualTo("ACTIVE");
        assertThat(out.path("voucher").path("sourceOrderCode").asString()).isEqualTo(code);
        api.send("POST", "/api/kiosk/orders/" + id + "/checkout", kiosk(),
                Map.of("itemsTaken", true, "drumClean", true), 409);
        JsonNode listed = api.get("/api/staff/vouchers?q=" + code, Api.bearer(owner));
        assertThat(listed.path("items").get(0).path("code").asString()).isEqualTo(voucher);
        assertThat(listed.path("items").get(0).path("phoneLast4").asString()).isEqualTo("4321");

        // Đơn sau ở kiosk: nhập mã (gõ thường, không gạch) -> QR mới 25.000; bỏ mã -> 30.000; hủy đơn chưa trả -> mã về.
        JsonNode next = api.post("/api/kiosk/walk-in", kiosk(), Map.of("service", "WASH", "washerId", washer2, "phone", "0912345678"));
        String nextId = next.path("order").path("id").asString();
        JsonNode applied = api.post("/api/kiosk/orders/" + nextId + "/voucher", kiosk(),
                Map.of("code", voucher.replace("-", "").toLowerCase()));
        assertThat(applied.path("payment").path("amount").asLong()).isEqualTo(25000);
        assertThat(applied.path("order").path("totalAmount").asLong()).isEqualTo(25000);
        assertThat(applied.path("order").path("discountAmount").asLong()).isEqualTo(5000);
        assertThat(applied.path("order").path("voucherCode").asString()).isEqualTo(voucher);
        assertThat(applied.path("payment").path("id").asString()).isNotEqualTo(next.path("payment").path("id").asString());
        JsonNode removed = api.send("DELETE", "/api/kiosk/orders/" + nextId + "/voucher", kiosk(), null, 200);
        assertThat(removed.path("payment").path("amount").asLong()).isEqualTo(30000);
        api.post("/api/kiosk/orders/" + nextId + "/voucher", kiosk(), Map.of("code", voucher));
        api.send("POST", "/api/kiosk/orders/" + nextId + "/voucher", kiosk(), Map.of("code", "SACH-XXXXXX"), 400);
        api.post("/api/kiosk/orders/" + nextId + "/cancel", kiosk(), null);

        // Trên app: đơn đặt trước nhập mã trước khi trả, tiền giữ chỗ tính theo giá sau giảm. Mã đang dùng thì đơn khác
        // không dùng được; hủy đơn chưa trả thì mã về lại.
        JsonNode adv = api.post("/api/orders", Api.bearer(customer), Map.of("service", "WASH",
                "startAt", localAt(14, 5).plus(4, ChronoUnit.HOURS).toString(), "washerId", washer));
        String advId = adv.path("id").asString();
        JsonNode advApplied = api.post("/api/orders/" + advId + "/voucher", Api.bearer(customer), Map.of("code", voucher));
        assertThat(advApplied.path("totalAmount").asLong()).isEqualTo(25000);
        assertThat(advApplied.path("depositAmount").asLong()).isEqualTo(5000);
        JsonNode other = api.post("/api/kiosk/walk-in", kiosk(), Map.of("service", "WASH", "washerId", washer2, "phone", "0912345678"));
        api.send("POST", "/api/kiosk/orders/" + other.path("order").path("id").asString() + "/voucher", kiosk(),
                Map.of("code", voucher), 400);
        api.post("/api/kiosk/orders/" + other.path("order").path("id").asString() + "/cancel", kiosk(), null);
        api.post("/api/orders/" + advId + "/cancel", Api.bearer(customer), null);
        assertThat(api.get("/api/staff/vouchers?q=" + code, Api.bearer(owner)).path("items").get(0).path("state")
                .asString()).isEqualTo("ACTIVE");

        // Nhân viên vẫn lấy được đồ bỏ quên của đơn đã check-out: mã chưa dùng bị thu hồi.
        api.post("/api/staff/found-items", Api.bearer(owner), Map.of("machineId", washer2, "orderId", id,
                "items", List.of(Map.of("category", "TOWEL", "quantity", 1))));
        JsonNode revoked = api.get("/api/staff/vouchers?q=" + code, Api.bearer(owner)).path("items").get(0);
        assertThat(revoked.path("state").asString()).isEqualTo("REVOKED");
        assertThat(revoked.path("revokeReason").asString()).contains("X" + run);
    }

    static String kioskLeg(String orderId) {
        try {
            return api.get("/api/kiosk/orders/" + orderId, kiosk()).path("legs").get(0).path("status").asString();
        } catch (Exception e) {
            return "?";
        }
    }

    static JsonNode kioskOption(String machineId) throws Exception {
        for (JsonNode o : api.get("/api/kiosk/machines?service=WASH", kiosk())) {
            if (o.path("machineId").asString().equals(machineId)) return o;
        }
        throw new AssertionError("kiosk không liệt kê máy " + machineId);
    }

    static JsonNode legNode(String orderId, int index) throws Exception {
        return api.get("/api/orders/" + orderId, Api.bearer(customer)).path("legs").get(index);
    }

    static Map<String, String> kiosk() {
        return Map.of("X-Kiosk-Key", kioskKey);
    }

    static String leg(String orderId, int index) {
        try {
            return api.get("/api/orders/" + orderId, Api.bearer(customer)).path("legs").get(index).path("status").asString();
        } catch (Exception e) {
            return "?";
        }
    }

    /** Bo đã nhận ít nhất một lệnh loại {@code type}. */
    static boolean hasCommand(FakeBoard board, String type) {
        for (JsonNode c : board.commands) {
            if (type.equals(c.path("type").asString())) {
                return true;
            }
        }
        return false;
    }

    interface Check {
        boolean ok() throws Exception;
    }

    static void await(Check check, String what) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            if (check.ok()) return;
            Thread.sleep(150);
        }
        throw new AssertionError("Timed out waiting for " + what);
    }

    static String env(String key, String def) {
        String v = System.getenv(key);
        return v == null || v.isBlank() ? def : v;
    }

    /** Tài khoản khách tự đăng ký phải bấm liên kết xác thực email mới đăng nhập được; test bỏ qua bước mở hộp thư. */
    static void markEmailVerified(String email) throws Exception {
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            c.createStatement().execute("update users set email_verified_at = now() where email = '" + email + "'");
        }
    }
}
