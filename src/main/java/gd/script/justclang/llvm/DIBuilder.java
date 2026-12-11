package gd.script.justclang.llvm;

import java.util.List;
import java.util.Objects;

/** Builds source-level debug information for one LLVM module. */
public final class DIBuilder implements AutoCloseable {
    private static final int SUBPROGRAM_DEFINITION = 1 << 3;

    private final Module module;
    private final LLVMContext context;
    private volatile long handle;

    public DIBuilder(Module module) {
        this(module, null);
    }

    /** Continues building an existing compile unit that belongs to this module. */
    public DIBuilder(Module module, DICompileUnit compileUnit) {
        this.module = Objects.requireNonNull(module, "module");
        this.context = module.getContext();
        this.handle = DebugNative.openBuilder(module.handle(), optionalMetadata(compileUnit));
    }

    public Module getModule() {
        return module;
    }

    public boolean isClosed() {
        return handle == 0 || module.isClosed();
    }

    private long handle() {
        long id = handle;
        if (id == 0) throw new IllegalStateException("LLVM DIBuilder is closed");
        return id;
    }

    private long metadata(Metadata item) {
        context.requireContext(Objects.requireNonNull(item, "metadata").getContext());
        return item.handle();
    }

    private long optionalMetadata(Metadata item) {
        return item == null ? 0 : metadata(item);
    }

    /** Resolves retained variables and types before writing or optimizing the module. */
    public void finalizeDebugInfo() {
        DebugNative.finalizeBuilder(module.handle(), handle());
    }

    public void finalizeSubprogram(DISubprogram subprogram) {
        DebugNative.finalizeSubprogram(module.handle(), handle(), metadata(subprogram));
    }

    /** Finalizes pending debug information and releases this builder. */
    @Override
    public synchronized void close() {
        if (handle != 0) {
            long owned = handle;
            handle = 0;
            if (!module.isClosed()) DebugNative.closeBuilder(module.handle(), owned);
        }
    }

    /** Sets this module's LLVM debug metadata version and DWARF version flags. */
    public void enableDwarf(int version) {
        DebugNative.enableDwarf(module.handle(), handle(), version);
    }

    public DIFile createFile(String filename, String directory) {
        long id = DebugNative.createFile(module.handle(), handle(), LLVMContext.name(filename),
                LLVMContext.name(directory));
        return new DIFile(context, id);
    }

    /** Creates a compile unit using a DWARF source language code. */
    public DICompileUnit createCompileUnit(int language, DIFile file, String producer, boolean optimized) {
        return createCompileUnit(language, file, producer, optimized, "", 0, DICompileUnit.EmissionKind.FULL_DEBUG);
    }

    public DICompileUnit createCompileUnit(int language, DIFile file, String producer, boolean optimized,
                                           String flags, int runtimeVersion, DICompileUnit.EmissionKind emissionKind) {
        long id = DebugNative.createCompileUnit(module.handle(), handle(), language, metadata(file),
                LLVMContext.name(producer), optimized, LLVMContext.name(flags), runtimeVersion,
                Objects.requireNonNull(emissionKind, "emissionKind").ordinal());
        return new DICompileUnit(context, id);
    }

    /** Creates a scalar debug type with a DWARF encoding code. */
    public DIBasicType createBasicType(String name, long sizeInBits, int encoding) {
        return createBasicType(name, sizeInBits, encoding, 0);
    }

    public DIBasicType createBasicType(String name, long sizeInBits, int encoding, int flags) {
        long id = DebugNative.createBasicType(module.handle(), handle(), LLVMContext.name(name),
                sizeInBits, encoding, flags);
        return new DIBasicType(context, id);
    }

    /** A null pointee denotes a pointer to void. */
    public DIDerivedType createPointerType(DIType pointee, long sizeInBits) {
        return createPointerType(pointee, sizeInBits, 0, -1, "");
    }

