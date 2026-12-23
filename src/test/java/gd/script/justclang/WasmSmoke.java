package gd.script.justclang;

import gd.script.justclang.llvm.OptimizationLevel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

final class WasmSmoke {
    private WasmSmoke() {}

    static void test(JustClang clang, Target target, boolean bundled, Path dir) throws IOException {
        Path main = dir.resolve("answer.c");
        Path helper = dir.resolve("helper.c");
        Path obj = dir.resolve("answer.o");
        Path lib = dir.resolve("libhelper.a");
        Path member = dir.resolve("helper.o");
        Path text = dir.resolve("answer.ll");
        Path bc = dir.resolve("answer.bc");
        Path wasm = dir.resolve("answer.wasm");
        Path out = dir.resolve("async.wasm");
        boolean side = target == Target.WASM32_EMSCRIPTEN;
        String headers = !bundled ? "" : "#include <stdint.h>\n"
                + (side ? "#include <string.h>\n#include <stdlib.h>\n#include <math.h>\n" : "");
        Files.writeString(main, headers + """
                #if !defined(__wasm32__) || __SIZEOF_POINTER__ != 4
                #error wrong architecture
                #endif
                extern int twice(int);
                int answer(void) { return twice(21); }
                """);
        Files.writeString(helper, "int twice(int n) { return n * 2; }\n");
        if (!clang.llvmTargetTriple(target).startsWith("wasm32-")) throw new AssertionError(target);
        check(clang.compile(new CompileRequest(target, helper, member)));
        check(clang.createArchive(new ArchiveRequest(target, lib, List.of(member))));
        check(clang.emitLlvmIr(new CompileRequest(target, main, text)));
        check(clang.emitLlvmIr(new CompileRequest(target, main, bc), IrFormat.BITCODE));
        try (var context = clang.llvmContext(); var module = context.parseModule(text)) {
            if (module.dataLayout().getPointerSizeInBits(0) != 32) throw new AssertionError(target);
            module.optimize(OptimizationLevel.O2);
        }
        for (var input : List.of(text, bc)) {
            check(clang.compileLlvmIr(new CompileRequest(target, input, obj)));
            check(clang.link(new LinkRequest(target, OutputKind.EXECUTABLE, wasm,
                    List.of(obj, lib), List.of("--export=answer"))));
        }
        var bad = clang.link(new LinkRequest(target, OutputKind.EXECUTABLE, wasm,
                List.of(obj, lib), List.of("--export=missing_export")));
        if (bad.succeeded() || !bad.canRunAgain()) throw new AssertionError(bad);
        var link = new LinkRequest(target, side ? OutputKind.SHARED_LIBRARY : OutputKind.EXECUTABLE,
                wasm, List.of(bc, lib), List.of("--export=answer"));
        // The second bitcode link needs a fresh lldWasm LTO state.
        check(clang.link(link));
        check(clang.link(link));
        byte[] bytes = Files.readAllBytes(wasm);
        if (bytes.length < 8 || !HexFormat.of().formatHex(bytes, 0, 8).equals("0061736d01000000")) {
            throw new AssertionError("Bad Wasm header");
        }
        var options = AsyncifyOptions.builder().ignoreImports(true).ignoreIndirectCalls(true)
                .addFunction("answer").build();
        var request = new AsyncifyRequest(wasm, out, options);
        check(clang.asyncify(request));
        byte[] expected = Files.readAllBytes(out);
        String result = new String(expected, StandardCharsets.ISO_8859_1);
        if (!result.contains("asyncify_start_unwind") || !result.contains("asyncify_stop_rewind")
                || (side && !result.contains("dylink.0"))) throw new AssertionError("Missing Wasm metadata");
        Path broken = dir.resolve("bad.wasm");
        for (String hex : List.of("0061736d0100000001040160",
                "0061736d01000000010401600000030201000a0601040012000b")) {
            Files.write(broken, HexFormat.of().parseHex(hex));
            var error = clang.asyncify(new AsyncifyRequest(broken, out));
            if (error.succeeded() || !error.canRunAgain() || error.diagnostics().isBlank()
                    || !Arrays.equals(expected, Files.readAllBytes(out))) throw new AssertionError(error);
            if (!Arrays.equals(expected, clang.asyncify(bytes, options))) throw new AssertionError("Retry failed");
        }
        check(clang.compile(new CompileRequest(target, helper, member)));
        System.out.println("JUSTCLANG_WASM_OK " + target.id());
    }

    private static void check(ToolResult result) {
        if (!result.succeeded()) throw new AssertionError(result);
    }
}
