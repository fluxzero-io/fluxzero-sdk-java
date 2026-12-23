/*
 * Copyright (c) Fluxzero IP or its affiliates. All Rights Reserved.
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

package io.fluxzero.sdk.tracking.handling;

import io.fluxzero.common.handling.HandlerConfiguration;
import io.fluxzero.common.handling.HandlerInspector;
import io.fluxzero.common.handling.HandlerMatcher;
import io.fluxzero.common.handling.ParameterResolver;
import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.serialization.ChunkedDeserializingMessage;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;
import io.fluxzero.sdk.modeling.EntityParameterResolver;
import io.fluxzero.sdk.modeling.Member;
import io.fluxzero.sdk.tracking.handling.authentication.SenderIdParameterResolver;
import io.fluxzero.sdk.tracking.handling.authentication.SenderId;
import io.fluxzero.sdk.tracking.handling.authentication.UserParameterResolver;

import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import java.util.stream.Stream;

/** Registration-local command declarations. No invocation bindings or repositories are retained. */
final class CommandOwnership {
    private enum Role { PAYLOAD, CONTEXT, UNKNOWN, UNRESOLVED }

    private CommandOwnership() {
    }

    static Predicate<DeserializingMessage> prepare(
            Object target, HandlerConfiguration<DeserializingMessage> config,
            List<ParameterResolver<? super DeserializingMessage>> resolvers) {
        Class<?> type = ReflectionUtils.asClass(target);
        boolean classTarget = target instanceof Class<?>;
        boolean stateful = classTarget && ReflectionUtils.getTypeAnnotation(type, Stateful.class) != null;
        List<Predicate<DeserializingMessage>> declarations = new ArrayList<>();
        if (!collect(type, type, config, resolvers, stateful, classTarget, List.of(), new HashSet<>(), declarations)) {
            return null;
        }
        if (declarations.size() == 1) {
            return declarations.getFirst();
        }
        @SuppressWarnings("unchecked")
        Predicate<DeserializingMessage>[] prepared = declarations.toArray(Predicate[]::new);
        return message -> {
            for (var declaration : prepared) {
                if (declaration.test(message)) {
                    return true;
                }
            }
            return false;
        };
    }

