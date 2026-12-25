package com.laundry.attachment;

import com.laundry.common.error.BusinessException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AttachmentServiceTest {

    @TempDir
    Path dir;

    final AttachmentRepository repo = mock(AttachmentRepository.class);

    @AfterEach
    void clear() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
    }

    AttachmentService service(String type, FileStorage... storages) {
        when(repo.saveAndFlush(any())).thenAnswer(new Answer<Object>() {
            @Override
            public Object answer(InvocationOnMock i) {
                return i.getArgument(0);
            }
        });
        return new AttachmentService(repo, List.of(storages), type);
    }

    /** Tệp JPEG: chữ ký đầu tệp rồi tới {@code content}. */
    static MockMultipartFile image(byte[] content) {
        return file("image/jpeg", jpeg(content));
    }

    static byte[] jpeg(byte[] content) {
        return bytes("FFD8FF", content);
    }

    static byte[] bytes(String hex, byte[] content) {
        byte[] head = HexFormat.of().parseHex(hex);
        byte[] all = Arrays.copyOf(head, head.length + content.length);
        System.arraycopy(content, 0, all, head.length, content.length);
        return all;
    }

    static MockMultipartFile file(String type, byte[] content) {
        return new MockMultipartFile("file", "a.jpg", type, content);
    }

    private String stored(MockMultipartFile f, boolean imagesOnly) {
        return service("local", new LocalFileStorage(dir.toString()))
                .store("LAUNDRY_JOB", UUID.randomUUID(), "INTAKE_PHOTO", null, f, imagesOnly).getContentType();
    }

    /** TC-01: tệp chữ đổi đuôi .jpg bị từ chối, không lưu gì. */
    @Test
    void aTextFileRenamedToAnImageIsRefused() {
        FakeR2 r2 = new FakeR2();
        AttachmentService s = service("r2", r2);
        for (byte[] content : List.of("day la tep chu 123".getBytes(), new byte[]{(byte) 0xFF, (byte) 0xD8}, "RIFF1234WAVE".getBytes())) {
            assertThatThrownBy(() -> s.store("LAUNDRY_JOB", UUID.randomUUID(), "INTAKE_PHOTO", null, file("image/jpeg", content), true))
                    .isInstanceOf(BusinessException.class).hasMessage("Tệp này không phải ảnh JPEG, PNG hoặc WebP. Vui lòng chọn ảnh khác");
        }
        assertThatThrownBy(() -> s.store("FOUND_ITEM", UUID.randomUUID(), "ITEM_PHOTO", file("application/pdf", "abc".getBytes())))
                .isInstanceOf(BusinessException.class).hasMessage("Tệp này không phải ảnh JPEG, PNG, WebP hoặc PDF. Vui lòng chọn tệp khác");
        assertThat(r2.objects).isEmpty();
    }

    /** Loại lưu theo nội dung: ảnh PNG / WebP mang đuôi .jpg vẫn nhận và mở đúng; PDF đổi đuôi thành ảnh thì không qua chỗ chỉ nhận ảnh. */
    @Test
    void theStoredTypeFollowsTheContent() {
        byte[] none = new byte[0];
        byte[] pdf = "%PDF-1.7".getBytes();
        assertThat(stored(image(none), true)).isEqualTo("image/jpeg");
        assertThat(stored(file("image/jpeg", bytes("89504E470D0A1A0A", none)), true)).isEqualTo("image/png");
        assertThat(stored(file("image/jpeg", "RIFF1234WEBPVP8 ".getBytes()), true)).isEqualTo("image/webp");
        assertThat(stored(file("application/pdf", pdf), false)).isEqualTo("application/pdf");
        assertThatThrownBy(() -> stored(file("image/jpeg", pdf), true)).isInstanceOf(BusinessException.class);
    }

    @Test
    void localStoresAndReadsBackWithHash() throws Exception {
        AttachmentService s = service("local", new LocalFileStorage(dir.toString()));
        byte[] content = "anh-kiem-do".getBytes();
        Attachment a = s.store("LAUNDRY_JOB", UUID.randomUUID(), "DAMAGE_PHOTO", " Vết ố cổ áo ", image(content), true);
        assertThat(a.getStorageBackend()).isEqualTo(FileStorage.Backend.LOCAL);
        assertThat(a.getNote()).isEqualTo("Vết ố cổ áo");
        assertThat(a.getStorageKey()).startsWith("laundry_job/");
        assertThat(a.getSha256()).hasSize(64);
        try (InputStream in = s.open(a)) {
            assertThat(in.readAllBytes()).isEqualTo(jpeg(content));
        }
        assertThat(s.directUrl(a)).isNull();
    }

    @Test
    void r2PrimaryStillReadsOldLocalFiles() throws Exception {
        FakeR2 r2 = new FakeR2();
        AttachmentService s = service("r2", new LocalFileStorage(dir.toString()), r2);
        Attachment fresh = s.store("LAUNDRY_JOB", UUID.randomUUID(), "INTAKE_PHOTO", null, image(new byte[]{1, 2, 3}), true);
        assertThat(fresh.getStorageBackend()).isEqualTo(FileStorage.Backend.R2);
        assertThat(r2.objects).containsKey(fresh.getStorageKey());
        assertThat(s.directUrl(fresh)).startsWith("https://r2.test/");

        Files.createDirectories(dir.resolve("old"));
        Files.write(dir.resolve("old/x"), new byte[]{9});
        Attachment old = new Attachment();
        old.setStorageKey("old/x");
        old.setStorageBackend(FileStorage.Backend.LOCAL);
        try (InputStream in = s.open(old)) {
            assertThat(in.readAllBytes()).containsExactly(9);
        }
    }

    @Test
    void rollbackDeletesStoredContent() {
        FakeR2 r2 = new FakeR2();
        AttachmentService s = service("r2", new LocalFileStorage(dir.toString()), r2);
        TransactionSynchronizationManager.initSynchronization();
        Attachment a = s.store("LAUNDRY_JOB", UUID.randomUUID(), "INTAKE_PHOTO", null, image(new byte[]{1}), true);
        assertThat(r2.objects).containsKey(a.getStorageKey());
        for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
            sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        }
        assertThat(r2.objects).isEmpty();
    }

    @Test
    void laundryPhotosRejectPdfAndBadPurpose() {
        AttachmentService s = service("local", new LocalFileStorage(dir.toString()));
        MockMultipartFile pdf = new MockMultipartFile("file", "a.pdf", "application/pdf", "%PDF-1.7".getBytes());
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                s.store("LAUNDRY_JOB", UUID.randomUUID(), "INTAKE_PHOTO", null, pdf, true);
            }
        }).isInstanceOf(BusinessException.class);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                s.store("LAUNDRY_JOB", UUID.randomUUID(), "SELFIE", null, image(new byte[]{1}), true);
            }
        }).isInstanceOf(BusinessException.class);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                s.store("LAUNDRY_JOB", UUID.randomUUID(), "INTAKE_PHOTO", "x".repeat(301),
                        image(new byte[]{1}), true);
            }
        }).isInstanceOf(BusinessException.class);
        // Chứng từ chuyển khoản vẫn nhận PDF như trước.
        assertThat(s.store("WITHDRAWAL", UUID.randomUUID(), "TRANSFER_PROOF", pdf).getContentType())
                .isEqualTo("application/pdf");
    }

    @Test
    void r2SelectedWithoutConfigFailsFast() {
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                service("r2", new LocalFileStorage(dir.toString()));
            }
        }).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                new R2FileStorage("", "", "key", "secret", "bucket", "");
            }
        }).isInstanceOf(IllegalStateException.class).hasMessageContaining("R2_ACCOUNT_ID");
    }

    static final class FakeR2 implements FileStorage {
        final Map<String, byte[]> objects = new HashMap<>();

        public Backend backend() {
            return Backend.R2;
        }

        public void put(String key, byte[] content, String contentType) {
            objects.put(key, content);
        }

        public InputStream open(String key) {
            return new ByteArrayInputStream(objects.get(key));
        }

        public void delete(String key) {
            objects.remove(key);
        }

        @Override
        public String presignedUrl(String key, String contentType, Duration ttl) {
            return "https://r2.test/" + key;
        }
    }
}
