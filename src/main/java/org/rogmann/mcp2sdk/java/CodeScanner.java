package org.rogmann.mcp2sdk.java;

/**
 * Walks the bytecode of one method and reports its {@code invoke*} and {@code invokedynamic} sites.
 *
 * <p>
 * The walk is a linear scan over {@code code[]}: each byte is looked up in {@link JavaOpcode}, which
 * carries the instruction's name and operand length, and only three instructions - {@code
 * tableswitch}, {@code lookupswitch} and {@code wide} - need a computed length (padding, table size,
 * widened opcode). That keeps the reader independent of a bytecode library, and it makes one
 * invariant cheap and total: the walk must end <em>exactly</em> on
 * {@code codeOffset + codeLength}. {@link #checkLength} checks that without needing the constant
 * pool (and is what a test runs over a whole artifact, where a wrong length would otherwise silently
 * shift every following site), while {@link #scan} adds the site extraction.
 * </p>
 *
 * <p>
 * A malformed body is refused, not repaired: an unknown opcode, a reserved one
 * ({@code breakpoint}, {@code impdep1/2}) or an instruction running past the end says which method
 * and which offset.
 * </p>
 */
public final class CodeScanner {

    private CodeScanner() {
        // static scanner
    }

    /**
     * Receives the invoke sites of one method.
     */
    @FunctionalInterface
    public interface SiteSink {

        /**
         * @param site one invoke site, in bytecode order
         */
        void accept(InvokeSite site);
    }

    /**
     * Receives the classes a method body allocates with {@code new}.
     *
     * <p>
     * A rapid type analysis needs to know which classes the bytecode creates at all, and this is
     * the only instruction that creates an instance: {@code anewarray} builds an array of a type,
     * which does not instantiate that type (an interface or an abstract class may be the element
     * type), so it is deliberately not reported. Reflection and a container's own wiring are
     * invisible here - that is the known loss of that analysis, not a defect of the reader.
     * </p>
     */
    @FunctionalInterface
    public interface AllocationSink {

        /**
         * @param typeName internal name of the allocated class
         */
        void accept(String typeName);
    }

    /**
     * Reports the invoke sites of one method.
     *
     * @param data   class-file bytes
     * @param code   the class's method table (holds the pool and the bootstrap methods)
     * @param method the method to walk; it must have a body
     * @param sink   receiver of every site
     * @return the number of instructions walked
     * @throws ClassFormatException if the method has no body or its bytecode is broken
     */
    public static int scan(byte[] data, ClassCode code, MethodCode method, SiteSink sink)
            throws ClassFormatException {
        return scan(data, code, method, sink, null);
    }

    /**
     * Reports the invoke sites and the allocations of one method.
     *
     * @param data        class-file bytes
     * @param code        the class's method table (holds the pool and the bootstrap methods)
     * @param method      the method to walk; it must have a body
     * @param sink        receiver of every site, may be {@code null}
     * @param allocations receiver of every {@code new}, may be {@code null}
     * @return the number of instructions walked
     * @throws ClassFormatException if the method has no body or its bytecode is broken
     */
    public static int scan(byte[] data, ClassCode code, MethodCode method, SiteSink sink,
            AllocationSink allocations) throws ClassFormatException {
        if (!method.hasCode()) {
            throw new IllegalArgumentException("method " + method.signature()
                    + " has no Code attribute - ask hasCode() first");
        }
        int[] lines = lineNumbers(data, code.pool(), method);
        int pc = method.codeOffset();
        int end = pc + method.codeLength();
        int instructions = 0;
        while (pc < end) {
            JavaOpcode instruction = instructionAt(data, method, pc, end);
            if (instruction.isInvoke()) {
                if (sink != null) {
                    sink.accept(invokeSite(data, code, method, pc, instruction, lines));
                }
            } else if (allocations != null && instruction == JavaOpcode.NEW) {
                int index = u2(data, pc + 1, "operand of new in " + method.signature());
                allocations.accept(code.pool().className(index));
            }
            pc += lengthOf(instruction, data, method, pc, end);
            instructions++;
        }
        return instructions;
    }

