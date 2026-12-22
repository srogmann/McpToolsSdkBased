package org.rogmann.mcp2sdk.js;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;
import org.rogmann.mcp2sdk.rag.RagTextSearch;

/**
 * Bridge between GraalVM JavaScript and {@link JsRag}.
 * <p>
 * Binds the namespace {@code rag}: semantic search in the RAG sources registered on
 * the server. The sandbox itself never opens a connection; the module calls the
 * embedding endpoint and the source texts the server is configured for - the same
 * rule as the {@code image} module's vision calls.
 * </p>
 * <p>
 * The module is bound per call and answers {@code rag.help()} and {@code rag.indexHelp()}.
 * It stays cheap: no source is loaded until the first {@code rag.search()}.
 * </p>
 */
public class JsRagBridge implements JsModuleInterface {

    /** System property that switches the module off. */
    public static final String PROP_ENABLED = "mcp.rag.enabled";

    /**
     * Depth up to which a caller's structure is converted ({@code docs[0].metadata} is
     * depth 2). A deeper structure is a misunderstanding of the API, not a corpus.
     */
    private static final int MAX_NESTING = 4;

    @Override
    public String getNamespace() {
        return "rag";
    }

    @Override
    public String getSummary() {
        return "`rag.help()` explains semantic search in the RAG sources of this server"
                + " (query embedding, top-n hits per topic or source) and `rag.find()` the"
                + " lexical search in their chunk texts; `rag.indexHelp()` explains building"
                + " a JSONL source and making it searchable (documents in, chunks with vectors"
                + " out, registerSource, registryAdd)";
    }

    @Override
    public String getHelpTip() {
        return "rag.help() (semantic search, lexical find, RAG sources), rag.indexHelp()"
                + " (building a JSONL source, registering a source)";
    }

    @Override
    public boolean isEnabled() {
        return Boolean.parseBoolean(System.getProperty(PROP_ENABLED, "true"));
    }

    @Override
    public AutoCloseable wireApi(Value jsBindings) {
        jsBindings.putMember("rag", createRagNamespace(
                JsSearchBridge.RegExpSupport.create(jsBindings.getContext())));
        return null;
    }

    /**
     * Creates the {@code rag} namespace object for a JavaScript context.
     *
     * @return the ProxyObject with the rag methods
     */
    public static ProxyObject createRagNamespace() {
        return createRagNamespace(JsSearchBridge.RegExpSupport.create(null));
    }