    /** An address space of -1 leaves the DWARF address space unspecified. */
    public DIDerivedType createPointerType(DIType pointee, long sizeInBits, int alignInBits,
                                          int addressSpace, String name) {
        long id = DebugNative.createPointerType(module.handle(), handle(), optionalMetadata(pointee),
                sizeInBits, alignInBits, addressSpace, LLVMContext.name(name));
        return new DIDerivedType(context, id);
    }

    /** Creates a const, volatile, restrict or atomic qualifier using its DWARF tag. */
    public DIDerivedType createQualifiedType(int dwarfTag, DIType base) {
        long id = DebugNative.createQualifiedType(module.handle(), handle(), dwarfTag, optionalMetadata(base));
        return new DIDerivedType(context, id);
    }

    /** The first entry describes the return type. A null entry can denote void or varargs. */
    public DISubroutineType createSubroutineType(List<? extends DIType> types) {
        return createSubroutineType(types, 0, 0);
    }

    public DISubroutineType createSubroutineType(List<? extends DIType> types,
                                                int flags, int callingConvention) {
        long[] operands = types.stream().mapToLong(this::optionalMetadata).toArray();
        long id = DebugNative.createSubroutineType(module.handle(), handle(), operands, flags, callingConvention);
        return new DISubroutineType(context, id);
    }

    public DIDerivedType createMemberType(DIScope scope, String name, DIFile file, int line, long sizeInBits,
                                        int alignInBits, long offsetInBits, int flags, DIType type) {
        long id = DebugNative.createMemberType(module.handle(), handle(), metadata(scope), LLVMContext.name(name),
                optionalMetadata(file), line, sizeInBits, alignInBits, offsetInBits, flags, metadata(type));
        return new DIDerivedType(context, id);
    }

    public DICompositeType createStructType(DIScope scope, String name, DIFile file, int line, long sizeInBits,
                                           int alignInBits, int flags, DIType derivedFrom,
                                           List<? extends DINode> members, String identifier) {
        long[] nodes = members.stream().mapToLong(this::metadata).toArray();
        long id = DebugNative.createStructType(module.handle(), handle(), metadata(scope), LLVMContext.name(name),
                optionalMetadata(file), line, sizeInBits, alignInBits, flags, optionalMetadata(derivedFrom),
                nodes, LLVMContext.name(identifier));
        return new DICompositeType(context, id);
    }

    public DICompositeType createArrayType(long sizeInBits, int alignInBits, DIType element, long... dimensions) {
        long id = DebugNative.createArrayType(module.handle(), handle(), sizeInBits, alignInBits, metadata(element),
                Objects.requireNonNull(dimensions, "dimensions"), false);
        return new DICompositeType(context, id);
    }

    public DICompositeType createVectorType(long sizeInBits, int alignInBits, DIType element, long dimension) {
        long id = DebugNative.createArrayType(module.handle(), handle(), sizeInBits, alignInBits, metadata(element),
                new long[] { dimension }, true);
        return new DICompositeType(context, id);
    }

    public DISubprogram createFunction(DIScope scope, String name, String linkageName,
                                        DIFile file, int line, DISubroutineType type,
                                        int scopeLine, boolean definition) {
        return createFunction(scope, name, linkageName, file, line, type, scopeLine,
                0, definition ? SUBPROGRAM_DEFINITION : 0);
    }

    /** Uses the LLVM DINode and DISubprogram flag masks. */
    public DISubprogram createFunction(DIScope scope, String name, String linkageName,
                                       DIFile file, int line, DISubroutineType type,
                                       int scopeLine, int flags, int subprogramFlags) {
        long id = DebugNative.createFunction(module.handle(), handle(), metadata(scope), LLVMContext.name(name),
                LLVMContext.name(linkageName), optionalMetadata(file), line, metadata(type), scopeLine,
                flags, subprogramFlags);
        return new DISubprogram(context, id);
    }

    public DILexicalBlock createLexicalBlock(DILocalScope scope, DIFile file, int line, int column) {
        long id = DebugNative.createLexicalBlock(module.handle(), handle(), metadata(scope), optionalMetadata(file),
                line, column);
        return new DILexicalBlock(context, id);
    }

