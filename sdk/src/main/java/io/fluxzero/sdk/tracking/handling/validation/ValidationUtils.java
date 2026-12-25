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
 *
 */

package io.fluxzero.sdk.tracking.handling.validation;

import io.fluxzero.common.reflection.DefaultMemberInvoker;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.tracking.handling.authentication.ForbidsAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.ForbidsUser;
import io.fluxzero.sdk.tracking.handling.authentication.NoUserRequired;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresAnyRole;
import io.fluxzero.sdk.tracking.handling.authentication.RequiresUser;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthenticatedException;
import io.fluxzero.sdk.tracking.handling.authentication.UnauthorizedException;
import io.fluxzero.sdk.tracking.handling.authentication.User;
import jakarta.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import static io.fluxzero.common.ObjectUtils.memoize;
import static io.fluxzero.common.reflection.ReflectionUtils.getPackageAndParentPackages;
import static io.fluxzero.common.reflection.ReflectionUtils.getPackageAnnotations;
import static io.fluxzero.common.reflection.ReflectionUtils.getTypeAnnotations;
import static java.lang.String.format;
import static java.util.stream.Stream.concat;

/**
 * Utility class providing common validation and authorization routines for message payloads such as commands, queries,
 * and web requests.
 * <p>
 * The {@code ValidationUtils} class supports two primary responsibilities:
 * <ol>
 *     <li><strong>Object validation</strong>: Validates message payloads using the {@link Validator} configured on the
 *     current {@link Fluxzero} instance, falling back to {@link #defaultValidator}, and optionally applying validation
 *     groups specified via {@link ValidateWith} annotations.</li>
 *     <li><strong>Authorization enforcement</strong>: Performs role-based access checks based on annotations such as
 *     {@link RequiresAnyRole}, {@link ForbidsAnyRole}, and {@link NoUserRequired} declared on classes, methods, or packages.</li>
 * </ol>
 *
 * <h2>Validation</h2>
 * <p>
 * Validation is typically executed automatically by the {@link ValidatingInterceptor} before invoking handler methods.
 * Programmatic convenience methods such as {@link #assertValid(Object, Class[])} use the validator configured on the
 * current {@code Fluxzero} instance when one is bound to the current execution. Outside a Fluxzero context, the default
 * validator implementation is used. That default is loaded via {@link java.util.ServiceLoader} (e.g.
 * {@code DefaultValidator}).
 * <p>
 * Methods like {@link #assertValid(Object, Class[])} and {@link #checkValidity(Object, Validator, Class[])}
 * support recursive validation of collections and custom validation groups.
 *
 * <h2>Authorization</h2>
 * <p>
 * The class also performs role-based security checks. Handler methods or message payloads can declare required roles,
 * which are evaluated against the current {@link User}. If authorization fails, the utility throws either
 * {@link UnauthenticatedException} or {@link UnauthorizedException}.
 *
 * <h2>Examples</h2>
 * <pre>{@code
 * ValidationUtils.assertValid(payload); // Validate a single object
 * boolean isValid = ValidationUtils.isValid(payload, MyGroup.class); // Validate with a group
 *
 * User user = ...;
 * ValidationUtils.assertAuthorized(MyCommand.class, user); // Authorization check
 * }</pre>
 *
 * @see Validator
 * @see ValidatingInterceptor
 * @see RequiresAnyRole
 * @see ForbidsAnyRole
 * @see NoUserRequired
 * @see ValidateWith
 * @see UnauthenticatedException
 * @see UnauthorizedException
 */