    /**
     * Creates the {@code rag} namespace object for a JavaScript context.
     *
     * @param regexps the context's RegExp helpers - {@code rag.find()} takes a JavaScript
     *                {@code RegExp} or a pattern string, so the pattern is compiled where
     *                ECMAScript semantics live (the same seam as the {@code search} module)
     * @return the ProxyObject with the rag methods
     */
    public static ProxyObject createRagNamespace(JsSearchBridge.RegExpSupport regexps) {
        final JsSearchBridge.RegExpSupport re = regexps != null
                ? regexps : JsSearchBridge.RegExpSupport.create(null);
        Map<String, Object> methods = new HashMap<>();

        methods.put("help", (ProxyExecutable) args -> JsRag.help());
        methods.put("sources", (ProxyExecutable) args ->
                GraalProxies.toProxyArray(JsRag.sources()));
        methods.put("topics", (ProxyExecutable) args ->
                // Writable, fixed-size: the topic names are a short string list a caller sorts.
                GraalProxies.toWritableProxyArray(JsRag.topics()));
        methods.put("status", (ProxyExecutable) args ->
                GraalProxies.toProxyObject(JsRag.status()));

        // search(query[, options])
        methods.put("search", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException(
                        "Usage: rag.search(query[, options]) - see rag.help()");
            }
            Map<String, Object> options = optionMap(args, 1);
            return GraalProxies.toProxyObject(JsRag.search(args[0].asString(), options));
        });

        // find(pattern[, options]) - the lexical counterpart of search
        methods.put("find", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException("Usage: rag.find(pattern[, options]) -"
                        + " pattern: a string or a RegExp; options: {topic, source, n,"
                        + " snippetChars, withText} (see rag.help())");
            }
            Map<String, Object> options = optionMap(args, 1);
            return GraalProxies.toProxyObject(
                    JsRag.find(toTextMatcher(re, args[0], options), options));
        });

        // ---- indexing: documents in, JSONL out (see rag.indexHelp()) ----

        methods.put("indexHelp", (ProxyExecutable) args -> JsRag.indexHelp());
        methods.put("indexOptions", (ProxyExecutable) args ->
                GraalProxies.toProxyObject(JsRag.indexOptions()));

        methods.put("indexPlan", (ProxyExecutable) args -> {
            requireObjectArray(args, "rag.indexPlan(docs[, options])", "docs");
            return GraalProxies.toProxyObject(JsRag.indexPlan(
                    objectList(args[0], "docs"), structuredOptionMap(args, 1)));
        });

        methods.put("indexEmbed", (ProxyExecutable) args -> {
            requireObjectArray(args, "rag.indexEmbed(docs[, options])", "docs");
            return GraalProxies.toProxyObject(JsRag.indexEmbed(
                    objectList(args[0], "docs"), structuredOptionMap(args, 1)));
        });

        methods.put("indexJsonl", (ProxyExecutable) args -> {
            requireObjectArray(args, "rag.indexJsonl(chunks[, options])", "chunks");
            return GraalProxies.toProxyObject(JsRag.indexJsonl(
                    objectList(args[0], "chunks"), structuredOptionMap(args, 1)));
        });

        // ---- sources at runtime and the registry file ----

        methods.put("registerSource", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()
                    || !args[0].isString()) {
                throw new IllegalArgumentException("Usage: rag.registerSource(path[, options]) -"
                        + " options: {topic, name, description, model, replace}");
            }
            return GraalProxies.toProxyObject(
                    JsRag.registerSource(args[0].asString(), structuredOptionMap(args, 1)));
        });

        methods.put("unregisterSource", (ProxyExecutable) args ->
                GraalProxies.toProxyObject(JsRag.unregisterSource(structuredOptionMap(args, 0))));

        methods.put("registryStatus", (ProxyExecutable) args ->
                GraalProxies.toProxyObject(JsRag.registryStatus()));

        methods.put("registryAdd", (ProxyExecutable) args ->
                GraalProxies.toProxyObject(JsRag.registryAdd(structuredOptionMap(args, 0))));

        methods.put("registryRemove", (ProxyExecutable) args ->
                GraalProxies.toProxyObject(JsRag.registryRemove(structuredOptionMap(args, 0))));

        return ProxyObject.fromMap(methods);
    }

    /**
     * Compiles the pattern of {@code rag.find()} into a matcher over chunk texts.
     * <p>
     * A RegExp keeps its own flags (they say what the caller meant); a string pattern is
     * compiled with the {@code flags} option plus {@code i} when
     * {@code caseInsensitive} is not {@code false} - a keyword search in prose should find
     * "Bildschirmschoner" for "bildschirmschoner" unless the caller says otherwise. The
     * stateful flags are normalised for the scan: {@code g} is added (the engine walks the
     * text match by match) and {@code y} is dropped (a sticky match would only look at the
     * scan position, not find anything after it).
     * </p>
     *
     * @param regexps the context's RegExp helpers
     * @param pattern the JS pattern value (string or RegExp)
     * @param options the options of the call (their {@code flags}/{@code caseInsensitive})
     * @return the matcher
     * @throws IllegalArgumentException if the pattern is neither a string nor a RegExp
     */
    static RagTextSearch.TextMatcher toTextMatcher(JsSearchBridge.RegExpSupport regexps,
                                                   Value pattern, Map<String, Object> options) {
        String source;
        String flags;
        if (regexps.isRegExp(pattern)) {
            source = memberAsString(pattern, "source");
            flags = memberAsString(pattern, "flags");
        } else if (pattern.isString()) {
            source = pattern.asString();
            flags = optionString(options, "flags");
            if (source.isEmpty()) {
                throw new IllegalArgumentException("rag.find: the pattern must not be empty -"
                        + " a keyword or a regular expression is required");
            }
        } else {
            throw new IllegalArgumentException("rag.find: the pattern must be a string or a"
                    + " RegExp, but was " + GraalProxies.describeType(pattern)
                    + " (see rag.help())");
        }
        boolean caseInsensitive = !Boolean.FALSE.equals(options.get("caseInsensitive"));
        return new GuestChunkMatcher(regexps.create(source,
                scanFlags(flags, caseInsensitive)));
    }

    /**
     * Normalises the flags of a scanning pattern: {@code g} added, {@code y} dropped,
     * {@code i} added for a case-insensitive string pattern.
     *
     * @param flags           the flags the caller gave (may be empty)
     * @param caseInsensitive whether the {@code caseInsensitive} option is on
     * @return the flags of the compiled expression
     */
    private static String scanFlags(String flags, boolean caseInsensitive) {
        StringBuilder sb = new StringBuilder(flags.length() + 2);
        boolean hasIgnoreCase = false;
        for (int i = 0; i < flags.length(); i++) {
            char c = flags.charAt(i);
            if (c == 'g' || c == 'y') {
                continue;
            }
            if (c == 'i') {
                hasIgnoreCase = true;
            }
            sb.append(c);
        }
        sb.append('g');
        if (caseInsensitive && !hasIgnoreCase) {
            sb.append('i');
        }
        return sb.toString();
    }

    /**
     * Reads a string option (an absent or blank option is the empty string).
     *
     * @param options the options
     * @param key     the key
     * @return the trimmed value
     */
    private static String optionString(Map<String, Object> options, String key) {
        Object value = options.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    /**
     * Reads a string member of a JS object ({@code RegExp.source} / {@code RegExp.flags}).
     *
     * @param value  the object
     * @param member the member name
     * @return the string, or the empty string if the member is absent or not a string
     */
    private static String memberAsString(Value value, String member) {
        try {
            Value m = value.getMember(member);
            return m != null && m.isString() ? m.asString() : "";
        } catch (RuntimeException e) {
            return "";
        }
    }

    /**
     * Span matcher over chunk texts, backed by a real JavaScript {@code RegExp} of the
     * calling context.
     * <p>
     * {@code lastIndex} is set before every {@code exec}, so the scan of one chunk is
     * stateless and a match is reported exactly where ECMAScript puts it: the start is
     * {@code result.index} and the length is the length of {@code result[0]} (deliberately
     * not {@code result.indices}, see {@link JsSearchBridge} for the measurement behind
     * that decision).
     * </p>
     */
    private static final class GuestChunkMatcher implements RagTextSearch.TextMatcher {

        /** The compiled guest RegExp. */
        private final Value regex;

        /**
         * Creates the matcher.
         *
         * @param regex the compiled RegExp (must carry {@code g})
         */
        GuestChunkMatcher(Value regex) {
            this.regex = regex;
        }

        @Override
        public RagTextSearch.Span find(String text, int from) {
            Value result;
            try {
                regex.putMember("lastIndex", from);
                result = regex.invokeMember("exec", text);
            } catch (PolyglotException e) {
                throw new JsUserRuntimeException("The regular expression failed at offset "
                        + from + " of a " + text.length() + "-character chunk: "
                        + e.getMessage(), e);
            }
            if (result == null || result.isNull()) {
                return null;
            }
            try {
                long start = result.getMember("index").asLong();
                if (start < 0) {
                    return null;
                }
                Value whole = result.getArrayElement(0);
                String matched = whole != null && whole.isString() ? whole.asString() : "";
                if (start > Integer.MAX_VALUE || matched.length() > Integer.MAX_VALUE) {
                    throw new JsUserRuntimeException("A match at offset " + start
                            + " is too far into the chunk to report");
                }
                return new RagTextSearch.Span((int) start, (int) (start + matched.length()));
            } catch (JsUserRuntimeException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new JsUserRuntimeException("Could not read the match of the regular"
                        + " expression: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Checks that the first argument is an array of objects.
     *
     * @param args  the call arguments
     * @param usage the usage line for the message
     * @param what  name of the parameter, for the message
     */
    private static void requireObjectArray(Value[] args, String usage, String what) {        if (args == null || args.length < 1 || args[0] == null || args[0].isNull()
                || !args[0].hasArrayElements()) {
            throw new IllegalArgumentException("Usage: " + usage + " - '" + what
                    + "' must be an array of objects (see rag.indexHelp())");
        }
    }

    /**
     * Converts an array of objects into a list of maps; every member keeps its JS type
     * (string, boolean, whole number, decimal number), nested objects and arrays become maps
     * and lists.
     *
     * @param value the array
     * @param what  name of the parameter, for the messages
     * @return the elements as maps
     */
    private static List<Map<String, Object>> objectList(Value value, String what) {
        long size = value.getArraySize();
        if (size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(what + ": the array is too large");
        }
        List<Map<String, Object>> list = new ArrayList<>((int) size);
        for (long i = 0; i < size; i++) {
            Value element = value.getArrayElement(i);
            String where = what + "[" + i + "]";
            if (element == null || element.isNull() || !element.hasMembers()) {
                throw new IllegalArgumentException(where + " must be an object, but was "
                        + GraalProxies.describeType(element));
            }
            list.add(objectMap(element, where, 0));
        }
        return list;
    }

    /**
     * Converts an object into a map, converting every member recursively.
     *
     * @param value the object
     * @param where description of the place, for the error message
     * @param depth the current nesting depth
     * @return the members as a map, in the order of the object
     */
    private static Map<String, Object> objectMap(Value value, String where, int depth) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (String key : value.getMemberKeys()) {
            map.put(key, toJavaObject(value.getMember(key), where + "." + key, depth + 1));
        }
        return map;
    }

    /**
     * Converts an options object that may carry structures (the {@code metadata} of an index
     * call is an object), in contrast to {@link #optionMap} of the search, which accepts
     * scalars only.
     *
     * @param args  the call arguments
     * @param index the index of the options object
     * @return the options, empty when the argument is absent
     */
    private static Map<String, Object> structuredOptionMap(Value[] args, int index) {
        if (args.length <= index || args[index] == null || args[index].isNull()) {
            return Map.of();
        }
        Value obj = args[index];
        if (!obj.hasMembers()) {
            throw new IllegalArgumentException("options must be an object (see rag.indexHelp())");
        }
        Map<String, Object> map = new LinkedHashMap<>();
        for (String key : obj.getMemberKeys()) {
            Value member = obj.getMember(key);
            if (member == null || member.isNull()) {
                continue;
            }
            map.put(key, toJavaObject(member, "option '" + key + "'", 0));
        }
        return map;
    }

    /**
     * Converts a GraalVM value into plain Java data.
     *
     * @param value the value
     * @param where description of the place, for the error message
     * @param depth the current nesting depth
     * @return the Java value ({@code null}, String, Boolean, Integer, Long, Double, List, Map)
     */
    private static Object toJavaObject(Value value, String where, int depth) {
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
        if (value.hasArrayElements()) {
            long size = value.getArraySize();
            if (size > Integer.MAX_VALUE) {
                throw new IllegalArgumentException(where + ": the array is too large");
            }
            List<Object> list = new ArrayList<>((int) size);
            for (long i = 0; i < size; i++) {
                list.add(toJavaObject(value.getArrayElement(i), where + "[" + i + "]", depth + 1));
            }
            return list;
        }
        if (value.hasMembers()) {
            if (depth >= MAX_NESTING) {
                throw new IllegalArgumentException(where + ": structures are accepted up to "
                        + MAX_NESTING + " levels - metadata is a flat object of scalars (see"
                        + " rag.indexHelp())");
            }
            return objectMap(value, where, depth);
        }
        throw new IllegalArgumentException(where + " must be a string, number, boolean, array or"
                + " object, but was " + GraalProxies.describeType(value));
    }

    /**
     * Converts the option object at {@code index} into a Java map; absent means empty.
     *
     * @param args  the call arguments
     * @param index the index of the options object
     * @return the options
     */
    private static Map<String, Object> optionMap(Value[] args, int index) {
        if (args.length <= index || args[index] == null || args[index].isNull()) {
            return Map.of();
        }
        Value obj = args[index];
        if (!obj.hasMembers()) {
            throw new IllegalArgumentException("options must be an object (see rag.help())");
        }
        Map<String, Object> map = new HashMap<>();
        for (String key : obj.getMemberKeys()) {
            Value value = obj.getMember(key);
            if (value == null || value.isNull()) {
                continue;
            } else if (value.isBoolean()) {
                map.put(key, value.asBoolean());
            } else if (value.isNumber()) {
                map.put(key, value.asDouble());
            } else if (value.isString()) {
                map.put(key, value.asString());
            } else {
                throw new IllegalArgumentException("Option '" + key
                        + "' must be a string, number or boolean (see rag.help())");
            }
        }
        return map;
    }
}
