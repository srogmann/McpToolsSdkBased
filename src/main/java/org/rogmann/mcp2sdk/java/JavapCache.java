package org.rogmann.mcp2sdk.java;

import org.rogmann.mcp2sdk.js.JsUserRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Process-wide cache of class indexes: one entry per (sources, options) pair, bounded by a byte
 * budget and an entry count, evicted least-recently-used.
 *
 * <p>
 * The cache holds <strong>indexes, never class bytes</strong> - a {@link ClassIndex} keeps compact
 * rows (see {@link ClassIndex.Row}), so an index over a 49,407-class fat jar is ~18 MB while the
 * classes themselves are 200 MB. That is the whole point: the walk is expensive (seconds), the
 * index is not, and the second question about the same artifact must not walk again.
 * </p>
 *
 * <h3>Identity</h3>
 * <p>
 * The key is the pair of source labels plus the options that shape the index (nested depth,
 * filters, limits, what was collected) - never the file's size or mtime. Those are the
 * {@link SourceState}s, and they are re-checked on every lookup: a jar that was rewritten is
 * detected, the entry is rebuilt <em>in place</em> (same handle, {@code reparsed: true}) and the
 * caller holding the handle keeps working.
 * </p>
 *
 * <h3>Budget and eviction</h3>
 * <p>
 * Two budgets, read per call: {@value #PROP_MB} (default 256 MiB) and {@value #PROP_ENTRIES}
 * (default 8). An index that is larger than the byte budget is kept <em>alone</em> (every other
 * entry is evicted) unless {@value #PROP_ALLOW_OVERSIZE} is {@code false}: then it is not retained
 * at all, works for the current call ({@code cached: false}) and is dropped by
 * {@link #releaseTransient()}. An evicted, closed or cleared handle answers with an error that
 * names the sources and the property - never with stale data and never with a silent re-walk.
 * </p>
 *
 * <h3>Concurrency</h3>
 * <p>
 * Building happens outside the lock, once per key: the first caller puts a
 * {@link CompletableFuture} into {@link #building}, the others wait for it. So two callers asking
 * the same question at the same time pay one walk, not two. No caller ever sees a half-built index
 * - the future only completes with a finished one.
 * </p>
 */
final class JavapCache {

    private static final Logger LOG = LoggerFactory.getLogger(JavapCache.class);

    /** Property: byte budget of the cache in MiB. */
    static final String PROP_MB = "mcp.js.javap.cache.mb";

    /** Property: number of indexes kept. */
    static final String PROP_ENTRIES = "mcp.js.javap.cache.entries";

    /** Property: keep an index that exceeds the byte budget (alone). */
    static final String PROP_ALLOW_OVERSIZE = "mcp.js.javap.cache.allowOversize";

    /** Default of {@value #PROP_MB}: a class-level fat-jar index (~43 MiB) and an all-level one
     * (~125 MiB) fit side by side, which is what makes both answerable without a re-walk. */
    private static final int DEFAULT_MB = 256;

    /** Default of {@value #PROP_ENTRIES}. */
    private static final int DEFAULT_ENTRIES = 8;

    /** Handles remembered after eviction/close, so an error can name the sources. */
    private static final int MAX_TOMBSTONES = 64;

    /** Handles named in an "unknown handle" message. */
    private static final int MAX_LISTED_HANDLES = 5;

    /** The process-wide instance (the tool wire-up is per call, the cache is not). */
    private static final JavapCache INSTANCE = new JavapCache();

    /**
     * @return the process-wide cache
     */
    static JavapCache instance() {
        return INSTANCE;
    }

    /**
     * One source as it was addressed, with the identity data read at that moment.
     *
     * @param label       how the source was addressed (relative path, display path, {@code <bytes:N>})
     * @param size        file size in bytes, 0 for a byte source
     * @param mtimeMillis last modification time, 0 for a byte source
     * @param sha256      content hash, {@code null} when the caller did not ask for one
     * @param rereadable  true when a single class can be read again from this source
     */
    record SourceState(String label, long size, long mtimeMillis, String sha256, boolean rereadable) {

        /**
         * @param label       the path as addressed
         * @param size        file size
         * @param mtimeMillis last modification time
         * @param sha256      content hash or {@code null}
         * @return the state of a path source
         */
        static SourceState ofPath(String label, long size, long mtimeMillis, String sha256) {
            return new SourceState(label, size, mtimeMillis, sha256, true);
        }

        /**
         * @param label the byte source as addressed ({@code <bytes:N>})
         * @param size  number of bytes
         * @param hash  content hash (a byte source is identified by it, never by a path)
         * @return the state of a byte source
         */
        static SourceState ofBytes(String label, long size, String hash) {
            return new SourceState(label, size, 0L, hash, false);
        }

        /**
         * Compares two states of the same source. A hash is only compared when both sides have one:
         * a size and mtime match counts as unchanged, which is what makes the cheap check cheap.
         *
         * @param other the state read now
         * @return true when the source is unchanged
         */
        boolean sameFile(SourceState other) {
            if (other == null || size != other.size || mtimeMillis != other.mtimeMillis
                    || !label.equals(other.label)) {
                return false;
            }
            return sha256 == null || other.sha256 == null || sha256.equals(other.sha256);
        }
    }

    /**
     * What identifies an index: the sources, the content of byte sources (which has no path to be
     * re-checked) and the canonical text of the options that shaped it.
     *
     * @param level      kind of index ({@code "classes"} today, a code index later)
     * @param sources    the source labels, in the order they were given
     * @param byteHashes the content hashes of the byte sources, in the same order
     * @param shape      canonical text of the options that shape the index
     */
    record IndexKey(String level, List<String> sources, List<String> byteHashes, String shape) {

        IndexKey {
            sources = List.copyOf(sources);
            byteHashes = List.copyOf(byteHashes);
        }
    }

    /**
     * The payload of an index: what the module stores and what the budget is accounted on. An
     * interface instead of a {@link ClassIndex} so that a later kind of index (a call-edge list,
     * see the plan) lives in the same cache, the same budget and the same status.
     */
    interface Payload {

        /**
         * @return the kind of index this payload is ({@code "classes"})
         */
        String level();

        /**
         * @return estimated retained bytes (see {@link ClassIndex#memoryBytesEstimate()})
         */
        long memoryBytes();
    }

    /**
     * The mutable part of an entry: replaced as a whole on a reparse, so a reader always sees one
     * consistent index.
     *
     * @param payload       what the index is
     * @param sources       the identity data the payload was built from
     * @param memoryBytes   estimated retained bytes
     * @param buildMillis   how long the build took
     * @param reparses      rebuilds caused by a changed source
     * @param cached        true when the entry is retained under the budget
     * @param exceedsBudget true when the index is larger than the byte budget
     */
    record State(Payload payload, List<SourceState> sources, long memoryBytes, long buildMillis,
            int reparses, boolean cached, boolean exceedsBudget) {
    }

    /**
     * One index: a stable handle (it survives a reparse) and its current {@link State}.
     */
    static final class Entry {

        private final String handle;
        private final IndexKey key;
        private final long createdMillis;
        private final AtomicReference<State> state;
        private final AtomicLong lastAccessMillis;

        Entry(String handle, IndexKey key, State state, long createdMillis) {
            this.handle = handle;
            this.key = key;
            this.createdMillis = createdMillis;
            this.state = new AtomicReference<>(state);
            this.lastAccessMillis = new AtomicLong(createdMillis);
        }

        /**
         * @return the handle ({@code javap:1})
         */
        String handle() {
            return handle;
        }

        /**
         * @return the key this entry was built for
         */
        IndexKey key() {
            return key;
        }

        /**
         * @return a consistent snapshot of the entry's state
         */
        State state() {
            return state.get();
        }

        /**
         * Replaces the state after a reparse: the handle, the age and every reference a caller
         * holds stay valid, they see the fresh index from now on.
         *
         * @param next the new state
         */
        void replace(State next) {
            state.set(next);
            touch(System.currentTimeMillis());
        }

        /**
         * @return when the entry was created (a reparse keeps it)
         */
        long createdMillis() {
            return createdMillis;
        }

        /**
         * @return when the entry was last used
         */
        long lastAccessMillis() {
            return lastAccessMillis.get();
        }

        void touch(long now) {
            lastAccessMillis.set(now);
        }
    }

    /** Why a handle is gone (kept in a bounded list so an error can name the sources). */
    private enum Reason { EVICTED, CLOSED, CLEARED, TRANSIENT }

    /**
     * What is remembered about a handle that is gone.
     *
     * @param sources     the source labels it was built from
     * @param reason      why it is gone
     * @param memoryBytes its size, for the over-budget message
     */
    private record Tombstone(List<String> sources, Reason reason, long memoryBytes) {
    }

    /**
     * What a call to {@link #acquire} did.
     */
    enum Outcome {

        /** The index was built by this call. */
        BUILT,

        /** The index existed but a source changed; it was rebuilt under the same handle. */
        REPARSED,

        /** The index existed and was used as it is. */
        REUSED
    }

    /**
     * Result of {@link #acquire}.
     *
     * @param entry   the index
     * @param outcome what the call did
     */
    record Acquired(Entry entry, Outcome outcome) {
    }

    /**
     * Result of a lookup.
     *
     * @param entry the entry found, {@code null} when the key is not in the cache
     * @param stale true when the entry exists but a source changed (it has to be rebuilt)
     */
    private record Lookup(Entry entry, boolean stale) {
    }

    /** Retained entries, in access order (the eldest is the eviction candidate). Guarded by {@link #lock}. */
    private final Map<IndexKey, Entry> byKey = new LinkedHashMap<>(16, 0.75f, true);

    /** Every live entry by handle, retained or not. Guarded by {@link #lock}. */
    private final Map<String, Entry> byHandle = new LinkedHashMap<>();

    /** What is known about handles that are gone. Guarded by {@link #lock}. */
    private final Map<String, Tombstone> gone = new LinkedHashMap<>();

    /** Builds in flight: the future is completed by the caller that builds. */
    private final ConcurrentHashMap<IndexKey, CompletableFuture<Entry>> building =
            new ConcurrentHashMap<>();

    /** Guards the three maps and the counters. */
    private final ReentrantLock lock = new ReentrantLock();

    /** Handle ids; strictly increasing, so an old handle never resolves to a new entry. */
    private final AtomicInteger handleSeq = new AtomicInteger();

    private long retainedBytes;
    private long hits;
    private long misses;
    private long waits;
    private long builds;
    private long reparses;
    private long evictions;
    private long closed;

    JavapCache() {
        // Tests build their own instance; production uses instance().
    }

    /**
     * Returns the index for a key, building it when it is not there or a source changed.
     *
     * @param key     what identifies the index
     * @param sources the identity data of the sources as read now
     * @param builder builds the payload; runs without any lock held, at most once per key at a time
     * @return the entry
     */
    Entry obtain(IndexKey key, List<SourceState> sources, Supplier<Payload> builder) {
        return acquire(key, sources, builder).entry();
    }

    /**
     * Returns the index for a key and says what this call did, building it when it is not there or
     * a source changed.
     *
     * @param key     what identifies the index
     * @param sources the identity data of the sources as read now
     * @param builder builds the payload; runs without any lock held, at most once per key at a time
     * @return the entry and the outcome (reused, rebuilt in place, built)
     */
    Acquired acquire(IndexKey key, List<SourceState> sources, Supplier<Payload> builder) {
        Lookup lookup = lookup(key, sources, true);
        if (lookup.entry() != null && !lookup.stale()) {
            return new Acquired(lookup.entry(), Outcome.REUSED);
        }
        CompletableFuture<Entry> mine = new CompletableFuture<>();
        CompletableFuture<Entry> other = building.putIfAbsent(key, mine);
        if (other != null) {
            countWait();
            Entry joined = await(other);
            Lookup again = lookup(key, sources, false);
            if (again.entry() != null && !again.stale()) {
                return new Acquired(again.entry(), Outcome.REUSED);
            }
            if (sameStates(joined.state().sources(), sources)) {
                // not retained (over budget) - still the index this caller asked for
                return new Acquired(joined, Outcome.REUSED);
            }
            Entry built = buildAndRegister(key, sources, builder);
            return new Acquired(built, outcomeOf(built));
        }
        try {
            Entry entry = buildAndRegister(key, sources, builder);
            mine.complete(entry);
            return new Acquired(entry, outcomeOf(entry));
        } catch (RuntimeException e) {
            mine.completeExceptionally(e);
            throw e;
        } catch (Error e) {
            mine.completeExceptionally(e);
            throw e;
        } finally {
            building.remove(key, mine);
        }
    }

    /**
     * @param entry a freshly built or rebuilt entry
     * @return whether the build replaced an entry (same handle) or created a new one
     */
    private static Outcome outcomeOf(Entry entry) {
        return entry.state().reparses() > 0 ? Outcome.REPARSED : Outcome.BUILT;
    }

    /**
     * Returns a live entry by handle.
     *
     * @param handle the handle ({@code javap:1})
     * @return the entry
     * @throws JsUserRuntimeException if the handle is unknown, evicted, closed or cleared - the
     *                                message names the sources and the way back
     */
    Entry get(String handle) {
        String name = normalizeHandle(handle);
        lock.lock();
        try {
            Entry entry = byHandle.get(name);
            if (entry != null) {
                entry.touch(System.currentTimeMillis());
                if (entry.state().cached()) {
                    byKey.get(entry.key()); // access-order touch
                }
                return entry;
            }
            Tombstone tombstone = gone.get(name);
            if (tombstone != null) {
                throw new JsUserRuntimeException(goneMessage(name, tombstone));
            }
            throw new JsUserRuntimeException(unknownMessage(name));
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops one index.
     *
     * @param handle the handle
     * @return the freed bytes
     * @throws JsUserRuntimeException if the handle is unknown or already gone
     */
    long close(String handle) {
        String name = normalizeHandle(handle);
        lock.lock();
        try {
            Entry entry = byHandle.get(name);
            if (entry == null) {
                Tombstone tombstone = gone.get(name);
                throw new JsUserRuntimeException(tombstone == null ? unknownMessage(name)
                        : goneMessage(name, tombstone));
            }
            long freed = entry.state().memoryBytes();
            removeEntry(entry, Reason.CLOSED);
            closed++;
            return freed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops every index.
     *
     * @return the freed bytes
     */
    long clear() {
        lock.lock();
        try {
            long freed = 0;
            for (Entry entry : new ArrayList<>(byHandle.values())) {
                freed += entry.state().memoryBytes();
                removeEntry(entry, Reason.CLEARED);
            }
            return freed;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Drops the indexes that are not retained because they exceed the budget
     * ({@code allowOversize=false}). Called when a JavaScript call ends: such a handle is valid for
     * that call only.
     *
     * @return the number of dropped indexes
     */
    int releaseTransient() {
        lock.lock();
        try {
            int released = 0;
            for (Entry entry : new ArrayList<>(byHandle.values())) {
                if (!entry.state().cached()) {
                    removeEntry(entry, Reason.TRANSIENT);
                    released++;
                }
            }
            return released;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Status for {@code javap.cacheStatus()}: budgets, counters and one row per live handle.
     *
     * @return the status as plain Java maps and lists (the bridge wraps it)
     */
    Map<String, Object> status() {
        lock.lock();
        try {
            long now = System.currentTimeMillis();
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("budgetBytes", budgetBytes());
            status.put("budgetEntries", budgetEntries());
            status.put("allowOversize", allowOversize());
            status.put("bytes", retainedBytes);
            status.put("entries", byKey.size());
            status.put("handlesOpen", byHandle.size());
            status.put("hits", hits);
            status.put("misses", misses);
            status.put("waits", waits);
            status.put("builds", builds);
            status.put("reparses", reparses);
            status.put("evictions", evictions);
            status.put("closed", closed);
            List<Map<String, Object>> handles = new ArrayList<>();
            for (Entry entry : byHandle.values()) {
                State state = entry.state();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("handle", entry.handle());
                row.put("sources", state.sources().stream().map(SourceState::label).toList());
                row.put("level", state.payload().level());
                row.put("memoryBytes", state.memoryBytes());
                row.put("cached", state.cached());
                row.put("exceedsBudget", state.exceedsBudget());
                row.put("reparses", state.reparses());
                row.put("ageSeconds", Math.max(0, (now - entry.createdMillis()) / 1000));
                row.put("idleSeconds", Math.max(0, (now - entry.lastAccessMillis()) / 1000));
                handles.add(row);
            }
            status.put("handles", handles);
            return status;
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    /**
     * Finds a live entry for a key, retained or not.
     *
     * @param key the key
     * @return the entry, or {@code null}
     */
    private Entry findByKey(IndexKey key) {
        Entry retained = byKey.get(key);
        if (retained != null) {
            return retained;
        }
        for (Entry entry : byHandle.values()) {
            if (entry.key().equals(key)) {
                return entry;
            }
        }
        return null;
    }

    /**
     * Looks a key up and checks the identity of its sources.
     *
     * @param key     the key
     * @param sources the identity data as read now
     * @param count   true to count this as a hit or a miss (a re-check after waiting does not)
     * @return the lookup result; {@code entry} is null when the key is unknown
     */
    private Lookup lookup(IndexKey key, List<SourceState> sources, boolean count) {
        lock.lock();
        try {
            Entry entry = byKey.get(key);
            if (entry == null) {
                if (count) {
                    misses++;
                }
                return new Lookup(null, false);
            }
            entry.touch(System.currentTimeMillis());
            State state = entry.state();
            if (sameStates(state.sources(), sources)) {
                if (count) {
                    hits++;
                }
                return new Lookup(entry, false);
            }
            return new Lookup(entry, true);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Builds a payload and registers it.
     *
     * @param key     the key
     * @param sources the identity data
     * @param builder the builder (runs without a lock)
     * @return the new entry
     */
    private Entry buildAndRegister(IndexKey key, List<SourceState> sources,
            Supplier<Payload> builder) {
        long started = System.nanoTime();
        Payload payload = builder.get();
        if (payload == null) {
            throw new IllegalStateException("The index builder returned nothing for "
                    + key.level() + " " + key.sources() + ".");
        }
        if (!payload.level().equals(key.level())) {
            throw new IllegalStateException("An index of level '" + payload.level()
                    + "' was built for the key of level '" + key.level() + "'.");
        }
        long buildMillis = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
        return register(key, sources, payload, buildMillis);
    }

    /**
     * Puts a built payload into the maps, applying the budgets. A stale entry for the same key is
     * replaced <em>under its own handle</em>, so a caller that holds the handle keeps working.
     *
     * @param key         the key
     * @param sources     the identity data
     * @param payload     the payload
     * @param buildMillis how long the build took
     * @return the registered entry
     */
    private Entry register(IndexKey key, List<SourceState> sources, Payload payload,
            long buildMillis) {
        lock.lock();
        try {
            long budget = budgetBytes();
            int maxEntries = budgetEntries();
            Entry previous = findByKey(key);
            String handle = previous == null ? nextHandle() : previous.handle();
            int reparseCount = previous == null ? 0 : previous.state().reparses() + 1;
            boolean oversize = payload.memoryBytes() > budget;
            boolean cached = !oversize || allowOversize();
            State state = new State(payload, List.copyOf(sources), payload.memoryBytes(),
                    buildMillis, reparseCount, cached, oversize);
            Entry entry;
            if (previous == null) {
                entry = new Entry(handle, key, state, System.currentTimeMillis());
            } else {
                // A reparse replaces the state of the entry itself: the handle, its age and every
                // reference a caller holds stay valid, they just see the fresh index.
                if (previous.state().cached()) {
                    byKey.remove(key);
                    retainedBytes -= previous.state().memoryBytes();
                }
                previous.replace(state);
                entry = previous;
            }
            byHandle.put(handle, entry);
            if (oversize && cached) {
                evictAll(); // an index above the budget is kept alone (ours is not in byKey yet)
            }
            if (cached) {
                byKey.put(key, entry);
                retainedBytes += state.memoryBytes();
                evictToFit(entry, budget, maxEntries);
            }
            builds++;
            if (reparseCount > 0) {
                reparses++;
            }
            LOG.debug("javap index {}: {} sources, {} bytes, {} ms{}", handle, sources.size(),
                    state.memoryBytes(), buildMillis, cached ? "" : " (not retained)");
            return entry;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Evicts the eldest entries until both budgets are satisfied, never the entry just added.
     *
     * @param current    the entry that must stay
     * @param budget     the byte budget
     * @param maxEntries the entry budget
     */
    private void evictToFit(Entry current, long budget, int maxEntries) {
        Iterator<Map.Entry<IndexKey, Entry>> it = byKey.entrySet().iterator();
        while ((retainedBytes > budget || byKey.size() > maxEntries) && it.hasNext()) {
            Entry candidate = it.next().getValue();
            if (candidate == current) {
                continue;
            }
            it.remove();
            byHandle.remove(candidate.handle());
            retainedBytes -= candidate.state().memoryBytes();
            tombstone(candidate, Reason.EVICTED);
            evictions++;
            LOG.debug("javap index {} evicted ({} bytes retained, budget {} bytes, {} entries)",
                    candidate.handle(), retainedBytes, budget, byKey.size());
        }
    }

    /**
     * Evicts every retained entry (an index above the budget is kept alone).
     */
    private void evictAll() {
        for (Entry candidate : new ArrayList<>(byKey.values())) {
            byKey.remove(candidate.key());
            byHandle.remove(candidate.handle());
            retainedBytes -= candidate.state().memoryBytes();
            tombstone(candidate, Reason.EVICTED);
            evictions++;
            LOG.debug("javap index {} evicted (an index above the budget is kept alone)",
                    candidate.handle());
        }
    }

    /**
     * Removes an entry from both maps and books its bytes.
     *
     * @param entry  the entry
     * @param reason why it goes, {@code null} to leave no tombstone (a reparse)
     */
    private void removeEntry(Entry entry, Reason reason) {
        byHandle.remove(entry.handle());
        if (entry.state().cached() && byKey.remove(entry.key()) != null) {
            retainedBytes -= entry.state().memoryBytes();
        }
        if (reason != null) {
            tombstone(entry, reason);
        }
    }

    /**
     * Remembers why a handle is gone (bounded).
     *
     * @param entry  the entry
     * @param reason why it is gone
     */
    private void tombstone(Entry entry, Reason reason) {
        State state = entry.state();
        List<String> labels = state.sources().stream().map(SourceState::label).toList();
        gone.put(entry.handle(), new Tombstone(labels, reason, state.memoryBytes()));
        while (gone.size() > MAX_TOMBSTONES) {
            Iterator<String> it = gone.keySet().iterator();
            it.next();
            it.remove();
        }
    }

    /**
     * @return a fresh handle ({@code javap:N}); ids are never reused
     */
    private String nextHandle() {
        return "javap:" + handleSeq.incrementAndGet();
    }

    /**
     * @param handle the caller's handle
     * @return the trimmed handle
     */
    private static String normalizeHandle(String handle) {
        if (handle == null || handle.isBlank()) {
            throw new JsUserRuntimeException("An index handle is missing - a handle is what"
                    + " javap.open returned ('javap:1'), see javap.cacheStatus().");
        }
        return handle.trim();
    }

    /**
     * @param handle the unknown handle
     * @return the message, naming the handles that do exist
     */
    private String unknownMessage(String handle) {
        StringBuilder sb = new StringBuilder("Unknown javap index '").append(handle).append("'.");
        if (byHandle.isEmpty()) {
            sb.append(" No index is open - build one with javap.open(sources).");
            return sb.toString();
        }
        sb.append(" Open indexes:");
        int shown = 0;
        for (Entry entry : byHandle.values()) {
            if (shown++ > 0) {
                sb.append(',');
            }
            sb.append(' ').append(entry.handle()).append(" (")
                    .append(String.join(", ", entry.state().sources().stream()
                            .map(SourceState::label).toList()))
                    .append(')');
            if (shown >= MAX_LISTED_HANDLES) {
                sb.append(" …");
                break;
            }
        }
        sb.append(". See javap.cacheStatus().");
        return sb.toString();
    }

    /**
     * @param handle    the gone handle
     * @param tombstone what is remembered about it
     * @return the message for {@code javap.rows(handle)} and friends
     */
    private String goneMessage(String handle, Tombstone tombstone) {
        String sources = String.join("', '", tombstone.sources());
        return switch (tombstone.reason()) {
            case CLOSED -> handle + " was closed by javap.close() - open the sources again"
                    + " (javap.open(['" + sources + "'])).";
            case CLEARED -> handle + " is gone: javap.clearCache() dropped it - open the sources again"
                    + " (javap.open(['" + sources + "'])).";
            case TRANSIENT -> handle + " was not retained: it needs " + megabytes(tombstone.memoryBytes())
                    + ", more than the cache budget of " + budgetMegabytes() + " - it is kept for"
                    + " the call that built it only (raise -D" + PROP_MB + " to keep it).";
            default -> handle + " is gone: the cache budget (" + budgetMegabytes() + ") evicted it"
                    + " - open the sources again (javap.open(['" + sources + "'])) or raise -D"
                    + PROP_MB + ".";
        };
    }

    /**
     * @param bytes a size
     * @return the size in whole megabytes, as an error message shows it
     */
    private static String megabytes(long bytes) {
        return (bytes / (1024L * 1024L)) + " MB";
    }

    /**
     * @return the byte budget in MiB, as an error message shows it
     */
    private static String budgetMegabytes() {
        return intProperty(PROP_MB, DEFAULT_MB) + " MiB";
    }

    /**
     * @return true when the two source lists describe the same files
     */
    private static boolean sameStates(List<SourceState> stored, List<SourceState> current) {
        if (stored.size() != current.size()) {
            return false;
        }
        for (int i = 0; i < stored.size(); i++) {
            if (!stored.get(i).sameFile(current.get(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * @return the byte budget
     */
    long budgetBytes() {
        return intProperty(PROP_MB, DEFAULT_MB) * 1024L * 1024L;
    }

    /**
     * The note for an index that is larger than the byte budget - the answer of {@code open} says
     * it in {@code exceedsBudget}, but what that means for the next call (kept alone, or not kept
     * at all) is what a caller needs to know before asking the next question.
     *
     * @param entry a live entry
     * @return the note, or {@code null} when the index fits the budget
     */
    static String oversizeNote(Entry entry) {
        if (!entry.state().exceedsBudget()) {
            return null;
        }
        return "the index needs " + megabytes(entry.state().memoryBytes()) + ", more than the cache"
                + " budget of " + budgetMegabytes() + " - "
                + (entry.state().cached()
                        ? "it is kept alone (every other index was evicted)"
                        : "it is kept for this call only")
                + "; raise -D" + PROP_MB + " to keep it"
                + (entry.state().cached() ? " beside other indexes" : "");
    }

    /**
     * @return the number of indexes kept
     */
    int budgetEntries() {
        return intProperty(PROP_ENTRIES, DEFAULT_ENTRIES);
    }

    /**
     * @return whether an index above the budget is kept (alone)
     */
    boolean allowOversize() {
        return booleanProperty(PROP_ALLOW_OVERSIZE, true);
    }

    /**
     * Reads an int property strictly: an unparsable value or one below 1 aborts with the property
     * name and the value (a silent fallback is what makes such a misconfiguration invisible for
     * weeks).
     *
     * @param name     property name
     * @param fallback value used when the property is absent or blank
     * @return the value
     */
    private static int intProperty(String name, int fallback) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim();
        try {
            int parsed = Integer.parseInt(value);
            if (parsed < 1) {
                throw new NumberFormatException("below 1");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Configuration property '" + name + "' has the"
                    + " invalid value '" + raw + "': expected a whole number of at least 1"
                    + " (remove the property to use " + fallback + ").");
        }
    }

    /**
     * Reads a boolean property strictly.
     *
     * @param name     property name
     * @param fallback value used when the property is absent or blank
     * @return the value
     */
    private static boolean booleanProperty(String name, boolean fallback) {
        String raw = System.getProperty(name);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim();
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalArgumentException("Configuration property '" + name + "' has the invalid"
                + " value '" + raw + "': expected 'true' or 'false' (remove the property to use "
                + fallback + ").");
    }

    /**
     * Waits for a build another caller started.
     *
     * @param future the other caller's build
     * @return its entry
     */
    private static Entry await(CompletableFuture<Entry> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("The index build failed: " + cause, cause);
        }
    }

    /**
     * Counts a wait for another caller's build.
     */
    private void countWait() {
        lock.lock();
        try {
            waits++;
        } finally {
            lock.unlock();
        }
    }
}
