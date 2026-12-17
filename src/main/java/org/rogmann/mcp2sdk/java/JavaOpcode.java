package org.rogmann.mcp2sdk.java;

/**
 * The JVM instruction set: opcode, mnemonic, operand length and stack effect of every instruction a
 * class file can contain.
 *
 * <p>
 * The table is generated from the instruction list that ships with this project as
 * {@code docs/java/List_of_JVM_bytecode_instructions.html} (the Wikipedia list, itself taken from
 * the JVM specification §6.5) - the Javadoc of a constant shows what the instruction does to the
 * stack, so a reader (or a tooltip) does not need a second browser tab. Having it as an enum and
 * not as a hand-kept {@code int[]} makes the scanner readable: the walk asks {@link #of(int)} for
 * the instruction, {@link #length()} gives its size, and a switch or a comparison names the
 * instruction instead of a magic number.
 * </p>
 *
 * <p>
 * Three instructions have no fixed length - {@code tableswitch}, {@code lookupswitch} and
 * {@code wide} - and report {@code -1} operand bytes; {@link #variableLength()} says so and the
 * scanner computes them. {@code jsr}/{@code ret}/{@code jsr_w} are legal in old class files and
 * flagged as {@link #isLegacy() legacy}; {@code breakpoint}/{@code impdep1}/{@code impdep2} are
 * reserved, appear in no valid class file and are {@link #isReserved() refused} by the scanner.
 * </p>
 */
public enum JavaOpcode {

