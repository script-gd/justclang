package gd.script.justclang.llvm;

import java.math.BigInteger;
import java.util.Objects;

public final class ConstantInt extends Constant {
    ConstantInt(LLVMContext context, long handle) {
        super(context, handle);
    }

    public static ConstantInt get(IntegerType type, long value) {
        return get(type, BigInteger.valueOf(value));
    }

    /** Creates an integer constant modulo the bit width of the given type. */
    public static ConstantInt get(IntegerType type, BigInteger value) {
        return new ConstantInt(type.context(),
                CoreNative.constantInt(type.handle(), Objects.requireNonNull(value, "value").toString()));
    }

    public BigInteger getSignedValue() {
        return new BigInteger(CoreNative.constantIntValue(handle(), true));
    }

    public BigInteger getUnsignedValue() {
        return new BigInteger(CoreNative.constantIntValue(handle(), false));
    }

    public long getSExtValue() {
        return getSignedValue().longValueExact();
    }

    /** Returns the unsigned 64-bit value in a Java long. */
    public long getZExtValue() {
        var value = getUnsignedValue();
        if (value.bitLength() > Long.SIZE) {
            throw new ArithmeticException("LLVM integer value exceeds 64 bits");
        }
        return value.longValue();
    }
}
