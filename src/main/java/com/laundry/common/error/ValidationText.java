package com.laundry.common.error;

import jakarta.validation.ConstraintViolation;

import java.lang.annotation.Annotation;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Câu báo tiếng Việt cho lỗi ràng buộc (@NotBlank, @Size, @Min...). Câu mặc định của Hibernate Validator là tiếng Anh
 * và không nói ô nào sai ("must not be blank"), nên ở đây ghép tên ô với điều kiện bị vi phạm:
 * "Họ tên không được để trống", "Ghi chú tối đa 500 ký tự". Ràng buộc tự đặt {@code message} thì giữ nguyên câu đó.
 */
final class ValidationText {

    private static final String DEFAULT_TEMPLATE_PREFIX = "{jakarta.validation.constraints.";
    private static final String HIBERNATE_TEMPLATE_PREFIX = "{org.hibernate.validator.constraints.";
    private static final Map<String, String> LABELS = new HashMap<String, String>();

    static {
        // Tài khoản
        label("fullName", "Họ tên");
        label("email", "Email");
        label("phone", "Số điện thoại");
        label("password", "Mật khẩu");
        label("currentPassword", "Mật khẩu hiện tại");
        label("newPassword", "Mật khẩu mới");
        label("token", "Mã xác nhận");
        label("refreshToken", "Phiên đăng nhập");
        label("roles", "Vai trò");
        // Chung
        label("name", "Tên");
        label("code", "Mã");
        label("title", "Tiêu đề");
        label("body", "Nội dung");
        label("description", "Mô tả");
        label("note", "Ghi chú");
        label("reason", "Lý do");
        label("resolution", "Cách xử lý");
        label("response", "Phản hồi");
        label("status", "Trạng thái");
        label("type", "Loại");
        label("kind", "Loại");
        label("category", "Nhóm");
        label("severity", "Mức độ");
        label("action", "Thao tác");
        label("option", "Lựa chọn");
        label("purpose", "Mục đích");
        label("method", "Phương thức");
        label("terms", "Điều khoản");
        label("address", "Địa chỉ");
        label("count", "Số lượng");
        label("quantity", "Số lượng");
        label("amount", "Số tiền");
        label("displayOrder", "Thứ tự hiển thị");
        label("dayOfWeek", "Thứ trong tuần");
        label("opensAt", "Giờ mở cửa");
        label("closesAt", "Giờ đóng cửa");
        label("startAt", "Thời gian bắt đầu");
        label("startsAt", "Thời gian bắt đầu");
        label("endsAt", "Thời gian kết thúc");
        label("startDate", "Ngày bắt đầu");
        label("endDate", "Ngày kết thúc");
        label("minutes", "Số phút");
        // Máy, tủ, thiết bị
        label("machineId", "Máy");
        label("machineType", "Loại máy");
        label("modelId", "Model máy");
        label("capacityKg", "Tải trọng (kg)");
        label("cycleMinutes", "Thời gian một mẻ (phút)");
        label("compartments", "Số ngăn tủ");
        label("technicalSpecs", "Thông số kỹ thuật");
        label("purchaseCost", "Giá mua");
        label("storageLocation", "Nơi cất");
        label("replacementId", "Máy thay thế");
        label("deviceId", "Mã thiết bị");
        label("deviceType", "Loại thiết bị");
        label("firmwareVersion", "Phiên bản firmware");
        label("fingerprint", "Dấu vân tay thiết bị");
        label("publicKey", "Khóa công khai");
        label("nonce", "Mã nonce");
        label("signature", "Chữ ký");
        label("pollToken", "Mã chờ duyệt");
        label("step", "Bước");
        // Đơn, giá, giặt hộ
        label("orderId", "Đơn");
        label("service", "Dịch vụ");
        label("priceVnd", "Giá");
        label("unitPrice", "Đơn giá");
        label("priceItemId", "Mục bảng giá");
        label("packId", "Gói");
        label("measuredWeightKg", "Khối lượng cân được");
        label("rejectedItems", "Món từ chối");
        label("conditionNote", "Ghi chú tình trạng");
        label("proofAttachmentId", "Ảnh chứng từ");
        // Ví, ngân hàng, mã giảm giá
        label("bankBin", "Ngân hàng");
        label("bankName", "Tên ngân hàng");
        label("accountName", "Tên chủ tài khoản");
        label("accountNumber", "Số tài khoản");
        label("transferReference", "Mã giao dịch");
        label("gateway", "Cổng thanh toán");
        label("maxUses", "Số lượt dùng tối đa");
        label("perCustomerLimit", "Số lượt mỗi khách");
        label("minOrderVnd", "Giá trị đơn tối thiểu");
        // Cài đặt cửa hàng
        label("advanceQuotaPercent", "Tỉ lệ máy cho đặt trước");
        label("depositPercent", "Tỉ lệ đặt cọc");
        label("depositRoundingVnd", "Làm tròn tiền cọc");
        label("maxAdvanceBookingHours", "Đặt trước tối đa (giờ)");
        label("earlyCheckinMinutes", "Nhận máy sớm (phút)");
        label("graceMinutes", "Thời gian chờ khách (phút)");
        label("startWindowMinutes", "Thời gian bắt đầu chạy (phút)");
        label("rescheduleBeforeMinutes", "Đổi lịch trước (phút)");
        label("cleanupMinutes", "Dọn máy (phút)");
        label("unloadMinutes", "Lấy đồ (phút)");
        label("transferMinutes", "Chuyển máy (phút)");
        label("transferExtensionMinutes", "Gia hạn chuyển máy (phút)");
        label("dryerExtensionMaxMinutes", "Gia hạn sấy tối đa (phút)");
        label("kioskMaxWaitMinutes", "Chờ tối đa ở kiosk (phút)");
        label("checkoutRewardVnd", "Thưởng trả máy đúng hạn");
        label("violationThreshold", "Số lần vi phạm");
        label("violationWindowDays", "Khoảng tính vi phạm (ngày)");
        label("violationPenaltyDays", "Số ngày khóa đặt trước");
        label("voucherMinOrderVnd", "Đơn tối thiểu dùng mã");
        label("voucherValidDays", "Hạn dùng mã (ngày)");
        label("lostItemFreeHours", "Giữ đồ bỏ quên miễn phí (giờ)");
        label("lostItemFeePerDay", "Phí giữ đồ bỏ quên mỗi ngày");
        label("lostItemNoticeCount", "Số lần báo đồ bỏ quên");
        label("lostItemDisposeDays", "Thanh lý đồ bỏ quên sau (ngày)");
        label("laundryStandardHours", "Thời gian giặt hộ thường (giờ)");
        label("laundryExpressHours", "Thời gian giặt hộ nhanh (giờ)");
        label("laundryExpressFeeVnd", "Phí giặt hộ nhanh");
        label("laundryMinWeightKg", "Khối lượng giặt hộ tối thiểu");
        label("laundryWeightStepKg", "Bước làm tròn khối lượng");
        label("laundryDropOffWindowMinutes", "Thời gian gửi đồ (phút)");
        label("laundryFreeStorageHours", "Giữ đồ giặt hộ miễn phí (giờ)");
        label("laundryStorageFeePerDay", "Phí giữ đồ giặt hộ mỗi ngày");
        label("laundryComplaintWindowHours", "Thời hạn khiếu nại (giờ)");
        label("laundryCompensationMultiplier", "Hệ số bồi thường");
    }