    /**
     * Checks that the instruction walk of a method ends exactly on the code array's end.
     *
     * <p>
     * This is the invariant the length table depends on: one wrong entry shifts every following
     * instruction, and without the check the damage would look like a plausible, wrong call graph.
     * No constant pool is needed, so the check can run over an artifact that has no pool reader
     * around.
     * </p>
     *
     * @param data   class-file bytes
     * @param method the method to walk; it must have a body
     * @return the number of instructions walked
     * @throws ClassFormatException if an instruction is invalid or the walk does not end on
     *                              {@code codeOffset + codeLength}
     */
    public static int checkLength(byte[] data, MethodCode method) throws ClassFormatException {
        if (!method.hasCode()) {
            throw new IllegalArgumentException("method " + method.signature()
                    + " has no Code attribute - ask hasCode() first");
        }
        int pc = method.codeOffset();
        int end = pc + method.codeLength();
        int instructions = 0;
        while (pc < end) {
            JavaOpcode instruction = instructionAt(data, method, pc, end);
            pc += lengthOf(instruction, data, method, pc, end);
            instructions++;
        }
        if (pc != end) {
            throw new ClassFormatException("method " + method.signature() + ": the instruction walk"
                    + " ends at bytecode offset " + (pc - method.codeOffset())
                    + ", but the code array ends at " + method.codeLength());
        }
        return instructions;
    }

    /**
     * The source lines of a method, as flattened {@code startPc, line} pairs.
     *
     * @param data   class-file bytes
     * @param pool   the class's constant pool
     * @param method the method
     * @return the pairs in attribute order, or {@code null} when the method has no line numbers
     * @throws ClassFormatException if the {@code Code} attribute's attribute table is broken
     */
    public static int[] lineNumbers(byte[] data, ConstantPool pool, MethodCode method)
            throws ClassFormatException {
        if (!method.hasCode()) {
            return null;
        }
        int count = u2(data, method.attributesOffset() - 2, "attributes_count of the Code attribute");
        int position = method.attributesOffset();
        for (int index = 0; index < count; index++) {
            int nameIndex = u2(data, position, "attribute_name_index");
            long length = u4(data, position + 2, "attribute_length");
            int body = position + 6;
            require(data, body, length, "Code attribute's attribute");
            if ("LineNumberTable".equals(pool.utf8(nameIndex))) {
                int entries = u2(data, body, "line_number_table_length");
                require(data, body + 2, 4L * entries, "LineNumberTable entries");
                int[] pairs = new int[2 * entries];
                for (int entry = 0; entry < entries; entry++) {
                    pairs[2 * entry] = u2(data, body + 2 + 4 * entry, "start_pc");
                    pairs[2 * entry + 1] = u2(data, body + 4 + 4 * entry, "line_number");
                }
                return pairs;
            }
            position = body + (int) length;
        }
        return null;
    }

    /**
     * The line a bytecode offset belongs to.
     *
     * @param pairs the {@code startPc, line} pairs from {@link #lineNumbers}, may be {@code null}
     * @param pc    offset <em>inside the code array</em> - the {@code LineNumberTable} counts from
     *              the first byte of the code, not from the start of the class file
     * @return the line of the last entry starting at or before {@code pc}, {@code -1} if unknown
     */
    public static int lineAt(int[] pairs, int pc) {
        if (pairs == null) {
            return -1;
        }
        int line = -1;
        for (int pair = 0; pair + 1 < pairs.length; pair += 2) {
            if (pairs[pair] > pc) {
                break;
            }
            line = pairs[pair + 1];
        }
        return line;
    }

    /**
     * Builds the invoke site of one instruction.
     *
     * @param data        class-file bytes
     * @param code        method table (pool and bootstrap methods)
     * @param method      the method being walked
     * @param pc          offset of the instruction
     * @param instruction the instruction
     * @param lines       the method's line-number pairs, may be {@code null}
     * @return the site
     * @throws ClassFormatException if the referenced pool entry is broken
     */
    private static InvokeSite invokeSite(byte[] data, ClassCode code, MethodCode method, int pc,
            JavaOpcode instruction, int[] lines) throws ClassFormatException {
        int index = u2(data, pc + 1, "operand of the invoke instruction in " + method.signature());
        int line = lineAt(lines, pc - method.codeOffset());
        if (instruction == JavaOpcode.INVOKEDYNAMIC) {
            MemberSpec target = new MemberSpec(null, code.pool().dynamicName(index),
                    code.pool().dynamicDescriptor(index), MemberSpec.KIND_DYNAMIC);
            BootstrapMethod bootstrap = code.bootstrap(code.pool().dynamicBootstrap(index));
            return new InvokeSite(pc - method.codeOffset(), instruction, target,
                    bootstrap.lambdaImplementation(code.pool()), line);
        }
        return new InvokeSite(pc - method.codeOffset(), instruction, code.pool().memberRef(index),
                null, line);
    }

