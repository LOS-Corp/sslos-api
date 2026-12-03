package com.laundry.attachment;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.io.InputStream;
import java.net.URI;
import java.time.Duration;

/**
 * Cloudflare R2 qua API S3. Bật bằng {@code STORAGE_TYPE=r2} và các biến {@code R2_*}; bucket để riêng tư, ảnh được
 * đọc qua API (đã kiểm quyền) hoặc URL presigned ngắn hạn. Không cần cấu hình CORS: tải lên đi qua backend.
 */
@Component
@ConditionalOnProperty(prefix = "app.storage", name = "type", havingValue = "r2")
@Slf4j
public class R2FileStorage implements FileStorage {

    private final S3Client s3;
    private final S3Presigner presigner;
    private final String bucket;
    private final String prefix;

    public R2FileStorage(@Value("${app.storage.r2.account-id:}") String accountId,
                         @Value("${app.storage.r2.endpoint:}") String endpoint,
                         @Value("${app.storage.r2.access-key-id:}") String accessKeyId,
                         @Value("${app.storage.r2.secret-access-key:}") String secretAccessKey,
                         @Value("${app.storage.r2.bucket:}") String bucket,
                         @Value("${app.storage.r2.key-prefix:}") String prefix) {
        String url = !endpoint.isBlank() ? endpoint
                : accountId.isBlank() ? "" : "https://" + accountId + ".r2.cloudflarestorage.com";
        if (url.isBlank() || accessKeyId.isBlank() || secretAccessKey.isBlank() || bucket.isBlank()) {
            throw new IllegalStateException("STORAGE_TYPE=r2 cần R2_ACCOUNT_ID (hoặc R2_ENDPOINT), R2_ACCESS_KEY_ID, "
                    + "R2_SECRET_ACCESS_KEY và R2_BUCKET");
        }
        AwsBasicCredentials basic = AwsBasicCredentials.create(accessKeyId, secretAccessKey);
        StaticCredentialsProvider credentials = StaticCredentialsProvider.create(basic);
        S3Configuration pathStyle = S3Configuration.builder().pathStyleAccessEnabled(true).build();
        this.s3 = S3Client.builder()
                .endpointOverride(URI.create(url))
                .region(Region.of("auto"))
                .credentialsProvider(credentials)
                .serviceConfiguration(pathStyle)
                // R2 không nhận mọi kiểu checksum mặc định của SDK mới: chỉ tính khi API bắt buộc.
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .httpClient(UrlConnectionHttpClient.create())
                .build();
        this.presigner = S3Presigner.builder()
                .endpointOverride(URI.create(url))
                .region(Region.of("auto"))
                .credentialsProvider(credentials)
                .serviceConfiguration(pathStyle)
                .build();
        this.bucket = bucket;
        this.prefix = prefix == null ? "" : prefix;
        log.info("[STORAGE] Cloudflare R2 bucket {} at {}", bucket, url);
    }

    @Override
    public Backend backend() {
        return Backend.R2;
    }

    @Override
    public void put(String key, byte[] content, String contentType) {
        s3.putObject(PutObjectRequest.builder().bucket(bucket).key(prefix + key).contentType(contentType)
                .contentLength((long) content.length).build(), RequestBody.fromBytes(content));
    }

    @Override
    public InputStream open(String key) {
        return s3.getObject(GetObjectRequest.builder().bucket(bucket).key(prefix + key).build());
    }

    @Override
    public void delete(String key) {
        s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(prefix + key).build());
    }

    @Override
    public String presignedUrl(String key, String contentType, Duration ttl) {
        GetObjectRequest get = GetObjectRequest.builder().bucket(bucket).key(prefix + key)
                .responseContentType(contentType).build();
        return presigner.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(ttl)
                .getObjectRequest(get).build()).url().toString();
    }

    @PreDestroy
    void close() {
        s3.close();
        presigner.close();
    }
}