    /** {@code nop}: [No change] */
    NOP(              0x00, "nop", 0),
    /** {@code aconst_null}: → null */
    ACONST_NULL(      0x01, "aconst_null", 0),
    /** {@code iconst_m1}: → -1 */
    ICONST_M1(        0x02, "iconst_m1", 0),
    /** {@code iconst_0}: → 0 */
    ICONST_0(         0x03, "iconst_0", 0),
    /** {@code iconst_1}: → 1 */
    ICONST_1(         0x04, "iconst_1", 0),
    /** {@code iconst_2}: → 2 */
    ICONST_2(         0x05, "iconst_2", 0),
    /** {@code iconst_3}: → 3 */
    ICONST_3(         0x06, "iconst_3", 0),
    /** {@code iconst_4}: → 4 */
    ICONST_4(         0x07, "iconst_4", 0),
    /** {@code iconst_5}: → 5 */
    ICONST_5(         0x08, "iconst_5", 0),
    /** {@code lconst_0}: → 0L */
    LCONST_0(         0x09, "lconst_0", 0),
    /** {@code lconst_1}: → 1L */
    LCONST_1(         0x0a, "lconst_1", 0),
    /** {@code fconst_0}: → 0.0f */
    FCONST_0(         0x0b, "fconst_0", 0),
    /** {@code fconst_1}: → 1.0f */
    FCONST_1(         0x0c, "fconst_1", 0),
    /** {@code fconst_2}: → 2.0f */
    FCONST_2(         0x0d, "fconst_2", 0),
    /** {@code dconst_0}: → 0.0 */
    DCONST_0(         0x0e, "dconst_0", 0),
    /** {@code dconst_1}: → 1.0 */
    DCONST_1(         0x0f, "dconst_1", 0),
    /** {@code bipush}: → value */
    BIPUSH(           0x10, "bipush", 1),
    /** {@code sipush}: → value */
    SIPUSH(           0x11, "sipush", 2),
    /** {@code ldc}: → value */
    LDC(              0x12, "ldc", 1),
    /** {@code ldc_w}: → value */
    LDC_W(            0x13, "ldc_w", 2),
    /** {@code ldc2_w}: → value */
    LDC2_W(           0x14, "ldc2_w", 2),
    /** {@code iload}: → value */
    ILOAD(            0x15, "iload", 1),
    /** {@code lload}: → value */
    LLOAD(            0x16, "lload", 1),
    /** {@code fload}: → value */
    FLOAD(            0x17, "fload", 1),
    /** {@code dload}: → value */
    DLOAD(            0x18, "dload", 1),
    /** {@code aload}: → objectref */
    ALOAD(            0x19, "aload", 1),
    /** {@code iload_0}: → value */
    ILOAD_0(          0x1a, "iload_0", 0),
    /** {@code iload_1}: → value */
    ILOAD_1(          0x1b, "iload_1", 0),
    /** {@code iload_2}: → value */
    ILOAD_2(          0x1c, "iload_2", 0),
    /** {@code iload_3}: → value */
    ILOAD_3(          0x1d, "iload_3", 0),
    /** {@code lload_0}: → value */
    LLOAD_0(          0x1e, "lload_0", 0),
    /** {@code lload_1}: → value */
    LLOAD_1(          0x1f, "lload_1", 0),
    /** {@code lload_2}: → value */
    LLOAD_2(          0x20, "lload_2", 0),
    /** {@code lload_3}: → value */
    LLOAD_3(          0x21, "lload_3", 0),
    /** {@code fload_0}: → value */
    FLOAD_0(          0x22, "fload_0", 0),
    /** {@code fload_1}: → value */
    FLOAD_1(          0x23, "fload_1", 0),
    /** {@code fload_2}: → value */
    FLOAD_2(          0x24, "fload_2", 0),
    /** {@code fload_3}: → value */
    FLOAD_3(          0x25, "fload_3", 0),
    /** {@code dload_0}: → value */
    DLOAD_0(          0x26, "dload_0", 0),
    /** {@code dload_1}: → value */
    DLOAD_1(          0x27, "dload_1", 0),
    /** {@code dload_2}: → value */
    DLOAD_2(          0x28, "dload_2", 0),
    /** {@code dload_3}: → value */
    DLOAD_3(          0x29, "dload_3", 0),
    /** {@code aload_0}: → objectref */
    ALOAD_0(          0x2a, "aload_0", 0),
    /** {@code aload_1}: → objectref */
    ALOAD_1(          0x2b, "aload_1", 0),
    /** {@code aload_2}: → objectref */
    ALOAD_2(          0x2c, "aload_2", 0),
    /** {@code aload_3}: → objectref */
    ALOAD_3(          0x2d, "aload_3", 0),
    /** {@code iaload}: arrayref, index → value */
    IALOAD(           0x2e, "iaload", 0),
    /** {@code laload}: arrayref, index → value */
    LALOAD(           0x2f, "laload", 0),
    /** {@code faload}: arrayref, index → value */
    FALOAD(           0x30, "faload", 0),
    /** {@code daload}: arrayref, index → value */
    DALOAD(           0x31, "daload", 0),
    /** {@code aaload}: arrayref, index → value */
    AALOAD(           0x32, "aaload", 0),
    /** {@code baload}: arrayref, index → value */
    BALOAD(           0x33, "baload", 0),
    /** {@code caload}: arrayref, index → value */
    CALOAD(           0x34, "caload", 0),
    /** {@code saload}: arrayref, index → value */
    SALOAD(           0x35, "saload", 0),
    /** {@code istore}: value → */
    ISTORE(           0x36, "istore", 1),
    /** {@code lstore}: value → */
    LSTORE(           0x37, "lstore", 1),
    /** {@code fstore}: value → */
    FSTORE(           0x38, "fstore", 1),
    /** {@code dstore}: value → */
    DSTORE(           0x39, "dstore", 1),
    /** {@code astore}: objectref → */
    ASTORE(           0x3a, "astore", 1),
    /** {@code istore_0}: value → */
    ISTORE_0(         0x3b, "istore_0", 0),
    /** {@code istore_1}: value → */
    ISTORE_1(         0x3c, "istore_1", 0),
    /** {@code istore_2}: value → */
    ISTORE_2(         0x3d, "istore_2", 0),
    /** {@code istore_3}: value → */
    ISTORE_3(         0x3e, "istore_3", 0),
    /** {@code lstore_0}: value → */
    LSTORE_0(         0x3f, "lstore_0", 0),
    /** {@code lstore_1}: value → */
    LSTORE_1(         0x40, "lstore_1", 0),
    /** {@code lstore_2}: value → */
    LSTORE_2(         0x41, "lstore_2", 0),
    /** {@code lstore_3}: value → */
    LSTORE_3(         0x42, "lstore_3", 0),
    /** {@code fstore_0}: value → */
    FSTORE_0(         0x43, "fstore_0", 0),
    /** {@code fstore_1}: value → */
    FSTORE_1(         0x44, "fstore_1", 0),
    /** {@code fstore_2}: value → */
    FSTORE_2(         0x45, "fstore_2", 0),
    /** {@code fstore_3}: value → */
    FSTORE_3(         0x46, "fstore_3", 0),
    /** {@code dstore_0}: value → */
    DSTORE_0(         0x47, "dstore_0", 0),
    /** {@code dstore_1}: value → */
    DSTORE_1(         0x48, "dstore_1", 0),
    /** {@code dstore_2}: value → */
    DSTORE_2(         0x49, "dstore_2", 0),
    /** {@code dstore_3}: value → */
    DSTORE_3(         0x4a, "dstore_3", 0),
    /** {@code astore_0}: objectref → */
    ASTORE_0(         0x4b, "astore_0", 0),
    /** {@code astore_1}: objectref → */
    ASTORE_1(         0x4c, "astore_1", 0),
    /** {@code astore_2}: objectref → */
    ASTORE_2(         0x4d, "astore_2", 0),
    /** {@code astore_3}: objectref → */
    ASTORE_3(         0x4e, "astore_3", 0),
    /** {@code iastore}: arrayref, index, value → */
    IASTORE(          0x4f, "iastore", 0),
    /** {@code lastore}: arrayref, index, value → */
    LASTORE(          0x50, "lastore", 0),
    /** {@code fastore}: arrayref, index, value → */
    FASTORE(          0x51, "fastore", 0),
    /** {@code dastore}: arrayref, index, value → */
    DASTORE(          0x52, "dastore", 0),
    /** {@code aastore}: arrayref, index, value → */
    AASTORE(          0x53, "aastore", 0),
    /** {@code bastore}: arrayref, index, value → */
    BASTORE(          0x54, "bastore", 0),
    /** {@code castore}: arrayref, index, value → */
    CASTORE(          0x55, "castore", 0),
    /** {@code sastore}: arrayref, index, value → */
    SASTORE(          0x56, "sastore", 0),
    /** {@code pop}: value → */
    POP(              0x57, "pop", 0),
    /** {@code pop2}: (value2, value1) → */
    POP2(             0x58, "pop2", 0),
    /** {@code dup}: value → value, value */
    DUP(              0x59, "dup", 0),
    /** {@code dup_x1}: value2, value1 → value1, value2, value1 */
    DUP_X1(           0x5a, "dup_x1", 0),
    /** {@code dup_x2}: value3, value2, value1 → value1, value3, value2, value1 */
    DUP_X2(           0x5b, "dup_x2", 0),
    /** {@code dup2}: (value2, value1) → (value2, value1), (value2, value1) */
    DUP2(             0x5c, "dup2", 0),
    /** {@code dup2_x1}: value3, (value2, value1) → (value2, value1), value3, (value2, value1) */
    DUP2_X1(          0x5d, "dup2_x1", 0),
    /**
     * {@code dup2_x2}: (value4, value3), (value2, value1) → (value2, value1), (value4, value3),
     * (value2, value1)
     */
    DUP2_X2(          0x5e, "dup2_x2", 0),
    /** {@code swap}: value2, value1 → value1, value2 */
    SWAP(             0x5f, "swap", 0),
    /** {@code iadd}: value1, value2 → result */
    IADD(             0x60, "iadd", 0),
    /** {@code ladd}: value1, value2 → result */
    LADD(             0x61, "ladd", 0),
    /** {@code fadd}: value1, value2 → result */
    FADD(             0x62, "fadd", 0),
    /** {@code dadd}: value1, value2 → result */
    DADD(             0x63, "dadd", 0),
    /** {@code isub}: value1, value2 → result */
    ISUB(             0x64, "isub", 0),
    /** {@code lsub}: value1, value2 → result */
    LSUB(             0x65, "lsub", 0),
    /** {@code fsub}: value1, value2 → result */
    FSUB(             0x66, "fsub", 0),
    /** {@code dsub}: value1, value2 → result */
    DSUB(             0x67, "dsub", 0),
    /** {@code imul}: value1, value2 → result */
    IMUL(             0x68, "imul", 0),
    /** {@code lmul}: value1, value2 → result */
    LMUL(             0x69, "lmul", 0),
    /** {@code fmul}: value1, value2 → result */
    FMUL(             0x6a, "fmul", 0),
    /** {@code dmul}: value1, value2 → result */
    DMUL(             0x6b, "dmul", 0),
    /** {@code idiv}: value1, value2 → result */
    IDIV(             0x6c, "idiv", 0),
    /** {@code ldiv}: value1, value2 → result */
    LDIV(             0x6d, "ldiv", 0),
    /** {@code fdiv}: value1, value2 → result */
    FDIV(             0x6e, "fdiv", 0),
    /** {@code ddiv}: value1, value2 → result */
    DDIV(             0x6f, "ddiv", 0),
    /** {@code irem}: value1, value2 → result */
    IREM(             0x70, "irem", 0),
    /** {@code lrem}: value1, value2 → result */
    LREM(             0x71, "lrem", 0),
    /** {@code frem}: value1, value2 → result */
    FREM(             0x72, "frem", 0),
    /** {@code drem}: value1, value2 → result */
    DREM(             0x73, "drem", 0),
    /** {@code ineg}: value → result */
    INEG(             0x74, "ineg", 0),
    /** {@code lneg}: value → result */
    LNEG(             0x75, "lneg", 0),
    /** {@code fneg}: value → result */
    FNEG(             0x76, "fneg", 0),
    /** {@code dneg}: value → result */
    DNEG(             0x77, "dneg", 0),
    /** {@code ishl}: value1, value2 → result */
    ISHL(             0x78, "ishl", 0),
    /** {@code lshl}: value1, value2 → result */
    LSHL(             0x79, "lshl", 0),
    /** {@code ishr}: value1, value2 → result */
    ISHR(             0x7a, "ishr", 0),
    /** {@code lshr}: value1, value2 → result */
    LSHR(             0x7b, "lshr", 0),
    /** {@code iushr}: value1, value2 → result */
    IUSHR(            0x7c, "iushr", 0),
    /** {@code lushr}: value1, value2 → result */
    LUSHR(            0x7d, "lushr", 0),
    /** {@code iand}: value1, value2 → result */
    IAND(             0x7e, "iand", 0),
    /** {@code land}: value1, value2 → result */
    LAND(             0x7f, "land", 0),
    /** {@code ior}: value1, value2 → result */
    IOR(              0x80, "ior", 0),
    /** {@code lor}: value1, value2 → result */
    LOR(              0x81, "lor", 0),
    /** {@code ixor}: value1, value2 → result */
    IXOR(             0x82, "ixor", 0),
    /** {@code lxor}: value1, value2 → result */
    LXOR(             0x83, "lxor", 0),
    /** {@code iinc}: [No change] */
    IINC(             0x84, "iinc", 2),
    /** {@code i2l}: value → result */
    I2L(              0x85, "i2l", 0),
    /** {@code i2f}: value → result */
    I2F(              0x86, "i2f", 0),
    /** {@code i2d}: value → result */
    I2D(              0x87, "i2d", 0),
    /** {@code l2i}: value → result */
    L2I(              0x88, "l2i", 0),
    /** {@code l2f}: value → result */
    L2F(              0x89, "l2f", 0),
    /** {@code l2d}: value → result */
    L2D(              0x8a, "l2d", 0),
    /** {@code f2i}: value → result */
    F2I(              0x8b, "f2i", 0),
    /** {@code f2l}: value → result */
    F2L(              0x8c, "f2l", 0),
    /** {@code f2d}: value → result */
    F2D(              0x8d, "f2d", 0),
    /** {@code d2i}: value → result */
    D2I(              0x8e, "d2i", 0),
    /** {@code d2l}: value → result */
    D2L(              0x8f, "d2l", 0),
    /** {@code d2f}: value → result */
    D2F(              0x90, "d2f", 0),
    /** {@code i2b}: value → result */
    I2B(              0x91, "i2b", 0),
    /** {@code i2c}: value → result */
    I2C(              0x92, "i2c", 0),
    /** {@code i2s}: value → result */
    I2S(              0x93, "i2s", 0),
    /** {@code lcmp}: value1, value2 → result */
    LCMP(             0x94, "lcmp", 0),
    /** {@code fcmpl}: value1, value2 → result */
    FCMPL(            0x95, "fcmpl", 0),
    /** {@code fcmpg}: value1, value2 → result */
    FCMPG(            0x96, "fcmpg", 0),
    /** {@code dcmpl}: value1, value2 → result */
    DCMPL(            0x97, "dcmpl", 0),
    /** {@code dcmpg}: value1, value2 → result */
    DCMPG(            0x98, "dcmpg", 0),
    /** {@code ifeq}: value → */
    IFEQ(             0x99, "ifeq", 2),
    /** {@code ifne}: value → */
    IFNE(             0x9a, "ifne", 2),
    /** {@code iflt}: value → */
    IFLT(             0x9b, "iflt", 2),
    /** {@code ifge}: value → */
    IFGE(             0x9c, "ifge", 2),
    /** {@code ifgt}: value → */
    IFGT(             0x9d, "ifgt", 2),
    /** {@code ifle}: value → */
    IFLE(             0x9e, "ifle", 2),
    /** {@code if_icmpeq}: value1, value2 → */
    IF_ICMPEQ(        0x9f, "if_icmpeq", 2),
    /** {@code if_icmpne}: value1, value2 → */
    IF_ICMPNE(        0xa0, "if_icmpne", 2),
    /** {@code if_icmplt}: value1, value2 → */
    IF_ICMPLT(        0xa1, "if_icmplt", 2),
    /** {@code if_icmpge}: value1, value2 → */
    IF_ICMPGE(        0xa2, "if_icmpge", 2),
    /** {@code if_icmpgt}: value1, value2 → */
    IF_ICMPGT(        0xa3, "if_icmpgt", 2),
    /** {@code if_icmple}: value1, value2 → */
    IF_ICMPLE(        0xa4, "if_icmple", 2),
    /** {@code if_acmpeq}: value1, value2 → */
    IF_ACMPEQ(        0xa5, "if_acmpeq", 2),
    /** {@code if_acmpne}: value1, value2 → */
    IF_ACMPNE(        0xa6, "if_acmpne", 2),
    /** {@code goto}: [no change] */
    GOTO(             0xa7, "goto", 2),
    /** {@code jsr}: → address - deprecated since class file 51 */
    JSR(              0xa8, "jsr", 2),
    /** {@code ret}: [No change] - deprecated since class file 51 */
    RET(              0xa9, "ret", 1),
    /** {@code tableswitch}: index → - the length is computed from its operands */
    TABLESWITCH(      0xaa, "tableswitch", -1),
    /** {@code lookupswitch}: key → - the length is computed from its operands */
    LOOKUPSWITCH(     0xab, "lookupswitch", -1),
    /** {@code ireturn}: value → [empty] */
    IRETURN(          0xac, "ireturn", 0),
    /** {@code lreturn}: value → [empty] */
    LRETURN(          0xad, "lreturn", 0),
    /** {@code freturn}: value → [empty] */
    FRETURN(          0xae, "freturn", 0),
    /** {@code dreturn}: value → [empty] */
    DRETURN(          0xaf, "dreturn", 0),
    /** {@code areturn}: objectref → [empty] */
    ARETURN(          0xb0, "areturn", 0),
    /** {@code return}: → [empty] */
    RETURN(           0xb1, "return", 0),
    /** {@code getstatic}: → value */
    GETSTATIC(        0xb2, "getstatic", 2),
    /** {@code putstatic}: value → */
    PUTSTATIC(        0xb3, "putstatic", 2),
    /** {@code getfield}: objectref → value */
    GETFIELD(         0xb4, "getfield", 2),
    /** {@code putfield}: objectref, value → */
    PUTFIELD(         0xb5, "putfield", 2),
    /** {@code invokevirtual}: objectref, [arg1, arg2, ...] → result */
    INVOKEVIRTUAL(    0xb6, "invokevirtual", 2),
    /** {@code invokespecial}: objectref, [arg1, arg2, ...] → result */
    INVOKESPECIAL(    0xb7, "invokespecial", 2),
    /** {@code invokestatic}: [arg1, arg2, ...] → result */
    INVOKESTATIC(     0xb8, "invokestatic", 2),
    /** {@code invokeinterface}: objectref, [arg1, arg2, ...] → result */
    INVOKEINTERFACE(  0xb9, "invokeinterface", 4),
    /** {@code invokedynamic}: [arg1, arg2, ...] → result */
    INVOKEDYNAMIC(    0xba, "invokedynamic", 4),
    /** {@code new}: → objectref */
    NEW(              0xbb, "new", 2),
    /** {@code newarray}: count → arrayref */
    NEWARRAY(         0xbc, "newarray", 1),
    /** {@code anewarray}: count → arrayref */
    ANEWARRAY(        0xbd, "anewarray", 2),
    /** {@code arraylength}: arrayref → length */
    ARRAYLENGTH(      0xbe, "arraylength", 0),
    /** {@code athrow}: objectref → [empty], objectref */
    ATHROW(           0xbf, "athrow", 0),
    /** {@code checkcast}: objectref → objectref */
    CHECKCAST(        0xc0, "checkcast", 2),
    /** {@code instanceof}: objectref → result */
    INSTANCEOF(       0xc1, "instanceof", 2),
    /** {@code monitorenter}: objectref → */
    MONITORENTER(     0xc2, "monitorenter", 0),
    /** {@code monitorexit}: objectref → */
    MONITOREXIT(      0xc3, "monitorexit", 0),
    /**
     * {@code wide}: [same as for corresponding instructions] - the length is computed from its
     * operands
     */
    WIDE(             0xc4, "wide", -1),
    /** {@code multianewarray}: count1, [count2,...] → arrayref */
    MULTIANEWARRAY(   0xc5, "multianewarray", 3),
    /** {@code ifnull}: value → */
    IFNULL(           0xc6, "ifnull", 2),
    /** {@code ifnonnull}: value → */
    IFNONNULL(        0xc7, "ifnonnull", 2),
    /** {@code goto_w}: [no change] */
    GOTO_W(           0xc8, "goto_w", 4),
    /** {@code jsr_w}: → address - deprecated since class file 51 */
    JSR_W(            0xc9, "jsr_w", 4),
    /** {@code breakpoint}: no stack effect - debugger instruction, never in a class file */
    BREAKPOINT(       0xca, "breakpoint", 0),
    /** {@code impdep1}: no stack effect - debugger instruction, never in a class file */
    IMPDEP1(          0xfe, "impdep1", 0),
    /** {@code impdep2}: no stack effect - debugger instruction, never in a class file */
    IMPDEP2(          0xff, "impdep2", 0);

