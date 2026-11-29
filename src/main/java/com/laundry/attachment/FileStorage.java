package com.laundry.attachment;

import java.io.InputStream;
import java.time.Duration;

/** Nơi giữ nội dung tệp đính kèm. DB chỉ lưu khóa, loại, kích thước, SHA-256 và backend. */
public interface FileStorage {

    enum Backend { LOCAL, R2 }

    Backend backend();

    void put(String key, byte[] content, String contentType);

    /** Mở luồng đọc; người gọi phải đóng. */
    InputStream open(String key);

    void delete(String key);

    /** URL đọc trực tiếp có hạn (R2 presigned); {@code null} khi backend không hỗ trợ (đọc qua API). */
    default String presignedUrl(String key, String contentType, Duration ttl) {
        return null;
    }
}
