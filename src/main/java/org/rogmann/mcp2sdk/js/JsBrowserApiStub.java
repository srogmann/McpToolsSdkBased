package org.rogmann.mcp2sdk.js;

import java.util.LinkedHashMap;
import java.util.Map;

import org.graalvm.polyglot.proxy.ProxyExecutable;

/**
 * The two browser globals {@code atob} and {@code btoa}, bound as stubs that explain themselves.
 * <p>
 * Both exist in browsers and in Node, but they are <strong>not ECMAScript</strong>: they come
 * from the WHATWG HTML standard ({@code WindowOrWorkerGlobalScope}) and are therefore absent in
 * a GraalJS context - a script that calls them fails with a bare "btoa is not defined", which
 * teaches the caller nothing.
 * </p>
 * <p>
 * So the names are bound and throw instead. The message is the reason <em>and</em> the way out:
 * {@code btoa} encodes latin1 code units, not the bytes of a charset - {@code btoa("Möhre")}
 * yields the single byte {@code 0xF6}, which is not UTF-8, and a receiver that decodes the
 * Base64 as UTF-8 sees U+FFFD. The encoding-safe pair of this sandbox is
 * {@code fs.encode(text)} plus {@code crypto.base64(bytes)}
 * ({@code crypto.base64Decode}/{@code fs.decode} for the other direction).
 * </p>
 * <p>
 * Deliberately only these two names: they can only be <em>called</em>, and a call is answered
 * with the explanation. A stub for a name with different semantics (a timer, a network call)
 * would be worse than the missing name - {@code typeof setTimeout === 'function'} would promise
 * something that never fires.
 * </p>
 */
public final class JsBrowserApiStub {

    /** The message {@code btoa(...)} throws. */
    public static final String MESSAGE_BTOA = "btoa is a browser/Node API (WHATWG HTML), not"
            + " ECMAScript - and it encodes latin1 code units, not UTF-8 bytes. Use"
            + " crypto.base64(fs.encode(text)) instead (see crypto.help()).";

    /** The message {@code atob(...)} throws. */
    public static final String MESSAGE_ATOB = "atob is a browser/Node API (WHATWG HTML), not"
            + " ECMAScript. Use crypto.base64Decode(text) for the bytes and"
            + " fs.decode(bytes[, encoding]) for the text (see crypto.help()).";

    private JsBrowserApiStub() {
        // utility class
    }

    /**
     * Builds the stub members to be put into a JavaScript context's global bindings.
     *
     * @return the member name to its throwing function, in a stable order
     */
    public static Map<String, Object> members() {
        Map<String, Object> members = new LinkedHashMap<>();
        members.put("atob", (ProxyExecutable) args -> {
            throw new JsUserRuntimeException(JsErrorCode.USER_ERROR, MESSAGE_ATOB);
        });
        members.put("btoa", (ProxyExecutable) args -> {
            throw new JsUserRuntimeException(JsErrorCode.USER_ERROR, MESSAGE_BTOA);
        });
        return members;
    }
}
