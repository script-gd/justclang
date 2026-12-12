package gd.script.justclang;

import gd.script.justclang.llvm.AtomicOrdering;
import gd.script.justclang.llvm.AtomicRmwOperation;
import gd.script.justclang.llvm.Attribute;
import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.BlockAddress;
import gd.script.justclang.llvm.CallingConvention;
import gd.script.justclang.llvm.Cloning;
import gd.script.justclang.llvm.Constant;
import gd.script.justclang.llvm.ConstantExpr;
import gd.script.justclang.llvm.ConstantInt;
import gd.script.justclang.llvm.DIBuilder;
import gd.script.justclang.llvm.DILocation;
import gd.script.justclang.llvm.FPExceptionBehavior;
import gd.script.justclang.llvm.FPRoundingMode;
import gd.script.justclang.llvm.FastMathFlag;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionType;
import gd.script.justclang.llvm.GEPNoWrapFlag;
import gd.script.justclang.llvm.GlobalAlias;
import gd.script.justclang.llvm.GlobalIFunc;
import gd.script.justclang.llvm.GlobalValue;
import gd.script.justclang.llvm.GlobalVariable;
import gd.script.justclang.llvm.IRBuilder;
import gd.script.justclang.llvm.InlineAsm;
import gd.script.justclang.llvm.Intrinsic;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.MDNode;
import gd.script.justclang.llvm.MDString;
import gd.script.justclang.llvm.MetadataAsValue;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.ModuleFlagBehavior;
import gd.script.justclang.llvm.OperandBundleDef;
import gd.script.justclang.llvm.PointerType;
import gd.script.justclang.llvm.StructType;
import gd.script.justclang.llvm.TailCallKind;
import gd.script.justclang.llvm.Type;
import gd.script.justclang.llvm.VectorType;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

final class IrExtendedSmoke {
    private IrExtendedSmoke() {}

    static void run(JustClang clang, Path work) throws Exception {
        testCallAbi(clang, work);
        testIntrinsics(clang, work);
        testSymbols(clang, work);
        testControlFlowAndUses(clang, work);
        testAdditionalInstructions(clang, work);
        testBuilderStateAndFlags(clang, work);
        testDebugInformation(clang, work);
        System.out.println("JustClang extended LLVM IR construction OK");
    }

    private static void testCallAbi(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("extended_abi");
             var builder = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var pointer = PointerType.get(context, 0);
            var signature = FunctionType.get(i32, List.of(pointer), false);
            var callee = Function.create(signature, Linkage.EXTERNAL, "callee", module);
            require(module.getOrInsertFunction("callee", signature).getCallee().equals(callee),
                    "getOrInsertFunction reuses the matching declaration");
            callee.setCallingConv(CallingConvention.FAST);
            var aligned = Attribute.get(context, "align", 8L);
            callee.addParamAttr(0, aligned);
            require(callee.getCallingConv().equals(CallingConvention.FAST), "function calling convention");
            require(callee.getParamAttr(0, "align").toString().equals("align 8"), "numeric alignment attribute");

            var caller = Function.create(signature, Linkage.EXTERNAL, "caller", module);
            caller.setCallingConv(CallingConvention.FAST);
            builder.setInsertPoint(BasicBlock.create(context, "entry", caller));
            var argument = caller.getArg(0);
            var bundle = new OperandBundleDef("justclang.audit", List.of(ConstantInt.get(i32, 7)));
            var call = builder.createCall(signature, callee, List.of(argument), List.of(bundle), "result");
            call.setCallingConv(CallingConvention.FAST);
            call.setTailCallKind(TailCallKind.NOTAIL);
            call.addParamAttr(0, aligned);
            call.addFnAttr(Attribute.get(context, "nounwind"));
            call.addFnAttr(Attribute.getWithMemoryEffects(context, Attribute.MemoryAccess.READ));
            call.addRetAttr(Attribute.getWithRange(ConstantInt.get(i32, 0), ConstantInt.get(i32, 42)));
            require(call.getCallingConv().equals(CallingConvention.FAST), "call calling convention");
            require(call.getTailCallKind() == TailCallKind.NOTAIL, "tail call kind");
            require(call.getCalledOperand().equals(callee) && call.getArgOperand(0).equals(argument), "call operands");
            require(callee.uses().stream().anyMatch(call::isCallee)
                    && argument.uses().stream().noneMatch(call::isCallee), "callee operand edge");
            require(call.getParamAttr(0, "align").toString().equals("align 8"), "call-site alignment");
            require(call.getOperandBundles().equals(List.of(bundle)), "operand bundle identity");
            expect(IllegalArgumentException.class, () -> call.setCallingConv(-1));
            expect(IndexOutOfBoundsException.class, () -> call.getArgOperand(1));
            call.removeFnAttr("nounwind");
            require(call.getFnAttr("nounwind") == null, "remove the call-site attribute");
            builder.createRet(call);

            var voidType = Type.getVoidTy(context);
            var asmType = FunctionType.get(voidType, false);
            var inline = InlineAsm.get(asmType, "", "", true);
            var asmCaller = Function.create(asmType, Linkage.EXTERNAL, "inline_asm", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", asmCaller));
            builder.createCall(asmType, inline, List.of());
            builder.createRetVoid();
            roundTrip(clang, work, module, "abi", copy -> {
                require(copy.getFunction("callee").getCallingConv().equals(CallingConvention.FAST),
                        "calling convention survives serialization");
                require(copy.print().contains("notail call fastcc range(i32 0, 42) i32"),
                        "call flags and integer range attribute survive serialization");
                require(copy.print().contains("[ \"justclang.audit\"(i32 7) ]"), "operand bundle survives serialization");
                require(copy.print().contains("call void asm sideeffect"), "inline assembly survives serialization");
                require(copy.print().contains("memory(read)"), "structured memory attribute");
            });
        }
    }

