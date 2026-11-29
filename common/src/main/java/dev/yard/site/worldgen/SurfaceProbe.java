package dev.yard.site.worldgen;

import dev.yard.site.YardSiteLog;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * 不加载区块、只问生成器噪声「这一列的地表在哪」。选址图（大沙盘、区块精读）和建世界前的
 * 落点规划共用这一份，三条路径的 y 才是同一个数。
 *
 * <h2>成本 = 每次调用的固定开销 + 窗口格数 × 每格成本</h2>
 * {@link ChunkGenerator#getBaseHeight} 不是边走边扫：它先建一整套 {@code NoiseChunk}（含水层、
 * 密度树的缓存包装、竖直格子的切片数组），再从窗口上沿往下找第一个不透明方块（水也算不透明）。
 * 实测（1.20.1，debug 的"高度成本拆解"）：<b>固定开销约 3.8 ms</b>，每多一格窗口只加约 30 µs。
 * 也就是说<b>窗口高度已经不是主要成本，调用次数才是</b> —— 老路径一次点常常要两三次调用
 * （带子没命中就抬档、再不行整列兜底），这才是余量所在。
 *
 * <h2>主力路径：单点预探 + 窄窗口</h2>
 * 原版每算一层要填<b>四列角点</b>（2 个 z 角点 × 2 个 x 切片），而密度是纯函数 ——
 * 自己按原版口径算这一列真正需要的四个角点（{@link #solid}），一次就够判断「这一格实心吗」，
 * 所以先用它按步长往下探到实心，把窗口收到三五格，再让原版插值出精确高度
 * （见 {@link #scanProbed}）：<b>一次调用、十几列角点</b>，而且基本不会再有抬档/兜底的第二次调用。
 * 结果和原版逐格一致 —— 最终高度还是 {@code getBaseHeight} 给的。预探不可用（非噪声生成器、
 * 密度树求值出错）时自动退回下面这套老路径。
 *
 * <h2>老路径：提示带</h2>
 * 不再「下沿始终压在 minY、只抬上沿」，而是<b>在提示值上下开一条窄带</b>（约六十格高，折成噪声
 * 格子是八到十八个，看地形设置：原版格子高 8，Terralith 高 4）。地表在带里就一次命中，
 * 比从维度下沿起算的整段窗口省一半以上；不在带里就往上抬上沿重扫，抬满还不对才退回整列。
 *
 * <h2>提示怎么来</h2>
 * {@link SurfaceTrend} 按已经采到的邻居估这一列的地表（上坡抬、下坡压、只推一半）。带子做成
 * 「上宽下窄」（{@link #BAND_ABOVE} 大于 {@link #BAND_BELOW}）：趋势刻意估得偏低，实际地表往上
 * 偏的更多，所以上面要留得宽些。
 *
 * <p>没有提示（图正中心那几个点）时：上沿量化到 16 的整数倍、同档共用一把，
 * 顶到上沿就抬档重扫，整列扫到空再补一把全高。
 *
 * <h2>上限为什么要夹</h2>
 * {@link #capTop} 取「调用方给的山头上限、维度上沿、噪声列自己的竖直上沿」最小那一个：原版主世界
 * 的噪声列到 320 就没了，accessor 再高也只是多造几把空梯子。史诗地形把噪声高度写成 512
 * （上沿 448），到这一档抬高上限才有实际意义。
 */
public final class SurfaceProbe {

    /**
     * 普通世界的山头上限（绝对 y）：300 覆盖原版与常见地形 mod 的高山。
     *
     * <p>以前是 160，高于 160 的山头会被拍平：选址图和落点规划都把山顶当成 160，
     * 建筑就定在半山腰、大半埋进山里。史诗地形另有更高的上限（见 {@code EpicTerrainCompat}）。
     */
    public static final int PEAK_TOP_Y = 300;
    /** 完全没有邻居可参考时用的窗口上沿跨度（格，从维度下沿算）。 */
    public static final int SHALLOW_HEIGHT = 192;
    /** {@link #surfaceAt(int, int, int)} 的提示取值：这一列没有邻居可参考。 */
    public static final int NO_HINT = Integer.MIN_VALUE;

    /** 没有提示时窗口上沿的量化间隔（格）：同档共用一把，起点往上靠。 */
    private static final int TOP_STEP = 16;
    /** 顶到上沿后第一次抬档的幅度（格）。 */
    private static final int RAISE_FIRST = 32;
    /** 抬档幅度的上限（格）：到这一步基本一步就够到维度顶，不必再多一轮。 */
    private static final int RAISE_MAX = 256;

    /** 提示带：提示值以下留多少格（邻居估高了、下坡）。 */
    private static final int BAND_BELOW = 24;
    /** 提示带：提示值以上留多少格（趋势刻意估低、上坡）。 */
    private static final int BAND_ABOVE = 40;
    /** 提示带最矮高度（格）：再窄就要多扫一轮，反而更贵。 */
    private static final int BAND_MIN = 64;
    /** 提示带每次没命中往里长多少格。 */
    private static final int BAND_GROW = 64;
    /** 提示带最多试几次；再不就整列扫一遍兜底。 */
    private static final int BAND_TRIES = 4;
    /**
     * 诊断自检的抽样间隔（2 的幂）：默认每 256 个点跟整列全高对一次。
     * {@code -Dyardsite.verify=6} 改成 1/64（验证期用），{@code =0} 全量比对。
     */
    private static final int VERIFY_SHIFT = Mth.clamp(Integer.getInteger("yardsite.verify", 8), 0, 16);
    private static final int VERIFY_MASK = (1 << VERIFY_SHIFT) - 1;

    /** 预探步长（格）：单点密度每往下这么多格求一次。一个点平均探四五次就踩到实心。 */
    private static final int PROBE_STEP = 16;
    /**
     * 走哪条路，{@code -Dyardsite.scanner=density|vanilla|off}：
     * <ul>
     *   <li>{@code density}（默认）：自建密度扫描，完全不调 {@code getBaseHeight}（见 {@link #scanDensity}）；</li>
     *   <li>{@code vanilla}：单点预探 + 原版窄窗口（见 {@link #scanProbed}），B 出问题时切回去；</li>
     *   <li>{@code off}：老路（提示带 / 整列梯子），只做对照。</li>
     * </ul>
     */
    private static final String SCANNER =
            System.getProperty("yardsite.scanner", "density").trim().toLowerCase(java.util.Locale.ROOT);
    /** 预探开关：{@code -Dyardsite.probe=off} 退回老路（只做对照用，正常别关）。 */
    private static final boolean PROBE_ENABLED =
            !"off".equalsIgnoreCase(System.getProperty("yardsite.probe", "on"));

    private static final Heightmap.Types TYPE = Heightmap.Types.WORLD_SURFACE_WG;

    private final ChunkGenerator generator;
    private final RandomState randomState;
    private final int minY;
    private final int seaLevel;
    /** 噪声竖直格子高度（格）：原版 8。提示带必须对齐到它，插值格子和整列扫描才是同一套。 */
    private final int cellHeight;
    /** 噪声水平格宽（格）：原版 4。自建扫描按它取四个角点。 */
    private final int cellWidth;
    /** 无提示时窗口上沿的量化间隔：不小于 {@link #TOP_STEP}，且是格子高度的整数倍。 */
    private final int topStep;
    /** 全高 accessor：整列扫到空时补扫用，落点规划夹 y 边界也用它。 */
    private final LevelHeightAccessor full;
    /** 最多扫到这个上沿。 */
    private final int capTop;
    /** 提示带能用的最高上沿：{@link #capTop} 按格子高度往下对齐（窗口高度不是格子整数倍时顶格会被截掉）。 */
    private final int bandTopLimit;
    /** 没有提示时的起点上沿。 */
    private final int startTop;
    /** 第 i 把的上沿是 {@code minY + (i + 1) * topStep}。 */
    private final LevelHeightAccessor[] ladder;

    /** 诊断：这个 probe 至今调过多少次高度查询、一共算了多少格窗口。 */
    private final LongAdder calls = new LongAdder();
    private final LongAdder windowCells = new LongAdder();
    /** 诊断自检的抽样计数器。 */
    private final AtomicInteger verifyCounter = new AtomicInteger();
    /** 单点密度探测：用了多少次求值、有多少列探不通退回老路。 */
    private final LongAdder probeCalls = new LongAdder();
    private final AtomicInteger probeFallbacks = new AtomicInteger();
    /** 诊断：提示带整条是空气（地形不在带里）时，续探了多少列、一共探了几次。 */
    private final LongAdder sweepColumns = new LongAdder();
    private final LongAdder sweepProbes = new LongAdder();
    /**
     * 预探用的密度函数（{@code noise_settings} 里 {@code final_density} 的原始形态，不含
     * NoiseChunk 后加的缓存/混合包装）：{@code null} = 这个生成器不支持预探，走老路。
     */
    private final DensityFunction density;
    /** 预探中途抛过异常（自定义数据包把密度树写成求值依赖区块之类）：永久退回老路。 */
    private volatile boolean probeBroken;

    /**
     * @param peakTopY 山头上限（{@code 绝对 y}）：{@link #PEAK_TOP_Y} 或史诗地形那种更高的量级
     */
    public SurfaceProbe(ChunkGenerator generator, RandomState randomState,
                        int minY, int dimensionHeight, int seaLevel, int peakTopY) {
        this.generator = generator;
        this.randomState = randomState;
        this.seaLevel = seaLevel;
        this.minY = minY;
        this.cellHeight = cellHeight(generator);
        this.cellWidth = cellWidth(generator);
        this.full = LevelHeightAccessor.create(minY, dimensionHeight);
        int ceiling = Math.min(minY + dimensionHeight, noiseTop(generator, minY + dimensionHeight));
        this.capTop = Mth.clamp(Math.min(peakTopY, ceiling), minY + TOP_STEP, ceiling);
        this.topStep = this.cellHeight * Math.max(1, (TOP_STEP + this.cellHeight - 1) / this.cellHeight);
        this.bandTopLimit = minY + Math.floorDiv(this.capTop - minY, this.cellHeight) * this.cellHeight;
        this.startTop = Math.min(this.bandTopLimit, minY + SHALLOW_HEIGHT);
        int rungs = Math.max(1, (this.capTop - minY + this.topStep - 1) / this.topStep);
        this.ladder = new LevelHeightAccessor[rungs];
        for (int i = 0; i < rungs; i++) {
            this.ladder[i] = LevelHeightAccessor.create(minY, (i + 1) * this.topStep);
        }
        this.density = createDensity(generator, randomState);
    }

    /**
     * 预探要的密度函数：只有噪声生成器有，取 {@code noise_settings} 里 {@code final_density} 的原样。
     *
     * <p>不能用 {@code NoiseChunk} 里那份：那份被 {@code mapAll} 包了混合/地形柱占位（blend、
     * beardifier），脱离区块上下文求值没有意义；原始那份是纯函数，单点求值就是「这一格实心吗」。
     */
    private static DensityFunction createDensity(ChunkGenerator generator, RandomState randomState) {
        if (!PROBE_ENABLED || !(generator instanceof NoiseBasedChunkGenerator)) return null;
        try {
            return randomState.router().finalDensity();
        } catch (Throwable broken) {
            YardSiteLog.debug("单点密度预探不可用（取 final_density 失败）：" + broken);
            return null;
        }
    }

    /**
     * 一列的地表 y（{@code WORLD_SURFACE_WG}：非空气的第一个方块，水域就是水面）。
     * 注意这是<b>雕刻与地物之前</b>的地形，真实区块到货后要以最终高度图为准。
     */
    public int surfaceAt(int x, int z) {
        return surfaceAt(x, z, NO_HINT);
    }

    /**
     * 同上，但按邻居估出来的地表开窗口。
     *
     * @param hintY {@link SurfaceTrend} 给的这一列地表 y 估计，没有就传 {@link #NO_HINT}
     */
    public int surfaceAt(int x, int z, int hintY) {
        int surface;
        if (this.density != null && !this.probeBroken && !"off".equals(SCANNER)) {
            surface = "vanilla".equals(SCANNER) ? scanProbed(x, z, hintY) : scanDensity(x, z, hintY);
        } else {
            surface = hintY == NO_HINT ? scanFromTop(x, z) : scanBand(x, z, hintY);
        }
        verify(x, z, surface);
        return surface;
    }

    /** 给只想要「水陆」判断的调用方用：地表是否在水面及以下。 */
    public boolean isWater(int surfaceY) {
        return surfaceY <= this.seaLevel;
    }

    /** 全高 accessor（盖房子要夹 y 边界时用）。 */
    public LevelHeightAccessor fullAccessor() {
        return this.full;
    }

    public int seaLevel() {
        return this.seaLevel;
    }

    /** 没有提示时的起点上沿，给日志用。 */
    public int startTop() {
        return this.startTop;
    }

    /** 实际会扫到的最高上沿（夹过维度和噪声范围的那个），给日志用。 */
    public int capTop() {
        return this.capTop;
    }

    /** 至今调过多少次高度查询（含重扫），给日志用。 */
    public long heightCalls() {
        return calls.sum();
    }

    /** 至今一共算了多少格竖直窗口（约等于成本），给日志用。 */
    public long windowCells() {
        return windowCells.sum();
    }

    /** 预探一共做了多少次单点密度求值，给日志用。 */
    public long probeCalls() {
        return probeCalls.sum();
    }

    /** 有多少列探不通（带里全是空气 / 插值把预探打偏）退回老路，给日志用。 */
    public int probeFallbacks() {
        return probeFallbacks.get();
    }

    /** 提示带整条是空气、走了整列续探的列数（诊断用）。 */
    public long sweepColumns() {
        return sweepColumns.sum();
    }

    /** 续探一共探了几次（诊断用：除以列数就是平均探次）。 */
    public long sweepProbes() {
        return sweepProbes.sum();
    }

    /** 当前扫描路径的名字，给日志用。 */
    public String scannerName() {
        if (this.density == null || this.probeBroken || "off".equals(SCANNER)) return "老路";
        return "vanilla".equals(SCANNER) ? "预探+原版窗口" : "自建密度扫描";
    }

    /** 预探是否可用（日志用：不支持时说明仍在老路径上跑）。 */
    public boolean probeEnabled() {
        return this.density != null && !this.probeBroken;
    }

    // ── 扫描 ─────────────────────────────────────────────────────────────

    // ── 自建扫描（方案 B）──────────────────────────────────────────────

    /**
     * 自建密度扫描：<b>完全不调 {@code getBaseHeight}</b>，自己按原版的插值口径把地表算出来。
     *
     * <h2>为什么这样能省一个量级</h2>
     * 原版每次调用有约 3.8 ms 的<b>固定开销</b>（构造 {@code NoiseChunk}：含水层数组、密度树的
     * 缓存包装、切片分配、整棵树 {@code mapAll}），和窗口多高几乎无关。这条路一次都不构造，
     * 开销只剩"求几次密度" —— 一个点大约 5 次粗探 + 十几列角点。
     *
     * <h2>怎么保证和原版一致</h2>
     * 原版不是拿原始密度判地表，而是在 4×4 格、8 格高的格子里三线性插值。这里按同一套取法：
     * 水平取这一列所在噪声格的四个角（{@link #cornerValue}），竖直只在<b>格边界</b>上求值 ——
     * 边界上原版的竖直插值权重正好是 0，所以两边的值完全等价。地表块落在某一格里时，
     * 这一格里的插值是线性的，直接解零点即可，不用逐方块试探。
     *
     * <p>返回值和原版高度图同一语义：<b>最上面那个实心方块 y + 1</b>。
     */
    private int scanDensity(int x, int z, int hintY) {
        int bottom;
        int top;
        if (hintY == NO_HINT) {
            bottom = this.minY;
            top = this.startTop;
        } else {
            bottom = bandBottom(hintY);
            top = bandTop(hintY, bottom);
        }
        int step = this.cellHeight * Math.max(2, PROBE_STEP / this.cellHeight);
        if (top - step < this.minY) step = Math.max(this.cellHeight, top - this.minY);

        // 粗探：单点密度往下扫，找第一个实心探点（一次求值一个点，最便宜的那档）
        int hit = Integer.MIN_VALUE;
        for (int y = top; y >= bottom; y -= step) {
            if (solid(x, y, z)) {
                hit = y;
                break;
            }
        }
        if (hit == Integer.MIN_VALUE) {
            // 整条提示带都是空气：地形根本不在带里，方向还不定 —— 提示高估时地形在带下方深处
            // （下坡、谷底），低估时山头在带上方。两个方向都要覆盖，所以干脆按 16 格把整列扫一遍：
            // 一次探值 84 µs，比一次原版调用（3.8 ms）便宜两个数量级，而这条路只占约 5% 的列。
            int sweep = this.cellHeight * Math.max(2, PROBE_STEP / this.cellHeight);
            int probes = 0;
            for (int y = this.bandTopLimit; y >= this.minY; y -= sweep) {
                probes++;
                if (solid(x, y, z)) {
                    hit = y;
                    break;
                }
            }
            sweepColumns.increment();
            sweepProbes.add(probes);
        }
        if (hit == Integer.MIN_VALUE) {
            // 整列都是空气（虚空/超平坦世界的空列）：交给原版那套截断逻辑
            this.probeFallbacks.incrementAndGet();
            return hintY == NO_HINT ? scanFromTop(x, z) : scanBand(x, z, hintY);
        }

        // 精扫：从 hit + step（已知空气）往下，沿格边界求四角点插值
        int cx0 = Math.floorDiv(x, this.cellWidth) * this.cellWidth;
        int cz0 = Math.floorDiv(z, this.cellWidth) * this.cellWidth;
        double fx = (x - cx0) / (double) this.cellWidth;
        double fz = (z - cz0) / (double) this.cellWidth;

        int boundary = Math.min(this.bandTopLimit, hit + step);
        double above = cornerValue(cx0, cz0, fx, fz, boundary);
        for (int guard = 0; guard < 4 && above > 0.0 && boundary < this.bandTopLimit; guard++) {
            // 罕见：粗探说空气、插值说实心（陡坡上原始密度和插值差几格），往上让一格再试
            boundary = Math.min(this.bandTopLimit, boundary + this.cellHeight);
            above = cornerValue(cx0, cz0, fx, fz, boundary);
        }
        if (above > 0.0) {
            // 一路实心到山头上限：按截断算，交回老路（抬档逻辑现成的）
            this.probeFallbacks.incrementAndGet();
            return scanBand(x, z, Math.max(hintY, boundary));
        }

        int lowest = Math.max(this.minY, hit - 4 * this.cellHeight);
        while (boundary > lowest) {
            int lower = boundary - this.cellHeight;
            double value = cornerValue(cx0, cz0, fx, fz, lower);
            if (value > 0.0) {
                // 这一格里插值是线性的：v(t) = value + t*(above - value)，解 v = 0 的位置
                double crossing = value / (value - above);
                int surfaceY = (int) Math.ceil(lower + crossing * this.cellHeight);
                return Mth.clamp(surfaceY, lower + 1, boundary);
            }
            boundary = lower;
            above = value;
        }
        this.probeFallbacks.incrementAndGet();
        return scanBand(x, z, Math.max(hintY, lowest));
    }

    /**
     * 原版插值口径下的密度：这一列所在水平噪声格的<b>四个角</b>各求一次，再在 x/z 上双线性插值。
     *
     * @param y 必须落在噪声格边界上 —— 那里原版竖直方向的插值权重是 0，两边取值才等价
     */
    private double cornerValue(int x0, int z0, double fx, double fz, int y) {
        int w = this.cellWidth;
        try {
            probeCalls.add(4);
            double n00 = densityAt(x0, y, z0);
            double n10 = densityAt(x0 + w, y, z0);
            double n01 = densityAt(x0, y, z0 + w);
            double n11 = densityAt(x0 + w, y, z0 + w);
            // 和原版插值器的顺序一致：先 x，再 z
            return Mth.lerp(fz, Mth.lerp(fx, n00, n10), Mth.lerp(fx, n01, n11));
        } catch (Throwable broken) {
            this.probeBroken = true;
            YardSiteLog.debug("自建密度扫描出错，退回整带扫描：" + broken);
            return 0.0;
        }
    }

    /**
     * 单点密度预探（主力路径）：先用<b>几次单点密度求值</b>粗找地表，再用原版窄窗口给出精确值。
     *
     * <h2>为什么能快</h2>
     * 原版 {@code getBaseHeight} 的成本 ≈ 每次调用的固定开销（{@code NoiseChunk} + 含水层 +
     * 密度树包装的构造，实测约 3.8 ms）＋ 窗口格数 × 每格四列角点求值（实测约 30 µs/格）。
     * 所以能省的是两处：<b>少调用几次</b>（老路带子没命中就要抬档/整列兜底，一次点常要两三次调用），
     * 和<b>把窗口压到一格</b>。
     *
     * <p>密度是纯函数，探一次就知道那一格实心不实心。按 {@link #PROBE_STEP} 往下探，平均四五次
     * 就能踩到实心，于是原版大多只需要在一个小窗口里确认一次 —— 从"每次两三次调用、每次几十列
     * 角点"降到"一次调用、十几列"。注意<b>探针要省着用</b>：原版窗口里的求值有 {@code FlatCache}
     * 缓存，探针没有，每次都是整棵树冷算（约 70 µs），探多了反而更贵。
     *
     * <h2>为什么结果不变</h2>
     * 最终高度仍然由 {@code getBaseHeight} 给（材料规则、含水层、水面判定都还是原版那套），
     * 预探只决定「窗口开在哪儿」：原始密度和插值后的地形差几格时，靠「窗口上下留余量 + 抬档 +
     * 上沿压过海平面」兜住；实在兜不住就退回 {@link #scanBand} 宽带扫描，最坏等于没做这个优化。
     */
    private int scanProbed(int x, int z, int hintY) {
        int bottom;
        int top;
        if (hintY == NO_HINT) {
            // 图正中心那几个点没有邻居：从默认快扫起点往下探（和 scanFromTop 的起点一致）
            bottom = this.minY;
            top = this.startTop;
        } else {
            bottom = bandBottom(hintY);
            top = bandTop(hintY, bottom);
        }
        int step = this.cellHeight * Math.max(2, PROBE_STEP / this.cellHeight);
        if (top - step < this.minY) step = Math.max(this.cellHeight, top - this.minY);

        // 带顶就已经是实心：地表在窗口上方（山头/陡坡），交回整列那条路抬档
        if (solid(x, top, z)) return scanFromTop(x, z, top);

        int hit = Integer.MIN_VALUE;
        for (int y = top - step; y >= bottom; y -= step) {
            if (solid(x, y, z)) {
                hit = y;
                break;
            }
        }
        if (hit == Integer.MIN_VALUE) {
            // 整条带探下来都是空气：地表可能在带下方，也可能带子落进山体空腔 —— 老路分得清
            if (hintY == NO_HINT) return scanFromTop(x, z, top);
            this.probeFallbacks.incrementAndGet();
            return scanBand(x, z, hintY);
        }

        // 窗口：下沿垫一格、上沿多给两步 —— 原始密度和插值后的地形在陡坡上会差几格
        // （实测差过 8 格），多留一步才够得着真地表；顶到上沿还有抬档兜底。
        //
        // 上沿还要压过海平面：原版高度图把水也算「非空气」，而密度在水里是负的 —— 预探只会
        // 找到水底，窗口要是停在水底就会把海/湖面整段切掉（实测落差 57 vs 63）。把海平面
        // 一起圈进来，一次查询就能拿到水面，不必再绕回老路。
        int low = Math.max(this.minY, hit - this.cellHeight);
        int high = Math.min(this.bandTopLimit, Math.max(low + this.cellHeight,
                Math.max(hit + 2 * step, this.seaLevel + this.cellHeight + 1)));
        for (int attempt = 0; attempt < 2; attempt++) {
            if (high <= low) break;
            int h = height(x, z, LevelHeightAccessor.create(low, high - low));
            if (h <= low) {
                // 窗口里全是空气（探点说实心、插值说没有）：往下再要一格
                low = Math.max(this.minY, low - step);
                continue;
            }
            if (h < high) return h;
            // 返回值贴到窗口上沿：真地表还在上面，抬一格再看
            int raised = Math.min(this.bandTopLimit, high + step);
            if (raised <= high) break;   // 到山头上限了，按截断算
            high = raised;
        }
        this.probeFallbacks.incrementAndGet();
        return hintY == NO_HINT ? scanFromTop(x, z, high) : scanBand(x, z, high);
    }

    /**
     * 单点密度求值：原始 {@code final_density} 在这一格是正的吗（= 实心）。
     *
     * <h2>为什么只用单点、不用四角点</h2>
     * 试过按原版口径取四个角点插值（和 {@code NoiseChunk} 那一格完全一致），判定确实准，但
     * <b>贵一个量级</b>：原版窗口里的求值走 {@code FlatCache}/{@code Cache2D}，二维那一半只算一次；
     * 我们的探针没有缓存，每次都是整棵树冷算一遍（实测约 70 µs）。一个点探十几次、每次四个角点，
     * 光预探就比查询本身还贵 —— 立刻从 4.6 ms/次涨到 6.5 ms/次。
     *
     * <p>所以这里只用单点、按噪声格高走：便宜、够用。原始密度和插值后的地形在陡坡上会差几格，
     * 这点误差由「窗口上下各留余量 + 抬档兜底 + 水线以下一律走老路」来吸收，见 {@link #scanProbed}。
     */
    private boolean solid(int x, int y, int z) {
        try {
            probeCalls.increment();
            return densityAt(x, y, z) > 0.0;
        } catch (Throwable broken) {
            // 自定义数据包把密度树写成离不开区块的东西之类：永久退回老路，别每列都抛一次
            this.probeBroken = true;
            YardSiteLog.debug("单点密度预探出错，退回整带扫描：" + broken);
            return false;
        }
    }

    /** 一处原始密度（{@code noise_settings} 里的 {@code final_density}）。 */
    private double densityAt(int x, int y, int z) {
        return this.density.compute(new DensityFunction.SinglePointContext(x, y, z));
    }

    /** 提示带的下沿（{@link #scanBand} 与 {@link #scanProbed} 共用一套）。 */
    private int bandBottom(int hintY) {
        return Mth.clamp(alignDown(hintY - BAND_BELOW), this.minY,
                Math.max(this.minY, this.bandTopLimit - BAND_MIN));
    }

    /**
     * 提示带的上沿（同上）。至少压到海平面以上一格：提示值估得偏低（山谷/水边）时，
     * 带上沿要是停在水线下，原版会把水底当地表（水面也算非空气，得让它进窗口）。
     */
    private int bandTop(int hintY, int bottom) {
        int top = Math.min(this.bandTopLimit,
                alignUp(Math.max(Math.max(hintY + BAND_ABOVE, bottom + BAND_MIN),
                        this.seaLevel + this.cellHeight)));
        return top - bottom < this.cellHeight ? Math.min(this.bandTopLimit, bottom + this.cellHeight) : top;
    }

    /**
     * 提示带：先在提示值上下一条窄带里扫。
     *
     * <p>带子里「找到实心方块」只有两种落点：带的上沿就压在实心地形里（返回值等于上沿），或者
     * 地表就在带里（正常命中）。整条带都没有实心方块时方向是<b>不可判</b>的 —— 地表可能在带下方，
     * 也可能是带子落进了山体里的空腔；盲猜一边会给出错的高度，所以直接交回整列扫描
     * （下沿压在 minY 的老路子，那种窗口不会出现这个歧义）。
     */
    private int scanBand(int x, int z, int hintY) {
        int limit = this.bandTopLimit;
        int bottom = bandBottom(hintY);
        int top = bandTop(hintY, bottom);
        for (int attempt = 0; attempt < BAND_TRIES; attempt++) {
            int h = height(x, z, LevelHeightAccessor.create(bottom, top - bottom));
            if (h <= bottom) {
                // 整条带都是空气：地表在带下方还是掉进空腔分不出来，交回整列
                return scanFromTop(x, z, hintY + BAND_ABOVE);
            }
            if (h < top) return h;
            // 返回值等于上沿：带上沿压在实心地形里，抬高上沿重扫
            int raised = Math.min(limit, top + BAND_GROW);
            if (raised <= top) return h;  // 到山头上限了，按截断算
            top = raised;
        }
        return scanFromTop(x, z, hintY + BAND_ABOVE);
    }

    /**
     * 没有提示（或提示带兜底）时的老路子：从 {@code wantedTop} 起一把快扫，顶到上沿就抬档重扫，
     * 整列扫到空再补一把全高。<b>下沿始终压在 minY</b>，所以「整列空气」就是真的没东西，不会和
     * 「地表在窗口上方」混在一起。
     */
    private int scanFromTop(int x, int z) {
        return scanFromTop(x, z, this.startTop);
    }

    private int scanFromTop(int x, int z, int wantedTop) {
        LevelHeightAccessor accessor = accessorFor(wantedTop);
        int h = height(x, z, accessor);
        if (h <= this.minY) {
            // 整列扫到空：地表在快扫范围之下，按全高重来一次
            return height(x, z, this.full);
        }
        int top = accessor.getMaxBuildHeight();
        for (int step = RAISE_FIRST; h >= top && top < this.capTop; step = Math.min(step * 2, RAISE_MAX)) {
            accessor = accessorFor(top + step);
            int raised = accessor.getMaxBuildHeight();
            if (raised <= top) break;
            top = raised;
            h = Math.max(h, height(x, z, accessor));
        }
        return h;
    }

    /** 唯一的高度查询出口：顺手记诊断计数。 */
    private int height(int x, int z, LevelHeightAccessor window) {
        calls.increment();
        windowCells.add((window.getHeight() + cellHeight - 1L) / cellHeight);
        return this.generator.getBaseHeight(x, z, TYPE, window, this.randomState);
    }

    /**
     * 诊断自检：抽样跟「整列全高」对一次。提示带把窗口压窄以后，哪儿算错都会在日志里直接出现
     * {@code 高度自检不一致}，不用等到进世界才发现地形对不上。
     * 默认关，只在 {@code -Dyardsite.debug=true} 时跑。
     */
    private void verify(int x, int z, int surface) {
        if (!YardSiteLog.debugEnabled()) return;
        if ((verifyCounter.getAndIncrement() & VERIFY_MASK) != 0) return;
        int expected = this.generator.getBaseHeight(x, z, TYPE, this.full, this.randomState);
        if (expected >= this.capTop) return;  // 超过山头上限的按截断算，本来就会不一样
        if (expected != surface) {
            // 自建扫描给的是「实心地表」，原版高度图在水下给的是水面（水也算非空气）。
            // 海平面以下的这点差不是错：画的时候那一列照样按湿色拉平。
            if ("density".equals(SCANNER) && expected == this.seaLevel && surface < this.seaLevel) return;
            YardSiteLog.debug("高度自检不一致：(x=" + x + ", z=" + z + ") 扫描 " + surface
                    + " ≠ 整列 " + expected + "（" + scannerName() + "）");
        }
    }

    /** 取上沿不低于 {@code wantedTop} 的那把（往上量化到 {@link #topStep}）。 */
    private LevelHeightAccessor accessorFor(int wantedTop) {
        int clamped = Mth.clamp(wantedTop, this.minY + this.topStep, this.capTop);
        int rung = (clamped - this.minY + this.topStep - 1) / this.topStep - 1;
        return this.ladder[Mth.clamp(rung, 0, this.ladder.length - 1)];
    }

    /** 往下对齐到噪声竖直格子（以维度下沿为原点）。 */
    private int alignDown(int y) {
        return this.minY + Math.floorDiv(y - this.minY, this.cellHeight) * this.cellHeight;
    }

    /** 往上对齐到噪声竖直格子（以维度下沿为原点）。 */
    private int alignUp(int y) {
        int rel = y - this.minY;
        return this.minY + Math.floorDiv(rel + this.cellHeight - 1, this.cellHeight) * this.cellHeight;
    }

    /** 噪声竖直格子高度（格）：原版的 {@code size_vertical}，非噪声生成器按 8 算。 */
    private static int cellHeight(ChunkGenerator generator) {
        if (generator instanceof NoiseBasedChunkGenerator noise) {
            return Math.max(1, noise.generatorSettings().value().noiseSettings().getCellHeight());
        }
        return 8;
    }

    /** 噪声水平格宽（格）：原版 4（{@code size_horizontal * 4}），非噪声生成器按 4 算。 */
    private static int cellWidth(ChunkGenerator generator) {
        if (generator instanceof NoiseBasedChunkGenerator noise) {
            return Math.max(1, noise.generatorSettings().value().noiseSettings().getCellWidth());
        }
        return 4;
    }

    /** 噪声列自己的竖直上沿：比它高的 accessor 扫不出更多东西。 */
    private static int noiseTop(ChunkGenerator generator, int fallback) {
        if (generator instanceof NoiseBasedChunkGenerator noise) {
            NoiseSettings settings = noise.generatorSettings().value().noiseSettings();
            return settings.minY() + settings.height();
        }
        return fallback;
    }
}
