package org.rogmann.mcp2sdk.java;

import java.util.ArrayList;
import java.util.List;

/**
 * Decoder for field and method descriptors (JVMS 4.3.2 and 4.3.3).
 *
 * <p>
 * {@code decodeField("[[Ljava/lang/String;")} returns {@code "java.lang.String[][]"}, and
 * {@code decodeMethod("(Ljava/lang/String;I)V")} returns the parameter list
 * {@code ["java.lang.String", "int"]} with return type {@code "void"}. Every malformed descriptor
 * is refused with the descriptor itself in the message - a half-decoded signature would look like
 * a fact.
 * </p>
 */
public final class Descriptors {

    private Descriptors() {
        // Utility class
    }

    /**
     * A decoded method descriptor.
     *
     * @param parameters the parameter types, in declaration order (Java names)
     * @param returns    the return type ({@code "void"} for {@code V})
     */
    public record MethodDescriptor(List<String> parameters, String returns) {
    }

    /**
     * Decodes a field descriptor.
     *
     * @param descriptor descriptor as stored in the constant pool
     * @return the decoded type (e.g. {@code "int"} or {@code "java.lang.String[]"})
     * @throws ClassFormatException if the descriptor is malformed (or a {@code void} field)
     */
    public static String decodeField(String descriptor) throws ClassFormatException {
        if (descriptor == null || descriptor.isEmpty()) {
            throw new ClassFormatException("empty field descriptor");
        }
        int[] position = {0};
        String type = parseField(descriptor, position);
        if (position[0] != descriptor.length()) {
            throw new ClassFormatException("malformed field descriptor '" + descriptor
                    + "' (unexpected characters at index " + position[0] + ")");
        }
        return type;
    }

    /**
     * Decodes a method descriptor.
     *
     * @param descriptor descriptor as stored in the constant pool (e.g. {@code "(I)V"})
     * @return the parameter and return types
     * @throws ClassFormatException if the descriptor is malformed
     */
    public static MethodDescriptor decodeMethod(String descriptor) throws ClassFormatException {
        if (descriptor == null || descriptor.isEmpty() || descriptor.charAt(0) != '(') {
            throw new ClassFormatException("malformed method descriptor '" + descriptor
                    + "' (must start with '(')");
        }
        List<String> parameters = new ArrayList<>();
        int[] position = {1};
        while (position[0] < descriptor.length() && descriptor.charAt(position[0]) != ')') {
            parameters.add(parseField(descriptor, position));
        }
        if (position[0] >= descriptor.length()) {
            throw new ClassFormatException("malformed method descriptor '" + descriptor
                    + "' (no closing ')')");
        }
        position[0]++;
        String returns;
        if (position[0] < descriptor.length() && descriptor.charAt(position[0]) == 'V') {
            position[0]++;
            returns = "void";
        } else {
            returns = parseField(descriptor, position);
        }
        if (position[0] != descriptor.length()) {
            throw new ClassFormatException("malformed method descriptor '" + descriptor
                    + "' (unexpected characters at index " + position[0] + ")");
        }
        return new MethodDescriptor(List.copyOf(parameters), returns);
    }

    /**
     * Parses one field type starting at {@code position[0]} and advances the position.
     *
     * @param descriptor the complete descriptor
     * @param position   current index (updated in place)
     * @return the decoded type
     * @throws ClassFormatException if the type is malformed
     */
    private static String parseField(String descriptor, int[] position) throws ClassFormatException {
        int index = position[0];
        if (index >= descriptor.length()) {
            throw new ClassFormatException("malformed descriptor '" + descriptor + "' (unexpected end)");
        }
        char type = descriptor.charAt(index);
        switch (type) {
            case 'B':
                position[0] = index + 1;
                return "byte";
            case 'C':
                position[0] = index + 1;
                return "char";
            case 'D':
                position[0] = index + 1;
                return "double";
            case 'F':
                position[0] = index + 1;
                return "float";
            case 'I':
                position[0] = index + 1;
                return "int";
            case 'J':
                position[0] = index + 1;
                return "long";
            case 'S':
                position[0] = index + 1;
                return "short";
            case 'Z':
                position[0] = index + 1;
                return "boolean";
            case 'V':
                throw new ClassFormatException("'void' is not a field type (descriptor '"
                        + descriptor + "')");
            case 'L': {
                int semicolon = descriptor.indexOf(';', index);
                if (semicolon < 0) {
                    throw new ClassFormatException("malformed descriptor '" + descriptor
                            + "' (object type without ';')");
                }
                String internalName = descriptor.substring(index + 1, semicolon);
                if (internalName.isEmpty()) {
                    throw new ClassFormatException("malformed descriptor '" + descriptor
                            + "' (empty class name)");
                }
                position[0] = semicolon + 1;
                return internalName.replace('/', '.');
            }
            case '[':
                position[0] = index + 1;
                return parseField(descriptor, position) + "[]";
            default:
                throw new ClassFormatException("malformed descriptor '" + descriptor
                        + "' (unknown type character '" + type + "' at index " + index + ")");
        }
    }
}
