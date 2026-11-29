package dev.yard.site.worldgen;

import dev.yard.site.YardSiteLog;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 建世界前扫描「结构可能生成的位置」。
 *
 * <p>结构放置是数据驱动：{@link StructureSet} + {@link StructurePlacement} 都在建世界界面
 * 已经加载的 worldgen 注册表里，所以原版结构和走原版结构集的模组结构都会自动出现。
 * 判定走原版 {@link StructurePlacement#isStructureChunk}（含概率削减/结构互斥），
 * 再按 {@link Structure#biomes()} 用预览 BiomeSource 过滤。结果只是候选位置：
 * 原版真正生成时还要过地形/高度条件。
 *
 * <h2>群系判定不做地形粗判（2026-11-21 卡顿修复）</h2>
 * <p>以前每个候选先 {@code ChunkGenerator#getBaseHeight} 粗算一次地表高度再问群系 ——
 * 那一下要从世界顶往下整列算噪声密度（384 格世界一次好几毫秒），±3000 格的扫描窗里
 * 村庄候选约 130 个，串行算完正好一秒，就是开图后地图停在一个固定圈上的那一下。
 * 图钉本来就是候选，真正能不能生成留给游戏自己判，所以改成按海拔梯子竖着问群系
 * （见 {@link #PROBE_HEIGHT_OFFSETS}）：一次 {@code getNoiseBiome} 只有几微秒，
 * 惰性求值 + 命中即停，常见候选一两次就出结果，整趟扫描从约一秒降到几十毫秒。
 */
public final class SiteStructureScanner {

    /** 图钉太多会糊屏，也拖慢渲染；超出后按离图心距离截断。 */
    private static final int MAX_MARKERS = 4000;
    /** 未知放置器逐区块扫描的硬上限（区块数²），超了只记日志跳过。 */
    private static final int FALLBACK_CHUNK_LIMIT = 300_000;
    /**
     * 群系探针的竖直梯子：相对海平面的偏移，从最可能长村庄的高度往两边排。
     *
     * <p>惰性求值：只有某个结构真的要问这一档才算（{@link #probeBiome}），命中即停，
     * 所以常见候选只花一两次群系采样；全表探完也才八次，比一次 {@code getBaseHeight}
     * 便宜两个数量级。高山档（+56/+88/+128）不能省 —— 原版村庄的群系表里有 meadow
     * 这种长在 y=110~140 的，不能只探海平面附近。
     */
    private static final int[] PROBE_HEIGHT_OFFSETS = {4, 16, 32, 56, 88, 128, -8, -24};

    private final BiomeSource biomeSource;
    private final RandomState randomState;
    private final RegistryAccess.Frozen registries;
    private final long seed;
    private final int seaLevel;
    private final int centerX;
    private final int centerZ;
    private final int radius;

    public SiteStructureScanner(BiomeSource biomeSource, RandomState randomState,
                                RegistryAccess.Frozen registries, long seed, int seaLevel,
                                int centerX, int centerZ, int radius) {
        this.biomeSource = biomeSource;
        this.randomState = randomState;
        this.registries = registries;
        this.seed = seed;
        this.seaLevel = seaLevel;
        this.centerX = centerX;
        this.centerZ = centerZ;
        this.radius = radius;
    }

    public List<SiteStructureMarker> scan() {
        return scan(() -> false);
    }

    public List<SiteStructureMarker> scan(BooleanSupplier cancelled) {
        return scan(cancelled, marker -> { });
    }

    /**
     * 扫描并<b>边扫边报</b>：每收到一个候选就回调一次。
     *
     * <p>选址图上村庄要和柱子一起长出来，不能等整张图采完（以前是采完再扫，村庄总是最后才出现）。
     * 界面把回调收到的候选立刻塞进自己的列表，扫描到哪就显示到哪。
     */
    public List<SiteStructureMarker> scan(BooleanSupplier cancelled,
                                          java.util.function.Consumer<SiteStructureMarker> onMarker) {
        long started = System.currentTimeMillis();
        HolderLookup.RegistryLookup<StructureSet> lookup = registries.lookupOrThrow(Registries.STRUCTURE_SET);
        ChunkGeneratorStructureState state = ChunkGeneratorStructureState.createForNormal(
                randomState, seed, biomeSource, lookup);

        int minChunkX = Math.floorDiv(centerX - radius, 16) - 1;
        int maxChunkX = Math.floorDiv(centerX + radius, 16) + 1;
        int minChunkZ = Math.floorDiv(centerZ - radius, 16) - 1;
        int maxChunkZ = Math.floorDiv(centerZ + radius, 16) + 1;

        List<SiteStructureMarker> markers = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int sets = 0;
        int villageSets = 0;
        int skipped = 0;

        for (Holder<StructureSet> setHolder : state.possibleStructureSets()) {
            if (cancelled.getAsBoolean()) break;
            sets++;
            StructureSet set = setHolder.value();
            ResourceLocation setId = setHolder.unwrapKey()
                    .map(key -> key.location()).orElse(null);
            // 这一版只显示村庄：不含村庄的结构集整组跳过，扫描也快得多
            if (!hasVillage(set)) continue;
            villageSets++;
            StructurePlacement placement = set.placement();

            List<ChunkPos> chunks = candidates(state, placement, minChunkX, maxChunkX, minChunkZ, maxChunkZ,
                    cancelled);
            if (chunks == null) {
                skipped++;
                continue;
            }
            for (ChunkPos chunk : chunks) {
                if (cancelled.getAsBoolean()) break;
                if (chunk.x < minChunkX || chunk.x > maxChunkX
                        || chunk.z < minChunkZ || chunk.z > maxChunkZ) continue;
                try {
                    int before = markers.size();
                    collect(set, setId, placement, chunk, markers, seen);
                    for (int m = before; m < markers.size(); m++) {
                        onMarker.accept(markers.get(m));
                    }
                } catch (RuntimeException | LinkageError t) {
                    // 单个模组结构的数据有问题时别拖垮整张图
                    YardSiteLog.debug("结构候选跳过 " + setId + " @ " + chunk + "：" + t);
                }
            }
        }

        markers.sort(Comparator.comparingLong(marker -> {
            long dx = marker.x() - (long) centerX;
            long dz = marker.z() - (long) centerZ;
            return dx * dx + dz * dz;
        }));
        if (markers.size() > MAX_MARKERS) {
            markers = new ArrayList<>(markers.subList(0, MAX_MARKERS));
        }
        long villages = markers.stream()
                .filter(m -> m.kind() == SiteStructureMarker.Kind.VILLAGE).count();
        YardSiteLog.debug("结构扫描（村庄）：" + markers.size() + " 个候选（村庄 " + villages + "），"
                + sets + " 个结构集里 " + villageSets + " 个含村庄，跳过 " + skipped + " 个未知放置器，耗时 "
                + (System.currentTimeMillis() - started) + " ms");
        return markers;
    }

    /** 这个结构集里有没有村庄；没有就不必枚举它的放置器。 */
    private static boolean hasVillage(StructureSet set) {
        for (StructureSet.StructureSelectionEntry entry : set.structures()) {
            ResourceLocation id = entry.structure().unwrapKey()
                    .map(key -> key.location()).orElse(null);
            if (isVillage(id)) return true;
        }
        return false;
    }

    private static boolean isVillage(ResourceLocation id) {
        if (id == null) return false;
        String path = id.getPath();
        return path.contains("village") || path.contains("town");
    }

    /** 按放置器类型枚举候选区块；未知类型才退回逐区块扫描（有上限）。 */
    private List<ChunkPos> candidates(ChunkGeneratorStructureState state, StructurePlacement placement,
                                      int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ,
                                      BooleanSupplier cancelled) {
        if (placement instanceof RandomSpreadStructurePlacement spread) {
            int spacing = Math.max(1, spread.spacing());
            int minRx = Math.floorDiv(minChunkX, spacing) - 1;
            int maxRx = Math.floorDiv(maxChunkX, spacing) + 1;
            int minRz = Math.floorDiv(minChunkZ, spacing) - 1;
            int maxRz = Math.floorDiv(maxChunkZ, spacing) + 1;
            List<ChunkPos> out = new ArrayList<>();
            for (int rz = minRz; rz <= maxRz; rz++) {
                if (cancelled.getAsBoolean()) return out;
                for (int rx = minRx; rx <= maxRx; rx++) {
                    ChunkPos chunk = spread.getPotentialStructureChunk(seed, rx * spacing, rz * spacing);
                    if (spread.isStructureChunk(state, chunk.x, chunk.z)) out.add(chunk);
                }
            }
            return out;
        }
        if (placement instanceof ConcentricRingsStructurePlacement rings) {
            // 注意：getRingPositionsFor 第一次被调时会触发原版 ensureStructuresGenerated()，
            // 把<b>所有</b> concentric_rings 结构集的环位置一起算出来 —— 原版要塞 count=128，
            // 每个点都要一次 112 格半径的群系搜索（findClosest=false 不提前返回），五套村庄加
            // 起来约 50 万次群系采样，这是原版 locate 卡的另一个大头。1.21.1 的原版村庄走
            // random_spread（villages.json），要塞又被 hasVillage 挡掉，所以这条路径平时不会
            // 被踩到；哪天有模组把村庄做成 concentric_rings，这里就会卡 —— 到时候要自己
            // 复刻 generateRingPositions（只算这一个 placement，别让原版把要塞一起算了）。
            List<ChunkPos> positions = state.getRingPositionsFor(rings);
            return positions == null ? List.of() : positions;
        }
        long chunks = (long) (maxChunkX - minChunkX + 1) * (maxChunkZ - minChunkZ + 1);
        if (chunks > FALLBACK_CHUNK_LIMIT) return null;
        List<ChunkPos> out = new ArrayList<>();
        for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
            if (cancelled.getAsBoolean()) return out;
            for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                if (placement.isStructureChunk(state, cx, cz)) out.add(new ChunkPos(cx, cz));
            }
        }
        return out;
    }

    private void collect(StructureSet set, ResourceLocation setId, StructurePlacement placement,
                         ChunkPos chunk, List<SiteStructureMarker> markers, Set<String> seen) {
        int x = chunk.getMiddleBlockX();
        int z = chunk.getMiddleBlockZ();
        long dx = x - (long) centerX;
        long dz = z - (long) centerZ;
        long reach = (long) radius + 96L;
        if (dx * dx + dz * dz > reach * reach) return;

        // 群系按海拔梯子竖着问（不再粗算地表高度，见类注释）：同一候选共用一个缓存，
        // 多个结构问同一档不会重算
        Holder<Biome>[] biomes = new Holder[PROBE_HEIGHT_OFFSETS.length];

        BlockPos locate = placement.getLocatePos(chunk);
        int markerX = locate.getX() + 8;
        int markerZ = locate.getZ() + 8;
        for (StructureSet.StructureSelectionEntry entry : set.structures()) {
            ResourceLocation structureId = entry.structure().unwrapKey()
                    .map(key -> key.location()).orElse(null);
            // 这一版只保留村庄
            if (!isVillage(structureId)) continue;
            Structure structure = entry.structure().value();
            boolean biomeOk = false;
            for (int i = 0; i < PROBE_HEIGHT_OFFSETS.length; i++) {
                Holder<Biome> biome = probeBiome(biomes, i, x, z);
                if (structure.biomes().contains(biome)) {
                    biomeOk = true;
                    break;
                }
            }
            if (!biomeOk) continue;
            String key = (setId == null ? "?" : setId) + "|" + structureId + "|" + chunk.x + "," + chunk.z;
            if (!seen.add(key)) continue;
            int radiusBlocks = radiusOf(structure, structureId.getPath());
            markers.add(new SiteStructureMarker(chunk.x, chunk.z, markerX, markerZ,
                    structureId, setId, radiusBlocks, SiteStructureMarker.Kind.VILLAGE, true));
        }
    }

    /** 取第 {@code probe} 档的群系，算过的缓存进 {@code cache}（同一候选只算一次）。 */
    private Holder<Biome> probeBiome(Holder<Biome>[] cache, int probe, int x, int z) {
        Holder<Biome> biome = cache[probe];
        if (biome == null) {
            int y = seaLevel + PROBE_HEIGHT_OFFSETS[probe];
            biome = biomeSource.getNoiseBiome(QuartPos.fromBlock(x), QuartPos.fromBlock(y),
                    QuartPos.fromBlock(z), randomState.sampler());
            cache[probe] = biome;
        }
        return biome;
    }

    private static int radiusOf(Structure structure, String path) {
        int known = knownRadius(path);
        if (known > 0) return known;
        if (structure instanceof JigsawStructure jigsaw) {
            int max = jigsawMaxDistance(jigsaw);
            if (max > 0) return Mth.clamp(max, 16, 128);
            return 48;
        }
        return 16;
    }

    private static int knownRadius(String path) {
        if (path.contains("ancient_city")) return 128;
        if (path.contains("village") || path.contains("town")) return 80;
        if (path.contains("mansion") || path.contains("fortress") || path.contains("bastion")) return 64;
        if (path.contains("monument")) return 58;
        if (path.contains("end_city")) return 80;
        if (path.contains("trial_chambers")) return 80;
        if (path.contains("outpost") || path.contains("pyramid") || path.contains("temple")
                || path.contains("ruin") || path.contains("ruined_portal") || path.contains("shipwreck")) return 24;
        if (path.contains("stronghold") || path.contains("mineshaft")) return 64;
        if (path.contains("igloo") || path.contains("swamp_hut") || path.contains("well")) return 16;
        return 0;
    }

    private static final Field JIGSAW_MAX_DISTANCE = findJigsawDistance();

    private static Field findJigsawDistance() {
        try {
            Field field = JigsawStructure.class.getDeclaredField("maxDistanceFromCenter");
            field.setAccessible(true);
            return field;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int jigsawMaxDistance(JigsawStructure structure) {
        if (JIGSAW_MAX_DISTANCE == null) return 0;
        try {
            return JIGSAW_MAX_DISTANCE.getInt(structure);
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
