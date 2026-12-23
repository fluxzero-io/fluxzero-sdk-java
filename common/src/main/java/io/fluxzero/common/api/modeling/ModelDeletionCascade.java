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

package io.fluxzero.common.api.modeling;

/**
 * Required scope of an explicit independent-model hard deletion.
 */
public enum ModelDeletionCascade {

    /**
     * Select only the requested model.
     */
    NONE,

    /**
     * Select the requested model and every current or parent-deletion-detached descendant.
     * <p>
     * This scope follows every parent relationship, whatever its logical deletion policy: a child whose relationship
     * does not delete it with its parent, and everything below that child, is selected as well. The plan reports
     * selected descendants that still have a parent outside the selection in
     * the {@code externallySharedModelCount} of the {@link ModelDeletionPlan}. To keep such a child, detach it before
     * planning or delete the other models one by one with {@link #NONE}.
     */
    DESCENDANTS
}
