# LLVM Java binding checklist

Use this checklist when adding a type, instruction, analysis, pass, or native entry point to `gd.script.justclang.llvm`.

## Java API

- [ ] Match the LLVM 22.1.8 C++ object model, method name, argument order, and return type. Use Java naming conventions, overloads, enums, and collections.
- [ ] Preserve LLVM semantics. For example, `IRBuilder.createAdd` returns `Value` because the builder may fold the operation to a constant. Loads, GEPs, and calls accept explicit types for opaque pointers.
- [ ] Use `AutoCloseable` for owning objects. Keep borrowed handles private and check their context, type, and lifetime at the native boundary.
- [ ] Make mutation and ownership transfers explicit. A deleted value invalidates its Java handle. A replacement changes the uses of the old value while retaining the identities of the two values.
- [ ] Work with the selected target's actual triple and data layout. Support `Path` for parsing and writing LLVM assembly and bitcode, then use the existing compilation and link requests.
- [ ] Return in-memory output in Java-owned storage. Serialize before writing to a caller-owned buffer or stream. Run stream callbacks outside the native recovery and serialization scope.

## JNI and LLVM

- [ ] Call the pinned LLVM C++ implementation through JNI in the existing JustClang native library. Register typed JNI methods and audit the exports on ELF, Mach-O, and PE.
- [ ] Marshal lists, strings, enums, and numeric widths at the JNI boundary. Keep C++ templates, iterators, and borrowed views inside native code.
- [ ] Share the compiler and linker's serialization, target initialization, fatal recovery, and poisoned state. Avoid additional worker threads for fine-grained IR calls.
- [ ] Validate operands, insert points, and positions before reaching LLVM assertions. Preserve parser, verifier, and pipeline diagnostics, including I/O errors.
- [ ] Apply the function ABI at declarations and call sites. Validate intrinsic overloads with LLVM's intrinsic registry, and use the module data layout for ABI queries.
- [ ] Release debug builders before their modules. Finalize debug information before verification, optimization, or serialization.
- [ ] Use LLVM's new pass manager for module and function pipelines. Register and connect analyses within each native run. Reacquire borrowed IR and analysis state after transformations that can invalidate it.
- [ ] Run Java pass callbacks synchronously between native stages with the pipeline holding exclusive access. Keep LLVM crash-recovery jump targets within individual native calls. Scope analysis access to the callback and its thread.
- [ ] Verify IR after Java callbacks and apply their `PreservedAnalyses` to the active LLVM analysis managers. Stop the pipeline on the original Java exception.
- [ ] Keep native exports and linked components explicit. Measure changes using stripped native libraries and the assembled distribution.

## Tests

- [ ] Test Java API contracts, JNI method registration, and failure propagation.
- [ ] Exercise type and value creation, instructions, control flow, uses, module I/O, and module and function optimizers. Include cross-context inputs, closed handles, and errors followed by a valid operation. Compare in-memory IR and bitcode with the bytes written to disk.
- [ ] Check calling conventions, operand bundles, explicit layout, atomics, specialized control flow, and debug metadata through the verifier and a bitcode round trip.
- [ ] Compile Java-built IR into a native library and executable. Check the binary format and target on all six cross targets, and run the host artifacts.
- [ ] Mix Java and native passes in both manager types. Check ordering, cache invalidation, expired analysis handles, callback exceptions, and verification before the next pass runs.
- [ ] Run the GDCC-generated extension fixture through Clang, Java LLVM optimization, JustClang code generation, and LLD. Check the extension entry point and run the Linux x64 extension in Godot.
- [ ] Run native tests with the six staged libraries. Run the bundled tests with the fat JAR and a host-trimmed JAR. Verify that JVM signal dispositions survive the test operations.
