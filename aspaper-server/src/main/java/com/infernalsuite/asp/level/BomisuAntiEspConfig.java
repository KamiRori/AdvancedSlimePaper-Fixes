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
            """;

    public static final class Snapshot {
        public final Set<Block> raytraceBlocks;
        public final Set<Block> maskedBlocks;
        public final boolean fakeStashesEnabled;
        public final int decoySeaLevel; // Integer.MIN_VALUE = auto
        public final int fakeStashChestRarity;
        public final boolean fakeSpawnersEnabled;
        public final int fakeSpawnersRarity;
        public final boolean fakeSpawnersDungeonRoom;
        public final List<String> fakeSpawnerMobs;
        public final List<String> configuredRaytraceEntries;

        Snapshot(
            Set<Block> raytraceBlocks,
            Set<Block> maskedBlocks,
            boolean fakeStashesEnabled,
            int decoySeaLevel,
            int fakeStashChestRarity,
            boolean fakeSpawnersEnabled,
            int fakeSpawnersRarity,
            boolean fakeSpawnersDungeonRoom,
            List<String> fakeSpawnerMobs,
            List<String> configuredRaytraceEntries
        ) {
            this.raytraceBlocks = raytraceBlocks;
            this.maskedBlocks = maskedBlocks;
            this.fakeStashesEnabled = fakeStashesEnabled;
            this.decoySeaLevel = decoySeaLevel;
            this.fakeStashChestRarity = fakeStashChestRarity;
            this.fakeSpawnersEnabled = fakeSpawnersEnabled;
            this.fakeSpawnersRarity = fakeSpawnersRarity;
            this.fakeSpawnersDungeonRoom = fakeSpawnersDungeonRoom;
            this.fakeSpawnerMobs = fakeSpawnerMobs;
            this.configuredRaytraceEntries = configuredRaytraceEntries;
        }
    }

    private static volatile Snapshot current;

    private BomisuAntiEspConfig() {}

    public static int version() {
        return VERSION.get();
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
        Block block = state.getBlock();
        return get().maskedBlocks.contains(block)
            || block instanceof FlowerPotBlock
            || block instanceof AbstractCauldronBlock;
    }

    public static boolean isMaskedBlock(Block block) {
        return get().maskedBlocks.contains(block)
            || block instanceof FlowerPotBlock
            || block instanceof AbstractCauldronBlock;
    }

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

        return new Snapshot(
            Set.copyOf(raytraced),
            Set.copyOf(masked),
            fakeStashesEnabled,
            decoySeaLevel,
            fakeStashChestRarity,
            fakeSpawnersEnabled,
            rarity,
            dungeonRoom,
            Collections.unmodifiableList(validMobs),
            List.copyOf(raytraceEntries)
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
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        "[BomisuAntiESP] Raytrace (" + s.raytraceBlocks.size() + " blokow): " + s.configuredRaytraceEntries
                            + " | Fake stashe: " + (s.fakeStashesEnabled ? "ON (1/" + s.fakeStashChestRarity + ")" : "OFF")
                            + " | Fake spawnery: " + (s.fakeSpawnersEnabled ? "ON (1/" + s.fakeSpawnersRarity + ", dungeon=" + s.fakeSpawnersDungeonRoom + ", mobs=" + s.fakeSpawnerMobs + ")" : "OFF")
                            + worldInfo
                    ), false);
                    return 1;
                }))
        );
    }
}
