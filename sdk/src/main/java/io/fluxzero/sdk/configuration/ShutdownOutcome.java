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

import java.util.List;

/**
 * Immutable outcome of a bounded application shutdown. Completion confirms the configured SDK guarantees,
 * not receipt by a disconnected caller or exactly-once execution of external effects.
 *
 * @param result completion, exhausted budget, or shutdown failure
 * @param status state at completion of this outcome; timed-out cleanup can still be closing
 * @param failureTypes exception class names only, without message payloads or credentials
 */
public record ShutdownOutcome(Result result, ShutdownStatus status, List<String> failureTypes) {
    public ShutdownOutcome {
        failureTypes = List.copyOf(failureTypes);
    }

    /** Distinguishes a fully completed shutdown from incomplete or failed termination. */
    public enum Result { COMPLETED, TIMED_OUT, FAILED }
}
