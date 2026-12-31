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

import io.fluxzero.common.api.Data;
import io.fluxzero.common.api.internal.BinaryWire;

import java.io.IOException;

/** Shared compact representation of an optional {@link ModelOutcome}. */
final class ModelOutcomeWire {
    private static final int ABSENT = 0;
    private static final int DELETED = 1;
    private static final int VALUE = 2;

    private ModelOutcomeWire() {
    }

    static void write(BinaryWire.Writer output, ModelOutcome outcome) {
        Data<byte[]> value = outcome == null ? null : outcome.getValue();
        output.writeByte(outcome == null ? ABSENT : value == null ? DELETED : VALUE);
        if (value != null) {
            output.writeBytes(value.getValue());
            output.writeString(value.getType());
            output.writeInt(value.getRevision());
            output.writeString(value.getFormat());
        }
    }

    static ModelOutcome read(BinaryWire.Reader input) throws IOException {
        int kind = input.readUnsignedByte();
        return switch (kind) {
            case ABSENT -> null;
            case DELETED -> new ModelOutcome(null);
            case VALUE -> new ModelOutcome(new Data<>(
                    input.readBytes(), input.readString(), input.readInt(), input.readString()));
            default -> throw new IOException("Invalid compact model outcome " + kind);
        };
    }

    static int size(ModelOutcome outcome) {
        Data<byte[]> value = outcome == null ? null : outcome.getValue();
        return value == null ? 1 : Math.toIntExact(
                1L + BinaryWire.bytesSize(value.getValue()) + BinaryWire.stringSize(value.getType())
                + Integer.BYTES + BinaryWire.stringSize(value.getFormat()));
    }
}
