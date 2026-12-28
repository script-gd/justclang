package gd.script.justclang.llvm;

import gd.script.justclang.BitcodeLtoInfo;
import gd.script.justclang.IrFormat;
import gd.script.justclang.Target;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** An LLVM module that owns its functions and global variables. */
public final class Module implements AutoCloseable {
    private final LLVMContext context;
    private volatile long handle;

    Module(LLVMContext context, long handle) {
        this.context = context;
        this.handle = handle;
    }

    public LLVMContext getContext() {
        return context;
    }

    public String getName() {
        return CoreNative.moduleName(handle());
    }

    public String getTargetTriple() {
        return PassNative.moduleTriple(handle());
    }

    public String getDataLayout() {
        return PassNative.moduleDataLayout(handle());
    }

    /** Sets the triple and data layout from this JustClang instance's target profile. */
    public void setTarget(Target target) throws IOException {
        PassNative.configureModule(handle(), context.targetTriple(target));
    }

    /** Returns null when the module does not contain the named function. */
    public Function getFunction(String name) {
        return (Function) Value.wrap(context, CoreNative.moduleFunction(handle(), LLVMContext.name(name)));
    }

    /** Returns null when the module does not contain the named global variable. */
    public GlobalVariable getGlobalVariable(String name) {
        return (GlobalVariable) Value.wrap(context, CoreNative.moduleGlobal(handle(), LLVMContext.name(name)));
    }

    public List<Function> functions() {
        return context.values(CoreNative.moduleFunctions(handle()), Function.class);
    }

    public List<GlobalVariable> globals() {
        return context.values(CoreNative.moduleGlobals(handle()), GlobalVariable.class);
    }

    /** Returns null when this module lacks the named metadata node. */
    public NamedMDNode getNamedMetadata(String name) {
        return NamedMDNode.get(this, name);
    }

    public NamedMDNode getOrInsertNamedMetadata(String name) {
        return NamedMDNode.getOrInsert(this, name);
    }

    /** Creates an empty pipeline bound to this module. Add stages in execution order, then call run(). */
    public ModulePassManager passManager() {
        return new ModulePassManager(this);
    }

    /** Runs LLVM's default per-module pipeline at the requested level, in place. */
    public void optimize(OptimizationLevel level) {
        passManager().addDefaultPipeline(level).run();
    }

    /** Throws with LLVM's verifier diagnostics if this module is invalid. */
    public void verify() {
        String diagnostic = PassNative.verifyModule(handle());
        if (!diagnostic.isEmpty()) {
            throw new IllegalStateException(diagnostic);
        }
    }

    public void write(Path output, IrFormat format) throws IOException {
        PassNative.writeModule(handle(), LLVMContext.file(output),
                Objects.requireNonNull(format, "format") == IrFormat.BITCODE);
    }

    /** Returns the textual LLVM assembly of this module. */
    public String print() {
        return PassNative.printModule(handle());
    }

    /**
     * Returns a read-only snapshot at position zero. The buffer remains valid after
     * the module or context closes. Text is encoded as UTF-8.
     */
    public ByteBuffer toByteBuffer(IrFormat format) {
        return ByteBuffer.wrap(serialize(format)).asReadOnlyBuffer();
    }

    /**
     * Writes the IR starting at the destination's current position and advances it
     * by the number of bytes written. An undersized buffer is left untouched.
     * Text is encoded as UTF-8.
     */
    public void write(ByteBuffer output, IrFormat format) {
        Objects.requireNonNull(output, "output").put(serialize(format));
    }

    /**
     * Writes the IR to a caller-owned stream. Text is encoded as UTF-8.
     * The caller controls when to flush or close the stream.
     */
    public void write(OutputStream output, IrFormat format) throws IOException {
        Objects.requireNonNull(output, "output").write(serialize(format));
    }

    private byte[] serialize(IrFormat format) {
        return PassNative.serializeModule(handle(),
                Objects.requireNonNull(format, "format") == IrFormat.BITCODE);
    }

    /**
     * Writes single-module ThinLTO bitcode with a summary and module hash.
     * Run the desired pre-link pipeline first, for example
     * {@code module.passManager().addPass("thinlto-pre-link<O2>").run()}.
     * The writer works on a copy and requires a target and its data layout.
     * Full LTO, split LTO units and unified LTO are unsupported here.
     */
    public void writeThinLtoBitcode(Path output) throws IOException {
        PassNative.writeThinLtoBitcode(handle(), LLVMContext.file(output));
    }

    /** As {@link #writeThinLtoBitcode(Path)}, leaving the stream open and unflushed. */
    public void writeThinLtoBitcode(OutputStream output) throws IOException {
        Objects.requireNonNull(output, "output").write(PassNative.serializeThinLtoBitcode(handle()));
    }

    /**
     * Writes the same bytes as {@link #writeThinLtoBitcode(Path)} at the current
     * position. An undersized buffer is left untouched.
     */
    public void writeThinLtoBitcode(ByteBuffer output) {
        Objects.requireNonNull(output, "output").put(PassNative.serializeThinLtoBitcode(handle()));
    }

    /** Returns a read-only ThinLTO snapshot that remains valid after this module closes. */
    public ByteBuffer toThinLtoByteBuffer() {
        return ByteBuffer.wrap(PassNative.serializeThinLtoBitcode(handle())).asReadOnlyBuffer();
    }