    /** Opcode to instruction, for the fast path of the scanner ({@code null} = not an opcode). */
    private static final JavaOpcode[] BY_OPCODE = new JavaOpcode[256];

    static {
        for (JavaOpcode instruction : values()) {
            BY_OPCODE[instruction.opcode] = instruction;
        }
    }

    /** The opcode byte, {@code 0x00} … {@code 0xff}. */
    private final int opcode;

    /** The mnemonic as the specification writes it ({@code invokevirtual}). */
    private final String mnemonic;

    /** Operand bytes after the opcode, {@code -1} when the length is computed. */
    private final int operandBytes;

    JavaOpcode(int opcode, String mnemonic, int operandBytes) {
        this.opcode = opcode;
        this.mnemonic = mnemonic;
        this.operandBytes = operandBytes;
    }

    /**
     * Looks an instruction up by its opcode byte.
     *
     * @param opcode the opcode byte ({@code 0} … {@code 255})
     * @return the instruction, or {@code null} when that byte is not an opcode
     */
    public static JavaOpcode of(int opcode) {
        if (opcode < 0 || opcode > 0xff) {
            return null;
        }
        return BY_OPCODE[opcode];
    }

    /**
     * @return the opcode byte
     */
    public int opcode() {
        return opcode;
    }

    /**
     * @return the mnemonic as the specification writes it ({@code invokevirtual})
     */
    public String mnemonic() {
        return mnemonic;
    }

