package org.rogmann.mcp2sdk.java;

import java.util.List;

/**
 * The methods of a class file, its {@code BootstrapMethods} attribute and the annotations on the
 * class itself - everything a bytecode walk needs beyond the constant pool.
 *
 * <p>
 * Read by {@link MethodCodeReader#read(byte[], ConstantPool)}, which starts where the pool reader
 * stopped and skips unknown attributes by their declared length. No instruction is decoded here:
 * {@link CodeScanner} does that, in place, on the class bytes.
 * </p>
 *
 * @param pool        the class's constant pool (the same instance the reader was given)
 * @param methods     the methods in class-file order (never {@code null})
 * @param bootstraps  the {@code BootstrapMethods} entries; empty when the class has none
 * @param annotations internal names of the annotation types on the class
 *                    ({@code org/example/Bean}), empty when it carries none - the values are
 *                    skipped, and the nested annotation types inside them are not collected
 */
public record ClassCode(ConstantPool pool, List<MethodCode> methods, List<BootstrapMethod> bootstraps,
        List<String> annotations) {

    /**
     * Finds a method by name and descriptor.
     *
     * @param name       method name
     * @param descriptor method descriptor
     * @return the method, or {@code null} when this class does not declare it
     */
    public MethodCode method(String name, String descriptor) {
        for (MethodCode method : methods) {
            if (method.name().equals(name) && method.descriptor().equals(descriptor)) {
                return method;
            }
        }
        return null;
    }

    /**
     * The bootstrap method an {@code invokedynamic} instruction names.
     *
     * <p>
     * The pool's {@code bootstrap_method_attr_index} is 0-based into this list; an index outside it
     * is a broken class file, not an empty answer.
     * </p>
     *
     * @param index 0-based index from the {@code InvokeDynamic} pool entry
     * @return the bootstrap method
     * @throws ClassFormatException if the index is outside the attribute
     */
    public BootstrapMethod bootstrap(int index) throws ClassFormatException {
        if (index < 0 || index >= bootstraps.size()) {
            throw new ClassFormatException("bootstrap method index " + index
                    + " is out of range (the class has " + bootstraps.size() + " bootstrap methods)");
        }
        return bootstraps.get(index);
    }
}
