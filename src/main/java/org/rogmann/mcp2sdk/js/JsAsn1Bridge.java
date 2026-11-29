package org.rogmann.mcp2sdk.js;

import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bridge between GraalVM JavaScript and {@link JsAsn1}.
 * <p>
 * Creates a {@link ProxyObject} namespace {@code "asn1"} exposing a read-only ASN.1 reader:
 * {@code info} (what is it?), {@code dump} (the usual formatted text), {@code tree}/{@code at}
 * (the same data structured), {@code value}/{@code bytes} (one element's payload) and the OID
 * lookups {@code oid}/{@code oids}.
 * </p>
 * <p>
 * The module is a namespace of its own and not part of {@code crypto}: it shares the file format
 * world (DER/PEM is what certificates and PKCS#12 are made of) but nothing of the API - no key,
 * no cipher, no padding. A {@code crypto.asn1Dump()} would hide a whole reader inside a module
 * whose help is about hashing and ciphers, and the OID table, the budgets and the findings would
 * have no place there.
 * </p>
 *
 * <h3>Usage in JavaScript</h3>
 * <pre>{@code
 * var i = asn1.info("tmp/cert.pem");         // { format: 'PEM', der: true, elements: 31, notes: [] }
 * var t = asn1.dump("tmp/cert.pem");         // dumpasn1-like text
 * var e = asn1.at("tmp/cert.pem", "0.2.1");  // one element, with its children
 * var o = asn1.value("tmp/cert.pem", "0.1"); // "1.2.840.113549.1.1.11"
 * var b = asn1.bytes("tmp/cert.pem", "0.6"); // Uint8Array of the BIT STRING payload
 * }</pre>
 */
public class JsAsn1Bridge implements JsModuleInterface {

    public JsAsn1Bridge() {
        // Utility class
    }

    @Override
    public String getNamespace() {
        return "asn1";
    }

    @Override
    public String getSummary() {
        return "`asn1.help()` explains read-only ASN.1 reading (BER/DER/PEM: info, dump in the"
                + " dumpasn1/openssl form, tree, at, value, bytes, OID names)";
    }

    @Override
    public String getHelpTip() {
        return "asn1.help() (BER/DER dump, tree, OID lookup)";
    }

    @Override
    public AutoCloseable wireApi(Value jsBindings) {
        jsBindings.putMember(getNamespace(),
                createAsn1Namespace(jsBindings.getMember("Uint8Array")));
        return null;
    }

    /**
     * Builds the members of the {@code asn1} namespace. A fresh map per call, so no binding can
     * share mutable state with another one.
     *
     * @param uint8ArrayCtor the JS {@code Uint8Array} constructor from the bindings, used to
     *        return real typed arrays for byte results
     * @return the namespace members in a stable order
     */
    static ProxyObject createAsn1Namespace(Value uint8ArrayCtor) {
        Map<String, Object> methods = new LinkedHashMap<>();

        methods.put("help", (ProxyExecutable) args -> JsAsn1.help());

        methods.put("info", (ProxyExecutable) args -> {
            require(args, 1, "info(source[, options])");
            return GraalProxies.toProxyObject(JsAsn1.info(source(args[0], "info"),
                    JsAsn1Args.parse(arg(args, 1), "info")));
        });

        methods.put("dump", (ProxyExecutable) args -> {
            require(args, 1, "dump(source[, options])");
            return JsAsn1.dump(source(args[0], "dump"),
                    JsAsn1Args.parse(arg(args, 1), "dump"));
        });

        methods.put("tree", (ProxyExecutable) args -> {
            require(args, 1, "tree(source[, options])");
            List<Map<String, Object>> nodes = JsAsn1.tree(source(args[0], "tree"),
                    JsAsn1Args.parse(arg(args, 1), "tree"));
            return GraalProxies.toProxyArray(nodes);
        });

        methods.put("at", (ProxyExecutable) args -> {
            require(args, 2, "at(source, path[, options])");
            return GraalProxies.toProxyObject(JsAsn1.at(source(args[0], "at"),
                    path(args[1], "at"), JsAsn1Args.parse(arg(args, 2), "at")));
        });

        methods.put("value", (ProxyExecutable) args -> {
            require(args, 2, "value(source, path[, options])");
            return toJs(uint8ArrayCtor, JsAsn1.value(source(args[0], "value"),
                    path(args[1], "value"), JsAsn1Args.parse(arg(args, 2), "value")));
        });

        methods.put("bytes", (ProxyExecutable) args -> {
            require(args, 2, "bytes(source, path[, options])");
            return GraalProxies.toUint8Array(uint8ArrayCtor, JsAsn1.contentBytes(
                    source(args[0], "bytes"), path(args[1], "bytes"),
                    JsAsn1Args.parse(arg(args, 2), "bytes")));
        });

        methods.put("oid", (ProxyExecutable) args -> {
            require(args, 1, "oid(dotted)");
            return GraalProxies.toProxyObject(
                    JsAsn1.oid(name(args[0], "oid", "dotted")));
        });

        methods.put("oids", (ProxyExecutable) args -> {
            String prefix = args != null && args.length >= 1 ? name(args[0], "oids", "prefix") : "";
            int max = JsAsn1Limits.DEFAULT_OID_HITS;
            if (args != null && args.length >= 2 && args[1] != null && !args[1].isNull()) {
                if (!args[1].isNumber() || !args[1].fitsInLong()) {
                    throw new IllegalArgumentException("asn1.oids(prefix[, max]): max must be a"
                            + " number");
                }
                long wanted = args[1].asLong();
                if (wanted < 1 || wanted > JsAsn1Limits.MAX_OID_HITS) {
                    throw new IllegalArgumentException("asn1.oids(prefix[, max]): max is " + wanted
                            + ", allowed is 1.." + JsAsn1Limits.MAX_OID_HITS);
                }
                max = (int) wanted;
            }
            return GraalProxies.toProxyArray(JsAsn1.oids(prefix, max));
        });

        return ProxyObject.fromMap(methods);
    }

    /**
     * Interprets the source argument: a path, an archive display path, inline PEM text or raw
     * bytes.
     *
     * @param value the JS argument
     * @param function the function name for messages
     * @return the resolved source
     */
    private static JsAsn1.Source source(Value value, String function) {
        if (value == null || value.isNull()) {
            throw new IllegalArgumentException("asn1." + function + "(source, ...) - the source"
                    + " must not be null");
        }
        if (value.isString()) {
            return JsAsn1.source(value.asString());
        }
        if (value.hasArrayElements()) {
            return JsAsn1.source(GraalProxies.toByteArray(value), "<bytes>");
        }
        throw new IllegalArgumentException("asn1." + function + ": the source must be a path"
                + " ('certs/x.der', 'app.ear#cert.der'), PEM text starting with '-----BEGIN ' or"
                + " a Uint8Array - got " + GraalProxies.describeType(value));
    }

    /**
     * Reads the element-path argument.
     *
     * @param value the JS argument
     * @param function the function name for messages
     * @return the path (empty for the top-level element)
     */
    private static String path(Value value, String function) {
        if (value == null || value.isNull()) {
            return "";
        }
        if (!value.isString()) {
            throw new IllegalArgumentException("asn1." + function + ": the path must be a string"
                    + " ('0.1.2', '@0x21' or '' for the top-level element) - got "
                    + GraalProxies.describeType(value));
        }
        return value.asString();
    }

    /**
     * Reads a string argument.
     *
     * @param value the JS argument
     * @param function the function name for messages
     * @param name the parameter name for messages
     * @return the text
     */
    private static String name(Value value, String function, String name) {
        if (value == null || value.isNull() || !value.isString()) {
            throw new IllegalArgumentException("asn1." + function + "(" + name + "): " + name
                    + " must be a string");
        }
        return value.asString();
    }

    /**
     * Converts a decoded value into its JS appearance (a byte array becomes a Uint8Array).
     *
     * @param uint8ArrayCtor the JS {@code Uint8Array} constructor
     * @param value the decoded value
     * @return the value to hand to JavaScript
     */
    private static Object toJs(Value uint8ArrayCtor, Object value) {
        if (value instanceof byte[] bytes) {
            return GraalProxies.toUint8Array(uint8ArrayCtor, bytes);
        }
        return value;
    }

    /**
     * Reads an optional positional argument.
     *
     * @param args the argument array
     * @param index the position
     * @return the value, or null
     */
    private static Value arg(Value[] args, int index) {
        return args != null && args.length > index ? args[index] : null;
    }

    /**
     * Throws a usage error when a required argument is missing.
     *
     * @param args the argument array
     * @param min the minimum number of arguments
     * @param signature the usage signature for the message
     */
    private static void require(Value[] args, int min, String signature) {
        if (args == null || args.length < min) {
            throw new IllegalArgumentException("Usage: asn1." + signature);
        }
    }
}
