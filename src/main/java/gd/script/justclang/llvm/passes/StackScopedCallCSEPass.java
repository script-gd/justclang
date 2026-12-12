package gd.script.justclang.llvm.passes;

import gd.script.justclang.llvm.BasicBlock;
import gd.script.justclang.llvm.CallBase;
import gd.script.justclang.llvm.CallInst;
import gd.script.justclang.llvm.Function;
import gd.script.justclang.llvm.FunctionAnalysisManager;
import gd.script.justclang.llvm.InlineAsm;
import gd.script.justclang.llvm.Linkage;
import gd.script.justclang.llvm.Module;
import gd.script.justclang.llvm.ModuleAnalysisManager;
import gd.script.justclang.llvm.ModulePass;
import gd.script.justclang.llvm.PreservedAnalyses;
import gd.script.justclang.llvm.TailCallKind;
import gd.script.justclang.llvm.Type;
import gd.script.justclang.llvm.Value;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;

/**
 * Eliminates duplicate calls to an external declaration under a caller-supplied purity contract.
 * The stack describes an ordered, contiguous suffix of the LLVM IR caller chain, from the oldest
 * listed frame to the immediate caller of the declaration. Calls with the same defined LLVM
 * arguments must return normally with the same result and have no observable effects in this scope.
 * If the implementation observes physical stack frames, the caller must also preserve the involved
 * frames through later inlining and tail-call lowering.
 */
public final class StackScopedCallCSEPass implements ModulePass {
    private static final List<String> SENSITIVE_FN_ATTRIBUTES =
            List.of("convergent", "noduplicate", "nomerge", "noreturn", "returns_twice");
    private static final List<String> SENSITIVE_PARAM_ATTRIBUTES =
            List.of("byref", "byval", "inalloca", "nest", "preallocated", "sret",
                    "swiftasync", "swifterror", "swiftself");

    private final String externalFunction;
    private final List<String> callerStack;

    public StackScopedCallCSEPass(String externalFunction, List<String> callerStack) {
        this.externalFunction = checkSymbol(externalFunction);
        this.callerStack = List.copyOf(callerStack);
        if (this.callerStack.isEmpty()) {
            throw new IllegalArgumentException("A caller stack must contain at least one function");
        }
        this.callerStack.forEach(StackScopedCallCSEPass::checkSymbol);
    }

    @Override
    public PreservedAnalyses run(Module module, ModuleAnalysisManager analyses) {
        Function target = module.getFunction(externalFunction);
        if (target == null || !target.isDeclaration() || target.getLinkage() != Linkage.EXTERNAL
                || externalFunction.startsWith("llvm.") || target.getFunctionType().isVarArg()
                || target.getReturnType().getKind() == Type.Kind.TOKEN
                || target.getRetAttr("noalias") != null
                || SENSITIVE_FN_ATTRIBUTES.stream().anyMatch(name -> target.getFnAttr(name) != null)) {
            return PreservedAnalyses.all();
        }
        Function caller = proveCallerStack(module);
        if (caller == null || caller.getFnAttr("optnone") != null) {
            return PreservedAnalyses.all();
        }
        return eliminateCalls(caller, target, analyses.getFunctionAnalysisManager(caller))
                ? PreservedAnalyses.none() : PreservedAnalyses.all();
    }

    private Function proveCallerStack(Module module) {
        Function parent = module.getFunction(callerStack.getFirst());
        if (parent == null || parent.isDeclaration()) {
            return null;
        }
        if (callerStack.size() > 1 && hasInlineAssembly(module)) {
            return null;
        }
        for (String name : callerStack.subList(1, callerStack.size())) {
            Function frame = module.getFunction(name);
            if (frame == null || frame.isDeclaration()
                    || (frame.getLinkage() != Linkage.INTERNAL && frame.getLinkage() != Linkage.PRIVATE)) {
                return null;
            }
            var uses = frame.uses();
            if (uses.isEmpty()) {
                return null;
            }
            for (var use : uses) {
                if (!(use.getUser() instanceof CallBase call) || !call.isCallee(use)
                        || !frame.equals(call.getCalledFunction()) || !keepsCallerFrame(call)) {
                    return null;
                }
                BasicBlock block = call.getParent();
                if (block == null || !parent.equals(block.getParent())) {
                    return null;
                }
            }
            parent = frame;
        }
        return parent;
    }

