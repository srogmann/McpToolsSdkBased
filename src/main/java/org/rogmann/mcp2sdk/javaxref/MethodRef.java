package org.rogmann.mcp2sdk.javaxref;

/**
 * One method named by a caller: {@code owner#name} or {@code owner#name+descriptor}.
 *
 * <p>
 * The syntax is the one {@code javap.references} and {@code edges} already use, so a name can be
 * copied from one answer into the next question. A reference without a descriptor names every
 * overload of that name - the resolution then decides which of them exist and are reached.
 * </p>
 *
 * @param owner      internal name of the declared owner ({@code com/example/Foo})
 * @param name       method name
 * @param descriptor the descriptor, {@code null} when the caller named only the method
 */
record MethodRef(String owner, String name, String descriptor) {

    /**
     * Parses a method reference.
     *
     * <p>
     * Accepted forms: {@code owner#name}, {@code owner#name+descriptor},
     * {@code owner#name:descriptor} (the form {@code javap.references} uses) and
     * {@code owner#name descriptor} (the form {@code edges} prints). The owner may be internal or
     * dotted, carry a {@code .class} suffix, or be a descriptor ({@code Lcom/x/Foo;}).
     * </p>
     *
     * @param option the option the value came from ({@code to}, {@code from}), for the message
     * @param value  the caller's value
     * @return the parsed reference
     * @throws IllegalArgumentException if the value is not a method reference
     */
    static MethodRef parse(String option, String value) {
        String text = value.trim();
        if (text.endsWith(".class")) {
            text = text.substring(0, text.length() - ".class".length());
        }
        int hash = text.indexOf('#');
        if (hash <= 0 || hash == text.length() - 1) {
            throw new IllegalArgumentException("Option '" + option + "' must be 'owner#name' or"
                    + " 'owner#name+descriptor' (got '" + value + "') - see javaxref.help().");
        }
        String owner = Hierarchy.internalNameOf(text.substring(0, hash));
        String rest = text.substring(hash + 1).trim();
        String name;
        String descriptor = null;
        int colon = rest.indexOf(':');
        int parenthesis = rest.indexOf('(');
        if (colon >= 0) {
            name = rest.substring(0, colon).trim();
            descriptor = rest.substring(colon + 1).trim();
        } else if (parenthesis >= 0) {
            name = rest.substring(0, parenthesis).trim();
            descriptor = rest.substring(parenthesis).trim();
        } else {
            name = rest;
        }
        int space = name.indexOf(' ');
        if (descriptor == null && space > 0) {
            descriptor = name.substring(space + 1).trim();
            name = name.substring(0, space).trim();
        }
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Option '" + option + "' names no method (got '"
                    + value + "') - expected 'owner#name' or 'owner#name+descriptor'. See"
                    + " javaxref.help().");
        }
        if (descriptor != null && !descriptor.isEmpty() && !descriptor.startsWith("(")) {
            throw new IllegalArgumentException("Option '" + option + "' names the descriptor '"
                    + descriptor + "', which is no method descriptor (a method descriptor starts"
                    + " with '(') - a method reference names a method, and a field has none. See"
                    + " javaxref.help().");
        }
        if (descriptor != null && descriptor.isEmpty()) {
            descriptor = null;
        }
        return new MethodRef(owner, name, descriptor);
    }
}
