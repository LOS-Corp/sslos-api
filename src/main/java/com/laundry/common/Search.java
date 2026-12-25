package com.laundry.common;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Tìm kiếm không phân biệt dấu tiếng Việt (UAT B6): "le thu ha" tìm ra "Lê Thu Hà". Cột trong SQL bỏ dấu bằng {@code translate()}
 * có sẵn của Postgres (không cần extension unaccent); chữ người dùng gõ bỏ dấu bằng {@link #fold(String)} trước khi so.
 */
public final class Search {

    /** Chữ có dấu tiếng Việt (thường và hoa) và chữ không dấu tương ứng, cùng độ dài. */
    public static final String ACCENTED = "àÀáÁảẢãÃạẠăĂằẰắẮẳẲẵẴặẶâÂầẦấẤẩẨẫẪậẬèÈéÉẻẺẽẼẹẸêÊềỀếẾểỂễỄệỆìÌíÍỉỈĩĨịỊòÒóÓỏỎõÕọỌôÔồỒốỐổỔỗỖộỘơƠờỜớỚởỞỡỠợỢùÙúÚủỦũŨụỤưƯừỪứỨửỬữỮựỰỳỲýÝỷỶỹỸỵỴđĐ";
    public static final String PLAIN = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaeeeeeeeeeeeeeeeeeeeeeeiiiiiiiiiioooooooooooooooooooooooooooooooooouuuuuuuuuuuuuuuuuuuuuuyyyyyyyyyydd";

    private Search() {
    }

    /** Biểu thức SQL: cột viết thường, bỏ dấu. Chỉ nhận biểu thức do code viết, không bao giờ nhận chữ người dùng. */
    public static String sql(String expression) {
        return "translate(lower(" + expression + "), '" + ACCENTED + "', '" + PLAIN + "')";
    }

    /** Chữ người dùng gõ: bỏ khoảng trắng hai đầu, viết thường, bỏ dấu (đ thành d). */
    public static String fold(String text) {
        if (text == null) return "";
        String stripped = Normalizer.normalize(text.trim(), Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        return stripped.replace('đ', 'd').replace('Đ', 'D').toLowerCase(Locale.ROOT);
    }

    /**
     * Chữ tìm trong cột số điện thoại (lưu dạng +84…): gõ "0901 234" thì tìm "901234". Không phải số bắt đầu bằng 0 thì
     * giữ như {@link #fold(String)}.
     */
    public static String phone(String text) {
        String digits = fold(text).replaceAll("[\\s.\\-()]", "");
        return digits.matches("0\\d+") ? digits.substring(1) : fold(text);
    }

    /** Mã khách đọc (mã đơn, mã yêu cầu), viết thường; bỏ dấu # ở đầu như trên màn hình. */
    public static String code(String text) {
        return fold(text).replaceFirst("^#\\s*(?=\\S)", "");
    }

    /**
     * Mẫu LIKE tìm theo số điện thoại; rỗng = không tìm theo số. Đúng 4 chữ số là 4 số cuối: so đuôi số, giữ cả số 0 đầu
     * (VN-13). Dưới 4 số thì không tìm, vì khớp quá nhiều.
     */
    public static String phoneLike(String text) {
        String digits = code(text).replaceAll("[\\s.\\-()]", "");
        if (digits.matches("\\d{4}")) return "%" + digits;
        return digits.matches("\\+?\\d{4,}") ? "%" + phone(digits) + "%" : "";
    }

    /** Mẫu LIKE "%chữ đã bỏ dấu%". */
    public static String like(String text) {
        return "%" + fold(text) + "%";
    }
}