@Slf4j
public class ValidationUtils {
    /**
     * Returns the default {@link Validator} used for message validation.
     * <p>
     * This is resolved via Java's {@link ServiceLoader} mechanism. If no custom {@link Validator} is found, a default
     * Jakarta Validation implementation is used.
     */
    public static final Validator defaultValidator = Optional.of(ServiceLoader.load(Validator.class))
            .map(ServiceLoader::iterator).filter(Iterator::hasNext).map(Iterator::next)
            .orElseGet(DefaultValidator::createDefault);
    private static final RequiredRole noUserRequired = new RequiredRole(null, false, false, false);
    private static final ClassValue<Class<?>[]> validationGroups = new ClassValue<>() {
        @Override
        protected Class<?>[] computeValue(Class<?> type) {
            ValidateWith annotation = ReflectionUtils.getTypeAnnotation(type, ValidateWith.class);
            return annotation == null ? new Class<?>[0] : annotation.value();
        }
    };

    /*
        Check object validity
     */

    /**
     * Checks whether the provided object is valid, using the current Fluxzero {@link Validator} and validation groups.
     *
     * @param object the object to validate
     * @param groups optional validation groups
     * @return an {@link Optional} containing a {@link ValidationException} if validation fails, or empty if valid
     */
    public static Optional<ValidationException> checkValidity(Object object, Class<?>... groups) {
        return checkValidity(object, currentValidator(), groups);
    }

    /**
     * Validates the object using the current Fluxzero validator and returns structured constraint violations with
     * property paths.
     * <p>
     * This method is intended for tests, diagnostics, and integrations that need structured validation
     * output instead of the formatted messages stored in {@link ValidationException}.
     *
     * @param object the object to validate
     * @param groups optional validation groups
     * @param <T>    object type
     * @return structured constraint violations
     */
    public static <T> Set<ConstraintViolation<T>> getConstraintViolations(T object, Class<?>... groups) {
        return getConstraintViolations(object, currentValidator(), groups);
    }

    /**
     * Validates each element in the collection using the current Fluxzero validator and returns structured constraint
     * violations.
     *
     * @param objects the objects to validate
     * @param groups  optional validation groups
     * @return structured constraint violations for the collection elements
     */
    public static Set<ConstraintViolation<?>> getConstraintViolations(Collection<?> objects, Class<?>... groups) {
        return getConstraintViolations(objects, currentValidator(), groups);
    }

    /**
     * Returns {@code true} if the given object is valid using the current Fluxzero {@link Validator} and validation
     * groups.
     *
     * @param object the object to validate
     * @param groups optional validation groups
     * @return {@code true} if valid, {@code false} otherwise
     */
    public static boolean isValid(Object object, Class<?>... groups) {
        return isValid(object, currentValidator(), groups);
    }

    /**
     * Asserts that the given object is valid, using the current Fluxzero {@link Validator}.
     * <p>
     * Throws a {@link ValidationException} if the object fails validation.
     *
     * @param object the object to validate
     * @param groups optional validation groups
     * @throws ValidationException if validation fails
     */
    public static void assertValid(Object object, Class<?>... groups) {
        assertValid(object, currentValidator(), groups);
    }

    /**
     * Checks whether the provided object is valid using the given {@link Validator} and validation groups.
     *
     * @param object    the object to validate
     * @param validator the validator to use
     * @param groups    optional validation groups
     * @return an {@link Optional} containing a {@link ValidationException} if invalid, or empty if valid
     */
    public static Optional<ValidationException> checkValidity(Object object, Validator validator, Class<?>... groups) {
        if (object instanceof Collection<?>) {
            return ((Collection<?>) object).stream().map(
                            o -> checkValidity(o, validator, groups)).reduce((a, b) -> a.isEmpty() ? b : a)
                    .orElse(Optional.empty());
        } else {
            return validator.checkValidity(object, getValidationGroups(object, groups));
        }
    }

