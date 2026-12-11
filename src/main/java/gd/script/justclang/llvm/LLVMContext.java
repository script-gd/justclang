package gd.script.justclang.llvm;

import gd.script.justclang.JustClang;
import gd.script.justclang.Target;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Owns the types and IR associated with one LLVM context.
 * Close modules and builders before closing the context. Closing the context
 * invalidates every object obtained from it.
 */
public final class LLVMContext implements AutoCloseable {
    private final JustClang clang;
    private volatile long handle;

    /** Creates a context in the LLVM instance loaded by the given JustClang. */
    public LLVMContext(JustClang clang) {
        this.clang = Objects.requireNonNull(clang, "clang");
        handle = CoreNative.contextCreate();
    }

    public Module createModule(String name) {
        return new Module(this, CoreNative.moduleCreate(handle(), name(name)));
    }

    public Module createModule(String name, Target target) throws IOException {
        String triple = targetTriple(target);
        var module = createModule(name);
        try {
            PassNative.configureModule(module.handle(), triple);
            return module;
        } catch (RuntimeException | Error failure) {
            try {
                module.close();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public Module parseModule(Path input) throws IOException {
        return new Module(this, PassNative.parseModule(handle(), file(input)));
    }

    public IRBuilder createBuilder() {
        return new IRBuilder(this);
    }

    public boolean isClosed() {
        return handle == 0;
    }

    @Override
    public synchronized void close() {
        if (handle != 0) {
            long owned = handle;
            handle = 0;
            CoreNative.contextDispose(owned);
        }
    }

    long handle() {
        long id = handle;
        if (id == 0) {
            throw new IllegalStateException("LLVM context is closed");
        }
        return id;
    }

    void requireContext(LLVMContext actual) {
        if (this != actual) {
            throw new IllegalArgumentException("LLVM objects must belong to the same context");
        }
        handle();
    }

    String targetTriple(Target target) throws IOException {
        handle();
        return clang.llvmTargetTriple(Objects.requireNonNull(target, "target"));
    }

    long check(Value value) {
        requireContext(Objects.requireNonNull(value, "value").context());
        return value.handle();
    }

    long check(Type type) {
        requireContext(Objects.requireNonNull(type, "type").context());
        return type.handle();
    }

    long[] valueHandles(List<? extends Value> values) {
        return values.stream().mapToLong(this::check).toArray();
    }

    long[] typeHandles(List<? extends Type> types) {
        return types.stream().mapToLong(this::check).toArray();
    }

    <T extends Value> List<T> values(long[] ids, Class<T> type) {
        return Arrays.stream(ids).mapToObj(id -> type.cast(Value.wrap(this, id))).toList();
    }

    List<Type> types(long[] ids) {
        return Arrays.stream(ids).mapToObj(id -> Type.wrap(this, id)).toList();
    }

    static String name(String name) {
        Objects.requireNonNull(name, "name");
        if (name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("LLVM names cannot contain NUL");
        }
        return name;
    }

    static String file(Path path) {
        return Objects.requireNonNull(path, "path").toAbsolutePath().normalize().toString();
    }
}
