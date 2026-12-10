package com.infernalsuite.asp.level;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.logging.LogUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.AbstractCauldronBlock;
import net.minecraft.world.level.block.AbstractChestBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FlowerPotBlock;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import org.bukkit.configuration.file.YamlConfiguration;
import org.slf4j.Logger;

/**
 * Runtime YAML configuration ({@code config/bomisu-antiesp.yml}) controlling which blocks
 * participate in Bomisu raytraced reveal ({@link ChestSight}) / masking ({@link StorageFog})
 * as well as underground fake spawners ({@link DecoyTerrain}).
 */
public final class BomisuAntiEspConfig {
    private static final Logger LOGGER = LogUtils.getClassLogger();
    private static final Path CONFIG_PATH = Paths.get("config", "bomisu-antiesp.yml");
    private static final AtomicInteger VERSION = new AtomicInteger(1);

    private static final String DEFAULT_YAML = """
            # Konfiguracja Bomisu Anti-ESP (raytracing blokow + fake spawnery)
            # Przeladowanie na zywo w grze: /bomisu-antiesp reload

            raytrace:
              # Bloki objete raytracingiem (ukryte za sciana jako kamien/deepslate,
              # natychmiast odslaniane gdy gracz ma na nie linie wzroku).
              #
              # Dostepne grupy (@...):
              #   @chests           - chest, trapped_chest, ender_chest (wszystkie AbstractChestBlock)
              #   @furnaces         - furnace, blast_furnace, smoker
              #   @composters       - composter
              #   @shulkers         - shulker_box i wszystkie 16 kolorowych shulkerow
              #   @barrels          - barrel
              #   @spawners         - spawner, trial_spawner
              #   @redstone_storage - hopper, dropper, dispenser, crafter
              #   @workstations     - brewing_stand, enchanting_table, lectern, beacon, chiseled_bookshelf, decorated_pot
              #
              # Mozesz tez wpisywac dowolne pojedyncze ID blokow, np. "minecraft:barrel", "minecraft:hopper".
              blocks:
                - "@chests"
                - "@furnaces"
                - "@composters"
                - "@shulkers"

              # Bloki wykluczone z raytracingu (nawet jesli naleza do grupy wyzej):
              exclude: []

            # Dodatkowe bloki, ktore maja byc maskowane za sciana poza strefa near (oproc wbudowanych storage).
            # Uwaga: kazdy blok z raytrace.blocks jest maskowany automatycznie.
            extra-masked-blocks: []

            fake-stashes:
              # Czy generowac falszywe podziemne stashe (zakopane fake skrzynki + podziemne struktury mineshaft/stronghold/trial)
              enabled: true
              # Poziom morza ponizej ktorego dzialaja podziemne fake stashe i fake spawnery.
              # "auto" = uzywa poziomu morza swiata (a dla aren SlimeWorld / flat z domyslnym -63 uzywa 63).
              sea-level: "auto"
              # Co ile ukrytych glebokich sekcji pojawia sie zakopana fake skrzynia (min 4; domyslnie 32)
              chest-rarity: 32

            fake-spawners:
              # Czy generowac falszywe spawnery pod ziemia w ukrytych sekcjach (dla zmylenia SpawnerESP / X-ray)
              enabled: true
              # Co ile ukrytych glebokich sekcji srednio pojawia sie fake dungeon ze spawnerem (min 4; domyslnie 256 = realistyczna rzadkosc)
              rarity: 256
              # Czy generowac pelna vanilla komnate dungeon (5x4x5..7x4x7 z cobblestone/mossy, cave_air i 1-2 skrzyniami przy scianach)
              dungeon-room: true
              # Lista mobow losowanych w NBT fake spawnerow (domyslnie dokladnie jak vanilla MonsterRoom: 50% zombie, 25% skeleton, 25% spider):
              mobs:
                - "minecraft:zombie"
                - "minecraft:zombie"
                - "minecraft:skeleton"
                - "minecraft:spider"

            mspt-governor:
              # Automatyczna ochrona TPS: gdy MSPT gwaltownie rosnie, najpierw calkowicie wylacza raytracing,
              # a potem po kolei zmniejsza ilosc maskowan, aby serwer zawsze utrzymal 20 TPS bez lagow.
              # Reczny podglad/test w grze: /bomisu-antiesp governor <auto|0|1|2|3|4>
              enabled: true
              # Poziom 1 (NO_RAYTRACE): wylacza calkowicie raytracing blokow (ChestSight) i promocje nowych fake sekcji
              raytrace-off-ms: 28.0
              # Poziom 2 (REDUCED_MASKING): dodatkowo wylacza podziemne fake stashe/spawnery i tnie budzet PlayerOcclusion o 50%
              reduced-masking-ms: 34.0
              # Poziom 3 (MINIMAL_MASKING): maskuje juz tylko glowne kontenery (@chests + @shulkers), PlayerOcclusion 25%
              minimal-masking-ms: 40.0
              # Poziom 4 (EMERGENCY_OFF): awaryjnie wylacza cale maskowanie i raycasting anti-ESP dla ratowania 20 TPS
              emergency-off-ms: 46.0
              # Nagly skok (ostatni tick - srednia wolna >= spike-jump-ms) natychmiast wlacza Poziom 1 bez czekania
              spike-jump-ms: 12.0
              # Histereza powrotu: o ile ms ponizej progu musi spasc MSPT przed powrotem na nizszy poziom
              recovery-margin-ms: 4.0
              # Ile kolejnych spokojnych tickow (20 = 1s) musi uplynac przed obnizeniem poziomu o 1
              recovery-hold-ticks: 60

            tnt-optimization:
              # Optymalizacje TNT i wybuchow (zero zmiany normalnej mechaniki PvP/armat)
              enabled: true
              # Pomija 1352 promieni blokow gdy srodek wybuchu jest w wodzie/lawie/obsydianie (100% vanilla-exact, ~100x szybciej)
              underwater-fast-exit: true
              # Wielokrotnego uzytku bufory wybuchow (eliminuje alokacje GC przy lancuchach TNT)
              reuse-scratch-buffers: true
              # Maksymalna liczba detonacji PrimedTnt na tick na swiat (nadmiarowe przesuwaja wybuch na kolejny tick, 0 = bez limitu)
              max-explosions-per-tick: 64
              # Maksymalna liczba nowych PrimedTnt z reakcji lancuchowej na tick na swiat (0 = bez limitu)
              max-chain-primes-per-tick: 128
              # Maksymalna liczba wizualnych pakietow ClientboundExplodePacket na gracza na tick (pakiety z knockbackiem ZAWSZE wysylane!)
              max-packets-per-player-per-tick: 8
              # Laczenie identycznych PrimedTnt w tym samym punkcie (z zachowaniem sily knockbacku)
              merge:
                enabled: true
                max-stack: 16
                radius: 0.25
            """;

