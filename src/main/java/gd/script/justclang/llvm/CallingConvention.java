package gd.script.justclang.llvm;

/** An LLVM calling convention identifier. */
public record CallingConvention(int id) {
    public static final CallingConvention C = new CallingConvention(0);
    public static final CallingConvention FAST = new CallingConvention(8);
    public static final CallingConvention COLD = new CallingConvention(9);
    public static final CallingConvention GHC = new CallingConvention(10);
    public static final CallingConvention HIPE = new CallingConvention(11);
    public static final CallingConvention ANY_REG = new CallingConvention(13);
    public static final CallingConvention PRESERVE_MOST = new CallingConvention(14);
    public static final CallingConvention PRESERVE_ALL = new CallingConvention(15);
    public static final CallingConvention SWIFT = new CallingConvention(16);
    public static final CallingConvention CXX_FAST_TLS = new CallingConvention(17);
    public static final CallingConvention TAIL = new CallingConvention(18);
    public static final CallingConvention CF_GUARD_CHECK = new CallingConvention(19);
    public static final CallingConvention SWIFT_TAIL = new CallingConvention(20);
    public static final CallingConvention PRESERVE_NONE = new CallingConvention(21);
    public static final CallingConvention X86_STDCALL = new CallingConvention(64);
    public static final CallingConvention X86_FASTCALL = new CallingConvention(65);
    public static final CallingConvention X86_THISCALL = new CallingConvention(70);
    public static final CallingConvention X86_64_SYSV = new CallingConvention(78);
    public static final CallingConvention WIN64 = new CallingConvention(79);
    public static final CallingConvention X86_VECTORCALL = new CallingConvention(80);
    public static final CallingConvention X86_INTERRUPT = new CallingConvention(83);
    public static final CallingConvention X86_REGCALL = new CallingConvention(92);
    public static final CallingConvention AARCH64_VECTORCALL = new CallingConvention(97);
    public static final CallingConvention AARCH64_SVE_VECTORCALL = new CallingConvention(98);
    public static final CallingConvention AARCH64_SME_PRESERVE_MOST_FROM_X0 = new CallingConvention(102);
    public static final CallingConvention AARCH64_SME_PRESERVE_MOST_FROM_X2 = new CallingConvention(103);
    public static final CallingConvention ARM64EC_THUNK_X64 = new CallingConvention(108);
    public static final CallingConvention ARM64EC_THUNK_NATIVE = new CallingConvention(109);
    public static final CallingConvention AARCH64_SME_PRESERVE_MOST_FROM_X1 = new CallingConvention(111);

    public CallingConvention {
        if (id < 0 || id > 1023) {
            throw new IllegalArgumentException("LLVM calling convention ID must be in [0, 1023]");
        }
    }
}
