package com.laundry.user;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Quy tắc mật khẩu chung: chữ hoa, chữ thường, số và ký tự đặc biệt, 8–72 ký tự. */
class PasswordRuleTest {

    @Test
    void requiresASpecialCharacter() {
        assertThat("Strong#123").matches(UserDtos.PASSWORD_REGEX);
        assertThat("Mat khau 1A").matches(UserDtos.PASSWORD_REGEX);
        assertThat("Strong123").doesNotMatch(UserDtos.PASSWORD_REGEX);
        assertThat("strong#123").doesNotMatch(UserDtos.PASSWORD_REGEX);
        assertThat("St#1").doesNotMatch(UserDtos.PASSWORD_REGEX);
    }
}