    /**
     * Validates the object using the provided validator and returns structured constraint violations with property paths.
     *
     * @param object    the object to validate
     * @param validator the validator to use
     * @param groups    optional validation groups
     * @param <T>       object type
     * @return structured constraint violations
     * @throws UnsupportedOperationException if the supplied validator does not expose raw violations
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static <T> Set<ConstraintViolation<T>> getConstraintViolations(
            T object, Validator validator, Class<?>... groups) {
        if (object instanceof Collection<?> collection) {
            return (Set) getConstraintViolations(collection, validator, groups);
        }
        return validator.getConstraintViolations(object, getValidationGroups(object, groups));
    }

    /**
     * Validates each element in the collection using the provided validator and returns structured constraint violations.
     *
     * @param objects   the objects to validate
     * @param validator the validator to use
     * @param groups    optional validation groups
     * @return structured constraint violations for the collection elements
     * @throws UnsupportedOperationException if the supplied validator does not expose raw violations
     */
    public static Set<ConstraintViolation<?>> getConstraintViolations(
            Collection<?> objects, Validator validator, Class<?>... groups) {
        Set<ConstraintViolation<?>> result = new LinkedHashSet<>();
        if (objects == null) {
            return result;
        }
        for (Object element : objects) {
            result.addAll(getConstraintViolations(element, validator, groups));
        }
        return result;
    }

    /**
     * Returns {@code true} if the object is valid, using the given {@link Validator} and validation groups.
     *
     * @param object    the object to validate
     * @param validator the validator to use
     * @param groups    optional validation groups
     * @return {@code true} if valid, {@code false} otherwise
     */
    public static boolean isValid(Object object, Validator validator, Class<?>... groups) {
        if (object instanceof Collection<?>) {
            return ((Collection<?>) object).stream().map(
                    o -> isValid(o, validator, groups)).reduce((a, b) -> a && b).orElse(true);
        } else {
            return validator.isValid(object, getValidationGroups(object, groups));
        }
    }

    /**
     * Asserts that the object is valid using the given {@link Validator} and validation groups.
     * <p>
     * Throws a {@link ValidationException} if validation fails.
     *
     * @param object    the object to validate
     * @param validator the validator to use
     * @param groups    optional validation groups
     * @throws ValidationException if validation fails
     */
    public static void assertValid(Object object, Validator validator, Class<?>... groups) {
        if (object instanceof Iterable<?>) {
            ((Iterable<?>) object).forEach(o -> assertValid(o, validator, groups));
        } else {
            validator.assertValid(object, getValidationGroups(object, groups));
        }
    }

    /**
     * Asserts that executable arguments satisfy Jakarta Validation constraints declared on method or constructor
     * parameters.
     *
     * @param target     the target object for method invocation (ignored for constructors and static methods)
     * @param executable the executable that will be invoked
     * @param arguments  resolved argument values in declaration order
     */
    public static void assertValidParameters(@Nullable Object target, Executable executable, Object[] arguments) {
        currentValidator().assertValidParameters(target, executable, arguments);
    }

    /**
     * Asserts that an executable return value satisfies constraints declared on the method or constructor return value.
     *
     * @param target      the target object for method invocation (ignored for constructors and static methods)
     * @param executable  the executable that produced the value
     * @param returnValue returned value
     */
    public static void assertValidReturnValue(
            @Nullable Object target, Executable executable, @Nullable Object returnValue) {
        currentValidator().assertValidReturnValue(target, executable, returnValue);
    }

    /**
     * Returns the validator configured on the current {@link Fluxzero} instance, falling back to the SDK default when no
     * configured validator can be found.
     */
    private static Validator currentValidator() {
        return Fluxzero.getOptionally()
                .map(Fluxzero::configuration)
                .map(configuration -> Optional.ofNullable(configuration.validator()).orElse(defaultValidator))
                .orElse(defaultValidator);
    }

    private static Class<?>[] getValidationGroups(Object object, Class<?>[] customGroups) {
        if (customGroups.length > 0 || object == null) {
            return customGroups;
        }
        Class<?>[] result = validationGroups.get(object.getClass());
        return result.length == 0 ? result : result.clone();
    }

    /*
        Check command / query authorization
     */

    private static final BiFunction<Package, Module, RequiredRole[]> packageRequiredRolesCache = memoize(
            (target, module) -> getPackageAndParentPackages(target, module).stream()
                    .map(p -> getPackageAnnotations(p, false))
                    .map(ValidationUtils::getRequiredRoles)
                    .filter(Objects::nonNull).findFirst().orElse(null));