    /**
     * The instruction at {@code pc}.
     *
     * @param data   class-file bytes
     * @param method the method being walked
     * @param pc     offset of the instruction
     * @param end    first offset after the code array
     * @return the instruction (never {@code null})
     * @throws ClassFormatException if the byte is no opcode or a reserved one
     */
    private static JavaOpcode instructionAt(byte[] data, MethodCode method, int pc, int end)
            throws ClassFormatException {
        if (pc < 0 || pc >= end) {
            throw new ClassFormatException("method " + method.signature() + ": bytecode offset "
                    + (pc - method.codeOffset()) + " is outside the code array (0.."
                    + method.codeLength() + ")");
        }
        int opcode = data[pc] & 0xFF;
        JavaOpcode instruction = JavaOpcode.of(opcode);
        if (instruction == null) {
            throw new ClassFormatException("method " + method.signature() + ": opcode 0x"
                    + Integer.toHexString(opcode) + " at bytecode offset "
                    + (pc - method.codeOffset()) + " is not a valid instruction");
        }
        if (instruction.isReserved()) {
            throw new ClassFormatException("method " + method.signature() + ": the instruction "
                    + instruction.mnemonic() + " (0x" + Integer.toHexString(opcode)
                    + ") at bytecode offset " + (pc - method.codeOffset())
                    + " is a debugger instruction and does not occur in a class file");
        }
        return instruction;
    }

    /**
     * The length of the instruction at {@code pc}, checked against the code array's end.
     *
     * @param instruction the instruction at {@code pc}
     * @param data        class-file bytes
     * @param method      the method being walked
     * @param pc          offset of the instruction
     * @param end         first offset after the code array
     * @return the instruction's length in bytes
     * @throws ClassFormatException if the instruction leaves the code array
     */
    private static int lengthOf(JavaOpcode instruction, byte[] data, MethodCode method, int pc,
            int end) throws ClassFormatException {
        int length = instruction.length();
        if (length < 0) {
            length = variableLength(instruction, data, method, pc);
        }
        if ((long) pc + length > end) {
            int codePc = pc - method.codeOffset();
            throw new ClassFormatException("method " + method.signature() + ": the instruction "
                    + instruction.mnemonic() + " at bytecode offset " + codePc + " needs " + length
                    + " bytes and would end at " + ((long) codePc + length)
                    + ", past the code array's end at " + method.codeLength());
        }
        return length;
    }

    /**
     * Length of {@code tableswitch}, {@code lookupswitch} and {@code wide}.
     *
     * @param instruction the instruction
     * @param data        class-file bytes
     * @param method      the method being walked
     * @param pc          offset of the instruction
     * @return the length in bytes
     * @throws ClassFormatException if the instruction is malformed
     */
    private static int variableLength(JavaOpcode instruction, byte[] data, MethodCode method,
            int pc) throws ClassFormatException {
        String where = "method " + method.signature() + ", bytecode offset "
                + (pc - method.codeOffset());
        switch (instruction) {
            case TABLESWITCH: {
                int pad = padding(pc - method.codeOffset());
                int base = pc + 1 + pad;
                int low = i4(data, base + 4, where);
                int high = i4(data, base + 8, where);
                if (high < low) {
                    throw new ClassFormatException("tableswitch at " + where + ": high " + high
                            + " is below low " + low);
                }
                return checkedLength(1L + pad + 12 + 4L * ((long) high - low + 1), instruction,
                        where, pc);
            }
            case LOOKUPSWITCH: {
                int pad = padding(pc - method.codeOffset());
                int base = pc + 1 + pad;
                int pairs = i4(data, base + 4, where);
                if (pairs < 0) {
                    throw new ClassFormatException("lookupswitch at " + where + ": npairs " + pairs
                            + " is negative");
                }
                return checkedLength(1L + pad + 8 + 8L * pairs, instruction, where, pc);
            }
            case WIDE: {
                int modified = u1(data, pc + 1, where);
                JavaOpcode widened = JavaOpcode.of(modified);
                if (widened == JavaOpcode.IINC) {
                    return 6; // wide iinc opcode, index (u2), const (u2)
                }
                if (widened != null && isWidenable(widened)) {
                    return 4; // wide <load|store|ret>: opcode, index (u2)
                }
                throw new ClassFormatException("wide at " + where + ": opcode 0x"
                        + Integer.toHexString(modified) + " cannot be widened");
            }
            default:
                throw new IllegalStateException("not a variable-length instruction: "
                        + instruction.mnemonic());
        }
    }

