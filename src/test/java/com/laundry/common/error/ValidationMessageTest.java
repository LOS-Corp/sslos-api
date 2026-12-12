package com.laundry.common.error;

import com.laundry.auth.AuthController;
import com.laundry.security.Role;
import com.laundry.user.UserDtos;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.beanvalidation.SpringValidatorAdapter;
import org.springframework.web.bind.MethodArgumentNotValidException;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Lỗi nhập liệu phải nói rõ ô nào sai bằng tiếng Việt, cả trong message lẫn fields. */
class ValidationMessageTest {

    static ValidatorFactory factory;
    static Validator validator;
    final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/auth/register");

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    @Test
    void weakPasswordIsNamedInTheMessage() throws Exception {
        ApiError body = invalid(new AuthController.RegisterRequest("An", "an@gmail.com", "0901234567", "abc"));
        assertThat(body.getMessage()).isEqualTo(UserDtos.PASSWORD_MESSAGE);
        assertThat(body.getFields()).containsEntry("password", UserDtos.PASSWORD_MESSAGE);
    }

    @Test
    void emailWithoutDomainSuffixIsRejected() throws Exception {
        ApiError body = invalid(new AuthController.RegisterRequest("An", "s@a", "0901234567", "Abcdef12!"));
        assertThat(body.getFields()).containsOnlyKeys("email");
        assertThat(body.getMessage()).isEqualTo(UserDtos.EMAIL_MESSAGE);
    }

    @Test
    void normalEmailIsAccepted() {
        assertThat(validator.validate(new AuthController.RegisterRequest("An", "an.nguyen@fpt.edu.vn", "0901234567",
                "Abcdef12!"))).isEmpty();
    }

    @Test
    void personNamesAcceptLettersOfAnyLanguageDigitsAndNamePunctuation() {
        for (String name : new String[]{"Nguyễn Văn Á", "Nguye\u0302\u0303n An", "José", "Lê T. Hoa", "Anne-Marie", "O'Neil",
                "O’Neil", "Nhân viên 1", "王小明", " An "}) {
            for (Object dto : everyDtoWithAName(name)) {
                assertThat(validator.validateProperty(dto, "fullName")).as(name + " in " + dto.getClass()).isEmpty();
            }
        }
    }

    @Test
    void oddCharactersInAPersonNameAreRejectedWhereverANameIsSaved() throws Exception {
        for (String name : new String[]{"Henith,÷=/_", "<b>An</b>", "An@", "An 😀", "1 An", "-An", "...", "An\nBình"}) {
            for (Object dto : everyDtoWithAName(name)) {
                assertThat(invalid(dto).getFields()).as(name + " in " + dto.getClass())
                        .containsEntry("fullName", UserDtos.NAME_MESSAGE);
            }
        }
    }

    private static Object[] everyDtoWithAName(String name) {
        return new Object[]{
                new AuthController.RegisterRequest(name, "an@gmail.com", "0901234567", "Abcdef12!"),
                new UserDtos.CreateStaff(name, "an@gmail.com", "0901234567", "Abcdef12!"),
                new UserDtos.UpdateProfile(name, "0901234567"),
                new UserDtos.CreateUser(name, "an@gmail.com", "0901234567", "Abcdef12!", Set.of(Role.STAFF)),
                new UserDtos.AdminUpdateProfile(name, "0901234567", "Sửa tên")};
    }

    @Test
    void builtInConstraintsGetVietnameseTextWithTheFieldName() throws Exception {
        String longName = "x".repeat(121);
        ApiError body = invalid(new AuthController.RegisterRequest(longName, "an@gmail.com", "", "Abcdef12!"));
        assertThat(body.getFields())
                .containsEntry("fullName", "Họ tên tối đa 120 ký tự")
                .containsEntry("phone", "Số điện thoại không được để trống");
        assertThat(body.getMessage()).contains("Họ tên tối đa 120 ký tự").contains("Số điện thoại không được để trống")
                .doesNotContain("must");
    }

    @Test
    void constraintViolationsAreTranslatedToo() {
        Set<? extends jakarta.validation.ConstraintViolation<?>> violations =
                validator.validate(new AuthController.RegisterRequest("", "an@gmail.com", "0901234567", "Abcdef12!"));
        ResponseEntity<ApiError> response = handler.constraint(
                new ConstraintViolationException(violations), request);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody().getMessage()).isEqualTo("Họ tên không được để trống");
    }

    @Test
    void summaryFallsBackToTheGenericTextWhenNoFieldSaysAnything() {
        assertThat(GlobalExceptionHandler.summary(java.util.Map.<String, String>of()))
                .isEqualTo(ErrorCode.VALIDATION_FAILED.message());
    }

    private ApiError invalid(Object dto) throws Exception {
        BeanPropertyBindingResult result = new BeanPropertyBindingResult(dto, "request");
        new SpringValidatorAdapter(validator).validate(dto, result);
        MethodParameter parameter = new MethodParameter(
                ValidationMessageTest.class.getDeclaredMethod("endpoint", Object.class), 0);
        ResponseEntity<ApiError> response = handler.invalid(new MethodArgumentNotValidException(parameter, result),
                request);
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        return response.getBody();
    }

    @SuppressWarnings("unused")
    private void endpoint(Object body) {
    }
}
