package com.infernalsuite.asp.async.pathfinding;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Petal-style asynchronous {@link Path} computed on {@code Bomisu-Pathfind}.
 * <p>
 * PathNavigation checks {@link #isProcessed()} to avoid blocking the main tick thread while the
 * A* search runs in the background. Any external caller (vanilla Goals, plugins) invoking standard
 * {@link Path} methods transparently triggers {@link #ensureProcessed()} (work-stealing if queued,
 * or awaiting completion if already in-flight) so callers never observe uninitialized path data.
 */
public final class AsyncPath extends Path {
    private enum State {
        WAITING,
        PROCESSING,
        PROCESSED
    }

    private final AtomicReference<State> state = new AtomicReference<>(State.WAITING);
    private volatile @Nullable Supplier<@Nullable Path> pathSupplier;
    private boolean firstTickHandled = false;

    public AsyncPath(final BlockPos fallbackTarget, final Supplier<@Nullable Path> pathSupplier) {
        super(new ArrayList<>(), fallbackTarget, false);
        this.pathSupplier = pathSupplier;
    }

    @Override
    public boolean isProcessed() {
        return this.state.get() == State.PROCESSED;
    }

    /** Returns true exactly once on the tick thread after processing completes. */
    public boolean consumeFirstReadyTick() {
        if (!this.firstTickHandled && this.isProcessed()) {
            this.firstTickHandled = true;
            return true;
        }
        return false;
    }

    /** Executes the path computation if still queued, or waits for an in-flight worker to finish. */
    public void process() {
        final State current = this.state.get();
        if (current == State.PROCESSED) {
            return;
        }
        if (this.state.compareAndSet(State.WAITING, State.PROCESSING)) {
            final Supplier<@Nullable Path> supplier = this.pathSupplier;
            this.pathSupplier = null;
            Path result = null;
            try {
                if (supplier != null) {
                    result = supplier.get();
                }
            } finally {
                synchronized (this) {
                    if (result != null) {
                        this.copyResolvedFrom(result);
                    }
                    this.state.set(State.PROCESSED);
                    this.notifyAll();
                }
            }
            return;
        }
        synchronized (this) {
            boolean interrupted = false;
            while (this.state.get() != State.PROCESSED) {
                try {
                    this.wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void ensureProcessed() {
        if (this.state.get() != State.PROCESSED) {
            this.process();
        }
    }

    @Override
    public void advance() {
        this.ensureProcessed();
        super.advance();
    }

    @Override
    public boolean notStarted() {
        this.ensureProcessed();
        return super.notStarted();
    }

    @Override
    public boolean isDone() {
        this.ensureProcessed();
        return super.isDone();
    }

    @Override
    public @Nullable Node getEndNode() {
        this.ensureProcessed();
        return super.getEndNode();
    }

    @Override
    public Node getNode(final int i) {
        this.ensureProcessed();
        return super.getNode(i);
    }

    @Override
    public void truncateNodes(final int index) {
        this.ensureProcessed();
        super.truncateNodes(index);
    }

    @Override
    public void replaceNode(final int index, final Node replaceWith) {
        this.ensureProcessed();
        super.replaceNode(index, replaceWith);
    }

    @Override
    public int getNodeCount() {
        this.ensureProcessed();
        return super.getNodeCount();
    }

    @Override
    public int getNextNodeIndex() {
        this.ensureProcessed();
        return super.getNextNodeIndex();
    }

    @Override
    public void setNextNodeIndex(final int nextNodeIndex) {
        this.ensureProcessed();
        super.setNextNodeIndex(nextNodeIndex);
    }

    @Override
    public Vec3 getEntityPosAtNode(final Entity entity, final int index) {
        this.ensureProcessed();
        return super.getEntityPosAtNode(entity, index);
    }

    @Override
    public BlockPos getNodePos(final int index) {
        this.ensureProcessed();
        return super.getNodePos(index);
    }

    @Override
    public Vec3 getNextEntityPos(final Entity entity) {
        this.ensureProcessed();
        return super.getNextEntityPos(entity);
    }

    @Override
    public BlockPos getNextNodePos() {
        this.ensureProcessed();
        return super.getNextNodePos();
    }

    @Override
    public Node getNextNode() {
        this.ensureProcessed();
        return super.getNextNode();
    }

    @Override
    public @Nullable Node getPreviousNode() {
        this.ensureProcessed();
        return super.getPreviousNode();
    }

    @Override
    public boolean sameAs(final @Nullable Path path) {
        if (path == this) {
            return true;
        }
        this.ensureProcessed();
        return super.sameAs(path);
    }

    @Override
    public boolean equals(final Object obj) {
        if (obj == this) {
            return true;
        }
        this.ensureProcessed();
        return super.equals(obj);
    }

    @Override
    public int hashCode() {
        this.ensureProcessed();
        return super.hashCode();
    }

    @Override
    public boolean canReach() {
        this.ensureProcessed();
        return super.canReach();
    }

    @Override
    public Path.@Nullable DebugData debugData() {
        this.ensureProcessed();
        return super.debugData();
    }

    @Override
    public void writeToStream(final FriendlyByteBuf buffer) {
        this.ensureProcessed();
        super.writeToStream(buffer);
    }

    @Override
    public BlockPos getTarget() {
        this.ensureProcessed();
        return super.getTarget();
    }

    @Override
    public float getDistToTarget() {
        this.ensureProcessed();
        return super.getDistToTarget();
    }

    @Override
    public Path copy() {
        this.ensureProcessed();
        return super.copy();
    }
}
