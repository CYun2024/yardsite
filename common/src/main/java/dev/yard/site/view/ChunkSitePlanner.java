package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import dev.yard.site.compat.EpicTerrainCompat;
import dev.yard.site.compat.TerraBlenderCompat;
import dev.yard.site.platform.Platform;
import dev.yard.site.worldgen.SurfaceProbe;
import dev.yard.site.worldgen.SurfaceTrend;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BooleanSupplier;

/**
 * 区块精读：一格 = <b>一个区块（16×16 方块）</b>，窗口是<b>圆形</b>，半径常规 {@value #RADIUS}
 * 区块、史诗地形 {@value #EPIC_RADIUS} 区块（见 {@link #EPIC_RADIUS}）。
 *
 * <h2>拖动只挪"中心点"，和渲染分开</h2>
 * 窗口中心是一个<b>连续的世界坐标</b>（区块单位的小数），拖动就是把这点推出去：
 * {@link #moveCenterByCells} 改中心，只有中心跨过 0.5 区块时锚点才进一位、顺带重排一次快照；
 * 那点不到半格的差额交给 {@link #originShiftX()} 直接平移画面 —— 所以拖动是<b>连续滑动</b>，
 * 不再有"攒满一格弹一下"的感觉，斜着拉也跟着手（屏幕位移→地面位移的换算在渲染器里做）。
 *
 * <h2>采样</h2>
 * 每格采区块中心列的地表 y + 那一格的群系（水域直接记海平面，省下最贵的高度采样），
 * 按离中心从近到远补，采过的进 {@code cache}（键是区块坐标），来回拖不重算；
 * 缓存超上限时只丢窗口外的区块。
 *
 * <p><b>拖动优先</b>：上一轮没采完时锚点一挪，在飞的采样线程每采一格都回头看锚点，立刻收手，
 * 后台下一轮直接按新窗口开采 —— 不能让旧窗口把线程占满（那会表现为「拖完卡一两秒才开始补」）。
 * 重排快照也走短路：锚点挪一两格时把重叠区整块搬过去，只给新露出来的边查缓存。
 */
final class ChunkSitePlanner implements AutoCloseable {

    /** 圆形窗口半径（区块）：常规地形。 */
    static final int RADIUS = 64;
    /**
     * 史诗地形的圆形窗口半径（区块）：<b>常规的一半</b>。
     *
     * <p>为什么单独一档：精读是「一格 = 一个区块」的地形模型，窗口多宽就等于眼睛离地多远。
     * 史诗地形的局部落差动辄三四百格，±64 区块（2048 格宽）的窗口里，一座山只占很小一块，
     * 山脊、沟谷全糊在一起 —— 作者实机反馈「小沙盘范围太大了，半径再缩一半」。
     * ±32 区块（1024 格宽）下每格在屏幕上大一倍，坡和坎才分得开；顺带采样格数少 4 倍
     * （13085 → 3305 格）、缩小到整窗时的四边形也少 4 倍。
     *
     * <p>窗口变窄后竖向相对更平缓（精读的竖向比例固定 300 格，见 {@code SiteField#reliefSpan}）：
     * 水平放大一倍、高度不变 = 山看着更矮更宽。这是「看得更近」必然的代价，不值得为了
     * 补平而把 400 格的山裁到高度上限。
     */
    static final int EPIC_RADIUS = 32;

    /** 这个世界该用多大的圆形窗口（见 {@link #EPIC_RADIUS}）。 */
    static int radiusFor(boolean epic) {
        return epic ? EPIC_RADIUS : RADIUS;
    }

    /** 本次窗口半径（区块），构造时按有没有装史诗地形定。 */
    private final int radius;
    /** 网格每边格子数（方形窗口，圆形视野由屏幕遮罩负责）。 */
    private final int columns;
    private final int cellCount;
    private static final int CELL_BLOCKS = 16;
    /** 缓存上限（区块格）：约 1.3 万格的十几倍余量，够来回拖很久。 */
    private static final int CACHE_LIMIT = 200_000;
    /** Cell 数据版本号的发号器（见 {@link Cell#stamp}）：只在采到新格子时递增（采样是多线程，必须原子）。 */
    private final AtomicLong stampSeq = new AtomicLong();
    /** 窗口整体平移了多少格、还没被渲染器取走（见 {@link SiteField#consumeWindowShiftX}）。 */
    private final AtomicInteger pendingShiftX = new AtomicInteger();
    private final AtomicInteger pendingShiftY = new AtomicInteger();
    /** 一格 = 16 方块。 */
    private static final double STEP_BLOCKS = CELL_BLOCKS;
    /** 还没采到的格子涂什么色（和原来的深色底板一致，正常情况画不到它）。 */
    private static final int EMPTY_RGB = 0x0A0C12;

    /** 一个区块的采样结果（颜色不烤在这里，画的时候按当前配色现算，见 {@link #colorOf}）。 */
    private static final class Cell {
        final int surface;
        final int biomeIndex;
        /** 这一格按水画吗（群系是水，或地表低于海平面）。 */
        final boolean wet;
        /** 自己在哪个区块：重排快照搬格子时拿它自校验，方向写反了当场能发现。 */
        final int chunkX;
        final int chunkZ;
        /** 第一次被画面看见的时间（渐入起点）；0 = 还没画过。 */
        volatile long bornAt;
        /**
         * 数据版本：每新建一个 Cell 递增一次（缓存命中就沿用旧值）。
         *
         * <p>渲染器拿它判断「这根柱子要不要重算颜色/观感/高度」。以前判断的是区块坐标，
         * 而窗口一平移，同一格里装的 Cell 是被<b>搬过去</b>的 —— 坐标全变了、数据一个没变，
         * 于是整窗 16k 根柱子白算一遍：分摊预算下就表现成「每拖动一格，画面从上到下刷一遍」。
         * 版本号跟着 Cell 对象走，平移不再触发重算，只有真采到新数据才变。
         */
        final long stamp;

        Cell(int surface, int biomeIndex, boolean wet, int chunkX, int chunkZ, long stamp) {
            this.surface = surface;
            this.biomeIndex = biomeIndex;
            this.wet = wet;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.stamp = stamp;
        }

