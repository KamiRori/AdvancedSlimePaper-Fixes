package com.infernalsuite.asp.async.pathfinding;

import com.infernalsuite.asp.async.BomisuThreading;
import com.mojang.logging.LogUtils;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.PathNavigationRegion;
import net.minecraft.world.level.pathfinder.FlyNodeEvaluator;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathFinder;
import net.minecraft.world.level.pathfinder.SwimNodeEvaluator;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Dispatches standard vanilla A* pathfinding searches onto {@link BomisuThreading#PATHFIND_POOL}
 * using isolated {@link NodeEvaluator} and {@link PathFinder} instances per task.
 * Custom plugin-subclassed NodeEvaluators automatically fall back to synchronous execution.
 */
public final class AsyncPathProcessor {
    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final ThreadLocal<Boolean> IN_ASYNC_PATHFIND = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private AsyncPathProcessor() {}

    public static boolean isAsyncPathThread() {
        return IN_ASYNC_PATHFIND.get();
    }

    public static boolean canRunAsync(final NodeEvaluator evaluator) {
        if (!BomisuThreading.ASYNC_PATHFINDING || BomisuThreading.PATHFIND_POOL == null || evaluator == null) {
            return false;
        }
        final Class<?> cls = evaluator.getClass();
        return cls == WalkNodeEvaluator.class
            || cls == FlyNodeEvaluator.class
            || cls == SwimNodeEvaluator.class;
    }

    public static AsyncPath submit(
        final NodeEvaluator template,
        final int maxVisitedNodes,
        final PathNavigationRegion region,
        final Mob mob,
        final Set<BlockPos> targets,
        final float maxPathLength,
        final int reachRange,
        final float maxVisitedNodesMultiplier
    ) {
        final NodeEvaluatorFeatures features = NodeEvaluatorFeatures.capture(template);
        final BlockPos fallbackTarget = targets.iterator().next();
        final Set<BlockPos> targetsCopy = Set.copyOf(targets);

        final AsyncPath asyncPath = new AsyncPath(fallbackTarget, () -> {
            final boolean prev = IN_ASYNC_PATHFIND.get();
            IN_ASYNC_PATHFIND.set(Boolean.TRUE);
            try {
                final NodeEvaluator localEvaluator = features.createEvaluator();
                final PathFinder localFinder = new PathFinder(localEvaluator, maxVisitedNodes);
                return localFinder.findPath(region, mob, targetsCopy, maxPathLength, reachRange, maxVisitedNodesMultiplier);
            } catch (Throwable t) {
                LOGGER.warn("Bomisu async pathfinding failed for {}", mob.getType(), t);
                return null;
            } finally {
                IN_ASYNC_PATHFIND.set(prev);
            }
        });

        try {
            BomisuThreading.PATHFIND_POOL.execute(asyncPath::process);
        } catch (Throwable t) {
            asyncPath.process();
        }
        return asyncPath;
    }

    private record NodeEvaluatorFeatures(
        int kind,
        boolean canPassDoors,
        boolean canOpenDoors,
        boolean canFloat,
        boolean canWalkOverFences,
        boolean extraFlag
    ) {
        private static final int KIND_WALK = 0;
        private static final int KIND_FLY = 1;
        private static final int KIND_SWIM = 2;

        static NodeEvaluatorFeatures capture(final NodeEvaluator eval) {
            final Class<?> cls = eval.getClass();
            int kind;
            boolean extra = false;
            if (cls == WalkNodeEvaluator.class) {
                kind = KIND_WALK;
            } else if (cls == FlyNodeEvaluator.class) {
                kind = KIND_FLY;
            } else if (cls == SwimNodeEvaluator.class) {
                kind = KIND_SWIM;
                extra = ((SwimNodeEvaluator) eval).isAllowBreaching();
            } else {
                throw new IllegalArgumentException("Unsupported NodeEvaluator: " + cls.getName());
            }
            return new NodeEvaluatorFeatures(
                kind,
                eval.canPassDoors(),
                eval.canOpenDoors(),
                eval.canFloat(),
                eval.canWalkOverFences(),
                extra
            );
        }

        NodeEvaluator createEvaluator() {
            final NodeEvaluator eval = switch (this.kind) {
                case KIND_WALK -> new WalkNodeEvaluator();
                case KIND_FLY -> new FlyNodeEvaluator();
                case KIND_SWIM -> new SwimNodeEvaluator(this.extraFlag);
                default -> throw new IllegalStateException("Unknown kind " + this.kind);
            };
            eval.setCanPassDoors(this.canPassDoors);
            eval.setCanOpenDoors(this.canOpenDoors);
            eval.setCanFloat(this.canFloat);
            eval.setCanWalkOverFences(this.canWalkOverFences);
            return eval;
        }
    }
}
