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
import java.util.Set;
import java.util.function.Supplier;

import static io.fluxzero.sdk.tracking.handling.validation.ValidationUtils.requiresAuthorization;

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
 * method of the same class. All other methods keep an always-true filter and are selected as before.
 */
public final class AuthorizedMethodFilter implements MessageFilter<Object> {

    private static final AuthorizedMethodFilter byPayload = new AuthorizedMethodFilter(true),
            byRoute = new AuthorizedMethodFilter(false);
    private static final ThreadLocal<Set<Executable>> refusedMethods = new ThreadLocal<>();

    private final MessageFilter<Object> withoutRefusedMethods = (message, executable, annotation, targetClass) -> {
        Set<Executable> refused = refusedMethods.get();
        return refused == null || !refused.contains(executable);
    };

    private final boolean selectedByPayload;

    private AuthorizedMethodFilter(boolean selectedByPayload) {
        this.selectedByPayload = selectedByPayload;
    }

    /**
     * Returns the filter to include in the message filter of a handler configuration.
     *
     * @param selectedByPayload whether the payload type selects the handler method, as for commands and queries, or
     *                          something else does, as the route of a web request
     */
    @SuppressWarnings("unchecked")
    public static <M> MessageFilter<M> getInstance(boolean selectedByPayload) {
        return (MessageFilter<M>) (MessageFilter<?>) (selectedByPayload ? byPayload : byRoute);
    }

    /**
     * Returns whether a user who may not call the given handler method may be able to call another handler method of
     * the class for the same message.
     * <p>
     * That is the case when the method requires authorization and the class has another method with the same handler
     * annotation that may handle the same message. When the payload type selects the method, methods are compared by
     * their first parameter, the usual place of the payload: two methods may share a message when one of these types
     * is assignable to the other, or when a class could extend or implement both. A method without parameters may
     * share its message with any other method. Methods for web requests share a message when they declare the same
     * route.
     */
    static boolean hasAlternative(Class<?> targetClass, Executable method,
                                  Class<? extends Annotation> handlerAnnotation, boolean selectedByPayload) {
        if (handlerAnnotation == null || !requiresAuthorization(targetClass, method)) {
            return false;
        }
        for (Method other : selectedByPayload ? ReflectionUtils.getAnnotatedMethods(targetClass, handlerAnnotation)
                : ReflectionUtils.getAllMethods(targetClass)) {
            if (!other.equals(method) && mayShareMessage(targetClass, method, other, selectedByPayload)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether the two handler methods of the class may handle the same message: by their first parameter
     * when the payload type selects the method, and otherwise by the web route they declare.
     */
    static boolean mayShareMessage(Class<?> targetClass, Executable first, Executable second,
                                   boolean selectedByPayload) {
        return selectedByPayload ? mayShareMessage(first, second) : WebUtils.shareRoute(targetClass, first, second);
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
    static <T> T selectWithout(Set<Executable> refused, Supplier<T> selection) {
        Set<Executable> previous = refusedMethods.get();
        refusedMethods.set(refused);
        try {
            return selection.get();
        } finally {
            if (previous == null) {
                refusedMethods.remove();
            } else {
                refusedMethods.set(previous);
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
        return hasAlternative(targetClass, executable, handlerAnnotation, selectedByPayload)
                ? withoutRefusedMethods : MessageFilter.allowAll();
    }
}
