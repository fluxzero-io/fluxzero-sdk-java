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

package io.fluxzero.sdk.modeling;

import io.fluxzero.common.reflection.ReflectionUtils;
import io.fluxzero.sdk.common.HasMessage;
import io.fluxzero.sdk.publishing.routing.RoutingKey;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Finds the member that an update is meant for. What applies to all members of a kind is only determined once. */
final class MemberTargets {
    private final Object payload;
    private final Object routingKey;

    private MemberTargets(Object payload) {
        this.payload = payload;
        routingKey = ReflectionUtils.getAnnotatedPropertyValue(payload, RoutingKey.class).orElse(null);
    }

    static Iterable<Entity<?>> of(Entity<?> owner, Object update) {
        MemberTargets targets = new MemberTargets(update instanceof HasMessage message ? message.getPayload() : update);
        List<Kind> kinds = new ArrayList<>();
        for (boolean includeEmpty : new boolean[]{false, true}) {
            for (Entity<?> member : owner.entities()) {
                if (targets.matches(member, kinds, includeEmpty)) { return List.of(member); }
            }
        }
        return List.of();
    }

    /** Whether the update names this entity or a member of it, or can create an empty one. */
    private boolean matches(Entity<?> entity, List<Kind> kinds, boolean includeEmpty) {
        if (entity.idProperty() == null) { return includeEmpty; }
        Kind kind = kind(entity, kinds);
        if (entity.id() == null) { return includeEmpty && entity.isEmpty() && kind.named && creates(entity); }
        if (entity.id().equals(kind.id == null ? routingKey : kind.id)) { return true; }
        // An update that names another entity of this type is only meant for a member if that can have the same type.
        if (!kind.hasMembers || entity.isEmpty()
            || kind.named && (!kind.recursive || kind.id == null || matchesRoute(entity, kind.id))) { return false; }
        for (Entity<?> member : entity.entities()) {
            if (member.isPresent() && matches(member, kind.members, includeEmpty)) { return true; }
        }
        return false;
    }

    private boolean creates(Entity<?> member) {
        Entity<?> parent = member.parent();
        Object parentId = parent == null || parent.idProperty() == null ? null
                : ReflectionUtils.readProperty(parent.idProperty(), payload).orElse(null);
        if (parentId == null) { parentId = routingKey; }
        return parentId == null || parent == null || !isRecursive(parent.type())
               || !Objects.equals(member.type(), parent.type()) && matchesRoute(parent, parentId);
    }

    private static boolean isRecursive(Class<?> type) {
        return type != null && EntityMetadata.of(type).hasSelfReferentialMember();
    }

    private static boolean matchesRoute(Entity<?> entity, Object routeValue) {
        String route = routeValue.toString();
        return entity.id() != null && route.equals(entity.id().toString())
               || entity.aliases().stream().anyMatch(alias -> alias != null && route.equals(alias.toString()));
    }

    private Kind kind(Entity<?> entity, List<Kind> kinds) {
        Class<?> type = entity.type();
        String idProperty = entity.idProperty();
        for (Kind kind : kinds) {
            if (kind.type == type && kind.idProperty.equals(idProperty)) { return kind; }
        }
        Kind result = new Kind(type, idProperty);
        kinds.add(result);
        return result;
    }

    /** Members with the same type and ID property. */
    private final class Kind {
        private final Class<?> type;
        private final String idProperty;
        /** Whether the update has this ID property, and its value. */
        private final boolean named;
        private final Object id;
        private final boolean hasMembers;
        private final boolean recursive;
        private final List<Kind> members = new ArrayList<>(2);

        private Kind(Class<?> type, String idProperty) {
            this.type = type;
            this.idProperty = idProperty;
            named = ReflectionUtils.hasProperty(idProperty, payload);
            id = named ? ReflectionUtils.readProperty(idProperty, payload).orElse(null) : null;
            hasMembers = type != null && !ReflectionUtils.getAnnotatedProperties(type, Member.class).isEmpty();
            recursive = isRecursive(type);
        }
    }
}