    /**
     * @param instruction the instruction after {@code wide}
     * @return true for the instructions the JVM allows a 16-bit index for (JVMS 6.5)
     */
    private static boolean isWidenable(JavaOpcode instruction) {
        switch (instruction) {
            case ILOAD:
            case LLOAD:
            case FLOAD:
            case DLOAD:
            case ALOAD:
            case ISTORE:
            case LSTORE:
            case FSTORE:
            case DSTORE:
            case ASTORE:
            case RET:
                return true;
            default:
                return false;
        }
    }

    /**
     * The padding of a {@code tableswitch}/{@code lookupswitch}.
     *
     * <p>
     * The alignment is relative to the <em>first byte of the code array</em>, not to the byte
     * position in the class file: the JVMS says the operand after the padding starts at a multiple
     * of four "from the start of the current method's code". Using the file offset here shifts
     * every following read, and the table then looks like a plausible - huge and wrong - length.
     * </p>
     *
     * @param codePosition offset of the instruction <em>inside</em> the code array
     * @return the number of padding bytes after the opcode (0..3)
     */
    private static int padding(int codePosition) {
        return (4 - ((codePosition + 1) & 3)) & 3;
    }

    /**
     * Validates a computed instruction length and casts it to {@code int}.
     *
     * @param length      the length computed from the operands
     * @param instruction the instruction
     * @param where       description for the message
     * @param pc          offset of the instruction, for the message
     * @return the length as an {@code int}
     * @throws ClassFormatException if the operands declare an impossible length
     */
    private static int checkedLength(long length, JavaOpcode instruction, String where, int pc)
            throws ClassFormatException {
        if (length < 1 || length > Integer.MAX_VALUE - (long) pc) {
            throw new ClassFormatException(instruction.mnemonic() + " at " + where
                    + ": the operands declare " + length + " bytes, which is no valid"
                    + " instruction length");
        }
        return (int) length;
    }

    /**
     * @param data   class-file bytes
     * @param offset start index
     * @param where  description for the message
     * @return the unsigned byte
     * @throws ClassFormatException if the read would run past the end
     */
    private static int u1(byte[] data, int offset, String where) throws ClassFormatException {
        require(data, offset, 1, where);
        return data[offset] & 0xFF;
    }

    /**
     * @param data   class-file bytes
     * @param offset start index
     * @param where  description for the message
     * @return the unsigned 16-bit value
     * @throws ClassFormatException if the read would run past the end
     */
    private static int u2(byte[] data, int offset, String where) throws ClassFormatException {
        require(data, offset, 2, where);
        return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
    }

    /**
     * @param data   class-file bytes
     * @param offset start index
     * @param where  description for the message
     * @return the signed 32-bit value
     * @throws ClassFormatException if the read would run past the end
     */
    private static int i4(byte[] data, int offset, String where) throws ClassFormatException {
        require(data, offset, 4, where);
        return ((data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
    }

    /**
     * @param data   class-file bytes
     * @param offset start index
     * @param where  description for the message
     * @return the unsigned 32-bit value
     * @throws ClassFormatException if the read would run past the end
     */
    private static long u4(byte[] data, int offset, String where) throws ClassFormatException {
        require(data, offset, 4, where);
        return ((long) (data[offset] & 0xFF) << 24) | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8) | (data[offset + 3] & 0xFF);
    }

    /**
     * Requires a range to lie inside the class bytes.
     *
     * @param data   class-file bytes
     * @param offset start of the range
     * @param length length of the range
     * @param where  description for the message
     * @throws ClassFormatException if the range leaves the class bytes
     */
    private static void require(byte[] data, int offset, long length, String where)
            throws ClassFormatException {
        if (offset < 0 || length < 0 || offset + length > data.length) {
            throw new ClassFormatException("truncated class file: " + where + " needs " + length
                    + " bytes at offset " + offset + ", but only "
                    + Math.max(0, data.length - offset) + " are left (" + data.length + " bytes)");
        }
    }
}