        /** 这一格是不是属于 (cx, cz) 这个区块。 */
        boolean belongsTo(int cx, int cz) {
            return this.chunkX == cx && this.chunkZ == cz;
        }
    }

    /** 精读图（给渲染器/界面用），中心随拖动连续挪。 */
    private final class Field implements SiteField {
        /** 同帧新柱的逐柱错峰状态（见 {@link SiteField#REVEAL_STAGGER_US}，渲染线程专用）。 */
        private final SiteField.RevealStagger revealStagger = new SiteField.RevealStagger();

        @Override
        public int columns() {
            return columns;
        }

        @Override
        public int perColumn() {
            return 1;
        }

        @Override
        public int fine() {
            return columns;
        }

        @Override
        public double step() {
            return STEP_BLOCKS;
        }

        @Override
        public int centerX() {
            return Math.round((float) centerChunkX) * CELL_BLOCKS + CELL_BLOCKS / 2;
        }

        @Override
        public int centerZ() {
            return Math.round((float) centerChunkZ) * CELL_BLOCKS + CELL_BLOCKS / 2;
        }

        @Override
        public int seaLevel() {
            return seaLevel;
        }

        @Override
        public int minY() {
            return minY;
        }

        @Override
        public int maxY() {
            return maxY;
        }

        @Override
        public long columnKey(int ci, int cj) {
            // 数据版本号优先：窗口平移/重排时格子是搬过去的，stamp 跟着走，
            // 于是「位置变了、数据没变」不会触发整窗重算（见 Cell#stamp）。
            Cell cell = cells.get(cj * columns + ci);
            if (cell != null) return cell.stamp;
            // 粗场占位格没有 Cell：退回坐标，坐标没变就不重算
            return key(originChunkX + ci - radius, originChunkZ + cj - radius);
        }

        @Override
        public boolean ready(int ci, int cj) {
            int index = cj * columns + ci;
            // 没采到但有粗场：照样画（占位）
            return cells.get(index) != null || coarseAt(ci, cj);
        }

        @Override
        public long drawnAt(int ci, int cj, long now) {
            Cell cell = cells.get(cj * columns + ci);
            // 占位格（粗场顶上的）：当作早就画过，直接不透明。给 now 的话它会从 FADE_FLOOR
            // 淡入一遍，看着就是「拖过去先暗一片再亮起来」。
            if (cell == null) return 1L;
            long born = cell.bornAt;
            if (born == 0L) {
                // 同帧新柱逐柱错峰（SiteField#REVEAL_STAGGER_US）：refillFromCache 同步填边 /
                // 采样批量到货挤在同一帧的 born 摊开成连续逐柱波（30 号文档问题一）
                born = revealStagger.born(now);
                cell.bornAt = born;
            }
            return born;
        }

        @Override
        public int colorAtCell(int cellX, int cellY) {
            if (cellX < 0 || cellY < 0 || cellX >= columns || cellY >= columns) return 0;
            Cell cell = cells.get(cellY * columns + cellX);
            if (cell != null) return colorOf(cell);
            return coarseAt(cellX, cellY) ? coarse.colorAtCell(coarseI, coarseJ) : 0;
        }

        @Override
        public int biomeIndexAtCell(int cellX, int cellY) {
            if (cellX < 0 || cellY < 0 || cellX >= columns || cellY >= columns) return -1;
            Cell cell = cells.get(cellY * columns + cellX);
            // 占位格给 -1：两套调色板的下标不能混用（渲染器按 <0 跳过高亮和地物，正好）
            return cell == null ? -1 : cell.biomeIndex;
        }

        @Override
        public int surfaceAtCell(int cellX, int cellY) {
            if (cellX < 0 || cellY < 0 || cellX >= columns || cellY >= columns) return seaLevel;
            Cell cell = cells.get(cellY * columns + cellX);
            if (cell != null) return cell.surface;
            return coarseAt(cellX, cellY) ? coarse.surfaceAtCell(coarseI, coarseJ) : seaLevel;
        }

        @Override
        public List<BiomeInfo> biomes() {
            return palette.biomes();
        }

        @Override
        public int progress() {
            return filled.get();
        }

        @Override
        public int progressTotal() {
            return discCells;
        }

        @Override
        public boolean full() {
            return filled.get() >= discCells;
        }

        @Override
        public String label() {
            return "区块精读";
        }

        @Override
        public float defaultZoom() {
            // 一屏只看窗口中间一半多一点（常规约 64 区块宽、史诗约 32 区块宽），
            // 要看得更细就再滚轮放大。zoom 是「整张窗口矩形在屏幕上多大」，所以窗口换了这一档不用跟着改。
            return 2.0F;
        }

        @Override
        public boolean showsFloor() {
            // 圆形窗口配方底板会有四个角戳在外面，不画
            return false;
        }

        @Override
        public boolean detailView() {
            return true;
        }

        /** 拖动：精读一格 = 一个区块，所以柱位移就是区块位移。 */
        @Override
        public void moveCenterByColumn(double dColX, double dColZ) {
            ChunkSitePlanner.this.moveCenterByCells(dColX, dColZ);
        }

        @Override
        public float originShiftX() {
            return (float) (-(centerChunkX - originChunkX) * 2.0 / (columns - 1));
        }

        @Override
        public float originShiftY() {
            return (float) (-(centerChunkZ - originChunkZ) * 2.0 / (columns - 1));
        }

        /** 地图视图几何不按圆切割（圆形视野由屏幕遮罩负责），恒全不透明。 */
        @Override
        public float edgeFade(int ci, int cj) {
            return 1.0F;
        }

        @Override
        public int consumeWindowShiftX() {
            return pendingShiftX.getAndSet(0);
        }

        @Override
        public int consumeWindowShiftY() {
            return pendingShiftY.getAndSet(0);
        }

        @Override
        public int originColumnX() {
            // 0 号槽位的世界区块坐标：originChunkX 是「中心锚点」，左上角 = 中心 − 半窗
            return originChunkX - radius;
        }