    /**
     * Reads the LTO records of a single bitcode module after JustClang has been
     * opened. This does not parse or verify the function bodies.
     */
    public static BitcodeLtoInfo inspectBitcode(Path input) throws IOException {
        return PassNative.inspectBitcode(LLVMContext.file(input));
    }

    public boolean isClosed() {
        return handle == 0 || context.isClosed();
    }

    @Override
    public void close() {
        long owned = handle;
        if (owned != 0) {
            if (!context.isClosed()) {
                CoreNative.moduleDispose(owned);
            }
            handle = 0;
        }
    }

    LLVMContext context() {
        return context;
    }

    long handle() {
        context.handle();
        long id = handle;
        if (id == 0) {
            throw new IllegalStateException("LLVM module is closed");
        }
        return id;
    }

    /** Returns a snapshot of the target data layout for ABI queries. */
    public DataLayout dataLayout() {
        return new DataLayout(getDataLayout());
    }

    public void setDataLayout(String specification) {
        SymbolsNative.setModuleText(handle(), 5, LLVMContext.name(specification));
    }

    public void setDataLayout(DataLayout layout) {
        setDataLayout(Objects.requireNonNull(layout, "layout").getStringRepresentation());
    }

    public void setTargetTriple(String triple) {
        SymbolsNative.setModuleText(handle(), 4, LLVMContext.name(triple));
    }

    public void setModuleIdentifier(String name) {
        SymbolsNative.setModuleText(handle(), 3, LLVMContext.name(name));
    }

    public String getSourceFileName() {
        return SymbolsNative.moduleText(handle(), 0);
    }

    public void setSourceFileName(String name) {
        SymbolsNative.setModuleText(handle(), 0, LLVMContext.name(name));
    }

    public String getModuleInlineAsm() {
        return SymbolsNative.moduleText(handle(), 1);
    }

    public void setModuleInlineAsm(String assembly) {
        SymbolsNative.setModuleText(handle(), 1, LLVMContext.name(assembly));
    }

    public void appendModuleInlineAsm(String assembly) {
        SymbolsNative.setModuleText(handle(), 2, LLVMContext.name(assembly));
    }

    /** Returns the named function, global, alias or ifunc, or null. */
    public GlobalValue getNamedValue(String name) {
        return (GlobalValue) Value.wrap(context, SymbolsNative.namedValue(handle(), LLVMContext.name(name)));
    }

    /** Returns or declares a function with the requested signature. */
    public FunctionCallee getOrInsertFunction(String name, FunctionType type) {
        long id = SymbolsNative.getOrInsertFunction(handle(), LLVMContext.name(name), context.check(type));
        return new FunctionCallee(type, Value.wrap(context, id));
    }

    public List<GlobalAlias> aliases() {
        return context.values(SymbolsNative.moduleSymbols(handle(), false), GlobalAlias.class);
    }

    public List<GlobalIFunc> ifuncs() {
        return context.values(SymbolsNative.moduleSymbols(handle(), true), GlobalIFunc.class);
    }

    /** Returns an existing COMDAT group, or null. */
    public Comdat getComdat(String name) {
        long id = handle();
        String key = LLVMContext.name(name);
        return SymbolsNative.moduleComdat(id, key, false) ? new Comdat(context, id, key) : null;
    }

    public Comdat getOrInsertComdat(String name) {
        long id = handle();
        String key = LLVMContext.name(name);
        SymbolsNative.moduleComdat(id, key, true);
        return new Comdat(context, id, key);
    }

    public void addModuleFlag(ModuleFlagBehavior behavior, String name, int value) {
        SymbolsNative.setModuleFlag(handle(), Objects.requireNonNull(behavior, "behavior").id(),
                LLVMContext.name(name), 0, value, false);
    }

    public void addModuleFlag(ModuleFlagBehavior behavior, String name, Metadata value) {
        context.requireContext(Objects.requireNonNull(value, "value").getContext());
        SymbolsNative.setModuleFlag(handle(), Objects.requireNonNull(behavior, "behavior").id(),
                LLVMContext.name(name), value.handle(), 0, false);
    }

    public void setModuleFlag(ModuleFlagBehavior behavior, String name, int value) {
        SymbolsNative.setModuleFlag(handle(), Objects.requireNonNull(behavior, "behavior").id(),
                LLVMContext.name(name), 0, value, true);
    }

    public void setModuleFlag(ModuleFlagBehavior behavior, String name, Metadata value) {
        context.requireContext(Objects.requireNonNull(value, "value").getContext());
        SymbolsNative.setModuleFlag(handle(), Objects.requireNonNull(behavior, "behavior").id(),
                LLVMContext.name(name), value.handle(), 0, true);
    }

    /** Returns a module flag's metadata value, or null. */
    public Metadata getModuleFlag(String name) {
        return Metadata.wrap(context, SymbolsNative.moduleFlag(handle(), LLVMContext.name(name)));
    }

    public Function getOrInsertIntrinsicDeclaration(String intrinsic, List<? extends Type> overloadTypes) {
        return Intrinsic.getOrInsertDeclaration(this, intrinsic, overloadTypes);
    }

    public Function getOrInsertIntrinsicDeclaration(String intrinsic) {
        return Intrinsic.getOrInsertDeclaration(this, intrinsic);
    }
}
