package org.rogmann.mcp2sdk.javaxref;

import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;
import org.rogmann.mcp2sdk.java.JsJavap;
import org.rogmann.mcp2sdk.java.JsJavapBridge;
import org.rogmann.mcp2sdk.js.GraalProxies;
import org.rogmann.mcp2sdk.js.JsModuleInterface;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bridge between GraalVM JavaScript and {@link JavaXref}.
 *
 * <p>
 * Creates the {@code javaxref} namespace: the call sites of one Java class, read from its bytecode
 * ({@code invoke*}, {@code invokedynamic}, resolved lambda targets, line numbers), and - over a code
 * index - the dispatch question {@code targetsOf}. A source is a path inside the project, class
 * bytes or an archive display path - the same forms {@code javap} accepts, and resolved by the same
 * code; an index handle is the one {@code javaxref.open} returns, and {@code javap} answers its own
 * questions on it.
 * </p>
 *
 * <p>
 * The namespace is a module of its own on purpose: a call path reports edge kinds, certainty and
 * unresolved stops, and that vocabulary must not grow inside {@code javap}'s surface. What the two
 * share is the substrate - {@code org.rogmann.mcp2sdk.java} - and the index cache.
 * </p>
 *
 * <h3>Usage in JavaScript</h3>
 * <pre>{@code
 * var e = javaxref.edges("target/classes/com/example/Service.class");
 * e.methods[0].sites;                        // {kind, owner, name, descriptor, line, certainty}
 * javaxref.edges(classBytes, { method: "run" });
 * javaxref.methods("app.jar#BOOT-INF/classes/com/example/Service.class");
 *
 * var x = javaxref.open(["target/app.jar"], {nested: true, nestedDepth: 2});
 * javaxref.targetsOf(x, {to: "com/example/Helper#load"}).cha;
 * javaxref.close(x);
 * }</pre>
 */
public class JsJavaXrefBridge implements JsModuleInterface {

    /** Property that switches the module off for this server. */
    private static final String ENABLED_PROPERTY = "mcp2sdk.module.javaxref.enabled";

    public JsJavaXrefBridge() {
        // stateless bridge
    }

    @Override
    public String getNamespace() {
        return "javaxref";
    }

    @Override
    public String getSummary() {
        return "`javaxref.help()` explains Java bytecode call sites - which method calls which,"
                + " including invokedynamic/lambda targets and line numbers - the dispatch width of"
                + " a method (`open`, `targetsOf`: declared/cha/instantiated), the two graph"
                + " directions (`callsOf`, `callersOf`), the path search (`reach`, `paths`) and the"
                + " advisory `entryPoints`, read from bytecode without any JDK tool";
    }

    @Override
    public String getHelpTip() {
        return "javaxref.help() (bytecode call sites of a class; targetsOf/callsOf/callersOf over a"
                + " code index: which implementations a call can reach, what a method calls, who"
                + " can call it; reach/paths: is there a call chain from here to there;"
                + " entryPoints: annotated or implementing candidates to start from)";
    }

    @Override
    public boolean isEnabled() {
        return Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
    }

    @Override
    public AutoCloseable wireApi(Value jsBindings) {
        jsBindings.putMember("javaxref", createNamespace());
        // The code index lives in the same cache as a javap index: an index that exceeds the byte
        // budget is kept for this call only (JavapCache), so drop the ones that were not retained
        // when the script is done.
        return () -> {
            JsJavap.releaseTransientIndexes();
        };
    }

