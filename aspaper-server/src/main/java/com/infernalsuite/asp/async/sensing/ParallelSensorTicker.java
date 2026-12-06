package com.infernalsuite.asp.async.sensing;

import com.infernalsuite.asp.async.BomisuThreading;
import io.papermc.paper.entity.activation.ActivationRange;
import java.util.ArrayList;
import java.util.Set;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.sensing.AdultSensor;
import net.minecraft.world.entity.ai.sensing.AdultSensorAnyType;
import net.minecraft.world.entity.ai.sensing.AxolotlAttackablesSensor;
import net.minecraft.world.entity.ai.sensing.BreezeAttackEntitySensor;
import net.minecraft.world.entity.ai.sensing.DummySensor;
import net.minecraft.world.entity.ai.sensing.FrogAttackablesSensor;
import net.minecraft.world.entity.ai.sensing.GolemSensor;
import net.minecraft.world.entity.ai.sensing.HurtBySensor;
import net.minecraft.world.entity.ai.sensing.IsInWaterSensor;
import net.minecraft.world.entity.ai.sensing.MobSensor;
import net.minecraft.world.entity.ai.sensing.NearestItemSensor;
import net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor;
import net.minecraft.world.entity.ai.sensing.PiglinBruteSpecificSensor;
import net.minecraft.world.entity.ai.sensing.PlayerSensor;
import net.minecraft.world.entity.ai.sensing.Sensor;
import net.minecraft.world.entity.ai.sensing.TemptingSensor;
import net.minecraft.world.entity.ai.sensing.VillagerBabiesSensor;
import net.minecraft.world.entity.ai.sensing.VillagerHostilesSensor;
import net.minecraft.world.entity.ai.sensing.WardenEntitySensor;
import net.minecraft.world.level.entity.EntityTickList;

/**
 * Level 3.2 multithreading: executes audited read-only vanilla Brain AI sensors in parallel
 * across {@link BomisuThreading#BARRIER_POOL} immediately before {@code entityTickList.forEach},
 * while the world state is completely frozen.
 * <p>
 * POI-accessing sensors ({@code NearestBedSensor}, {@code SecondaryPoiSensor}) and any custom
 * plugin-subclassed sensors are intentionally excluded and continue running sequentially inside
 * {@link Brain#tick}.
 */
public final class ParallelSensorTicker {
    private static final int MIN_PARALLEL_ENTITIES = 16;
    private static final int MIN_BATCH_SIZE = 8;

    private static final Set<Class<?>> PARALLEL_SAFE_SENSORS = Set.of(
        DummySensor.class,
        NearestLivingEntitySensor.class,
        NearestItemSensor.class,
        PlayerSensor.class,
        HurtBySensor.class,
        VillagerHostilesSensor.class,
        VillagerBabiesSensor.class,
        GolemSensor.class,
        AdultSensor.class,
        AdultSensorAnyType.class,
        AxolotlAttackablesSensor.class,
        TemptingSensor.class,
        FrogAttackablesSensor.class,
        IsInWaterSensor.class,
        WardenEntitySensor.class,
        BreezeAttackEntitySensor.class,
        PiglinBruteSpecificSensor.class,
        MobSensor.class
    );

    private ParallelSensorTicker() {}

    public static boolean isParallelSafe(final Sensor<?> sensor) {
        return sensor != null && PARALLEL_SAFE_SENSORS.contains(sensor.getClass());
    }

    public static void tickLevelSensors(
        final ServerLevel level,
        final EntityTickList entityTickList,
        final TickRateManager tickRateManager
    ) {
        if (!BomisuThreading.PARALLEL_SENSORS || BomisuThreading.BARRIER_POOL == null) {
            return;
        }

        final ArrayList<LivingEntity> candidates = level.parallelSensorEntities;
        candidates.clear();

        entityTickList.forEach(entity -> {
            if (entity instanceof LivingEntity living
                && !living.isRemoved()
                && !tickRateManager.isEntityFrozen(living)
                && ActivationRange.checkIfActive(living)) {
                final Brain<?> brain = living.getBrain();
                if (!brain.isBrainDead() && brain.hasParallelSensors()) {
                    candidates.add(living);
                }
            }
        });

        final int count = candidates.size();
        if (count < MIN_PARALLEL_ENTITIES) {
            candidates.clear();
            return;
        }

        final long gameTime = level.getGameTime();
        try {
            BomisuThreading.runParallel(count, MIN_BATCH_SIZE, (from, to) -> {
                for (int i = from; i < to; i++) {
                    final LivingEntity living = candidates.get(i);
                    living.getBrain().tickParallelSensors(level, living, gameTime);
                }
            });
        } finally {
            candidates.clear();
        }
    }
}
