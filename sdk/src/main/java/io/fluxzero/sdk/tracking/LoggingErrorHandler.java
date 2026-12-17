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

import io.fluxzero.sdk.common.exception.FunctionalException;
import io.fluxzero.sdk.web.WebBodyTooLargeException;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.Callable;

/**
 * The default {@link ErrorHandler} implementation used by Fluxzero consumers.
 * <p>
 * This handler logs errors that occur during message tracking and processing, then allows tracking to continue. It is
 * the recommended starting point for consumer configuration. The failed operation is not retried: a normally completed
 * batch can advance its position past the failure. Monitor these failures and arrange reconciliation or replay when
 * needed. Choose {@link ForeverRetryingErrorHandler} only for effects whose recoverable failures must hold up progress;
 * choose {@link ThrowingErrorHandler} only when an operator-controlled stop and explicit restart are intended.
 *
 * <p><strong>Logging Behavior:</strong>
 * <ul>
 *     <li>{@link FunctionalException} and {@link WebBodyTooLargeException} are logged at {@code WARN} when
 *     {@code logFunctionalErrors} is enabled.</li>
 *     <li>All other failures are logged at {@code ERROR}.</li>
 *     <li>The error message and full exception are included in logs to aid observability.</li>
 * </ul>
 *
 * <p><strong>Control Flow:</strong>
 * <ul>
 *     <li>Tracking always continues; no exception is thrown.</li>
 *     <li>The original error is returned, and may be published as a {@code Result} message.</li>
 *     <li>The {@code retryFunction} is not executed in this implementation.</li>
 * </ul>
 *
 * <p><strong>Usage:</strong> This handler is used by default if no custom {@code errorHandler} is specified in the
 * {@link Consumer} annotation or {@link ConsumerConfiguration}.
 *
 * <pre>{@code
 * @Consumer(name = "default")
 * public class MyHandler {
 *     @HandleEvent
 *     void on(UserRegistered event) {
 *         // Failures are logged; processing continues without retry
 *     }
 * }
 * }</pre>
 *
 * @see ErrorHandler
 * @see ThrowingErrorHandler
 * @see SilentErrorHandler
 */
@Slf4j
@AllArgsConstructor
public class LoggingErrorHandler implements ErrorHandler {

    /**
     * Whether to log functional failures and request body limit rejections at {@code WARN}.
     */
    private final boolean logFunctionalErrors;

    /**
     * Constructs a {@code LoggingErrorHandler} that logs both technical and functional errors.
     */
    public LoggingErrorHandler() {
        this(true);
    }

    /**
     * Logs the given error and allows tracking to continue.
     *
     * @param error         the {@link Throwable} encountered during message processing
     * @param errorMessage  context about the failure
     * @param retryFunction the operation that was attempted (ignored in this implementation)
     * @return the original error object (may be published as a {@code Result} message)
     */
    @Override
    public Object handleError(Throwable error, String errorMessage, Callable<?> retryFunction) {
        if (!(error instanceof FunctionalException || error instanceof WebBodyTooLargeException)) {
            log.error("{}. Continuing...", errorMessage, error);
        } else if (logFunctionalErrors) {
            log.warn("{}. Continuing...", errorMessage, error);
        }
        return error;
    }
}
