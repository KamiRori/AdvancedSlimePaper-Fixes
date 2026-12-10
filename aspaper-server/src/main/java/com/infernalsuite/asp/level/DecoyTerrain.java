package com.infernalsuite.asp.level;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentMap;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

/** Read-only captures of complete vanilla structures placed into stone in an isolated 26.2 world. */
public final class DecoyTerrain {
    static final int CELL = 16; // chunks; an entire blueprint fits in one cell
    static final Slice ROCK = new Slice(new BlockState[0], new int[0], List.of(), null);
    private static final Slice[] CHESTS = buriedChests();
    private static volatile Slice[] SPAWNERS = buildFakeSpawners();
    private static final List<Blueprint> STRUCTURES = List.of(
        read("mineshaft_1"), read("mineshaft_2"), read("stronghold_1"), read("stronghold_2"),
        read("trial_chambers_1"), read("trial_chambers_2"));

    private DecoyTerrain() {}

    static void rebuildFakeSpawners() {
        SPAWNERS = buildFakeSpawners();
    }

    public record Tile(int pos, BlockEntityType<?> type, @Nullable CompoundTag tag) {}

    public static final class Slice {
        private final BlockState[] palette;
        private final int[] blocks;
        public final List<Tile> tiles;
        public final byte @Nullable [] light;
        // Bounded by the number of different slices, not by player count or explored area.
        // Use weak keys so unloaded worlds' per-Level PalettedContainerFactory entries are GC'd.
        private final ConcurrentMap<PalettedContainerFactory, LevelChunkSection[]> cache =
            new com.google.common.collect.MapMaker().weakKeys().makeMap();

        private Slice(BlockState[] palette, int[] blocks, List<Tile> tiles, byte @Nullable [] light) {
            this.palette = palette;
            this.blocks = blocks;
            this.tiles = tiles;
            this.light = light;
        }

        LevelChunkSection section(Level level, int sectionY) {
            var factory = level.palettedContainerFactory();
            var sections = cache.computeIfAbsent(factory, ignored -> new LevelChunkSection[2]);
            int variant = sectionY < 0 ? 1 : 0;
            LevelChunkSection existing = sections[variant];
            if (existing != null) return existing;
            synchronized (sections) {
                existing = sections[variant];
                if (existing == null) {
                    var rock = variant == 1 ? Blocks.DEEPSLATE : Blocks.STONE;
                    var states = new PalettedContainer<>(rock.defaultBlockState(), factory.blockStatesStrategy());
                    for (int value : blocks) {
                        int pos = value >>> 16;
                        states.getAndSetUnchecked(pos & 15, pos >> 8, (pos >> 4) & 15, palette[value & 0xffff]);
                    }
                    existing = new LevelChunkSection(states, factory.createForBiomes());
                    sections[variant] = existing;
                }
                return existing;
            }
        }
    }

    private record Blueprint(int width, int height, int depth, Slice[][][] sections) {}

    private static Blueprint read(String name) {
        try (var stream = DecoyTerrain.class.getResourceAsStream("/bomisu/decoys/" + name + ".nbt.gz")) {
            var root = NbtIo.readCompressed(Objects.requireNonNull(stream, name), NbtAccounter.create(32L << 20));
            int[] size = root.getIntArray("size").orElseThrow();
            var sections = new Slice[size[0]][size[1]][size[2]];
            BlockState[] palette = root.getListOrEmpty("palette").compoundStream()
                .map(state -> BlockState.CODEC.parse(NbtOps.INSTANCE, state).getOrThrow()).toArray(BlockState[]::new);
            root.getListOrEmpty("sections").compoundStream().forEach(section -> {
                int[] offset = section.getIntArray("offset").orElseThrow();
                var tiles = section.getListOrEmpty("entities").compoundStream().map(tile -> {
                    var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(Identifier.parse(tile.getString("id").orElseThrow()));
                    var tag = tile.getCompoundOrEmpty("tag");
                    return new Tile(tile.getInt("pos").orElseThrow(), Objects.requireNonNull(type), tag.isEmpty() ? null : tag);
                }).toList();
                sections[offset[0]][offset[1]][offset[2]] = new Slice(palette, section.getIntArray("blocks").orElseThrow(),
                    tiles, section.getByteArray("light").orElse(null));
            });
            return new Blueprint(size[0], size[1], size[2], sections);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read decoy " + name, e);
        }
    }