    private static void testIntrinsics(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("extended_intrinsics");
             var builder = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var i64 = Type.getInt64Ty(context);
            var signature = FunctionType.get(i32, List.of(i32, i32), false);
            var function = Function.create(signature, Linkage.EXTERNAL, "intrinsics", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", function));
            var left = function.getArg(0);
            var right = function.getArg(1);
            var declared = Intrinsic.getOrInsertDeclaration(module, "llvm.ctpop", List.of(i32));
            require(declared.getName().equals("llvm.ctpop.i32"), "overloaded intrinsic declaration");
            require(Intrinsic.getOrInsertDeclaration(module, "llvm.ctpop", List.of(i32)).equals(declared),
                    "reuse the existing declaration");
            expect(IllegalArgumentException.class,
                    () -> Intrinsic.getOrInsertDeclaration(module, "llvm.not_a_real_intrinsic", List.of(i32)));
            expect(IllegalArgumentException.class,
                    () -> Intrinsic.getOrInsertDeclaration(module, "llvm.ctpop", List.of()));

            var overflow = builder.createSAddWithOverflow(left, right, "sum.with.overflow");
            var sum = builder.createExtractValue(overflow, new int[]{0}, "sum");
            var overflowed = builder.createExtractValue(overflow, new int[]{1}, "overflowed");
            builder.createAssumption(builder.createNot(overflowed));
            var swapped = builder.createBSwap(sum, "swapped");
            var count = builder.createIntrinsic("llvm.ctpop", List.of(i32), List.of(swapped), "population");
            var source = builder.createAlloca(i32, "source");
            var destination = builder.createAlloca(i32, "destination");
            var size = ConstantInt.get(i64, 4);
            var lifetimeStart = builder.createLifetimeStart(source);
            builder.createStore(count, source);
            builder.createMemCpy(destination, 4, source, 4, size, false);
            var lifetimeEnd = builder.createLifetimeEnd(source);
            require(lifetimeStart.arguments().equals(List.of(source))
                            && lifetimeEnd.arguments().equals(List.of(source)),
                    "lifetime markers refer to the entire allocation");
            var loaded = builder.createLoad(i32, destination);
            var vector = builder.createVectorSplat(4, false, loaded, "splat");
            var scalable = builder.createVectorSplat(4, true, loaded, "scalable.splat");
            builder.createVectorSplice(scalable, scalable, 1, "splice.left");
            builder.createVectorSplice(scalable, scalable, -1, "splice.right");
            var deinterleave = Intrinsic.getOrInsertDeclaration(module, "llvm.vector.deinterleave3",
                    List.of(VectorType.get(i32, 6, false)));
            var pair = VectorType.get(i32, 2, false);
            require(((StructType) deinterleave.getReturnType()).elements().equals(List.of(pair, pair, pair)),
                    "intrinsic vector count division by three");
            expect(IllegalArgumentException.class,
                    () -> Intrinsic.getOrInsertDeclaration(module, "llvm.vector.deinterleave3",
                            List.of(vector.getType())));
            var savedStack = builder.createStackSave("stack");
            var storage = builder.createAlloca(vector.getType(), "vector.storage");
            var mask = Constant.getSplat(4, false, ConstantInt.get(Type.getInt1Ty(context), 1));
            builder.createMaskedStore(vector, storage, 16, mask);
            var masked = builder.createMaskedLoad(vector.getType(), storage, 16, mask,
                    Constant.getUndef(vector.getType()), "masked");
            builder.createStackRestore(savedStack);
            builder.createRet(builder.createAddReduce(masked));

            var gcPointer = PointerType.get(context, 1);
            var callee = Function.create(FunctionType.get(i32, List.of(i32), false),
                    Linkage.EXTERNAL, "collected_call", module);
            var statepointFunction = Function.create(FunctionType.get(i32, List.of(i32, gcPointer), false),
                    Linkage.EXTERNAL, "statepoint_function", module);
            statepointFunction.setGC("statepoint-example");
            builder.setInsertPoint(BasicBlock.create(context, "entry", statepointFunction));
            var statepoint = builder.createGCStatepointCall(41, 0, callee.getFunctionType(), callee,
                    List.of(statepointFunction.getArg(0)), List.of(), List.of(statepointFunction.getArg(1)), "statepoint");
            builder.createGCRelocate(statepoint, 0, 0, gcPointer, "relocated");
            builder.createRet(builder.createGCResult(statepoint, i32, "call.result"));
            roundTrip(clang, work, module, "intrinsics", copy -> {
                var text = copy.print();
                require(text.contains("@llvm.sadd.with.overflow.i32"), "overflow intrinsic");
                require(text.contains("@llvm.assume"), "assume intrinsic");
                require(text.contains("@llvm.memcpy"), "memory copy intrinsic");
                require(text.contains("@llvm.lifetime.start"), "lifetime intrinsic");
                require(text.contains("@llvm.vector.splice.left.nxv4i32")
                                && text.contains("@llvm.vector.splice.right.nxv4i32"),
                        "scalable vector splice directions");
                require(text.contains("@llvm.vector.reduce.add.v4i32"), "vector reduction");
                require(text.contains("@llvm.masked.load.v4i32") && text.contains("@llvm.masked.store.v4i32"),
                        "masked memory intrinsics");
                require(text.contains("@llvm.experimental.gc.statepoint")
                                && text.contains("@llvm.experimental.gc.relocate")
                                && text.contains("@llvm.experimental.gc.result"),
                        "GC statepoint, relocation, and call result");
            });
        }
    }

