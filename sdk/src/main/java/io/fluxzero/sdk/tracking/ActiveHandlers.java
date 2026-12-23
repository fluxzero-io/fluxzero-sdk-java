/*
 * Copyright (c) Fluxzero IP B.V. or its affiliates. All Rights Reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.fluxzero.sdk.tracking;

import io.fluxzero.common.handling.Handler;
import io.fluxzero.sdk.common.serialization.DeserializingMessage;

import java.util.AbstractList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Spliterator;

/**
 * The handlers of one consumer in dispatch order. Handlers may be added and removed while tracker threads dispatch
 * messages to them.
 * <p>
 * Every occurrence of a handler has a position that never changes and that is never reused. A tracker that notices a
 * change during dispatch therefore continues after the position it had reached. An index could not do that: it shifts
 * when an earlier handler is removed, which would skip the next handler.
 * <p>
 * Changes replace the entries as a whole, so readers need no lock and iterate over a consistent state.
 */
final class ActiveHandlers extends AbstractList<Handler<DeserializingMessage>> {

    private volatile Entry[] entries = new Entry[0];
    private volatile long removals;
    private long nextPosition;

    /**
     * Returns the current entries in dispatch order. The array is replaced upon every change and must not be modified.
     */
    Entry[] entries() {
        return entries;
    }

    /** Returns how often entries were removed. Changes after the removal is visible in {@link #entries()}. */
    long removals() {
        return removals;
    }

    /**
     * Returns the index of the first entry after the given one, which may have been removed in the meantime.
     *
     * @param entries  the entries to search, taken after {@code previous} was read
     * @param previous the entry that was reached before
     * @param index    the index that {@code previous} had at that time
     */
    static int indexAfter(Entry[] entries, Entry previous, int index) {
        // Entries are only added at the end, so removals can only have moved the next entry to a lower index.
        int next = Math.min(index + 1, entries.length);
        while (next > 0 && entries[next - 1].position() > previous.position()) {
            next--;
        }
        return next;
    }

    @Override
    public synchronized boolean addAll(Collection<? extends Handler<DeserializingMessage>> handlers) {
        Entry[] current = entries;
        Entry[] updated = Arrays.copyOf(current, current.length + handlers.size());
        int index = current.length;
        for (Handler<DeserializingMessage> handler : handlers) {
            updated[index++] = new Entry(nextPosition++, handler);
        }
        entries = updated;
        return updated.length != current.length;
    }

    /** Removes the entries from the first index (inclusive) to the second one (exclusive). */
    @Override
    protected synchronized void removeRange(int fromIndex, int toIndex) {
        Entry[] current = entries;
        Entry[] updated = new Entry[current.length - (toIndex - fromIndex)];
        System.arraycopy(current, 0, updated, 0, fromIndex);
        System.arraycopy(current, toIndex, updated, fromIndex, current.length - toIndex);
        entries = updated;
        removals++;
    }

    @Override
    public Handler<DeserializingMessage> get(int index) {
        return entries[index].handler();
    }

    @Override
    public int size() {
        return entries.length;
    }

    @Override
    public Iterator<Handler<DeserializingMessage>> iterator() {
        return snapshot().iterator();
    }

    @Override
    public Spliterator<Handler<DeserializingMessage>> spliterator() {
        return snapshot().spliterator();
    }

    private List<Handler<DeserializingMessage>> snapshot() {
        return Arrays.stream(entries).map(Entry::handler).toList();
    }

    /** One occurrence of a handler. The same handler object may occur more than once. */
    record Entry(long position, Handler<DeserializingMessage> handler) {
    }
}
