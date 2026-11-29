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

package io.fluxzero.proxy;

import io.fluxzero.common.application.SimplePropertySource;
import io.fluxzero.sdk.Fluxzero;
import io.fluxzero.sdk.web.WebRequest;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NamespaceSelectorTest {
    @Test
    void canonicalModeWinsAndChangesRemainVisibleToExistingSelector() {
        Fluxzero fluxzero = mock(Fluxzero.class, CALLS_REAL_METHODS);
        NamespaceSelector selector = new NamespaceSelector();
        WebRequest request = WebRequest.builder().url("/").method(io.fluxzero.sdk.web.HttpRequestMethod.GET)
                .header(NamespaceSelector.FLUXZERO_NAMESPACE_HEADER, "example").build();
        for (String mode : new String[]{"disabled", "signed", "raw"}) {
            when(fluxzero.propertySource()).thenReturn(new SimplePropertySource(Map.of(
                    "fluxzero.proxy.namespace-header-mode", mode,
                    NamespaceSelector.NAMESPACE_HEADER_MODE_PROPERTY, "raw")));
            fluxzero.apply(ignored -> {
                if (mode.equals("raw")) {
                    assertEquals("example", selector.select(request));
                } else {
                    SecurityException error = assertThrows(SecurityException.class, () -> selector.select(request));
                    assertEquals(mode.equals("signed") ? "Namespace headers should be signed"
                                         : "Namespace header is disabled", error.getMessage());
                }
                return null;
            });
        }
    }
}
