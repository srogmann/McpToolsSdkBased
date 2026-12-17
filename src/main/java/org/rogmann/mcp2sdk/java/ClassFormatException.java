package org.rogmann.mcp2sdk.java;

import java.io.IOException;
import java.io.Serial;

/**
 * Thrown when a byte sequence is not a class file this reader understands: a missing class magic,
 * a truncated constant pool, an unknown pool tag or malformed modified UTF-8.
 *
 * <p>
 * The message describes the format problem only (plus the pool index where it applies). It never
 * mentions a JavaScript module, a path or a tool: the caller that knows the API adds that part,
 * exactly as the ZIP-entry reader leaves the user-facing wording to the module that uses it.
 * </p>
 */
public class ClassFormatException extends IOException {

    @Serial
    private static final long serialVersionUID = 20261210L;

    /**
     * @param message description of the format problem
     */
    public ClassFormatException(String message) {
        super(message);
    }

    /**
     * @param message description of the format problem
     * @param cause   the underlying failure
     */
    public ClassFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
