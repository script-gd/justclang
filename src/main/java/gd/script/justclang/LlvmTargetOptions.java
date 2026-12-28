package gd.script.justclang;

import gd.script.justclang.llvm.Attribute;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.ModuleFlagBehavior;
import gd.script.justclang.llvm.ValueAsMetadata;

import java.util.List;
import java.util.Objects;

/**
 * Clang target settings reusable across LLVM contexts. Empty strings mean an
 * unspecified function attribute. PIC and PIE levels use LLVM's values 0, 1 and 2.
 * This describes code generation, not C type lowering or the calling convention.
 */
public record LlvmTargetOptions(String triple, String dataLayout, String cpu, String tuneCpu,
                                String features, int picLevel, int pieLevel) {
    public LlvmTargetOptions {
        if (Options.argument(triple).isBlank() || Options.argument(dataLayout).isBlank()) {
            throw new IllegalArgumentException("Expected a target triple and data layout");
        }
        Options.argument(cpu);
        Options.argument(tuneCpu);
        Options.argument(features);
        if (picLevel < 0 || picLevel > 2 || pieLevel < 0 || pieLevel > 2) {
            throw new IllegalArgumentException("Expected PIC and PIE levels from 0 to 2");
        }
    }

    /** Copies the effective settings of a representative C definition, without retaining any handles. */
    public static LlvmTargetOptions from(Module module, String functionName) {
        var function = Objects.requireNonNull(module, "module").getFunction(functionName);
        if (function == null || function.isDeclaration()) {
            throw new IllegalArgumentException("Expected a function definition: " + functionName);
        }
        return new LlvmTargetOptions(module.getTargetTriple(), module.getDataLayout(),
                attribute(function, "target-cpu"), attribute(function, "tune-cpu"),
                attribute(function, "target-features"), level(module, "PIC Level"), level(module, "PIE Level"));
    }

    /**
     * Fills in missing settings on a module and its current definitions before optimization.
     * Existing incompatible settings are rejected before making changes.
     */
    public void applyTo(Module module) {
        Objects.requireNonNull(module, "module");
        check("target triple", module.getTargetTriple(), triple);
        check("data layout", module.getDataLayout(), dataLayout);
        checkLevel(module, "PIC Level", picLevel);
        checkLevel(module, "PIE Level", pieLevel);
        List<Function> definitions = module.functions().stream().filter(f -> !f.isDeclaration()).toList();
        for (var function : definitions) {
            check("target-cpu", attribute(function, "target-cpu"), cpu);
            check("tune-cpu", attribute(function, "tune-cpu"), tuneCpu);
            check("target-features", attribute(function, "target-features"), features);
        }
        if (module.getTargetTriple().isEmpty()) module.setTargetTriple(triple);
        if (module.getDataLayout().isEmpty()) module.setDataLayout(dataLayout);
        if (picLevel != 0 && module.getModuleFlag("PIC Level") == null) {
            module.addModuleFlag(ModuleFlagBehavior.MIN, "PIC Level", picLevel);
        }
        if (pieLevel != 0 && module.getModuleFlag("PIE Level") == null) {
            module.addModuleFlag(ModuleFlagBehavior.MAX, "PIE Level", pieLevel);
        }
        for (var function : definitions) {
            add(function, "target-cpu", cpu);
            add(function, "tune-cpu", tuneCpu);
            add(function, "target-features", features);
        }
    }

    private static int level(Module module, String key) {
        var flag = module.getModuleFlag(key);
        if (flag == null) return 0;
        if (flag instanceof ValueAsMetadata metadata && metadata.getValue() instanceof ConstantInt value) {
            return value.getUnsignedValue().intValueExact();
        }
        throw new IllegalArgumentException("Expected an integer module flag: " + key);
    }

    private static void checkLevel(Module module, String key, int expected) {
        if (module.getModuleFlag(key) != null && level(module, key) != expected) {
            throw new IllegalArgumentException("Incompatible module flag: " + key);
        }
    }

    private static void check(String key, String current, String expected) {
        if (!current.isEmpty() && !current.equals(expected)) {
            throw new IllegalArgumentException("Incompatible " + key + ": " + current);
        }
    }

    private static String attribute(Function function, String key) {
        var value = function.getFnAttr(key);
        return value == null ? "" : value.getValueAsString();
    }

    private static void add(Function function, String key, String value) {
        if (!value.isEmpty() && function.getFnAttr(key) == null) {
            function.addFnAttr(Attribute.get(function.getContext(), key, value));
        }
    }
}
