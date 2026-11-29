package org.rogmann.mcp2sdk.js;

import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyArray;
import org.graalvm.polyglot.proxy.ProxyObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Utility methods for converting between GraalVM Polyglot values and
 * Java structures, using GraalVM's {@link ProxyObject} and {@link ProxyArray}.
 * <p>
 * These helpers are used to expose complex nested Java objects (Maps, Lists, arrays)
 * to JavaScript running in a GraalVM Polyglot context such that they remain
 * fully traversable from JavaScript.
 * </p>
 */
public class GraalProxies {

    private GraalProxies() {
        // Utility class
    }

    /**
     * Converts a Java Map (with nested Maps/Lists/arrays) to a ProxyObject
     * that is fully traversable from JavaScript.
     */
    public static ProxyObject toProxyObject(Map<String, Object> map) {
        return new NestedProxyObject(map);
    }

    /**
     * Converts a GraalVM Value to a Java object suitable for POI or other operations.
     */
    public static Object fromValue(Value value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isString()) {
            return value.asString();
        }
        if (value.isBoolean()) {
            return value.asBoolean();
        }
        if (value.isNumber()) {
            if (value.fitsInInt()) {
                return value.asInt();
            }
            if (value.fitsInLong()) {
                return value.asLong();
            }
            return value.asDouble();
        }
        if (value.isDate()) {
            return value.asDate();
        }
        // Fallback: return as string
        return value.asString();
    }

    /**
     * Converts a Java array (possibly nested) into a {@link ProxyArray} that is
     * fully traversable from JavaScript.
     * <p>
     * A plain Java array returned to JavaScript is seen as an opaque host object:
     * a sandbox whose HostAccess denies array access rejects element access, and
     * {@code JSON.stringify} renders it as an empty object {@code {}} - which is
     * the common way an LLM inspects structured results. Wrapping the array in a
     * {@link ProxyArray} gives it reading array semantics
     * ({@code Array.isArray(...) === true}, {@code .length}, {@code .join()},
     * {@code .map()}, {@code .slice()}, {@code JSON.stringify}).
     * </p>
     * <p>
     * Elements are converted recursively on access: nested arrays, {@link List}s
     * and {@link Map}s become {@link NestedProxyArray}s / {@link NestedProxyObject}s.
     * </p>
     * <p>
     * The result is <strong>read-only</strong> - the semantics are those of an array, not those
     * of a writable one. {@code Object.isFrozen()} is {@code true}; the in-place operations fail
     * ({@code sort()}, {@code reverse()}, {@code fill()}, {@code push()}, {@code pop()},
     * {@code splice()}), and so does an element assignment ({@code x[0] = ...}), silently in
     * sloppy mode. The guest sees a bare "Message not supported." because the polyglot layer
     * discards the message of the {@link UnsupportedOperationException};
     * {@link #readOnlyProxyHint(String)} turns that into the usable advice, and a caller that
     * wants to sort works on a copy: {@code Array.from(x)}, {@code [...x]},
     * {@code x.slice().sort(cmp)} or {@code x.toSorted(cmp)}. Read-only is deliberate: the
     * elements are the Java data of the module, and a script must not change what the caller's
     * Java code or a later call sees.
     * </p>
     * @param array the Java array (e.g. {@code Object[]} or nested {@code Object[][]})
     * @return a ProxyArray with recursive element conversion
     * @see #toWritableProxyArray(List) for the reverse trade-off (writable but fixed size and
     *      string-only)
     */
    public static ProxyArray toProxyArray(Object[] array) {
        return new NestedProxyArray(Arrays.asList(array));
    }

    /**
     * Converts a Java list (possibly with nested structures) into a {@link ProxyArray}
     * that is fully traversable from JavaScript.
     * @see #toProxyArray(Object[]) for the rationale
     * @param list the Java list
     * @return a ProxyArray with recursive element conversion
     */
    public static ProxyArray toProxyArray(List<?> list) {
        return new NestedProxyArray(list);
    }

    /**
     * Converts a list of strings into a <strong>writable</strong>, fixed-size {@link ProxyArray}.
     * <p>
     * {@link #toProxyArray(Object[])} is read-only, which is right for data a script must not
     * change - but a sorting caller pays for it with a copy. Where the result is a small list of
     * scalars and sorting is a natural next step, that copy is avoidable: this proxy keeps the
     * elements in a copied {@code String[]} that it owns, so {@code sort()}, {@code reverse()}
     * and {@code fill()} work in place and an element assignment is visible to the script.
     * </p>
     * <p>
     * The size stays fixed. {@code push()}, {@code pop()} and {@code splice()} fail with an
     * index error, exactly like they would on a Java array - the interface has no message that
     * adds or removes an element of a proxy.
     * </p>
     * <p>
     * Values written back are converted to strings: a polyglot {@link Value} stored in a typed
     * {@code String[]} raises {@code ArrayStoreException: org.graalvm.polyglot.Value} (which is
     * also why {@link ProxyArray#fromArray(Object[])} is not used with a {@code String[]}). A
     * structure written into the array is not meaningful; only scalars survive as their string
     * form.
     * </p>
     * <p>
     * Use it deliberately: the copy doubles the memory of the result and detaches the view from
     * the Java data. A module that hands out a writable array should say so in its
     * {@code help()} - {@code Object.isFrozen()} is {@code true} for this proxy and for the
     * read-only one, so a caller cannot tell them apart by probing.
     * </p>
     * @param values the strings to expose, not null
     * @return a writable proxy array backed by a copy of the list
     */
    public static ProxyArray toWritableProxyArray(List<String> values) {
        return new WritableStringArray(values.toArray(new String[0]));
    }

    /**
     * Converts a string array into a <strong>writable</strong>, fixed-size {@link ProxyArray}.
     * <p>
     * The caller's array is copied, so sorting in JavaScript never reorders the Java side.
     * </p>
     * @param values the strings to expose, not null
     * @return a writable proxy array backed by a copy of the array
     * @see #toWritableProxyArray(List)
     */
    public static ProxyArray toWritableProxyArray(String[] values) {
        return new WritableStringArray(values.clone());
    }

    /**
     * Creates a JavaScript {@code Uint8Array} (ArrayBuffer-backed, unsigned 0-255)
     * from a Java byte array.
     * <p>
     * A plain Java {@code byte[]} is seen as signed (-128..127) through interop;
     * building a real typed array keeps ECMAScript {@code Uint8Array} semantics
     * (the unified byte contract of the JS tool family).
     * </p>
     * @param uint8ArrayCtor the JS {@code Uint8Array} constructor (from the bindings)
     * @param data bytes to copy (must not be null)
     * @return a JS Uint8Array value
     */
    public static Value toUint8Array(Value uint8ArrayCtor, byte[] data) {
        // Constructing a typed array requires new (Value.newInstance), not a plain call.
        Value u8 = uint8ArrayCtor.newInstance(data.length);
        for (int i = 0; i < data.length; i++) {
            u8.setArrayElement(i, data[i] & 0xFF);
        }
        return u8;
    }

    /**
     * Converts a GraalVM Value (Uint8Array or array of numbers 0-255) into a Java byte array.
     * @param value the JS value to convert
     * @return byte array (unsigned values preserved)
     * @throws IllegalArgumentException if the value is not a byte-like array
     */
    public static byte[] toByteArray(Value value) {
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException(
                    "data must not be null (pass a Uint8Array or an array of numbers 0-255)");
        }
        if (!value.hasArrayElements()) {
            throw new IllegalArgumentException("data must be an array (Uint8Array or array of numbers 0-255)");
        }
        long size = value.getArraySize();
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("data too large: " + size + " elements");
        }
        byte[] data = new byte[(int) size];
        for (int i = 0; i < data.length; i++) {
            Value el = value.getArrayElement(i);
            if (el == null || !el.isNumber()) {
                throw new IllegalArgumentException("element " + i + " of data is not a number ("
                        + describeElement(el) + ") - data must be a Uint8Array or an array of"
                        + " numbers 0-255; a nested array (a block list) is not accepted");
            }
            data[i] = (byte) (el.asInt() & 0xFF);
        }
        return data;
    }

    /**
     * Names the type of a JavaScript value the way an error message needs it: {@code "null"},
     * {@code "string"}, {@code "number"}, {@code "boolean"}, {@code "array"}, {@code "object"} or
     * {@code "value"}.
     * <p>
     * This is the shared part of the type hints every bridge writes ("option 'x' must be a number,
     * but was " + ...). What a bridge knows beyond the structure stays in the bridge: only the
     * search module knows what a {@code RegExp} or a typed array is in its API, so it names those
     * cases itself and asks here for the rest.
     * </p>
     *
     * @param value the value to describe, may be {@code null}
     * @return the type name, never {@code null}
     */
    public static String describeType(Value value) {
        if (value == null || value.isNull()) {
            return "null";
        }
        if (value.isString()) {
            return "string";
        }
        if (value.isNumber()) {
            return "number";
        }
        if (value.isBoolean()) {
            return "boolean";
        }
        if (value.hasArrayElements()) {
            return "array";
        }
        if (value.hasMembers()) {
            return "object";
        }
        return "value";
    }

    /**
     * Names what arrived where a number was expected, so the type hint says what the caller
     * actually passed instead of only blaming "element 0". Especially the nested-array case
     * (a block list) gets its own wording, because that is what callers pass when they try to
     * stream data into an API that takes one byte array.
     */
    private static String describeElement(Value el) {
        if (el == null || el.isNull()) {
            return "null element";
        }
        if (el.isString()) {
            return "a string";
        }
        if (el.hasArrayElements()) {
            return "a nested array";
        }
        if (el.isBoolean()) {
            return "a boolean";
        }
        return "a non-numeric value";
    }

    // ---------------------------------------------------------------
    // Nested ProxyObject implementation
    // ---------------------------------------------------------------

    /**
     * A ProxyObject implementation that recursively converts nested
     * Maps, Lists, and arrays so that JavaScript can traverse them.
     * <p>
     * Read-only like {@link NestedProxyArray}: {@code putMember} and {@code removeMember} are
     * rejected, so a script cannot change the Java data behind a result.
     * </p>
     */
    public static class NestedProxyObject implements ProxyObject {
        private final Map<String, Object> data;

        public NestedProxyObject(Map<String, Object> data) {
            this.data = data;
        }

        @Override
        public Object getMember(String key) {
            Object val = data.get(key);
            return convertToInterop(val);
        }

        @Override
        public Object getMemberKeys() {
            // Deliberately a ProxyArray and not a String[]/Collection: the polyglot layer wraps
            // a Java array (or collection) as a *host* object, and a sandbox whose HostAccess
            // denies array access then rejects getMemberKeys() as a whole. That breaks
            // Object.keys(), for-in and JSON.stringify() on every proxy object - which is the
            // common way an LLM inspects structured results. A ProxyArray has native interop
            // array semantics and is accepted independently of the HostAccess policy.
            return new KeyArray(data.keySet().toArray(new String[0]));
        }

        @Override
        public boolean hasMember(String key) {
            return data.containsKey(key);
        }

        @Override
        public void putMember(String key, Value value) {
            // Read-only on purpose; the message is lost on the way to the guest (the polyglot
            // layer maps it to "Message not supported."), see GraalProxies.readOnlyProxyHint().
            throw new UnsupportedOperationException("Read-only proxy");
        }

        @Override
        public boolean removeMember(String key) {
            throw new UnsupportedOperationException("Read-only proxy");
        }

        private Object convertToInterop(Object val) {
            if (val == null) {
                return null;
            }
            if (val instanceof Map<?, ?> mapVal) {
                Map<String, Object> strMap = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : mapVal.entrySet()) {
                    strMap.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                return new NestedProxyObject(strMap);
            }
            if (val instanceof List<?> listVal) {
                return new NestedProxyArray(listVal);
            }
            if (val instanceof Object[] arrVal) {
                return new NestedProxyArray(Arrays.asList(arrVal));
            }
            return val;
        }
    }

    // ---------------------------------------------------------------
    // Key list with native interop array semantics
    // ---------------------------------------------------------------

    /**
     * Immutable list of member keys used by {@link NestedProxyObject#getMemberKeys()}.
     *
     * @see NestedProxyObject#getMemberKeys() for why this is not a plain {@code String[]}
     */
    private static final class KeyArray implements ProxyArray {

        private final String[] keys;

        KeyArray(String[] keys) {
            this.keys = keys;
        }

        @Override
        public Object get(long index) {
            return index >= 0 && index < keys.length ? keys[(int) index] : null;
        }

        @Override
        public long getSize() {
            return keys.length;
        }

        @Override
        public void set(long index, Value value) {
            throw new UnsupportedOperationException("Read-only key list");
        }
    }

    // ---------------------------------------------------------------
    // Writable string array (fixed size)
    // ---------------------------------------------------------------

    /**
     * A {@link ProxyArray} over a {@code String[]} the proxy owns, accepting writes.
     *
     * @see GraalProxies#toWritableProxyArray(List)
     */
    private static final class WritableStringArray implements ProxyArray {

        private final String[] data;

        WritableStringArray(String[] data) {
            this.data = data;
        }

        @Override
        public Object get(long index) {
            return index >= 0 && index < data.length ? data[(int) index] : null;
        }

        @Override
        public long getSize() {
            return data.length;
        }

        @Override
        public void set(long index, Value value) {
            if (index < 0 || index >= data.length) {
                // A Java index error reaches the guest as "Invalid array index N", which explains
                // a push() attempt; an UnsupportedOperationException would only say "Message not
                // supported." (see readOnlyProxyHint).
                throw new ArrayIndexOutOfBoundsException(
                        "index " + index + " out of bounds, size " + data.length);
            }
            data[(int) index] = toStringValue(value);
        }

        /**
         * Converts a value written back from JavaScript into the array's element type.
         * Scalars keep their text form; {@code null} stays {@code null}.
         */
        private static String toStringValue(Value value) {
            if (value == null || value.isNull()) {
                return null;
            }
            Object converted = fromValue(value);
            return converted != null ? String.valueOf(converted) : null;
        }
    }

    // ---------------------------------------------------------------
    // Nested ProxyArray implementation
    // ---------------------------------------------------------------

    /**
     * A ProxyArray implementation for recursive, <strong>read-only</strong> JS array access.
     * <p>
     * Reads convert nested structures on access (see {@link #get(long)}); writes are rejected on
     * purpose, so that a script cannot change the Java data behind a result. The rejection
     * message does not survive the polyglot layer: an {@link UnsupportedOperationException} from
     * an interop message becomes an {@code UnsupportedMessageException} and the guest only sees
     * "Message not supported." - {@link GraalProxies#readOnlyProxyHint(String)} is what turns
     * that back into advice.
     * </p>
     */
    public static class NestedProxyArray implements ProxyArray {
        private final List<Object> data;

        @SuppressWarnings("unchecked")
        public NestedProxyArray(List<?> data) {
            this.data = (List<Object>) data;
        }

        @Override
        public Object get(long index) {
            if (index < 0 || index >= data.size()) {
                return null;
            }
            Object val = data.get((int) index);
            // Recursively convert nested structures
            if (val instanceof Map<?, ?> mapVal) {
                Map<String, Object> strMap = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : mapVal.entrySet()) {
                    strMap.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                return new NestedProxyObject(strMap);
            }
            if (val instanceof List<?> listVal) {
                return new NestedProxyArray(listVal);
            }
            if (val instanceof Object[] arrVal) {
                return new NestedProxyArray(Arrays.asList(arrVal));
            }
            return val;
        }

        @Override
        public long getSize() {
            return data.size();
        }

        @Override
        public void set(long index, Value value) {
            // Read-only on purpose (see the class comment). A message written here would be lost:
            // the polyglot layer turns this exception into an UnsupportedMessageException, so the
            // guest only reads "Message not supported." The copy recipes are added by the
            // JavaScript tool through GraalProxies.readOnlyProxyHint().
            throw new UnsupportedOperationException("Read-only proxy");
        }
    }

    // ---------------------------------------------------------------
    // "Read-only proxy" hint
    // ---------------------------------------------------------------

    /**
     * Matches the polyglot failure shape of a rejected write on a proxy: the message names the
     * failed interop message, the proxy object and ends with the generic
     * "Message not supported." - for example
     * {@code writeArrayElement on com.example.Proxies$NestedProxyArray@1a2b failed due to:
     * Message not supported.}
     */
    private static final Pattern READ_ONLY_PROXY = Pattern.compile(
            "(writeArrayElement|removeArrayElement|writeMember|removeMember|putMember|splice"
                    + "|insert)\\b[^\\n]{0,300}?Message not supported");

    /**
     * Builds the hint for a rejected write on a read-only proxy (a result array or object of a
     * module), or "" when the message is something else.
     * <p>
     * The polyglot layer discards the message of the {@link UnsupportedOperationException} that
     * {@link NestedProxyArray#set(long, Value)} and
     * {@link NestedProxyObject#putMember(String, Value)} throw, so a script that sorts a result
     * only reads "Message not supported." - which names neither the cause nor a way out. This is
     * the way out: work on a copy.
     * </p>
     * @param message the (polyglot) exception message to inspect, may be null
     * @return the hint text (a sentence, no "Hint:" prefix and no newline), or "" if the message
     *         does not describe a rejected write on a proxy
     */
    public static String readOnlyProxyHint(String message) {
        if (message == null || !READ_ONLY_PROXY.matcher(message).find()) {
            return "";
        }
        return "the value is read-only (a proxy of the Java data behind the module call,"
                + " Object.isFrozen() is true): reading, map(), filter(), join(), slice(),"
                + " JSON.stringify() and Array.from() work, but sort(), reverse(), fill(),"
                + " push(), pop(), splice() and element/member assignment cannot change it -"
                + " work on a copy: Array.from(x), [...x], x.slice().sort(cmp) or"
                + " x.toSorted(cmp).";
    }

    // ---------------------------------------------------------------
    // "Unknown identifier" hints (did you mean)
    // ---------------------------------------------------------------

    /** Matches the "Unknown identifier: x" part of a polyglot member-access failure. */
    private static final Pattern UNKNOWN_IDENTIFIER =
            Pattern.compile("Unknown identifier: ([A-Za-z_$][\\w$]*)");

    /** Closer hints for members that are near misses of a different, real member. */
    private static final Map<String, String> MEMBER_HINTS = Map.of(
            "fs.readBytes", "a single read is capped at 1 MiB - pass offset and length or use"
                    + " fs.createBlockReader for a whole stream");

    // ---------------------------------------------------------------
    // Module namespaces that know their own name
    // ---------------------------------------------------------------

    /**
     * Curated advice for member names that are semantically - but not lexically - close to a real
     * member: module name -> unknown member name -> what to use instead.
     * <p>
     * The edit-distance hint of {@link #unknownIdentifierHint} cannot cover these names, and it
     * cannot cover them well even if it saw them: it searches the members of <em>every</em> wired
     * module, so a caller who wrote {@code fs.list("src")} was offered {@code m2.list} and
     * {@code image.line} but never {@code fs.readdir}. The advice here is attached to the module
     * proxy itself ({@link #moduleNamespace}), so the answer is scoped to the module that was
     * accessed and can name the right function.
     * </p>
     * <p>
     * Keep it short and only add a name when the advice is unambiguously right - a curated name
     * suppresses the distance-based candidates for that name.
     * </p>
     */
    private static final Map<String, Map<String, String>> MODULE_MEMBER_ADVICE = Map.of(
            "fs", Map.of(
                    "ls", "fs.readdir(path) lists the entry NAMES of a directory,"
                            + " fs.listFiles(path) lists the entries as paths relative to the base",
                    "dir", "fs.readdir(path) lists the entry NAMES of a directory,"
                            + " fs.listFiles(path) lists the entries as paths relative to the base",
                    "rmdir", "fs.rm(path) removes a directory and its content",
                    "move", "fs.rename(oldPath, newPath) moves or renames a file or directory"),
            "archive", Map.of(
                    "list", "archive.zipEntries(path) lists the entries of a ZIP,"
                            + " archive.tarEntries(pathOrBytes) lists those of a tar"
                            + " (a .tar.gz/.tgz needs no gunzip step)",
                    "entries", "archive.zipEntries(path) lists the entries of a ZIP,"
                            + " archive.tarEntries(pathOrBytes) lists those of a tar",
                    "zip", "archive.zipEntries(path) lists the entries, archive.zipEntry(path, name)"
                            + " reads one, archive.zipCreate/zipEntryWrite/zipEntryDelete write",
                    "unzip", "archive.zipEntry(path, name) returns one entry as bytes;"
                            + " fs.writeBytes(path, data) persists it",
                    "tar", "archive.tarEntries(pathOrBytes) lists the entries,"
                            + " archive.tarEntry(pathOrBytes, name) reads one"
                            + " (a .tar.gz/.tgz needs no gunzip step)",
                    "compress", "archive.gzip(data) or archive.deflate(data) compress bytes"),
            "poi", Map.of(
                    "setStyle", "one attribute per call: poi.setCellBold, poi.setCellItalic,"
                            + " poi.setCellFontSize, poi.setCellFontName, poi.setCellFontColor,"
                            + " poi.setCellBackgroundColor, poi.setCellDataFormat",
                    "getStyle", "poi.getCellStyle(sh, row, col) reads the style of a cell",
                    "copyStyle", "read the source with poi.getCellStyle and set the attributes with"
                            + " the poi.setCell* functions - there is no bulk style copy"),
            "search", Map.of(
                    "list", "search.files(pattern, target) lists the files whose CONTENT matches,"
                            + " search.grep(pattern, target) prints the matching lines"));

    /**
     * Returns the curated advice for a member access on one module, or "" when the name is not
     * curated.
     *
     * @param module module namespace, e.g. {@code "fs"}
     * @param member the member name the caller used, e.g. {@code "list"}
     * @return the advice sentence (no trailing period), or "" if there is none
     */
    public static String memberAdvice(String module, String member) {
        Map<String, String> advice = MODULE_MEMBER_ADVICE.get(module);
        return advice == null ? "" : advice.getOrDefault(member, "");
    }

    /**
     * Wraps a module namespace in a {@link ProxyObject} that carries the module name.
     * <p>
     * The polyglot layer answers a failed member access with a bare
     * "Unknown identifier: list" and does not say which module was accessed, so the tool-level
     * hint can only guess. This wrapper closes that gap where the information still exists: on
     * the module's own proxy. A member that the wrapped namespace does not have but that is
     * curated in {@link #MODULE_MEMBER_ADVICE} is reported as an error that names the module and
     * the function meant instead; everything else is delegated unchanged (an unknown member
     * still ends in the engine's "Unknown identifier" and the distance-based hint).
     * </p>
     * @param module   module namespace, e.g. {@code "fs"}
     * @param delegate the namespace proxy the module's bridge wired into the bindings
     * @return a proxy object with the same members that knows its module name
     */
    public static ProxyObject moduleNamespace(String module, Value delegate) {
        return new ModuleNamespace(module, delegate);
    }

    /**
     * A module namespace proxy that forwards everything to the bridge's proxy and answers a
     * curated wrong member name with advice instead of a bare "unknown identifier".
     *
     * @see GraalProxies#moduleNamespace(String, Value)
     */
    private static final class ModuleNamespace implements ProxyObject {

        /** Module namespace, e.g. {@code "fs"}. */
        private final String module;

        /** The namespace the module's bridge created. */
        private final Value delegate;

        ModuleNamespace(String module, Value delegate) {
            this.module = module;
            this.delegate = delegate;
        }

        @Override
        public Object getMember(String key) {
            if (delegate.hasMember(key)) {
                return delegate.getMember(key);
            }
            String advice = memberAdvice(module, key);
            if (!advice.isEmpty()) {
                // A user-facing error with the code of an unknown identifier: the name does not
                // exist, and that is what a caller should branch on.
                throw new JsUserRuntimeException(JsErrorCode.JS_UNKNOWN_IDENTIFIER,
                        module + "." + key + " does not exist: " + advice
                                + " (see " + module + ".help()).");
            }
            // Not our business: a null member is exactly what the wrapped proxy returns, and the
            // engine turns that into "Unknown identifier: key" plus the distance-based hint.
            return null;
        }

        @Override
        public Object getMemberKeys() {
            // Value.getMemberKeys() is a Set<String>, and a ProxyObject must answer with an array
            // of Strings: the polyglot layer rejects a Set ("must return an array of member key
            // Strings"), and a String[]/List would need allowArrayAccess/allowListAccess, which
            // this sandbox denies - see NestedProxyObject.getMemberKeys(). So one ProxyArray, as
            // everywhere else, and Object.keys(fs) keeps working.
            return toWritableProxyArray(new ArrayList<>(delegate.getMemberKeys()));
        }

        @Override
        public boolean hasMember(String key) {
            return delegate.hasMember(key) || !memberAdvice(module, key).isEmpty();
        }

        @Override
        public void putMember(String key, Value value) {
            delegate.putMember(key, value);
        }

        @Override
        public boolean removeMember(String key) {
            return delegate.removeMember(key);
        }

        @Override
        public String toString() {
            return module;
        }
    }

    /**
     * Builds a "Did you mean ...?" hint for an {@code Unknown identifier: x} failure, searched
     * over the member names of the wired sandbox modules (module name -> member names).
     * <p>
     * The polyglot layer answers a failed member access on a module proxy with a bare
     * "Unknown identifier: read" - it names neither the module nor the close matches. The hint
     * adds both, with qualified candidates ("fs.readFile"), because the exception does not say
     * which object the failed access belonged to. A candidate matches when its edit distance to
     * the unknown name is at most 2 or when one is a prefix of the other (at least 3 characters),
     * so {@code read} finds {@code readFile}/{@code readLines}/{@code readBytes}.
     * </p>
     * @param message the (polyglot) exception message to inspect, may be null
     * @param moduleMembers member names of the wired modules, module name -> member names
     * @return the hint, or "" if the message does not name an unknown identifier or no module
     *         member is close enough
     */
    public static String unknownIdentifierHint(String message,
                                               Map<String, List<String>> moduleMembers) {
        if (message == null || moduleMembers == null) {
            return "";
        }
        Matcher m = UNKNOWN_IDENTIFIER.matcher(message);
        if (!m.find()) {
            return "";
        }
        String name = m.group(1);
        List<String> qualified = new ArrayList<>();
        List<Integer> distances = new ArrayList<>();
        List<String> modules = new ArrayList<>();
        for (Map.Entry<String, List<String>> module : moduleMembers.entrySet()) {
            for (String member : module.getValue()) {
                int distance = editDistance(name, member);
                boolean near = distance <= 2
                        || (member.startsWith(name) && name.length() >= 3)
                        || (name.startsWith(member) && member.length() >= 3);
                if (near) {
                    qualified.add(module.getKey() + "." + member);
                    distances.add(distance);
                    modules.add(module.getKey());
                }
            }
        }
        if (qualified.isEmpty()) {
            return "";
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < qualified.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.<Integer>comparingInt(distances::get).thenComparing(qualified::get));

        StringBuilder sb = new StringBuilder("Did you mean ");
        Set<String> helpModules = new TreeSet<>();
        for (int i = 0; i < order.size() && i < 4; i++) {
            int idx = order.get(i);
            if (i > 0) {
                sb.append(i == Math.min(4, order.size()) - 1 ? " or " : ", ");
            }
            String candidate = qualified.get(idx);
            sb.append('\'').append(candidate).append('\'');
            String hint = MEMBER_HINTS.get(candidate);
            if (hint != null) {
                sb.append(" (").append(hint).append(')');
            }
            if (moduleMembers.getOrDefault(modules.get(idx), List.of()).contains("help")) {
                helpModules.add(modules.get(idx));
            }
        }
        sb.append('?');
        for (String helpModule : helpModules) {
            sb.append(" See ").append(helpModule).append(".help().");
        }
        return sb.toString();
    }

    /** Levenshtein edit distance of two names, for the did-you-mean suggestions. */
    public static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] curr = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            curr[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int substitution = prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                curr[j] = Math.min(substitution, Math.min(prev[j] + 1, curr[j - 1] + 1));
            }
            int[] swap = prev;
            prev = curr;
            curr = swap;
        }
        return prev[b.length()];
    }
}
