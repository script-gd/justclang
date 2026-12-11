package gd.script.justclang.llvm;

import java.util.ArrayList;
import java.util.List;

/** An operand edge snapshot. Access fails if its user or operand has changed. */
public final class Use {
    private final Value expected;
    private final User user;
    private final int operand;

    private Use(Value expected, User user, int operand) {
        this.expected = expected;
        this.user = user;
        this.operand = operand;
    }

    static List<Use> snapshot(Value value) {
        long[] uses = CfgNative.uses(value.handle());
        var result = new ArrayList<Use>(uses.length / 2);
        for (int i = 0; i < uses.length; i += 2) {
            result.add(new Use(value, (User) Value.wrap(value.context(), uses[i]), Math.toIntExact(uses[i + 1])));
        }
        return List.copyOf(result);
    }

    public User getUser() {
        return user;
    }

    public int getOperandNo() {
        return operand;
    }

    public Value get() {
        return Value.wrap(expected.context(), CfgNative.useValue(expected.handle(), user.handle(), operand));
    }

    LLVMContext context() {
        return expected.context();
    }

    long expectedHandle() {
        return expected.handle();
    }

    /** Changes this operand of an instruction or global variable. The old edge then becomes stale. */
    public void set(Value replacement) {
        CfgNative.replaceUses(expected.handle(), expected.context().check(replacement),
                new long[]{user.handle(), operand});
    }

    static void replace(Value original, Value replacement, List<Use> uses) {
        long[] slots = new long[Math.multiplyExact(uses.size(), 2)];
        for (int i = 0; i < uses.size(); i++) {
            var use = uses.get(i);
            slots[2 * i] = use.user.handle();
            slots[2 * i + 1] = use.operand;
        }
        CfgNative.replaceUses(original.handle(), original.context().check(replacement), slots);
    }
}
