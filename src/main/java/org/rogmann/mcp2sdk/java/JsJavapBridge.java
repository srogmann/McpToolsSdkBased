package org.rogmann.mcp2sdk.java;

import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;
import org.rogmann.mcp2sdk.js.GraalProxies;
import org.rogmann.mcp2sdk.js.JsModuleInterface;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Bridge between GraalVM JavaScript and {@link JsJavap}.
 * <p>
 * Creates a {@link ProxyObject} namespace {@code "javap"} exposing Java class-file disassembly
 * for the JavaScript sandbox. The source data is either a file path (string), class bytes
 * (Uint8Array / array of numbers 0-255) or an archive <em>display path</em> that addresses a class
 * inside one or more archives ({@code app.ear#admin.war#WEB-INF/lib/x.jar#com/example/Foo.class});
 * all variants are handled like in {@code crypto.*} / {@code archive.*}.*}.
 * {@code classes(source[, options])} lists the compiled classes of an archive so that a caller can
 * pick a class without unpacking anything.
 * </p>
 *
 * <h3>Usage in JavaScript</h3>
 * <pre>{@code
 * var r = javap.disassemble("classes/Foo.class", "bytecode", "Foo.bytecode.txt");
 * var r2 = javap.disassemble(classBytes, "structure", "Foo.structure.txt");
 * var r3 = javap.disassemble(classBytes, null, "Foo.default.txt");   // default: bytecode
 * var r4 = javap.disassemble("app.zip#BOOT-INF/lib/x.jar#com/example/Util.class",
 *                            "bytecode", "Util.bytecode.txt");       // embedded, nothing unpacked
 * var found = javap.classes("app.zip#BOOT-INF/lib/x.jar", { contains: "Controller" });
 * }</pre>
 *
 * <p>
 * Next to {@code disassemble} and {@code classes} the namespace holds the constant-pool reader,
 * which needs no JDK tool at all: {@code pool(source)} for one class, {@code scan(sources)} for an
 * archive (or several, optionally descending into embedded jars) and {@code references(source,
 * {to, kind})} for the reverse question "who references this class/member/string". The parser lives
 * in {@code org.rogmann.mcp2sdk.java}; see {@code docs/js/javap.md}.
 * </p>
 */
public class JsJavapBridge implements JsModuleInterface {

    /** The shape of an index handle ({@code javap:12}). */
    private static final Pattern HANDLE = Pattern.compile("javap:\\d+");

    public JsJavapBridge() {
        // Utility class
    }

    @Override
    public String getNamespace() {
        return "javap";
    }

    @Override
    public String getSummary() {
        return "`javap.help()` explains Java bytecode disassembly (also of classes inside"
                + " embedded archives, without unpacking), the constant-pool reader"
                + " (`pool`, `scan`, `references`) that needs no JDK tool, and the index cache"
                + " (`open`, `rows`, `aggregates`, `hierarchy`, `references` on a handle) that"
                + " makes several questions about the same big jar cheap";
    }

    @Override
    public String getHelpTip() {
        return "javap.help() (bytecode disassembly, constant pool, scans over jars/ears, cached"
                + " indexes: open/rows/aggregates/references/hierarchy; sources like"
                + " 'a.jar#b.jar#pkg/C.class')";
    }

    @Override
    public AutoCloseable wireApi(Value jsBindings) {
        jsBindings.putMember("javap", createJavapNamespace());
        // An index that exceeds the cache budget is kept for this call only (JavapCache): drop the
        // ones that were not retained when the script is done.
        return () -> {
            JsJavap.releaseTransientIndexes();
        };
    }

    /**
     * Creates a ProxyObject representing the javap namespace for JavaScript.
     * The returned object can be bound to a JavaScript context as {@code "javap"}.
     *
     * @return ProxyObject with javap methods
     */
    public static ProxyObject createJavapNamespace() {
        Map<String, Object> methods = new HashMap<>();

        methods.put("disassemble", (ProxyExecutable) args -> {
            // Overloads: disassemble(source, outputPath) and disassemble(source, command, outputPath)
            if (args == null || args.length < 2) {
                throw new IllegalArgumentException(
                        "Usage: javap.disassemble(source, [command,] outputPath)");
            }
            Value source = args[0];
            String command;
            String outputPath;
            if (args.length == 2) {
                command = null;
                outputPath = args[1].asString();
            } else {
                command = (args[1] == null || args[1].isNull()) ? null : args[1].asString();
                outputPath = args[2].asString();
            }
            Map<String, Object> result;
            if (source.isString()) {
                result = JsJavap.disassemble(source.asString(), command, outputPath);
            } else {
                result = JsJavap.disassemble(GraalProxies.toByteArray(source), command, outputPath);
            }
            return GraalProxies.toProxyObject(result);
        });

        methods.put("pool", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException("Usage: javap.pool(source[, options]) for one"
                        + " class, or javap.pool(handle, className[, options]) for a class of an"
                        + " index - source is a .class path, class bytes, or a display path like"
                        + " 'app.jar#com/example/Foo.class'");
            }
            // The index form is recognized by its second argument, a class name (the source form
            // takes an options object there).
            String handle = args.length >= 2 && args[1] != null && !args[1].isNull()
                    && args[1].isString() ? handleOrNull(args[0]) : null;
            if (handle != null) {
                Map<String, Object> indexOptions = optionMap(args, 2);
                return GraalProxies.toProxyObject(
                        JsJavap.pool(handle, args[1].asString(), indexOptions));
            }
            Map<String, Object> options = optionMap(args, 1);
            Value source = args[0];
            Map<String, Object> result = source.isString()
                    ? JsJavap.pool(source.asString(), options)
                    : JsJavap.pool(GraalProxies.toByteArray(source), options);
            return GraalProxies.toProxyObject(result);
        });

        methods.put("scan", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException("Usage: javap.scan(sources[, options]) - sources is"
                        + " a path, class or archive bytes, or an array of those (see javap.help())");
            }
            Map<String, Object> options = optionMap(args, 1);
            Map<String, Object> result = JsJavap.scan(sourceList(args[0]), options);
            return GraalProxies.toProxyObject(result);
        });

        methods.put("references", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException("Usage: javap.references(source, {to, kind}[,"
                        + " options]) or javap.references(handle, {to, kind}) - source is a path or"
                        + " archive bytes, handle is what javap.open returned (see javap.help())");
            }
            Map<String, Object> options = optionMap(args, 1);
            String handle = handleOrNull(args[0]);
            if (handle != null) {
                return GraalProxies.toProxyObject(JsJavap.referencesOfIndex(handle, options));
            }
            Value source = args[0];
            Map<String, Object> result;
            if (source.isString()) {
                result = JsJavap.references(source.asString(), options);
            } else if (!isByteArray(source)) {
                throw new IllegalArgumentException("javap.references takes one source (a path or"
                        + " bytes), not a list - scan several archives with javap.scan");
            } else {
                result = JsJavap.references(GraalProxies.toByteArray(source), options);
            }
            return GraalProxies.toProxyObject(result);
        });

        // classes(source[, options]) - the .class entries of an archive, no unpacking.
        methods.put("classes", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException("Usage: javap.classes(source[, {maxEntries,"
                        + " contains}]) - source is an archive path, a display path"
                        + " ('app.ear#admin.war#WEB-INF/lib/x.jar') or archive bytes");
            }
            Map<String, Object> options = optionMap(args, 1);
            Value source = args[0];
            Map<String, Object> result = source.isString()
                    ? JsJavap.classes(source.asString(), options)
                    : JsJavap.classes(GraalProxies.toByteArray(source), options);
            // GraalProxies converts the nested "classes" list on access, so no extra wrapping here.
            return GraalProxies.toProxyObject(result);
        });

        // open(sources[, options]) - build or reuse the index of one or more sources.
        methods.put("open", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException("Usage: javap.open(sources[, options]) - sources is"
                        + " a path, a display path, class or archive bytes, or an array of those (see"
                        + " javap.help())");
            }
            Map<String, Object> options = optionMap(args, 1);
            return GraalProxies.toProxyObject(JsJavap.open(sourceList(args[0]), options));
        });

        // rows(handle[, options]) - the per-class rows of an index, no walk.
        methods.put("rows", (ProxyExecutable) args -> {
            if (args == null || args.length < 1) {
                throw new IllegalArgumentException("Usage: javap.rows(handle[, options]) - handle is"
                        + " what javap.open returned ('javap:1' or the result object)");
            }
            Map<String, Object> options = optionMap(args, 1);
            return GraalProxies.toProxyObject(JsJavap.rows(handleArg(args[0]), options));
        });

        // aggregates(handle[, options]) - packages, duplicates, references, missing, strings.
        methods.put("aggregates", (ProxyExecutable) args -> {
            if (args == null || args.length < 1) {
                throw new IllegalArgumentException("Usage: javap.aggregates(handle[, options]) -"
                        + " handle is what javap.open returned ('javap:1' or the result object)");
            }
            Map<String, Object> options = optionMap(args, 1);
            return GraalProxies.toProxyObject(JsJavap.aggregates(handleArg(args[0]), options));
        });

        // hierarchy(handle, {className, up, down[, maxRows]}) - super chain and known subtypes.
        methods.put("hierarchy", (ProxyExecutable) args -> {
            if (args == null || args.length < 1) {
                throw new IllegalArgumentException("Usage: javap.hierarchy(handle, {className[, up,"
                        + " down, maxRows]}) - handle is what javap.open returned");
            }
            Map<String, Object> options = optionMap(args, 1);
            return GraalProxies.toProxyObject(JsJavap.hierarchy(handleArg(args[0]), options));
        });

        // cacheStatus() - budgets, counters and one row per live handle.
        methods.put("cacheStatus", (ProxyExecutable) args
                -> GraalProxies.toProxyObject(JsJavap.cacheStatus()));

        // close(handle) - drop one index now instead of waiting for the LRU.
        methods.put("close", (ProxyExecutable) args -> {
            if (args == null || args.length < 1) {
                throw new IllegalArgumentException("Usage: javap.close(handle) - handle is what"
                        + " javap.open returned ('javap:1' or the result object)");
            }
            return GraalProxies.toProxyObject(JsJavap.close(handleArg(args[0])));
        });

        // clearCache() - drop every index.
        methods.put("clearCache", (ProxyExecutable) args
                -> GraalProxies.toProxyObject(JsJavap.clearCache()));

        methods.put("help", (ProxyExecutable) args -> JsJavap.help());

        return ProxyObject.fromMap(methods);
    }

    /**
     * Reads an index handle: the handle string {@code javap.open} returned ({@code javap:1}), or
     * that result object itself (so a script can pass on what it has).
     *
     * @param value the first argument of a handle-taking function
     * @return the handle
     */
    private static String handleArg(Value value) {
        if (value != null && !value.isNull()) {
            String handle = handleOrNull(value);
            if (handle != null) {
                return handle;
            }
            if (value.isString() && !value.asString().isBlank()) {
                // Not a handle shape, but a handle-taking function: let the cache name the problem
                // ("Unknown javap index 'x'") instead of blaming the type.
                return value.asString();
            }
        }
        throw new IllegalArgumentException("An index handle is missing - pass what javap.open"
                + " returned ('javap:1' or the whole result object)");
    }

    /**
     * @param value a value that may be an index handle
     * @return the handle, or {@code null} when the value is neither a handle string nor an object
     *         with a {@code handle} member
     */
    public static String handleOrNull(Value value) {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.hasMember("handle")) {
            Value handle = value.getMember("handle");
            if (handle != null && handle.isString()) {
                return handle.asString();
            }
        }
        if (value.isString() && HANDLE.matcher(value.asString().trim()).matches()) {
            return value.asString().trim();
        }
        return null;
    }

    /** Converts the option object at {@code index} (may be absent/null) into a Java map. */
    private static Map<String, Object> optionMap(Value[] args, int index) {
        if (args.length <= index || args[index] == null || args[index].isNull()) {
            return Map.of();
        }
        Value obj = args[index];
        if (!obj.hasMembers()) {
            throw new IllegalArgumentException("options must be an object (see javap.help())");
        }
        Map<String, Object> map = new HashMap<>();
        for (String key : obj.getMemberKeys()) {
            Value value = obj.getMember(key);
            if (value == null || value.isNull()) {
                map.put(key, null);
            } else if (value.isBoolean()) {
                map.put(key, value.asBoolean());
            } else if (value.isNumber()) {
                map.put(key, value.asLong());
            } else if (value.isString()) {
                map.put(key, value.asString());
            } else {
                throw new IllegalArgumentException("Option '" + key
                        + "' must be a string, number or boolean");
            }
        }
        return map;
    }

    /**
     * Converts the first argument of {@code javap.scan} into the source list: one path, one class
     * or archive byte array, or an array of those.
     *
     * <p>
     * Shared with the {@code javaxref} namespace, whose {@code open} takes the same source shapes
     * (one walk, two views - the second namespace must not grow a second parser for them).
     * </p>
     *
     * @param value the JavaScript value (string, Uint8Array, or array of those)
     * @return the sources, never empty
     */
    public static List<Object> sourceList(Value value) {
        List<Object> sources = new ArrayList<>();
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException("sources must not be null - expected a path, class"
                    + " or archive bytes, or an array of those");
        }
        if (value.isString()) {
            sources.add(value.asString());
            return sources;
        }
        if (!value.hasArrayElements()) {
            throw new IllegalArgumentException("sources must be a path (string), class or archive"
                    + " bytes (Uint8Array), or an array of those, but was "
                    + GraalProxies.describeType(value));
        }
        if (isByteArray(value)) {
            sources.add(GraalProxies.toByteArray(value));
            return sources;
        }
        long size = value.getArraySize();
        for (long i = 0; i < size; i++) {
            Value element = value.getArrayElement(i);
            if (element == null || element.isNull()) {
                throw new IllegalArgumentException("source " + i + " is null");
            }
            if (element.isString()) {
                sources.add(element.asString());
            } else if (element.hasArrayElements()) {
                sources.add(GraalProxies.toByteArray(element));
            } else {
                throw new IllegalArgumentException("source " + i + " is neither a string nor a"
                        + " Uint8Array but " + GraalProxies.describeType(element));
            }
        }
        return sources;
    }

    /**
     * Tells a class/archive byte array from a list of sources: a byte array holds numbers.
     *
     * @param value a value with array elements
     * @return true if the array holds bytes (a {@code Uint8Array} or an array of numbers)
     */
    private static boolean isByteArray(Value value) {
        if (value == null || !value.hasArrayElements()) {
            return false;
        }
        if (value.getArraySize() == 0) {
            return true;
        }
        Value first = value.getArrayElement(0);
        return first != null && !first.isNull() && first.isNumber();
    }
}
