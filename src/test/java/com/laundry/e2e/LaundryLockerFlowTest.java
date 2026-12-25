package com.laundry.e2e;

import com.laundry.e2e.LiveFlowTest.Check;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.messaging.converter.MessageConverter;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import tools.jackson.databind.JsonNode;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static com.laundry.e2e.LiveFlowTest.await;
import static com.laundry.e2e.LiveFlowTest.env;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Giặt hộ qua tủ locker trên backend + PostgreSQL + EMQX đang chạy, với bo tủ giả; kèm tin realtime qua /ws.
 * <pre>
 *   LIVE_E2E=true E2E_API=http://localhost:8091 ./mvnw test -Dtest=LaundryLockerFlowTest
 * </pre>
 * Khách đặt và trả mức tối thiểu, quét vé gửi đồ tại kiosk, bỏ đồ, đóng cửa; nhân viên lấy đồ, cân, báo giá, giặt, cất
 * vào ngăn trả đồ; khách quét vé nhận đồ, trả nốt, ngăn tự mở, lấy đồ: đơn hoàn tất, ngăn được nhả.
 */
@EnabledIfEnvironmentVariable(named = "LIVE_E2E", matches = "true")
class LaundryLockerFlowTest {

    static final String API = env("E2E_API", "http://localhost:8091");
    static final String BROKER = env("E2E_BROKER", "tcp://localhost:1883");
    static final String DB_URL = env("E2E_DB_URL", "jdbc:postgresql://localhost:5432/sslos");
    static final String DB_USER = env("E2E_DB_USER", "sslos");
    static final String DB_PASSWORD = env("E2E_DB_PASSWORD", "123456");

    static final Api api = new Api(API);
    static final String run = Long.toString(System.currentTimeMillis() % 100000);
    static String owner, customer, intruder, kioskKey, lockerId, lockerCode;
    static FakeBoard board;
    static StompSession socket;
    static final List<String> lockerTopic = new CopyOnWriteArrayList<>();
    static final List<String> orderTopic = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void setup() throws Exception {
        String email = "lowner" + run + "@e2e.local";
        api.post("/api/auth/register", null, Map.of("fullName", "Owner Locker E2E", "email", email,
                "phone", "+847" + String.format("%08d", Long.parseLong(run)), "password", "Owner@1234"));
        markEmailVerified(email);
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            c.createStatement().execute("insert into user_roles (user_id, role) select id, r from users, "
                    + "unnest(array['OWNER','ADMIN','STAFF']) r where email = '" + email + "' on conflict do nothing");
        }
        owner = api.post("/api/auth/login", null, Map.of("email", email, "password", "Owner@1234"))
                .path("accessToken").asString();
        api.put("/api/owner/store/settings", Api.bearer(owner), Map.of("laundryServiceEnabled", true,
                "reason", "E2E bật giặt hộ"));
        api.post("/api/owner/laundry/price-items", Api.bearer(owner), Map.of("code", "KG" + run, "name", "Giặt sấy gấp",
                "category", "PER_KG", "unitPrice", 20000, "displayOrder", 0, "reason", "E2E giá giặt hộ"));