    private static final Function<Class<?>, RequiredRole[]> requiredRolesCache = memoize(
            payloadClass -> Optional.ofNullable(getRequiredRoles(getTypeAnnotations(payloadClass)))
                    .orElseGet(() -> packageRequiredRolesCache.apply(payloadClass.getPackage(), payloadClass.getModule())));

    private static final Function<Executable, Boolean> declaresAuthorizationCache = memoize(method -> {
        RequiredRole[] roles = getRequiredRoles(Arrays.asList(method.getAnnotations()));
        return roles != null && !containsNoUserRequired(roles);
    });

    private static final BiFunction<Class<?>, Executable, RequiredRole[]> requiredRolesForMethodCache = memoize(
            (target, executable) -> Optional.ofNullable(getRequiredRoles(Arrays.asList(executable.getAnnotations())))
                    .or(() -> Optional.ofNullable(getRequiredRoles(getTypeAnnotations(target))))
                    .orElseGet(() -> packageRequiredRolesCache.apply(target.getPackage(), target.getModule())));

    /**
     * Verifies whether the given user is authorized to issue the given payload, based on roles declared via annotations
     * on the payload's class or package.
     * <p>
     * Returns {@code true} if the user is authorized.
     * <p>
     * If the user is not authorized, either {@code false} is returned or an exception is thrown. Which happens depends
     * on the detected annotation. SDK-generated rejection messages omit user identifiers and handler names.
     *
     * @param payloadType the class of the payload
     * @param user        the authenticated user (may be null)
     * @return {@code true} if authorized, {@code false} if authorization should fail quietly
     * @throws UnauthenticatedException if authentication is required but the user is {@code null}
     * @throws UnauthorizedException    if the user lacks required roles
     */
    public static boolean assertAuthorized(Class<?> payloadType, @Nullable User user) throws UnauthenticatedException, UnauthorizedException {
        return assertAuthorized(payloadType.getSimpleName(), user, requiredRolesCache.apply(payloadType));
    }

    /**
     * Returns whether issuing the supplied payload type requires authorization for the current user.
     *
     * <p>The result is based on the payload's authorization annotations. It is {@code false} when the payload is
     * explicitly available without a user and {@code true} when issuing it requires roles or other user-based access
     * checks.</p>
     *
     * @param payloadType the payload type to inspect
     * @return {@code true} if dispatch must perform a user authorization check
     */
    public static boolean requiresAuthorization(Class<?> payloadType) {
        RequiredRole[] requiredRoles = requiredRolesCache.apply(payloadType);
        return requiredRoles != null && !containsNoUserRequired(requiredRoles);
    }

    /**
     * Returns whether authorization for a payload can reject a request without throwing an exception.
     * Such requests must be filtered during handler selection rather than treated as successful invocations.
     *
     * @param payloadType the payload type to inspect
     * @return whether the effective policy can silently reject a user
     */
    public static boolean canIgnoreSilently(Class<?> payloadType) {
        return canIgnoreSilently(requiredRolesCache.apply(payloadType));
    }

    /** Whether a refusal of this handler method can silently skip the invocation. */
    public static boolean canIgnoreSilently(Class<?> target, Executable method) {
        return canIgnoreSilently(requiredRolesForMethodCache.apply(target, method));
    }

    private static boolean canIgnoreSilently(RequiredRole[] roles) {
        if (roles == null || containsNoUserRequired(roles)) {
            return false;
        }
        for (RequiredRole role : roles) {
            if (!role.throwIfUnauthorized()) {
                return true;
            }
        }
        return roles.length == 0;
    }

    /**
     * Returns whether the effective method, class or package policy depends on the current user.
     * User-dependent handler eligibility must be evaluated for each request, not cached by payload type.
     *
     * @param target the handler type
     * @param method the handler method
     * @return whether selecting the handler requires a user authorization check
     */
    public static boolean requiresAuthorization(Class<?> target, Executable method) {
        RequiredRole[] roles = requiredRolesForMethodCache.apply(target, method);
        return roles != null && !containsNoUserRequired(roles);
    }

