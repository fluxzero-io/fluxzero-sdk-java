/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.tracking.handling.authentication;

import io.fluxzero.common.handling.MessageFilter;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.web.WebUtils;

import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.requiresAuthorization;
import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.sameAuthorization;

/**
 * Lets a handler class with several handler methods for the same message fall back to a method that the user may
 * call.
 * <p>
 * A handler class may declare more than one method for the same message, for example one for administrators and one
 * for everyone else. Fluxzero first selects the best matching method as usual. When the user of the message may not
 * call it, {@link AuthenticatingInterceptor} selects again without that method, until it finds a method the user may
 * call. This filter leaves the refused methods out of that second selection.
 * <p>
 * The filter only applies to a method that requires authorization and that shares its message with another handler
 * method of the same class with other authorization requirements. All other methods keep an always-true filter and
 * are selected as before.
 * <p>
 * This is part of how Fluxzero selects handler methods, not an extension point for applications.
 */
public final class AuthorizedMethodFilter implements MessageFilter<Object> {

    private static final AuthorizedMethodFilter instance = new AuthorizedMethodFilter();
    private static final ThreadLocal<Set<Executable>> leftOutMethods = new ThreadLocal<>();

    private final MessageFilter<Object> withoutLeftOutMethods =
            (message, executable, annotation, targetClass) -> !isLeftOut(executable);

    private AuthorizedMethodFilter() {
    }

    /**
     * Returns the filter to include in the message filter of a handler configuration for messages whose payload
     * selects the handler method, such as commands and queries.
     */
    @SuppressWarnings("unchecked")
    public static <M> MessageFilter<M> getInstance() {
        return (MessageFilter<M>) (MessageFilter<?>) instance;
    }

    /**
     * Returns whether the current selection of a handler method leaves out the given method, because the user was
     * refused it. A component that selects handler methods without a message filter, such as the web router, uses
     * this to select another method.
     */
    public static boolean isLeftOut(Executable method) {
        Set<Executable> leftOut = leftOutMethods.get();
        return leftOut != null && leftOut.contains(method);
    }

    /**
     * Returns the other handler methods of the class that a user who may not call the given method may be able to
     * call for the same message. The result is empty when the method does not require authorization.
     * <p>
     * Another method qualifies when its authorization requirements differ and it may handle the same message. When
     * the payload type selects the method, methods are compared by their first parameter, the usual place of the
     * payload: two methods may share a message when one of these types is assignable to the other, or when a class
     * could extend or implement both. A method without parameters may share its message with any other method.
     * Methods for web requests share a message when they declare the same route.
     */
    static Set<Executable> alternatives(Class<?> targetClass, Executable method,
                                        Class<? extends Annotation> handlerAnnotation, boolean selectedByPayload) {
        if (handlerAnnotation == null || !requiresAuthorization(targetClass, method)) {
            return Set.of();
        }
        Set<Executable> result = new HashSet<>();
        for (Method other : selectedByPayload ? ReflectionUtils.getAnnotatedMethods(targetClass, handlerAnnotation)
                : ReflectionUtils.getAllMethods(targetClass)) {
            if (!other.equals(method) && !sameAuthorization(targetClass, method, other)
                && (selectedByPayload ? mayShareMessage(method, other)
                    : WebUtils.shareRoute(targetClass, method, other))) {
                result.add(other);
            }
        }
        return result.isEmpty() ? Set.of() : result;
    }

    private static boolean mayShareMessage(Executable first, Executable second) {
        if (first.getParameterCount() == 0 || second.getParameterCount() == 0) {
            return true;
        }
        Class<?> a = first.getParameterTypes()[0], b = second.getParameterTypes()[0];
        return a.isAssignableFrom(b) || b.isAssignableFrom(a) || mayHaveCommonSubtype(a, b);
    }

    /* Unrelated types can only hold the same payload if a class can extend or implement both. */
    private static boolean mayHaveCommonSubtype(Class<?> a, Class<?> b) {
        if (a.isInterface() && b.isInterface()) {
            return true;
        }
        Class<?> other = a.isInterface() ? b : b.isInterface() ? a : null;
        return other != null && !other.isPrimitive() && !other.isArray() && !Modifier.isFinal(other.getModifiers());
    }

    /**
     * Returns a comparator for otherwise equal handler methods of the given class that puts a method that requires
     * authorization before a method that does not. A user who may call the restricted method gets that method, and
     * every other user falls back to the unrestricted one.
     */
    public static Comparator<Executable> restrictedFirst(Class<?> targetClass) {
        return (left, right) -> Boolean.compare(requiresAuthorization(targetClass, right),
                                                requiresAuthorization(targetClass, left));
    }

    /**
     * Selects a handler method while leaving out the given methods.
     */
    static <T> T selectWithout(Set<Executable> leftOut, Supplier<T> selection) {
        Set<Executable> previous = leftOutMethods.get();
        leftOutMethods.set(leftOut);
        try {
            return selection.get();
        } finally {
            if (previous == null) {
                leftOutMethods.remove();
            } else {
                leftOutMethods.set(previous);
            }
        }
    }

    /**
     * Applies the filter to a method that has not been prepared: {@link #prepare} decides per handler method whether
     * the filter applies at all.
     */
    @Override
    public boolean test(Object message, Executable executable, Class<? extends Annotation> handlerAnnotation,
                        Class<?> targetClass) {
        return prepare(executable, handlerAnnotation, targetClass)
                .test(message, executable, handlerAnnotation, targetClass);
    }

    @Override
    public MessageFilter<? super Object> prepare(Executable executable,
                                                 Class<? extends Annotation> handlerAnnotation,
                                                 Class<?> targetClass) {
        return alternatives(targetClass, executable, handlerAnnotation, true).isEmpty()
                ? MessageFilter.allowAll() : withoutLeftOutMethods;
    }
}