    private static void testSymbols(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("extended_symbols", Target.LINUX_X64);
             var builder = context.createBuilder()) {
            var i8 = Type.getInt8Ty(context);
            var i32 = Type.getInt32Ty(context);
            var i64 = Type.getInt64Ty(context);
            var type = StructType.create(context, "extended.record");
            type.setBody(List.of(i8, i64), false);
            require(StructType.getTypeByName(context, "extended.record").equals(type), "named struct lookup");
            require(StructType.getTypeByName(context, "missing.record") == null, "missing named struct");
            var layout = module.dataLayout();
            require(layout.getPointerSize(0) == 8, "64-bit pointer size");
            require(layout.getABITypeAlign(type) == 8, "ABI alignment");
            require(layout.getTypeAllocSize(type).getFixedValue() == 16, "ABI size with padding");
            require(layout.getElementOffset(type, 1).getFixedValue() == 8, "ABI field offset");
            var scalable = layout.getTypeAllocSize(VectorType.get(i32, 4, true));
            require(scalable.isScalable() && scalable.getKnownMinValue() == 16, "scalable ABI size");
            expect(IndexOutOfBoundsException.class, () -> layout.getElementOffset(type, 2));

            module.setSourceFileName("extended.c");
            module.setModuleInlineAsm("# justclang extension");
            module.addModuleFlag(ModuleFlagBehavior.ERROR, "JustClang Test", 42);
            var record = GlobalVariable.create(module, type, true, Linkage.EXTERNAL,
                    Constant.getNullValue(type), "record");
            record.setAlignment(8);
            record.setSection(".justclang_test");
            record.setVisibility(GlobalValue.Visibility.HIDDEN);
            record.setUnnamedAddr(GlobalValue.UnnamedAddr.GLOBAL);
            record.setDSOLocal(true);
            var metadata = MDNode.get(context, List.of(MDString.get(context, "symbol metadata")));
            record.setMetadata("justclang.note", metadata);
            var metadataValue = MetadataAsValue.get(context, metadata);
            require(metadataValue.getMetadata() instanceof MDNode node
                            && node.operands().getFirst() instanceof MDString description
                            && description.getString().equals("symbol metadata"),
                    "convert metadata to an LLVM value and back");
            var thread = GlobalVariable.create(module, i32, false, Linkage.INTERNAL,
                    ConstantInt.get(i32, 0), "tls");
            thread.setThreadLocalMode(GlobalVariable.ThreadLocalMode.GENERAL_DYNAMIC);
            var special = GlobalVariable.create(module, i32, false, Linkage.EXTERNAL,
                    ConstantInt.get(i32, 2), "address_space", 5);
            special.setExternallyInitialized(true);
            var field = ConstantExpr.getGetElementPtr(type, record,
                    List.of(ConstantInt.get(i32, 0), ConstantInt.get(i32, 1)), true);
            GlobalVariable.create(module, PointerType.get(context, 0), true, Linkage.EXTERNAL, field, "field");
            var shared = GlobalVariable.create(module, i32, true, Linkage.LINK_ONCE_ODR,
                    ConstantInt.get(i32, 1), "deduplicated");
            shared.setComdat(module.getOrInsertComdat("deduplicated"));
            var alias = GlobalAlias.create(module, type, 0, Linkage.EXTERNAL, "record_alias", record);
            require(alias.getAliasee().equals(record), "global alias target");
            var resolvedType = FunctionType.get(i32, false);
            var resolved = Function.create(resolvedType, Linkage.INTERNAL, "resolve_target", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", resolved));
            builder.createRet(ConstantInt.get(i32, 1));
            var resolver = Function.create(FunctionType.get(PointerType.get(context, 0), false),
                    Linkage.INTERNAL, "resolver", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", resolver));
            builder.createRet(resolved);
            var ifunc = GlobalIFunc.create(module, resolvedType, 0, Linkage.EXTERNAL, "dispatch", resolver);
            require(ifunc.getResolver().equals(resolver), "ifunc resolver");
            require(ifunc.getAlignment() == 0, "ifunc has no explicit alignment");
            expect(IllegalArgumentException.class, () -> ifunc.setAlignment(8));
            resolved.setAlignment(16);
            require(resolved.getAlignment() == 16 && record.getAlignment() == 8,
                    "function and variable alignment");
            roundTrip(clang, work, module, "symbols", copy -> {
                var text = copy.print();
                require(copy.getSourceFileName().equals("extended.c"), "source file survives serialization");
                require(copy.getModuleInlineAsm().contains("# justclang extension"), "module assembly");
                require(copy.getModuleFlag("JustClang Test") != null, "module flag");
                require(copy.getGlobalVariable("record").getMetadata("justclang.note") != null,
                        "global metadata survives serialization");
                require(text.contains("section \".justclang_test\", align 8"), "global section and alignment");
                require(text.contains("hidden unnamed_addr constant"), "global visibility and unnamed address");
                require(text.contains("thread_local global i32 0"), "TLS model");
                require(text.contains("addrspace(5) externally_initialized global"), "global addressing");
                require(text.contains("getelementptr inbounds"), "constant GEP initializer");
                require(text.contains("comdat any"), "COMDAT group");
                require(copy.getNamedValue("record_alias") instanceof GlobalAlias
                                && copy.aliases().size() == 1, "global alias dispatch");
                require(copy.getNamedValue("dispatch") instanceof GlobalIFunc
                                && copy.ifuncs().size() == 1, "ifunc dispatch");
            });
        }
    }

    private static void testControlFlowAndUses(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("extended_cfg");
             var builder = context.createBuilder()) {
            var i1 = Type.getInt1Ty(context);
            var i32 = Type.getInt32Ty(context);
            var one = ConstantInt.get(i32, 1);
            var two = ConstantInt.get(i32, 2);
            var function = Function.create(FunctionType.get(i32, List.of(i1, i32), false),
                    Linkage.EXTERNAL, "flow", module);
            var entry = BasicBlock.create(context, "entry", function);
            var left = BasicBlock.create(context, "left", function);
            var right = BasicBlock.create(context, "right", function);
            var join = BasicBlock.create(context, "join", function);
            var unrelated = Function.create(FunctionType.get(i32, false), Linkage.EXTERNAL, "unrelated", module);
            var foreignTarget = BasicBlock.create(context, "entry", unrelated);
            builder.setInsertPoint(foreignTarget);
            builder.createRet(one);

            builder.setInsertPoint(entry);
            var entryBranch = builder.createCondBr(function.getArg(0), left, right);
            require(entryBranch.getCondition().equals(function.getArg(0)), "branch condition query");
            require(entryBranch.getNumSuccessors() == 2 && entryBranch.getSuccessor(1).equals(right),
                    "branch successor query");
            expect(IllegalArgumentException.class, () -> entryBranch.setSuccessor(0, foreignTarget));
            entryBranch.setSuccessor(0, right);
            entryBranch.setSuccessor(0, left);

            builder.setInsertPoint(left);
            var old = builder.createAdd(function.getArg(1), one, "old");
            var result = builder.createAdd(old, old, "result");
            var leftBranch = builder.createBr(join);
            require(old.uses().size() == 2 && old.uses().stream().allMatch(use -> use.getUser().equals(result)),
                    "individual use edges");
            var staleUse = old.uses().stream().filter(use -> use.getOperandNo() == 1).findFirst().orElseThrow();
            old.replaceUsesWithIf(two, use -> use.getOperandNo() == 1);
            expect(IllegalStateException.class, staleUse::get);
            require(old.uses().size() == 1 && old.uses().getFirst().getOperandNo() == 0,
                    "selective indexed use replacement");
            require(old.uses().getFirst().get().equals(old), "query the indexed operand value");

            builder.setInsertPoint(right);
            builder.createBr(join);
            builder.setInsertPoint(join);
            var phi = builder.createPHI(i32, 2, "selected");
            phi.addIncoming(result, left);
            phi.addIncoming(one, right);
            builder.createRet(phi);
            require(phi.getNumIncomingValues() == 2 && phi.getIncomingValue(0).equals(result), "query PHI entries");
            require(phi.getIncomingBlock(1).equals(right), "query incoming block");
            phi.setIncomingValue(1, two);
            require(phi.removeIncomingValue(1).equals(two), "remove a PHI incoming value");
            phi.addIncoming(one, right);
            var split = left.splitBasicBlock(leftBranch, "split");
            require(left.successors().equals(List.of(split))
                            && split.predecessors().equals(List.of(left))
                            && split.successors().equals(List.of(join)),
                    "splitting repairs predecessor and successor links");
            require(phi.getIncomingBlock(0).equals(split), "splitting rewrites downstream PHI edges");

            var choose = Function.create(FunctionType.get(i32, List.of(i32), false),
                    Linkage.EXTERNAL, "switch_edit", module);
            var decision = BasicBlock.create(context, "decision", choose);
            var common = BasicBlock.create(context, "default", choose);
            var caseBlock = BasicBlock.create(context, "alternate", choose);
            builder.setInsertPoint(decision);
            var selection = builder.createSwitch(choose.getArg(0), common, 2);
            selection.addCase(one, caseBlock);
            selection.addCase(two, caseBlock);
            selection.removeCase(0);
            selection.setCaseValue(0, one);
            require(selection.cases().size() == 1
                            && selection.cases().getFirst().value().equals(one)
                            && selection.cases().getFirst().destination().equals(caseBlock),
                    "switch case removal and replacement");
            require(selection.getDefaultDest().equals(common), "switch default successor");
            builder.setInsertPoint(common);
            builder.createRet(one);
            builder.setInsertPoint(caseBlock);
            builder.createRet(two);
            var clone = Cloning.cloneFunction(function, "flow.clone");
            require(!clone.equals(function) && clone.basicBlocks().size() == function.basicBlocks().size(),
                    "clone function copies control flow");
            roundTrip(clang, work, module, "cfg", copy -> {
                var text = copy.print();
                require(text.contains("%selected = phi i32 [ %result, %split ], [ 1, %right ]"), "PHI after splitting");
                require(text.contains("switch i32"), "edited switch survives serialization");
                require(copy.getFunction("flow.clone") != null, "cloned function survives serialization");
            });
        }
    }