    public static final class Snapshot {
        public final Set<Block> raytraceBlocks;
        public final Set<Block> maskedBlocks;
        public final Set<Block> minimalMaskedBlocks;
        public final boolean fakeStashesEnabled;
        public final int decoySeaLevel; // Integer.MIN_VALUE = auto
        public final int fakeStashChestRarity;
        public final boolean fakeSpawnersEnabled;
        public final int fakeSpawnersRarity;
        public final boolean fakeSpawnersDungeonRoom;
        public final List<String> fakeSpawnerMobs;
        public final List<String> configuredRaytraceEntries;

        // MSPT Governor
        public final boolean govEnabled;
        public final double govRaytraceOffMs;
        public final double govReducedMaskingMs;
        public final double govMinimalMaskingMs;
        public final double govEmergencyOffMs;
        public final double govSpikeJumpMs;
        public final double govRecoveryMarginMs;
        public final int govRecoveryHoldTicks;

        // TNT Optimization
        public final boolean tntEnabled;
        public final boolean tntUnderwaterFastExit;
        public final boolean tntReuseScratch;
        public final int tntMaxExplosionsPerTick;
        public final int tntMaxChainPrimesPerTick;
        public final int tntMaxPacketsPerPlayerPerTick;
        public final boolean tntMergeEnabled;
        public final int tntMergeMaxStack;
        public final double tntMergeRadius;

