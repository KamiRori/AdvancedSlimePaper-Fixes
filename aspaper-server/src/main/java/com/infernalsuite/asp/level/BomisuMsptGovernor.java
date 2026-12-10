package com.infernalsuite.asp.level;

import com.mojang.logging.LogUtils;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;

/**
 * Adaptive real-time MSPT governor for Bomisu Anti-ESP.
 * <p>
 * Monitors per-tick execution time and reacts quickly to sudden MSPT spikes by shedding
 * Anti-ESP workload in strict priority order so the server stays at 20 TPS:
 * <ul>
 *   <li>Level 0 (NORMAL): Full raytracing + full underground decoys (fake stashes/spawners) + full masking + full PlayerOcclusion</li>
 *   <li>Level 1 (NO_RAYTRACE): Block raytracing (ChestSight) completely paused; DecoyView promotions paused (withdrawals kept)</li>
 *   <li>Level 2 (REDUCED_MASKING): Underground decoys (fake stashes/spawners) disabled; PlayerOcclusion budget halved</li>
 *   <li>Level 3 (MINIMAL_MASKING): Only high-value containers (@chests + @shulkers) masked; PlayerOcclusion budget 25%</li>
 *   <li>Level 4 (EMERGENCY_OFF): All StorageFog masking &amp; raytracing bypassed; PlayerOcclusion geometry paused</li>
 * </ul>
 * Recovery back down is gated by hysteresis ({@code recovery-margin-ms} for {@code recovery-hold-ticks})
 * to prevent oscillation.
 */
public final class BomisuMsptGovernor {
    private static final Logger LOGGER = LogUtils.getClassLogger();

    public static final int LEVEL_NORMAL = 0;
    public static final int LEVEL_NO_RAYTRACE = 1;
    public static final int LEVEL_REDUCED_MASKING = 2;
    public static final int LEVEL_MINIMAL_MASKING = 3;
    public static final int LEVEL_EMERGENCY_OFF = 4;
    /** Manual-only mode: 100% PlayerOcclusion (player raytracing) with all block masking, block raytracing, and decoys OFF. */
    public static final int LEVEL_PLAYERS_ONLY = 5;

    private static volatile int currentLevel = LEVEL_NORMAL;
    private static volatile int manualOverride = -1; // -1 = auto, 0..5 = forced
    private static volatile double emaFastMs = 0.0;
    private static volatile double emaSlowMs = 0.0;
    private static volatile double lastTickMs = 0.0;
    private static int warmupTicks = 0;
    private static int consecutiveHighTicks = 0;
    private static int consecutiveCalmTicks = 0;
    private static boolean initialized = false;
    private static final int WARMUP_TICKS = 100; // ignore first 5s of JIT/worldgen startup spikes

    private BomisuMsptGovernor() {}

    public static int level() {
        int ov = manualOverride;
        if (ov >= LEVEL_NORMAL && ov <= LEVEL_PLAYERS_ONLY) return ov;
        if (!BomisuAntiEspConfig.governorEnabled()) return LEVEL_NORMAL;
        return currentLevel;
    }

    public static int manualOverride() {
        return manualOverride;
    }

    public static void setManualOverride(int forcedLevel) {
        int prevEffective = level();
        manualOverride = (forcedLevel >= LEVEL_NORMAL && forcedLevel <= LEVEL_PLAYERS_ONLY) ? forcedLevel : -1;
        int nextEffective = level();
        if (prevEffective != nextEffective) {
            onLevelTransition(prevEffective, nextEffective, "manual");
        }
    }

    public static String levelName(int lvl) {
        return switch (lvl) {
            case LEVEL_NORMAL -> "0:NORMAL (pelna ochrona)";
            case LEVEL_NO_RAYTRACE -> "1:NO_RAYTRACE (raytracing OFF)";
            case LEVEL_REDUCED_MASKING -> "2:REDUCED_MASKING (raytracing+decoys OFF)";
            case LEVEL_MINIMAL_MASKING -> "3:MINIMAL_MASKING (tylko skrzynie+shulkery)";
            case LEVEL_EMERGENCY_OFF -> "4:EMERGENCY_OFF (maskowanie OFF)";
            case LEVEL_PLAYERS_ONLY -> "5:PLAYERS_ONLY (tylko raytracing graczy)";
            default -> String.valueOf(lvl);
        };
    }

    public static double fastMspt() { return emaFastMs; }
    public static double slowMspt() { return emaSlowMs; }
    public static double lastTickMspt() { return lastTickMs; }

    public static boolean isRaytraceAllowed() {
        return level() < LEVEL_NO_RAYTRACE;
    }

    public static boolean isDecoyPromotionsAllowed() {
        return level() < LEVEL_NO_RAYTRACE;
    }

    public static boolean isDecoysAllowed() {
        return level() < LEVEL_REDUCED_MASKING;
    }

    public static boolean isMinimalMaskingOnly() {
        return level() == LEVEL_MINIMAL_MASKING;
    }

    public static boolean isMaskingAllowed() {
        return level() < LEVEL_EMERGENCY_OFF;
    }

    public static double occlusionBudgetScale() {
        return switch (level()) {
            case LEVEL_NORMAL, LEVEL_NO_RAYTRACE, LEVEL_PLAYERS_ONLY -> 1.0;
            case LEVEL_REDUCED_MASKING -> 0.5;
            case LEVEL_MINIMAL_MASKING -> 0.25;
            default -> 0.0;
        };
    }

