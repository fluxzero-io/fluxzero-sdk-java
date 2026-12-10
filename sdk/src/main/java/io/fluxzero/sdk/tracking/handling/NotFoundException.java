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

package io.fluxzero.sdk.tracking.handling;

/**
 * Indicates that a request addressed something that does not exist, such as a Model that was never created or has
 * been deleted.
 * <p>
 * It is an {@link IllegalCommandException}, so existing handling of that type keeps working. The default
 * {@link io.fluxzero.sdk.web.WebResponseMapper} answers it with 404 Not Found.
 * <p>
 * The SDK reports a missing Model with this type when
 * {@link io.fluxzero.sdk.configuration.ApplicationProperties#NOT_FOUND_EXCEPTION_PROPERTY} is enabled. An application
 * that receives this exception as the result of a request needs an SDK version that contains this class; an older
 * SDK cannot read the result and fails that request with a deserialization error instead.
 *
 * @see io.fluxzero.sdk.modeling.ModelErrors#notFound()
 */
public class NotFoundException extends IllegalCommandException {
    public NotFoundException(String message) {
        super(message);
    }
}
