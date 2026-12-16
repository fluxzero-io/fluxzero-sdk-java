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

package io.fluxzero.sdk.web;

import io.fluxzero.sdk.common.serialization.DeserializationException;
import lombok.Getter;

/**
 * The request exceeded {@link HandleWeb#maxBodyBytes()}. Mapped to HTTP 413 by default.
 * A custom web response mapper can distinguish this failure without inspecting the input.
 */
@Getter
public class WebBodyTooLargeException extends DeserializationException {
    /** The inclusive endpoint limit, in bytes. */
    private final int maxBodyBytes;

    /** Creates a failure for the configured limit. */
    public WebBodyTooLargeException(int maxBodyBytes) {
        super("Web request body exceeds " + maxBodyBytes + " bytes");
        this.maxBodyBytes = maxBodyBytes;
    }
}