    /** Called once per server tick from {@code MinecraftServer.recordEndOfTick()}. */
    public static void recordTick(double tickMs) {
        if (!Double.isFinite(tickMs) || tickMs < 0.0) return;
        // Clamp extreme startup/GC pause outliers so EMA recovers cleanly
        double clamped = Math.min(tickMs, 150.0);
        lastTickMs = clamped;
        if (warmupTicks < WARMUP_TICKS) {
            warmupTicks++;
            if (!initialized) {
                emaFastMs = clamped;
                emaSlowMs = clamped;
                initialized = true;
            } else {
                emaFastMs = emaFastMs * 0.75 + clamped * 0.25;
                emaSlowMs = emaSlowMs * 0.90 + clamped * 0.10;
            }
            return;
        }
        emaFastMs = emaFastMs * 0.75 + clamped * 0.25;
        emaSlowMs = emaSlowMs * 0.90 + clamped * 0.10;

        if (manualOverride >= 0 || !BomisuAntiEspConfig.governorEnabled()) {
            return;
        }

        BomisuAntiEspConfig.Snapshot cfg = BomisuAntiEspConfig.get();
        // Use smoothed fast EMA (~4-tick window) so a single isolated GC tick never jumps straight to EMERGENCY_OFF.
        double metric = emaFastMs;
        boolean suddenSpike = (clamped - emaSlowMs) >= cfg.govSpikeJumpMs && clamped >= cfg.govRaytraceOffMs && emaFastMs >= cfg.govRaytraceOffMs * 0.80;

        int desired;
        if (metric >= cfg.govEmergencyOffMs) {
            desired = LEVEL_EMERGENCY_OFF;
        } else if (metric >= cfg.govMinimalMaskingMs) {
            desired = LEVEL_MINIMAL_MASKING;
        } else if (metric >= cfg.govReducedMaskingMs) {
            desired = LEVEL_REDUCED_MASKING;
        } else if (metric >= cfg.govRaytraceOffMs || suddenSpike) {
            desired = LEVEL_NO_RAYTRACE;
        } else {
            desired = LEVEL_NORMAL;
        }

        int curr = currentLevel;
        if (desired > curr) {
            consecutiveCalmTicks = 0;
            consecutiveHighTicks++;
            // Step up strictly one level at a time (0 -> 1 -> 2 -> 3 -> 4) so raytracing drops first,
            // then masking sheds progressively under sustained high MSPT.
            int requiredTicks = (curr == LEVEL_NORMAL && suddenSpike) ? 2 : 3;
            if (consecutiveHighTicks >= requiredTicks) {
                int next = curr + 1;
                currentLevel = next;
                consecutiveHighTicks = 0;
                onLevelTransition(curr, next, String.format("tick=%.1fms fast=%.1fms slow=%.1fms", clamped, emaFastMs, emaSlowMs));
            }
        } else {
            consecutiveHighTicks = 0;
            if (curr > LEVEL_NORMAL) {
                double recoverBelow = thresholdFor(cfg, curr) - cfg.govRecoveryMarginMs;
                if (Math.max(emaFastMs, emaSlowMs) <= recoverBelow && clamped <= thresholdFor(cfg, curr)) {
                    consecutiveCalmTicks++;
                    if (consecutiveCalmTicks >= cfg.govRecoveryHoldTicks) {
                        int next = curr - 1;
                        currentLevel = next;
                        consecutiveCalmTicks = 0;
                        onLevelTransition(curr, next, String.format("recovered fast=%.1fms slow=%.1fms", emaFastMs, emaSlowMs));
                    }
                } else {
                    consecutiveCalmTicks = 0;
                }
            }
        }
    }

    private static double thresholdFor(BomisuAntiEspConfig.Snapshot cfg, int lvl) {
        return switch (lvl) {
            case LEVEL_NO_RAYTRACE -> cfg.govRaytraceOffMs;
            case LEVEL_REDUCED_MASKING -> cfg.govReducedMaskingMs;
            case LEVEL_MINIMAL_MASKING -> cfg.govMinimalMaskingMs;
            case LEVEL_EMERGENCY_OFF -> cfg.govEmergencyOffMs;
            default -> 0.0;
        };
    }

    private static void onLevelTransition(int prev, int next, String reason) {
        // Bump section cache version whenever the masked-block set changes (entering/leaving level 3, 4, or 5)
        boolean prevMasking = prev < LEVEL_EMERGENCY_OFF;
        boolean nextMasking = next < LEVEL_EMERGENCY_OFF;
        boolean maskingSetChanged = (prev == LEVEL_MINIMAL_MASKING) != (next == LEVEL_MINIMAL_MASKING)
            || prevMasking != nextMasking;
        if (maskingSetChanged) {
            BomisuAntiEspConfig.bumpVersionOnly();
        }
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null && server.getPlayerList() != null) {
            if ("manual".equals(reason) && prevMasking != nextMasking) {
                for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                    if (p.chestSight != null) p.chestSight.resetForConfigReload(p);
                }
            } else if (prev >= LEVEL_NO_RAYTRACE && next == LEVEL_NORMAL) {
                for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                    if (p.chestSight != null) p.chestSight.invalidate();
                }
            }
        }
        LOGGER.info("[BomisuAntiESP] MSPT Governor {} -> {} ({})", levelName(prev), levelName(next), reason);
    }
}