        @Override
        public int originColumnZ() {
            return originChunkZ - radius;
        }

        @Override
        public float reliefSpan() {
            // 精读一格 16 方块，竖向 300 格铺满本来就接近 1:1，用固定值（见 SiteField#reliefSpan）
            return 0.0F;
        }

        /** 竖向比例已经是定值（见 {@link #reliefSpan()}），不需要逐帧过渡；接口方法留空。 */
        @Override
        public void easeReliefSpan(float target) {
        }
    }

    private final ChunkGenerator generator;
    /** 取群系问这个：装了 TerraBlender 时它是按同一份参数表+同一个种子做出来的预览副本。 */
    private final BiomeSource biomeSource;
    private final RandomState randomState;
    private final Climate.Sampler climateSampler;
    private final SurfaceProbe probe;
    /**
     * 粗场兜底：大沙盘那张图（一格约 31 方块、整片区域已经采完）。精读还没采到的格子先拿它的
     * 数据占位，窗口就永远是完整的一个圆 —— 快拖、中心跳很远时不会只剩「两个圆相交那一块」。
     */
    @Nullable
    private final SiteMapSampler.View coarse;
    /**
     * 粗场占位的开关，{@code -Dyardsite.detail.coarse=on} 才开。默认<b>关</b>：
     * 实测开着和关着「手感差不多」，说明真正让人觉出慢的是出场动画而不是采样，
     * 所以先留着这套代码当备选，默认走「只画真数据」。
     */
    private static final boolean COARSE_FILL = Boolean.getBoolean("yardsite.detail.coarse");
    /** {@link #coarseAt} 的副产品：命中的粗场细格下标（只在渲染线程用）。 */
    private int coarseI;
    private int coarseJ;
    private final BiomePalette palette = new BiomePalette();
    private final Map<Long, Cell> cache = new ConcurrentHashMap<>();
    private final int seaLevel;
    private final int minY;
    private final int maxY;
    private final int threads;
    private final ExecutorService pool;
    private final Thread pump;
    private final Field field = new Field();
    /** 圆内格子按离中心从近到远的顺序（采样领活用）。 */
    private final int[] order;
    private final int discCells;
    /** 当前窗口的格子快照（渲染线程读，锚点变化和后台 pass 都会写）。 */
    private final AtomicReferenceArray<Cell> cells;
    private final AtomicInteger filled = new AtomicInteger();

    /** 连续窗口中心（区块单位）与它的整数锚点，都只由渲染线程写。 */
    private double centerChunkX;
    private double centerChunkZ;
    /**
     * 窗口中心能被拖到的方块范围（= 大沙盘采到的范围）。沙盘没传进来（{@code coarse == null}）
     * 就不限。
     *
     * <p>为什么必须限：拖动是按「屏幕像素 → 地面方块」换算的，一格 16 方块，屏幕上拖 100 px
     * 就是两三百方块。以前中心只累加、没有边界，连拖几次就跑出大沙盘采过的范围（默认半径
     * 2000 方块），回沙盘时 {@code backToSandbox} 直接拿这个越界中心当锚点
     * {@code panToBlock} 一摆，相机就被推到图外面，看到一片空白 —— 2026-11-24 作者报的
     * 「连拖几次回大沙盘就跑到边界外边」。
     */
    private final boolean limited;
    private final int limitMinX;
    private final int limitMaxX;
    private final int limitMinZ;
    private final int limitMaxZ;
    /**
     * 窗口锚点（整数区块坐标）。<b>volatile</b>：采样线程每采一格都要读它，判断「我采的还是
     * 当前窗口吗」—— 拖动时锚点一挪，在飞的这一轮就立刻收手，不能让它闷头把旧窗口采完。
     */
    private volatile int originChunkX;
    private volatile int originChunkZ;
    /** 快照锁：拖动重排（渲染线程）和采样写格子（后台）都动 {@code cells}，串一下免得搬错格。 */
    private final Object snapshotLock = new Object();
    /** 唤醒后台：拖动到底了别等那 30 ms 的空转。 */
    private final Object pumpSignal = new Object();
    /** 重排报警只报一次（见 {@link #refillFromCache}）。 */
    private boolean loggedMisplaced;
    private volatile boolean cancelled;

    ChunkSitePlanner(WorldCreationContext context, int blockX, int blockZ) {
        this(context, blockX, blockZ, null);
    }

