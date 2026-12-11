package gd.script.justclang.llvm;

import java.util.List;
import java.util.Optional;

/** A read-only view of a natural loop from {@link LoopInfo}, identified by its header. */
public final class Loop {
    private final LoopInfo info;
    private final BasicBlock header;

    Loop(LoopInfo info, BasicBlock header) {
        this.info = info;
        this.header = header;
    }

    public BasicBlock getHeader() {
        return header;
    }

    public Optional<Loop> getParentLoop() {
        return info.getBlock(header, LoopInfo.LoopBlock.PARENT_HEADER).map(parent -> new Loop(info, parent));
    }

    public List<Loop> getSubLoops() {
        return info.getBlocks(header, LoopInfo.LoopBlocks.SUBLOOP_HEADERS).stream()
                .map(child -> new Loop(info, child)).toList();
    }

    /** Returns all loop blocks, including the blocks of its subloops. */
    public List<BasicBlock> getBlocks() {
        return info.getBlocks(header, LoopInfo.LoopBlocks.MEMBERS);
    }

    public Optional<BasicBlock> getLoopPreheader() {
        return info.getBlock(header, LoopInfo.LoopBlock.PREHEADER);
    }

    /** Returns the latch when the loop has exactly one latch. */
    public Optional<BasicBlock> getLoopLatch() {
        return info.getBlock(header, LoopInfo.LoopBlock.LATCH);
    }

    /** Returns the distinct blocks outside the loop with a predecessor inside it. */
    public List<BasicBlock> getUniqueExitBlocks() {
        return info.getBlocks(header, LoopInfo.LoopBlocks.UNIQUE_EXITS);
    }
}