    public DILocalVariable createAutoVariable(DILocalScope scope, String name, DIFile file,
                                               int line, DIType type) {
        return createAutoVariable(scope, name, file, line, type, false, 0, 0);
    }

    public DILocalVariable createAutoVariable(DILocalScope scope, String name, DIFile file,
                                               int line, DIType type, boolean alwaysPreserve,
                                               int flags, int alignInBits) {
        return createLocalVariable(scope, name, 0, file, line, type, alwaysPreserve, flags, alignInBits);
    }

    /** The argument number starts at one. */
    public DILocalVariable createParameterVariable(DILocalScope scope, String name, int argument,
                                                     DIFile file, int line, DIType type) {
        return createParameterVariable(scope, name, argument, file, line, type, false, 0);
    }

    public DILocalVariable createParameterVariable(DILocalScope scope, String name, int argument,
                                                     DIFile file, int line, DIType type,
                                                     boolean alwaysPreserve, int flags) {
        if (argument <= 0) throw new IllegalArgumentException("Debug parameter indices start at one");
        return createLocalVariable(scope, name, argument, file, line, type, alwaysPreserve, flags, 0);
    }

    private DILocalVariable createLocalVariable(DILocalScope scope, String name, int argument,
                                                 DIFile file, int line, DIType type,
                                                 boolean alwaysPreserve, int flags, int alignInBits) {
        long id = DebugNative.createLocalVariable(module.handle(), handle(), metadata(scope), LLVMContext.name(name),
                argument, optionalMetadata(file), line, metadata(type), alwaysPreserve, flags, alignInBits);
        return new DILocalVariable(context, id);
    }

    /** Creates a DWARF expression from opcode and operand words. */
    public DIExpression createExpression(long... operations) {
        long id = DebugNative.createExpression(module.handle(), handle(), Objects.requireNonNull(operations,
                "operations"));
        return new DIExpression(context, id);
    }

    public DIGlobalVariableExpression createGlobalVariableExpression(DIScope scope, String name,
            String linkageName, DIFile file, int line, DIType type, boolean local,
            boolean definition, DIExpression expression, int alignInBits) {
        long id = DebugNative.createGlobalVariableExpression(module.handle(), handle(), metadata(scope),
                LLVMContext.name(name), LLVMContext.name(linkageName), optionalMetadata(file), line, metadata(type),
                local, definition, optionalMetadata(expression), alignInBits);
        return new DIGlobalVariableExpression(context, id);
    }

    public void addDebugInfo(GlobalVariable global, DIGlobalVariableExpression expression) {
        DebugNative.addGlobalDebugInfo(module.handle(), handle(), context.check(global), metadata(expression));
    }

    public void insertDeclare(Value storage, DILocalVariable variable, DIExpression expression,
                              DILocation location, Instruction before) {
        insertVariableRecord(storage, variable, expression, location, before, true);
    }

    public void insertDeclare(Value storage, DILocalVariable variable, DIExpression expression,
                              DILocation location, BasicBlock block) {
        insertVariableRecord(storage, variable, expression, location, block, true);
    }

    public void insertDbgValueIntrinsic(Value value, DILocalVariable variable, DIExpression expression,
                                        DILocation location, Instruction before) {
        insertVariableRecord(value, variable, expression, location, before, false);
    }

    public void insertDbgValueIntrinsic(Value value, DILocalVariable variable, DIExpression expression,
                                        DILocation location, BasicBlock block) {
        insertVariableRecord(value, variable, expression, location, block, false);
    }

    private void insertVariableRecord(Value value, DILocalVariable variable, DIExpression expression,
                                      DILocation location, Value position, boolean declare) {
        DebugNative.insertVariableRecord(module.handle(), handle(), context.check(value), metadata(variable),
                metadata(expression), metadata(location), context.check(position), declare);
    }
}
