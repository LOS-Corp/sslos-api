package com.laundry.attachment;

import com.laundry.assisted.LaundryControllers;
import com.laundry.assisted.LaundryPhotoService;
import com.laundry.common.error.BusinessException;
import com.laundry.common.error.ErrorCode;
import com.laundry.security.Actor;
import com.laundry.security.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Lô 10 (F7): hai đường tệp đính kèm chung chỉ của Chủ cửa hàng, vì tệp gồm cả chứng từ hoàn tiền và rút ví. */
class AttachmentAccessTest {

    private final AttachmentService service = mock(AttachmentService.class);
    private final AttachmentController controller = new AttachmentController(service);
    private final Attachment file = new Attachment();
    private final UUID owner = UUID.randomUUID();
    private final MockMultipartFile upload = new MockMultipartFile("file", "a.png", "image/png", new byte[] {1});

    @BeforeEach
    void setUp() {
        file.setContentType("image/png");
        file.setSizeBytes(1);
        when(service.get(file.getId())).thenReturn(file);
        when(service.open(file)).thenAnswer(i -> new ByteArrayInputStream(new byte[] {1}));
        when(service.store("WITHDRAWAL", owner, "TRANSFER_PROOF", upload)).thenReturn(file);
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    private static void signIn(Role role) {
        Actor.User user = new Actor.User(UUID.randomUUID(), "x@example.test", Set.of(role));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user, null, List.of()));
    }

    @Test
    void staffCannotOpenAnAttachmentById() {
        signIn(Role.STAFF);
        assertThatThrownBy(() -> controller.download(file.getId())).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.FORBIDDEN));
        verifyNoInteractions(service);
    }

    @Test
    void staffCannotUploadAnAttachment() {
        signIn(Role.STAFF);
        assertThatThrownBy(() -> controller.upload("WITHDRAWAL", owner, "TRANSFER_PROOF", upload)).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).code()).isEqualTo(ErrorCode.FORBIDDEN));
        verifyNoInteractions(service);
    }

    @Test
    void theOwnerUploadsAndOpensAttachments() {
        signIn(Role.OWNER);
        assertThat(controller.upload("WITHDRAWAL", owner, "TRANSFER_PROOF", upload).getId()).isEqualTo(file.getId());
        assertThat(controller.download(file.getId()).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    /** Ảnh đồ giặt hộ có đường riêng: nhân viên vẫn xem được. */
    @Test
    void staffStillOpenLaundryPhotosThroughTheirOwnRoute() {
        signIn(Role.STAFF);
        UUID order = UUID.randomUUID();
        LaundryPhotoService photos = mock(LaundryPhotoService.class);
        when(photos.photoFor(order, file.getId(), null)).thenReturn(file);
        assertThat(new LaundryControllers.LaundryPhotoController(photos, service, null).staffPhoto(order, file.getId()).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }
}