    /**
     * Determines whether a particular operation on a payload type should be ignored without raising an exception.
     * <p>
     * <strong>Note: </strong>If the user is not authorized and an error occurs during the authorization check,
     * the error is caught silently, and the method invocation is allowed to proceed.
     *
     * @param payloadType the class of the payload to be evaluated
     * @param user        the user whose authorization is being evaluated; may be null for unauthenticated access
     * @return {@code true} if the operation should be ignored silently, {@code false} otherwise
     */
    public static boolean ignoreSilently(Class<?> payloadType, @Nullable User user) {
        try {
            if (!assertAuthorized(payloadType, user)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Checks if the given user is authorized to invoke the given method on the given target.
     * <p>
     * Returns {@code true} if the user is authorized.
     * <p>
     * If the user is not authorized, either {@code false} is returned or an exception is thrown. Which happens depends
     * on the detected annotation. SDK-generated rejection messages omit user identifiers and handler names.
     * <p>
     * Role requirements may be defined via annotations on the method, class, or package.
     *
     * @param target the class declaring the method
     * @param method the method to check
     * @param user   the user to check
     * @return {@code true} if authorized, {@code false} if authorization should fail quietly
     * @throws UnauthenticatedException if authentication is required but the user is {@code null}
     * @throws UnauthorizedException    if the user lacks required roles
     */
    public static boolean assertAuthorized(Class<?> target, Executable method, @Nullable User user) {
        RequiredRole[] requiredRoles = requiredRolesForMethodCache.apply(target, method);
        if (requiredRoles == null || containsNoUserRequired(requiredRoles)) {
            return true;
        }
        return assertAuthorized(
                target.getSimpleName() + "#" + method.getName(),
                user, requiredRoles);
    }

    /**
     * Determines whether a specific method invocation on a target class by a given user should be ignored without
     * raising an exception, based on the user's authorization.
     * <p>
     * <strong>Note: </strong>If the user is not authorized and an error occurs during the authorization check,
     * the error is caught silently, and the method invocation is allowed to proceed.
     *
     * @param target the class declaring the method to be checked
     * @param method the executable method to be checked
     * @param user   the user whose authorization is being evaluated
     * @return {@code true} if the method invocation should be ignored without raising an exception, {@code false}
     * otherwise
     */
    public static boolean ignoreSilently(Class<?> target, Executable method, @Nullable User user) {
        try {
            if (!assertAuthorized(target, method, user)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Returns whether the method itself declares who may invoke it, as opposed to inheriting that from its class or
     * package. A method that declares {@link NoUserRequired} does not count.
     *
     * @param method the handler method
     * @return whether an authorization annotation on the method restricts its callers
     */
    public static boolean declaresAuthorization(Executable method) {
        return declaresAuthorizationCache.apply(method);
    }

    protected static boolean assertAuthorized(String action, @Nullable User user, RequiredRole[] requiredRoles) {
        return authorize(user, requiredRoles).enforce();
    }

    /**
     * Evaluates the effective method policy once. Ordinary refusals can be compared without throwing.
     * Exceptions from the user or role provider propagate to the caller.
     * @hidden
     */
    public static Authorization authorization(Class<?> target, Executable method, @Nullable User user) {
        return authorize(user, requiredRolesForMethodCache.apply(target, method));
    }

    /**
     * Binds the effective role requirements once while checking the supplied user on every invocation.
     * @hidden
     */
    public static Function<User, Authorization> prepareAuthorization(Class<?> target, Executable method) {
        var roles = requiredRolesForMethodCache.apply(target, method);
        return user -> authorize(user, roles);
    }

    private static Authorization authorize(@Nullable User user, RequiredRole[] requiredRoles) {
        if (requiredRoles == null || containsNoUserRequired(requiredRoles)) {
            return Authorization.ALLOWED;
        }
        for (RequiredRole role : requiredRoles) {
            if (role.forbidsUser()) {
                if (user != null && role.throwIfUnauthorized()) {
                    return Authorization.FORBIDDEN_FOR_USERS;
                }
                return user == null ? Authorization.ALLOWED : Authorization.SKIPPED;
            }
        }
        if (user == null) {
            for (RequiredRole role : requiredRoles) {
                if (role.throwIfUnauthorized()) {
                    return Authorization.UNAUTHENTICATED;
                }
            }
            return Authorization.SKIPPED;
        }
        // Forbidden roles always take precedence, irrespective of annotation order.
        for (RequiredRole role : requiredRoles) {
            String value = role.value();
            if (value != null && value.startsWith("!") && user.hasRole(value.substring(1))) {
                return role.throwIfUnauthorized() ? Authorization.UNAUTHORIZED : Authorization.SKIPPED;
            }
        }
        boolean requiresRole = false;
        boolean throwIfUnauthorized = false;
        for (RequiredRole role : requiredRoles) {
            String value = role.value();
            if (value != null && !value.startsWith("!")) {
                requiresRole = true;
                if (user.hasRole(value)) {
                    return Authorization.ALLOWED;
                }
                throwIfUnauthorized |= role.throwIfUnauthorized();
            }
        }
        if (requiresRole && throwIfUnauthorized) {
            return Authorization.UNAUTHORIZED;
        }
        return requiresRole ? Authorization.SKIPPED : Authorization.ALLOWED;
    }

    /**
     * Outcome of a policy check, including how the handler reports a refusal.
     * @hidden
     */
    public enum Authorization {
        ALLOWED, SKIPPED, FORBIDDEN_FOR_USERS, UNAUTHENTICATED, UNAUTHORIZED;

        /** Returns true for admission, false for a silent skip, or throws the original refusal. */
        public boolean enforce() {
            return switch (this) {
                case ALLOWED -> true;
                case SKIPPED -> false;
                case FORBIDDEN_FOR_USERS -> throw new UnauthorizedException("Not allowed for authenticated users");
                case UNAUTHENTICATED -> throw new UnauthenticatedException("Authentication required.");
                case UNAUTHORIZED -> throw new UnauthorizedException("You are not allowed to perform this action.");
            };
        }
    }

    private static boolean containsNoUserRequired(RequiredRole[] roles) {
        for (RequiredRole role : roles) {
            if (noUserRequired.equals(role)) {
                return true;
            }
        }
        return false;
    }

    protected static RequiredRole[] getRequiredRoles(Collection<? extends Annotation> annotations) {
        RequiredRole[] roles = annotations.stream().map(ValidationUtils::getRequiredRoles).filter(Objects::nonNull)
                .reduce((a, b) -> concat(Arrays.stream(a), Arrays.stream(b))
                        .toArray(RequiredRole[]::new)).orElse(null);
        // Empty role lists only count when no annotation at this level names roles or sets a user requirement.
        return roles == null || roles.length > 0 ? roles
                : annotations.stream().flatMap(a -> userRequirement(a).stream()).toArray(RequiredRole[]::new);
    }

    /**
     * Returns what {@link RequiresAnyRole}, or an annotation that carries it, demands without naming a role: any
     * user, as with {@link RequiresUser}.
     */
    private static Optional<RequiredRole> userRequirement(Annotation annotation) {
        RequiresAnyRole requirement = annotation instanceof RequiresAnyRole a ? a
                : annotation.annotationType().getAnnotation(RequiresAnyRole.class);
        return Optional.ofNullable(requirement).map(r -> new RequiredRole(
                null, throwIfUnauthorized(annotation).orElseGet(r::throwIfUnauthorized), true, false));
    }

    static RequiredRole[] getRequiredRoles(Annotation annotation) {
        if (annotation instanceof RequiresAnyRole a) {
            return Arrays.stream(a.value()).map(r -> new RequiredRole(r, a.throwIfUnauthorized(), true, false))
                    .toArray(RequiredRole[]::new);
        }
        if (annotation instanceof NoUserRequired) {
            return new RequiredRole[]{noUserRequired};
        }
        if (annotation instanceof ForbidsUser a) {
            return new RequiredRole[]{new RequiredRole(null, a.throwIfUnauthorized(), false, true)};
        }
        if (annotation instanceof RequiresUser a) {
            return new RequiredRole[]{new RequiredRole(null, a.throwIfUnauthorized(), true, false)};
        }
        if (annotation.annotationType().isAnnotationPresent(RequiresAnyRole.class)) {
            RequiresAnyRole a = annotation.annotationType().getAnnotation(RequiresAnyRole.class);
            var metaRoles = getRequiredRoles(a);
            if (metaRoles != null && metaRoles.length > 0) {
                return metaRoles;
            }
            boolean throwIfUnauthorized
                    = throwIfUnauthorized(annotation).orElseGet(a::throwIfUnauthorized);

            for (Method method : ReflectionUtils.getAllMethods(annotation.annotationType())) {
                if (method.getName().equalsIgnoreCase("value")) {
                    Object[] result = (Object[]) DefaultMemberInvoker.asInvoker(method).invoke(annotation);
                    return Arrays.stream(result).map(Object::toString)
                            .map(r -> new RequiredRole(r, throwIfUnauthorized, true, false))
                            .toArray(RequiredRole[]::new);
                }
            }
            return new RequiredRole[0];
        }
        if (annotation instanceof ForbidsAnyRole a) {
            return Arrays.stream(a.value()).map(s -> "!" + s)
                    .map(s -> new RequiredRole(s, a.throwIfUnauthorized(), true, false))
                    .toArray(RequiredRole[]::new);
        }
        if (annotation.annotationType().isAnnotationPresent(ForbidsAnyRole.class)) {
            ForbidsAnyRole a = annotation.annotationType().getAnnotation(ForbidsAnyRole.class);
            var metaRoles = getRequiredRoles(a);
            if (metaRoles != null && metaRoles.length > 0) {
                return metaRoles;
            }
            boolean throwIfUnauthorized
                    = throwIfUnauthorized(annotation).orElseGet(a::throwIfUnauthorized);

            for (Method method : ReflectionUtils.getAllMethods(annotation.annotationType())) {
                if (method.getName().equalsIgnoreCase("value")) {
                    Object[] result = (Object[]) DefaultMemberInvoker.asInvoker(method).invoke(annotation);
                    return Arrays.stream(result).map(Object::toString).map(s -> "!" + s)
                            .map(r -> new RequiredRole(r, throwIfUnauthorized, true, false))
                            .toArray(RequiredRole[]::new);
                }
            }
            return new RequiredRole[0];
        }
        // Roles that the annotation also names were handled above; they already require a user.
        RequiresUser userRequirement = annotation.annotationType().getAnnotation(RequiresUser.class);
        if (userRequirement != null) {
            return new RequiredRole[]{new RequiredRole(
                    null, throwIfUnauthorized(annotation).orElseGet(userRequirement::throwIfUnauthorized), true, false)};
        }
        ForbidsUser userRestriction = annotation.annotationType().getAnnotation(ForbidsUser.class);
        if (userRestriction != null) {
            return new RequiredRole[]{new RequiredRole(
                    null, throwIfUnauthorized(annotation).orElseGet(userRestriction::throwIfUnauthorized), false, true)};
        }
        // Checked last, so that an annotation never opens what another rule on that same annotation restricts.
        return annotation.annotationType().isAnnotationPresent(NoUserRequired.class)
                ? new RequiredRole[]{noUserRequired} : null;
    }

    static Optional<Boolean> throwIfUnauthorized(Annotation holder) {
        return ReflectionUtils.getMethod(holder.annotationType(), "throwIfUnauthorized")
                .map(DefaultMemberInvoker::asInvoker)
                .map(m -> (boolean) m.invoke(holder));
    }

    protected record RequiredRole(@Nullable String value, boolean throwIfUnauthorized, boolean requiresUser,
                                  boolean forbidsUser) {
    }


}
