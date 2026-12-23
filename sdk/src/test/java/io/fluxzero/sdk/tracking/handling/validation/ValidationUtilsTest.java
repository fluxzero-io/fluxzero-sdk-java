/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.tracking.handling.validation;

import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.configuration.DefaultFluxzero;
import io.fluxzero.sdk.configuration.client.LocalClient;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.ForbidsAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.ForbidsUser;
import io.fluxzero.sdk.tracking.handling.authentication.MockUser;
import io.fluxzero.sdk.tracking.handling.authentication.NoUserRequired;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Builder;
import lombok.Value;
import org.junit.jupiter.api.Test;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.isValid;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValidationUtilsTest {

    @Test
    void reminderExamplePreservesRequiredFieldFailuresWithoutNullGuards() {
        assertThrows(ValidationException.class, () -> ValidationUtils.assertValid(new ConfigureReminder(null)));
        assertThrows(ValidationException.class,
                     () -> ValidationUtils.assertValid(new ConfigureReminder(Duration.ofSeconds(-1))));
        ValidationUtils.assertValid(new ConfigureReminder(Duration.ZERO));
        ValidationUtils.assertValid(new ConfigureReminder(Duration.ofMinutes(1)));
    }

    @Test
    void requiredCollectionElementsAndCascadesProtectThePayloadValidationResult() {
        assertThrows(ValidationException.class, () -> ValidationUtils.assertValid(new ConfigureReminders(null)));
        assertThrows(ValidationException.class, () -> ValidationUtils.assertValid(
                new ConfigureReminders(Arrays.asList((ConfigureReminder) null))));
        assertThrows(ValidationException.class, () -> ValidationUtils.assertValid(
                new ConfigureReminders(List.of(new ConfigureReminder(null)))));
        ValidationUtils.assertValid(new ConfigureReminders(List.of(new ConfigureReminder(Duration.ZERO))));
    }

    @Test
    void rawViolationsDoNotPromiseThePayloadExceptionSuppressionContract() {
        assertThrows(RuntimeException.class,
                     () -> ValidationUtils.getConstraintViolations(new ConfigureReminder(null)));
    }

    record ConfigureReminder(@NotNull Duration delay) {
        @AssertTrue(message = "Choose a non-negative delay.")
        boolean hasNonNegativeDelay() {
            return !delay.isNegative();
        }
    }

    record ConfigureReminders(@NotNull List<@NotNull @Valid ConfigureReminder> reminders) {
        @AssertTrue
        boolean allShortEnough() {
            return reminders.stream().allMatch(r -> r.delay().compareTo(Duration.ofDays(1)) < 0);
        }
    }

    @Test
    void testValidation() {
        assertTrue(isValid(new Foo("bar")));
        assertFalse(isValid(new Foo("")));
        assertTrue(ValidationUtils.checkValidity(new Foo("")).isPresent());
        assertThrows(ValidationException.class, () -> ValidationUtils.assertValid(new Foo("")));
    }

    @Test
    void testValidateWith() {
        assertTrue(isValid(ValidateWithExample.builder().foo(new Foo("bar")).stringInGroup1("bla").build()));
        assertFalse(isValid(ValidateWithExample.builder().foo(new Foo("bar")).stringInGroup1("").build()));
        assertTrue(isValid(ValidateWithExample.builder().foo(new Foo("")).stringInGroup1("bla").build()));
    }

    @Test
    void assertValidReturnValueUsesDefaultValidator() throws Exception {
        Method method = ReturnValueExample.class.getDeclaredMethod("handle");

        ValidationUtils.assertValidReturnValue(new ReturnValueExample(), method, "ok");

        assertThrows(ValidationException.class,
                     () -> ValidationUtils.assertValidReturnValue(new ReturnValueExample(), method, ""));
    }

    @Test
    void getsRawConstraintViolationsWithPropertyPaths() {
        Set<ConstraintViolation<RawViolationExample>> violations =
                ValidationUtils.getConstraintViolations(new RawViolationExample("x", "y", "123"));

        assertEquals(Map.of(
                             "first", "custom message",
                             "second", "custom message",
                             "code", "must match \"[A-Z]{4}[0-9]{7}\""),
                     violations.stream().collect(Collectors.toMap(
                             v -> v.getPropertyPath().toString(), ConstraintViolation::getMessage)));
    }

    @Test
    void convenienceMethodsUseCurrentFluxzeroValidator() {
        Validator validator = new Validator() {
            @Override
            public <T> Optional<ValidationException> checkValidity(T object, Class<?>... groups) {
                return Optional.of(new ValidationException("configured validator", Set.of("configured validator")));
            }
        };
        Fluxzero fluxzero = DefaultFluxzero.builder()
                .replaceValidator(current -> validator)
                .build(LocalClient.newInstance(null));

        try {
            fluxzero.execute(fc -> {
                ValidationException exception = assertThrows(
                        ValidationException.class, () -> ValidationUtils.assertValid(new Object()));
                assertEquals("configured validator", exception.getMessage());
            });
        } finally {
            fluxzero.close(true);
        }
    }

    @Test
    void authorizationFailureDoesNotDiscloseUserOrHandler() {
        User user = new User() {
            @Override
            public String id() {
                return "user-123";
            }

            @Override
            public String getName() {
                return "Display name";
            }

            @Override
            public boolean hasRole(String role) {
                return false;
            }
        };

        UnauthorizedException exception = assertThrows(
                UnauthorizedException.class, () -> ValidationUtils.assertAuthorized(AdminOnly.class, user));

        assertEquals("You are not allowed to perform this action.", exception.getMessage());
    }

    @Test
    void missingAuthenticationDoesNotDiscloseHandler() {
        var failure = assertThrows(
                io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException.class,
                () -> ValidationUtils.assertAuthorized(AdminOnly.class, null));
        assertEquals("Authentication required.", failure.getMessage());
    }

    @Test
    void forbiddenRolesWinBeforePositiveRolesWithoutReorderingUserChecks() {
        var checks = new java.util.ArrayList<String>();
        User allowed = new User() {
            @Override public String id() { return "actor"; }
            @Override public boolean hasRole(String role) { checks.add(role); return role.equals("editor"); }
        };
        assertTrue(ValidationUtils.assertAuthorized(MixedRoles.class, allowed));
        assertEquals(List.of("suspended", "admin", "editor"), checks);
        assertFalse(ValidationUtils.assertAuthorized(MixedRoles.class, new MockUser("admin", "suspended")));
        assertThrows(UnauthorizedException.class,
                     () -> ValidationUtils.assertAuthorized(MixedRoles.class, new MockUser("reader")));
    }

    @Test
    void emptyNegativePolicyStillSilentlyRejectsAnonymousUsers() {
        assertFalse(ValidationUtils.assertAuthorized(EmptyNegativeRoles.class, null));
        assertTrue(ValidationUtils.assertAuthorized(EmptyNegativeRoles.class, new MockUser()));
    }

    @Test
    void emptyPositivePolicyOnlyRequiresAUser() {
        assertThrows(UnauthenticatedException.class, () -> ValidationUtils.assertAuthorized(EmptyRoles.class, null));
        assertTrue(ValidationUtils.assertAuthorized(EmptyRoles.class, new MockUser()));
        assertFalse(ValidationUtils.canIgnoreSilently(EmptyRoles.class));
        assertFalse(ValidationUtils.assertAuthorized(SilentEmptyRoles.class, null));
        assertTrue(ValidationUtils.assertAuthorized(SilentEmptyRoles.class, new MockUser()));
        assertTrue(ValidationUtils.canIgnoreSilently(SilentEmptyRoles.class));
    }

    @Test
    void emptyPositivePolicyWithEmptyNegativePolicyRequiresAUser() {
        assertThrows(UnauthenticatedException.class,
                     () -> ValidationUtils.assertAuthorized(EmptyPositiveAndNegativeRoles.class, null));
        assertTrue(ValidationUtils.assertAuthorized(EmptyPositiveAndNegativeRoles.class, new MockUser()));
    }

    @Test
    void emptyPositivePolicyDoesNotChangeOtherRestrictionsOnTheSameElement() {
        assertFalse(ValidationUtils.assertAuthorized(EmptyAndSilentRole.class, null));
        assertFalse(ValidationUtils.assertAuthorized(EmptyAndSilentRole.class, new MockUser()));
        assertTrue(ValidationUtils.assertAuthorized(EmptyAndSilentRole.class, new MockUser("admin")));
        assertThrows(UnauthenticatedException.class,
                     () -> ValidationUtils.assertAuthorized(SilentEmptyAndForbiddenRole.class, null));
        assertFalse(ValidationUtils.canIgnoreSilently(SilentEmptyAndForbiddenRole.class));
        assertTrue(ValidationUtils.assertAuthorized(EmptyAndPublic.class, null));
        assertTrue(ValidationUtils.assertAuthorized(EmptyAndAnonymous.class, null));
        assertThrows(UnauthorizedException.class,
                     () -> ValidationUtils.assertAuthorized(EmptyAndAnonymous.class, new MockUser()));
    }

    @Test
    void explicitPublicPolicyStillOverridesPositiveAndNegativeRoles() {
        assertTrue(ValidationUtils.assertAuthorized(PublicRoles.class, null));
        assertTrue(ValidationUtils.assertAuthorized(PublicRoles.class, new MockUser("suspended")));
    }

    @RequiresAnyRole({"admin", "editor"})
    @ForbidsAnyRole(value = "suspended", throwIfUnauthorized = false)
    private static class MixedRoles {}

    @ForbidsAnyRole
    private static class EmptyNegativeRoles {}

    @RequiresAnyRole
    private static class EmptyRoles {}

    @RequiresAnyRole(throwIfUnauthorized = false)
    private static class SilentEmptyRoles {}

    @RequiresAnyRole
    @ForbidsAnyRole
    private static class EmptyPositiveAndNegativeRoles {}

    @Retention(RetentionPolicy.RUNTIME)
    @RequiresAnyRole
    private @interface CustomRoles {
        String[] value() default {};

        boolean throwIfUnauthorized() default true;
    }

    @RequiresAnyRole
    @CustomRoles(value = "admin", throwIfUnauthorized = false)
    private static class EmptyAndSilentRole {}

    @RequiresAnyRole(throwIfUnauthorized = false)
    @ForbidsAnyRole("suspended")
    private static class SilentEmptyAndForbiddenRole {}

    @RequiresAnyRole
    @NoUserRequired
    private static class EmptyAndPublic {}

    @RequiresAnyRole
    @ForbidsUser
    private static class EmptyAndAnonymous {}

    @NoUserRequired
    @RequiresAnyRole("admin")
    @ForbidsAnyRole("suspended")
    private static class PublicRoles {}

    @Value
    public static class Foo {
        @NotBlank String bar;
    }

    private record RawViolationExample(@Pattern(regexp = "[0-9]+", message = "custom message") String first,
                                       @Pattern(regexp = "[0-9]+", message = "custom message") String second,
                                       String code) {
        @Pattern(regexp = "[A-Z]{4}[0-9]{7}")
        String getCode() {
            return code;
        }
    }

    private static class ReturnValueExample {
        @NotBlank
        String handle() {
            return "ok";
        }
    }

    @RequiresAnyRole("admin")
    private static class AdminOnly {
    }

    @Value
    @Builder
    @ValidateWith(Group1.class)
    public static class ValidateWithExample {
        @Valid Foo foo;
        @NotBlank(groups = Group1.class) String stringInGroup1;
    }

    public interface Group1 {}

}
