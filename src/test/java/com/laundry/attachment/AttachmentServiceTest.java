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
import java.util.HashMap;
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

    static MockMultipartFile image(byte[] content) {
        return new MockMultipartFile("file", "a.jpg", "image/jpeg", content);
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
            assertThat(in.readAllBytes()).isEqualTo(content);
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
        MockMultipartFile pdf = new MockMultipartFile("file", "a.pdf", "application/pdf", new byte[]{1});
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