    /**
     * Creates the {@code javaxref} namespace object.
     *
     * @return the namespace
     */
    public static ProxyObject createNamespace() {
        Map<String, Object> methods = new HashMap<>();

        methods.put("help", (ProxyExecutable) args -> JavaXref.help());

        // edges(source[, options])
        methods.put("edges", (ProxyExecutable) args -> {
            requireSource(args, "javaxref.edges(source[, options])");
            Map<String, Object> options = optionMap(args, 1);
            Map<String, Object> result = args[0].isString()
                    ? JavaXref.edges(args[0].asString(), options)
                    : JavaXref.edges(bytes(args[0]), options);
            return GraalProxies.toProxyObject(result);
        });

        // methods(source[, options]) or methods(handle[, options])
        methods.put("methods", (ProxyExecutable) args -> {
            String handle = args == null || args.length < 1 ? null
                    : JsJavapBridge.handleOrNull(args[0]);
            if (handle != null) {
                return GraalProxies.toProxyObject(
                        JavaXref.methodsOfIndex(handle, optionMap(args, 1)));
            }
            requireSource(args, "javaxref.methods(source[, options])");
            Map<String, Object> options = optionMap(args, 1);
            Map<String, Object> result = args[0].isString()
                    ? JavaXref.methods(args[0].asString(), options)
                    : JavaXref.methods(bytes(args[0]), options);
            return GraalProxies.toProxyObject(result);
        });

        // open(sources[, options])
        methods.put("open", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
                throw new IllegalArgumentException("Usage: javaxref.open(sources[, options]) - a"
                        + " path, a display path, class or archive bytes, or an array of those."
                        + " See javaxref.help().");
            }
            List<Object> sources = JsJavapBridge.sourceList(args[0]);
            return GraalProxies.toProxyObject(JavaXref.open(sources, optionMap(args, 1)));
        });

        // info(handle)
        methods.put("info", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.info(requireHandle(args, "javaxref.info(handle)"))));

        // targetsOf(handle, {to, dispatch, maxRows})
        methods.put("targetsOf", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.targetsOf(requireHandle(args, "javaxref.targetsOf(handle, {to})"),
                        optionMap(args, 1))));

        // callsOf(handle, {from, depth, dispatch, maxRows, maxTargets})
        methods.put("callsOf", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.callsOf(requireHandle(args, "javaxref.callsOf(handle, {from})"),
                        optionMap(args, 1))));

        // callersOf(handle, {to, depth, dispatch, maxRows})
        methods.put("callersOf", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.callersOf(requireHandle(args, "javaxref.callersOf(handle, {to})"),
                        optionMap(args, 1))));

        // reach(handle, {from, to, maxDepth, onlyCertain, ...})
        methods.put("reach", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.reach(requireHandle(args, "javaxref.reach(handle, {from, to})"),
                        optionMap(args, 1))));

        // paths(handle, {from, to, maxDepth, maxPaths, onlyCertain, ...})
        methods.put("paths", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.paths(requireHandle(args, "javaxref.paths(handle, {from, to})"),
                        optionMap(args, 1))));

        // entryPoints(handle, {anno, interface, publicOnly, package, kinds, maxRows})
        methods.put("entryPoints", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.entryPoints(requireHandle(args, "javaxref.entryPoints(handle[, options])"),
                        optionMap(args, 1))));

        // close(handle)
        methods.put("close", (ProxyExecutable) args -> GraalProxies.toProxyObject(
                JavaXref.close(requireHandle(args, "javaxref.close(handle)"))));

        return ProxyObject.fromMap(methods);
    }

    /**
     * Validates the handle argument.
     *
     * @param args  the call's arguments
     * @param usage usage line for the message
     * @return the handle
     */
    private static String requireHandle(Value[] args, String usage) {
        String handle = args == null || args.length < 1 ? null
                : JsJavapBridge.handleOrNull(args[0]);
        if (handle == null) {
            throw new IllegalArgumentException("Usage: " + usage + " - pass what javaxref.open"
                    + " returned ('javap:1' or the whole result object). See javaxref.help().");
        }
        return handle;
    }

    /**
     * Validates the source argument.
     *
     * @param args  the call's arguments
     * @param usage usage line for the message
     */
    private static void requireSource(Value[] args, String usage) {
        if (args == null || args.length < 1 || args[0] == null || args[0].isNull()) {
            throw new IllegalArgumentException("Usage: " + usage + " - a .class path, a display path"
                    + " into an archive or class bytes. See javaxref.help()");
        }
    }

    /**
     * Converts a byte source.
     *
     * @param value a {@code Uint8Array} or an array of numbers
     * @return the bytes
     */
    private static byte[] bytes(Value value) {
        if (!value.hasArrayElements()) {
            throw new IllegalArgumentException("Source must be a path (string) or class bytes"
                    + " (Uint8Array), but was " + GraalProxies.describeType(value));
        }
        Value first = value.getArraySize() == 0 ? null : value.getArrayElement(0);
        if (first != null && !first.isNull() && !first.isNumber()) {
            throw new IllegalArgumentException("Source must be a path (string) or class bytes"
                    + " (Uint8Array), but was an array of "
                    + GraalProxies.describeType(first));
        }
        return GraalProxies.toByteArray(value);
    }

    /**
     * Converts the option object at {@code index} into a Java map.
     *
     * @param args  the call's arguments
     * @param index position of the option object
     * @return the options, never {@code null}
     */
    private static Map<String, Object> optionMap(Value[] args, int index) {
        if (args.length <= index || args[index] == null || args[index].isNull()) {
            return Map.of();
        }
        Value obj = args[index];
        if (!obj.hasMembers()) {
            throw new IllegalArgumentException("options must be an object (see javaxref.help())");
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
            } else if (value.hasArrayElements()) {
                // a list option (javaxref.reach takes several start methods)
                List<Object> elements = new ArrayList<>();
                for (long i = 0; i < value.getArraySize(); i++) {
                    Value element = value.getArrayElement(i);
                    if (element == null || element.isNull() || !element.isString()) {
                        throw new IllegalArgumentException("Option '" + key + "' is an array, so"
                                + " every element has to be a string (element " + i + " is not)");
                    }
                    elements.add(element.asString());
                }
                map.put(key, elements);
            } else {
                throw new IllegalArgumentException("Option '" + key
                        + "' must be a string, number, boolean or an array of strings");
            }
        }
        return map;
    }
}
