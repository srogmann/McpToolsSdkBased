package org.rogmann.mcp2sdk.js;

import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.graalvm.polyglot.proxy.ProxyObject;

import java.util.HashMap;
import java.util.Map;

/**
 * Bridge between GraalVM JavaScript and {@link JsYaml}.
 * <p>
 * Creates a {@link ProxyObject} namespace {@code "yaml"} exposing strict subset verification
 * with JSON Schema (draft 2020-12) as the application-neutral schema language. See
 * {@link JsYaml} for the declared subset and the no-false-green design.
 * </p>
 *
 * <h3>Usage in JavaScript</h3>
 * <pre>{@code
 * var r = yaml.parse("tmp/dokument.yaml");
 * var v = yaml.verify("tmp/dokument.yaml", "config/dokument.schema.json",
 *                     {uniqueProperty: "id"});
 * var d = yaml.diff("tmp/alt.yaml", "tmp/neu.yaml",           // schema-driven:
 *                   {schemaPath: "config/dokument.schema.json"}); // lists + ID from schema
 * }</pre>
 */
public class JsYamlBridge implements JsModuleInterface {

    public JsYamlBridge() {
        // Utility class
    }

    @Override
    public String getNamespace() {
        return "yaml";
    }

    @Override
    public String getSummary() {
        return "`yaml.help()` explains strict YAML-subset verification (parse/verify/diff)";
    }

    @Override
    public String getHelpTip() {
        return "yaml.help() (YAML subset verification)";
    }

    @Override
    public AutoCloseable wireApi(Value jsBindings) {
        jsBindings.putMember("yaml", createYamlNamespace());
        return null;
    }

    /**
     * Creates a ProxyObject representing the yaml namespace for JavaScript.
     * @return ProxyObject with yaml methods
     */
    public static ProxyObject createYamlNamespace() {
        Map<String, Object> methods = new HashMap<>();

        methods.put("parse", (ProxyExecutable) args -> {
            if (args == null || args.length < 1 || args[0] == null) {
                throw new IllegalArgumentException("Usage: yaml.parse(path)");
            }
            return GraalProxies.toProxyObject(JsYaml.parse(args[0].asString()));
        });

        methods.put("verify", (ProxyExecutable) args -> {
            if (args == null || args.length < 2 || args[0] == null || args[1] == null) {
                throw new IllegalArgumentException("Usage: yaml.verify(path, schemaPath[, options])");
            }
            String uniqueProperty = null;
            if (args.length >= 3 && args[2] != null && !args[2].isNull()) {
                Value options = args[2];
                if (options.isString()) {
                    uniqueProperty = options.asString();
                } else if (options.hasMembers()) {
                    for (String key : options.getMemberKeys()) {
                        if ("uniqueProperty".equals(key)) {
                            Value value = options.getMember(key);
                            if (value != null && !value.isNull()) {
                                uniqueProperty = value.asString();
                            }
                        }
                    }
                }
            }
            return GraalProxies.toProxyObject(
                    JsYaml.verify(args[0].asString(), args[1].asString(), uniqueProperty));
        });

        methods.put("diff", (ProxyExecutable) args -> {
            if (args == null || args.length < 2 || args[0] == null || args[1] == null) {
                throw new IllegalArgumentException("Usage: yaml.diff(pathOld, pathNew[, options])");
            }
            String idFeld = null;
            String schemaPath = null;
            if (args.length >= 3 && args[2] != null && !args[2].isNull()) {
                Value options = args[2];
                if (options.isString()) {
                    idFeld = options.asString();
                } else if (options.hasMembers()) {
                    for (String key : options.getMemberKeys()) {
                        Value value = options.getMember(key);
                        if ("idFeld".equals(key) && value != null && !value.isNull()) {
                            idFeld = value.asString();
                        } else if ("schemaPath".equals(key) && value != null && !value.isNull()) {
                            schemaPath = value.asString();
                        }
                    }
                }
            }
            Map<String, Object> result = (schemaPath != null)
                    ? JsYaml.diffWithSchema(args[0].asString(), args[1].asString(), schemaPath, idFeld)
                    : JsYaml.diff(args[0].asString(), args[1].asString(), idFeld);
            return GraalProxies.toProxyObject(result);
        });

        methods.put("help", (ProxyExecutable) args -> JsYaml.help());

        return ProxyObject.fromMap(methods);
    }
}
