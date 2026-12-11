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

    /** Mẫu LIKE "%chữ đã bỏ dấu%". */
    public static String like(String text) {
        return "%" + fold(text) + "%";
    }
}
