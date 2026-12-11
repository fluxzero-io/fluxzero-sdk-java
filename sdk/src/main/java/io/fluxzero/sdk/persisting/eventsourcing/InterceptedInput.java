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

package io.fluxzero.sdk.persisting.eventsourcing;

/**
 * What happens to the input of an {@link InterceptApply @InterceptApply} method once the method has replaced it.
 * <p>
 * The replacements are the updates that are asserted, applied, stored and published. By default the replaced input
 * leaves no trace. Retaining it publishes the input as an event of its own, in the same commit as its replacements,
 * so handlers of the original update still receive it:
 *
 * <pre>{@code
 * record RegisterCard(WalletId walletId, String cardNumber) {
 *     @InterceptApply(input = InterceptedInput.PUBLISH)
 *     CardRegistered toEvent(Wallet wallet) {
 *         return new CardRegistered(walletId, lastFour(cardNumber));
 *     }
 * }
 * }</pre>
 *
 * A replacement is an update or a staged {@link io.fluxzero.sdk.modeling.Graph} change; the interceptor may return
 * several. The input needs no {@link Apply @Apply} method and never changes a Model. It is published before its
 * replacements, against the Models they change, and it is not stored in a Model's event stream, so a replay never
 * sees it. The replacements may create or delete those Models. The input is retained only when a replacement takes
 * effect: when the interceptor suppresses the update, or when the replacements leave every Model unchanged and are
 * therefore not published either, nothing is retained.
 * <p>
 * The following fail with an {@link IllegalStateException}:
 * <ul>
 *     <li>a retaining interceptor that returns its input, or another update of the input's type, alone or among
 *         other updates: the input is published by the option and is not an update to apply;</li>
 *     <li>a retaining interceptor that runs for a legacy {@link io.fluxzero.sdk.modeling.Aggregate @Aggregate}:
 *         retaining the input is supported for {@link io.fluxzero.sdk.modeling.Model @Model} types only.</li>
 * </ul>
 */
public enum InterceptedInput {
    /** Uses the SDK default, which is {@link #DISCARD}. */
    DEFAULT,
    /** The replaced input is neither stored nor published. */
    DISCARD,
    /** Publishes the replaced input before its replacements, without storing it in a Model's event stream. */
    PUBLISH;

    /** Returns the effective option, resolving {@link #DEFAULT}. */
    public InterceptedInput resolve() {
        return this == DEFAULT ? DISCARD : this;
    }

    /** Whether the replaced input is published as an event of its own. */
    public boolean retained() {
        return resolve() != DISCARD;
    }
}