    private ValidationText() {
    }

    private static void label(String field, String text) {
        LABELS.put(field, text);
    }

    /** "items[0].quantity" -> "Số lượng"; ô chưa có tên tiếng Việt thì gọi chung là "Giá trị nhập". */
    static String label(String path) {
        String field = path == null ? "" : path;
        int dot = field.lastIndexOf('.');
        if (dot >= 0) {
            field = field.substring(dot + 1);
        }
        int bracket = field.indexOf('[');
        if (bracket >= 0) {
            field = field.substring(0, bracket);
        }
        String text = LABELS.get(field);
        return text == null ? "Giá trị nhập" : text;
    }

    /** Câu báo cho một lỗi: câu tự đặt của ràng buộc, hoặc tên ô + điều kiện bằng tiếng Việt. */
    static String message(String path, ConstraintViolation<?> violation, String fallback) {
        if (violation == null) {
            return fallback;
        }
        String template = violation.getMessageTemplate();
        boolean builtIn = template != null
                && (template.startsWith(DEFAULT_TEMPLATE_PREFIX) || template.startsWith(HIBERNATE_TEMPLATE_PREFIX));
        if (!builtIn) {
            return violation.getMessage();
        }
        Annotation annotation = violation.getConstraintDescriptor().getAnnotation();
        Map<String, Object> attributes = violation.getConstraintDescriptor().getAttributes();
        return label(path) + " " + condition(annotation.annotationType().getSimpleName(), attributes,
                violation.getInvalidValue());
    }

    private static String condition(String constraint, Map<String, Object> a, Object value) {
        if ("NotBlank".equals(constraint) || "NotNull".equals(constraint) || "NotEmpty".equals(constraint)) {
            return "không được để trống";
        }
        if ("Size".equals(constraint) || "Length".equals(constraint)) {
            String unit = value == null || value instanceof CharSequence ? "ký tự" : "mục";
            int min = number(a.get("min"));
            int max = number(a.get("max"));
            if (min > 0 && max < Integer.MAX_VALUE) {
                return min == max ? "phải đúng " + max + " " + unit : "từ " + min + " đến " + max + " " + unit;
            }
            if (max < Integer.MAX_VALUE) {
                return "tối đa " + max + " " + unit;
            }
            return "tối thiểu " + min + " " + unit;
        }
        if ("Min".equals(constraint)) {
            return "tối thiểu là " + a.get("value");
        }
        if ("Max".equals(constraint)) {
            return "tối đa là " + a.get("value");
        }
        if ("DecimalMin".equals(constraint)) {
            return (Boolean.FALSE.equals(a.get("inclusive")) ? "phải lớn hơn " : "tối thiểu là ") + a.get("value");
        }
        if ("DecimalMax".equals(constraint)) {
            return (Boolean.FALSE.equals(a.get("inclusive")) ? "phải nhỏ hơn " : "tối đa là ") + a.get("value");
        }
        if ("Positive".equals(constraint)) {
            return "phải lớn hơn 0";
        }
        if ("PositiveOrZero".equals(constraint)) {
            return "không được âm";
        }
        if ("Pattern".equals(constraint)) {
            return "không đúng định dạng";
        }
        if (value instanceof Collection && ((Collection<?>) value).isEmpty()) {
            return "không được để trống";
        }
        return "không hợp lệ";
    }

    private static int number(Object value) {
        return value instanceof Number ? ((Number) value).intValue() : 0;
    }
}