    private static boolean collect(
            Class<?> root, Class<?> type, HandlerConfiguration<DeserializingMessage> config,
            List<ParameterResolver<? super DeserializingMessage>> resolvers, boolean stateful, boolean classTarget,
            List<Class<?>> memberContext, Set<Class<?>> visited, List<Predicate<DeserializingMessage>> declarations) {
        if (type == null || type == Object.class || !visited.add(type)) {
            return true;
        }
        List<ParameterResolver<? super DeserializingMessage>> effectiveResolvers = resolvers;
        if (!memberContext.isEmpty()) {
            effectiveResolvers = new ArrayList<>(resolvers);
            effectiveResolvers.add(new StatefulHandler.StatefulMemberParameterResolver(memberContext));
        }
        Map<Parameter, Role> roles = new HashMap<>();
        var executables = Stream.concat(ReflectionUtils.getAllMethods(type).stream(),
                                        Stream.of(type.getDeclaredConstructors()))
                .filter(method -> config.methodMatches(type, method)).toList();
        for (var method : executables) {
            Annotation annotation = config.getAnnotation(method).orElse(null);
            boolean unknown = false;
            boolean bounded = ReflectionUtils.getAnnotationAs(method, config.methodAnnotation(),
                                                               PayloadFilter.HandleAnnotation.class)
                    .map(a -> !a.getAllowedClasses().isEmpty()).orElse(false);
            for (var parameter : method.getParameters()) {
                Role role = role(parameter, annotation, type, effectiveResolvers);
                roles.put(parameter, role);
                unknown |= role == Role.UNKNOWN;
                bounded |= role == Role.PAYLOAD && parameter.getType() != Object.class;
            }
            // Guessing that an injected argument is a payload would silently change custom dispatch.
            if (unknown && !bounded) {
                return false;
            }
        }
        List<ParameterResolver<? super DeserializingMessage>> shapes = new ArrayList<>();
        Set<Parameter> alternativeBindings = new HashSet<>();
        for (var resolver : effectiveResolvers) {
            Map<Executable, Set<Parameter>> applicable = new HashMap<>();
            Set<Parameter> contexts = new HashSet<>();
            Set<Parameter> always = new HashSet<>();
            for (var method : executables) {
                var annotation = config.getAnnotation(method).orElse(null);
                if (resolver.mayApply(method, type)) {
                    var parameters = applicable.computeIfAbsent(method, ignored -> new HashSet<>());
                    for (var parameter : method.getParameters()) {
                        if (resolver.mayApply(parameter, annotation, type)) {
                            parameters.add(parameter);
                            if (resolver.getClass() != PayloadParameterResolver.class) alternativeBindings.add(parameter);
                        }
                        if (resolver.isContextParameter(parameter)) contexts.add(parameter);
                        if (resolver.alwaysMatches(parameter, annotation)) always.add(parameter);
                    }
                }
            }
            boolean payload = resolver.getClass() == PayloadParameterResolver.class;
            boolean entity = resolver.getClass() == EntityParameterResolver.class;
            boolean ranking = resolver.determinesSpecificity();
            if (ranking && !payload && !entity && applicable.values().stream().anyMatch(p -> !p.isEmpty())) {
                return false;
            }
            Class<?> resolverType = resolver.getClass();
            boolean prepared = resolverType == MessageParameterResolver.class
                               || resolverType == MetadataParameterResolver.class
                               || resolverType == TimestampParameterResolver.class
                               || resolverType == UserParameterResolver.class;
            // SenderId.matches only inspects parameter annotations and the payload class. It never consults
            // the UserProvider, and retains the distinction between first payload IDs and injected sender IDs.
            boolean sender = resolverType == SenderIdParameterResolver.class;
            shapes.add(new StructuralResolver(applicable, payload, entity, prepared, ranking,
                                               resolver.specificityPriority(), contexts, always, sender
                    ? (parameter, message) -> resolver.matches(parameter, null, message) : null));
        }
        // Reuse both the inspector's static ordering and its message-dependent ranking. In particular,
        // prepared context parameters and allowedClasses must not replace the ordinary payload priority.
        var matcher = HandlerInspector.inspect(type, shapes, config);
        var admission = payloadAdmission(executables, roles, alternativeBindings);
        Object instance = new Object(); // Selection never invokes or casts this placeholder.
        boolean defaultInstance = classTarget && ReflectionUtils.getDefaultConstructor(type).isPresent();
        declarations.add(message -> {
            if (!admission.test(message)) {
                return false;
            }
            if (stateful) {
                return owns(matcher, instance, message) || owns(matcher, null, message);
            }
            return owns(matcher, !classTarget || defaultInstance || type.isAssignableFrom(message.getPayloadClass())
                                ? instance : null, message);
        });
        if (stateful) {
            for (var location : ReflectionUtils.getAnnotatedProperties(type, Member.class)) {
                Class<?> memberType = ReflectionUtils.getCollectionElementType(location)
                        .orElse(ReflectionUtils.getPropertyType(location));
                if (!collect(root, memberType, config, resolvers, true, true, List.of(root, type, memberType),
                             new HashSet<>(visited), declarations)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Rejects only impossible payload shapes; every possible winner still uses central method selection. */
    private static Predicate<DeserializingMessage> payloadAdmission(
            List<? extends Executable> executables, Map<Parameter, Role> roles, Set<Parameter> alternativeBindings) {
        List<Class<?>[]> requirements = new ArrayList<>();
        for (var executable : executables) {
            Class<?>[] required = Stream.of(executable.getParameters())
                    .filter(parameter -> roles.get(parameter) == Role.PAYLOAD
                                         && !alternativeBindings.contains(parameter))
                    .map(Parameter::getType).toArray(Class<?>[]::new);
            if (required.length == 0) {
                // Context, opaque bindings and no-argument methods may admit any payload.
                return ignored -> true;
            }
            requirements.add(required);
        }
        Class<?>[][] methods = requirements.toArray(Class<?>[][]::new);
        return message -> {
            Class<?> payload = message.getPayloadClass();
            boolean chunked = message instanceof ChunkedDeserializingMessage;
            for (Class<?>[] required : methods) {
                boolean matches = true;
                for (Class<?> parameter : required) {
                    if (!parameter.isAssignableFrom(payload)
                        && !(chunked && InputStream.class.isAssignableFrom(parameter))) {
                        matches = false;
                        break;
                    }
                }
                if (matches) {
                    return true;
                }
            }
            return false;
        };
    }

    private static Role role(Parameter parameter, Annotation annotation, Class<?> type,
                             List<ParameterResolver<? super DeserializingMessage>> resolvers) {
        Role result = Role.UNRESOLVED;
        for (var resolver : resolvers) {
            if (!resolver.mayApply(parameter.getDeclaringExecutable(), type)
                || !resolver.mayApply(parameter, annotation, type)) {
                continue;
            }
            Class<?> resolverType = resolver.getClass();
            if (resolverType == PayloadParameterResolver.class) {
                if (result == Role.UNRESOLVED) {
                    result = Role.PAYLOAD;
                }
            } else if (resolverType == MessageParameterResolver.class
                       || resolverType == MetadataParameterResolver.class
                       || resolverType == TimestampParameterResolver.class
                       || resolverType == UserParameterResolver.class
                       || resolverType == TriggerParameterResolver.class
                       || resolverType == EntityParameterResolver.class
                       || resolverType == JsonPayloadParameterResolver.class
                       || resolverType == StatefulHandler.StatefulMemberParameterResolver.class
                       || resolverType == SenderIdParameterResolver.class && resolver.isContextParameter(parameter)) {
                // These bindings supply context even when a payload resolver earlier in the chain can also match.
                return result == Role.UNKNOWN ? Role.UNKNOWN : Role.CONTEXT;
            } else if (resolverType != SenderIdParameterResolver.class) {
                result = Role.UNKNOWN;
            }
        }
        return result;
    }

    private static boolean owns(HandlerMatcher<Object, DeserializingMessage> matcher, Object target,
                                DeserializingMessage message) {
        var invoker = matcher.getInvokerOrNull(target, message);
        return invoker != null && !invoker.isPassive();
    }

    /** Preserves resolver ordering and priorities while replacing invocation bindings with inert functions. */
    private record StructuralResolver(Map<Executable, Set<Parameter>> applicable, boolean payload, boolean entity,
                                      boolean prepared, boolean ranking, int priority, Set<Parameter> contexts, Set<Parameter> always,
                                      BiPredicate<Parameter, DeserializingMessage> senderMatch)
            implements ParameterResolver<DeserializingMessage> {
        private static final Function<DeserializingMessage, Object> UNUSED = ignored -> null;

        @Override
        public boolean mayApply(Executable method, Class<?> targetClass) {
            return applicable.containsKey(method);
        }

        private boolean applies(Parameter parameter) {
            return applicable.getOrDefault(parameter.getDeclaringExecutable(), Set.of()).contains(parameter);
        }

        @Override
        public Function<DeserializingMessage, Object> resolve(Parameter parameter, Annotation annotation) {
            // Payload and Entity resolvers return a function for every parameter during static specificity
            // inspection. Their dynamic matches, rather than resolve(), restrict the actual binding.
            return payload || entity || applies(parameter) ? UNUSED : null;
        }

        @Override
        public Function<DeserializingMessage, Object> prepare(Parameter parameter, Annotation annotation) {
            return (prepared || senderMatch != null && ReflectionUtils.has(SenderId.class, parameter))
                   && applies(parameter) ? UNUSED : null;
        }

        @Override
        public boolean matches(Parameter parameter, Annotation annotation, DeserializingMessage message) {
            if (senderMatch != null) {
                return senderMatch.test(parameter, message);
            }
            return payload ? parameter.getType().isAssignableFrom(message.getPayloadClass())
                             || message instanceof ChunkedDeserializingMessage
                                && InputStream.class.isAssignableFrom(parameter.getType()) : applies(parameter);
        }

        @Override
        public boolean isContextParameter(Parameter parameter) { return contexts.contains(parameter); }

        @Override
        public boolean alwaysMatches(Parameter parameter, Annotation annotation) { return always.contains(parameter); }

        @Override
        public boolean determinesSpecificity() { return ranking; }

        @Override
        public int specificityPriority() { return priority; }
    }
}