    /**
     * @param coarse 粗场（大沙盘那张图），只用来给没采到的格子占位；传 {@code null} 就只画真数据
     */
    ChunkSitePlanner(WorldCreationContext context, int blockX, int blockZ, @Nullable SiteMapSampler.View coarse) {
        this.coarse = coarse;
        // 2026-11-27：<b>取消硬边界</b>。以前精读中心被夹在「大沙盘覆盖范围」里（默认 ±2000
        // 方块），因为大沙盘是一张固定网格、中心跑到图外回沙盘时相机就摆到空白处。现在大沙盘
        // 自己也是可拖的圆形窗口（见 SiteMapSampler），2000 只决定它的显示尺度/柱粗 ——
        // 不再是任何一张图的边界，所以这里不再夹。
        this.limited = false;
        this.limitMinX = Integer.MIN_VALUE;
        this.limitMaxX = Integer.MAX_VALUE;
        this.limitMinZ = Integer.MIN_VALUE;
        this.limitMaxZ = Integer.MAX_VALUE;
        LevelStem stem = SiteDimensions.overworld(context);
        this.generator = stem.generator();
        DimensionType dimension = stem.type().value();
        this.minY = dimension.minY();
        this.maxY = minY + dimension.height();
        this.seaLevel = generator.getSeaLevel();

        NoiseGeneratorSettings settings = generator instanceof NoiseBasedChunkGenerator noise
                ? noise.generatorSettings().value()
                : NoiseGeneratorSettings.dummy();
        RegistryAccess.Frozen registries = context.worldgenLoadContext();
        long seed = context.options().seed();
        this.randomState = Platform.createRandomState(settings, registries, seed);
        this.biomeSource = TerraBlenderCompat.previewSource(generator, stem.type(), registries, seed);
        this.climateSampler = randomState.sampler();
        this.probe = new SurfaceProbe(generator, randomState, minY, dimension.height(), seaLevel,
                EpicTerrainCompat.peakCeiling(registries));

        this.centerChunkX = (blockX - CELL_BLOCKS / 2) / (double) CELL_BLOCKS;
        this.centerChunkZ = (blockZ - CELL_BLOCKS / 2) / (double) CELL_BLOCKS;
        clampCenter();
        this.originChunkX = (int) Math.round(centerChunkX);
        this.originChunkZ = (int) Math.round(centerChunkZ);

        // 窗口大小：史诗地形用窄一档（见 EPIC_RADIUS）。网格边长和这几张表都按它开。
        this.radius = radiusFor(EpicTerrainCompat.isEpicTerrain(registries));
        this.columns = radius * 2 + 1;
        this.cellCount = columns * columns;
        this.cells = new AtomicReferenceArray<>(cellCount);

        // 采样铺满整个方窗（不再按圆盘裁剪，30 号文档 §9）：圆形视野完全交给屏幕空间
        // 遮罩（drawWindowMask），几何/数据是完整的方块。采样仍按离中心由近到远排。
        this.discCells = cellCount;
        this.order = discOrder();

        // 跟大沙盘用同一份预算：只用一半核，另一半留给渲染线程和系统
        this.threads = SiteThreadBudget.resolve();
        this.pool = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "yard-site-chunk");
            thread.setDaemon(true);
            // 采样线程压一点优先级：别让渲染线程被抢到掉帧
            thread.setPriority(Thread.NORM_PRIORITY - 2);
            return thread;
        });
        this.pump = new Thread(this::pumpLoop, "yard-site-chunk-pump");
        this.pump.setDaemon(true);
        this.pump.setPriority(Thread.NORM_PRIORITY - 2);
        YardSiteLog.debug("区块精读：窗口半径 " + radius + " 区块（" + discCells
                + " 格），线程 " + threads + SiteThreadBudget.describe(threads));
    }

    SiteField field() {
        return field;
    }

    /** 本次窗口半径（区块）：界面的日志和标题栏用它，别写死 64（史诗地形是 32）。 */
    int radius() {
        return radius;
    }

    /** 开始后台补采（界面进精读模式时调一次）。 */
    void start() {
        syncWindow();
        pump.start();
    }

    /** 进入精读时把中心钉到选中的那一格。 */
    void setCenter(int blockX, int blockZ) {
        centerChunkX = (blockX - CELL_BLOCKS / 2) / (double) CELL_BLOCKS;
        centerChunkZ = (blockZ - CELL_BLOCKS / 2) / (double) CELL_BLOCKS;
        clampCenter();
        reanchor();
    }

    /**
     * 拖动：把窗口中心按「区块格」为单位推开（可以是小数）。锚点跨过 0.5 区块才进一位，
     * 进了就当场重排快照，免得画面先移动、数据后补，看着像往反方向弹。
     */
    void moveCenterByCells(double dCellX, double dCellY) {
        centerChunkX += dCellX;
        centerChunkZ += dCellY;
        clampCenter();
        reanchor();
    }

    /**
     * 把连续中心夹进大沙盘采到的方块范围（{@link #limitMinX}～{@link #limitMaxX}）。
     *
     * <p>中心是「区块单位的小数」，换算成方块是 {@code 中心·16 + 8}（区块中心）；夹完再折回去。
     * 拖动到头就停住，不再往外滑 —— 相机回沙盘时也永远不会落到图上没有数据的地方。
     */
    private void clampCenter() {
        if (!limited) return;
        double x = centerChunkX * CELL_BLOCKS + CELL_BLOCKS / 2.0;
        double z = centerChunkZ * CELL_BLOCKS + CELL_BLOCKS / 2.0;
        double cx = Mth.clamp(x, (double) limitMinX, (double) limitMaxX);
        double cz = Mth.clamp(z, (double) limitMinZ, (double) limitMaxZ);
        if (cx != x || cz != z) {
            centerChunkX = (cx - CELL_BLOCKS / 2.0) / CELL_BLOCKS;
            centerChunkZ = (cz - CELL_BLOCKS / 2.0) / CELL_BLOCKS;
        }
    }

    /** 当前连续中心对应的方块坐标（回沙盘算锚点用，和 {@link #clampCenter} 同一套换算）。 */
    float continuousCenterX() {
        return (float) (centerChunkX * CELL_BLOCKS + CELL_BLOCKS / 2.0);
    }

    float continuousCenterZ() {
        return (float) (centerChunkZ * CELL_BLOCKS + CELL_BLOCKS / 2.0);
    }

    private void reanchor() {
        int nx = (int) Math.round(centerChunkX);
        int nz = (int) Math.round(centerChunkZ);
        int dx = nx - originChunkX;
        int dz = nz - originChunkZ;
        if (dx == 0 && dz == 0) return;
        originChunkX = nx;
        originChunkZ = nz;
        // 只要位移还在窗口内，就走「搬格子」的短路；只有跳得比半个窗口还远（切层、回中心）
        // 才老老实实整体重排。
        //
        // 以前这里卡的是 ±2：慢慢拖（一帧一格）走搬移，快拖一帧跨十几格就掉进 syncWindow ——
        // 那边要查一万三千次 ConcurrentHashMap，还得把 pendingShift 置成 WINDOW_REBUILT，
        // 渲染器只好整窗重算 16k 根柱子。上一轮修完「慢拖不刷了、快拖还刷一屏」就是这个阀值。
        // 搬格子本身是 O(columns²) 的数组搬移，和位移多少无关，放宽到半个窗口不会变慢。
        if (Math.abs(dx) <= radius && Math.abs(dz) <= radius) {
            syncWindowShift(dx, dz);
            // 告诉渲染器把柱子缓存也按同样方向搬一遍：数据换了列，但内容只是平移，
            // 不搬就只能整窗重算（分摊预算下 = 拖一格刷一遍屏）
            pendingShiftX.addAndGet(dx);
            pendingShiftY.addAndGet(dz);
            // 补采顺序<b>不</b>按拖动方向改（2026-11-29）：见 missingCells 的说明 ——
            // 采样、烘焙、显形统一「离窗口中心由近到远」，三处一个顺序才不会错位。
        } else {
            syncWindow();
            pendingShiftX.set(SiteField.WINDOW_REBUILT);
            pendingShiftY.set(SiteField.WINDOW_REBUILT);
        }
        // 后台可能正睡在那 30 ms 的空转上：叫醒它，新窗口立刻开采
        synchronized (pumpSignal) {
            pumpSignal.notifyAll();
        }
    }

    private int[] discOrder() {
        long[] keyed = new long[cellCount];
        int n = 0;
        for (int cj = 0; cj < columns; cj++) {
            for (int ci = 0; ci < columns; ci++) {
                int index = cj * columns + ci;
                double dx = ci - radius;
                double dz = cj - radius;
                long dist = Math.round(Math.sqrt(dx * dx + dz * dz) * 1024.0);
                keyed[n++] = (dist << 32) | (index & 0xFFFFFFFFL);
            }
        }
        int[] order = new int[n];
        java.util.Arrays.sort(keyed, 0, n);
        for (int k = 0; k < n; k++) {
            order[k] = (int) keyed[k];
        }
        return order;
    }

    /**
     * 这个窗口格子对应的地面，在粗场里有没有数据。
     *
     * <p>有就把粗场的细格下标写进 {@link #coarseI}/{@link #coarseJ}，渲染器那几个
     * {@code *AtCell} 直接拿它顶上。坐标换算是「区块中心方块 → 细格下标」：
     * 细格边界的起点是 {@code 中心 - fine/2 × step}（和 {@code SiteRevealWorldRenderer} 一致）。
     */
    private boolean coarseAt(int ci, int cj) {
        SiteMapSampler.View src = this.coarse;
        if (!COARSE_FILL || src == null) return false;
        if (ci < 0 || cj < 0 || ci >= columns || cj >= columns) return false;
        int chunkX = originChunkX + ci - radius;
        int chunkZ = originChunkZ + cj - radius;
        int blockX = chunkX * CELL_BLOCKS + CELL_BLOCKS / 2;
        int blockZ = chunkZ * CELL_BLOCKS + CELL_BLOCKS / 2;
        int fine = src.fine();
        double half = fine * 0.5;
        int i = (int) Math.floor((blockX - src.centerX()) / src.step() + half);
        int j = (int) Math.floor((blockZ - src.centerZ()) / src.step() + half);
        if (i < 0 || j < 0 || i >= fine || j >= fine) return false;
        int per = Math.max(1, src.perColumn());
        if (!src.ready(i / per, j / per)) return false;   // 粗场那边也还没采到
        coarseI = i;
        coarseJ = j;
        return true;
    }

    /** 按当前锚点整体重排快照，返回圆内已有数据的格子数。 */
    private int syncWindow() {
        synchronized (snapshotLock) {
            int cx = originChunkX;
            int cz = originChunkZ;
            int ready = 0;
            for (int index : order) {
                int ci = index % columns;
                int cj = index / columns;
                Cell cell = cache.get(key(cx + ci - radius, cz + cj - radius));
                if (cell != null) {
                    // 整体重排重新进窗口的格子：born 清零，重新逐柱淡入（30 号文档问题一）
                    cell.bornAt = 0L;
                }
                cells.set(index, cell);
                if (cell != null) ready++;
            }
            filled.set(ready);
            return ready;
        }
    }

    /**
     * 锚点挪动时（拖动，位移小于半个窗口）的短路重排：重叠区直接搬，只有新露出来的
     * 那条边才去查缓存。位移多大都不影响成本 —— 搬的是 O(columns²) 的数组，只有边界要查表。
     *
     * <p>方向别搞反：新窗口槽位 {@code (ci, cj)} 装的区块是 {@code 新锚点 + (ci,cj) - R}，
     * 也就是<b>旧窗口槽位 {@code (ci+dx, cj+dz)}</b> 的内容 —— 所以是「从下标更大的格搬过来」，
     * 读的方向和写相反，循环必须顺着「先读后写」的那一头走（{@link #refillFromCache} 还会再
     * 用 {@link Cell#belongsTo} 自校验一遍，搬错了当场扔回缓存重取）。
     *
     * <p>拖动时这个函数在<b>渲染线程</b>上跑。老写法每次重排都要查 13085 次
     * {@link ConcurrentHashMap}（实测 1 ms 上下），一次快拖几十次重排就是几十毫秒的抖动；
     * 搬格子只是数组读写，查缓存缩到边上那两百来格。
     */
    private void syncWindowShift(int dx, int dz) {
        synchronized (snapshotLock) {
            if (dx > 0) {
                // new[ci] = old[ci + dx]：读的是更大的下标，升序扫就不会覆盖到还没搬的源
                for (int cj = 0; cj < columns; cj++) {
                    int row = cj * columns;
                    for (int ci = 0; ci + dx < columns; ci++) {
                        cells.set(row + ci, cells.get(row + ci + dx));
                    }
                    for (int ci = columns - dx; ci < columns; ci++) {
                        cells.set(row + ci, null);
                    }
                }
            } else if (dx < 0) {
                // new[ci] = old[ci - shift]：读更小的下标，必须降序
                int shift = -dx;
                for (int cj = 0; cj < columns; cj++) {
                    int row = cj * columns;
                    for (int ci = columns - 1; ci >= shift; ci--) {
                        cells.set(row + ci, cells.get(row + ci - shift));
                    }
                    for (int ci = 0; ci < shift; ci++) {
                        cells.set(row + ci, null);
                    }
                }
            }
            if (dz > 0) {
                for (int cj = 0; cj + dz < columns; cj++) {
                    for (int ci = 0; ci < columns; ci++) {
                        cells.set(cj * columns + ci, cells.get((cj + dz) * columns + ci));
                    }
                }
                for (int cj = columns - dz; cj < columns; cj++) {
                    for (int ci = 0; ci < columns; ci++) {
                        cells.set(cj * columns + ci, null);
                    }
                }
            } else if (dz < 0) {
                int shift = -dz;
                for (int cj = columns - 1; cj >= shift; cj--) {
                    for (int ci = 0; ci < columns; ci++) {
                        cells.set(cj * columns + ci, cells.get((cj - shift) * columns + ci));
                    }
                }
                for (int cj = 0; cj < shift; cj++) {
                    for (int ci = 0; ci < columns; ci++) {
                        cells.set(cj * columns + ci, null);
                    }
                }
            }
            refillFromCache();
        }
    }

    /**
     * 把快照里「空着」或「搬错位置」的格子按当前锚点从缓存补齐，顺带重算进度。
     * 调用方需持有 {@link #snapshotLock}。
     */
    private void refillFromCache() {
        int cx = originChunkX;
        int cz = originChunkZ;
        int ready = 0;
        int healed = 0;
        for (int cj = 0; cj < columns; cj++) {
            int row = cj * columns;
            for (int ci = 0; ci < columns; ci++) {
                int index = row + ci;
                int chunkX = cx + ci - radius;
                int chunkZ = cz + cj - radius;
                Cell cell = cells.get(index);
                if (cell != null && !cell.belongsTo(chunkX, chunkZ)) {
                    cell = null;   // 搬错位置（方向/步长算错）：别信它，回缓存重取
                    healed++;
                }
                if (cell == null) {
                    cell = cache.get(key(chunkX, chunkZ));
                    if (cell != null) {
                        // 缓存里看过的格子重新进窗口：born 清零，重新逐柱淡入（30 号文档问题一）
                        cell.bornAt = 0L;
                        cells.set(index, cell);
                    } else {
                        cells.set(index, null);
                    }
                }
                if (cell != null) ready++;
            }
        }
        filled.set(ready);
        if (healed > 0 && !loggedMisplaced) {
            // 只有「搬格子」的方向算错才会走到这儿：留一条日志当报警，别再靠肉眼发现
            loggedMisplaced = true;
            YardSiteLog.warn("区块精读：快照重排搬错了 " + healed + " 格（已按缓存重取，不影响数据）");
        }
    }

    /**
     * 后台循环：按离中心从近到远补缺口；被拖动打断就立刻改采新窗口。
     *
     * <p>「别空转」和「别闷头采旧窗口」是拖动手感的两条命：前者靠 {@link #pumpSignal} 被叫醒，
     * 后者靠 {@link #runPass} 里每采一格都回头看锚点有没有挪。
     */
    private void pumpLoop() {
        while (!cancelled) {
            try {
                boolean aborted = runPass();
                if (!aborted) {
                    synchronized (pumpSignal) {
                        if (!cancelled) pumpSignal.wait(30L);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                YardSiteLog.warn("区块精读采样失败：" + t);
                return;
            }
        }
    }

    /** @return 这一轮是不是被拖动打断了（打断了就别睡，立刻按新窗口再开一轮） */
    private boolean runPass() {
        int cx = originChunkX;
        int cz = originChunkZ;
        if (filled.get() >= discCells) {
            trimCache(cx, cz);
            return false;
        }
        // 这一轮只排「真的还缺的」格子（顺序仍是离中心由近到远）。
        //
        // 为什么：拖动时一轮经常只能活十几毫秒（锚点一变就收手），而 `order` 里绝大部分格子
        // 早就采过了 —— 每轮从头走一遍都是白扫，真正缺的、也就是<b>刚露出来那条边</b>，
        // 永远排在最后，等于永远轮不到。作者 2026-11-27 报的「拖一段漏出一部分没加载的
        // 背景、没有实时加载」就是这个：不是采不来，是排不上。
        int[] todo = missingCells();
        int todoCount = this.todoCount;
        AtomicInteger cursor = new AtomicInteger();
        AtomicInteger sampledCount = new AtomicInteger();
        long passStart = System.nanoTime();
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                while (!cancelled) {
                    int k = cursor.getAndIncrement();
                    if (k >= todoCount) return;
                    // 锚点<b>每一格现读</b>。
                    //
                    // 上一版这里是一句「锚点一变就 return」：拖动时窗口几乎每帧都在挪，
                    // 于是<b>整个拖动过程一格都不采</b>，新露出来的那圈永远是空的；松手后
                    // 才开始补，补完再一列一列烘补边块 —— 作者 2026-11-27 报的
                    // 「拖完新区域只有一部分、其余空白，过几秒才反应过来」正是这个延迟。
                    //
                    // 现在不再中止：`todo` 只含「还缺的格子」（见 missingCells），一轮本来就短；
                    // 就算窗口中途挪了，按下标采到的也是「当前窗口这个位置」的格子，正是要的。
                    // 写回时仍然在锁里校验一次锚点（见下），所以不会把旧窗口的数据塞错格子。
                    int nowCx = originChunkX;
                    int nowCz = originChunkZ;
                    int index = todo[k];
                    int ci = index % columns;
                    int cj = index / columns;
                    int chunkX = nowCx + ci - radius;
                    int chunkZ = nowCz + cj - radius;
                    long lookup = key(chunkX, chunkZ);
                    Cell existing = cache.get(lookup);
                    if (existing != null) {
                        // 缓存命中也必须尝试补放置：这格很可能是上一轮采到了、但写回时锚点
                        // 恰好被拖动挪走而守卫失败的「孤儿格」——只 continue 的话它永远停在
                        // 缓存里，进度卡 99%，对应 tile 因完整性门控缺一根列整块不显形
                        // （拖多偶发、轻微拖动后 refillFromCache 补上才恢复，30 号文档 §8）
                        tryPlace(existing, index, nowCx, nowCz);
                        continue;
                    }
                    Cell sampled = sample(chunkX, chunkZ, nowCx, nowCz);
                    cache.put(lookup, sampled);
                    sampledCount.incrementAndGet();
                    tryPlace(sampled, index, nowCx, nowCz);
                }
            }));
        }
        boolean aborted = false;
        for (java.util.concurrent.Future<?> future : futures) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                aborted = true;
                break;
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                throw new IllegalStateException("区块精读采样失败：" + cause, cause);
            }
        }
        trimCache(cx, cz);
        boolean interrupted = aborted || originChunkX != cx || originChunkZ != cz;
        long ms = (System.nanoTime() - passStart) / 1_000_000L;
        // 只报「够长」的一轮：拖动时会被反复打断，全打出来会刷屏，但也正好能看出打断有多快
        if (ms >= 150) {
            int n = Math.max(1, sampledCount.get());
            YardSiteLog.debug("区块精读：这一轮补 " + sampledCount.get() + " 格，" + ms + " ms（"
                    + String.format(java.util.Locale.ROOT, "%.0f", ms * 1000.0 / n) + " µs/格）"
                    + (interrupted ? "，被拖动打断" : "") + "，窗口 " + filled.get() + "/" + discCells);
        }
        return interrupted;
    }

    /**
     * 把一格写进窗口槽位：锚点未变且槽位仍空才算数（拖动正好插在中间的话，光靠
     * compareAndSet 会把旧窗口的数据塞进新窗口的格子）。采样线程调用，与搬移互斥。
     * 重新进窗口的缓存格 born 清零，重新逐柱淡入（与 refillFromCache 同一规则）。
     */
    private void tryPlace(Cell cell, int index, int ox, int oz) {
        synchronized (snapshotLock) {
            if (originChunkX != ox || originChunkZ != oz) return;
            if (cells.get(index) != null) return;
            cell.bornAt = 0L;
            if (COARSE_FILL) cell.bornAt = 1L;
            cells.set(index, cell);
            filled.incrementAndGet();
        }
    }

    /**
     * 这一窗口里「<b>还缺数据</b>」的格子下标，顺序和 {@link #order} 一样（离中心由近到远）。
     *
     * <p>拖动时窗口一搬，新露出来的那一圈就在这个列表的最前面（它们离新中心最远，
     * 但列表里只剩缺的格子了，所以第一轮就轮到它们）；采完的格子不进列表，
     * 一趟的扫描成本只是 1.3 万次数组/原子读，比每轮重走 {@code cache.get} 便宜。
     *
     * <p><b>只保留「中心向外」这一种顺序</b>（2026-11-29 改）。曾经按拖动方向把月牙改成
     * 「沿条带一端扫到另一端」（横拖按 cj、竖拖按 ci），本意是让采样扫掠看起来连贯；
     * 但渲染那边是另一套顺序（烘焙队列按离中心距离、显形按相位），两套叠在一起，
     * 屏幕上就是「有的块先亮、有的地方黑一块，最后才从上到下补齐」（作者实机反馈）。
     * 现在采样、烘焙、显形三处共用「离窗口中心由近到远」这一个顺序，新露出来的月牙
     * 就从旧内容那一侧往外长，全程一条扫掠。
     *
     * <p>{@link #todo} 是复用缓冲：只有泵线程写它，而且它要等这一轮所有 worker 结束
     * （{@code future.get()}）才会进入下一轮，所以 worker 读的时候内容不会变。
     */
    private int[] missingCells() {
        if (todo.length < order.length) todo = new int[order.length];
        int n = 0;
        for (int index : order) {
            if (cells.get(index) != null) continue;
            todo[n++] = index;
        }
        todoCount = n;
        return todo;
    }

    /** {@link #missingCells()} 的复用缓冲 + 这一轮的长度。 */
    private int[] todo = new int[0];
    private int todoCount;

    /** 缓存太大时丢掉离当前中心太远的区块（窗口里的永远留着，来回拖不重算）。 */
    private void trimCache(int cx, int cz) {
        if (cache.size() <= CACHE_LIMIT) return;
        int keep = radius * 3;
        cache.entrySet().removeIf(entry -> {
            long lookup = entry.getKey();
            int chunkX = (int) lookup;
            int chunkZ = (int) (lookup >> 32);
            return Math.abs(chunkX - cx) > keep || Math.abs(chunkZ - cz) > keep;
        });
    }

    private static long key(int chunkX, int chunkZ) {
        return ((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL);
    }

    /**
     * 一格 = 一个区块：采区块中心列的地表 y，再按那个高度取群系。
     *
     * <p>水域免采样和大沙盘同一套（见 {@link SiteMapSampler#heightAt}）：真水记海平面，
     * 大陆性过了海岸带的「水群系」（干河、内陆河床）真扫一次，湿色按真实地表判 ——
     * 两层对同一列必须给出同一种形状，切层过渡才不会一块地一会儿平一会儿凹。
     */
    private Cell sample(int chunkX, int chunkZ, int originX, int originZ) {
        int x = chunkX * CELL_BLOCKS + CELL_BLOCKS / 2;
        int z = chunkZ * CELL_BLOCKS + CELL_BLOCKS / 2;
        Holder<Biome> coarse = biomeAt(x, seaLevel + 1, z);
        boolean water = BiomePalette.isWaterBiome(coarse);
        int surface;
        if (water && !SiteMapSampler.waterColumnLikelyAboveSea(climateSampler, seaLevel, x, z)) {
            surface = seaLevel;
        } else {
            surface = baseHeight(x, z, trendHint(chunkX, chunkZ, originX, originZ));
            // 真扫出来还在水下（湿河床/浅滩）就照旧记海平面
            if (water && surface <= seaLevel) surface = seaLevel;
        }
        Holder<Biome> at = biomeAt(x, surface - 1, z);
        ResourceLocation id = BiomePalette.idOf(at);
        int index = palette.indexOf(id, at);
        // 颜色不烤在这里：画的时候按当前配色现算（见 colorOf），编辑模式改色才不用重采
        return new Cell(surface, index, surface <= seaLevel, chunkX, chunkZ, stampSeq.incrementAndGet());
    }

    /**
     * 这一格高度采样的起点提示：四个邻居区块里<b>已经采过</b>的那些（补采按离窗口中心从近到远走，
     * 靠内一侧必定有了，外圈还没有就按「没有提示」算）。方向取「离窗口中心越来越远」，所以一路
     * 上山时起点跟着抬高、一路下山时压低；正中心那格没有邻居，照旧用默认快扫起点。
     */
    private int trendHint(int chunkX, int chunkZ, int originX, int originZ) {
        return SurfaceTrend.predict(
                cachedSurface(chunkX - 1, chunkZ),
                cachedSurface(chunkX + 1, chunkZ),
                cachedSurface(chunkX, chunkZ - 1),
                cachedSurface(chunkX, chunkZ + 1),
                chunkX - originX, chunkZ - originZ);
    }

    /** 邻居采过就给它的地表 y，没采过给 {@link SurfaceTrend#NO_HINT}（不去现算第二次）。 */
    private int cachedSurface(int chunkX, int chunkZ) {
        Cell cell = cache.get(key(chunkX, chunkZ));
        return cell == null ? SurfaceTrend.NO_HINT : cell.surface;
    }

    /**
     * 这一格现在的颜色（0xRRGGBB）：按采样记下的群系 + 地表 y 现算，所以编辑模式改了配色立刻生效。
     * 和大沙盘 {@link SiteMapSampler.View#colorAtCell} 用的是同一个 {@link BiomePalette#colorFor}。
     */
    int colorOf(@Nullable Cell cell) {
        if (cell == null) return EMPTY_RGB;
        List<BiomeInfo> biomes = palette.biomes();
        if (cell.biomeIndex < 0 || cell.biomeIndex >= biomes.size()) return EMPTY_RGB;
        BiomeInfo info = biomes.get(cell.biomeIndex);
        return BiomePalette.colorFor(info.id(), info.rgb(), cell.wet, seaLevel, cell.surface, 1.0);
    }

    private Holder<Biome> biomeAt(int blockX, int y, int blockZ) {
        int sampleY = Mth.clamp(y, minY, maxY - 1);
        return biomeSource.getNoiseBiome(
                QuartPos.fromBlock(blockX), QuartPos.fromBlock(sampleY), QuartPos.fromBlock(blockZ),
                climateSampler);
    }

    private int baseHeight(int x, int z, int hintY) {
        return probe.surfaceAt(x, z, hintY);
    }

    // ── 诊断：整片全采 ──────────────────────────────────────────────

    /**
     * 诊断用：把以当前锚点为中心、{@code side}×{@code side} 区块的整片区域<b>全部</b>采一遍
     * （走和精读完全相同的 {@link #sample}），返回墙钟毫秒。
     *
     * <p>平时精读只补圆形窗口（半径 {@code this.radius} 区块）里的格子、跟着拖动补；这里是把窗口能拖到的
     * 地方一次算全，用来估「建世界时顺手预采整层精读」的成本。采样顺序按切比雪夫距离从中心往外的
     * 一圈一圈走，和 {@link #discOrder()} 一个思路 —— 邻居先采好，趋势提示才用得上。
     */
    long benchRect(int side, BooleanSupplier alive) {
        int cs = Math.max(1, side);
        int half = cs / 2;
        int[] order = rectOrder(cs);
        int cx = originChunkX;
        int cz = originChunkZ;
        AtomicInteger cursor = new AtomicInteger();
        AtomicInteger done = new AtomicInteger();
        long t0 = System.nanoTime();
        List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(threads);
        for (int t = 0; t < threads; t++) {
            futures.add(pool.submit(() -> {
                while (alive.getAsBoolean()) {
                    int k = cursor.getAndIncrement();
                    if (k >= order.length) return;
                    int index = order[k];
                    int chunkX = cx + index % cs - half;
                    int chunkZ = cz + index / cs - half;
                    long lookup = key(chunkX, chunkZ);
                    if (cache.containsKey(lookup)) continue;
                    cache.put(lookup, sample(chunkX, chunkZ, cx, cz));
                    done.incrementAndGet();
                }
            }));
        }
        for (java.util.concurrent.Future<?> future : futures) {
            try {
                future.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                throw new IllegalStateException("全采诊断失败：" + cause, cause);
            }
        }
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        int n = Math.max(1, done.get());
        YardSiteLog.debug("全采诊断：区块 " + cs + "×" + cs + " = " + n + " 点，线程 " + threads
                + "，" + ms + " ms（"
                + String.format(java.util.Locale.ROOT, "%.0f", ms * 1000.0 / n) + " µs/点）");
        return ms;
    }

    /** 方形网格按切比雪夫距离（= 一圈一圈）排好的下标，从中心往外。 */
    private static int[] rectOrder(int side) {
        int half = side / 2;
        int n = side * side;
        long[] keyed = new long[n];
        int k = 0;
        for (int cj = 0; cj < side; cj++) {
            for (int ci = 0; ci < side; ci++) {
                int dx = ci - half;
                int dz = cj - half;
                int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                int index = cj * side + ci;
                keyed[k++] = ((long) cheb << 32) | (index & 0xFFFFFFFFL);
            }
        }
        java.util.Arrays.sort(keyed);
        int[] order = new int[n];
        for (int i = 0; i < n; i++) {
            order[i] = (int) keyed[i];
        }
        return order;
    }

    // ── 给细场用的按区块查询（进世界前那段动画）───────────────────────────

    /**
     * 一个区块的可画数据：粗场采到的那一份。
     * 复用同一个对象填，免得每帧每格造一个（细场一帧要问上万次）。
     */
    static final class CellInfo {
        int surface;
        int color;
        int biomeIndex;
        /** 粗场这一块采过了没有 —— 没采过就什么都别画。 */
        boolean known;
    }

    /** 查一个区块的数据填进 {@code out}（缓存里没有就把 {@code known} 置假，其他字段别用）。 */
    CellInfo probe(int chunkX, int chunkZ, CellInfo out) {
        Cell cell = cache.get(key(chunkX, chunkZ));
        out.known = cell != null;
        out.surface = cell == null ? seaLevel : cell.surface;
        out.color = 0xFF000000 | colorOf(cell);
        out.biomeIndex = cell == null ? 0 : cell.biomeIndex;
        return out;
    }

    @Override
    public void close() {
        cancelled = true;
        pump.interrupt();
        pool.shutdownNow();
    }
}