    /**
     * @return the number of operand bytes after the opcode, {@code -1} when the length is computed
     */
    public int operandBytes() {
        return operandBytes;
    }

    /**
     * @return the length of the instruction in bytes, {@code -1} when it is computed
     *         ({@code tableswitch}, {@code lookupswitch}, {@code wide})
     */
    public int length() {
        return operandBytes < 0 ? -1 : 1 + operandBytes;
    }

    /**
     * @return true when the length depends on the instruction's operands
     */
    public boolean variableLength() {
        return operandBytes < 0;
    }

    /**
     * @return true for the five instructions that call a method
     */
    public boolean isInvoke() {
        switch (this) {
            case INVOKEVIRTUAL:
            case INVOKESPECIAL:
            case INVOKESTATIC:
            case INVOKEINTERFACE:
            case INVOKEDYNAMIC:
                return true;
            default:
                return false;
        }
    }

    /**
     * @return true for {@code jsr}, {@code ret} and {@code jsr_w}, which a class file of version 51
     *         or later must not contain
     */
    public boolean isLegacy() {
        return this == JSR || this == RET || this == JSR_W;
    }

    /**
     * @return true for the debugger instructions {@code breakpoint}, {@code impdep1} and
     *         {@code impdep2}
     */
    public boolean isReserved() {
        return this == BREAKPOINT || this == IMPDEP1 || this == IMPDEP2;
    }
}
