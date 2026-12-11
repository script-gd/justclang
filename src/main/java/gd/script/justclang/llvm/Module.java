package gd.script.justclang.llvm;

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

    public boolean isClosed() {
        return handle == 0 || context.isClosed();
    }

    @Override
    public synchronized void close() {
        if (handle != 0) {
            long owned = handle;
            handle = 0;
            if (!context.isClosed()) {
                CoreNative.moduleDispose(owned);
            }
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
}
