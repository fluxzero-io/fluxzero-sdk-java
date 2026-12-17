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

package io.fluxzero.sdk.configuration.spring;

import io.fluxzero.common.application.PropertySource;
import io.fluxzero.sdk.common.ClientUtils;
import io.fluxzero.sdk.scheduling.Periodic;
import io.fluxzero.sdk.scheduling.SchedulingInterceptor;
import io.fluxzero.sdk.tracking.handling.HandleSchedule;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.core.io.ResourceLoader;
import org.springframework.util.ClassUtils;

import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.fluxzero.common.reflection.ReflectionUtils.asClass;
import static io.fluxzero.common.reflection.ReflectionUtils.getAnnotatedMethods;
import static io.fluxzero.common.reflection.ReflectionUtils.getTypeAnnotation;

/**
 * Discovers {@link Periodic} payload classes in the application's {@link ComponentScan} scope that handle their own
 * schedules, so that Fluxzero registers them as handlers and starts their schedules.
 * <p>
 * A payload class qualifies when it has a {@link HandleSchedule} method without a parameter or with a parameter of
 * its own type, and is not marked with {@link io.fluxzero.sdk.tracking.TrackSelf} (those are registered by
 * {@link TrackSelfPostProcessor}). Classes that are Spring beans already stay registered as beans.
 * <p>
 * Discovered classes are registered unless
 * {@link SchedulingInterceptor#AUTO_START_SELF_HANDLING_PROPERTY} is {@code false} for the application.
 */
public class PeriodicPostProcessor extends ComponentScanPrototypePostProcessor {

    /**
     * Placeholder bean for a discovered payload class.
     *
     * @param type the discovered payload class
     */
    record SelfHandlingPeriodicType(Class<?> type) {
    }

    /**
     * Adds the discovered payload classes to the given handlers when the application enables them, skipping classes
     * that are already registered.
     */
    static List<Object> withSelfHandlingPeriodicTypes(List<Object> handlers, Collection<Object> springBeans,
                                                      PropertySource propertySource) {
        List<Class<?>> discovered = springBeans.stream()
                .filter(SelfHandlingPeriodicType.class::isInstance)
                .<Class<?>>map(bean -> ((SelfHandlingPeriodicType) bean).type()).toList();
        if (discovered.isEmpty() || !SchedulingInterceptor.autoStartsSelfHandlingPayloads(propertySource)) {
            return handlers;
        }
        Set<Class<?>> registered = handlers.stream().map(handler -> ClassUtils.getUserClass(asClass(handler)))
                .collect(Collectors.toSet());
        List<Object> result = new ArrayList<>(handlers);
        discovered.stream().filter(type -> !registered.contains(type)).distinct().forEach(result::add);
        return result;
    }

    @Override
    protected Class<Periodic> getTargetAnnotation() {
        return Periodic.class;
    }

    @Override
    protected String getBeanNameSuffix() {
        return "$$Periodic";
    }

    @Override
    protected Object createPrototype(Class<?> type) {
        return new SelfHandlingPeriodicType(type);
    }

    /**
     * Keeps existing Spring beans of {@link Periodic} classes as they are.
     */
    @Override
    protected boolean isTargetType(Class<?> type) {
        return false;
    }

    @Override
    protected Stream<Class<?>> expandCandidateTypes(List<Class<?>> candidates, List<String> basePackages,
                                                    ComponentScan componentScan, BeanDefinitionRegistry registry,
                                                    ResourceLoader resourceLoader) {
        return candidates.stream().filter(PeriodicPostProcessor::handlesOwnSchedules);
    }

    static boolean handlesOwnSchedules(Class<?> type) {
        if (type.isInterface() || Modifier.isAbstract(type.getModifiers())
            || getTypeAnnotation(type, Periodic.class) == null || ClientUtils.isSelfTracking(type)) {
            return false;
        }
        return getAnnotatedMethods(type, HandleSchedule.class).stream().anyMatch(
                method -> method.getParameterCount() == 0 || method.getParameterTypes()[0].isAssignableFrom(type));
    }
}
