package dev.yard.site.view;

import dev.yard.site.YardSiteConfig;
import dev.yard.site.YardSiteLog;
import dev.yard.site.compat.EpicTerrainCompat;
import dev.yard.site.compat.TerraBlenderCompat;
import dev.yard.site.platform.Platform;
import dev.yard.site.worldgen.SiteStructureMarker;
import dev.yard.site.worldgen.SurfaceProbe;
import dev.yard.site.worldgen.SurfaceTrend;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.Arrays;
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
 * 建世界时的「群系 + 地形」大沙盘采样：完全在客户端算，不加载任何区块。
 *
 * <p>生成器问 {@link SiteDimensions}：数据包给了 {@code minecraft:overworld} 就优先用数据包那份
 * （和存档实际 bake 出来的一致），否则用世界预设。所以 Terralith 这种「纯数据包提供主世界」的
 * mod，群系和地形都能画对。群系再问 {@link TerraBlenderCompat#previewSource} 给的那个源：默认就是
 * 这个生成器自己的 {@code BiomeSource}（{@code getNoiseBiome}，和区块生成时同一套调用）；装了
 * TerraBlender 时它是同一份参数表按同一个种子做出来的<b>预览副本</b>，因为原版那份要等服务端启动
 * 才挂上 TerraBlender 的 mod 区域表，而这张图比服务端早。高度用
 * {@link ChunkGenerator#getBaseHeight}，只做大致的山体阴影，看不到树、村庄和结构。
 *
 * <h2>圆形窗口、可以一直拖（2026-11-27）</h2>
 * 以前这张图是「<b>以出生点为中心、±半径</b>」的一整片固定网格：中心不动，右键拖动只是把画面
 * 挪一挪，出界就什么都没有 —— 于是 {@code selectRadius} 事实上成了一条硬边界（精读中心还得被
 * 夹在里面，见 {@code ChunkSitePlanner#clampCenter}）。
 *
 * <p>现在大沙盘和区块精读是同一套窗口模型：
 * <ul>
 *   <li><b>窗口</b>是固定根数（{@code site.sandboxColumns} 档位）的方阵里切出的一个圆，
 *       半径由 {@code site.selectRadius} 换算成「一根柱子盖多少方块」——所以<b>半径只决定
 *       显示尺度（柱子粗细）</b>，不是边界；</li>
 *   <li>拖动改的是<b>窗口中心</b>（连续的世界坐标），没有范围限制，拖到两万格外照样长地形；</li>
 *   <li>采样是<b>按需</b>的：窗口里缺哪根柱子就采哪根（离中心近的优先），采过的进
 *       {@code cache}（键是世界柱坐标），来回拖不重算。搬出窗口的格子留在缓存里。</li>
 * </ul>
 *
 * <h2>省时间的三个做法</h2>
 * <ol>
 *   <li><b>缩窄竖直扫描</b>：{@code getBaseHeight} 是从 accessor 上沿一路往下扫到第一个不透明方块，
 *       扫的空气层数就是成本。起点按<b>已经采到的邻居</b>估（{@link SurfaceTrend}：上坡把起点抬高、
 *       下坡压低），顶到上沿再一档档往上抬 —— 抬档只多一次判定，所以宁可从低处起。</li>
 *   <li><b>水域免采样</b>：每根柱子先问一次群系，凡是 ocean/river 直接把高度记成海平面，
 *       不调用高度采样（海洋占比通常三到五成）。</li>
 *   <li><b>群系几乎不加锁</b>：每格只写自己的槽位（写进去的是坡度光照；底色画的时候按当前配色现算，
 *       所以编辑模式改颜色不用重采），调色板只在出现新群系 id 时进锁。</li>
 * </ol>
 * <b>网格固定、尺度可变</b>：柱子数只看配置档位；覆盖范围变大时<b>只让一根柱子盖更多方块</b>，
 * 采样点数量不变。竖向比例同样跟着范围等比放大（{@code reliefSpan}），否则一格 83 格方块
 * 撑起 400 格山体会被拉成尖针。群系细格始终是柱子的 2 倍边长。
 */
public final class SiteMapSampler implements AutoCloseable {

    /**
     * 高度网格间隔（细格）：一根柱子盖 2×2 个细格 —— 所以柱子数和高度点数是同一个数，
     * 细格数是它们的 2 倍。
     */
    private static final int HEIGHT_STRIDE = 2;
    /**
     * 原版海岸带的大陆性上沿（{@code OverworldBiomeBuilder.inlandContinentalness} = -0.11）：
     * 地形塑造的高度样条越过这条线才走「陆地」样条。水群系的列过了它就多半高出海平面，
     * 不再免采样（见 {@link #likelyAboveSea}）。
     */
    private static final long INLAND_CONTINENTALNESS = Climate.quantizeCoord(-0.11F);
    /** 每边最少这么多根柱子。 */
    private static final int COLUMNS_MIN = 128;
    /** 史诗地形那一档的下限：它的密度函数每次求值贵约三倍，允许更粗的柱子。 */
    private static final int EPIC_COLUMNS_MIN = 32;
    /** 每边最多这么多根柱子的硬顶：配置再高也不超（512 已经是 26 万根柱子、100 万个群系格）。 */
    private static final int COLUMNS_HARD_MAX = 512;
    /** 世界坐标缓存上限（柱）：窗口 1.6 万，够来回拖两三屏；再远就整批丢掉重采。 */
    private static final int CACHE_LIMIT = 60_000;
    /** 后台空闲时多久醒一次（毫秒）：拖动后新格子的采样延迟。 */
    private static final long PUMP_IDLE_MS = 12L;
    /** 圆形窗口外沿几根柱渐隐（柱单位）。和精读那圈一样，拖动时新进来的地不会硬切。 */

    /**
     * 大沙盘每边多少根柱子：<b>只看配置档位，不随覆盖范围变化</b>。
     *
     * <p>0.1.2 曾让它按半径自动升档（半径翻倍→柱子翻倍）。史诗地形 ±8000 因此从 128 档升到
     * 256 档：采样点 4 倍、细格 4 倍，而沙盘在屏幕上仍占同样大小 —— 画面密度翻倍（"很细"）、
     * 每帧建模从十几毫秒涨到上百毫秒（掉到 8 fps）。所以退回固定档位：范围变大只是单格覆盖的
     * 方块变多（±4000、96 柱时一根柱子约盖 83 格），采样与渲染开销不随范围涨。
     *
     * @param epic          这个世界装了史诗地形（决定用哪一档）
     * @param normalColumns {@code site.sandboxColumns}（常规档：128 粗 / 256 细 / 512 最细）
     * @param epicColumns   {@code site.epicSandboxColumns}（史诗地形档）
     */
    static int columnsFor(boolean epic, int normalColumns, int epicColumns) {
        return epic
                ? Mth.clamp(epicColumns, EPIC_COLUMNS_MIN, COLUMNS_HARD_MAX)
                : Mth.clamp(normalColumns, COLUMNS_MIN, COLUMNS_HARD_MAX);
    }

    /** 还没采到的高度；{@code getBaseHeight} 的返回值不可能这么小。 */
    private static final int UNSET = Integer.MIN_VALUE;
    /**
     * 坡度光照的编码范围：把 light 夹在 0.55~1.30，这里按一个字节线性存进 {@link Cell#light}。
     */
    private static final double LIGHT_MIN = 0.55;
    private static final double LIGHT_RANGE = 0.75;

    /**
     * 一根柱子（2×2 细格）的采样结果，键是<b>世界柱坐标</b>。
     *
     * <p>颜色不烤在这里：画的时候按当前配色现算（{@link View#colorAtCell}），所以编辑模式改颜色
     * 不用重采。{@link #stamp} 是数据版本号：窗口搬移时格子是<b>搬</b>过去的，位置变了、数据
     * 没变，渲染器靠它避免整窗重算。
     */
    static final class Cell {
        final int surface;
        /** 这一柱的坡度光照（已按水面衰减），见 {@link #encodeLight}。 */
        final int light;
        /** 4 个细格的群系下标，索引 {@code dj * 2 + di}。 */
        final int[] biomeIndex = new int[HEIGHT_STRIDE * HEIGHT_STRIDE];
        /** 自己在哪根世界柱：搬格子时拿它自校验，方向写反了当场能发现。 */
        final int wcX;
        final int wcZ;
        /** 第一次被画面看见的时间（渐入起点）；0 = 还没画过。 */
        volatile long bornAt;
        final long stamp;

        Cell(int surface, int light, int wcX, int wcZ, long stamp) {
            this.surface = surface;
            this.light = light;
            this.wcX = wcX;
            this.wcZ = wcZ;
            this.stamp = stamp;
        }

        boolean belongsTo(int x, int z) {
            return wcX == x && wcZ == z;
        }
    }

    /**
     * 边采边画的地图（大沙盘）：采样线程写，渲染线程读；对外只露 {@link SiteField} 那套接口，
     * 所以渲染器能用同一套柱子/补丁逻辑。
     */
    final class View implements SiteField {
        /** 图心（初始出生点猜测位置）：世界柱坐标的零点，永不改变。 */
        final int anchorX;
        final int anchorZ;
        /** 这个窗口的半径（方块）：只决定柱粗/显示尺度，不是边界。 */
        final int radius;
        /** 一个细格代表多少方块。 */
        final double step;
        /** 一根柱子的宽（方块）= 2 个细格。 */
        final double colBlocks;
        final int seaLevel;
        final int minY;
        final int maxY;
        /** 每边柱子数。 */
        final int columns;
        /** 每边细格数（= columns × 2）。 */
        final int fine;
        /** 采样总数（进度总量）。 */
        /** 采样总数（方窗全部格子；圆形视野由屏幕遮罩负责，见 30 号文档 §9）。 */
        final int totalCells;
        /** 窗口中心（世界柱单位，可以是小数）——拖动改的就是它。 */
        volatile double centerColX;
        volatile double centerColZ;
        /** 窗口左上角的世界柱坐标。 */
        volatile int originColX;
        volatile int originColZ;
        /** 当前窗口中心对应的方块坐标（{@link SiteField#centerX()}）。 */
        volatile int centerX;
        volatile int centerZ;
        /** 窗口里哪些柱子有数据（按窗口槽位，行主序）。 */
        final AtomicReferenceArray<Cell> cells;
        /** 全部柱按离窗口中心从近到远的顺序（采样领活用）。 */
        final int[] order;
        /** 已经就绪的柱数（进度）。 */
        final AtomicInteger filled = new AtomicInteger();
        /** 全部采样完成。 */
        volatile boolean full;
        /** 竖向比例（多少格世界高度铺满 RELIEF）：按覆盖范围定，见 {@link SiteField#reliefSpan()}。 */
        float shownSpan;
        /** 窗口搬了多少格、还没被渲染器取走（见 {@link SiteField#consumeWindowShiftX}）。 */
        final AtomicInteger pendingShiftX = new AtomicInteger();
        final AtomicInteger pendingShiftY = new AtomicInteger();
        /** 窗口版本：每次搬移/重排 +1，pump 看见变了就重新扫。 */
        volatile int epoch = 1;
        /** 搬移用的临时数组（只在渲染线程用）。 */
        private Cell[] scratch;
        /** 同帧新柱的逐柱错峰状态（见 {@link SiteField#REVEAL_STAGGER_US}，渲染线程专用）。 */
        private final SiteField.RevealStagger revealStagger = new SiteField.RevealStagger();

        View(int anchorX, int anchorZ, int radius, int columns, double step, int seaLevel, int minY, int maxY,
             float reliefSpan) {
            this.anchorX = anchorX;
            this.anchorZ = anchorZ;
            this.radius = radius;
            this.step = step;
            this.colBlocks = step * HEIGHT_STRIDE;
            this.columns = columns;
            this.fine = columns * HEIGHT_STRIDE;
            this.seaLevel = seaLevel;
            this.minY = minY;
            this.maxY = maxY;
            this.shownSpan = reliefSpan;
            this.cells = new AtomicReferenceArray<>(columns * columns);
            // 采样铺满整个方窗（不再按圆盘裁剪，30 号文档 §9）：圆形视野完全交给屏幕空间
            // 遮罩（drawWindowMask），几何/数据是完整的方块，遮罩外多出的部分被盖掉。
            // 采样仍是中心向外，可见圆部分先完成，四角是不可见的尾巴。
            this.totalCells = columns * columns;
            this.order = centerOutOrder(columns);
            // 初始窗口居中：让图心落在这张窗口的正中
            double rCol = (columns - 1) * 0.5;
            this.centerColX = rCol;
            this.centerColZ = rCol;
            this.originColX = 0;
            this.originColZ = 0;
            this.centerX = (int) Math.round(columnCenterX(rCol));
            this.centerZ = (int) Math.round(columnCenterZ(rCol));
        }

        /** 从正中向外一圈圈的队列；同距离按下标排，保证顺序稳定。 */
        private static int[] centerOutOrder(int columns) {
            int points = columns * columns;
            long[] keyed = new long[points];
            double half = (columns - 1) / 2.0;
            for (int cj = 0; cj < columns; cj++) {
                for (int ci = 0; ci < columns; ci++) {
                    double dx = ci - half;
                    double dz = cj - half;
                    long dist = Math.round(Math.sqrt(dx * dx + dz * dz) * 1024.0);
                    int index = cj * columns + ci;
                    keyed[index] = (dist << 32) | (index & 0xFFFFFFFFL);
                }
            }
            Arrays.sort(keyed);
            int[] order = new int[points];
            for (int k = 0; k < order.length; k++) {
                order[k] = (int) keyed[k];
            }
            return order;
        }

        /** 第 {@code wc} 根世界柱的中心方块 x。 */
        double columnCenterX(double wc) {
            return anchorX + (2.0 * wc - columns + 1.0) * step;
        }

        double columnCenterZ(double wc) {
            return anchorZ + (2.0 * wc - columns + 1.0) * step;
        }

        /** 拖动：把窗口中心推 (dColX, dColZ) 根柱子。
         *
         * <p>和精读一样，锚点跨过半格才进位、进位时整窗搬一次；不到半格的差额交给
         * {@link #originShiftX()} 直接平移画面 —— 拖动是连续滑动，不会"攒满一格弹一下"。
         */
        @Override
        public void moveCenterByColumn(double dColX, double dColZ) {
            if (dColX == 0.0 && dColZ == 0.0) return;
            centerColX += dColX;
            centerColZ += dColZ;
            reanchor();
        }

        /** 把窗口中心直接放到某个方块坐标上（从精读回沙盘时对齐用）。 */
        public void centerOnBlock(double blockX, double blockZ) {
            centerColX = ((blockX - anchorX) / step + columns - 1) * 0.5;
            centerColZ = ((blockZ - anchorZ) / step + columns - 1) * 0.5;
            reanchor();
        }

        /** 把连续中心落到整柱上；跨过半格才搬窗口。 */
        private void reanchor() {
            int nx = (int) Math.round(centerColX - (columns - 1) * 0.5);
            int nz = (int) Math.round(centerColZ - (columns - 1) * 0.5);
            int dx = nx - originColX;
            int dz = nz - originColZ;
            if (dx == 0 && dz == 0) return;
            shiftWindow(dx, dz);
        }

        /**
         * 窗口整体搬 (dx, dz) 根柱子：重叠区的格子引用直接搬过去，新露出来的边等采样。
         *
         * <p>只在渲染线程调用（拖动/切层），和采样线程的写入用 {@code snapshotLock} 串起来。
         */
        private void shiftWindow(int dx, int dz) {
            synchronized (snapshotLock) {
                int oldColX = originColX;
                int oldColZ = originColZ;
                int span = cells.length();
                if (Math.abs(dx) >= columns || Math.abs(dz) >= columns) {
                    // 跳得比一个窗口还远：整窗清空，靠缓存重填
                    for (int i = 0; i < span; i++) cells.set(i, null);
                } else {
                    if (scratch == null || scratch.length != span) {
                        scratch = new Cell[span];
                    }
                    for (int i = 0; i < span; i++) scratch[i] = cells.get(i);
                    for (int cj = 0; cj < columns; cj++) {
                        int oj = cj + dz;
                        for (int ci = 0; ci < columns; ci++) {
                            int oc = ci + dx;
                            int index = cj * columns + ci;
                            Cell cell = null;
                            if (oc >= 0 && oc < columns && oj >= 0 && oj < columns) {
                                cell = scratch[oj * columns + oc];
                                // 自校验：搬过来的格子必须本来就是这块地
                                if (cell != null && !cell.belongsTo(oldColX + oc, oldColZ + oj)) {
                                    cell = null;
                                }
                            }
                            cells.set(index, cell);
                        }
                    }
                }
                originColX = oldColX + dx;
                originColZ = oldColZ + dz;
                // centerX 只取「锚点」那一格（不含拖动的那点小数）—— 小数由 originShiftX 承担，
                // 两边都算一遍的话画面会以两倍速度跟着手跑。
                centerX = (int) Math.round(columnCenterX(originColX + (columns - 1) * 0.5));
                centerZ = (int) Math.round(columnCenterZ(originColZ + (columns - 1) * 0.5));
                pendingShiftX.addAndGet(dx);
                pendingShiftY.addAndGet(dz);
                epoch++;
                recount();
            }
        }

        /** 重算进度（窗口搬完扫一遍，引用读而已）。 */
        private void recount() {
            int n = 0;
            for (int i = 0; i < cells.length(); i++) {
                if (cells.get(i) != null) n++;
            }
            filled.set(n);
            full = n >= totalCells;
        }

        /** 采样线程把一格放进窗口（窗口已经搬走就只留在缓存里）。 */
        private void place(int index, Cell cell, int ox, int oz) {
            synchronized (snapshotLock) {
                if (originColX != ox || originColZ != oz) return;
                if (cells.get(index) != null) return;
                // 重新进入窗口的格子（缓存里看过的地形再次拖进来）：born 清零，重新逐柱淡入。
                // 只在「新进窗口的空槽」走这里，窗口里一直在的格子不受影响 —— 拖回看过的
                // 地形不再瞬间弹出（那也是「大块载入」观感的一半，见 30 号文档）。
                cell.bornAt = 0L;
                cells.set(index, cell);
                int n = filled.incrementAndGet();
                if (n >= totalCells) full = true;
            }
        }

        @Override
        public int columns() {
            return columns;
        }

        @Override
        public int perColumn() {
            return HEIGHT_STRIDE;
        }

        @Override
        public int fine() {
            return fine;
        }

        @Override
        public double step() {
            return step;
        }

        @Override
        public int centerX() {
            return centerX;
        }

        @Override
        public int centerZ() {
            return centerZ;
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
        public boolean detailView() {
            return false;
        }

        @Override
        public long columnKey(int ci, int cj) {
            // 数据版本号优先：窗口搬移时格子是搬过去的，stamp 跟着走 ——
            // 「位置变了、数据没变」不会触发渲染器重算。
            Cell cell = cells.get(cj * columns + ci);
            return cell == null ? (long) ci * 31L + cj : cell.stamp;
        }

        @Override
        public boolean ready(int ci, int cj) {
            int index = cj * columns + ci;
            return cells.get(index) != null;
        }

        @Override
        public long drawnAt(int ci, int cj, long now) {
            Cell cell = cells.get(cj * columns + ci);
            if (cell == null) return 1L;
            long born = cell.bornAt;
            if (born == 0L) {
                // 同帧新柱逐柱错峰（SiteField#REVEAL_STAGGER_US）：prepare 预算/缓存命中
                // 批发出来的同帧 born 摊开成连续逐柱波（30 号文档问题一）
                born = revealStagger.born(now);
                cell.bornAt = born;
            }
            return born;
        }

        @Override
        public int colorAtCell(int cellX, int cellY) {
            int ci = cellX / HEIGHT_STRIDE;
            int cj = cellY / HEIGHT_STRIDE;
            if (ci < 0 || ci >= columns || cj < 0 || cj >= columns) return 0;
            Cell cell = cells.get(cj * columns + ci);
            if (cell == null) return 0;
            int di = cellX - ci * HEIGHT_STRIDE;
            int dj = cellY - cj * HEIGHT_STRIDE;
            int b = cell.biomeIndex[dj * HEIGHT_STRIDE + di];
            List<BiomeInfo> biomes = palette.biomes();
            if (b < 0 || b >= biomes.size()) return 0;
            BiomeInfo info = biomes.get(b);
            double light = decodeLight(cell.light);
            boolean wet = cell.surface <= seaLevel;
            return BiomePalette.colorFor(info.id(), info.rgb(), wet, seaLevel, cell.surface, light);
        }

        @Override
        public int biomeIndexAtCell(int cellX, int cellY) {
            int ci = cellX / HEIGHT_STRIDE;
            int cj = cellY / HEIGHT_STRIDE;
            if (ci < 0 || ci >= columns || cj < 0 || cj >= columns) return -1;
            Cell cell = cells.get(cj * columns + ci);
            if (cell == null) return -1;
            int di = cellX - ci * HEIGHT_STRIDE;
            int dj = cellY - cj * HEIGHT_STRIDE;
            return cell.biomeIndex[dj * HEIGHT_STRIDE + di];
        }

        @Override
        public int surfaceAtCell(int cellX, int cellY) {
            int ci = cellX / HEIGHT_STRIDE;
            int cj = cellY / HEIGHT_STRIDE;
            if (ci < 0 || ci >= columns || cj < 0 || cj >= columns) return seaLevel;
            Cell cell = cells.get(cj * columns + ci);
            return cell == null ? seaLevel : cell.surface;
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
            return totalCells;
        }

        @Override
        public boolean full() {
            return full;
        }

        @Override
        public String label() {
            return "大沙盘";
        }

        @Override
        public float defaultZoom() {
            return 2.0F;
        }

        @Override
        public boolean showsFloor() {
            // 圆形窗口：方底板的四个角会戳在圆外面，不画
            return false;
        }

        @Override
        public float originShiftX() {
            // 一柱在模型空间里有多宽：渲染器的 model() 是 cell/(fine-1)*2-1，一柱 = per 个细格，
            // 所以 2·per/(fine-1)。（写成 2/(columns-1) 在精读里恰好相等，大沙盘 per=2 会差 0.4%，
            // 拖几十柱就攒出小半根柱子 —— 停下重建那帧画面会跳一下。）
            return (float) (-(centerColX - originColX - (columns - 1) * 0.5)
                    * (2.0 * HEIGHT_STRIDE) / (fine - 1));
        }

        @Override
        public float originShiftY() {
            return (float) (-(centerColZ - originColZ - (columns - 1) * 0.5)
                    * (2.0 * HEIGHT_STRIDE) / (fine - 1));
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
            return originColX;
        }

        @Override
        public int originColumnZ() {
            return originColZ;
        }

        @Override
        public float reliefSpan() {
            return shownSpan;
        }

        @Override
        public void easeReliefSpan(float target) {
            shownSpan += (target - shownSpan) * (target > shownSpan ? 0.08F : 0.02F);
            if (Math.abs(target - shownSpan) < 0.6F) shownSpan = target;
        }
    }

    private final ChunkGenerator generator;
    /** 取群系问这个：装了 TerraBlender 时它是按同一份参数表+同一个种子做出来的预览副本。 */
    private final BiomeSource biomeSource;
    private final RandomState randomState;
    private final Climate.Sampler climateSampler;
    private final SurfaceProbe probe;
    private final View view;
    private final int threads;
    private final ExecutorService pool;
    /** 后台调度：窗口里缺哪根柱子就采哪根（离中心近的优先）。 */
    private final Thread pump;
    private final Object snapshotLock = new Object();
    private final Object pumpSignal = new Object();
    /** 世界柱坐标 → 采样结果（拖回去不重采）。 */
    private final Map<Long, Cell> cache = new ConcurrentHashMap<>();
    /** 世界柱坐标 → 地表高度（只存高度，邻居做坡度光照时要查）。 */
    private final Map<Long, Integer> heights = new ConcurrentHashMap<>();
    private final BiomePalette palette = new BiomePalette();
    private final AtomicLong stampSeq = new AtomicLong();
    /** 待采的窗口槽位（按离中心由近到远），窗口一变就重建一次。 */
    private int[] todo = new int[0];
    private int todoLen;
    private final AtomicInteger todoCursor = new AtomicInteger();
    private int todoOriginX;
    private int todoOriginZ;
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile boolean closed;
    private volatile BooleanSupplier cancelled;
    private int lastEpoch;
    private final RegistryAccess.Frozen registries;
    private final long seed;

    public SiteMapSampler(WorldCreationContext context, int radius) {
        this(context, radius, 0, Thread.NORM_PRIORITY - 2, 0);
    }

    /**
     * 预热专用的完整形态（见 {@link SitePrewarm}）：柱子数、线程数、优先级都能压低。
     *
     * @param forceColumns 强制柱子档位（&le;0 = 按半径和配置正常算）
     * @param threadPriority 采样线程优先级
     * @param forceThreads 强制线程数（&le;0 = 按 {@link SiteThreadBudget} 正常算）
     */
    SiteMapSampler(WorldCreationContext context, int radius, int forceColumns, int threadPriority, int forceThreads) {
        LevelStem stem = SiteDimensions.overworld(context);
        this.generator = stem.generator();
        DimensionType dimension = stem.type().value();
        int minY = dimension.minY();
        int maxY = minY + dimension.height();

        NoiseGeneratorSettings settings = generator instanceof NoiseBasedChunkGenerator noise
                ? noise.generatorSettings().value()
                : NoiseGeneratorSettings.dummy();
        this.registries = context.worldgenLoadContext();
        this.seed = context.options().seed();
        this.randomState = Platform.createRandomState(settings, registries, seed);
        this.biomeSource = TerraBlenderCompat.previewSource(generator, stem.type(), registries, seed);
        this.climateSampler = randomState.sampler();
        this.probe = new SurfaceProbe(generator, randomState, minY, dimension.height(), generator.getSeaLevel(),
                EpicTerrainCompat.peakCeiling(registries));

        // 原版开局就是拿这个找出生点的，用它当图心才叫「出生点附近」
        BlockPos spawnGuess = climateSampler.findSpawnPosition();
        boolean epic = EpicTerrainCompat.isEpicTerrain(registries);
        int columns = forceColumns > 0 ? Math.max(2, forceColumns)
                : columnsFor(epic, YardSiteConfig.SITE_SANDBOX_COLUMNS.get(),
                YardSiteConfig.SITE_EPIC_SANDBOX_COLUMNS.get());
        double step = (2.0 * radius) / (columns * HEIGHT_STRIDE - 1);
        // 竖向比例：史诗地形的大沙盘走 1:1 —— 沙盘地面宽 2 个模型单位 = 2×radius 格，
        // 所以 1 个模型单位 = radius 格；RELIEF 个模型单位高就该铺 radius × RELIEF 格方块。
        float reliefSpan = 0.0F;
        float reliefScale = 1.0F;
        if (epic) {
            reliefScale = (float) YardSiteConfig.SITE_EPIC_RELIEF.get();
            reliefSpan = SiteTerrainRenderer.RELIEF * radius / Math.max(0.1F, reliefScale);
        }
        this.view = new View(spawnGuess.getX(), spawnGuess.getZ(), radius, columns, step,
                generator.getSeaLevel(), minY, maxY, reliefSpan);

        this.threads = forceThreads > 0 ? Math.max(1, forceThreads) : SiteThreadBudget.resolve();
        this.pool = Executors.newFixedThreadPool(threads, runnable -> {
            Thread thread = new Thread(runnable, "yard-site-sample");
            thread.setDaemon(true);
            thread.setPriority(threadPriority);
            return thread;
        });
        this.pump = new Thread(this::pumpLoop, "yard-site-pump");
        this.pump.setDaemon(true);
        this.pump.setPriority(Math.max(Thread.MIN_PRIORITY, threadPriority));
        this.pump.start();
        YardSiteLog.debug("选址图采样线程：" + threads + SiteThreadBudget.describe(threads)
                + "，柱子 " + columns + "×" + columns + " 根、群系细格 " + (columns * HEIGHT_STRIDE) + "×"
                + (columns * HEIGHT_STRIDE) + "（圆形窗口、可拖动，一根柱子约盖 "
                + Math.round(step * HEIGHT_STRIDE) + " 格方块；竖向 "
                + (reliefSpan <= 1.0F ? "固定 300 格"
                        : Math.round(reliefSpan) + " 格、竖向夸张 ×"
                        + String.format(java.util.Locale.ROOT, "%.2f", reliefScale))
                + "铺满高度）");
    }

    /** 采样还没跑完也能拿到的活数据；界面拿它边算边画。 */
    public View view() {
        return view;
    }

    /**
     * 扫一遍结构候选位置。和地形采样共用同一份生成器/预览群系/种子。
     *
     * <p>扫的是<b>当前窗口中心</b>周围的区域；窗口拖远之后界面会再叫一次
     * （见 {@code YardSiteScreen#maybeRescanStructures}），村庄标记不会因为换了地方就不见了。
     */
    public List<SiteStructureMarker> scanStructures(BooleanSupplier cancelled) {
        return scanStructures(cancelled, marker -> { });
    }

    /** 边扫边报（界面拿来「扫到一个就画一个」，村庄不必等整张图采完）。 */
    public List<SiteStructureMarker> scanStructures(
            BooleanSupplier cancelled,
            java.util.function.Consumer<SiteStructureMarker> onMarker) {
        // 多扫一圈：窗口能拖、外缘还要有村庄候选
        int scanRadius = view.radius + 1024;
        return new dev.yard.site.worldgen.SiteStructureScanner(biomeSource, randomState,
                registries, seed, generator.getSeaLevel(),
                view.centerX, view.centerZ, scanRadius).scan(cancelled, onMarker);
    }

    /**
     * 把当前窗口采完（阻塞）。窗口之后还会随拖动变化，所以这之后 pump 仍在后台待命。
     */
    public void build(BooleanSupplier cancelled) {
        this.cancelled = cancelled;
        long started = System.currentTimeMillis();
        while (!closed) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                throw new IllegalStateException("已取消");
            }
            if (view.full()) break;
            synchronized (pumpSignal) {
                try {
                    pumpSignal.wait(40L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("采样被中断", e);
                }
            }
        }
        long ms = System.currentTimeMillis() - started;
        YardSiteLog.debug("选址图中心向外采样：" + ms + " ms（"
                + throughput(view.totalCells, ms) + " 点/秒）；高度查询 " + probe.heightCalls() + " 次（平均 "
                + String.format(java.util.Locale.ROOT, "%.1f",
                probe.windowCells() / (double) Math.max(1, view.totalCells))
                + " 格窗口/点" + probeNote() + "）；窗口 " + view.filled.get() + "/" + view.totalCells
                + " 柱，群系 " + palette.size() + " 种");
        if (this.cancelled != null && this.cancelled.getAsBoolean()) {
            throw new IllegalStateException("已取消");
        }
    }

    /** 日志尾巴：当前扫描路径和探针用量（退不了就说明这版仍走整带扫描）。 */
    private String probeNote() {
        if (!probe.probeEnabled()) return "，老路（无密度扫描）";
        String note = "，" + probe.scannerName() + " " + probe.probeCalls() + " 次求值（"
                + probe.probeFallbacks() + " 列退回整带）";
        if (probe.sweepColumns() > 0) {
            note += "，空带续探 " + probe.sweepColumns() + " 列/"
                    + String.format(java.util.Locale.ROOT, "%.1f",
                    probe.sweepProbes() / (double) probe.sweepColumns()) + " 探次";
        }
        return note;
    }

    private long throughput(int points, long ms) {
        return points * 1000L / Math.max(1L, ms);
    }

    // ── 后台调度 ────────────────────────────────────────────────────────

    /**
     * 窗口里缺哪根柱子就采哪根。窗口一挪（{@link View#epoch} 变），在飞的结果只进缓存、
     * 不再往窗口里塞，下一轮直接按新窗口从中心往外采 —— 拖动优先。
     */
    private void pumpLoop() {
        // 在飞的任务多给一些：一轮只放 threads×2 个的话，调度器自己就成了瓶颈。
        int maxInFlight = Math.max(8, threads * 6);
        while (!closed) {
            View v = view;
            int ox = v.originColX;
            int oz = v.originColZ;
            int epoch = v.epoch;
            if (epoch != lastEpoch) {
                // 窗口变了：<b>扫一次</b>生成待办列表，之后从列表领活。
                // 以前是每 1~4 ms 从 cursor 扫一遍 1.6 万格找缺的（已就绪的也要读一遍），
                // 首屏和拖动时白烧掉一个核的算力（作者 2026-11-27 报的「加载变卡」）。
                lastEpoch = epoch;
                rebuildTodo(ox, oz);
            }
            boolean submitted = false;
            while (!closed && inFlight.get() < maxInFlight) {
                int k = todoCursor.getAndIncrement();
                if (k >= todoLen) break;
                int index = todo[k];
                if (v.cells.get(index) != null) continue;
                int ci = index % v.columns;
                int cj = index / v.columns;
                int wcX = ox + ci;
                int wcZ = oz + cj;
                Cell hit = cache.get(key(wcX, wcZ));
                if (hit != null) {
                    v.place(index, hit, ox, oz);
                    continue;
                }
                if (cache.size() > CACHE_LIMIT) {
                    cache.clear();
                    heights.clear();
                }
                inFlight.incrementAndGet();
                submitted = true;
                final int slot = index;
                final int fx = wcX;
                final int fz = wcZ;
                final int fox = ox;
                final int foz = oz;
                try {
                    pool.submit(() -> {
                        try {
                            Cell cell = cache.get(key(fx, fz));
                            if (cell == null) {
                                cell = sampleCell(fx, fz);
                                cache.put(key(fx, fz), cell);
                            }
                            v.place(slot, cell, fox, foz);
                        } catch (Throwable t) {
                            if (!closed) YardSiteLog.warn("大沙盘采样失败（" + fx + "," + fz + "）：" + t);
                        } finally {
                            inFlight.decrementAndGet();
                            synchronized (pumpSignal) {
                                pumpSignal.notifyAll();
                            }
                        }
                    });
                } catch (RuntimeException rejected) {
                    // 采样器正在关闭：把在飞的计数还回去，交给 close 收尾
                    inFlight.decrementAndGet();
                    return;
                }
            }
            synchronized (pumpSignal) {
                try {
                    // 提交过就只小睡一下：worker 完成会 notify，超时只是「通知丢了」的兜底。
                    pumpSignal.wait(submitted ? 1L : PUMP_IDLE_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * 按「离中心由近到远」把还缺的槽位收进待办列表。
     *
     * <p>只在窗口搬动（{@link View#epoch} 变）时做一次 —— 静止和拖动中都不用再扫全表。
     */
    private void rebuildTodo(int ox, int oz) {
        int[] order = view.order;
        if (todo.length < order.length) todo = new int[order.length];
        int n = 0;
        for (int k = 0; k < order.length; k++) {
            int index = order[k];
            if (view.cells.get(index) != null) continue;
            todo[n++] = index;
        }
        todoLen = n;
        todoCursor.set(0);
        // 顺带把「世界柱坐标」快照记下来：worker 领活时窗口可能又搬了，
        // place 会按 origin 校验，不匹配就只进缓存。
        todoOriginX = ox;
        todoOriginZ = oz;
    }

    private static long key(int wcX, int wcZ) {
        return ((long) wcX << 32) | (wcZ & 0xFFFFFFFFL);
    }

    // ── 采样 ────────────────────────────────────────────────────────────

    /**
     * 采一根柱子：地表高度（含 4 邻居，给坡度光照用）+ 4 个细格的群系。
     *
     * <p>高度点先问群系：真水（海/海岸带内的河）直接记海平面，省下最贵的高度扫描；
     * 干河、内陆河床这类「群系是水但地形高出海平面」的列真扫一次，画出来才是山谷。
     */
    private Cell sampleCell(int wcX, int wcZ) {
        int cx = (int) Math.round(view.columnCenterX(wcX));
        int cz = (int) Math.round(view.columnCenterZ(wcZ));
        int surface = heightAt(wcX, wcZ);
        int left = heightAt(wcX - 1, wcZ);
        int right = heightAt(wcX + 1, wcZ);
        int up = heightAt(wcX, wcZ - 1);
        int down = heightAt(wcX, wcZ + 1);
        double slopeX = (right - left) / (2.0 * view.colBlocks);
        double slopeZ = (down - up) / (2.0 * view.colBlocks);
        double light = Mth.clamp(1.0 - (slopeX * 0.55 + slopeZ * 0.55), LIGHT_MIN, 1.30);
        int sampleY = Mth.clamp(surface - 1, view.minY, view.maxY - 1);
        boolean wet = surface <= view.seaLevel;
        double blockLight = wet ? 1.0 + (light - 1.0) * 0.35 : light;
        Cell cell = new Cell(surface, encodeLight(blockLight), wcX, wcZ, stampSeq.incrementAndGet());
        Holder<Biome> center = null;
        for (int dj = 0; dj < HEIGHT_STRIDE; dj++) {
            for (int di = 0; di < HEIGHT_STRIDE; di++) {
                int bx = cx + (int) Math.round((di - 0.5) * view.step);
                int bz = cz + (int) Math.round((dj - 0.5) * view.step);
                Holder<Biome> holder = biomeAtWorld(bx, bz, sampleY);
                if (center == null) {
                    center = holder;
                } else if (surface > view.seaLevel
                        && BiomePalette.isWaterBiome(holder)
                        && !BiomePalette.isWaterBiome(center)) {
                    // 坡上的裙边格：拿柱中心那列的群系（见旧 paintBlock 的说明）
                    holder = center;
                }
                ResourceLocation id = BiomePalette.idOf(holder);
                cell.biomeIndex[dj * HEIGHT_STRIDE + di] = palette.indexOf(id, holder);
            }
        }
        return cell;
    }

    /** 一根世界柱的地表高度（带缓存；水域免采样）。 */
    private int heightAt(int wcX, int wcZ) {
        long k = key(wcX, wcZ);
        Integer cached = heights.get(k);
        if (cached != null) return cached;
        int x = (int) Math.round(view.columnCenterX(wcX));
        int z = (int) Math.round(view.columnCenterZ(wcZ));
        boolean water = BiomePalette.isWaterBiome(biomeAtWorld(x, z, view.seaLevel + 1));
        int height;
        if (water && !likelyAboveSea(x, z)) {
            height = view.seaLevel;
        } else {
            height = baseHeight(x, z, trendHint(wcX, wcZ));
            if (water && height <= view.seaLevel) height = view.seaLevel;
        }
        heights.put(k, height);
        return height;
    }

    /** 这列水群系的地形多半其实高出海平面吗？问大陆性（一次气候采样，几微秒）。 */
    private boolean likelyAboveSea(int blockX, int blockZ) {
        return waterColumnLikelyAboveSea(climateSampler, view.seaLevel, blockX, blockZ);
    }

    /**
     * 水群系列的地形多半其实高出海平面吗？大沙盘和区块精读共用（两层对同一列的判定必须一致，
     * 不然切层过渡时同一块地一会儿是平水一会儿是山谷）。
     */
    static boolean waterColumnLikelyAboveSea(Climate.Sampler sampler, int seaLevel, int blockX, int blockZ) {
        Climate.TargetPoint climate = sampler.sample(QuartPos.fromBlock(blockX),
                QuartPos.fromBlock(seaLevel + 1), QuartPos.fromBlock(blockZ));
        return climate.continentalness() > INLAND_CONTINENTALNESS;
    }

    /** 高度采样起点提示：只看已经采到的邻居（和旧版同一套趋势估算）。 */
    private int trendHint(int wcX, int wcZ) {
        int west = known(heightOrUnset(wcX - 1, wcZ));
        int east = known(heightOrUnset(wcX + 1, wcZ));
        int north = known(heightOrUnset(wcX, wcZ - 1));
        int south = known(heightOrUnset(wcX, wcZ + 1));
        return SurfaceTrend.predict(west, east, north, south,
                wcX - view.centerColX, wcZ - view.centerColZ);
    }

    private int heightOrUnset(int wcX, int wcZ) {
        Integer v = heights.get(key(wcX, wcZ));
        return v == null ? UNSET : v;
    }

    private static int known(int height) {
        return height == UNSET ? SurfaceTrend.NO_HINT : height;
    }

    /** 坡度光照 → 一个字节（存进 {@link Cell#light}）。 */
    private static int encodeLight(double light) {
        double t = Math.max(0.0, Math.min(1.0, (light - LIGHT_MIN) / LIGHT_RANGE));
        return (int) Math.round(t * 255.0) << 24;
    }

    static double decodeLight(int packed) {
        return LIGHT_MIN + ((packed >>> 24) & 0xFF) / 255.0 * LIGHT_RANGE;
    }

    private Holder<Biome> biomeAtWorld(int x, int z, int y) {
        int sampleY = Mth.clamp(y, view.minY, view.maxY - 1);
        return biomeSource.getNoiseBiome(
                QuartPos.fromBlock(x), QuartPos.fromBlock(sampleY), QuartPos.fromBlock(z), climateSampler);
    }

    /** 高度取点：{@link SurfaceProbe} 从 {@code hintY} 估出来的上沿开始往下扫。 */
    private int baseHeight(int blockX, int blockZ, int hintY) {
        return probe.surfaceAt(blockX, blockZ, hintY);
    }

    /** 高度查询成本拆解（debug）：同一列分别用 1 格和全高窗口各测 20 次。 */
    void debugHeightCostBreakdown() {
        if (!YardSiteLog.debugEnabled()) return;
        try {
            int x = view.centerX;
            int z = view.centerZ;
            LevelHeightAccessor oneCell = LevelHeightAccessor.create(view.minY, 8);
            LevelHeightAccessor full = LevelHeightAccessor.create(view.minY, view.maxY - view.minY);
            for (int i = 0; i < 5; i++) {
                generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, oneCell, randomState);
                generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, full, randomState);
            }
            long one = 0L;
            long all = 0L;
            for (int i = 0; i < 20; i++) {
                long t0 = System.nanoTime();
                generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, oneCell, randomState);
                one += System.nanoTime() - t0;
            }
            for (int i = 0; i < 20; i++) {
                long t0 = System.nanoTime();
                generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, full, randomState);
                all += System.nanoTime() - t0;
            }
            long oneAvg = one / 20;
            long allAvg = all / 20;
            YardSiteLog.debug("高度成本拆解：1 格窗口 " + oneAvg / 1000 + " µs/次，全高 "
                    + allAvg / 1000 + " µs/次（差额 " + (allAvg - oneAvg) / 1000
                    + " µs ≈ 每格成本 × 格数差）—— 固定开销占比越大，批量列评估的收益越大");
        } catch (Throwable broken) {
            YardSiteLog.debug("高度成本拆解失败：" + broken);
        }
    }

    @Override
    public void close() {
        closed = true;
        synchronized (pumpSignal) {
            pumpSignal.notifyAll();
        }
        pool.shutdownNow();
        pump.interrupt();
    }
}