        Snapshot(
            Set<Block> raytraceBlocks,
            Set<Block> maskedBlocks,
            Set<Block> minimalMaskedBlocks,
            boolean fakeStashesEnabled,
            int decoySeaLevel,
            int fakeStashChestRarity,
            boolean fakeSpawnersEnabled,
            int fakeSpawnersRarity,
            boolean fakeSpawnersDungeonRoom,
            List<String> fakeSpawnerMobs,
            List<String> configuredRaytraceEntries,
            boolean govEnabled,
            double govRaytraceOffMs,
            double govReducedMaskingMs,
            double govMinimalMaskingMs,
            double govEmergencyOffMs,
            double govSpikeJumpMs,
            double govRecoveryMarginMs,
            int govRecoveryHoldTicks,
            boolean tntEnabled,
            boolean tntUnderwaterFastExit,
            boolean tntReuseScratch,
            int tntMaxExplosionsPerTick,
            int tntMaxChainPrimesPerTick,
            int tntMaxPacketsPerPlayerPerTick,
            boolean tntMergeEnabled,
            int tntMergeMaxStack,
            double tntMergeRadius
        ) {
            this.raytraceBlocks = raytraceBlocks;
            this.maskedBlocks = maskedBlocks;
            this.minimalMaskedBlocks = minimalMaskedBlocks;
            this.fakeStashesEnabled = fakeStashesEnabled;
            this.decoySeaLevel = decoySeaLevel;
            this.fakeStashChestRarity = fakeStashChestRarity;
            this.fakeSpawnersEnabled = fakeSpawnersEnabled;
            this.fakeSpawnersRarity = fakeSpawnersRarity;
            this.fakeSpawnersDungeonRoom = fakeSpawnersDungeonRoom;
            this.fakeSpawnerMobs = fakeSpawnerMobs;
            this.configuredRaytraceEntries = configuredRaytraceEntries;
            this.govEnabled = govEnabled;
            this.govRaytraceOffMs = govRaytraceOffMs;
            this.govReducedMaskingMs = govReducedMaskingMs;
            this.govMinimalMaskingMs = govMinimalMaskingMs;
            this.govEmergencyOffMs = govEmergencyOffMs;
            this.govSpikeJumpMs = govSpikeJumpMs;
            this.govRecoveryMarginMs = govRecoveryMarginMs;
            this.govRecoveryHoldTicks = govRecoveryHoldTicks;
            this.tntEnabled = tntEnabled;
            this.tntUnderwaterFastExit = tntUnderwaterFastExit;
            this.tntReuseScratch = tntReuseScratch;
            this.tntMaxExplosionsPerTick = tntMaxExplosionsPerTick;
            this.tntMaxChainPrimesPerTick = tntMaxChainPrimesPerTick;
            this.tntMaxPacketsPerPlayerPerTick = tntMaxPacketsPerPlayerPerTick;
            this.tntMergeEnabled = tntMergeEnabled;
            this.tntMergeMaxStack = tntMergeMaxStack;
            this.tntMergeRadius = tntMergeRadius;
        }
    }

    private static volatile Snapshot current;

    private BomisuAntiEspConfig() {}

    public static int version() {
        return VERSION.get();
    }

    static void bumpVersionOnly() {
        VERSION.incrementAndGet();
    }

    public static Snapshot get() {
        Snapshot s = current;
        if (s == null) {
            synchronized (BomisuAntiEspConfig.class) {
                s = current;
                if (s == null) {
                    s = loadInternal();
                    current = s;
                }
            }
        }
        return s;
    }