    private static void testAdditionalInstructions(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("extended_instructions");
             var builder = context.createBuilder()) {
            var i32 = Type.getInt32Ty(context);
            var pointer = PointerType.get(context, 0);
            var one = ConstantInt.get(i32, 1);
            var signature = FunctionType.get(i32, false);
            var dispatch = Function.create(signature, Linkage.EXTERNAL, "dispatch", module);
            var entry = BasicBlock.create(context, "entry", dispatch);
            var hit = BasicBlock.create(context, "hit", dispatch);
            var miss = BasicBlock.create(context, "miss", dispatch);
            builder.setInsertPoint(entry);
            var address = BlockAddress.get(hit);
            var jump = builder.createIndirectBr(address, 2);
            jump.addDestination(hit);
            jump.addDestination(miss);
            jump.removeDestination(1);
            require(jump.getNumSuccessors() == 1 && jump.getSuccessor(0).equals(hit), "indirect branch destinations");
            builder.setInsertPoint(hit);
            builder.createRet(one);
            builder.setInsertPoint(miss);
            builder.createRet(ConstantInt.get(i32, 0));

            var getArgument = Function.create(FunctionType.get(i32, List.of(pointer), true),
                    Linkage.EXTERNAL, "next_argument", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", getArgument));
            builder.createRet(builder.createVAArg(getArgument.getArg(0), i32, "next"));

            var gotoFunction = Function.create(signature, Linkage.EXTERNAL, "asm_goto", module);
            var asmEntry = BasicBlock.create(context, "entry", gotoFunction);
            var fallthrough = BasicBlock.create(context, "fallthrough", gotoFunction);
            var label = BasicBlock.create(context, "label", gotoFunction);
            var asmSignature = FunctionType.get(Type.getVoidTy(context), false);
            var asm = InlineAsm.get(asmSignature, "", "!i", true);
            builder.setInsertPoint(asmEntry);
            builder.createCallBr(asmSignature, asm, fallthrough, List.of(label), List.of(), "");
            builder.setInsertPoint(fallthrough);
            builder.createRet(ConstantInt.get(i32, 0));
            builder.setInsertPoint(label);
            builder.createRet(one);

            var mayThrow = Function.create(signature, Linkage.EXTERNAL, "may_throw", module);
            var personality = Function.create(FunctionType.get(i32, true),
                    Linkage.EXTERNAL, "__CxxFrameHandler3", module);
            var unwindFunction = Function.create(signature, Linkage.EXTERNAL, "unwind", module);
            unwindFunction.setPersonalityFunction(personality);
            var invoke = BasicBlock.create(context, "invoke", unwindFunction);
            var normal = BasicBlock.create(context, "normal", unwindFunction);
            var handler = BasicBlock.create(context, "handler", unwindFunction);
            var catchBlock = BasicBlock.create(context, "catch", unwindFunction);
            var cleanup = BasicBlock.create(context, "cleanup", unwindFunction);
            builder.setInsertPoint(invoke);
            builder.createInvoke(signature, mayThrow, normal, handler, List.of(), "result");
            builder.setInsertPoint(normal);
            builder.createRet(one);
            builder.setInsertPoint(handler);
            var catches = builder.createCatchSwitch(null, cleanup, 1, "catches");
            catches.addHandler(catchBlock);
            builder.setInsertPoint(catchBlock);
            var pad = builder.createCatchPad(catches,
                    List.of(Constant.getNullValue(pointer), ConstantInt.get(i32, 64), Constant.getNullValue(pointer)),
                    "pad");
            builder.createCatchRet(pad, normal);
            builder.setInsertPoint(cleanup);
            var cleanupPad = builder.createCleanupPad(null, List.of(), "cleanup.pad");
            builder.createCleanupRet(cleanupPad, null);
            roundTrip(clang, work, module, "instructions", copy -> {
                var text = copy.print();
                require(text.contains("indirectbr ptr blockaddress(@dispatch, %hit), [label %hit]"),
                        "block address and indirect branch");
                require(text.contains("va_arg ptr"), "variadic argument");
                require(text.contains("callbr void asm sideeffect"), "inline assembly goto");
                require(text.contains("catchswitch within none") && text.contains("catchpad within %catches")
                        && text.contains("catchret from %pad"), "catch funclet");
                require(text.contains("cleanuppad within none") && text.contains("cleanupret from %cleanup.pad"),
                        "cleanup funclet");
            });
        }
    }