    private static boolean eliminateCalls(Function caller, Function target, FunctionAnalysisManager analyses) {
        var dominators = analyses.getDominatorTree();
        var pending = new ArrayDeque<BasicBlock>();
        var scopes = new ArrayDeque<BlockScope>();
        var representatives = new HashMap<List<Value>, ArrayDeque<CallInst>>();
        boolean changed = false;
        pending.push(caller.getEntryBlock());
        while (!pending.isEmpty()) {
            BasicBlock block = pending.pop();
            BasicBlock parent = dominators.getImmediateDominator(block).orElse(null);
            // Only retain calls from earlier in this block and from blocks on its dominator path.
            while (!scopes.isEmpty() && !scopes.peek().block().equals(parent)) {
                for (var arguments : scopes.pop().added()) {
                    var candidates = representatives.get(arguments);
                    candidates.pop();
                    if (candidates.isEmpty()) {
                        representatives.remove(arguments);
                    }
                }
            }
            var added = new ArrayList<List<Value>>();
            for (var instruction : block.instructions()) {
                if (!(instruction instanceof CallInst call) || !target.equals(call.getCalledFunction())
                        || !isEligible(call)) {
                    continue;
                }
                var arguments = call.arguments();
                if (!areDefinedArguments(call, target, arguments, analyses)) {
                    continue;
                }
                var candidates = representatives.computeIfAbsent(arguments, key -> new ArrayDeque<>());
                CallInst replacement = null;
                for (CallInst candidate : candidates) {
                    if (candidate.getTailCallKind() == call.getTailCallKind()
                            && candidate.isIdenticalTo(call) && candidate.hasSameMetadata(call)) {
                        replacement = candidate;
                        break;
                    }
                }
                if (replacement == null) {
                    candidates.push(call);
                    added.add(arguments);
                } else {
                    if (!call.getType().isVoidTy()) {
                        call.replaceAllUsesWith(replacement);
                    }
                    call.eraseFromParent();
                    changed = true;
                }
            }
            scopes.push(new BlockScope(block, added));
            for (BasicBlock child : dominators.getChildren(block)) {
                pending.push(child);
            }
        }
        return changed;
    }

    private record BlockScope(BasicBlock block, List<List<Value>> added) {}

    private static boolean isEligible(CallInst call) {
        return keepsCallerFrame(call) && call.getOperandBundles().isEmpty() && call.getRetAttr("noalias") == null
                && SENSITIVE_FN_ATTRIBUTES.stream().noneMatch(name -> call.getFnAttr(name) != null);
    }

    private static boolean areDefinedArguments(CallInst call, Function target, List<Value> arguments,
                                                FunctionAnalysisManager analyses) {
        for (int i = 0; i < arguments.size(); i++) {
            for (String name : SENSITIVE_PARAM_ATTRIBUTES) {
                if (call.getParamAttr(i, name) != null || target.getParamAttr(i, name) != null) {
                    return false;
                }
            }
            if (call.getParamAttr(i, "noundef") == null && target.getParamAttr(i, "noundef") == null
                    && !analyses.isGuaranteedNotToBeUndefOrPoison(arguments.get(i), call)) {
                return false;
            }
        }
        return true;
    }

    private static boolean keepsCallerFrame(CallBase call) {
        return !(call instanceof CallInst plainCall) || switch (plainCall.getTailCallKind()) {
            case NONE, NOTAIL -> true;
            case TAIL, MUSTTAIL -> false;
        };
    }

    private static boolean hasInlineAssembly(Module module) {
        return !module.getModuleInlineAsm().isEmpty() || module.functions().stream()
                .flatMap(function -> function.basicBlocks().stream())
                .flatMap(block -> block.instructions().stream())
                .anyMatch(instruction -> instruction instanceof CallBase call
                        && call.getCalledOperand() instanceof InlineAsm);
    }

    private static String checkSymbol(String symbol) {
        Objects.requireNonNull(symbol, "function name");
        if (symbol.isEmpty() || symbol.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("A nonempty LLVM symbol name without NUL is required");
        }
        return symbol;
    }
}
