package com.laundry.e2e;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

/** HTTP tối giản cho test đầu-cuối: ném lỗi kèm nội dung khi status không như mong đợi. */
final class Api {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HttpClient http = HttpClient.newHttpClient();
    private final String base;
    int lastStatus;

    Api(String base) {
        this.base = base;
    }

    JsonNode get(String path, Map<String, String> headers) throws Exception {
        return send("GET", path, headers, null, 200);
    }

    JsonNode post(String path, Map<String, String> headers, Object body) throws Exception {
        return send("POST", path, headers, body, -1);
    }

    JsonNode put(String path, Map<String, String> headers, Object body) throws Exception {
        return send("PUT", path, headers, body, -1);
    }

    JsonNode send(String method, String path, Map<String, String> headers, Object body, int expect) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json");
        addHeaders(b, headers);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        lastStatus = r.statusCode();
        boolean ok = expect > 0 ? r.statusCode() == expect : r.statusCode() / 100 == 2;
        if (!ok) throw new AssertionError(method + " " + path + " -> " + r.statusCode() + " " + r.body());
        return r.body().isEmpty() ? JSON.createObjectNode() : JSON.readTree(r.body());
    }

    /** POST multipart/form-data: các trường chữ + một tệp {@code file}. */
    JsonNode upload(String path, Map<String, String> headers, Map<String, String> fields, String fileName,
                    String contentType, byte[] content) throws Exception {
        String boundary = "e2e" + System.nanoTime();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (Map.Entry<String, String> f : fields.entrySet()) {
            out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n"
                    + f.getValue() + "\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName
                + "\"\r\nContent-Type: " + contentType + "\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        out.write(content);
        out.write(("\r\n--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(out.toByteArray()));
        addHeaders(b, headers);
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        lastStatus = r.statusCode();
        if (r.statusCode() / 100 != 2) throw new AssertionError("UPLOAD " + path + " -> " + r.statusCode() + " " + r.body());
        return JSON.readTree(r.body());
    }

    /** GET nội dung nhị phân; trả {@code null} và ghi {@link #lastStatus} khi không phải 200. */
    byte[] bytes(String url, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url.startsWith("http") ? url : base + url)).GET();
        addHeaders(b, headers);
        HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        lastStatus = r.statusCode();
        return r.statusCode() == 200 ? r.body() : null;
    }

    /** Thêm các header (nếu có) vào request. */
    private static void addHeaders(HttpRequest.Builder b, Map<String, String> headers) {
        if (headers == null) {
            return;
        }
        for (Map.Entry<String, String> h : headers.entrySet()) {
            b.header(h.getKey(), h.getValue());
        }
    }

    /** Tạo kiosk rồi ghép bằng mã 6 số như kiosk thật; trả khóa kiosk nhận được. */
    String createPairedKiosk(String adminToken, String code, String name) throws Exception {
        String kioskId = post("/api/admin/kiosks", bearer(adminToken), Map.of("code", code, "name", name)).path("id").asString();
        JsonNode started = send("POST", "/api/public/kiosk-pairings", null, Map.of(), 201);
        post("/api/admin/kiosks/" + kioskId + "/pair", bearer(adminToken),
                Map.of("code", started.path("code").asString(), "reason", "E2E ghép kiosk"));
        return post("/api/public/kiosk-pairings/" + started.path("pairingId").asString() + "/status", null,
                Map.of("pollToken", started.path("pollToken").asString())).path("apiKey").asString();
    }

    static Map<String, String> bearer(String token) {
        return Map.of("Authorization", "Bearer " + token);
    }
}
