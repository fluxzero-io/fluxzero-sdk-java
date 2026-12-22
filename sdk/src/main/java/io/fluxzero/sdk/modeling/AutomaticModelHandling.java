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

/**
 * Controls whether model applies may be exposed as an automatic command handler.
 * <p>
 * Automatic model handlers behave like self-tracking payloads: commands are first stored and then handled by the
 * asynchronous consumer infrastructure. Spring discovers eligible model and payload types within the application's
 * component-scan boundaries; non-Spring applications can register the types through
 * {@link io.fluxzero.sdk.Fluxzero#registerHandlers(Object...)}. A payload is never claimed merely because it declares
 * assertions or interceptors: its locally registered interceptor chain must reach a model apply.
 */
public enum AutomaticModelHandling {
    /**
     * Inherit from the next broader scope.
     */
    DEFAULT,

    /**
     * Enable automatic command handling.
     */
    ENABLED,

    /**
     * Require an explicit command handler, which may still invoke {@code Fluxzero.assertAndApply(update)}. A
     * non-passive command handler in the same application takes a command over without this setting.
     */
    DISABLED
}