    public static void ensureLoaded() {
        get();
    }

    public static synchronized Snapshot reload() {
        Snapshot next = loadInternal();
        current = next;
        VERSION.incrementAndGet();
        DecoyTerrain.rebuildFakeSpawners();
        ChestSight.skyChanged();
        MinecraftServer server = MinecraftServer.getServer();
        if (server != null && server.getPlayerList() != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player.chestSight != null) {
                    player.chestSight.resetForConfigReload(player);
                }
            }
        }
        LOGGER.info(
            "[BomisuAntiESP] Reloaded config: {} raytraced blocks, {} masked blocks, fakeSpawners={} (rarity={}, dungeonRoom={}, mobs={})",
            next.raytraceBlocks.size(),
            next.maskedBlocks.size(),
            next.fakeSpawnersEnabled,
            next.fakeSpawnersRarity,
            next.fakeSpawnersDungeonRoom,
            next.fakeSpawnerMobs.size()
        );
        return next;
    }

    public static boolean isRaytraced(BlockState state) {
        return get().raytraceBlocks.contains(state.getBlock());
    }

    public static boolean isRaytraced(Block block) {
        return get().raytraceBlocks.contains(block);
    }

    public static boolean isMasked(BlockState state) {
        if (!BomisuMsptGovernor.isMaskingAllowed()) return false;
        Block block = state.getBlock();
        Snapshot s = get();
        if (BomisuMsptGovernor.isMinimalMaskingOnly()) {
            return s.minimalMaskedBlocks.contains(block);
        }
        return s.maskedBlocks.contains(block)
            || block instanceof FlowerPotBlock
            || block instanceof AbstractCauldronBlock;
    }

    public static boolean isMaskedBlock(Block block) {
        if (!BomisuMsptGovernor.isMaskingAllowed()) return false;
        Snapshot s = get();
        if (BomisuMsptGovernor.isMinimalMaskingOnly()) {
            return s.minimalMaskedBlocks.contains(block);
        }
        return s.maskedBlocks.contains(block)
            || block instanceof FlowerPotBlock
            || block instanceof AbstractCauldronBlock;
    }

    public static boolean governorEnabled() { return get().govEnabled; }
    public static boolean tntEnabled() { return get().tntEnabled; }
    public static boolean tntUnderwaterFastExit() { return get().tntUnderwaterFastExit; }
    public static boolean tntReuseScratch() { return get().tntReuseScratch; }
    public static int tntMaxPacketsPerPlayerPerTick() { return get().tntMaxPacketsPerPlayerPerTick; }

    public static boolean fakeStashesEnabled() {
        return get().fakeStashesEnabled;
    }

    public static int decoySeaLevel() {
        return get().decoySeaLevel;
    }

    public static int fakeStashChestRarity() {
        return get().fakeStashChestRarity;
    }

    public static boolean fakeSpawnersEnabled() {
        return get().fakeSpawnersEnabled;
    }

    public static int fakeSpawnersRarity() {
        return get().fakeSpawnersRarity;
    }

    public static boolean fakeSpawnersDungeonRoom() {
        return get().fakeSpawnersDungeonRoom;
    }

    public static List<String> fakeSpawnerMobs() {
        return get().fakeSpawnerMobs;
    }

    private static Set<Block> baseMaskedStorageBlocks() {
        Set<Block> blocks = new HashSet<>();
        for (BlockEntityType<?> type : List.of(
            BlockEntityTypes.CHEST, BlockEntityTypes.TRAPPED_CHEST, BlockEntityTypes.ENDER_CHEST,
            BlockEntityTypes.BARREL, BlockEntityTypes.SHULKER_BOX, BlockEntityTypes.DISPENSER,
            BlockEntityTypes.DROPPER, BlockEntityTypes.HOPPER, BlockEntityTypes.FURNACE,
            BlockEntityTypes.BLAST_FURNACE, BlockEntityTypes.SMOKER, BlockEntityTypes.BREWING_STAND,
            BlockEntityTypes.CRAFTER, BlockEntityTypes.SHELF, BlockEntityTypes.CHISELED_BOOKSHELF,
            BlockEntityTypes.DECORATED_POT, BlockEntityTypes.CAMPFIRE, BlockEntityTypes.JUKEBOX,
            BlockEntityTypes.LECTERN, BlockEntityTypes.BEEHIVE, BlockEntityTypes.BRUSHABLE_BLOCK,
            BlockEntityTypes.VAULT, BlockEntityTypes.TRIAL_SPAWNER, BlockEntityTypes.PISTON,
            BlockEntityTypes.ENCHANTING_TABLE, BlockEntityTypes.BEACON
        )) {
            blocks.addAll(type.validBlocks);
        }
        blocks.add(Blocks.COMPOSTER);
        blocks.add(Blocks.RESPAWN_ANCHOR);
        blocks.add(Blocks.END_PORTAL_FRAME);
        return blocks;
    }

    private static void addEntry(Set<Block> target, String rawEntry) {
        if (rawEntry == null) return;
        String entry = rawEntry.trim().toLowerCase(Locale.ROOT);
        if (entry.isEmpty()) return;
        switch (entry) {
            case "@chests" -> {
                target.addAll(BlockEntityTypes.CHEST.validBlocks);
                target.addAll(BlockEntityTypes.TRAPPED_CHEST.validBlocks);
                target.addAll(BlockEntityTypes.ENDER_CHEST.validBlocks);
                for (Block b : BuiltInRegistries.BLOCK) {
                    if (b instanceof AbstractChestBlock<?>) target.add(b);
                }
            }
            case "@furnaces" -> {
                target.add(Blocks.FURNACE);
                target.add(Blocks.BLAST_FURNACE);
                target.add(Blocks.SMOKER);
            }
            case "@composters" -> target.add(Blocks.COMPOSTER);
            case "@shulkers" -> target.addAll(BlockEntityTypes.SHULKER_BOX.validBlocks);
            case "@barrels" -> target.add(Blocks.BARREL);
            case "@spawners" -> {
                target.add(Blocks.SPAWNER);
                target.add(Blocks.TRIAL_SPAWNER);
            }
            case "@redstone_storage" -> {
                target.add(Blocks.HOPPER);
                target.add(Blocks.DROPPER);
                target.add(Blocks.DISPENSER);
                target.add(Blocks.CRAFTER);
            }
            case "@workstations" -> {
                target.add(Blocks.BREWING_STAND);
                target.add(Blocks.ENCHANTING_TABLE);
                target.add(Blocks.LECTERN);
                target.add(Blocks.BEACON);
                target.add(Blocks.CHISELED_BOOKSHELF);
                target.add(Blocks.DECORATED_POT);
            }
            default -> {
                Identifier id = Identifier.tryParse(entry.contains(":") ? entry : "minecraft:" + entry);
                if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) {
                    LOGGER.warn("[BomisuAntiESP] Unknown block id in config/bomisu-antiesp.yml: '{}'", rawEntry);
                    return;
                }
                Block block = BuiltInRegistries.BLOCK.getValue(id);
                if (block != null && block != Blocks.AIR) {
                    target.add(block);
                }
            }
        }
    }

    private static Snapshot loadInternal() {
        try {
            if (!Files.exists(CONFIG_PATH)) {
                Path parent = CONFIG_PATH.getParent();
                if (parent != null) Files.createDirectories(parent);
                Files.writeString(CONFIG_PATH, DEFAULT_YAML, StandardCharsets.UTF_8);
                LOGGER.info("[BomisuAntiESP] Created default configuration at {}", CONFIG_PATH.toAbsolutePath());
            }
        } catch (IOException e) {
            LOGGER.warn("[BomisuAntiESP] Failed to write default config {}", CONFIG_PATH, e);
        }

        YamlConfiguration yaml = new YamlConfiguration();
        try {
            if (Files.exists(CONFIG_PATH)) {
                yaml.loadFromString(Files.readString(CONFIG_PATH, StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            LOGGER.error("[BomisuAntiESP] Failed to parse {}, using defaults", CONFIG_PATH, e);
        }

        List<String> raytraceEntries = yaml.isList("raytrace.blocks")
            ? yaml.getStringList("raytrace.blocks")
            : List.of("@chests", "@furnaces", "@composters", "@shulkers");
        List<String> excludeEntries = yaml.getStringList("raytrace.exclude");
        List<String> extraMaskedEntries = yaml.getStringList("extra-masked-blocks");

        Set<Block> raytraced = new LinkedHashSet<>();
        for (String entry : raytraceEntries) addEntry(raytraced, entry);
        Set<Block> excluded = new HashSet<>();
        for (String entry : excludeEntries) addEntry(excluded, entry);
        raytraced.removeAll(excluded);

        Set<Block> masked = baseMaskedStorageBlocks();
        masked.addAll(raytraced);
        for (String entry : extraMaskedEntries) addEntry(masked, entry);

        Set<Block> minimalMasked = new HashSet<>();
        addEntry(minimalMasked, "@chests");
        addEntry(minimalMasked, "@shulkers");

        boolean fakeStashesEnabled = yaml.getBoolean("fake-stashes.enabled", true);
        int decoySeaLevel = Integer.MIN_VALUE;
        if (yaml.isInt("fake-stashes.sea-level")) {
            decoySeaLevel = yaml.getInt("fake-stashes.sea-level");
        } else if (yaml.isString("fake-stashes.sea-level")) {
            String rawSea = yaml.getString("fake-stashes.sea-level", "auto").trim();
            if (!rawSea.equalsIgnoreCase("auto") && !rawSea.isEmpty()) {
                try {
                    decoySeaLevel = Integer.parseInt(rawSea);
                } catch (NumberFormatException ignored) {
                    LOGGER.warn("[BomisuAntiESP] Invalid fake-stashes.sea-level value '{}', using auto", rawSea);
                }
            }
        }
        int fakeStashChestRarity = Math.max(4, yaml.getInt("fake-stashes.chest-rarity", 32));

        boolean fakeSpawnersEnabled = yaml.getBoolean("fake-spawners.enabled", true);
        int rarity = Math.max(4, yaml.getInt("fake-spawners.rarity", 256));
        boolean dungeonRoom = yaml.getBoolean("fake-spawners.dungeon-room", true);
        List<String> rawMobs = yaml.isList("fake-spawners.mobs")
            ? yaml.getStringList("fake-spawners.mobs")
            : List.of("minecraft:zombie", "minecraft:zombie", "minecraft:skeleton", "minecraft:spider");
        List<String> validMobs = new ArrayList<>();
        for (String mob : rawMobs) {
            if (mob == null || mob.isBlank()) continue;
            String normalized = mob.trim().toLowerCase(Locale.ROOT);
            if (!normalized.contains(":")) normalized = "minecraft:" + normalized;
            Identifier id = Identifier.tryParse(normalized);
            if (id != null && BuiltInRegistries.ENTITY_TYPE.containsKey(id)) {
                validMobs.add(id.toString());
            } else {
                LOGGER.warn("[BomisuAntiESP] Unknown fake-spawner mob id: '{}'", mob);
            }
        }
        if (validMobs.isEmpty()) {
            validMobs = List.of("minecraft:zombie", "minecraft:zombie", "minecraft:skeleton", "minecraft:spider");
        }

        boolean govEnabled = yaml.getBoolean("mspt-governor.enabled", true);
        double govRaytraceOffMs = Math.max(5.0, yaml.getDouble("mspt-governor.raytrace-off-ms", 28.0));
        double govReducedMaskingMs = Math.max(govRaytraceOffMs + 1.0, yaml.getDouble("mspt-governor.reduced-masking-ms", 34.0));
        double govMinimalMaskingMs = Math.max(govReducedMaskingMs + 1.0, yaml.getDouble("mspt-governor.minimal-masking-ms", 40.0));
        double govEmergencyOffMs = Math.max(govMinimalMaskingMs + 1.0, yaml.getDouble("mspt-governor.emergency-off-ms", 46.0));
        double govSpikeJumpMs = Math.max(2.0, yaml.getDouble("mspt-governor.spike-jump-ms", 12.0));
        double govRecoveryMarginMs = Math.max(1.0, yaml.getDouble("mspt-governor.recovery-margin-ms", 4.0));
        int govRecoveryHoldTicks = Math.max(10, yaml.getInt("mspt-governor.recovery-hold-ticks", 60));

        boolean tntEnabled = yaml.getBoolean("tnt-optimization.enabled", true);
        boolean tntUnderwaterFastExit = yaml.getBoolean("tnt-optimization.underwater-fast-exit", true);
        boolean tntReuseScratch = yaml.getBoolean("tnt-optimization.reuse-scratch-buffers", true);
        int tntMaxExplosionsPerTick = Math.max(0, yaml.getInt("tnt-optimization.max-explosions-per-tick", 64));
        int tntMaxChainPrimesPerTick = Math.max(0, yaml.getInt("tnt-optimization.max-chain-primes-per-tick", 128));
        int tntMaxPacketsPerPlayerPerTick = Math.max(0, yaml.getInt("tnt-optimization.max-packets-per-player-per-tick", 8));
        boolean tntMergeEnabled = yaml.getBoolean("tnt-optimization.merge.enabled", true);
        int tntMergeMaxStack = Math.max(1, yaml.getInt("tnt-optimization.merge.max-stack", 16));
        double tntMergeRadius = Math.max(0.05, Math.min(2.0, yaml.getDouble("tnt-optimization.merge.radius", 0.25)));

        return new Snapshot(
            Set.copyOf(raytraced),
            Set.copyOf(masked),
            Set.copyOf(minimalMasked),
            fakeStashesEnabled,
            decoySeaLevel,
            fakeStashChestRarity,
            fakeSpawnersEnabled,
            rarity,
            dungeonRoom,
            Collections.unmodifiableList(validMobs),
            List.copyOf(raytraceEntries),
            govEnabled,
            govRaytraceOffMs,
            govReducedMaskingMs,
            govMinimalMaskingMs,
            govEmergencyOffMs,
            govSpikeJumpMs,
            govRecoveryMarginMs,
            govRecoveryHoldTicks,
            tntEnabled,
            tntUnderwaterFastExit,
            tntReuseScratch,
            tntMaxExplosionsPerTick,
            tntMaxChainPrimesPerTick,
            tntMaxPacketsPerPlayerPerTick,
            tntMergeEnabled,
            tntMergeMaxStack,
            tntMergeRadius
        );
    }

    public static void registerCommand(CommandDispatcher<CommandSourceStack> dispatcher) {
        ensureLoaded();
        dispatcher.register(
            Commands.literal("bomisu-antiesp")
                .requires(Commands.hasPermission(Commands.LEVEL_OWNERS))
                .then(Commands.literal("reload").executes(ctx -> {
                    Snapshot s = reload();
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        "[BomisuAntiESP] Przeladowano config/bomisu-antiesp.yml: raytrace=" + s.raytraceBlocks.size()
                            + " blokow " + s.configuredRaytraceEntries
                            + ", fake-spawners=" + (s.fakeSpawnersEnabled ? "ON (1/" + s.fakeSpawnersRarity + ", dungeon=" + s.fakeSpawnersDungeonRoom + ")" : "OFF")
                    ), true);
                    return 1;
                }))
                .then(Commands.literal("info").executes(ctx -> {
                    Snapshot s = get();
                    var level = ctx.getSource().getLevel();
                    String worldInfo = level != null
                        ? " | Swiat " + level.dimension().identifier() + ": decoys=" + StorageFog.isOverworldLike(level) + ", seaLevel=" + StorageFog.effectiveSeaLevel(level)
                        : "";
                    String govInfo = String.format(
                        " | MSPT Governor: %s (fast=%.1fms slow=%.1fms%s)",
                        BomisuMsptGovernor.levelName(BomisuMsptGovernor.level()),
                        BomisuMsptGovernor.fastMspt(),
                        BomisuMsptGovernor.slowMspt(),
                        BomisuMsptGovernor.manualOverride() >= 0 ? ", MANUAL" : ""
                    );
                    String tntInfo = " | TNT Opt: " + (s.tntEnabled
                        ? "ON (maxExpl=" + s.tntMaxExplosionsPerTick + "/t, merge=" + (s.tntMergeEnabled ? s.tntMergeMaxStack : "OFF") + ", fastWater=" + s.tntUnderwaterFastExit + ")"
                        : "OFF");
                    String chunkSendInfo = " | AsyncChunkSend: " + com.infernalsuite.asp.async.BomisuThreading.asyncChunkSendSummary();
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        "[BomisuAntiESP] Raytrace (" + s.raytraceBlocks.size() + " blokow): " + s.configuredRaytraceEntries
                            + " | Fake stashe: " + (s.fakeStashesEnabled ? "ON (1/" + s.fakeStashChestRarity + ")" : "OFF")
                            + " | Fake spawnery: " + (s.fakeSpawnersEnabled ? "ON (1/" + s.fakeSpawnersRarity + ", dungeon=" + s.fakeSpawnersDungeonRoom + ", mobs=" + s.fakeSpawnerMobs + ")" : "OFF")
                            + worldInfo + govInfo + tntInfo + chunkSendInfo
                    ), false);
                    return 1;
                }))
                .then(Commands.literal("players-only").executes(ctx -> setGovernorCmd(ctx.getSource(), BomisuMsptGovernor.LEVEL_PLAYERS_ONLY)))
                .then(Commands.literal("governor")
                    .then(Commands.literal("auto").executes(ctx -> {
                        BomisuMsptGovernor.setManualOverride(-1);
                        ctx.getSource().sendSuccess(() -> Component.literal(
                            "[BomisuAntiESP] MSPT Governor: tryb AUTO (aktualnie " + BomisuMsptGovernor.levelName(BomisuMsptGovernor.level()) + ")"
                        ), true);
                        return 1;
                    }))
                    .then(Commands.literal("0").executes(ctx -> setGovernorCmd(ctx.getSource(), 0)))
                    .then(Commands.literal("1").executes(ctx -> setGovernorCmd(ctx.getSource(), 1)))
                    .then(Commands.literal("2").executes(ctx -> setGovernorCmd(ctx.getSource(), 2)))
                    .then(Commands.literal("3").executes(ctx -> setGovernorCmd(ctx.getSource(), 3)))
                    .then(Commands.literal("4").executes(ctx -> setGovernorCmd(ctx.getSource(), 4)))
                    .then(Commands.literal("5").executes(ctx -> setGovernorCmd(ctx.getSource(), BomisuMsptGovernor.LEVEL_PLAYERS_ONLY)))
                    .then(Commands.literal("players-only").executes(ctx -> setGovernorCmd(ctx.getSource(), BomisuMsptGovernor.LEVEL_PLAYERS_ONLY)))
                )
        );
    }

    private static int setGovernorCmd(CommandSourceStack source, int level) {
        BomisuMsptGovernor.setManualOverride(level);
        source.sendSuccess(() -> Component.literal(
            "[BomisuAntiESP] MSPT Governor wymuszony na poziom " + BomisuMsptGovernor.levelName(level) + " (wpisz /bomisu-antiesp governor auto aby wrocic)"
        ), true);
        return 1;
    }
}
