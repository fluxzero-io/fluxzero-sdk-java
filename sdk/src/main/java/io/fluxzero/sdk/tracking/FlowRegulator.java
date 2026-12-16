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

package io.fluxzero.sdk.tracking;

import java.time.Duration;
import java.util.Optional;

/**
 * Interface for controlling flow regulation in a consumer. Implementations of this interface can dictate whether the
 * consumer should pause fetching or consuming messages, and for how long. This is useful in scenarios where controlling
 * message consumption rate ensures better system performance or resource utilization.
 */
@FunctionalInterface
public interface FlowRegulator {

    /**
     * Decides whether the tracker should pause before its next fetch, including the first one.
     * After each pause the SDK calls this method again until it returns an empty optional.
     * <p>
     * During this call, {@link Tracker#current()} identifies the worker and its {@code getMessageBatch()}
     * returns {@code null}. This allows completed batches to be collected while the worker waits.
     * Base the decision on current load. If it depends on an earlier batch, record only the value you need
     * (for example, the batch size) per tracker during processing.
     *
     * @return the duration to pause, or an empty optional to proceed with the fetch
     */
    Optional<Duration> pauseDuration();

}
