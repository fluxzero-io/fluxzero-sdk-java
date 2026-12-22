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

package io.fluxzero.sdk.common.websocket;

import io.fluxzero.common.ConsistentHashing;
import io.fluxzero.common.Registration;
import io.fluxzero.common.TaskScheduler;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * A thread-safe pool of reusable {@link WebsocketSession} objects, supporting concurrent access and routing.
 * <p>
 * This class provides a mechanism to manage multiple active WebSocket sessions, either round-robin or keyed by a
 * {@code routingKey}. It lazily initializes sessions on demand using a configurable factory, ensuring that each
 * session slot is kept active unless the pool is shutting down or explicitly closed. A replacement-aware factory
 * receives the previous closed session so a new handshake can identify which server-side session it supersedes.
 * <p>
 * The session pool is particularly useful in high-throughput scenarios, where multiple sessions are used to distribute
 * load, improve parallelism, or isolate message streams.
 *
 * <h2>Usage Modes:</h2>
 * <ul>
 *     <li><strong>Round-robin</strong>: Calling {@link #get()} will return the next available session, cycling through
 *     the pool.</li>
 *     <li><strong>Hash-based routing</strong>: Calling {@link #get(String)} with a routing key returns the session
 *     consistently mapped to that key, based on consistent hashing.</li>
 * </ul>
 *
 * <p>
 * If a session is closed or unavailable, it is automatically replaced using the provided {@code sessionFactory}.
 * All registered sessions are closed when {@link #close()} is called. A connection attempt already in progress
 * is closed when it completes after shutdown and is not published to the pool. Callers that wait for that attempt
 * fail as soon as the pool closes; they do not wait for the attempt to complete or time out.
 *
 * <p><strong>Note:</strong> This class is used by Fluxzero WebSocket clients such as {@link AbstractWebsocketClient} to
 * manage their underlying connections to the Fluxzero Runtime.
 *
 * @see AbstractWebsocketClient
 */
@Slf4j
public class SessionPool implements AutoCloseable {
    private final Map<Integer, WebsocketSession> sessionMap;
    /** One permit per slot serializes its connection attempts; {@link #close()} adds a permit to release waiters. */
    private final Semaphore[] sessionLocks;
    private final int size;
    private static final String EXTRA_SLOT = SessionPool.class.getName() + ".extraSlot";
    private static final long IDLE_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private List<AdditionalSlot> additionalSlots = List.of();
    private volatile SessionObservations observations;
    private final AtomicInteger counter = new AtomicInteger();
    private final Function<WebsocketSession, WebsocketSession> sessionFactory;
    private final AtomicBoolean shuttingDown = new AtomicBoolean();

    public SessionPool(int size, Supplier<WebsocketSession> sessionFactory) {
        this(size, previousSession -> sessionFactory.get());
    }

    /**
     * Creates a session pool whose factory receives the previous closed session when replacing a slot.
     *
     * @param size number of independently routed session slots
     * @param sessionFactory factory receiving {@code null} initially and the previous session on replacement
     */
    SessionPool(int size, Function<WebsocketSession, WebsocketSession> sessionFactory) {
        if (size < 1) {
            throw new IllegalArgumentException("Session pool size must be at least 1");
        }
        this.sessionFactory = sessionFactory;
        this.size = size;
        this.sessionMap = new ConcurrentHashMap<>();
        this.sessionLocks = IntStream.range(0, size).mapToObj(i -> new Semaphore(1)).toArray(Semaphore[]::new);
    }

    /**
     * Returns an open session using round-robin slot selection, creating or replacing the selected session as
     * needed. Calls after shutdown fail with {@link IllegalStateException}.
     */
    public WebsocketSession get() {
        return get(counter.getAndUpdate(i -> Math.floorMod(i + 1, size)));
    }

    /**
     * Returns an open session selected by consistent hashing of the routing key; a null key uses round-robin
     * selection. Calls after shutdown fail with {@link IllegalStateException}.
     */
    public WebsocketSession get(String routingKey) {
        if (routingKey == null) {
            return get();
        }
        if (size == 1) {
            return get(0);
        }
        return get(ConsistentHashing.computeSegment(routingKey, size));
    }

    protected WebsocketSession get(int index) {
        return get(index, false);
    }

    private WebsocketSession get(int index, boolean observer) {
        if (shuttingDown.get()) {
            throw new ClientClosedException();
        }
        WebsocketSession session = sessionMap.get(index);
        if (!isClosed(session)) {
            return session;
        }
        Semaphore lock = sessionLocks[index];
        if (observer) {
            try {
                lock.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ClientClosedException();
            }
        } else {
            lock.acquireUninterruptibly();
        }
        try {
            WebsocketSession s = sessionMap.get(index);
            while (isClosed(s)) {
                if (shuttingDown.get() || observer && !hasObserverDemand(index)) {
                    throw new ClientClosedException();
                }
                s = sessionFactory.apply(s);
            }
            // Pair publication with close's snapshot, without holding this lock during connection establishment.
            synchronized (shuttingDown) {
                if (!shuttingDown.get()) {
                    sessionMap.put(index, s);
                    if (observations != null) { observations.changed(index); }
                    return s;
                }
            }
            closeSession(s);
            throw new ClientClosedException();
        } finally {
            lock.release();
        }
    }

    /**
     * Extra slots join lifecycle and broadcast snapshots, never round-robin, keyed routing or availability
     * monitoring. A cold slot starts one bounded connection attempt and immediately yields to the ordinary path.
     */
    Supplier<WebsocketSession> additionalSessions(int count, ConnectionAttempt connect, TaskScheduler scheduler,
                                                 Consumer<WebsocketSession> closeIdle) {
        synchronized (shuttingDown) {
            if (shuttingDown.get() || !additionalSlots.isEmpty() || count <= 0) {
                throw new IllegalStateException("Expected a single reservation of additional session slots");
            }
            additionalSlots = IntStream.range(0, count)
                    .mapToObj(i -> new AdditionalSlot(size + i, connect, scheduler, closeIdle)).toList();
            var cursor = new AtomicInteger();
            return () -> additionalSlots.get(Math.floorMod(cursor.getAndIncrement(), count)).readySession();
        }
    }

    /** Pin a selected extra peer through the actual wire response, including broadcast filter updates. */
    static boolean retainUntil(WebsocketSession session, CompletableFuture<?> response) {
        return !(session.getUserProperties().get(EXTRA_SLOT) instanceof AdditionalSlot slot)
               || slot.retainUntil(session, response);
    }

    interface ConnectionAttempt {
        WebsocketSession open(WebsocketSession previous) throws Exception;
    }

    private final class AdditionalSlot {
        private final int index;
        private final ConnectionAttempt connect;
        private boolean opening;
        private long retryAfter;

        private final TaskScheduler scheduler;
        private final Consumer<WebsocketSession> closeIdle;
        // Protected by shuttingDown together with publication, replacement and retirement of this slot.
        private Registration timer;
        private long deadline;
        private int pending;

        AdditionalSlot(int index, ConnectionAttempt connect, TaskScheduler scheduler,
                       Consumer<WebsocketSession> closeIdle) {
            this.index = index;
            this.connect = connect;
            this.scheduler = scheduler;
            this.closeIdle = closeIdle;
        }

        boolean retainUntil(WebsocketSession session, CompletableFuture<?> response) {
            synchronized (shuttingDown) {
                if (sessionMap.get(index) != session || shuttingDown.get()) {
                    return false;
                }
                pending++;
            }
            response.whenComplete((ignored, failure) -> {
                synchronized (shuttingDown) {
                    if (sessionMap.get(index) == session && --pending == 0 && timer != null) {
                        deadline = scheduler.clock().millis() + IDLE_MILLIS;
                    }
                }
            });
            return true;
        }

        // One timer per connected slot. Busy reads only update a timestamp when the last response completes.
        private void checkIdle(WebsocketSession session) {
            synchronized (shuttingDown) {
                if (timer == null || sessionMap.get(index) != session || shuttingDown.get()) {
                    return;
                }
                long now = scheduler.clock().millis();
                if (pending > 0 || deadline > now) {
                    timer = scheduler.schedule(pending > 0 ? now + IDLE_MILLIS : deadline, () -> checkIdle(session));
                    return;
                }
                timer = null;
                retryAfter = 0;
                sessionMap.remove(index);
            }
            closeIdle.accept(session);
        }

        private void cancelTimer() {
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
        }

        WebsocketSession readySession() {
            WebsocketSession current = sessionMap.get(index);
            if (!isClosed(current)) {
                return current;
            }
            synchronized (shuttingDown) {
                if (!shuttingDown.get() && !opening && sessionMap.get(index) == current
                        && (retryAfter == 0 || System.nanoTime() - retryAfter >= 0)) {
                    opening = true;
                    Thread.ofVirtual().inheritInheritableThreadLocals(false).name("fluxzero-replay-connect")
                            .start(() -> open(current));
                }
            }
            return null;
        }

        private void open(WebsocketSession previous) {
            WebsocketSession candidate = null;
            boolean published = false;
            try {
                if (shuttingDown.get()) {
                    return;
                }
                WebsocketSession session = candidate = connect.open(previous);
                synchronized (shuttingDown) {
                    if (!shuttingDown.get() && !isClosed(session)) {
                        session.getUserProperties().put(EXTRA_SLOT, this);
                        cancelTimer();
                        pending = 0;
                        deadline = scheduler.clock().millis() + IDLE_MILLIS;
                        timer = scheduler.schedule(deadline, () -> checkIdle(session));
                        retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                        opening = false;
                        sessionMap.put(index, session);
                        published = true;
                    }
                }
            } catch (Exception e) {
                if (!shuttingDown.get()) {
                    log.debug("Could not open additional websocket session", e);
                }
            } finally {
                if (!published) {
                    synchronized (shuttingDown) {
                        retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                        opening = false;
                    }
                    closeSession(candidate);
                }
            }
        }
    }

    private boolean hasObserverDemand(int slot) {
        SessionObservations active = observations;
        return active != null && active.ownsConnectionAttempt(slot);
    }

    ConnectionMonitor maintain(String routingKey, Consumer<Boolean> listener) {
        Objects.requireNonNull(listener, "listener");
        synchronized (shuttingDown) {
            if (shuttingDown.get()) { throw new ClientClosedException(); }
            if (observations == null) {
                observations = new SessionObservations(size, index -> get(index, true),
                                                       index -> !isClosed(sessionMap.get(index)));
            }
            int first = routingKey == null ? 0 : ConsistentHashing.computeSegment(routingKey, size);
            return observations.subscribe(first, routingKey == null ? size : 1, listener);
        }
    }

    void disconnected(WebsocketSession session) {
        synchronized (shuttingDown) {
            for (AdditionalSlot slot : additionalSlots) {
                if (sessionMap.get(slot.index) == session) {
                    slot.cancelTimer();
                }
            }
        }
        SessionObservations active = observations;
        if (active != null) {
            sessionMap.forEach((index, current) -> {
                if (index < size && current == session) { active.changed(index); }
            });
        }
    }

    /** Snapshots established open peers without opening unused pool slots. */
    List<WebsocketSession> activeSessions() {
        return sessionMap.values().stream().filter(session -> !isClosed(session)).toList();
    }

    @Override
    public void close() {
        List<WebsocketSession> sessions;
        synchronized (shuttingDown) {
            if (!shuttingDown.compareAndSet(false, true)) {
                return;
            }
            if (observations != null) {
                observations.close();
                observations = null;
            }
            additionalSlots.forEach(AdditionalSlot::cancelTimer);
            sessions = List.copyOf(sessionMap.values());
            sessionMap.clear();
        }
        // A connection attempt may hold its slot until the connection timeout. Let the callers queued behind it
        // observe the shutdown now: each one fails without connecting and passes the permit to the next.
        for (Semaphore lock : sessionLocks) {
            lock.release();
        }
        // Transport callbacks may re-enter the pool. Never invoke them while holding the lifecycle lock.
        sessions.forEach(SessionPool::closeSession);
    }

    private static void closeSession(WebsocketSession session) {
        if (!isClosed(session)) {
            try {
                session.close();
            } catch (Exception e) {
                log.warn("Failed to close websocket session connected to endpoint {}. Aborting transport.",
                         session.getRequestURI(), e);
                try {
                    session.abort(new WebsocketCloseReason(
                            WebsocketCloseReason.UNEXPECTED_CONDITION, "Failed to close client session"));
                } catch (Exception abortFailure) {
                    log.warn("Failed to abort websocket session connected to endpoint {}",
                             session.getRequestURI(), abortFailure);
                }
            }
        }
    }

    private static boolean isClosed(WebsocketSession session) {
        try {
            return session == null || !session.isOpen();
        } catch (Exception e) {
            log.error("Failed to check if session is open", e);
            return true;
        }
    }

    static class ClientClosedException extends IllegalStateException {
        ClientClosedException() {
            super("Cannot provide session. This client has closed");
        }
    }
}
