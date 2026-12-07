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

package io.fluxzero.sdk.configuration;

/**
 * Local application shutdown state. Application readiness and transport health are evaluated separately.
 * The default SDK tracks pending work only when a shutdown budget is configured.
 * Without a budget, both counters are zero, even while work is running.
 *
 * @param phase current application shutdown phase
 * @param pendingActivities accepted operations, including batches with unfinished asynchronous work
 * @param pendingTrackers trackers whose final disconnect and cleanup have not completed
 */
public record ShutdownStatus(Phase phase, int pendingActivities, int pendingTrackers) {
    /** Lifecycle phases. Draining stops new business intake while retaining dependencies for accepted work. */
    public enum Phase { ACTIVE, DRAINING, CLOSING, CLOSED }
}