        lockerCode = "L" + run;
        lockerId = api.post("/api/owner/lockers", Api.bearer(owner), Map.of("code", lockerCode, "name", "Tủ E2E",
                "compartments", 8)).path("id").asString();
        byte[] mac = new byte[6];
        new Random().nextBytes(mac);
        board = new FakeBoard("ESP-" + HexFormat.of().withUpperCase().formatHex(mac), "LOCKER");
        String password = board.register(api);
        board.connect(BROKER, password);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "PENDING".equals(board.linkState);
            }
        }, "locker PENDING");
        JsonNode dev = api.get("/api/admin/devices/" + board.deviceId, Api.bearer(owner));
        api.post("/api/admin/devices/" + board.deviceId + "/approve", Api.bearer(owner),
                Map.of("fingerprint", dev.path("keyFingerprint").asString()));
        api.post("/api/owner/devices/" + board.deviceId + "/bind", Api.bearer(owner),
                Map.of("lockerId", lockerId, "reason", "E2E gắn bo tủ"));
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "BOUND".equals(board.linkState);
            }
        }, "locker BOUND");

        kioskKey = api.createPairedKiosk(owner, "LK" + run, "Kiosk tủ E2E");
        String cEmail = "lkhach" + run + "@e2e.local";
        api.post("/api/auth/register", null, Map.of("fullName", "Khach Locker E2E", "email", cEmail,
                "phone", "+843" + String.format("%08d", Long.parseLong(run)), "password", "Khach@1234"));
        markEmailVerified(cEmail);
        customer = api.post("/api/auth/login", null, Map.of("email", cEmail, "password", "Khach@1234"))
                .path("accessToken").asString();
        String iEmail = "lkhac" + run + "@e2e.local";
        api.post("/api/auth/register", null, Map.of("fullName", "Khach Khac E2E", "email", iEmail,
                "phone", "+845" + String.format("%08d", Long.parseLong(run)), "password", "Khach@1234"));
        markEmailVerified(iEmail);
        intruder = api.post("/api/auth/login", null, Map.of("email", iEmail, "password", "Khach@1234"))
                .path("accessToken").asString();

        // Kiosk nghe tin realtime bằng khóa kiosk (như sslos-kiosk/src/lib/realtime.ts).
        WebSocketStompClient stomp = new WebSocketStompClient(new StandardWebSocketClient());
        stomp.setMessageConverter(new Utf8());
        StompHeaders connect = new StompHeaders();
        connect.add("X-Kiosk-Key", kioskKey);
        socket = stomp.connectAsync(API.replaceFirst("^http", "ws") + "/ws", new WebSocketHttpHeaders(), connect,
                new StompSessionHandlerAdapter() { }).get(10, TimeUnit.SECONDS);
        socket.subscribe("/topic/lockers", collect(lockerTopic));
    }

    @AfterAll
    static void teardown() throws Exception {
        if (socket != null) socket.disconnect();
        if (board != null) board.close();
    }

    @Test
    void dropOffWashReturnPickUp() throws Exception {
        JsonNode info = api.get("/api/public/laundry", null);
        assertThat(info.path("enabled").asBoolean()).as(info.toString()).isTrue();
        assertThat(info.path("minimumAmount").asLong()).isEqualTo(60000);

        // 1. Khách đặt ngay: giữ một ngăn, vé gửi đồ; trả mức tối thiểu 3 kg.
        JsonNode order = api.post("/api/laundry/orders", Api.bearer(customer), Map.of("express", false,
                "ironingRequested", false, "note", "Áo trắng giặt riêng"));
        String id = order.path("id").asString();
        socket.subscribe("/topic/orders/" + id, collect(orderTopic));
        assertThat(order.path("status").asString()).isEqualTo("HOLD");
        assertThat(order.path("laundry").path("stage").asString()).isEqualTo("AWAITING_DROP_OFF");
        String dropTicket = ticket(order, "DROP_OFF");
        assertThat(dropTicket).isNotBlank();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                for (String m : lockerTopic) {
                    if (m.contains(lockerCode)) {
                        return true;
                    }
                }
                return false;
            }
        }, "realtime: ngăn được giữ");

        JsonNode intent = api.post("/api/orders/" + id + "/payments", Api.bearer(customer),
                Map.of("option", "FULL", "useWallet", false));
        assertThat(intent.path("gatewayAmount").asLong()).isEqualTo(60000);
        api.post("/api/dev/payments/" + intent.path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "CONFIRMED".equals(order(id).path("status").asString());
            }
        }, "đơn CONFIRMED");
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return !orderTopic.isEmpty();
            }
        }, "realtime: đơn đổi sau khi trả tiền");

        // 2. Kiosk quét vé gửi đồ: ngăn mở; khách bỏ đồ, đóng cửa.
        JsonNode scan = api.post("/api/kiosk/locker/scan", kiosk(), Map.of("ticketToken", dropTicket));
        assertThat(scan.path("outcome").asString()).as(scan.toString()).isEqualTo("OPENED");
        assertThat(scan.path("purpose").asString()).isEqualTo("DROP_OFF");
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("DROP_OFF") != null;
            }
        }, "OPEN DROP_OFF");
        board.closeCompartment(board.lastOpen("DROP_OFF"), true);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "DROPPED_OFF".equals(stage(id));
            }
        }, "DROPPED_OFF");

        // Chưa có nhân viên lấy đồ: khách quét lại vé để bỏ thêm món quên; đơn vẫn DROPPED_OFF.
        JsonNode again = api.post("/api/kiosk/locker/scan", kiosk(), Map.of("ticketToken", dropTicket));
        assertThat(again.path("outcome").asString()).isEqualTo("OPENED");
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                long dropOffs = 0;
                for (JsonNode c : board.commands) {
                    if ("DROP_OFF".equals(c.path("purpose").asString())) {
                        dropOffs++;
                    }
                }
                return dropOffs == 2;
            }
        }, "OPEN DROP_OFF lần 2");
        board.closeCompartment(board.lastOpen("DROP_OFF"), true);
        assertThat(stage(id)).isEqualTo("DROPPED_OFF");

        // Chưa lấy đồ khỏi tủ thì chưa chụp ảnh được.
        assertUploadRejected(id, "INTAKE_PHOTO", "image/jpeg", 409);

        // 3. Nhân viên mở ngăn lấy đồ, cân 5 kg, giặt.
        api.post("/api/staff/laundry-jobs/" + id + "/collect", Api.bearer(owner), Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("STAFF_COLLECT") != null;
            }
        }, "OPEN STAFF_COLLECT");
        board.closeCompartment(board.lastOpen("STAFF_COLLECT"), true);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "RECEIVED".equals(stage(id));
            }
        }, "RECEIVED");
        // Nhân viên đã nhận đồ: vé gửi đồ hết hiệu lực, quét lại không mở ngăn.
        JsonNode used = api.post("/api/kiosk/locker/scan", kiosk(), Map.of("ticketToken", dropTicket));
        assertThat(used.path("outcome").asString()).isEqualTo("USED");

        // Ảnh và tình trạng đồ lúc nhận (lưu ở backend đang cấu hình: đĩa hoặc R2). Ảnh 2,5 MB: quá mặc định 1 MB.
        byte[] intake = jpegBytes(2_500_000);
        byte[] damage = jpegBytes(40_000);
        JsonNode p1 = photo(id, "INTAKE_PHOTO", "Toàn bộ đồ lúc nhận", intake);
        JsonNode p2 = photo(id, "DAMAGE_PHOTO", "Vết ố sẵn ở cổ áo sơ mi trắng", damage);
        JsonNode p3 = photo(id, "ITEM_PHOTO", "Chụp nhầm", jpegBytes(1000));
        assertThat(p2.path("note").asString()).isEqualTo("Vết ố sẵn ở cổ áo sơ mi trắng");
        assertUploadRejected(id, "INTAKE_PHOTO", "application/pdf", 400);
        assertUploadRejected(id, "TRANSFER_PROOF", "image/jpeg", 400);
        api.put("/api/staff/laundry-jobs/" + id + "/condition", Api.bearer(owner),
                Map.of("conditionNote", "Áo sơ mi trắng có vết ố sẵn ở cổ; quần jean rách gối sẵn"));
        api.send("DELETE", "/api/staff/laundry-jobs/" + id + "/photos/" + p3.path("id").asString()
                + "?reason=Chup%20nham%20don", Api.bearer(owner), null, 204);

        JsonNode seen = order(id).path("laundry");
        assertThat(seen.path("conditionNote").asString()).contains("vết ố sẵn ở cổ");
        assertThat(seen.path("photos").size()).isEqualTo(2);
        assertThat(photoBytes(id, p1, customer)).isEqualTo(intake);
        assertThat(photoBytes(id, p2, customer)).isEqualTo(damage);
        // Khách khác không xem được ảnh đơn này.
        assertThat(api.bytes("/api/laundry/orders/" + id + "/photos/" + p1.path("id").asString(), Api.bearer(intruder)))
                .isNull();
        assertThat(api.lastStatus).isEqualTo(404);
        assertThat(api.bytes("/api/staff/laundry-jobs/" + id + "/photos/" + p2.path("id").asString(),
                Api.bearer(owner))).isEqualTo(damage);

        JsonNode quoted = api.post("/api/staff/laundry-jobs/" + id + "/quote", Api.bearer(owner),
                Map.of("measuredWeightKg", 5.0, "note", "Kiểm đồ: không có món hư hỏng"));
        assertThat(quoted.path("laundry").path("stage").asString()).isEqualTo("QUOTED");
        assertThat(quoted.path("laundry").path("quotedAmount").asLong()).isEqualTo(100000);
        api.post("/api/staff/laundry-jobs/" + id + "/progress", Api.bearer(owner), Map.of("step", "WASHING"));
        assertThat(stage(id)).isEqualTo("PROCESSING");
        machinesDone(id);

        // 4. Cất đồ sạch vào ngăn trả đồ: READY, khách có vé nhận đồ.
        api.post("/api/staff/laundry-jobs/" + id + "/return", Api.bearer(owner), Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("STAFF_RETURN") != null;
            }
        }, "OPEN STAFF_RETURN");
        board.closeCompartment(board.lastOpen("STAFF_RETURN"), true);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "READY".equals(stage(id));
            }
        }, "READY");
        photo(id, "RETURN_PHOTO", "Đồ sạch đã gấp, cất ngăn trả", jpegBytes(30_000));
        assertThat(order(id).path("laundry").path("photos").size()).isEqualTo(3);
        String pickupTicket = ticket(order(id), "PICK_UP");
        assertThat(pickupTicket).isNotBlank();

        // 5. Khách quét vé nhận đồ: còn thiếu 40.000 đ -> QR; tiền về đủ thì ngăn tự mở; lấy đồ, đóng cửa.
        JsonNode pickup = api.post("/api/kiosk/locker/scan", kiosk(), Map.of("ticketToken", pickupTicket));
        assertThat(pickup.path("outcome").asString()).as(pickup.toString()).isEqualTo("PAYMENT_REQUIRED");
        assertThat(pickup.path("payment").path("amount").asLong()).isEqualTo(40000);
        api.post("/api/dev/payments/" + pickup.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("PICKUP") != null;
            }
        }, "OPEN PICKUP sau khi trả đủ");
        board.closeCompartment(board.lastOpen("PICKUP"), true);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "PICKED_UP".equals(stage(id));
            }
        }, "PICKED_UP");

        JsonNode done = order(id);
        assertThat(done.path("status").asString()).isEqualTo("COMPLETED");
        assertThat(done.path("paidAmount").asLong()).isEqualTo(100000);

        // Không còn giữ ngăn nào cho đơn đã xong.
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            ResultSet rs = c.createStatement().executeQuery("select count(*) from locker_assignments where order_id = '"
                    + id + "' and active");
            rs.next();
            assertThat(rs.getInt(1)).as("ngăn còn giữ").isZero();
        }
    }

    /**
     * Khách vãng lai gửi giặt hộ ngay tại kiosk: nhập SĐT, trả mức tối thiểu, tiền về thì ngăn tự mở; nhận / mở lại
     * ngăn bằng mã đơn + 4 số cuối SĐT. Hủy tại kiosk khi chưa trả thì nhả ngăn.
     */
    @Test
    void walkInAtKioskOpensCompartmentWhenPaid() throws Exception {
        String guest = "09" + String.format("%08d", Long.parseLong(run) + 31);
        JsonNode booked = api.post("/api/kiosk/laundry", kiosk(), Map.of("phone", guest, "express", false,
                "ironingRequested", false, "note", "Gửi tại kiosk"));
        String id = booked.path("order").path("id").asString();
        String code = booked.path("order").path("code").asString();
        assertThat(booked.path("order").path("channel").asString()).isEqualTo("KIOSK");
        assertThat(booked.path("order").path("status").asString()).isEqualTo("HOLD");
        assertThat(booked.path("payment").path("amount").asLong()).isEqualTo(60000);
        assertThat(booked.path("compartment").asString()).startsWith(lockerCode);
        socket.subscribe("/topic/orders/" + id, collect(orderTopic));

        long opensBefore = dropOffOpens();
        api.post("/api/dev/payments/" + booked.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return dropOffOpens() == opensBefore + 1;
            }
        }, "ngăn tự mở khi tiền về");
        JsonNode kioskView = api.get("/api/kiosk/orders/" + id, kiosk());
        assertThat(kioskView.path("status").asString()).isEqualTo("CONFIRMED");
        board.closeCompartment(board.lastOpen("DROP_OFF"), true);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "DROPPED_OFF".equals(api.get("/api/staff/laundry-jobs/" + id, Api.bearer(owner))
                        .path("laundry").path("stage").asString());
            }
        }, "DROPPED_OFF");

        // Không có vé QR: mở lại ngăn bằng mã đơn + 4 số cuối SĐT đã nhập; sai số thì không tìm thấy.
        String last4 = guest.substring(guest.length() - 4);
        JsonNode reopen = api.post("/api/kiosk/locker/scan", kiosk(), Map.of("orderCode", code, "phoneLast4", last4));
        assertThat(reopen.path("outcome").asString()).isEqualTo("OPENED");
        try {
            api.post("/api/kiosk/locker/scan", kiosk(), Map.of("orderCode", code, "phoneLast4", "0000".equals(last4) ? "1111" : "0000"));
            throw new IllegalStateException("wrong phone should be rejected");
        } catch (AssertionError expected) {
            assertThat(api.lastStatus).isEqualTo(404);
        }

        // Thiếu SĐT: không nhận.
        try {
            api.post("/api/kiosk/laundry", kiosk(), Map.of("express", false));
            throw new IllegalStateException("missing phone should be rejected");
        } catch (AssertionError expected) {
            assertThat(api.lastStatus).isEqualTo(400);
        }

        // Đổi ý khi đang ở màn trả tiền: hủy tại kiosk, ngăn được nhả.
        long free = api.get("/api/public/laundry", null).path("freeCompartments").asLong();
        JsonNode second = api.post("/api/kiosk/laundry", kiosk(), Map.of("phone", guest));
        assertThat(api.get("/api/public/laundry", null).path("freeCompartments").asLong()).isEqualTo(free - 1);
        JsonNode cancelled = api.post("/api/kiosk/orders/" + second.path("order").path("id").asString() + "/cancel",
                kiosk(), null);
        assertThat(cancelled.path("status").asString()).isEqualTo("CANCELLED");
        assertThat(api.get("/api/public/laundry", null).path("freeCompartments").asLong()).isEqualTo(free);
    }

    /**
     * Đồ để quên ở máy giặt: nhân viên cất vào ngăn tủ, khách mở ở kiosk bằng mã đơn + 4 số cuối, xác nhận đã lấy thì ngăn nhả.
     * Đơn đã giặt xong được ghi thẳng vào DB (luồng giặt ở LiveFlowTest).
     */
    @Test
    void itemsLeftInTheDrumArePickedUpFromTheLocker() throws Exception {
        String orderId = java.util.UUID.randomUUID().toString();
        String machineId = java.util.UUID.randomUUID().toString();
        String reservationId = java.util.UUID.randomUUID().toString();
        String code = com.laundry.common.Tokens.orderCode();
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            java.sql.Statement st = c.createStatement();
            st.execute("insert into machines (id, code, machine_type, capacity_kg, cycle_minutes, price_vnd, deployment_status)"
                    + " values ('" + machineId + "', 'F" + run + "', 'WASHER', 8, 30, 30000, 'ACTIVE')");
            st.execute("insert into orders (id, code, qr_token_hash, channel, service, customer_id, status, scheduled_start_at,"
                    + " checkin_opens_at, checkin_deadline_at, total_amount, deposit_amount, paid_amount, policy_snapshot)"
                    + " select '" + orderId + "', '" + code + "', md5(random()::text), 'APP', 'WASH', id, 'COMPLETED',"
                    + " now() - interval '2 hours', now() - interval '2 hours', now() - interval '100 minutes', 30000, 0, 30000,"
                    + " '{}' from users where phone = '+843" + String.format("%08d", Long.parseLong(run)) + "'");
            st.execute("insert into machine_reservations (id, machine_id, kind, starts_at, ends_at) values ('" + reservationId
                    + "', '" + machineId + "', 'ORDER_LEG', now() - interval '2 hours', now() - interval '1 hour')");
            st.execute("insert into order_legs (order_id, leg_no, machine_type, machine_id, reservation_id, price_amount,"
                    + " cycle_minutes, capacity_kg, planned_start_at, status, started_at, finished_at) values ('" + orderId
                    + "', 1, 'WASHER', '" + machineId + "', '" + reservationId + "', 30000, 30, 8, now() - interval '2 hours',"
                    + " 'DONE', now() - interval '2 hours', now() - interval '90 minutes')");
        }
        String staff = "/api/staff/found-items";
        JsonNode option = api.get(staff + "/locker-option?machineId=" + machineId + "&orderId=" + orderId, Api.bearer(owner));
        assertThat(option.path("available").asBoolean()).as(option.toString()).isTrue();

        JsonNode item = api.post(staff, Api.bearer(owner), Map.of("machineId", machineId, "orderId", orderId,
                "items", List.of(Map.of("category", "CLOTHES", "quantity", 2)), "useLocker", true));
        String id = item.path("id").asString();
        assertThat(item.path("locker").path("compartment").asString()).startsWith(lockerCode);
        assertThat(item.path("locker").path("openedAt").isNull()).isFalse();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("STAFF_FOUND_STORE") != null;
            }
        }, "OPEN STAFF_FOUND_STORE");
        board.closeCompartment(board.lastOpen("STAFF_FOUND_STORE"), true);
        JsonNode stored = api.post(staff + "/" + id + "/locker/stored", Api.bearer(owner), null);
        assertThat(stored.path("locker").path("storedAt").isNull()).isFalse();
        assertThat(order(orderId).path("foundItems").get(0).path("compartment").asString()).startsWith(lockerCode);

        Map<String, String> creds = Map.of("orderCode", code, "phoneLast4",
                String.format("%08d", Long.parseLong(run)).substring(4));
        JsonNode scan = api.post("/api/kiosk/scan", kiosk(), creds);
        assertThat(scan.path("outcome").asString()).isEqualTo("FOUND_ITEMS");
        assertThat(scan.path("order").path("foundItems").get(0).path("compartment").asString()).startsWith(lockerCode);
        JsonNode open = api.post("/api/kiosk/found-items/open", kiosk(), creds);
        assertThat(open.path("opened").asBoolean()).as(open.toString()).isTrue();
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("FOUND_PICKUP") != null;
            }
        }, "OPEN FOUND_PICKUP");
        board.closeCompartment(board.lastOpen("FOUND_PICKUP"), true);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                try {
                    api.post("/api/kiosk/found-items/confirm", kiosk(), creds);
                    return true;
                } catch (AssertionError e) {
                    return false;
                }
            }
        }, "xác nhận đã lấy sau khi tủ báo cửa đóng");
        JsonNode done = api.get(staff + "/" + id, Api.bearer(owner));
        assertThat(done.path("status").asString()).isEqualTo("RETURNED");
        assertThat(done.path("selfPickedUp").asBoolean()).isTrue();
        assertThat(done.path("locker").isNull()).isTrue();

        // Món thứ hai: nhân viên đổi ý, chuyển ra kệ (thân JSON một trường).
        JsonNode second = api.post(staff, Api.bearer(owner), Map.of("machineId", machineId, "orderId", orderId,
                "items", List.of(Map.of("category", "TOWEL", "quantity", 1)), "useLocker", true));
        JsonNode shelf = api.post(staff + "/" + second.path("id").asString() + "/shelf", Api.bearer(owner),
                Map.of("storageLocation", "Kệ A"));
        assertThat(shelf.path("storageLocation").asString()).isEqualTo("Kệ A");
        assertThat(shelf.path("locker").isNull()).isTrue();
    }

    /** Máy giặt và máy sấy đã chạy xong một mẻ cho đơn (lượt máy thật ở LiveFlowTest), để được cất đồ sạch vào tủ. */
    private static void machinesDone(String orderId) throws Exception {
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            for (String step : List.of("WASHING", "DRYING")) {
                String type = step.equals("WASHING") ? "WASHER" : "DRYER";
                String machineId = java.util.UUID.randomUUID().toString();
                c.createStatement().execute("insert into machines (id, code, machine_type, capacity_kg, cycle_minutes, price_vnd,"
                        + " deployment_status) values ('" + machineId + "', 'M" + machineId.substring(0, 6).toUpperCase() + "', '"
                        + type + "', 8, 30, 30000, 'ACTIVE')");
                c.createStatement().execute("insert into laundry_machine_runs (order_id, step, machine_id, authorization_id, status,"
                        + " cycle_minutes, authorized_until, started_at, finished_at) values ('" + orderId + "', '" + step + "', '"
                        + machineId + "', gen_random_uuid(), 'DONE', 30, now(), now() - interval '30 minutes', now())");
            }
        }
    }

    /** SĐT nhập ở kiosk trùng tài khoản: đơn gắn vào tài khoản, khách thấy đơn (và vé) trong app. */
    @Test
    void kioskBookingLinksToExistingAccountByPhone() throws Exception {
        String phone = "+843" + String.format("%08d", Long.parseLong(run));
        JsonNode booked = api.post("/api/kiosk/laundry", kiosk(), Map.of("phone", phone));
        String id = booked.path("order").path("id").asString();
        assertThat(order(id).path("code").asString()).isEqualTo(booked.path("order").path("code").asString());
        api.post("/api/kiosk/orders/" + id + "/cancel", kiosk(), null);
    }

    /**
     * Công tắc cửa không ghi nhận (bo báo opened=false, như đơn 7LRM4B): đơn không tự sang bước sau. Khách xác nhận trên
     * kiosk; nhân viên tiếp nhận, lấy đồ, cân, giặt, sấy, ủi (khách chọn), gấp, cất tủ, nhắc khách; khách xác nhận đã lấy.
     */
    @Test
    void doorSensorMissedCustomerConfirmsAtKioskThenFullWorkflow() throws Exception {
        String guest = "09" + String.format("%08d", Long.parseLong(run) + 57);
        JsonNode booked = api.post("/api/kiosk/laundry", kiosk(), Map.of("phone", guest, "ironingRequested", true));
        String id = booked.path("order").path("id").asString();
        long opens = dropOffOpens();
        api.post("/api/dev/payments/" + booked.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return dropOffOpens() == opens + 1;
            }
        }, "ngăn tự mở khi tiền về");
        board.closeCompartment(board.lastOpen("DROP_OFF"), false);   // cảm biến không thấy cửa mở
        Thread.sleep(500);
        assertThat(staffStage(id)).isEqualTo("AWAITING_DROP_OFF");

        // Chưa ghi nhận gửi đồ thì nhân viên không mở ngăn lấy đồ được.
        try {
            api.post("/api/staff/laundry-jobs/" + id + "/collect", Api.bearer(owner), Map.of());
            throw new IllegalStateException("collect before drop-off should be rejected");
        } catch (AssertionError expected) {
            assertThat(api.lastStatus).isEqualTo(409);
        }
        JsonNode confirmed = api.post("/api/kiosk/locker/confirm", kiosk(), Map.of("orderId", id, "purpose", "DROP_OFF"));
        assertThat(confirmed.path("laundry").path("stage").asString()).isEqualTo("DROPPED_OFF");

        JsonNode accepted = api.post("/api/staff/laundry-jobs/" + id + "/accept", Api.bearer(owner), null);
        assertThat(accepted.path("laundry").path("acceptedByName").asString()).isEqualTo("Owner Locker E2E");
        api.post("/api/staff/laundry-jobs/" + id + "/collect", Api.bearer(owner), Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("STAFF_COLLECT") != null;
            }
        }, "OPEN STAFF_COLLECT");
        api.post("/api/staff/laundry-jobs/" + id + "/receive", Api.bearer(owner), null);   // tủ không báo: xác nhận tay
        assertThat(staffStage(id)).isEqualTo("RECEIVED");
        api.post("/api/staff/laundry-jobs/" + id + "/quote", Api.bearer(owner), Map.of("measuredWeightKg", 3.2));
        machinesDone(id);
        for (String step : List.of("WASHING", "DRYING", "IRONING", "FOLDING")) {
            JsonNode r = api.post("/api/staff/laundry-jobs/" + id + "/progress", Api.bearer(owner), Map.of("step", step));
            assertThat(r.path("laundry").path("processingStep").asString()).isEqualTo(step);
        }
        try {
            api.post("/api/staff/laundry-jobs/" + id + "/progress", Api.bearer(owner), Map.of("step", "WASHING"));
            throw new IllegalStateException("going back should be rejected");
        } catch (AssertionError expected) {
            assertThat(api.lastStatus).isEqualTo(409);
        }
        api.post("/api/staff/laundry-jobs/" + id + "/return", Api.bearer(owner), Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("STAFF_RETURN") != null;
            }
        }, "OPEN STAFF_RETURN");
        api.post("/api/staff/laundry-jobs/" + id + "/ready", Api.bearer(owner), null);
        assertThat(staffStage(id)).isEqualTo("READY");
        api.post("/api/staff/laundry-jobs/" + id + "/remind", Api.bearer(owner), null);
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            ResultSet rs = c.createStatement().executeQuery("select count(*) from notifications where order_id = '" + id
                    + "' and type = 'LAUNDRY_READY'");
            rs.next();
            assertThat(rs.getInt(1)).as("khách vãng lai không nhận thông báo (không có SMS)").isZero();
        }

        // Khách nhận đồ: trả nốt (3,2 kg tính 3,5 kg = 70.000 đ, đã trả 60.000 đ) rồi ngăn mở, xác nhận đã lấy.
        String last4 = guest.substring(guest.length() - 4);
        String code = booked.path("order").path("code").asString();
        JsonNode pay = api.post("/api/kiosk/locker/scan", kiosk(), Map.of("orderCode", code, "phoneLast4", last4));
        assertThat(pay.path("outcome").asString()).isEqualTo("PAYMENT_REQUIRED");
        api.post("/api/dev/payments/" + pay.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return board.lastOpen("PICKUP") != null;
            }
        }, "OPEN PICKUP");
        JsonNode done = api.post("/api/kiosk/locker/confirm", kiosk(), Map.of("orderId", id, "purpose", "PICK_UP"));
        assertThat(done.path("laundry").path("stage").asString()).isEqualTo("PICKED_UP");
        assertThat(done.path("status").asString()).isEqualTo("COMPLETED");
    }

    /** Nhân viên xác nhận khách đã gửi đồ khi tủ không ghi nhận (bắt buộc lý do); không chọn ủi thì không có bước ủi. */
    @Test
    void staffConfirmsDropOffWhenLockerMissedIt() throws Exception {
        JsonNode booked = api.post("/api/kiosk/laundry", kiosk(), Map.of("phone", "09" + String.format("%08d", Long.parseLong(run) + 71)));
        String id = booked.path("order").path("id").asString();
        api.post("/api/dev/payments/" + booked.path("payment").path("id").asString() + "/simulate", null, Map.of());
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return "CONFIRMED".equals(api.get("/api/kiosk/orders/" + id, kiosk()).path("status").asString());
            }
        }, "CONFIRMED");
        try {
            api.post("/api/staff/laundry-jobs/" + id + "/dropped-off", Api.bearer(owner), Map.of("reason", ""));
            throw new IllegalStateException("reason required");
        } catch (AssertionError expected) {
            assertThat(api.lastStatus).isEqualTo(400);
        }
        api.post("/api/staff/laundry-jobs/" + id + "/dropped-off", Api.bearer(owner),
                Map.of("reason", "Công tắc cửa ngăn không nhận, đã kiểm tra có đồ"));
        assertThat(staffStage(id)).isEqualTo("DROPPED_OFF");
        api.post("/api/staff/laundry-jobs/" + id + "/receive", Api.bearer(owner), null);
        api.post("/api/staff/laundry-jobs/" + id + "/quote", Api.bearer(owner), Map.of("measuredWeightKg", 3));
        try {
            api.post("/api/staff/laundry-jobs/" + id + "/progress", Api.bearer(owner), Map.of("step", "IRONING"));
            throw new IllegalStateException("ironing not requested");
        } catch (AssertionError expected) {
            assertThat(api.lastStatus).isEqualTo(400);
        }
    }

    static String staffStage(String id) throws Exception {
        return api.get("/api/staff/laundry-jobs/" + id, Api.bearer(owner)).path("laundry").path("stage").asString();
    }

    static long dropOffOpens() {
        long opens = 0;
        for (JsonNode c : board.commands) {
            if ("OPEN".equals(c.path("type").asString()) && "DROP_OFF".equals(c.path("purpose").asString())) {
                opens++;
            }
        }
        return opens;
    }

    /** Đặt rồi hủy khi chưa gửi đồ: ngăn được nhả, tủ có tin realtime. */
    @Test
    void cancelBeforeDropOffReleasesCompartment() throws Exception {
        long freeBefore = api.get("/api/public/laundry", null).path("freeCompartments").asLong();
        JsonNode order = api.post("/api/laundry/orders", Api.bearer(customer), Map.of());
        String id = order.path("id").asString();
        assertThat(api.get("/api/public/laundry", null).path("freeCompartments").asLong()).isEqualTo(freeBefore - 1);
        int seen = lockerTopic.size();
        JsonNode cancelled = api.post("/api/orders/" + id + "/cancel", Api.bearer(customer), null);
        assertThat(cancelled.path("status").asString()).isEqualTo("CANCELLED");
        assertThat(api.get("/api/public/laundry", null).path("freeCompartments").asLong()).isEqualTo(freeBefore);
        await(new Check() {
            @Override
            public boolean ok() throws Exception {
                return lockerTopic.size() > seen;
            }
        }, "realtime: ngăn được nhả");
    }

    // ---- helpers ----

    static JsonNode photo(String id, String purpose, String note, byte[] content) throws Exception {
        return api.upload("/api/staff/laundry-jobs/" + id + "/photos", Api.bearer(owner),
                Map.of("purpose", purpose, "note", note), "anh.jpg", "image/jpeg", content);
    }

    static void assertUploadRejected(String id, String purpose, String contentType, int status) throws Exception {
        try {
            api.upload("/api/staff/laundry-jobs/" + id + "/photos", Api.bearer(owner), Map.of("purpose", purpose),
                    "x.bin", contentType, jpegBytes(100));
            throw new IllegalStateException("upload should be rejected");
        } catch (AssertionError expected) {
            assertThat(api.lastStatus).as(expected.getMessage()).isEqualTo(status);
        }
    }

    /** Ảnh đọc qua URL presigned (R2) nếu có, không thì qua API của khách. */
    static byte[] photoBytes(String orderId, JsonNode uploaded, String token) throws Exception {
        String photoId = uploaded.path("id").asString();
        for (JsonNode p : order(orderId).path("laundry").path("photos")) {
            if (!photoId.equals(p.path("id").asString())) continue;
            String url = p.path("url").asString(null);
            return url != null && !url.isBlank() ? api.bytes(url, null)
                    : api.bytes("/api/laundry/orders/" + orderId + "/photos/" + photoId, Api.bearer(token));
        }
        return null;
    }

    /** Nội dung ngẫu nhiên có chữ ký JPEG: máy chủ kiểm đầu tệp (TC-01). */
    static byte[] jpegBytes(int n) {
        byte[] b = randomBytes(n);
        b[0] = (byte) 0xFF;
        b[1] = (byte) 0xD8;
        b[2] = (byte) 0xFF;
        return b;
    }

    static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new Random().nextBytes(b);
        return b;
    }

    static JsonNode order(String id) throws Exception {
        return api.get("/api/orders/" + id, Api.bearer(customer));
    }

    static String stage(String id) {
        try {
            return order(id).path("laundry").path("stage").asString();
        } catch (Exception e) {
            return "?";
        }
    }

    static String ticket(JsonNode order, String purpose) {
        for (JsonNode t : order.path("laundry").path("tickets")) {
            if (purpose.equals(t.path("purpose").asString()) && t.path("active").asBoolean()) {
                return t.path("ticketToken").asString();
            }
        }
        return null;
    }

    static Map<String, String> kiosk() {
        return Map.of("X-Kiosk-Key", kioskKey);
    }

    static StompFrameHandler collect(List<String> into) {
        return new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                into.add((String) payload);
            }
        };
    }

    /** Đọc thân tin STOMP thành chuỗi JSON, không cần thư viện Jackson của Spring messaging. */
    static final class Utf8 implements MessageConverter {
        @Override
        public Object fromMessage(Message<?> message, Class<?> targetClass) {
            Object p = message.getPayload();
            if (p instanceof byte[]) {
                byte[] b = (byte[]) p;
                return new String(b, StandardCharsets.UTF_8);
            }
            return String.valueOf(p);
        }

        @Override
        public Message<?> toMessage(Object payload, MessageHeaders headers) {
            return null;
        }
    }

    /** Tài khoản khách tự đăng ký phải bấm liên kết xác thực email mới đăng nhập được; test bỏ qua bước mở hộp thư. */
    static void markEmailVerified(String email) throws Exception {
        try (Connection c = DriverManager.getConnection(DB_URL, DB_USER, DB_PASSWORD)) {
            c.createStatement().execute("update users set email_verified_at = now() where email = '" + email + "'");
        }
    }
}