    private static void testDebugInformation(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("extended_debug");
             var builder = context.createBuilder()) {
            module.addModuleFlag(ModuleFlagBehavior.WARNING, "Debug Info Version", 3);
            var i32 = Type.getInt32Ty(context);
            var function = Function.create(FunctionType.get(i32, List.of(i32), false), Linkage.EXTERNAL, "add", module);
            try (var debug = new DIBuilder(module)) {
                var file = debug.createFile("extended.c", ".");
                debug.createCompileUnit(0x000c, file, "JustClang", false);
                var intType = debug.createBasicType("int", 32, 0x05);
                var signature = debug.createSubroutineType(List.of(intType, intType));
                var scope = debug.createFunction(file, "add", "add", file, 1, signature, 1, true);
                function.setSubprogram(scope);
                var location = DILocation.get(context, 2, 5, scope);
                var variable = debug.createParameterVariable(scope, "argument", 1, file, 1, intType);
                builder.setInsertPoint(BasicBlock.create(context, "entry", function));
                builder.setCurrentDebugLocation(location);
                var sum = builder.createAdd(function.getArg(0), ConstantInt.get(i32, 1), "sum");
                var ret = builder.createRet(sum);
                debug.insertDbgValueIntrinsic(function.getArg(0), variable, debug.createExpression(), location, ret);
                debug.finalizeDebugInfo();
                require(function.getSubprogram() != null, "function subprogram getter");
                require(builder.getCurrentDebugLocation().getLine() == 2 && ret.getDebugLoc().getColumn() == 5,
                        "builder and instruction debug location getters");
            }
            roundTrip(clang, work, module, "debug", copy -> {
                var text = copy.print();
                require(text.contains("!DIFile(filename: \"extended.c\""), "debug file");
                require(text.contains("!DICompileUnit("), "debug compile unit");
                require(text.contains("!DISubprogram(name: \"add\""), "debug subprogram");
                require(copy.getFunction("add").getSubprogram() != null, "typed subprogram survives serialization");
                require(text.contains("!DILocation(line: 2, column: 5"), "debug location");
                require(text.contains("!DILocalVariable(name: \"argument\""), "debug variable");
                require(text.contains("#dbg_value") || text.contains("@llvm.dbg.value"), "debug value record");
            });
        }
    }

    private static void testBuilderStateAndFlags(JustClang clang, Path work) throws Exception {
        try (var context = clang.llvmContext();
             var module = context.createModule("extended_builder");
             var builder = context.createBuilder()) {
            var fp = Type.getDoubleTy(context);
            var fpSignature = FunctionType.get(fp, List.of(fp, fp), false);
            var fast = Function.create(fpSignature, Linkage.EXTERNAL, "fast_add", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", fast));
            var flags = Set.of(FastMathFlag.REASSOC, FastMathFlag.NO_NANS);
            builder.setFastMathFlags(flags);
            require(builder.getFastMathFlags().equals(flags), "fast-math flags round trip through JNI");
            builder.createRet(builder.createFAdd(fast.getArg(0), fast.getArg(1), "sum"));
            builder.setFastMathFlags(Set.of());

            var strict = Function.create(fpSignature, Linkage.EXTERNAL, "strict_add", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", strict));
            builder.setConstrainedFP(true, FPRoundingMode.DYNAMIC, FPExceptionBehavior.STRICT);
            builder.setConstrainedFPFunctionAttr();
            builder.createRet(builder.createFAdd(strict.getArg(0), strict.getArg(1), "constrained"));
            builder.setConstrainedFP(false, FPRoundingMode.DYNAMIC, FPExceptionBehavior.IGNORE);

            var i32 = Type.getInt32Ty(context);
            var i64 = Type.getInt64Ty(context);
            byte[] stringBytes = {97, 0, 98};
            var string = builder.createGlobalString(stringBytes, "global_string", 0, module, false);
            require(Arrays.equals(string.getInitializer().getStringBytes(), stringBytes),
                    "global string preserves embedded NUL");
            var integer = Function.create(FunctionType.get(i64, List.of(i64), false),
                    Linkage.EXTERNAL, "integer_flags", module);
            var entry = BasicBlock.create(context, "entry", integer);
            builder.setInsertPoint(entry);
            var value = builder.createTrunc(integer.getArg(0), i32, "truncated", true, true);
            var extended = builder.createZExt(value, i64, "extended", true);
            var slot = builder.createAlloca(i32, "slot");
            var store = builder.createStore(value, slot);
            try (var ignored = builder.guardInsertPoint()) {
                builder.setInsertPointAtStart(entry);
                require(builder.saveIP().before().equals(value), "insert point after the PHIs at block start");
                builder.setInsertPointAfter(slot);
                require(builder.saveIP().before().equals(store), "insert immediately after an instruction");
            }
            require(builder.saveIP().equals(new IRBuilder.InsertPoint(entry, null)), "restore block-end insert point");
            var index = ConstantInt.get(i32, 0);
            var address = builder.createGEP(i32, slot, List.of(index), Set.of(GEPNoWrapFlag.NO_UNSIGNED_WRAP), "address");
            var loaded = builder.createAtomicLoad(i32, address, 4, AtomicOrdering.ACQUIRE, "justclang.test", "loaded");
            builder.createAtomicStore(loaded, address, 4, AtomicOrdering.RELEASE, "justclang.test");
            var atomic = builder.createAtomicRMW(AtomicRmwOperation.ADD, address, value, 4,
                    AtomicOrdering.MONOTONIC, "justclang.test");
            atomic.setVolatile(true);
            var exchange = builder.createAtomicCmpXchg(address, value, atomic, 4,
                    AtomicOrdering.ACQUIRE_RELEASE, AtomicOrdering.MONOTONIC, "justclang.test", true);
            exchange.setVolatile(true);
            var condition = builder.createIsNull(address, "is_null");
            var continuation = builder.ifElse(condition,
                    branch -> branch.createStore(ConstantInt.get(i32, 1), address),
                    branch -> branch.createStore(ConstantInt.get(i32, 2), address));
            require(continuation.equals(builder.getInsertBlock()), "conditional helper leaves the continuation");
            builder.createRet(extended);
            var aggregate = StructType.get(context, List.of(i32, i64), false);
            var aggregateFunction = Function.create(FunctionType.get(aggregate, false),
                    Linkage.EXTERNAL, "aggregate_return", module);
            builder.setInsertPoint(BasicBlock.create(context, "entry", aggregateFunction));
            builder.createAggregateRet(List.of(ConstantInt.get(i32, 1), ConstantInt.get(i64, 2)));

            roundTrip(clang, work, module, "builder", copy -> {
                var text = copy.print();
                require(text.contains("fadd reassoc nnan double"), "fast-math instruction flags");
                require(text.contains("@llvm.experimental.constrained.fadd.f64")
                                && text.contains("!\"round.dynamic\"")
                                && text.contains("!\"fpexcept.strict\""),
                        "constrained rounding and exception behavior");
                require(text.contains("trunc nuw nsw i64") && text.contains("zext nneg i32"), "integer cast flags");
                require(text.contains("getelementptr nuw i32"), "GEP no-unsigned-wrap flag");
                require(text.contains("syncscope(\"justclang.test\")"), "custom synchronization scope");
                require(text.contains("atomicrmw volatile add") && text.contains("cmpxchg weak volatile"),
                        "atomic volatility and weak exchange");
                require(text.contains("load atomic i32") && text.contains("store atomic i32"),
                        "direct atomic loads and stores");
                require(text.contains("br i1 %is_null, label %if.then, label %if.else"), "conditional region");
                require(text.contains("ret { i32, i64 }"), "aggregate return");
            });
        }
    }

    private static void roundTrip(JustClang clang, Path work, Module module, String name,
                                  Consumer<Module> assertions) throws Exception {
        module.verify();
        Path output = work.resolve("extended-" + name + ".bc");
        module.write(output, IrFormat.BITCODE);
        try (var context = clang.llvmContext(); var copy = context.parseModule(output)) {
            copy.verify();
            assertions.accept(copy);
        }
    }

    private static void expect(Class<? extends RuntimeException> type, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException error) {
            if (type.isInstance(error)) return;
            throw error;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
