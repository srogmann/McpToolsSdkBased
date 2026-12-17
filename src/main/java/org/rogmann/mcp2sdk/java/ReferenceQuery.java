package org.rogmann.mcp2sdk.java;

import org.rogmann.mcp2sdk.utils.Globs;

import java.util.Locale;

/**
 * A parsed {@code javap.references} query: what to look for and how to compare.
 *
 * <p>
 * The three target shapes are a class name (optionally a glob), a member
 * ({@code owner#name} or {@code owner#name:descriptor}) and a string constant (a substring or a
 * glob). Dot form and internal form are both accepted for class and member targets; the comparison
 * itself always runs on the internal form, because that is what a pool stores.
 * </p>
 *
 * <p>
 * Every mismatch is refused by name ({@code "Unknown kind 'constructor'"},
 * {@code "A member target needs 'owner#name'"}): a query that silently matched nothing would look
 * like a valid negative answer.
 * </p>
 */
final class ReferenceQuery {

    /** {@code class}, {@code method}, {@code field}, {@code string} or {@code any}. */
    private final String kind;

    /** Normalised target: an internal class name (or glob), or the string pattern. */
    private final String target;

    /** Owner of a member query (internal form or glob), {@code null} for a class/string query. */
    private final String owner;

    /** Member name (or glob), {@code null} outside a member query. */
    private final String name;

    /** Member descriptor, {@code null} when the query does not pin one. */
    private final String descriptor;

    /** Whether {@link #target}, {@link #owner} or {@link #name} contains a glob. */
    private final boolean glob;

    private ReferenceQuery(String kind, String target, String owner, String name, String descriptor,
            boolean glob) {
        this.kind = kind;
        this.target = target;
        this.owner = owner;
        this.name = name;
        this.descriptor = descriptor;
        this.glob = glob;
    }

    /**
     * Parses the {@code to} and {@code kind} options.
     *
     * @param to       the target
     * @param kindName {@code class} (default), {@code method}, {@code field}, {@code string} or
     *                 {@code any}
     * @return the query
     * @throws IllegalArgumentException if the target or the kind does not fit
     */
    static ReferenceQuery of(String to, String kindName) {
        String kind = kindName == null ? "class" : kindName.trim().toLowerCase(Locale.ROOT);
        switch (kind) {
            case "class":
            case "method":
            case "field":
            case "string":
            case "any":
                break;
            default:
                throw new IllegalArgumentException("Unknown kind '" + kindName
                        + "'. Valid kinds: class, method, field, string, any.");
        }
        String trimmed = to.trim();
        if ("string".equals(kind)) {
            return new ReferenceQuery(kind, trimmed, null, null, null, isGlob(trimmed));
        }
        if (trimmed.indexOf('#') >= 0) {
            return member(kind, trimmed);
        }
        if ("method".equals(kind) || "field".equals(kind)) {
            throw new IllegalArgumentException("Kind '" + kind + "' needs a member target"
                    + " 'owner#name' (optionally 'owner#name:descriptor'), got '" + to + "'");
        }
        String normalized = trimmed.replace('.', '/');
        return new ReferenceQuery(kind, normalized, null, null, null, isGlob(normalized));
    }

    /**
     * Parses a member target {@code owner#name[:descriptor]}.
     *
     * @param kind the requested kind
     * @param to   the target string
     * @return the query
     * @throws IllegalArgumentException if the target has no member part
     */
    private static ReferenceQuery member(String kind, String to) {
        int hash = to.indexOf('#');
        if (hash <= 0 || hash == to.length() - 1) {
            throw new IllegalArgumentException("A member target needs 'owner#name' (optionally"
                    + " 'owner#name:descriptor'), got '" + to + "'");
        }
        String owner = to.substring(0, hash).replace('.', '/');
        String rest = to.substring(hash + 1);
        int colon = rest.indexOf(':');
        String name = colon < 0 ? rest : rest.substring(0, colon);
        String descriptor = colon < 0 ? null : rest.substring(colon + 1);
        return new ReferenceQuery(kind, to, owner, name, descriptor,
                isGlob(owner) || isGlob(name));
    }

    /**
     * @param text a pattern
     * @return true if the text contains a glob character
     */
    private static boolean isGlob(String text) {
        return text.indexOf('*') >= 0 || text.indexOf('?') >= 0;
    }

    /**
     * @return the kind name as given (lower case)
     */
    String kind() {
        return kind;
    }

    /**
     * @param internalName a class reference ({@code com/example/Foo})
     * @return true if this query asks for that class
     */
    boolean matchesClass(String internalName) {
        if (owner != null || "string".equals(kind)) {
            return false;
        }
        return glob ? Globs.matches(target, internalName) : target.equals(internalName);
    }

    /**
     * @param spec a member reference
     * @return true if this query asks for that member
     */
    boolean matchesMember(MemberSpec spec) {
        if (owner == null || spec.owner() == null) {
            return false;
        }
        if (glob ? !Globs.matches(owner, spec.owner()) : !owner.equals(spec.owner())) {
            return false;
        }
        if (glob ? !Globs.matches(name, spec.name()) : !name.equals(spec.name())) {
            return false;
        }
        if (descriptor != null && !descriptor.equals(spec.descriptor())) {
            return false;
        }
        if ("field".equals(kind)) {
            return MemberSpec.KIND_FIELD.equals(spec.kind());
        }
        if ("method".equals(kind)) {
            return !MemberSpec.KIND_FIELD.equals(spec.kind());
        }
        return true;
    }

    /**
     * @param value a string constant
     * @return true if this query asks for that string
     */
    boolean matchesString(String value) {
        if (owner != null) {
            return false;
        }
        if (!"string".equals(kind) && !"any".equals(kind)) {
            return false;
        }
        if (glob) {
            return Globs.matches(target, value);
        }
        return value.contains(target);
    }

    /**
     * @return true if this query can match string constants at all
     */
    boolean wantsStrings() {
        return owner == null && ("string".equals(kind) || "any".equals(kind));
    }

    /**
     * @return true if this query is about member references
     */
    boolean wantsMembers() {
        return owner != null;
    }
}