    private static Slice[] buriedChests() {
        Slice[] variants = new Slice[128];
        for (int i = 0; i < variants.length; i++) {
            long random = mix(i + 1);
            // Leave rock on all six sides, including at the boundary with a real section.
            int x = 1 + pick(random, 14), z = 1 + pick(random >>> 16, 14), y = 1 + pick(random >>> 32, 14);
            int pos = y << 8 | z << 4 | x;
            var chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.from2DDataValue((int)(random >>> 62)));
            variants[i] = new Slice(new BlockState[]{chest}, new int[]{pos << 16}, List.of(new Tile(pos, BlockEntityTypes.CHEST, null)), null);
        }
        return variants;
    }

    private static CompoundTag createSpawnerTag(String mobId) {
        CompoundTag entity = new CompoundTag();
        entity.putString("id", mobId);
        CompoundTag spawnData = new CompoundTag();
        spawnData.put("entity", entity);
        CompoundTag tag = new CompoundTag();
        tag.put("SpawnData", spawnData);
        tag.putShort("Delay", (short) 20);
        tag.putShort("MinSpawnDelay", (short) 200);
        tag.putShort("MaxSpawnDelay", (short) 800);
        tag.putShort("SpawnCount", (short) 4);
        tag.putShort("MaxNearbyEntities", (short) 6);
        tag.putShort("RequiredPlayerRange", (short) 16);
        tag.putShort("SpawnRange", (short) 4);
        return tag;
    }

    private static Slice[] buildFakeSpawners() {
        List<String> mobs = BomisuAntiEspConfig.fakeSpawnerMobs();
        if (mobs.isEmpty()) {
            mobs = List.of("minecraft:zombie", "minecraft:zombie", "minecraft:skeleton", "minecraft:spider");
        }
        boolean dungeonRoom = BomisuAntiEspConfig.fakeSpawnersDungeonRoom();
        BlockState spawnerState = Blocks.SPAWNER.defaultBlockState();
        BlockState cobble = Blocks.COBBLESTONE.defaultBlockState();
        BlockState mossy = Blocks.MOSSY_COBBLESTONE.defaultBlockState();
        BlockState caveAir = Blocks.CAVE_AIR.defaultBlockState();
        BlockState chestNorth = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        BlockState chestSouth = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH);
        BlockState chestWest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.WEST);
        BlockState chestEast = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.EAST);
        BlockState[] dungeonPalette = new BlockState[]{caveAir, cobble, mossy, spawnerState, chestNorth, chestSouth, chestWest, chestEast};

        Slice[] variants = new Slice[64];
        for (int i = 0; i < variants.length; i++) {
            long random = mix(i + 0x7A319F2L);
            String mobId = mobs.get(pick(random >>> 48, mobs.size()));
            CompoundTag spawnerTag = createSpawnerTag(mobId);

            if (dungeonRoom) {
                // Exact vanilla MonsterRoomFeature geometry: interior 5x4x5, 5x4x7, 7x4x5, or 7x4x7 (xr, zr in {2, 3}),
                // floor at dy=-1 (75% mossy_cobblestone, 25% cobblestone), walls dy=0..3 (cobblestone),
                // interior cave_air, spawner at center (0,0,0), 1-2 chests flush against a single wall facing inward.
                int xr = 2 + (int) (random & 1L);
                int zr = 2 + (int) ((random >>> 1) & 1L);
                int minX = -xr - 1, maxX = xr + 1;
                int minZ = -zr - 1, maxZ = zr + 1;

                // Keep at least 1 block of rock on all 6 section faces (coordinates strictly inside [1..14])
                int cxMin = 1 + xr + 1, cxMax = 14 - xr - 1;
                int czMin = 1 + zr + 1, czMax = 14 - zr - 1;
                int cx = cxMin + pick(random >>> 4, cxMax - cxMin + 1);
                int cz = czMin + pick(random >>> 12, czMax - czMin + 1);
                int oy = 2 + pick(random >>> 20, 9); // dy=-1 => [1..9], dy=3 => [5..13], rock ceiling at dy=4 => [6..14]

                // Pick 1 or 2 valid wall-adjacent chest positions (touching exactly 1 wall, never in a corner)
                int chestCount = 1 + (int) ((random >>> 28) & 1L);
                int[] chestPosArr = new int[]{-1, -1};
                int[] chestPalArr = new int[]{-1, -1};
                int placedChests = 0;
                for (int c = 0; c < chestCount; c++) {
                    long cr = mix(random ^ (c + 1) * 0x9E3779B97F4A7C15L);
                    int wall = pick(cr, 4); // 0=west(-xr), 1=east(+xr), 2=north(-zr), 3=south(+zr)
                    int dx, dz, pal;
                    if (wall == 0) {
                        dx = -xr;
                        dz = -(zr - 1) + pick(cr >>> 8, (zr - 1) * 2 + 1);
                        pal = 7; // EAST (facing inward)
                    } else if (wall == 1) {
                        dx = xr;
                        dz = -(zr - 1) + pick(cr >>> 8, (zr - 1) * 2 + 1);
                        pal = 6; // WEST
                    } else if (wall == 2) {
                        dz = -zr;
                        dx = -(xr - 1) + pick(cr >>> 8, (xr - 1) * 2 + 1);
                        pal = 5; // SOUTH
                    } else {
                        dz = zr;
                        dx = -(xr - 1) + pick(cr >>> 8, (xr - 1) * 2 + 1);
                        pal = 4; // NORTH
                    }
                    int pos = (oy << 8) | ((cz + dz) << 4) | (cx + dx);
                    if (placedChests == 0 || pos != chestPosArr[0]) {
                        chestPosArr[placedChests] = pos;
                        chestPalArr[placedChests] = pal;
                        placedChests++;
                    }
                }

                int width = maxX - minX + 1;
                int depth = maxZ - minZ + 1;
                int[] blocks = new int[width * 5 * depth];
                int idx = 0;
                int spawnerPos = (oy << 8) | (cz << 4) | cx;

                for (int dy = -1; dy <= 3; dy++) {
                    int y = oy + dy;
                    for (int dz = minZ; dz <= maxZ; dz++) {
                        int z = cz + dz;
                        for (int dx = minX; dx <= maxX; dx++) {
                            int x = cx + dx;
                            int pos = (y << 8) | (z << 4) | x;
                            int palIdx;
                            if (dy == -1) {
                                long floorHash = mix(random ^ (pos * 2654435761L));
                                palIdx = pick(floorHash, 4) == 0 ? 1 : 2; // 25% cobble, 75% mossy (vanilla MonsterRoomFeature)
                            } else if (dx == minX || dx == maxX || dz == minZ || dz == maxZ) {
                                palIdx = 1; // cobblestone walls
                            } else if (dy == 0 && dx == 0 && dz == 0) {
                                palIdx = 3; // spawner at center
                            } else if (pos == chestPosArr[0]) {
                                palIdx = chestPalArr[0];
                            } else if (placedChests > 1 && pos == chestPosArr[1]) {
                                palIdx = chestPalArr[1];
                            } else {
                                palIdx = 0; // cave_air
                            }
                            blocks[idx++] = (pos << 16) | palIdx;
                        }
                    }
                }

                var tiles = new java.util.ArrayList<Tile>(1 + placedChests);
                tiles.add(new Tile(spawnerPos, BlockEntityTypes.MOB_SPAWNER, spawnerTag));
                for (int c = 0; c < placedChests; c++) {
                    tiles.add(new Tile(chestPosArr[c], BlockEntityTypes.CHEST, null));
                }
                variants[i] = new Slice(dungeonPalette, blocks, List.copyOf(tiles), null);
            } else {
                // Single buried spawner surrounded by rock on all 6 sides (when dungeon-room: false).
                int x = 1 + pick(random, 14), z = 1 + pick(random >>> 16, 14), y = 1 + pick(random >>> 32, 14);
                int pos = (y << 8) | (z << 4) | x;
                variants[i] = new Slice(
                    new BlockState[]{spawnerState},
                    new int[]{pos << 16},
                    List.of(new Tile(pos, BlockEntityTypes.MOB_SPAWNER, spawnerTag)),
                    null
                );
            }
        }
        return variants;
    }

    private static long mix(long n) {
        n = (n ^ (n >>> 30)) * 0xbf58476d1ce4e5b9L;
        n = (n ^ (n >>> 27)) * 0x94d049bb133111ebL;
        return n ^ (n >>> 31);
    }

    private static int pick(long bits, int count) {
        return (int) Long.remainderUnsigned(bits, count);
    }

    record Placement(Blueprint layout, int cx, int sy, int cz) {
        AABB bounds() {
            return new AABB(cx * 16, sy * 16, cz * 16,
                (cx + layout.width) * 16, (sy + layout.height) * 16, (cz + layout.depth) * 16);
        }

        @Nullable Slice at(int x, int y, int z) {
            x -= cx;
            y -= sy;
            z -= cz;
            if (x < 0 || x >= layout.width || y < 0 || y >= layout.height || z < 0 || z >= layout.depth) return null;
            return layout.sections[x][y][z];
        }
    }

    static @Nullable Placement placement(Level level, long salt, int cellX, int cellZ) {
        if (!BomisuAntiEspConfig.fakeStashesEnabled()) return null;
        int bottom = level.getMinSectionY();
        int top = Math.floorDiv(StorageFog.effectiveSeaLevel(level) - 8, 16); // exclusive
        long seed = mix(salt ^ ((long)cellX * 341873128712L) ^ ((long)cellZ * 132897987541L));
        Blueprint layout = STRUCTURES.get(pick(seed, STRUCTURES.size()));
        int verticalChoices = top - bottom - layout.height;
        if ((seed & 3) != 0 && verticalChoices > 0) {
            long offsets = mix(seed);
            return new Placement(layout, cellX * CELL + pick(offsets, CELL - layout.width + 1),
                bottom + 1 + pick(offsets >>> 40, verticalChoices), cellZ * CELL + pick(offsets >>> 20, CELL - layout.depth + 1));
        }
        return null;
    }

    public static Slice slice(Level level, long salt, int cx, int sy, int cz) {
        if (sy <= level.getMinSectionY() || !StorageFog.deep(level, sy)) return ROCK;
        Placement placement = placement(level, salt, Math.floorDiv(cx, CELL), Math.floorDiv(cz, CELL));
        if (placement != null) {
            Slice section = placement.at(cx, sy, cz);
            if (section != null) return section;
        }
        if (BomisuAntiEspConfig.fakeSpawnersEnabled()) {
            Slice[] spawners = SPAWNERS;
            int rarity = BomisuAntiEspConfig.fakeSpawnersRarity();
            long spawner = mix(salt ^ (cx * 51823117L) ^ (cz * 819271L) ^ (sy * 492107L) ^ 0x51A09E7L);
            if (spawners.length > 0 && pick(spawner, rarity) == 0) {
                return spawners[pick(spawner >>> 16, spawners.length)];
            }
        }
        if (BomisuAntiEspConfig.fakeStashesEnabled()) {
            long chest = mix(salt ^ (cx * 73428767L) ^ (cz * 912931L) ^ (sy * 357239L));
            int chestRarity = BomisuAntiEspConfig.fakeStashChestRarity();
            if (pick(chest, chestRarity) == 0) {
                return CHESTS[pick(chest >>> 16, CHESTS.length)];
            }
        }
        return ROCK;
    }
}
