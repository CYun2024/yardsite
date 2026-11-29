package dev.yard.site.view;

import dev.yard.site.SandboxRevealStyle;
import dev.yard.site.platform.FastVertex;
import dev.yard.site.platform.Platform;
import dev.yard.site.platform.SiteVbo;
import dev.yard.site.platform.Vertices;
import dev.yard.site.YardSiteConfig;
import dev.yard.site.YardSiteLog;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.yard.site.api.BlueprintBox;
import dev.yard.site.api.SitePlan;
import dev.yard.site.structure.SurfaceMesh;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 {@link SiteField} 画成三维沙盘：每个格子一根<b>方的</b>柱子（形状不做平滑，台阶就是台阶），
 * 一格一色（不混合），四面墙只按朝向调亮度，所以从哪边看都是实体。大沙盘和区块精读共用这一个
 * 渲染器，区别只在字段：格子多大、一步多少方块。
 *
 * <h2>柱子宽度（{@link #setWidthScale}）</h2>
 * 横向（地图平面，含格子间距、底板、占地框）按同一倍数撑开，<b>高度不跟着撑</b>：
 * 所以柱子始终正好拼合（不会挤成一团），但相对高度变矮变敦实；调小则相反，沙盘收小、
 * 柱子相对更尖细。滚轮缩放是等比放大整张图，和这个旋钮是两回事。
 *
 * <h2>坐标</h2>
 * 模型空间：地面 [-1,1]²（x=地图向东、y=地图向南），高度轴 z 向上。屏幕位置自己算：
 * {@code 屏幕 = 中心 + 缩放·(旋转后的 x,y)}，深度按模型深度 [-1,1] 映射进平台标定的 GUI 深度带
 * （{@link ClientPlatform#guiDepthNearZ()} / {@link ClientPlatform#guiDepthFarZ()}），不跟屏幕缩放
 * 挂钩，免得放大后跑出可视范围被裁掉。
 *
 * <h2>遮挡</h2>
 * GUI 合批结束时 {@link GuiGraphics#flush()} 会关掉深度测试，所以先后顺序就是覆盖顺序：每帧把
 * 柱子按旋转后的深度<b>从远到近</b>排好再提交（计数排序，4096 个桶）。这批改写还要关掉深度写入
 * 和背面剔除，否则后画的字会被沙盘挡、单面条片的墙会被剔掉。
 *
 * <h2>动画</h2>
 * 两层：① 新地形的显形，由 {@code site.sandboxReveal} 二选一（互斥，不混用）——
 * {@code COLUMN} 逐根柱子淡入（到货即显形，从中心向外一根根升起来）、{@code BLOCK} 块加载
 * （凑齐一块整块淡入）；{@code site.instantReveal} 打开时两者都不做动画，采到哪一格就画满哪一格；
 * ② 大沙盘 ↔ 区块精读切换时，界面给两个字段各传一组<b>全局 alpha + 高度比例</b>，旧图淡出下沉、
 * 新图淡入长起来，再加一点镜头推近，就是那段过渡。
 */
final class SiteTerrainRenderer {

    static {
        // 树 / 蘑菇 / 珊瑚：模板来自原版结构 NBT（读不到时自动回退手画）
        SiteLandmarkModels.useStructures(SitePropTemplates::model);
    }

    /** 地形起伏在模型空间里的最大厚度（地面边长是 2）。 */
    static final float RELIEF = 0.40F;
    /**
     * 固定竖向比例：多少格世界高度铺满 {@link #RELIEF}。
     * 以前按全图最高点归一，一座山把其余地形压平；固定 300 后 100 格山体约 0.13，
     * 在方块地形里是「厚实但有起伏」，不会再变成细针。
     */
    static final float VERTICAL_BLOCKS = 300.0F;
        /** 一根柱子长高 + 淡入的时长（毫秒）。 */
    private static final int FADE_MS = 520;
    /**
     * 区块精读的淡入时长。
     *
     * <p>2026-11-27 之前这里是 40 ms（≈2~3 帧）：作者反馈「加载动画像 PPT，只有 1~3 帧」。
     * 那个值是为了「滑动时别一直追着一片半透明的格子」压下去的，但压过头就等于没有过渡。
     * 现在改成 ~190 ms（≈11 帧）：够看出「一层薄薄的地形铺上来」，又不至于拖影。
     * {@code -Dyardsite.detail.fade=ms} 可调，0 = 完全不做淡入。
     */
    private static final int DETAIL_FADE_MS = intProperty("yardsite.detail.fade", 190);
    /** 淡入期间至少还有这么不透明，否则新柱子完全看不见。 */
    private static final float FADE_FLOOR = 0.25F;
    /** 精读的淡入起点：新进窗口的地形从三成半透明开始长实，太淡会像缺一块。 */
    private static final float DETAIL_FADE_FLOOR =
            floatProperty("yardsite.detail.floor", 0.35F);
    /**
     * <b>块加载</b>（{@code site.sandboxReveal = BLOCK}）：一个块（tile）<b>凑齐后整块一起</b>快速
     * 淡入，柱子直接是最终高度、不生长；同帧落笔的新内容共享同一个显形时刻。
     *
     * <p>这条路的一切（完整性门控、显形时刻、时长）都只服务 BLOCK，逐柱模式一根都不借用。
     */
    private static final int BLOCK_FADE_MS = intProperty("yardsite.block.fade", 250);
    private static final int BLOCK_FADE_MS_DETAIL = intProperty("yardsite.block.fade.detail", 150);
    /**
     * <b>逐柱淡入</b>（{@code site.sandboxReveal = COLUMN}）：柱子<b>到货即显形</b>，不等凑齐，
     * 相邻柱子按「到窗口中心的距离」排先后，从中心向外一根根铺开。
     *
     * <p>单根时长必须明显短于柱子的登场间隔，否则相邻柱子的淡入完全重叠、看不出先后
     * （128 列 × 520ms 全串行要 66 秒，物理上做不到，见 34 号文档 §2）。180ms 配下面的
     * {@link #COLUMN_SWEEP_SEC}，前缘同时约 10 根在升，是一段看得见的「逐柱浪」。
     */
    private static final int COLUMN_FADE_MS = intProperty("yardsite.column.fade", 180);
    private static final int COLUMN_FADE_MS_DETAIL = intProperty("yardsite.column.fade.detail", 150);
    /**
     * 逐柱波的「从中心到对角线」时长（秒）。
     *
     * <p><b>必须明显长于数据到达时间</b>，否则波前会撞上「几何还没烘出来」而被限速，
     * 柱子就变成「哪块数据先到哪块先亮」——那正是实机反馈的块感。这里取 2.4s：
     * 采样铺满全窗约 2s，波前始终走在数据前面，于是一片地形完全由一个时钟扫开，
     * 与哪个块先烘出来无关（拖远之后之所以看着对，就是那种「全部就位、一次扫过」的状态）。
     */
    private static final float COLUMN_SWEEP_SEC =
            floatProperty("yardsite.column.sweep", 2.4F);
    /**
     * <b>圈数</b>：把相位 0..1（中心 → 四角）切成这么多圈。同一圈的柱子<b>共用同一个时刻</b>，
     * 相邻圈相差 {@link #COLUMN_SWEEP_SEC} / 本值（默认 2.4s/96 = 25ms）。
     *
     * <p>这是「从中心一圈圈往外扩」的度量单位：128 档一个 16×16 的块跨约 16 圈 ≈ 400ms，
     * 所以一块自身就是一条从内往外扫的带 —— 块边界被相位覆盖，看不出来。
     */
    private static final int COLUMN_LAYERS = intProperty("yardsite.column.layers", 96);
    /**
     * 逐柱模式下「已经烘过内容的 tile 因新列到货要增量重烘」的节流：攒够这么多根新柱子，
     * 或距上次烘焙超过这么多毫秒，才重烘一次。每来一根就整块重烘 = 首载烘焙量放大几十倍
     * （30 号文档 §11 的教训，也正是「选中逐柱就变慢」的来源）。
     */
    private static final int COLUMN_GROW_MIN_COLS = 6;
    private static final long COLUMN_GROW_MAX_WAIT_MS = 90L;
    /**
     * 「这块缺了多少根柱子」到什么程度算<b>画面上的一个洞</b>（而不是正常的增量补几根）：
     * 达到这个数就给烘焙放宽预算（宁可掉几帧也要先补上）。128 档 16×16 一块 = 256 根，
     * 32 根 ≈ 一块的八分之一，肉眼已经能看出缺口。
     */
    private static final int COLUMN_HOLE_COLS = 32;
    /**
     * 一块<b>从没烘过</b>的 tile「还没采齐」时最多等多久（毫秒），超时就按现有的画。
     *
     * <p>为什么要等：数据是 8 个线程按格子并行采的，一块 16×16 通常二三十毫秒内就齐。
     * 不等的话，这块在「只到了几十根柱子」时就被烘一次 —— 屏幕上先冒出零零散散几根，
     * 剩下的数据到齐后再烘一次，又演一遍动画。作者 2026-11-29 说的
     * 「先扫一轮、漏了好多柱子、再补一轮」就是这个。
     *
     * <p>为什么要超时：地图边缘、采样失败的格子可能永远不到，不能让那块位置永久留个缺口。
     */
    private static final long COLUMN_FIRST_WAIT_MS = 2500L;
    /**
     * 村庄模型等「脚下那块地的显形动画演完」之后再淡入的时长（秒）。
     *
     * <p>为什么不是直接弹出来：块动画刚结束那一瞬地形还是半透明的，房子硬弹会显得浮在
     * 空中；给它 150ms 从 0 开始淡，观感是「地铺平了，房子长出来」。沙盘里房子只有十几栋，
     * 这点时长不会让加载显得更慢（它等的是块，不是自己）。
     */
    private static final float VILLAGE_APPEAR_SEC = 0.15F;
    private static int intProperty(String key, int fallback) {
        try {
            return Integer.getInteger(key, fallback);
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    private static float floatProperty(String key, float fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
    /**
     * 沙盘几何的 GUI 深度带：按模型深度 [-1,1] 映射进平台标定的窗口
     * （{@link ClientPlatform#guiDepthNearZ()} / {@link ClientPlatform#guiDepthFarZ()}）。
     *
     * <p>沙盘必须落在 GUI 平面（文字/按钮所在的 z≈0）的<b>远侧</b>，这样后面画的字、面板、
     * 按钮天然比它近，不会被它挡住；同时远端要留在远裁剪面之内。两个版本的 GUI 投影窗口
     * 宽窄不一样（1.20.1 装了分层 GUI 库后实测只有 ≈9000 格），所以按平台各自标定。
     *
     * <p>2026-11-20 第五轮起这里真正参与深度测试（见 {@code render} 里的 {@code endBatch}）：
     * 以前是靠提交顺序假装遮挡，两个物体深度接近时视角一过临界角就整体翻转。
     * 现在每个顶点带正确的投影深度，GPU 逐像素比较，怎么转都不可能反过来。
     */
    /**
     * 是否用 GPU 深度测试做遮挡：默认<b>开</b>，{@code -Dyardsite.depth=false} 关掉退回老渲染。
     *
     * <p>之前默认关是因为「背景和沙盘在同一个 GUI 合批里」会把整片沙盘拒掉（实测踩过：
     * 只剩文字）。现在 `render()` 先把背景 flush 掉再 `clear` 一次深度缓冲，这条路已经通了，
     * 2026-11-20 实测确认显示正常，所以反过来做默认开。
     *
     * <p>注意：半透明贴地覆盖层（树影 / 珊瑚水色 / 高亮）在关掉深度时会退回「就地画」，
     * 因为那时遮挡只靠提交顺序（见 {@link #flatOverlay}）。
     */
    /**
     * GPU 深度遮挡的开关与诊断（1.20.1 排查用，2026-11-22）：
     *
     * <ul>
     *   <li>{@code -Dyardsite.depth=true/false}：<b>强制</b>开/关，压过平台默认（forge 1.20.1
     *       默认关，带这个参数可以实机试 GPU 深度路径）；</li>
     *   <li>{@code -Dyardsite.depth.band=old}：用老的正深度带（200+110·depth）跑 GPU 深度逻辑，
     *       区分「负带映射问题」和「深度测试本身问题」；</li>
     *   <li>{@code -Dyardsite.depth.noclear=true}：跳过清深度缓冲，区分「清深度没生效」和其它。</li>
     * </ul>
     */
    private static final String DEPTH_PROP = System.getProperty("yardsite.depth", "");
    private static final boolean GPU_DEPTH = "true".equalsIgnoreCase(DEPTH_PROP)
            || (!"false".equalsIgnoreCase(DEPTH_PROP) && Platform.client().guiDepthSupported());
    private static final boolean OLD_BAND =
            "old".equalsIgnoreCase(System.getProperty("yardsite.depth.band", "gpu"));
    private static final boolean NO_CLEAR = Boolean.getBoolean("yardsite.depth.noclear");
    /** 老带里覆盖层的“最近”深度：地形 90~310，覆盖层再近一档。 */
    private static final float OLD_BAND_OVERLAY_Z = 700.0F;
    /**
     * 第二层（蓝图、选中框、悬浮框）的深度：贴着 GUI 平面但在远侧一点点。
     *
     * <p>深度测试在 GUI 里其实一直是开着的（`RenderType.GUI` 带 LEQUAL，`g.flush()` 里那句
     * `disableDepthTest()` 会被随后的 `setupRenderState()` 重新打开），所以第二层不能和沙盘
     * 共用同一套深度值 —— 那样它会被前面的柱子挡掉。给一个明显更近的值，它才真的"永远在上"。
     * 具体值按平台取（{@link ClientPlatform#guiDepthOverlayZ()}），1.21.1 是 -100。
     */
    private boolean overlayPass;

    // ── 半透明贴地覆盖层（树影 / 珊瑚水色 / 群系高亮）────────────────────
    // 它们只比柱顶高一线（0.0015～0.004 模型单位）而且是半透明的。跟着地物/村庄事件一起提交
    // 时，只要它排在自家柱子<b>前面</b>，就会先占住那一小片深度，后面更远的柱顶被 LEQUAL
    // 拒掉 —— 画面上是「阴影里能看穿到后面的一块黑」，而且只在某些视角出现（排不排在柱子
    // 前面由深度桶决定，随视角变，所以看起来是这个角度好、那个角度坏）。
    // 现在统一推迟到所有不透明几何之后重放：深度测试照样能挡住它前面的柱子，但它再也拒不掉
    // 任何柱顶。关闭 GPU 深度（老渲染）时仍然就地画 —— 那时顺序就是遮挡，挪到最后会反过来。
    private static final int OV_FLAT = 1;
    private int ovCount;
    private int[] ovKind = new int[0];
    private float[] ovValue = new float[0];
    private int[] ovColor = new int[0];
    /** 这一帧沙盘顶点的 guiZ 范围（诊断用，每 2 秒日志里报一次）。 */
    private float depthZMin = Float.MAX_VALUE;
    private float depthZMax = -Float.MAX_VALUE;
    /** 俯视 0.22 ≈ 正上方往下看，1.40 ≈ 快平视。 */
    private static final float PITCH_MIN = 0.22F;
    private static final float PITCH_MAX = 1.40F;
    /** 默认俯仰：0.95 rad ≈ 54°，斜着看立体感最好。 */
    private static final float DEFAULT_PITCH = 0.95F;
    private static final float DEFAULT_YAW = 0.65F;
    private static final int BUCKETS = 65536;
    /** 点选时沿视线推进的步长（模型单位）。 */
    private static final float MARCH_STEP = 0.007F;
    /**
     * 临时数组的当前容量（柱子数）。大沙盘的柱子数由配置档位决定、区块精读又是另一种网格
     * （见 {@link SiteMapSampler#columnsFor}），所以容量不按某张图的写死，谁大就造到谁。
     */
    private int capacity;

    private static final int PLATE = 0xF2171A22;
    private static final int GOLD = 0xFFFFD24A;

    /** 侧壁底部的泥/岩石色，和群系色混出「草皮→土石」的色带。 */
    private static final int EARTH = 0x5E4A36;
    private static final int ROCK = 0x8A8378;
    private static final int SNOW = 0xF2F6FA;
    private static final int FOAM = 0xCFEAF2;
    private static final int DEEP_WATER = 0x1C3F6B;
    private static final int DEEP_WATER_DARK = 0x102842;

    /** 每根柱子这一帧的柱顶（模型 z），负数 = 还没出现。 */
    private float[] tops = new float[0];
    /**
     * 每根柱子的柱顶<b>不含切层 heightScale</b>（= height·grow）：tile 化几何烘焙用这一份，
     * heightScale 在绘制矩阵的 mz 列里乘（见 {@link #screenMatrix}）—— 过渡时高度逐帧变化
     * 不用重烘任何 tile。fade shader 只用于精读（per==1，没有生长动画），所以
     * 「长高烘进顶点」与「born 只管 alpha」不冲突。
     */
    private float[] colBakeTop = new float[0];
    /**
     * 每根柱子的<b>最终高度</b>（= height，不含 grow/heightScale）：fade shader 路径烘这个，
     * 生长由 GPU 按 born 算。fallback 路径烘 {@link #colBakeTop}（长高这帧的高度，动画期重烘）。
     */
    private float[] colFullHeight = new float[0];
    /**
     * 每根柱子的「出生时刻」（相对 {@link #fadeEpochMs} 的秒数）：fade shader 按它逐柱算
     * alpha/生长。born 来自 {@link SiteField#drawnAt}（微秒，含同帧逐柱错峰）换算成秒。
     * 两种视图都走 shader（大沙盘的地物用 UV0.y 豁免压扁，见 drawProp）。
     */
    private float[] colBornSec = new float[0];
    /**
     * 每根柱子的「几何显形时刻」（相对 {@link #fadeEpochMs} 的秒数）：fade shader 实际用它算
     * alpha。取值只有一个来源 —— {@link #nextRevealSec} 转发给当帧的调度器：
     *
     * <ul>
     *   <li>COLUMN → {@link RevealColumnPlanner}：相位前沿，一轮扫过就定死；</li>
     *   <li>BLOCK → {@link RevealBlockPlanner}：同帧（=同一块）一个时刻。</li>
     * </ul>
     *
     * <p>已显形过的柱子两种模式都保持原值（重烘/配色/邻居墙不重播动画）。这里<b>没有</b>
     * 「数据到达时刻」之类的备用来源 —— 有备用来源就必然有绕开调度的那一条路。
     */
    private float[] colRevealSec = new float[0];
    /** 本帧的显形方式（{@code site.sandboxReveal}）：true = 逐柱淡入，false = 块淡入。 */
    private boolean columnRevealNow;
    /** 本帧是否要求直接显形（site.instantReveal / 切层过渡）：逐柱模式也不分错峰。 */
    private boolean revealInstantNow;
    /**
     * <b>两种加载方式 = 两个独立的调度器</b>（{@link RevealColumnPlanner} /
     * {@link RevealBlockPlanner}），它们之间没有共享状态、没有运行期切换、也没有任何
     * 「看情况走另一条」的判断。
     *
     * <p>这个字段就是「这一帧用哪一个」的唯一出处：{@link #refreshRevealMode()} 按
     * {@code site.sandboxReveal} 选一次，之后所有取显形时刻的地方都走它。
     * 逐柱那边只有一个相位前沿，块那边只有一个「本帧同刻」，互相看不见对方的世界。
     */
    private final RevealColumnPlanner columnPlanner = new RevealColumnPlanner();
    private final RevealBlockPlanner blockPlanner = new RevealBlockPlanner();
    /** 上一帧用的是不是逐柱（切换时给两个 planner 各自 reset，状态绝不带过去）。 */
    private boolean plannerWasColumn = true;
    /** 每根柱子的圈号（预计算）：相位 × COLUMN_LAYERS。 */
    private int[] colLayer = new int[0];
    /** 每根柱子的径向相位（{@link #wavePhase}）：只跟窗口坐标有关，换档时重算。 */
    private float[] colPhase = new float[0];
    private int colPhaseColumns;
    /**
     * 每根柱子「这一帧会不会被烘进几何」（false = 所在 tile 被圆形粗剔除）：
     * 逐柱前沿只统计 true 的列，剔除区不参与调度（否则前沿被角列永久钉住，见
     * {@link #ensureRenderable}）。窗口搬动/换档时重填。
     */
    private boolean[] colRenderable = new boolean[0];
    /** {@link #colRenderable} 是按哪一版窗口算的（原点 / 列数 / tile 边长），变了才重填。 */
    private int renderableOx = Integer.MIN_VALUE;
    private int renderableOz = Integer.MIN_VALUE;
    private int renderableCols = -1;
    private int renderableTile = -1;
    private int renderableCells = -1;
    /**
     * 这一帧真的在走 tile 几何（{@code TILE_PATH && GPU_DEPTH && VBO 可用}）。
     * 村庄的「等块动画演完」只在这是 true 时有意义 —— 旧路径没有 tile，查不到块就退回原样。
     */
    private boolean tileGeometryLive;
    /** 逐柱模式但 shader 不可用时的提示只打一次，不刷屏。 */
    private boolean columnFallbackLogged;
    /** fade 纪元（渲染器创建时刻）：born/clock 都相对它存秒，float 精度够整个会话用。 */
    private final long fadeEpochMs = System.currentTimeMillis();
    /** 每根柱子的地表 y（采集后不变，动画只改它画多高）。 */
    private int[] columnMax = new int[0];
    /** 每根柱子这一帧的淡入透明度（0..255）。 */
    private int[] colAlpha = new int[0];
    /**
     * 每根柱子<b>不用每帧重算</b>的部分：模型空间的四条边、颜色。
     * 柱子宽度是靠 {@link #vertex} 整体撑开横向实现的，所以改宽度也不用重算这些。
     */
    private float[] edgeX0 = new float[0];
    private float[] edgeX1 = new float[0];
    private float[] edgeY0 = new float[0];
    private float[] edgeY1 = new float[0];
    private int[] colRgb = new int[0];
    /**
     * 这根柱子的稳定随机种子（按世界坐标算）。平移窗口时格子序号会变，但世界坐标不变，
     * 所以树/花/色块不会跳来跳去。
     */
    private long[] colSeed = new long[0];
    /**
     * 群系 → 地标画像，按「图 → 群系下标 × 2 + 是否水面」缓存：两张图各留各的
     * （群系下标只在同一张调色板里有意义），切层过渡每帧换图也不用重查字符串。
     */
    private final Map<SiteField, Landmark[]> landmarkCaches = new HashMap<>();
    /** 「这个群系没有地物」的占位：缓存里存它才不会对普通海面反复重查。 */
    private static final Landmark NO_LANDMARK = new Landmark(null, 0, 0, 0, 0.0F, null, 0.0F);
    /** 侧壁顶部/底部的颜色（草皮→土石的色带）：和顶面分开，柱子才不像一整块塑料。 */
    private int[] colSideTop = new int[0];
    private int[] colSideBottom = new int[0];
    /**
     * 水下面的「海床」颜色：水面是半透明的，海床色透上来才有深浅（温水海洋偏沙、
     * 深海偏墨蓝、靠岸偏浅沙）。以前一律是同一个深蓝，整片海像一块蓝地毯。
     */
    private int[] colSeabed = new int[0];
    /** 这根柱子是不是水（浅滩/深水/浪线用）。 */
    private boolean[] colWet = new boolean[0];
    /**
     * 一根柱子最终取自哪个细格（大沙盘 2×2 里占多数的那个）：颜色、重着色、群系高亮都问它。
     */
    private int[] colCellX = new int[0];
    private int[] colCellY = new int[0];
    /** 这根柱子取的群系在 {@link SiteField#biomes()} 里的下标（编辑模式判断是不是正在调色那种）。 */
    private int[] colBiome = new int[0];
    /** 这根柱子是不是「正在调色」那个群系（顶面提亮，一眼看到铺到哪）。 */
    private boolean[] colHighlight = new boolean[0];
    private boolean[] colPrepared = new boolean[0];
    /**
     * 这根柱子<b>不参与渐入</b>：它是「拖动时窗口搬过来」新露出来的那条边。
     *
     * <p>为什么必须这样：拖动时新进窗口的那一条是用<b>补边块</b>画的，块只烘焙一次、
     * 之后一直留在显存里。要是那条边还在渐入（透明度/高度每帧都在变），块就会把
     * 「半透明 / 长到一半」的样子永久冻住 —— 拖过去的地方会留下一条永远发暗、矮一截的地形。
     * 所以搬窗口进来的柱子直接到位（不淡入、不生长）；首帧铺开时的渐入照旧。
     */
    private boolean[] colNoFade = new boolean[0];
    /** 缓存属于哪一块地：柱子序号没变但它代表的区块变了（精读挪中心）时，缓存要重算。 */
    private long[] colKey = new long[0];
    /**
     * 备用槽：另一张图的柱子缓存。切层过渡两张图每帧都要画一遍 —— 缓存只有一套的话，
     * 每换一次图整张图几十万根柱子就得重prepare一遍，过渡期间直接掉到幻灯片。
     * 两套缓存按图换手，谁都不是每帧重算（见 {@link #swapCaches}）。
     * 首次切图才分配（大沙盘 512 档一套缓存就要十几 MB，平时不白占）。
     */
    private float[] altEdgeX0;
    private float[] altEdgeX1;
    private float[] altEdgeY0;
    private float[] altEdgeY1;
    /** 备用槽的柱顶高度/地表高度：必须和 colPrepared 一起换，否则两张图的高度会串。 */
    private float[] altTops;
    private float[] altColBakeTop;
    private float[] altColFullHeight;
    private float[] altColBornSec;
    private float[] altColRevealSec;
    private int[] altColumnMax;
    private int[] altColRgb;
    private long[] altColSeed;
    private int[] altColSideTop;
    private int[] altColSideBottom;
    private int[] altColSeabed;
    private boolean[] altColWet;
    private int[] altColCellX;
    private int[] altColCellY;
    private int[] altColBiome;
    private boolean[] altColHighlight;
    private boolean[] altColPrepared;
    private boolean[] altColNoFade;
    private long[] altColKey;
    /** 备用槽的缓存属于哪一张图（null = 还没有备用缓存）。 */
    private SiteField altField;
    /** 当前缓存属于哪张图；换图（大沙盘↔精读）时全部作废重算一次。 */
    private SiteField preparedField;
    /** 缓存算出来时的配色版本（编辑模式改了群系颜色就变）。 */
    private int preparedVersion;
    /** 正在调色的那个群系（null = 编辑模式没开面板），它的所有柱子顶面提亮。 */
    private ResourceLocation highlightBiome;
    private int[] readyOrder = new int[0];
    private int[] bucket = new int[0];
    private int[] sorted = new int[0];

    /**
     * 柱子准备的遍历顺序：<b>从窗口中心向外</b>（边长变了才重算一次）。
     *
     * <p>为什么不用「行优先」：准备是按帧分摊的（{@link #PREPARE_BUDGET_NS}），没轮到的柱子
     * 这一帧不画。行优先扫的话，分摊就表现成「画面从一头到另一头一排排刷出来」——
     * 拖动后整窗重算时尤其刺眼（作者 2026-11-27 报的「一排排渲染」）。从中心向外扫，
     * 观感和采样顺序一致（数据本来也是从中心长出来的）。
     */
    private int[] prepareOrderArr = new int[0];
    private int prepareOrderCols;

    private int[] prepareOrder(int columns) {
        int cells = columns * columns;
        if (prepareOrderCols == columns && prepareOrderArr.length == cells) return prepareOrderArr;
        long[] keyed = new long[cells];
        double half = (columns - 1) * 0.5;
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
        int[] order = new int[cells];
        for (int k = 0; k < cells; k++) {
            order[k] = (int) keyed[k];
        }
        prepareOrderArr = order;
        prepareOrderCols = columns;
        return order;
    }

    /**
     * 把临时数组造到能装下 {@code cells} 根柱子。只在换成更大的图时发生一次：整批重造，
     * 顺带作废柱子缓存（能走到这里说明要么换了图、要么图变大了，本来就得重算）。
     */
    private void ensureCapacity(int cells) {
        if (capacity >= cells) return;
        capacity = cells;
        tops = new float[cells];
        colBakeTop = new float[cells];
        colFullHeight = new float[cells];
        colBornSec = new float[cells];
        colRevealSec = new float[cells];
        columnMax = new int[cells];
        colAlpha = new int[cells];
        edgeX0 = new float[cells];
        edgeX1 = new float[cells];
        edgeY0 = new float[cells];
        edgeY1 = new float[cells];
        colRgb = new int[cells];
        colSeed = new long[cells];
        colSideTop = new int[cells];
        colSideBottom = new int[cells];
        colSeabed = new int[cells];
        colWet = new boolean[cells];
        colCellX = new int[cells];
        colCellY = new int[cells];
        colBiome = new int[cells];
        colHighlight = new boolean[cells];
        colPrepared = new boolean[cells];
        colNoFade = new boolean[cells];
        colKey = new long[cells];
        preparedColumns = new int[cells];
        fadingOrder = new int[cells];
        readyOrder = new int[cells];
        bucket = new int[cells];
        sorted = new int[cells];
        colBucket = new int[cells];
        propCache = new PropInstance[cells][];
        propCacheKey = new long[cells];
        propCacheField = null;
        geomValid = false;
        geomCount = 0;
        clearEdgeBlocks();
        recCount = 0;
        vboDirty = true;
        preparedField = null;
        altField = null;
        // 列布局整个换了尺寸：patch 请求的槽位号/区间表全失效
        patchCount = 0;
        patchReqStamp = new int[cells];
        // 图变大了：tile 缓存按图各留各的，但旧的顶点尺寸对不上列号布局，整批释放
        closeTileCaches();
    }

    /**
     * 两套柱子缓存换手：另一张图的缓存整组拿回来当当前用，现在这套挪去备用槽。
     * 只换引用，柱子数据一根都不用重算。备用槽还没分配（第一次切图）就先补上。
     *
     * <p><b>{@code tops} / {@code columnMax} 必须一起换</b>：它们是 prepareColumn 写出来、
     * 每帧直接拿来画柱顶高度的，而「这根柱子算过了」这件事记在 {@code colPrepared} 里
     * （colPrepared 是跟着换的）。漏了这两个，精读的柱子高度就会留在 {@code tops} 里，
     * 换回大沙盘时 colPrepared 说「都算过」，于是大沙盘直接拿精读的高度画 ——
     * 表现就是「在不同位置进出精读后，大沙盘的高度图不一样，海里也有高度差」，
     * 而鼠标悬浮框读的是 field 自己的数据，所以还是对的。
     *
     * <p>{@code colFullHeight} / {@code colBornSec} 同理必须跟着换（30 号文档问题二）：
     * fade 路径的 tile 烘焙/patch 用它们当高度源和出生时刻源，换手后若还留着另一张图的
     * 值，预算受阻的槽位就会带着错图的数据被发射进几何。
     */
    private void swapCaches() {
        if (altEdgeX0 == null || altEdgeX0.length < capacity) {
            altEdgeX0 = new float[capacity];
            altEdgeX1 = new float[capacity];
            altEdgeY0 = new float[capacity];
            altEdgeY1 = new float[capacity];
            altTops = new float[capacity];
            altColBakeTop = new float[capacity];
            altColFullHeight = new float[capacity];
            altColBornSec = new float[capacity];
            altColRevealSec = new float[capacity];
            altColumnMax = new int[capacity];
            altColRgb = new int[capacity];
            altColSeed = new long[capacity];
            altColSideTop = new int[capacity];
            altColSideBottom = new int[capacity];
            altColSeabed = new int[capacity];
            altColWet = new boolean[capacity];
            altColCellX = new int[capacity];
            altColCellY = new int[capacity];
            altColBiome = new int[capacity];
            altColHighlight = new boolean[capacity];
            altColPrepared = new boolean[capacity];
            altColNoFade = new boolean[capacity];
            altColKey = new long[capacity];
            altField = null;
        }
        float[] fa = edgeX0; edgeX0 = altEdgeX0; altEdgeX0 = fa;
        fa = edgeX1; edgeX1 = altEdgeX1; altEdgeX1 = fa;
        fa = edgeY0; edgeY0 = altEdgeY0; altEdgeY0 = fa;
        fa = edgeY1; edgeY1 = altEdgeY1; altEdgeY1 = fa;
        fa = tops; tops = altTops; altTops = fa;
        fa = colBakeTop; colBakeTop = altColBakeTop; altColBakeTop = fa;
        fa = colFullHeight; colFullHeight = altColFullHeight; altColFullHeight = fa;
        fa = colBornSec; colBornSec = altColBornSec; altColBornSec = fa;
        fa = colRevealSec; colRevealSec = altColRevealSec; altColRevealSec = fa;
        int[] ia = columnMax; columnMax = altColumnMax; altColumnMax = ia;
        ia = colRgb; colRgb = altColRgb; altColRgb = ia;
        long[] la = colSeed; colSeed = altColSeed; altColSeed = la;
        ia = colSideTop; colSideTop = altColSideTop; altColSideTop = ia;
        ia = colSideBottom; colSideBottom = altColSideBottom; altColSideBottom = ia;
        ia = colSeabed; colSeabed = altColSeabed; altColSeabed = ia;
        boolean[] ba = colWet; colWet = altColWet; altColWet = ba;
        ia = colCellX; colCellX = altColCellX; altColCellX = ia;
        ia = colCellY; colCellY = altColCellY; altColCellY = ia;
        ia = colBiome; colBiome = altColBiome; altColBiome = ia;
        ba = colHighlight; colHighlight = altColHighlight; altColHighlight = ba;
        ba = colPrepared; colPrepared = altColPrepared; altColPrepared = ba;
        ba = colNoFade; colNoFade = altColNoFade; altColNoFade = ba;
        la = colKey; colKey = altColKey; altColKey = la;
        SiteField field = preparedField;
        preparedField = altField;
        altField = field;
        YardSiteLog.debug(() -> "柱子缓存换手：" + (altField == null ? "无" : altField.label())
                + " ↔ " + (preparedField == null ? "无" : preparedField.label()));
    }
    private final int[] counts = new int[BUCKETS];
    private final int[] write = new int[BUCKETS];

    // ── 地物实例（按实例深度和柱子侧壁合并排序）────────────────────────
    /**
     * 地物不再「跟着柱子中心」排序。每个树/草/珊瑚实例记下自己的位置和深度桶，
     * 和柱子侧壁一起按深度从远到近提交 —— 这样视角转过中心线后，左侧/右侧
     * 不会再出现「柱子盖地物 / 地物盖柱子」相反的结果。
     */
    private int[] colBucket = new int[0];
    private int[] propColumn = new int[0];
    private float[] propX = new float[0];
    private float[] propY = new float[0];
    private float[] propZ = new float[0];
    private float[] propUnit = new float[0];
    private float[] propShadow = new float[0];
    private boolean[] propSubmerged = new boolean[0];
    private SiteLandmarkModels.Model[] propModel = new SiteLandmarkModels.Model[0];
    /** 结构 NBT 地物（树/蘑菇/珊瑚）的面片引用；null = 不走 NBT / 还没建好（画盒子兜底）。 */
    private SitePropMeshes.Ref[] propMeshRef = new SitePropMeshes.Ref[0];
    private int[] propBucket = new int[0];
    private int[] propSorted = new int[0];
    private int propCount;
    private int propCapacity = 0;
    /**
     * 按列的地物索引（{@link #propColStart}[column] .. [{@link #propColStart}[column+1]) 是
     * {@link #propColOrder} 的下标区间）。补边时只重画新进窗口的那几列，要能 O(1) 取出
     * 某一列的全部地物 —— 不能每列扫一遍 {@code propCount}（那是 1.6 万 × 1 万）。
     */
    private int[] propColStart = new int[0];
    private int[] propColOrder = new int[0];
    private int[] propColCursor = new int[0];
    // ── 礁盘贴片：沉水地物的足迹画在水格顶面上（海床之上、水面之下那层）────
    /** 贴片矩形（模型坐标 x0,x1,y0,y1，已含柱宽拉伸）。 */
    private float[] reefRect = new float[0];
    private int[] reefColor = new int[0];
    private int reefCount;
    /** 每柱的贴片区间（start/num，按 reefRect 下标）；用逐帧戳免得每帧清一遍。 */
    private int[] reefStart = new int[0];
    private int[] reefNum = new int[0];
    private int[] reefStamp = new int[0];
    private int reefStampNow = 1;
    private final Matrix3f rotation = new Matrix3f();
    /** {@link #rotation} 的列主序读数缓存，只在算 {@link #r} 时用。 */
    private final float[] raw = new float[9];
    /** 旋转矩阵按行摊平：{@code r[0..2]} = x 行，{@code r[3..5]} = y 行，{@code r[6..8]} = 深度行。 */
    private final float[] r = new float[9];
    /** 本帧模型深度的极值（随相机角度/柱宽/精读平移变，见 {@link #computeDepthRange()}）。 */
    private float depthMin;
    private float depthMax;
    /**
     * 每个朝向的墙面亮度（<b>固定值</b>，每帧由 {@link #setFaceVisibility} 重算同一个结果）。
     *
     * <p>以前是「固定西北太阳 + 相机补光」：朝向相机的面更亮，转视角时同一面墙会变亮变暗。
     * 几何改成模型空间烘焙之后颜色也被烘焙了，补光没法再跟着相机走 —— 干脆定成常数，
     * 好处是转动时明暗完全稳定。四个面都落在 0.78～1.0（背光面也压不到死黑）。
     */
    /**
     * 精读窗口里「每个方块只画朝相机的两个侧面」用的判据（见 {@link #bakeAllFaces}）。
     * 大沙盘不用它们 —— 那边四面全画，换旋转零重建。
     */
    private boolean faceEast;
    private boolean faceWest;
    private boolean faceSouth;
    private boolean faceNorth;
    private float lightEast = 1.0F;
    private float lightWest = 1.0F;
    private float lightSouth = 1.0F;
    private float lightNorth = 1.0F;
    /** 这一帧画模型用的柱宽倍数：切层过渡时新旧两张图各用各的宽度。 */
    private float renderWidth = 1.0F;
    /**
     * 这一帧「一面墙最薄多高」（模型单位，≈1.5 个设备像素），见 {@link #minWall}。
     * 0 = 不做这层保护（{@code -Dyardsite.wall.minpx=0} 可关，用来 A/B 对比）。
     */
    private float minWall;
    /** 设备像素 / GUI 单位的比例（`Window#getGuiScale`），算 minWall 用；缓存一次，别每帧问。 */
    private static float guiScale = -1.0F;
    /** 不足一像素的台阶墙要不要撑到一像素（默认开）。 */
    private static final float WALL_MIN_PX = floatProperty("yardsite.wall.minpx", 1.5F);
    /** 过渡时新图直接画满，不播「从中心长高」的渐入（自动衔接用）。 */
    private boolean instantColumns;
    /**
     * 结构 NBT 地物（树/蘑菇/珊瑚）的「完整面片」开关。**默认关**（2026-11-20 作者定的方案：
     * 默认画分层近似盒 —— 按 NBT 的层切、每层一个外包围盒子，轮廓贴近原版剪影，
     * 一棵树十几个四边形，不整棵渲染面片）。打开后精读里 ≥16px 的结构地物改画
     * 真实面片（贴图均色 + AO，一棵树两三百个四边形），只给放大对比质量用；
     * 同时手画小地物（草/花）在精读里恢复「色块/粗模/完整」三档。沙盘不受这个开关影响
     * （结构地物在沙盘永远画分层近似盒）。
     */
    private static final boolean PROP_LOD_ENABLED = false;
    /**
     * 沉水地物（珊瑚/海草）的观感 = 图块上的<b>礁盘贴片</b>：足迹以半透明色斑画在
     * 海床之上、半透明水面之下，是图块渲染的一部分，<b>任何俯仰角都不会被前面格子
     * 的水面叠层盖掉</b>。珊瑚完全沉底（作者拍板：珊瑚离开水会失活），
     * <b>不画 3D 本体</b> —— 沉在水下的几何会被水面顶面的深度写入整片挡掉，画了也白画。
     */
    /**
     * 地物密度基准（2026-11-21 作者定的）：编辑器里的「1.00 = 基准」，基准本身
     * 大沙盘是原来的 1.2 倍（图标略密一点）、精读是原来的 0.4 倍（一格一区块的实景
     * 原来太挤）。乘在钳过的最终概率上（和编辑倍数同一个位置），不进存盘、
     * 不改编辑器显示 —— 编辑器里仍然是「1.00 = 默认基准」。
     */
    private static final float DENSITY_BASE_SANDBOX = 1.2F;
    private static final float DENSITY_BASE_DETAIL = 0.4F;

    /** 这一视图的密度基准（大沙盘 / 精读各一个）。 */
    static float densityBase(boolean detail) {
        return detail ? DENSITY_BASE_DETAIL : DENSITY_BASE_SANDBOX;
    }

    /**
     * 地物大小基准（2026-11-21 作者定的）：精读的「1.00 = 原来的 2.5 倍」（竹子这类
     * 细杆地物 1.3 还是太小），大沙盘 1.0 不变。和密度基准同一套路：乘在编辑倍数
     * 旁边，不进存盘、不改编辑器显示。大小/密度编辑值<b>无上限</b>（见 SiteEditorPrefs）。
     */
    static final float SIZE_BASE_SANDBOX = 1.0F;
    static final float SIZE_BASE_DETAIL = 2.5F;

    static float sizeBase(boolean detail) {
        return detail ? SIZE_BASE_DETAIL : SIZE_BASE_SANDBOX;
    }
    /**
     * 完整面片/LOD 分档是否生效：{@link #PROP_LOD_ENABLED} 打开且在精读里
     * （沙盘的结构地物永远走分层近似盒，不需要这个开关）。
     */
    private boolean propLod;
    // 色片档（<3px 画水平薄片）已于 2026-11-28 删除：它的像素换算与实际 unit/scale
    // 失配，精读默认缩放下树/蘑菇大面积命中，水平薄片被作者认成「纸片」。
    // 结构地物现在任何缩放都画分层近似盒（见 drawProp 的 structure 分支）。
    // 贴地小地物（草、花、海草、睡莲、珊瑚碎）<b>永远画完整模型</b>，不设色片档。
    // 2026-11-26 作者明确要求：不要因为「屏幕上小」或「画面在动」就压成一片 ——
    // 精读里一眼就能看出来。
    /**
     * 粗模档：不到这个像素数画体素粗模（{@link SiteLandmarkModels.Model#lod()}），
     * 再大才上完整模型。这里<b>不能</b>退回「两片交叉竖片」——那个档在沙盘上就是一片 X。
     */
    private static final float PROP_PROXY_PX = 16.0F;

    private float yaw = DEFAULT_YAW;
    private float pitch = DEFAULT_PITCH;
    private float roll;
    /** 起始缩放 = 大沙盘的默认值；进/出精读时界面会把它顺到新图自己的默认值。 */
    private float zoom = 2.0F;
    private float panX;
    private float panY;
    private int readyColumns;
    /**
     * 这一帧的 GUI 深度带端点（每帧开头从平台取一次）。
     *
     * <p>以前 {@link #guiDepth} 里每个顶点都调 {@code Platform.client().guiDepthNearZ()} 两次 ——
     * 大沙盘一帧三十多万个顶点，就是七十万次「空检查 + 接口转发 + 读字段」。
     * 值本身是常量（-200 / -800），每帧取一次就够了。
     */
    private float depthNearZ = -200F;
    private float depthFarZ = -800F;
    /**
     * 这一帧「已经采到、但还没轮上准备」的柱子数：准备（颜色/观感/高度）按帧分摊，
     * 见 {@link #PREPARE_BUDGET_NS}。只用于诊断日志。
     */
    private int prepPending;
    /**
     * 每帧留给「新柱子的准备」的时间预算（纳秒）。6 ms ≈ 一帧 16.7 ms 的三分之一：
     * 采样线程还在旁边抢 CPU，再给多了画面就开始掉帧。{@code -Dyardsite.prepare.ms=毫秒} 可调。
     */
    private static final long PREPARE_BUDGET_NS = prepareBudgetNanos();

    private static long prepareBudgetNanos() {
        return prepareBudgetNanos("yardsite.prepare.ms", 6.0F);
    }

    private static long prepareBudgetNanos(String key, float fallbackMs) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) return Math.round(fallbackMs * 1_000_000.0);
        try {
            return Math.max(0L, Math.round(Double.parseDouble(raw.trim()) * 1_000_000.0));
        } catch (NumberFormatException ignored) {
            return Math.round(fallbackMs * 1_000_000.0);
        }
    }
    /**
     * 每帧最多准备这么多根柱子。纯时间预算在小机器上会被单根的成本带偏（一根 60 µs 时
     * 6 ms 只够 100 根），所以再压一个数量上限：16 万根也要在十几帧内消化完。
     */
    private static final int PREPARE_MAX_PER_FRAME = 2048;
    private long nextLogAt;
    /** 视图切换动画用：镜头整体推近/拉远（1 = 正常）。 */
    private float zoomBoost = 1.0F;
    /** 上一帧的屏幕缩放（像素/模型单位）：交接给落成动画，让它的第一帧和精读画面同大。 */
    private float lastScale = 1.0F;
    /** 柱子宽度：画出来的盒子是格子的几倍宽（1 = 正好拼合）。 */
    private float widthScale = 1.0F;
    /** 区块精读里把顶面拆成 2×2 小色块，像粗像素贴图；大沙盘保持一整块。 */
    private boolean microTiles = true;
    /** 区块精读里的微缩树/花（按群系地物画像摆，示意用，不是真实位置）。 */
    private boolean showProps = true;
    /** 这一帧要平移多少（精读的中心停在两个区块之间；大沙盘恒为 0）。 */
    private float shiftX;
    private float shiftY;
    /**
     * 几何烘焙时「方块要不要四面全画」：大沙盘（每柱多格）要，精读窗口不要。
     *
     * <p>见 {@link #box}：全画 = 与视角无关（旋转零重建，但四边形 +67%）；
     * 只画两面 = 便宜（精读窗口 65 万四边形、一帧重建 90 ms，省不得），
     * 代价是相机转过 90°（哪个面朝相机变了）要重建一次。
     */
    private boolean bakeAllFaces = true;
    /**
     * 烘焙时是否走<b>恒定拓扑</b>：每列固定「1 顶面 + 4 壁 × 4 顶点」，与邻居是否就绪、
     * 台阶多矮都无关（不该画的面发成零面积退化三角形）。
     *
     * <p>为什么必须恒定（2026-11-29 18:5x 的「重烘风暴」）：列级 patch 的前提是
     * 「这一列重发射后顶点数不变」，否则只能退回整块重烘（精读一块 15ms）。而旧实现的
     * 顶点数取决于三件会变的事：邻居是否已就绪（逐柱模式未就绪就不发这面壁）、台阶高度
     * 是否够两段（{@code wall} 的 twoSeg）、以及墙是否比邻居高。拖动时这三件事一直在变，
     * 于是 patch 几乎 100% 失败 —— 日志里「重烘 400~900 / patch 16」就是这个。
     * 恒定拓扑把它们的差别全部压到「坐标」上，patch 就永远能就地生效。
     */
    private boolean bakeFixedTopology;
    /**
     * 精读平移乘过 renderWidth 之后的量（每帧算一次；几何烘焙里不含它，只进矩阵）。
     * <b>已经包含拖动节流的冻结偏移</b>（{@link #deferCellX}）。
     */
    private float shiftGx;
    private float shiftGy;
    /**
     * 「现算几何」用的平移：<b>只有亚格平移</b>，不含拖动冻结偏移 {@link #deferCellX}。
     *
     * <p>为什么两套：{@link #shiftGx} 是给<b>烘焙几何</b>用的 —— 那份顶点是「上次重建那一刻的
     * 窗口」，窗口搬了几格之后数据也跟着搬了，所以要把冻结偏移补回去，图才停在原地对得上。
     * 而村庄、落点框、蓝图这些是<b>每帧按当前窗口现算坐标</b>的（{@code worldX(field, ...)} 用的是
     * 当前 center），它们<b>已经</b>是按当前窗口算好的；再叠一次冻结偏移就等于平移了两遍。
     *
     * <p>2026-11-27 作者报「区块精读拖动时村庄模型的底座会错位、停下就恢复」就是这个：
     * 地形冻结着、村庄跟着手走，两者差一个 deferCell，窗口一搬就错开。
     */
    private float shiftLiveGx;
    private float shiftLiveGy;
    /**
     * 这一笔要画的东西是不是「按本帧数据现算」的（村庄 / 落点 / 蓝图）。
     * 见 {@link #shiftLiveGx}：只有它会改 {@link #emit} 用哪一套平移。
     */
    private boolean liveDraw;
    /** 本帧搬运过窗口（{@link #shiftColumnCache} 里置位，render 开头清）。 */
    private boolean windowShifted;
    /**
     * 拖动节流：几何冻结期间累计需要补的平移（模型单位；一格 = 2/columns）。
     *
     * <p>窗口搬一格 = 整张图平移一格（搬格子时数据也跟着搬了），所以拖动中可以「先不重建、
     * 只把这个偏移加进矩阵」顶上 —— 内容仍然是对的，只有新进窗口的那一条边暂时是空的。
     */
    private float deferCellX;
    private float deferCellY;
    /** 一列在模型空间里有多宽（{@link #shiftColumnCache} 写，纯诊断/换算用）。 */
    private float deferCellStep;
    /** 上一次重建几何的时刻（纳秒）。 */
    private long lastRebuildNs;
    /**
     * 拖动时「多久才允许重建一次」的兜底（毫秒）。
     *
     * <p>现在拖动<b>本来就不用重建</b>：几何是模型空间的，窗口搬动只是换矩阵；
     * 新进窗口的列由 {@link #updatePatchBlocks} 生成成独立小 VBO 留着。所以这个值调得很大，
     * 只在「累计搬动太多」或「补边块堆满」时才由 {@link #DEFER_MAX_MODEL} /
     * {@link #EDGE_MAX_BLOCKS} 触发重建。
     */
    private static final float DRAG_REBUILD_MS =
            floatProperty("yardsite.drag.rebuild.ms", 300.0F);

    /**
     * 内容在变（采样进新柱子、渐入动画、改配色）时，两次整窗重建的最小间隔（毫秒）。
     *
     * <p>以前是「签名一变就重建」—— 灌数据时签名<b>每帧</b>都在变，于是一帧 45 ms 建模 +
     * 35 ms 传显存，帧率掉到个位数，这就是「刚打开沙盘很卡」。加了这道闸之后，
     * 中间那些帧沿用上一版几何（画面最多晚 0.14 秒），重建次数降到七分之一。
     *
     * <p><b>默认 0（关）</b>：作者 2026-11-26 验收「加载一段一段的、动画没了」—— 节流虽然
     * 把帧率换回来了，但内容变成 7 Hz 一跳，观感比「连续但慢」差得多。现在改成
     * 「每帧都重建、但先把地物推迟掉」（见 propsDeferred）来把单帧成本压下去，
     * 画面永远连续。想再省可以自己设成 80~140 试。
     */
    private static final float BUILD_HOLD_MS =
            floatProperty("yardsite.build.hold.ms", 0.0F);
    /** 灌数据/重建窗口时先不放地物（{@code -Dyardsite.churn.deferprops=false} 可关）。 */
    private static final boolean DEFER_PROPS_ON_CHURN =
            !"false".equalsIgnoreCase(System.getProperty("yardsite.churn.deferprops", "true"));
    /** 灌数据阶段推迟地物最多这么久（毫秒）：再久也得把草木放出来，不然看着像丢东西。 */
    private static final float DEFER_PROPS_MAX_MS =
            floatProperty("yardsite.churn.deferprops.ms", 2500.0F);
    /**
     * 允许累计的最大平移（模型单位，一格 = 2/columns）：超过就重建一次主几何。
     *
     * <p>1.9 ≈ 122 格（一个窗口是 129 格）。补边块是「一次增量一块」，一百二十格大约 40 MB 显存、
     * 一百多块 draw call —— 都比分摊到每一帧里便宜；再往上铺就比「老实重建一次」贵了。
     * 另外 {@link #edgeMissX} 有「超过一整个窗口就归零」的兜底（那时冻结几何和窗口已经不再
     * 重叠，补边块表达不了，必须重建），所以这个值不能超过 2。
     */
    private static final float DEFER_MAX_MODEL = 1.90F;
    /**
     * 补边：几何冻结 + 矩阵平移之后，新进窗口的那几列/行没有几何 —— 这里现算现画。
     *
     * <p>为什么要补：窗口搬一格 = 整张图平移一格（数据也跟着搬了），所以旧的顶点
     * <b>一个都不用改</b>，只是窗口边上多出一条没画过的窄带。以前那条带就空着
     * （靠 70 ms 一次的整窗重建补上），而整窗重建是 40 万四边形 / 45 ms ——
     * 「拖动永远卡」就是这个。
     *
     * <p>补一条列的代价只有 {@code 129 格 × 约 30 个四边形}，不到 0.5 ms；节流间隔因此
     * 可以从 70 ms 拉到 260 ms（重建次数少四倍），中间画面一点不缺。
     *
     * <p>为什么不靠「移动时压成色片」省这笔钱：作者 2026-11-26 明确要求花草一直完整显示
     * （压成一片在精读里看得很明显）。减细节换流畅那条路已经封了，只能靠补边。
     */
    private int edgeMissX;
    private int edgeMissY;
    /** 这一帧补边画了多少个四边形（诊断）。 */
    private int edgeQuads;
    /** 这一帧烘补丁花了多久（诊断：它不在「每帧建模」里，容易被忽略）。 */
    private long patchBakeNs;
    /** 结构图层：真实结构集的候选位置（这一版只有村庄；大沙盘与精读都不设数量上限，全画）。 */
    private List<dev.yard.site.worldgen.SiteStructureMarker> structureMarkers = List.of();
    private boolean showStructures = true;
    /**
     * 这一帧要画的村庄（收集阶段算好参数，提交阶段按深度插进柱子序列）。
     *
     * <p>以前村庄画在单独的 overlay 层、永远压在柱子上面；现在它和柱子共用一套深度桶，
     * 前面的柱子能挡住它，它也能挡住身后的柱子。
     */
    private VillageDraw[] villageDraws = new VillageDraw[0];
    /** collectVillages 的近选缓冲（跨帧复用，渲染线程专用；容量按需增长）。 */
    private int[] villagePick = new int[0];
    private float[] villagePickDist = new float[0];
    private int villageCount;
    private int markerCount;
    private int[] markerScreenX = new int[0];
    private int[] markerScreenY = new int[0];
    private int[] markerHitRadius = new int[0];
    private dev.yard.site.worldgen.SiteStructureMarker[] markerRefs =
            new dev.yard.site.worldgen.SiteStructureMarker[0];

    /** 一栋待画的村庄。字段都在收集阶段算好，绘制阶段不再做判断。 */
    private static final class VillageDraw {
        float mx;
        float my;
        float base;
        float u;
        float modelBase;
        float plinthBottom;
        float halfW;
        float halfD;
        float mz;
        int rot;
        int alpha;
        int bucket;
        /**
         * 这栋房子脚下那块 tile 的键（0 = 没有块信息，比如旧路径 / 缓存还没建）：
         * 绘制时靠它查「这块的显形动画演完了没有」，没演完就先不画（见 villageRevealMul）。
         */
        long tileKey;
        SurfaceMesh mesh;
        SiteLandmarkModels.Model model;
        SiteVillageTemplates.House house;

        /** 过渡快照用：字段全拷过来（{@code mesh/model/house} 是共享的只读对象，直接引用）。 */
        void copyFrom(VillageDraw o) {
            mx = o.mx;
            my = o.my;
            base = o.base;
            u = o.u;
            modelBase = o.modelBase;
            plinthBottom = o.plinthBottom;
            halfW = o.halfW;
            halfD = o.halfD;
            mz = o.mz;
            rot = o.rot;
            alpha = o.alpha;
            bucket = o.bucket;
            tileKey = o.tileKey;
            mesh = o.mesh;
            model = o.model;
            house = o.house;
        }
    }

    /** 揭示动画的旅社蓝图（null = 不画）；{@code blueprintElapsed} 是蓝图开演了多久。 */
    private SiteBlueprint blueprint;
    private long blueprintElapsed = -1L;
    private float blueprintAlpha = 1.0F;

    /** 上一次点选命中的细格。 */
    int pickCellX;
    int pickCellY;

    // ── 视角 / 显示设置 ──────────────────────────────────────────────────

    /** 拖动转视角：横=方向、竖=俯仰（跟手：往哪拖就往哪转）。 */
    void dragRotate(double dx, double dy, boolean rollMode) {
        if (rollMode) {
            roll += (float) (dx * 0.006);
            yaw += (float) (dy * 0.006);
        } else {
            yaw -= (float) (dx * 0.006);
            pitch = Mth.clamp(pitch - (float) (dy * 0.006), PITCH_MIN, PITCH_MAX);
        }
        yaw = wrap(yaw);
        roll = wrap(roll);
    }

    private static float wrap(float angle) {
        float twoPi = (float) (Math.PI * 2);
        if (angle > Math.PI) return angle - twoPi;
        if (angle < -Math.PI) return angle + twoPi;
        return angle;
    }

    /** 让镜头自己慢慢转（等出生点区块那段时间用）：只改方向，不碰俯仰。 */
    void orbit(float radians) {
        yaw = wrap(yaw + radians);
    }

    /**
     * 这套沙盘相机换成<b>原版视角</b>的方位角（度）：我们的模型空间是 x=东、y=南、z=上，
     * 深度行朝观察者，所以视线在世界里的方位是 {@code (sin yaw, -cos yaw)}（东、南），
     * 也就是原版的 {@code 180° - yaw}。交接给世界坐标那套柱子时用它，视角才不会跳。
     */
    float viewMcYawDegrees() {
        return 180.0F - (float) Math.toDegrees(yaw);
    }

    /** 这套沙盘相机换成原版视角的俯角（度，正=往下看）：{@code pitch} 是从正上方往下量的。 */
    float viewMcPitchDegrees() {
        return Mth.clamp(90.0F - (float) Math.toDegrees(pitch), 5.0F, 85.0F);
    }

    void dragPan(double dx, double dy) {
        panX += (float) dx;
        panY += (float) dy;
    }

    /** 直接指定屏幕平移（进世界前那段动画要让落点一直停在画面正中，不能靠累加）。 */
    void setPan(double x, double y) {
        panX = (float) x;
        panY = (float) y;
    }

    /**
     * 想让某个<b>方块坐标</b>停在画面正中，屏幕平移该是多少：先按给定缩放/柱宽把它的模型坐标
     * 投影成屏幕偏移，再取反号。切层过渡里新沙盘的 pan 每帧随缩放插值重算，所以缩放/柱宽
     * 必须由调用方传进来，不能读此刻的字段值。
     */
    void panToBlock(SiteField field, float blockX, float blockZ, int areaSize,
                    float zoomValue, float widthValue, float[] out) {
        buildRotation();
        float cellX = (blockX - field.centerX()) / (float) field.step()
                + (field.fine() - 1) * 0.5F;
        float cellY = (blockZ - field.centerZ()) / (float) field.step()
                + (field.fine() - 1) * 0.5F;
        float mx = model(field.fine(), cellX) + field.originShiftX();
        float my = model(field.fine(), cellY) + field.originShiftY();
        float sc = areaSize * 0.46F * zoomValue * zoomBoost * widthValue;
        out[0] = -(r[0] * mx + r[1] * my) * sc;
        out[1] = -(r[3] * mx + r[4] * my) * sc;
    }

    void zoomBy(int delta) {
        setZoom(zoom * (delta > 0 ? 1.12F : 1 / 1.12F));
    }

    /**
     * 以屏幕上某一点为不动点缩放（大沙盘滚轮用）。
     *
     * <p>以前只改 zoom，画面是绕「图心」缩放的：一旦平移过，放大时视野会朝图心滑，
     * 鼠标底下的地方反而跑掉，很难对准。这里按缩放倍率反推 pan，让鼠标下的世界点不动。
     */
    void zoomBy(int delta, double anchorX, double anchorY, int areaX, int areaY, int areaSize) {
        float old = zoom;
        setZoom(old * (delta > 0 ? 1.12F : 1 / 1.12F));
        float k = zoom / old;
        if (Math.abs(k - 1.0F) < 1.0E-5F) return;
        float cx = areaX + areaSize * 0.5F;
        float cy = areaY + areaSize * 0.5F;
        panX += (1.0F - k) * ((float) anchorX - cx - panX);
        panY += (1.0F - k) * ((float) anchorY - cy - panY);
    }

    /** 缩放（滚轮、切图动画都走这里），限制在 0.6×~12×。 */
    void setZoom(float value) {
        zoom = Mth.clamp(value, 0.6F, 12.0F);
    }

    /** 回到这张图自己的默认视角（默认缩放按图不同：精读窗口方块少，默认要比大沙盘小）。 */
    void resetView(SiteField field) {
        yaw = DEFAULT_YAW;
        pitch = DEFAULT_PITCH;
        roll = 0.0F;
        zoom = field.defaultZoom();
        panX = 0.0F;
        panY = 0.0F;
    }

    float panX() {
        return panX;
    }

    float panY() {
        return panY;
    }

    /** 窗口中心整格挪走后，把「中心已经替画面走过的那段」加回 pan，画面才不跳。 */
    void shiftPan(double dx, double dy) {
        panX += (float) dx;
        panY += (float) dy;
    }

    /**
     * 屏幕拖动 → 窗口中心该挪多少<b>格</b>（精读用）。先按屏幕缩放折回模型单位，再用当前旋转的
     * 地面两行解回地面两个轴，最后取反号（中心往反方向走，画面才跟着手走）——
     * 所以斜着拉也是顺的，不再是"横一下竖一下"。
     */
    void dragToCells(SiteField field, int areaSize, double dx, double dy, float[] out) {
        float s = scaleOf(areaSize) * widthScale;
        if (s <= 0.0F) {
            out[0] = 0.0F;
            out[1] = 0.0F;
            return;
        }
        float a = (float) (dx / s);
        float b = (float) (dy / s);
        // 地面两行：屏幕 = [r0 r1; r3 r4]·(模型 x,y)（高度那一项对水平拖动没贡献）
        float det = r[0] * r[4] - r[1] * r[3];
        float mx;
        float my;
        if (Math.abs(det) < 1.0E-4F) {
            mx = a;
            my = b;
        } else {
            mx = (r[4] * a - r[1] * b) / det;
            my = (r[0] * b - r[3] * a) / det;
        }
        float cellsPerModel = (field.fine() - 1) * 0.5F;
        out[0] = -mx * cellsPerModel;
        out[1] = -my * cellsPerModel;
    }

    float zoom() {
        return zoom;
    }

    /** 视图切换动画用：过渡期间镜头整体推近/拉远（1 = 正常）。 */
    void setZoomBoost(float boost) {
        zoomBoost = boost;
    }

    /**
     * 柱子宽度：横向撑开的倍数（间距、底板、占地框都跟着走，高度不跟着撑）。
     *
     * <p>因为间距和柱子一起按同倍数拉开，柱子<b>始终正好拼合</b>，不存在互相压住；
     * 高度保持不变，所以倍数大了看着更粗更敦实、小了更细更尖。跟滚轮缩放（整图等比放大）
     * 是两个独立的量。
     *
     * @param scale 0.5 = 收小一半（相对更细高），1 = 原样，2 = 横向撑开一倍（相对更粗矮）
     */
    void setWidthScale(float scale) {
        widthScale = Mth.clamp(scale, 0.5F, 2.0F);
    }

    float widthScale() {
        return widthScale;
    }

    /** 开关顶面的 2×2 小色块（只对一格一柱的精读生效）。 */
    void setMicroTiles(boolean enabled) {
        this.microTiles = enabled;
    }

    /** 开关区块精读里的微缩树/花。 */
    void setShowProps(boolean enabled) {
        this.showProps = enabled;
    }

    /** 过渡期间让新图第一帧就画满（自动衔接用）。 */
    void setInstantColumns(boolean enabled) {
        this.instantColumns = enabled;
    }

    /**
     * 切层过渡开始：把显存里那份几何（就是即将淡出的那张图）<b>接管</b>成快照，
     * 之后过渡期间它只换矩阵 + 整体透明度，不再重建。
     *
     * <p>调用时机：界面刚决定要切层、<b>本帧还没开始画</b>的时候（见 {@code YardSiteScreen}）。
     * 此时显存里装的还是当前这张图最后那一版几何，正好是要淡出的那份。
     * 拿不到干净的一份（显存路径关掉了 / 还没传上去 / 出过错）就什么都不做，
     * 过渡退回原来的「每帧重建」——观感差一些，但不会画错。
     */
    void freezeForTransition() {
        clearSnapshot();
        if (TILE_PATH && GPU_DEPTH && VBO_ENABLED && !vboBroken) {
            // tile 路径：两张图各留各的 tile 缓存（见 tileCaches），旧图过渡期间直接画
            // 自己那套 tile —— 没人动它，零重建，也不需要偷换主 VBO。
            // 村庄/覆盖层照旧深拷贝：下一帧 villageDraws/ovCount 会被新图的收集覆盖。
            copyVillagesAndOverlaysForSnapshot();
            YardSiteLog.debug("切层过渡：旧图 tile 缓存原地画（过渡零重建），"
                    + villageCount + " 栋村庄跟着快照");
            return;
        }
        if (!GPU_DEPTH || !VBO_ENABLED || vboBroken) {
            YardSiteLog.debug("切层过渡：显存路径关着，旧图仍每帧重建");
            return;
        }
        // 刚重建完的那一帧显存里还是旧的：先把它传上去，快照才和画面上这一帧一致
        if (vboDirty && geomValid && geomCount > 0) {
            uploadGeometryToVbo();
        }
        if (vbo == null || !vbo.ready() || vboDirty || !geomValid) {
            YardSiteLog.debug("切层过渡：没有干净的显存几何，旧图仍每帧重建");
            return;
        }
        // 只是换个引用：主缓存腾空，留给新图重建
        snapshotVbo = vbo;
        vbo = null;
        vboDirty = true;
        snapshotField = preparedField;
        YardSiteLog.debug("切层过渡：旧图（"
                + (snapshotField == null ? "?" : snapshotField.label()) + "）几何冻进显存快照，"
                + geomCount + " 顶点，" + villageCount + " 栋村庄，过渡期间零重建");
        copyVillagesAndOverlaysForSnapshot();
    }

    /** 过渡开始那一刻把村庄和覆盖层深拷贝进快照（两条渲染路径共用）。 */
    private void copyVillagesAndOverlaysForSnapshot() {
        // 村庄深拷贝（池子里的对象下一轮就被覆盖了）
        snapshotVillageCount = villageCount;
        if (snapshotVillages.length < villageCount) {
            snapshotVillages = new VillageDraw[Math.max(16, villageCount)];
        }
        for (int i = 0; i < villageCount; i++) {
            VillageDraw src = villageDraws[i];
            VillageDraw dst = snapshotVillages[i];
            if (dst == null) {
                dst = new VillageDraw();
                snapshotVillages[i] = dst;
            }
            dst.copyFrom(src);
        }
        // 覆盖层（坐标是模型空间的，跟着矩阵走）
        snapshotOvCount = ovCount;
        if (snapshotOvValue.length < ovCount * 6) {
            snapshotOvKind = new int[Math.max(64, ovCount)];
            snapshotOvValue = new float[Math.max(64, ovCount) * 6];
            snapshotOvColor = new int[Math.max(64, ovCount)];
        }
        if (ovCount > 0) {
            System.arraycopy(ovKind, 0, snapshotOvKind, 0, ovCount);
            System.arraycopy(ovValue, 0, snapshotOvValue, 0, ovCount * 6);
            System.arraycopy(ovColor, 0, snapshotOvColor, 0, ovCount);
        }
    }

    /** 过渡结束：放掉快照（显存和几份数组）。重复调用无害。 */
    void clearSnapshot() {
        if (snapshotVbo != null) {
            try {
                snapshotVbo.close();
            } catch (Throwable ignored) {
                // 关不掉也就是漏一个 GL 名，下次世界重载会回收
            }
            snapshotVbo = null;
        }
        snapshotField = null;
        snapshotVillageCount = 0;
        snapshotOvCount = 0;
    }

    /** 这一帧的 {@code render} 画的是正在淡出的旧图（界面按过渡方向分别置位/复位）。 */
    void setOutgoingPass(boolean on) {
        this.outgoingPass = on;
    }

    /** 快照在不在（诊断用）。 */
    boolean hasSnapshot() {
        return snapshotVbo != null && snapshotField != null;
    }

    /** 村庄图层：列表和开关。大沙盘/精读各自的显示数量由 {@link #drawStructureMarkers} 判断。 */
    void setStructureMarkers(List<dev.yard.site.worldgen.SiteStructureMarker> markers, boolean show) {
        this.structureMarkers = markers == null ? List.of() : markers;
        this.showStructures = show;
    }

    /** 鼠标悬停命中的村庄模型（没有返回 null）。 */
    dev.yard.site.worldgen.SiteStructureMarker markerAt(double guiX, double guiY) {
        for (int i = 0; i < markerCount; i++) {
            int dx = (int) guiX - markerScreenX[i];
            int dy = (int) guiY - markerScreenY[i];
            int radius = markerHitRadius[i];
            if (dx * dx + dy * dy <= radius * radius) return markerRefs[i];
        }
        return null;
    }

    /**
     * 揭示动画的旅社蓝图。
     *
     * @param elapsedMs 蓝图开演了多久；负数 = 还没开始（不画）
     * @param alpha     整张蓝图的不透明度
     */
    void setBlueprint(SiteBlueprint blueprint, long elapsedMs, float alpha) {
        this.blueprint = blueprint;
        this.blueprintElapsed = elapsedMs;
        this.blueprintAlpha = Mth.clamp(alpha, 0.0F, 1.0F);
    }

    /**
     * 相机状态，交接给下一段动画用（进世界前那段要接着这张图继续推镜头，不能跳）。
     * {@code scale} 是上一帧的屏幕缩放（像素/模型单位），{@code panX/panY} 和它同一套坐标系。
     */
    record View(float yaw, float pitch, float roll, float zoom, float panX, float panY,
                float widthScale, float scale) {
    }

    View snapshot() {
        return new View(yaw, pitch, roll, zoom, panX, panY, widthScale, lastScale);
    }

    /**
     * 沙盘正交画面的旋转三行，摊平成 {@code rows}：{@code [0..2]} = 屏幕 x 行、
     * {@code [3..5]} = 屏幕 y 行、{@code [6..8]} = 朝观察者那一行（只用来排绘制先后）。
     *
     * <p>落成动画开场要接着这张图往透视 morph，正交侧必须和这里<b>一字不差</b>，所以基算在
     * 这一处，别在别的地方再推一遍。
     */
    static void orthoRows(float yaw, float pitch, float roll, float[] rows) {
        Matrix3f rotation = new Matrix3f();
        rotation.identity();
        rotation.rotateZ(roll);
        rotation.rotateX(pitch);
        rotation.rotateZ(yaw);
        float[] raw = new float[9];
        rotation.get(raw);
        rows[0] = raw[0];
        rows[1] = raw[3];
        rows[2] = raw[6];
        rows[3] = raw[1];
        rows[4] = raw[4];
        rows[5] = raw[7];
        rows[6] = raw[2];
        rows[7] = raw[5];
        rows[8] = raw[8];
    }

    void restore(View view) {
        yaw = view.yaw();
        pitch = view.pitch();
        roll = view.roll();
        panX = view.panX();
        panY = view.panY();
        widthScale = view.widthScale();
        setZoom(view.zoom());
    }

    // ── 渲染 ────────────────────────────────────────────────────────────

    /**
     * 画一帧沙盘。
     *
     * <p>缩放、柱宽、平移都由调用方按这一张图传进来：大沙盘 ↔ 精读的自动衔接里两张图
     * 同时画，旧图要保持自己的尺度淡出，新图按匹配好的尺度淡入，不能共用一份相机参数。
     *
     * @param hoverColumn   鼠标所在柱子（-1 = 不在图上）
     * @param selectedCellX 已选落点的细格，没选时传 -1
     * @param zoomValue     这张图这一帧的缩放
     * @param widthValue    这张图这一帧的柱宽倍数
     * @param panOffsetX    这张图这一帧的屏幕平移
     * @param globalAlpha   整张图的不透明度（切换动画用，1.0 = 正常）
     * @param heightScale   整张图的高度比例（切换动画用：旧的压下去、新的长起来）
     */
    void render(GuiGraphics g, SiteField field, int areaX, int areaY, int areaSize, long now,
                int hoverColumn, int selectedCellX, int selectedCellY,
                float zoomValue, float widthValue, float panOffsetX, float panOffsetY,
                float globalAlpha, float heightScale) {
        int hover = hoverColumn;
        int columns = field.columns();
        int per = field.perColumn();
        buildRotation();
        setFaceVisibility();
        renderWidth = widthValue;
        propLod = PROP_LOD_ENABLED && per == 1;
        // 大沙盘：四面全画换旋转零重建；精读窗口：只画两面省钱（见 bakeAllFaces 注释）。
        // 拖动中例外：现在窗口一搬就重建（见下面的说明），大沙盘四面全画是 140 万顶点、
        // 一次 35 ms；只画朝相机的两面直接减半。松手 120 ms 后恢复四面 —— 这段时间不转视角
        // （转视角要松右键），看不出差别。
        boolean dragMoving = lastShiftAt != 0L && now - lastShiftAt < 120L;
        bakeAllFaces = per > 1 && !dragMoving;
        shiftX = field.originShiftX();
        shiftY = field.originShiftY();
        // 亚格平移也算「窗口在动」：不然刚按下拖、还没跨过半格的那几帧会被当成静止，
        // 走普通路径（内容一变就整窗重建 60 ms）—— 作者 2026-11-27 23:4x 报的
        // 「精读刚开始拖还是老一套、拖一段才跟沙盘一样」就有这一段。
        if (shiftX != lastShiftXf || shiftY != lastShiftYf) {
            lastShiftXf = shiftX;
            lastShiftYf = shiftY;
            lastShiftAt = now;
        }
        windowShifted = false;
        liveDraw = false;
        // 深度带端点每帧取一次（每顶点取的话是七十万次接口转发，见 depthNearZ 字段注释）
        depthNearZ = Platform.client().guiDepthNearZ();
        depthFarZ = Platform.client().guiDepthFarZ();
        float scale = scaleOf(areaSize, zoomValue);
        lastScale = scale;
        // 圆边的屏幕半径 ≈ scale（模型 ±1 → ±scale 像素）。0.96×scale 还比面板半宽大不少 =
        // 整圈收边都在画面外 —— 这一帧不需要收边环，把它并回主几何（拖动才是真·零重建）。
        // 台阶墙的「一像素」有多高（模型单位）：竖向投影系数是 scale·|r5|（柱宽撑开只作用于横向），
        // 再折成设备像素。一像素以下的落差在旋转时会 0↔1 像素地闪，见 wall()。
        //
        // |r5| = sin(俯角) 本来随俯仰连续变，但几何是<b>模型空间烘焙</b>的 —— 顶点里没有「屏幕
        // 像素」这个概念，墙一旦抬高就固定住了。上一版把 |r5| 按 1.4 倍一档塞进内容指纹，
        // 于是<b>竖直转</b>每跨一档就重建一次（重建 50 ms + 传显存 100 ms），而水平转一档都不跨 ——
        // 作者实测「水平很顺、竖直非常卡」。现在改成<b>固定参考俯角</b>：
        // 墙的实际像素高度 = WALL_MIN_PX × |r5| / WALL_VERT，随俯仰在 0.55~2.5 px 之间浮动
        // （默认视角 ≈2 px，几乎看不出和旧版的差别），换来竖直转和水平转一样零重建。
        // -Dyardsite.wall.vert 可调：调大 = 墙更薄（俯视更明显），调小 = 更厚（平视更明显）。
        minWall = WALL_MIN_PX <= 0.0F ? 0.0F
                : WALL_MIN_PX / Math.max(1.0E-3F,
                scale * Math.max(0.15F, WALL_VERT) * deviceGuiScale());
        float originX = areaX + areaSize / 2.0F + panOffsetX;
        float originY = areaY + areaSize / 2.0F + panOffsetY;
        // 现算几何（村庄/落点/蓝图）用这一套平移：只有亚格平移，不含拖动冻结偏移（见 shiftLiveGx）
        shiftLiveGx = shiftX * renderWidth;
        shiftLiveGy = shiftY * renderWidth;
        // ── 过渡中的旧图：显存快照 + 一个矩阵，别的什么都不做 ────────────────
        // 见 snapshotVbo 的注释：过渡期间旧图只是变透明（缩放在矩阵里、高度按矩阵的 mz 列折），
        // 顶点一个都不用动。这一条分支把「两张图每帧各重建一次」直接变成两次 draw call。
        if (outgoingPass && TILE_PATH && GPU_DEPTH && VBO_ENABLED && !vboBroken
                && tileCaches.containsKey(field)) {
            // tile 路径：旧图有自己的 tile 缓存，直接画它（没人动它），不需要偷换主 VBO
            renderTilesOutgoing(g, field, scale, originX, originY, globalAlpha, heightScale);
            return;
        }
        if (outgoingPass && GPU_DEPTH && snapshotVbo != null && snapshotField == field) {
            renderSnapshot(g, field, scale, originX, originY, globalAlpha, heightScale);
            return;
        }
        // 「画面在动」只看相机（旋转/缩放/平移），不看数据。
        // 以前用「几何缓存没命中」当在动的判据：后台采样每交一批柱子都会让指纹变一次，
        // 于是手一停、采样还在跑，就一直被当成「拖动中」—— 降级状态挂在屏幕上不恢复
        // （2026-11-26 作者报「有些角度看得到树、有些角度看不到」）。
        long cam = 0x2545F4914F6CDD1DL;
        for (int i = 0; i < 9; i++) cam = cam * 31 + Float.floatToIntBits(r[i]);
        cam = cam * 31 + Float.floatToIntBits(scale);
        cam = cam * 31 + Float.floatToIntBits(originX);
        cam = cam * 31 + Float.floatToIntBits(originY);
        cam = cam * 31 + Float.floatToIntBits(shiftX);
        cam = cam * 31 + Float.floatToIntBits(shiftY);
        cam = cam * 31 + Float.floatToIntBits(renderWidth);
        motionFrames = (cam == camSignature) ? 0 : Math.min(motionFrames + 1, 1000);
        camSignature = cam;
        // 地物的「屏幕外剔除」已经删掉了（见 drawProp）：那个判据依赖视角和屏幕原点，
        // 而几何现在是模型空间烘焙、视角变化不重建 —— 内容跟着视角变就等于缓存失效。
        // 实测被剔掉的实例只有十几个，省不下什么。盒子计数还留着（诊断行用）。
        propBoxes = 0;
        edgeQuads = 0;
        patchBakeNs = 0L;
        // 柱子够大才拆 2×2 微色块：512 档一根柱子才两三个像素，拆了只是白花面数。
        // 这里<b>不看</b>画面在不在动：以前「动的时候合成一整块」会让画面在动/静之间
        // 换一套画法（作者 2026-11-26 报：移动时是一整块像素、静止又变回 2×2）。
        boolean micro = microTiles
                && scale * (2.0F / columns) * renderWidth >= 8.0F;
        // tile 化几何路径（默认开；-Dyardsite.tiles=off 退回「冻结 + 补丁块」旧路径）
        boolean tilePath = TILE_PATH && GPU_DEPTH && VBO_ENABLED && !vboBroken;
        tileGeometryLive = tilePath;

        depthZMin = Float.MAX_VALUE;
        depthZMax = -Float.MAX_VALUE;
        // ovCount 不在这里清零：静止帧命中缓存时主循环不跑，上一帧记的树影/高亮还要
        // 原样重放到第二批（见下面的 geomHit / vboDraw 分支）
        long tCollect0 = System.nanoTime();
        collect(field, now, columns, per, heightScale);
        statCollectNs = System.nanoTime() - tCollect0;
        // 深度带要在 collect 之后算：它要用「这一帧的冻结偏移」（窗口搬动的量），
        // 而偏移是在 collect 里累加的。算早了，拖动时深度带会滞后一帧 —— 拖得远的时候
        // 几何的远端会跑出深度带被远裁剪面切掉（表现为「拖远了远处整片没了」）。
        computeDepthRange();
        // sortByDepth 的产物（sorted 深度序）只有旧路径的合并提交循环消费 ——
        // tile 路径靠 GPU 深度测试，两个 65536 桶数组的 fill + 散布（1-2 ms/帧）不用付。
        // 里面的 colBucket 也只有 addProp 的 minBucket 用，而 propBucket 只喂 sortProps ——
        // tile 路径整条都不需要（见下面 sortProps 的跳过）。
        if (!tilePath) sortByDepth(columns);

        // ── 刚打开这张图：先只长地形，草木花留到最后一次性补上 ────────────────
        // 采样是一批一批进来的，每进一批签名就变 → 每帧整窗重建（40 万四边形、45 ms）
        // 再传显存（35 ms），这就是「刚开始加载沙盘很卡」。这一段（从换图到全部准备完、
        // 渐入走完，最多 2.5 秒）先不放地物：地物占四边形六成，重建掉到十几毫秒。
        //
        // 只在<b>换图</b>那一波生效：缩放/拖动也会让一批柱子重新准备，但那是用户主动在动，
        // 绝不能把花草藏起来（作者要求拖动时花草一直完整显示）。
        long nowNs = System.nanoTime();
        boolean interacting = lastShiftAt != 0L && now - lastShiftAt < 400L;
        if (field != revealField) {
            revealField = field;
            revealStartNs = nowNs;
        }
        if (revealStartNs != 0L) {
            // 注意第一个条件：<b>一列都还没好</b>的时候不能算「已经安定」。
            // 换图后的头几帧就是这个状态（采样还没吐第一格），上一版判成 settled →
            // revealStartNs 立刻归零 → 「灌数据阶段先不放地物」整段从来没生效过。
            // 日志实证：大沙盘第一次加载时 63 ms 建模 + 475510 个地物四边形全在，
            // 一帧 84~133 ms，13 fps —— 作者 2026-11-27 报的「沙盘第一次加载也卡」就是这个。
            boolean settled = readyColumns > 0 && preparedThisFrame == 0 && prepPending == 0
                    && fadingColumns == 0;
            if (settled || nowNs - revealStartNs > (long) (DEFER_PROPS_MAX_MS * 1.0E6F)) {
                revealStartNs = 0L;
            }
        }
        // 只对<b>大沙盘换图</b>这一波推迟地物：精读是「这块地已经采到了，放大看看」，
        // 把树木藏起来再突然补上反而是两种观感；拖动更是作者明确要求花草一直完整显示。
        propsDeferred = DEFER_PROPS_ON_CHURN && revealStartNs != 0L && !interacting && per != 1;
        if (tilePath) {
            // tile 路径地物跟柱子一起按块烘：加载时地物随地形同步出现，不需要整体推迟
            // （旧路径推迟地物是因为「每帧整窗重建扛不住六成的地物四边形」，tile 化后不存在）
            propsDeferred = false;
        }

        // 先把已经积攒的 GUI（背景、按钮、上一张过渡图）提交掉，然后<b>把深度缓冲清干净</b>。
        //
        // 为什么必须清：`RenderType.GUI` 的 CompositeState 带 `COLOR_DEPTH_WRITE`，
        // 它的 setup 会强制 `RenderSystem.depthMask(true)` —— 我们设的 false 会被覆盖。
        // 于是背景那几层（GUI 平面）照样把深度写进缓冲，沙盘在远侧，LEQUAL 比较直接整片被拒。
        // 实测日志：几何全提交了（56111 个四边形），画面上什么都没有。
        // 清一次深度，沙盘就从 1.0 开始比较，背景也不再挡它。
        if (GPU_DEPTH) {
            // 背景层先提交掉：写不写深度无所谓，下面马上清
            RenderSystem.depthMask(false);
            g.flush();
            // 清深度必须绕过 GlStateManager 的状态缓存：Embeddium/Oculus 这类自己管 GL 状态的
            // mod 会把真实写掩码留在 false 而缓存还是 true —— depthMask(true) 被当成「已是 true」
            // 跳过，glClear 受真实写掩码限制清了个寂寞，地形整批被上一帧残留的深度拒掉
            // （1.20.1 实测：寄存器读数全对、几何全提交、画面全空；清完像素回读还是 1.0）。
            // 直接发 GL 调用把真实写掩码打开再清，最后把缓存对齐回 true。
            org.lwjgl.opengl.GL11.glDepthMask(true);
            if (!NO_CLEAR) {
                org.lwjgl.opengl.GL11.glClear(org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT);
            }
            com.mojang.blaze3d.platform.GlStateManager._depthMask(true);
        }

        VertexConsumer consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));

        // ── 柱子、地物按深度合并提交 ─────────────────────────────────────
        // 一根柱子是一个整体事件（顶面 + 侧壁 + 高亮），地物是各自独立的实例事件。
        // 两者都用「自己脚下位置」的深度桶，从远到近合并：
        // 地物在柱子后面 → 先画它、后画整根柱子；在前面 → 后画。
        //
        // 视角决定「画哪几个面」的判据已经全部去掉了（见 box() 的注释）：几何与视角无关，
        // 旋转只换矩阵。深度测试开着，提交顺序只影响批处理效率，不影响遮挡结果。
        int reefCells = columns * columns;
        if (reefStamp.length < reefCells) {
            reefStamp = new int[reefCells];
            reefStart = new int[reefCells];
            reefNum = new int[reefCells];
            reefStampNow = 1;
        }
        if (++reefStampNow == 0) {
            Arrays.fill(reefStamp, 0);
            reefStampNow = 1;
        }
        reefCount = 0;
        int selectedColumn = selectedCellX >= 0 ? columnOf(field, selectedCellX, selectedCellY) : -1;
        float selectedTop = selectedColumn >= 0 ? tops[selectedColumn] : -1.0F;
        // ── 静止帧快速通道（tile 路径）：地物索引与村庄收集的输入都没变时，
        // 直接复用上一帧的结果。大沙盘稳态这两项 ≈ 1.5-4.5 ms/帧，静止时纯白付。
        // 失效源全部进指纹：新准备列、配色/密度版本、开关、propsDeferred、
        // 过渡 alpha/高度、窗口中心、结构标记列表、渐入列（村庄的地基跟着柱顶走）。
        boolean propsFresh = false;
        boolean villagesFresh = false;
        if (tilePath && !propsDeferred) {
            long propsSig = 0x2545F4914F6CDD1DL;
            propsSig = propsSig * 31 + SiteEditorPrefs.version();
            propsSig = propsSig * 31 + (showProps ? 1 : 0);
            propsSig = propsSig * 31 + System.identityHashCode(field);
            propsSig = propsSig * 31 + preparedThisFrame;
            propsFresh = propsSig == lastPropsSig && lastPropsValid;
            lastPropsSig = propsSig;
            lastPropsValid = true;

            long vilSig = 0x9E3779B97F4A7C15L;
            vilSig = vilSig * 31 + (showStructures ? 1 : 0);
            vilSig = vilSig * 31 + Float.floatToIntBits(globalAlpha);
            vilSig = vilSig * 31 + Float.floatToIntBits(heightScale);
            vilSig = vilSig * 31 + field.centerX();
            vilSig = vilSig * 31 + field.centerZ();
            vilSig = vilSig * 31 + System.identityHashCode(field);
            vilSig = vilSig * 31 + System.identityHashCode(structureMarkers);
            vilSig = vilSig * 31 + structureMarkers.size();
            vilSig = vilSig * 31 + fadingCount;
            vilSig = vilSig * 31 + preparedThisFrame;
            villagesFresh = vilSig == lastVillagesSig && lastVillagesValid;
            lastVillagesSig = vilSig;
            lastVillagesValid = true;
        }
        if (propsDeferred) {
            // 灌数据阶段地物根本不会进几何，就别再「收集 + 排序」它们了：
            // 精读一屏几万个地物实例，光排序就是每个菜单帧几毫秒。索引置空，
            // 补边块那条路也不会画出残留的地物。
            propCount = 0;
            indexPropsByColumn(columns);
            statPropsNs = 0L;
        } else if (propsFresh) {
            // 复用上一帧的 propCount / propColStart / propColOrder
            statPropsNs = 0L;
        } else {
            long tProps0 = System.nanoTime();
            collectProps(field);
            statPropsNs = System.nanoTime() - tProps0;
            // sortProps 的产物（propSorted 深度序）只有旧路径的合并提交循环消费；
            // tile 路径按列索引取地物（propColOrder），深度遮挡交给 GPU —— 不白付这份排序
            if (!tilePath) sortProps();
        }
        // 视线焦点（图区中心对应的世界方块）：村庄不再按数量截断，这个焦点只留给
        // 「近的先建」的排序（同名悬停的先后），以及后续可能的按距离弱化
        float fdx = (areaX + areaSize * 0.5F - originX) / scale;
        float fdy = (areaY + areaSize * 0.5F - originY) / scale;
        float fmx = (fdx * r[0] + fdy * r[3]) / widthScale - shiftX;
        float fmy = (fdx * r[1] + fdy * r[4]) / widthScale - shiftY;
        float focusCellX = (fmx + 1.0F) * 0.5F * (field.fine() - 1);
        float focusCellZ = (fmy + 1.0F) * 0.5F * (field.fine() - 1);
        float focusBlockX = field.centerX() + (focusCellX - (field.fine() - 1) * 0.5F)
                * (float) field.step();
        float focusBlockZ = field.centerZ() + (focusCellZ - (field.fine() - 1) * 0.5F)
                * (float) field.step();
        // 首载灌数据期里 villagesFresh 指纹每帧都失效（preparedThisFrame/fadingCount 在变），
        // collectVillages 全量收集（markers 扫描 + 模板挑选）会跟着每帧跑 —— 静止灌数据时
        // 降频到每 8 帧一次；拖动中绝不降频：村庄模型坐标跟着窗口原点走，降频就追不上
        // 地图，表现为拖动时村庄和地形错位（30 号文档 §10）
        if (!villagesFresh && (revealStartNs == 0L || interacting
                || (frameCountSinceLog & 7) == 0)) {
            long tVil0 = System.nanoTime();
            collectVillages(field, globalAlpha, originX, originY, scale, focusBlockX, focusBlockZ);
            statVillagesNs = System.nanoTime() - tVil0;
        } else {
            statVillagesNs = 0L;
        }

        // ── 几何：tile 化（默认）或旧路径 ────────────────────────────────
        // tile 路径没有「冻结/补丁/收尾重建」这些状态，几何 = 可见 tile 集合的差分；
        // 旧路径整段搬进 renderLegacyGeometry，行为不变（-Dyardsite.tiles=off 可回退对比）。
        long t0 = System.nanoTime();
        int quads;
        if (tilePath) {
            quads = renderTileGeometry(field, columns, per, now, micro, globalAlpha,
                    selectedCellX, selectedCellY, selectedColumn, selectedTop,
                    originX, originY, scale, consumer);
        } else {
            quads = renderLegacyGeometry(field, columns, per, consumer, originX, originY,
                    scale, micro, globalAlpha, heightScale, widthValue, now, nowNs,
                    interacting, selectedCellX, selectedCellY, selectedColumn, selectedTop);
        }
        long buildNs = System.nanoTime() - t0;

        // ── 第一层：开深度测试 + 深度写入，交给 GPU 逐像素判前后 ─────────
        // 不再靠「从远到近的提交顺序」假装遮挡：两个物体深度接近时（地物挨着地物、
        // 地物贴着柱子、村庄跨柱子），顺序排序在某个视角会整体翻转，一过临界角就突变。
        // 现在每个顶点在 vertex() 里带正确的投影深度，GPU 用 LEQUAL 比较，转多少度都不会反过来。
        //
        // 注意不能用 g.flush()：它的第一行就是 RenderSystem.disableDepthTest()，会把测试关掉。
        // 用 bufferSource.endBatch(RenderType.gui()) 只提交这批四边形，文字等其它类型留给
        // 后面的 flush（那时深度测试是关的，文字照常压在最上面）。
        // 深度写完之后立刻关掉写入：后面第二层的标注不该再改深度缓冲。
        // 柱面都是单面条片，绕序在任意角度下没法保证都对 → 背面剔除关掉。
        long t1 = System.nanoTime();
        gpuQueryStart();
        RenderSystem.disableCull();
        if (GPU_DEPTH) {
            // 不透明的柱子/地物/村庄：写深度（沉水的珊瑚水下部分被它挡掉）
            RenderSystem.depthMask(true);
            // 显存回放帧没有往 buffer 里写任何东西，这句是空操作（底板/选中框 tile 路径会写）
            g.bufferSource().endBatch(RenderType.gui());
            if (tilePath) {
                // tile 几何：逐块一次 draw call，每块自己的矩阵（世界锚定平移）+ 整体透明度。
                // 拖动 = 新 tile 烘一块画一块，主几何永远不需要重建。
                quads += drawTileSet(field, scale, originX, originY, globalAlpha, heightScale, now);
            } else if (statVboDraw) {
                // 顶点已经在显存里：一次 draw call 画完整个沙盘。
                // 顶点是<b>模型空间</b>坐标，旋转/缩放/平移/深度归一全在这个矩阵里算。
                org.joml.Matrix4f mv = screenMatrix(scale, originX, originY);
                vbo.draw(mv);
                // 补丁块（拖动后新进窗口的列、重建时没采到的洞）用同一个矩阵一起画
                drawEdgeBlocks(mv);
            }
            // 主几何是「上次重建那一刻的窗口」，窗口搬了几格后靠矩阵平移顶上；
            // 新进窗口的那几列由上面的补边块补上 —— 所以拖动期间<b>一次都不重建</b>。
            RenderSystem.depthMask(true);
            consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
            // ── 村庄（地形之后单独一批）──────────────────────────────────
            // 每帧现画、不进缓存（见上面的注释）。放在地形之后：淡入时半透明要压在地形上混合；
            // 遮挡由深度测试负责 —— 地形已经把深度写好了，被柱子挡住的房子自然出不来。
            // liveDraw：坐标是按本帧窗口现算的，平移只能算亚格那一段（见 shiftLiveGx）。
            liveDraw = true;
            for (int v = 0; v < villageCount; v++) {
                // 等脚下那块地的显形动画演完再出来（见 villageRevealMul）
                float vMul = villageRevealMul(field, villageDraws[v]);
                if (vMul <= 0.004F) continue;
                drawVillage(consumer, originX, originY, scale, villageDraws[v], vMul);
            }
            liveDraw = false;
            g.bufferSource().endBatch(RenderType.gui());
            // ── 覆盖层：群系高亮 / 水面薄膜（平面类）──────────────────────────
            // 照常测深度：它们是「涂在地块上的色」，被前面的山挡住就该看不见。
            RenderSystem.depthMask(false);
            consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
            quads += tilePath
                    ? replayTileOverlays(field, consumer, originX, originY, scale, globalAlpha)
                    : replayOverlays(consumer, originX, originY, scale);
            g.bufferSource().endBatch(RenderType.gui());
            RenderSystem.depthMask(false);
        } else {
            quads += replayOverlays(consumer, originX, originY, scale);
            RenderSystem.depthMask(false);
            g.flush();
        }

        // 第二层：旅社蓝图、悬浮高亮 —— 这些是「界面标注」，压在最上面是对的。
        // 村庄不在这里：它每帧现画，走 GPU 深度时紧接在地形之后单独一批（见上面）。
        // 选中的落点框 + 金色立柱也不在这里：它们烘焙进地形几何，跟着柱子一起按深度合并。
        overlayPass = true;
        // 蓝图和悬浮框都是「按本帧窗口现算」的坐标（蓝图按世界方块、悬浮格按本帧列号），
        // 平移同样只能算亚格那一段
        liveDraw = true;
        VertexConsumer overlay = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
        if (blueprint != null && blueprintElapsed >= 0L && blueprintAlpha > 0.0F) {
            drawBlueprint(overlay, originX, originY, scale, field);
        }

        if (hover >= 0 && hover < columns * columns && tops[hover] >= 0.0F) {
            quadFlat(overlay, originX, originY, scale, edgeX0[hover], edgeX1[hover],
                    edgeY0[hover], edgeY1[hover], tops[hover] + 0.006F,
                    ((int) (0x4C * globalAlpha) << 24) | 0xFFFFFF);
        }
        liveDraw = false;
        g.flush();
        overlayPass = false;
        // 圆形窗口（见 drawWindowMask）：关深度画在地形之上，圆外一律盖回底色。
        // 淡出的旧图不画遮罩 —— 它是半透明叠在新图上的，遮罩会把新图一起盖掉。
        if (!outgoingPass) {
            drawWindowMask(g, originX, originY, scale);
        }
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        gpuQueryEnd();
        long flushNs = System.nanoTime() - t1;

        // 每两秒一条的帧统计只给开发用（-Dyardsite.debug=true）；关着时连 GC 计数都不去查，
        // 也别每帧拼那串字符串 —— 这个是渲染热路径，一帧一帧地拼下来是白花的钱。
        if (YardSiteLog.debugEnabled() && now >= nextLogAt) {
            nextLogAt = now + 2000L;
            int frames = frameCountSinceLog;
            long gcCount = gcTotal();
            long gcTime = gcMillis();
            YardSiteLog.debug("沙盘(" + field.label() + ")：柱子 "
                    + (statGeomHit ? geomReadyColumns : readyColumns)
                    + "/" + columns * columns
                    // 待备 = 已经采到但这一帧没轮上准备的（分摊准备，见 PREPARE_BUDGET_NS）
                    + (prepPending > 0 ? "（待备 " + prepPending + "）" : "") + "，宽度 ×"
                    + String.format(java.util.Locale.ROOT, "%.2f", renderWidth) + "，四边形 " + quads
                    + "，顶点 " + (quads * 4) + "，每帧建模 " + (buildNs / 1_000_000L) + " ms"
                    + (tilePath ? "（tile 烘 " + tileBakedThisFrame + "/画 " + tileDrawnThisFrame
                    + " 块）"
                    : statVboDraw ? "（显存回放·矩阵）"
                    : statGeomHit ? "（几何缓存回放）" : "")
                    + "，collect " + (statCollectNs / 1_000_000L) + " ms"
                    + "（地物收集 " + (statPropsNs / 1_000_000L) + " ms，村庄收集 "
                    + (statVillagesNs / 1_000_000L) + " ms，patch 队列 " + patchCount + "）"
                    + "，每帧上传绘制 " + (flushNs / 1_000_000L) + " ms"
                    + "，沙盘GPU " + (gpuNs < 0L ? "?" : String.format(java.util.Locale.ROOT, "%.1f", gpuNs / 1.0E6)) + " ms"
                    + (tilePath ? "" : "，其中地物 " + statQuadsProp
                    + "（" + (statGeomHit ? "几何命中" : "几何重建") + "）")
                    + "，村庄 " + villageCount + " 个（每帧现画）"
                    + (lastUploadNs < 0L ? "" : "，上次传显存 "
                    + (lastUploadNs / 1_000_000L) + " ms")
                    + "，结构地物 盒" + propBoxes
                    + (tilePath
                    ? "，tile " + tileCaches.size() + " 图/" + cacheTileCount(field)
                    + " 块（烘 " + tileBakedThisFrame + "/patch " + tilePatchedThisFrame
                    + "/重烘 " + tileRebakedThisFrame + "/弃 " + tileFreedThisFrame
                    + "/脏 " + tileDirtyCount(field)
                    + (tileGrownThisFrame > 0 ? "/长 " + tileGrownThisFrame : "")
                    + "/队列 " + tileQueueLen
                    + (tileEmptyQueued > 0 ? "/空 " + tileEmptyQueued : "")
                    + "/烘耗 " + String.format(java.util.Locale.ROOT, "%.2f",
                    tileBakeNsThisFrame / 1.0E6) + "ms"
                    + "，淡入 " + (Platform.client().fadeShaderReady()
                    ? (columnRevealNow ? "逐柱" : "块") : "块(无着色器)")
                    + "/GPU " + (Platform.client().fadeShaderReady() ? "开" : "关")
                    + (columnRevealNow ? "/铺开 " + Math.round(COLUMN_SWEEP_SEC * 1000.0F) + "ms"
                    + "/单根 " + columnFadeMsOf(per) + "ms"
                    + "/圈 " + currentRevealLayer() + "/" + COLUMN_LAYERS
                    + "/漏 " + pendingGeomCols
                    + "/坏时刻 " + revealBadBorn : "") + "）"
                    + (columnRevealNow ? "，块图 " + tileShapeMap(field) : "")
                    : "")
                    + (edgeQuads > 0 ? "，补丁 " + edgeQuads + " 四边形（"
                    + (patchBakeNs / 1_000_000L) + " ms）" : "")
                    // 冻结平移 + 补丁块数：拖动时几何一次都不重建，靠这两样顶着
                    + (statGeomHit && (edgeMissX != 0 || edgeMissY != 0 || !edgeVbos.isEmpty()
                    || patchNeedCells > 0)
                    ? "，冻结 " + Math.max(Math.abs(edgeMissX), Math.abs(edgeMissY))
                    + " 格/上限 " + statFreezeLimit + " 格/补丁块 " + edgeVbos.size() + " 块"
                    + (patchNeedCells > 0 ? "（这帧待补 " + patchNeedCells + " 格）" : "") : "")
                    + (propsDeferred ? "，灌数据（暂不放地物）" : "")
                    + (statFrozenDrag ? "，拖动冻结（矩阵平移）" : "")
                    + "，帧数 " + frames + "（约 " + (frames * 1000L / 2000L) + " fps）"
                    // 帧时间分解：间隔 = 真实帧时间；本屏 = YardSiteScreen.render；沙盘 = 其中画地形那层
                    + "，帧间隔 " + SiteFrameStats.ms(SiteFrameStats.intervalNs)
                    + " ms（本屏 " + SiteFrameStats.ms(SiteFrameStats.screenNs)
                    + "，沙盘 " + SiteFrameStats.ms(SiteFrameStats.mapNs)
                    + "，建面片 " + SiteFrameStats.ms(SiteFrameStats.pumpNs) + "）"
                    + "，GC 这 2 秒 +" + (gcCount - lastLogGcCount) + " 次/+"
                    + (gcTime - lastLogGcMillis) + " ms"
                    + "，缩放 " + String.format(java.util.Locale.ROOT, "%.2f", zoom)
                    // 诊断：几何落在屏幕哪儿、GL 状态是什么（整行只在 -Dyardsite.debug=true 时拼）
                    + "，原点 " + String.format(java.util.Locale.ROOT, "%.1f,%.1f", originX, originY)
                    + "，缩放px " + String.format(java.util.Locale.ROOT, "%.1f", scale)
                    + "，深度测试 " + org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_DEPTH_TEST)
                    + "，剔除 " + org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_CULL_FACE)
                    + "，混合 " + org.lwjgl.opengl.GL11.glIsEnabled(org.lwjgl.opengl.GL11.GL_BLEND)
                    + "，GPU深度 " + (GPU_DEPTH ? "开" : "关")
                    + (GPU_DEPTH ? (OLD_BAND ? "/老带" : "/负带") + (NO_CLEAR ? "/不清深度" : "") : "")
                    + "，深度写 " + org.lwjgl.opengl.GL11.glGetBoolean(org.lwjgl.opengl.GL11.GL_DEPTH_WRITEMASK)
                    + "，深度函数 " + org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_DEPTH_FUNC)
                    + "，清深度 " + String.format(java.util.Locale.ROOT, "%.2f",
                    (float) org.lwjgl.opengl.GL11.glGetDouble(org.lwjgl.opengl.GL11.GL_DEPTH_CLEAR_VALUE))
                    + framebufferProbe(originX, originY)
                    + "，guiZ " + String.format(java.util.Locale.ROOT, "%.0f~%.0f",
                    depthZMin == Float.MAX_VALUE ? 0.0F : depthZMin,
                    depthZMax == -Float.MAX_VALUE ? 0.0F : depthZMax));
            frameCountSinceLog = 0;
            lastLogGcCount = gcCount;
            lastLogGcMillis = gcTime;
            revealBadBorn = 0;      // 坏时刻计数按 2 秒周期清零，诊断行报的是这段时间的总数
        }
        frameCountSinceLog++;
    }

    /**
     * 旧渲染路径（{@code -Dyardsite.tiles=off}）的几何一轮：三指纹判「缓存命中 / 拖动冻结 /
     * 收尾重建」，重建帧把柱子和地物按深度合并提交并录入 geomPos，之后回放或传显存。
     *
     * <p>2026-11-28 tile 化重构时整段从 {@code render} 原样搬出，行为一字未改 ——
     * 只有帧计时（t0/buildNs）挪到了调用方；quadsProp 等诊断值改存到 stat* 字段
     * （诊断行在调用方拼，拿不到这里的局部变量）。
     */
    private int renderLegacyGeometry(SiteField field, int columns, int per,
                                     VertexConsumer consumer, float originX, float originY,
                                     float scale, boolean micro, float globalAlpha,
                                     float heightScale, float widthValue, long now,
                                     long nowNs, boolean interacting,
                                     int selectedCellX, int selectedCellY,
                                     int selectedColumn, float selectedTop) {
        // ── 冻结偏移：距上次整窗重建，窗口一共搬了多少格 ─────────────────────
        // deferCell 在 shiftColumnCache 里累加、重建时归零。窗口往 +x 搬 dx 格时
        // deferCell 变负，所以 edgeMissX = +dx（= 新露出来的是右边）。
        // 这两个值只用于「判断在不在拖动」和诊断 —— 补丁块找缺口不再靠它，
        // 而是查 colDrawn（见 updatePatchBlocks）。
        float cellModel = deferCellStep;
        if (cellModel <= 0.0F) cellModel = 2.0F * Math.max(1, per) / Math.max(1, field.fine() - 1);
        edgeMissX = Math.round(-deferCellX / cellModel);
        edgeMissY = Math.round(-deferCellY / cellModel);

        // ── 几何缓存（模型空间烘焙）──────────────────────────────────────
        // 缓存的是「模型空间坐标」：柱子、地物只由数据/配色/柱宽/透明度/缩放档位决定，
        // <b>视角、缩放、屏幕原点、精读平移都不在里面</b>。它们只改画的时候那一个矩阵
        // （见 {@link #screenMatrix}）——所以旋转、缩放、拖动全都只发一次 draw call。
        //
        // 能做到这一点的前提是「画哪几个面」不再跟视角走（见 box() / 侧壁）：几何本身
        // 与相机无关，顶点一个都不用重算。签名放在 collect* 之后算：柱子/地物数量这些
        // 「结果」任何一项变了都不复用。
        long shapeSig = shapeSignature(columns, scale, globalAlpha, heightScale, micro,
                selectedCellX, selectedCellY);
        // 「画法」那一半指纹：它没变 = 这一帧的差异只是「又采到几根柱子 / 渐入走到哪一步」
        long contentSig = contentSignature(scale, globalAlpha, heightScale, micro,
                selectedCellX, selectedCellY);
        long styleSig = styleSignature(scale, globalAlpha, heightScale, micro,
                selectedCellX, selectedCellY);
        boolean geomHit = geomValid && geomShapeSig == shapeSig;
        // ── 拖动：<b>主几何冻结、只换矩阵</b>（2026-11-27 22:3x 重做）──────────
        // 上一版是「窗口一搬就整窗重建」，画面终于对了，但每次拖动要重新生成 180 万顶点：
        // 日志实证 47~61 ms 建模 + 13 ms 传显存，帧间隔 65~93 ms（15~19 fps）。
        //
        // 而其中 95% 是<b>地物</b>（四边形 469k 里 445k 是草木花）。它们在窗口平移时
        // 位置只跟着整体挪 —— 模型空间烘焙的几何 + 一个平移矩阵本来就是对的。
        // 真正跟窗口位置绑定的只有屏幕空间的圆形遮罩（见 drawWindowMask），
        // 那也正是上一版「外围黑圈不消失」的根源。
        //
        // 现在「窗口」彻底离开几何，改由每帧的屏幕空间遮罩负责（见 drawWindowMask）：
        //   · 拖动 = 换矩阵（零重建）+ 重烘收边环（约 7%，3~4 ms）+ 补新进窗口的格子；
        //   · 停手 300 ms 后收尾重建一次（把补丁合进主几何，让块释放）。
        // 这才是「不砍显示」还能拖动流畅的做法 —— 显示一点没少。
        boolean vboUsable = GPU_DEPTH && VBO_ENABLED && !vboBroken && vbo != null && vbo.ready();
        boolean canVbo = vboUsable;
        boolean frozenDrag = false;
        // ── 冻结上限 ─────────────────────────────────────────────────────────
        // 以前这条要算「画面能看见窗口的多大一块」，因为补丁块会露在画面里（半透明、颜色对不上）。
        // 现在窗口是屏幕空间遮罩（见 drawWindowMask）、补丁块完全不透明，露出来也看不出接缝，
        // 所以硬约束只剩「补丁补得过来」：窗口搬一格就要新补一整列（columns 格），
        // 搬太多就跟不上采样了。取 50% 窗口宽，超过就老实重建一次
        // （重建一次是 30 ms 建模 + 30 ms 传显存，能少一次就少一次）。
        int freezeLimit = Math.max(10, columns / 2);
        int deferCells = Math.max(Math.abs(edgeMissX), Math.abs(edgeMissY));
        // 「还在拖动这一口气里」：这一帧搬了窗口，或者上一帧搬过还没收尾。
        // 后者很关键：亚格平移的帧（鼠标还在动、但没跨过半格）如果按指纹判，会因为
        // 「新采到的柱子还在渐入」而每帧重建 —— 表现就是「一帧冻、一帧卡」。
        boolean inDrag = windowShifted || deferCells != 0 || interacting;
        boolean freezeOk = vboUsable && geomValid && geomStyleSig == styleSig && !edgeStuck
                && edgeVbos.size() < EDGE_MAX_BLOCKS && deferCells <= freezeLimit;
        if (inDrag && freezeOk) {
            geomHit = true;
            frozenDrag = windowShifted;
            // 冻结这一帧也要把指纹对齐到「当前」：几何确实是这份（平移后等价），
            // 而下一帧大概率是「亚格平移、没有整窗搬移」，那时走的是指纹命中这条路。
            geomShapeSig = shapeSig;
            // 故意<b>不</b>对齐 contentSig：这一口气里新采到的东西没烘进几何，
            // 停手后的收尾重建要靠它把补丁并回主几何。
            geomStyleSig = styleSig;
        } else if (windowShifted) {
            geomHit = false;
        }
        // ── 内容在变（灌数据/渐入）：别每帧重建（见 BUILD_HOLD_MS）─────────────
        if (!geomHit && geomValid && !windowShifted && BUILD_HOLD_MS > 0.0F
                && (nowNs - lastRebuildNs) < (long) (BUILD_HOLD_MS * 1.0E6F)) {
            geomHit = true;
        }
        // ── 停手之后收尾重建一次 ───────────────────────────────────────────────
        // 冻结期间：新进窗口的格子靠补丁块补（alpha 是「全不透明」，没有渐入），
        // 采到的洞也靠补丁。停手 300 ms 后重建一次，把这些都合进主几何 ——
        // 补丁块全释放、draw call 回到 1 个。只做一次（重建后 deferCell 归零，判据不成立）。
        if (geomHit && !windowShifted && !interacting && lastShiftAt != 0L
                && now - lastShiftAt > SETTLE_REBUILD_MS
                && (deferCellX != 0.0F || deferCellY != 0.0F)) {
            geomHit = false;
        }
        if (!geomHit) {
            // 要（重）建了：冻结偏移归零 —— 这一帧的几何就是按当前窗口烘焙的
            // 补边块整批作废（主 VBO 重建后已经包含全部内容）
            clearEdgeBlocks();
            deferCellX = 0.0F;
            deferCellY = 0.0F;
            lastRebuildNs = System.nanoTime();
            }
        // 投影用的平移 = 亚格平移 + 冻结偏移（几何烘焙里两者都没有，全在矩阵里）
        shiftGx = (shiftX + deferCellX) * widthValue;
        shiftGy = (shiftY + deferCellY) * widthValue;
        // 形状稳定、而显存里那份还是旧形状：先传上去（不用等画面完全停下，
        // 否则「刚转完视角就拖动」会一帧一帧地重建）
        if (geomHit && vboDirty && GPU_DEPTH && VBO_ENABLED && !vboBroken) {
            uploadGeometryToVbo();
        }
        // 窗口（圆形收边、圆外遮罩）<b>不在几何里</b>：它是每帧画在地形之后的屏幕空间遮罩
        // （见 drawWindowMask）。所以这里没有任何「跟窗口位置绑定」的几何要重烘 ——
        // 拖动时几何可以一直冻着，画面也不会露出窗口外的东西。
        // 显存回放：几何没变、显存里还有上一轮传上去的顶点，就只发一次 draw call ——
        // 连「把 95 万顶点写进 BufferBuilder」这一步都省掉
        boolean vboDraw = canVbo && geomHit && !vboDirty;
        if (vboDraw) {
            // 什么都不用算也不用写：下面合并循环靠把计数清零来空转
            readyColumns = 0;
            propCount = 0;
            // 窗口搬动 / 重建时没采到的格子：有数据就补一块（见 updatePatchBlocks）。
            // 这一句放在这里而不是重建分支：冻结期间每帧都得看一遍，「采样到了就该显示出来」。
            updatePatchBlocks(originX, originY, scale, columns, micro, globalAlpha);
        } else if (geomHit) {
            replayGeometry(consumer, originX, originY, scale);
            // 几何已回放：让下面的合并循环空转（缓存里已经有这些顶点）
            readyColumns = 0;
            propCount = 0;
            updatePatchBlocks(originX, originY, scale, columns, micro, globalAlpha);
        } else {
            // 重算这一帧：树影/高亮从零开始记（命中时则保留上一帧的，供第二批重放）
            ovCount = 0;
            recording = true;
            recCount = 0;
            // 这一帧烘进去哪些格子要重记：没采到 / 没准备好的格子在这里是「空」，
            // 之后由补丁块补（见 updatePatchBlocks）—— 否则它们会一直是黑的，
            // 只能等下一次整窗重建（作者 2026-11-27：只有旋转才刷新）。
            Arrays.fill(colDrawn, false);
            if (field.showsFloor()) {
                floor(consumer, originX, originY, scale, globalAlpha);
            }
        }
        int quads = geomHit ? geomQuads : 0;
        // 这一帧的四边形里「地物占了多少」（诊断：柱子 = 总数 - 地物）
        int quadsProp = 0;
        int ck = 0;
        int pk = 0;
        while (ck < readyColumns || pk < propCount) {
            int cb = ck < readyColumns ? colBucket[sorted[ck]] : Integer.MAX_VALUE;
            int pb = pk < propCount ? propBucket[propSorted[pk]] : Integer.MAX_VALUE;
            if (cb <= pb) {
                int column = sorted[ck++];
                float top = tops[column];
                int alpha = (int) (colAlpha[column] * globalAlpha);
                if (top < 0.0F || alpha <= 0) continue;
                int di = drawnIndex(column % columns, column / columns);
                if (di >= 0) colDrawn[di] = true;
                int ci = column % columns;
                int cj = column / columns;
                float x0 = edgeX0[column];
                float x1 = edgeX1[column];
                float y0 = edgeY0[column];
                float y1 = edgeY1[column];
                quads += topFace(consumer, originX, originY, scale, x0, x1, y0, y1,
                        top, column, colRgb[column], colSeabed[column], alpha,
                        colWet[column], colSeed[column], micro);
                if (colHighlight[column]) {
                    // 编辑模式正在调色的那个群系：顶面压一层亮白，改一下就知道它铺到哪
                    int mark = ((int) (0x44 * globalAlpha) << 24) | 0xFFFFFF;
                    flatOverlay(consumer, originX, originY, scale,
                            x0, x1, y0, y1, top + 0.004F, mark);
                    quads++;
                }
                int sideTop = colSideTop[column];
                int sideBottom = colSideBottom[column];
                // 侧壁：大沙盘四面全提交（几何与视角无关 → 旋转零重建），精读窗口只画朝相机的两面
                if (bakeAllFaces || r[6] > 0.0F) {
                    float low = ci + 1 < columns ? Math.max(tops[column + 1], 0.0F) : 0.0F;
                    if (top > low) {
                        quads += wall(consumer, originX, originY, scale, x1, y0, x1, y1,
                                low, top, sideTop, sideBottom, alpha,
                                lightEast, lightEast * 0.62F);
                    }
                }
                if (bakeAllFaces || r[6] < 0.0F) {
                    float low = ci > 0 ? Math.max(tops[column - 1], 0.0F) : 0.0F;
                    if (top > low) {
                        quads += wall(consumer, originX, originY, scale, x0, y1, x0, y0,
                                low, top, sideTop, sideBottom, alpha,
                                lightWest, lightWest * 0.62F);
                    }
                }
                if (bakeAllFaces || r[7] > 0.0F) {
                    float low = cj + 1 < columns ? Math.max(tops[column + columns], 0.0F) : 0.0F;
                    if (top > low) {
                        quads += wall(consumer, originX, originY, scale, x0, y1, x1, y1,
                                low, top, sideTop, sideBottom, alpha,
                                lightSouth, lightSouth * 0.62F);
                    }
                }
                if (bakeAllFaces || r[7] < 0.0F) {
                    float low = cj > 0 ? Math.max(tops[column - columns], 0.0F) : 0.0F;
                    if (top > low) {
                        quads += wall(consumer, originX, originY, scale, x1, y0, x0, y0,
                                low, top, sideTop, sideBottom, alpha,
                                lightNorth, lightNorth * 0.62F);
                    }
                }
                if (column == selectedColumn && selectedTop >= 0.0F) {
                    // 选中的那格：落点框 + 金色立柱跟柱子一起按深度合并 ——
                    // 前面的地形能挡住它，不再永远压在所有图层前面
                    footprint(consumer, originX, originY, scale, field, selectedCellX,
                            selectedCellY, top + 0.012F, globalAlpha);
                    pin(consumer, originX, originY, scale, field, column, top, globalAlpha);
                    quads += 3;
                }
            } else {
                int prop = propSorted[pk++];
                if (!propsDeferred) {
                    int beforeProp = quads;
                    quads += drawProp(consumer, originX, originY, scale, prop, globalAlpha);
                    quadsProp += quads - beforeProp;
                }
            }
        }
        if (!geomHit) {
            // 录制收尾：这一帧的内容指纹 + 顶点数存下来，之后不管怎么转都直接回放
            recording = false;
            geomShapeSig = shapeSig;
            geomContentSig = contentSig;
            geomStyleSig = styleSig;
            geomValid = true;
            geomCount = recCount;
            geomQuads = quads;
            geomReadyColumns = readyColumns;
            vboDirty = true;
            // 这一帧有没有「有数据、却没能烘进几何」的格子：有就记下来，之后每帧扫一遍补上
            // （见 updatePatchBlocks）。没有的话静止帧连那次扫描都省了。
            patchHoles = false;
            SiteField pf = preparedField;
            int cellsTotal = columns * columns;
            for (int i = 0; i < cellsTotal; i++) {
                if (tops[i] < 0.0F) continue;
                int di = drawnIndex(i % columns, i / columns);
                if (di >= 0 && colDrawn[di]) continue;
                patchHoles = true;
                break;
            }
        }
        // ── 村庄：<b>不进几何缓存</b>，每帧现画 ─────────────────────────────
        // 面片和视角强相关（背面剔除、按屏幕深度排序、亚像素剔除），放进缓存就得跟着
        // 视角重建 —— 而它们一共才几千个四边形（零点几毫秒），现画最省事也最稳。
        // 放在录制区间之外，所以写的是屏幕坐标（FastVertex），不会污染缓存。
        //
        // 走 GPU 深度时它们挪到地形<b>之后</b>单独一批（见下面的 flush 段）：半透明淡入时
        // 必须压在地形上面混合；遮挡靠深度测试，不靠提交顺序。关掉深度时顺序就是遮挡，
        // 只能留在这里跟柱子按深度桶合并。
        if (!GPU_DEPTH) {
            liveDraw = true;
            for (int v = 0; v < villageCount; v++) {
                float vMul = villageRevealMul(field, villageDraws[v]);
                if (vMul <= 0.004F) continue;
                drawVillage(consumer, originX, originY, scale, villageDraws[v], vMul);
            }
            liveDraw = false;
        }
        statGeomHit = geomHit;
        statVboDraw = vboDraw;
        statFrozenDrag = frozenDrag;
        statFreezeLimit = freezeLimit;
        statQuadsProp = quadsProp;
        return quads;
    }

    /**
     * tile 路径的几何一轮：标脏 + 预算烘焙（见 {@link #updateAndBakeTiles}），再把底板和
     * 选中格的落点框/金柱按帧现画。这些「界面标注」不进 tile：以前烘进几何，选择一变
     * 就得整窗重建；现在每帧三四个四边形，选择变化零成本。
     *
     * @return 本帧四边形数（tile 顶点在绘制段逐块画，计数在那里加回来）
     */
    private int renderTileGeometry(SiteField field, int columns, int per, long now,
                                   boolean micro, float globalAlpha,
                                   int selectedCellX, int selectedCellY,
                                   int selectedColumn, float selectedTop,
                                   float originX, float originY, float scale,
                                   VertexConsumer consumer) {
        // tile 路径没有「冻结偏移」这个概念（几何世界锚定，窗口搬动不用矩阵顶）：
        // shiftColumnCache 里累加的 deferCell 在这里清掉，别让深度带/遮罩跟着它漂
        deferCellX = 0.0F;
        deferCellY = 0.0F;
        shiftGx = shiftX * renderWidth;
        shiftGy = shiftY * renderWidth;
        updateAndBakeTiles(field, columns, per, scale, now, System.currentTimeMillis(), micro);
        liveDraw = true;
        if (field.showsFloor()) {
            floor(consumer, originX, originY, scale, globalAlpha);
        }
        if (selectedColumn >= 0 && selectedTop >= 0.0F) {
            footprint(consumer, originX, originY, scale, field, selectedCellX,
                    selectedCellY, selectedTop + 0.012F, globalAlpha);
            pin(consumer, originX, originY, scale, field, selectedColumn, selectedTop,
                    globalAlpha);
        }
        liveDraw = false;
        return 0;
    }

    private int frameCountSinceLog;
    private long lastLogGcCount;
    private long lastLogGcMillis;

    /**
     * 过渡里「正在淡出的那张图」的一帧：显存快照 + 一个矩阵，不做 collect、不重建、不收集地物。
     *
     * <p>手上的素材就是快照那一刻的顶点（模型空间），所以这一帧要的只有相机：
     * <ul>
     *   <li>矩阵：旋转/缩放/平移/深度归一，高度比例折进 mz 那一列（见 {@code screenMatrix}）；</li>
     *   <li>整体透明度：{@code setShaderColor} 的 alpha（和补边块淡入同一招），
     *       不用改顶点，所以也不用重建；</li>
     *   <li>村庄：快照里那几栋的模型坐标，按本帧相机重新投影，透明度乘上整场 alpha。</li>
     * </ul>
     *
     * <p>清深度照做（和主路径一致）：这一批画完就轮到界面继续往上叠。
     */
    private void renderSnapshot(GuiGraphics g, SiteField field, float scale,
                                float originX, float originY, float globalAlpha, float heightScale) {
        float alpha = Mth.clamp(globalAlpha, 0.0F, 1.0F);
        if (alpha <= 0.004F) return;
        // 快照几何是「完整烘好的一份」，冻结偏移对它是多余的
        shiftGx = shiftX * renderWidth;
        shiftGy = shiftY * renderWidth;
        shiftLiveGx = shiftGx;
        shiftLiveGy = shiftGy;
        depthZMin = Float.MAX_VALUE;
        depthZMax = -Float.MAX_VALUE;
        // 背景先提交掉，然后清深度（和主路径一字不差，理由见 render 里那段注释）
        RenderSystem.depthMask(false);
        g.flush();
        org.lwjgl.opengl.GL11.glDepthMask(true);
        if (!NO_CLEAR) {
            org.lwjgl.opengl.GL11.glClear(org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT);
        }
        com.mojang.blaze3d.platform.GlStateManager._depthMask(true);
        gpuQueryStart();
        RenderSystem.disableCull();
        RenderSystem.depthMask(true);
        org.joml.Matrix4f mv = screenMatrix(scale, originX, originY, heightScale);
        try {
            snapshotVbo.draw(mv, alpha);
        } catch (Throwable t) {
            // 画不出来就收掉快照，下一帧退回「每帧重建」的老路（画面不会坏）
            clearSnapshot();
            RenderSystem.enableCull();
            RenderSystem.depthMask(true);
            gpuQueryEnd();
            return;
        }
        // 显存那份的透明度是走 shader color 的；村庄/覆盖层自己把 alpha 乘进顶点色了，
        // 不复位就会被乘上两遍
        com.mojang.blaze3d.systems.RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        // 村庄：快照里那几栋（模型坐标 + 本帧相机），alpha 乘整场透明度
        liveDraw = true;
        VertexConsumer consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
        for (int v = 0; v < snapshotVillageCount; v++) {
            drawVillage(consumer, originX, originY, scale, snapshotVillages[v], alpha);
        }
        g.bufferSource().endBatch(RenderType.gui());
        // 覆盖层（群系高亮 / 水面薄膜）：模型空间坐标，照常测深度
        if (snapshotOvCount > 0) {
            RenderSystem.depthMask(false);
            VertexConsumer overlays = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
            for (int i = 0; i < snapshotOvCount; i++) {
                int at = i * 6;
                quadFlat(overlays, originX, originY, scale,
                        snapshotOvValue[at], snapshotOvValue[at + 1],
                        snapshotOvValue[at + 2], snapshotOvValue[at + 3],
                        snapshotOvValue[at + 4], mulAlpha(snapshotOvColor[i], alpha));
            }
            g.bufferSource().endBatch(RenderType.gui());
        }
        liveDraw = false;
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        gpuQueryEnd();
    }

    /** 把一段 ARGB 的 alpha 乘上 {@code mul}（0..1）。 */
    private static int mulAlpha(int argb, float mul) {
        if (mul >= 0.999F) return argb;
        int a = (int) (((argb >>> 24) & 0xFF) * mul);
        return (a << 24) | (argb & 0xFFFFFF);
    }

    /**
     * 1.20.1 GPU 深度排查用的帧缓冲探针：把<b>此刻激活</b>的模型视图/投影矩阵的深度行、
     * 以及图心像素的真实颜色+深度直接读出来 —— 状态寄存器全对但画面全空时，只有回读能分辨
     * 「地形根本没落进帧缓冲」还是「落进去了又被后面的东西盖掉」。
     *
     * <p>每 2 秒读 1 个像素（debug 开关里才走），GPU 同步的开销可以忽略。
     */
    private static final java.nio.ByteBuffer PROBE_COLOR =
            java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder());
    private static final java.nio.FloatBuffer PROBE_DEPTH =
            java.nio.ByteBuffer.allocateDirect(4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer();
    /**
     * z 存活梯子（1.20.1 GPU 深度排查，已定案退役）：统计帧里在屏幕左上角画 6 个纯色小方块，
     * 每个用不同的 gui 深度，统计时回读像素 —— 靠它量出 1.20.1 的有效深度窗口只有
     * ≈[-1000, +9000]（分层 GUI 库接管了投影），并据此按平台标定了深度带。保留在代码里，
     * 下次 GUI 投影再有变数时打开 {@code -Dyardsite.depth.ladder=true} 复测即可。
     */
    private static final boolean Z_LADDER = Boolean.getBoolean("yardsite.depth.ladder");
    private static final float[] LADDER_Z = {-4399F, -3000F, -2000F, -1100F, -500F, 250F};
    private static final int[] LADDER_RGB = {0xFF0000, 0x00FF00, 0x0000FF, 0xFFFF00, 0x00FFFF, 0xFF00FF};
    private static final float LADDER_X0 = 8F;
    private static final float LADDER_Y0 = 8F;
    private static final float LADDER_W = 44F;
    private static final float LADDER_H = 16F;

    private void drawZLadder(VertexConsumer c) {
        for (int i = 0; i < LADDER_Z.length; i++) {
            float y0 = LADDER_Y0 + i * (LADDER_H + 12F);
            int argb = 0xFF000000 | LADDER_RGB[i];
            c.addVertex(LADDER_X0, y0, LADDER_Z[i]).setColor(argb);
            c.addVertex(LADDER_X0, y0 + LADDER_H, LADDER_Z[i]).setColor(argb);
            c.addVertex(LADDER_X0 + LADDER_W, y0 + LADDER_H, LADDER_Z[i]).setColor(argb);
            c.addVertex(LADDER_X0 + LADDER_W, y0, LADDER_Z[i]).setColor(argb);
        }
    }

    /** 回读梯子各级的中心像素，拼成 "z=颜色/实际色" 的短串（实际色=颜色即存活）。 */
    private static String ladderReadback() {
        net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
        double gs = mc.getWindow().getGuiScale();
        int fbH = mc.getWindow().getHeight();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < LADDER_Z.length; i++) {
            float guiCx = LADDER_X0 + LADDER_W / 2.0F;
            float guiCy = LADDER_Y0 + i * (LADDER_H + 12F) + LADDER_H / 2.0F;
            int px = (int) Math.min(mc.getWindow().getWidth() - 1.0, Math.max(0.0, Math.round(guiCx * gs)));
            int py = (int) Math.min(fbH - 1.0, Math.max(0.0, fbH - Math.round(guiCy * gs)));
            PROBE_COLOR.clear();
            PROBE_DEPTH.clear();
            org.lwjgl.opengl.GL11.glReadPixels(px, py, 1, 1,
                    org.lwjgl.opengl.GL11.GL_RGBA, org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE, PROBE_COLOR);
            org.lwjgl.opengl.GL11.glReadPixels(px, py, 1, 1,
                    org.lwjgl.opengl.GL11.GL_DEPTH_COMPONENT, org.lwjgl.opengl.GL11.GL_FLOAT, PROBE_DEPTH);
            int cr = PROBE_COLOR.get(0) & 0xFF;
            int cg = PROBE_COLOR.get(1) & 0xFF;
            int cb = PROBE_COLOR.get(2) & 0xFF;
            String want = String.format("%02x%02x%02x", (LADDER_RGB[i] >> 16) & 0xFF,
                    (LADDER_RGB[i] >> 8) & 0xFF, LADDER_RGB[i] & 0xFF);
            String got = String.format("%02x%02x%02x", cr, cg, cb);
            out.append(String.format(java.util.Locale.ROOT, " @%+.0f:%s%s(深度%.2f)", LADDER_Z[i],
                    want.equals(got) ? "" : "x", got, PROBE_DEPTH.get(0)));
        }
        return out.toString();
    }

    private static String framebufferProbe(float guiX, float guiY) {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            int fbW = mc.getWindow().getWidth();
            int fbH = mc.getWindow().getHeight();
            double gs = mc.getWindow().getGuiScale();
            int px = (int) Math.min(fbW - 1.0, Math.max(0.0, Math.round(guiX * gs)));
            int py = (int) Math.min(fbH - 1.0, Math.max(0.0, fbH - Math.round(guiY * gs)));
            PROBE_COLOR.clear();
            PROBE_DEPTH.clear();
            org.lwjgl.opengl.GL11.glReadPixels(px, py, 1, 1,
                    org.lwjgl.opengl.GL11.GL_RGBA, org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE, PROBE_COLOR);
            org.lwjgl.opengl.GL11.glReadPixels(px, py, 1, 1,
                    org.lwjgl.opengl.GL11.GL_DEPTH_COMPONENT, org.lwjgl.opengl.GL11.GL_FLOAT, PROBE_DEPTH);
            int cr = PROBE_COLOR.get(0) & 0xFF;
            int cg = PROBE_COLOR.get(1) & 0xFF;
            int cb = PROBE_COLOR.get(2) & 0xFF;
            org.joml.Matrix4f mv = RenderSystem.getModelViewMatrix();
            org.joml.Matrix4f proj = RenderSystem.getProjectionMatrix();
            return "，中心fb @" + px + "," + py + " 色 " + String.format("%02x%02x%02x", cr, cg, cb)
                    + " 深度 " + String.format(java.util.Locale.ROOT, "%.3f", PROBE_DEPTH.get(0))
                    + "，MVz " + String.format(java.util.Locale.ROOT, "%.0f", mv.m32())
                    + "，Projz " + String.format(java.util.Locale.ROOT, "%.3f/%.3f", proj.m22(), proj.m32())
                    + (Z_LADDER ? "，梯" + ladderReadback() : "");
        } catch (Throwable broken) {
            return "，中心fb 探针失败：" + broken;
        }
    }

    private static long gcTotal() {
        long sum = 0L;
        for (java.lang.management.GarbageCollectorMXBean bean
                : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            long count = bean.getCollectionCount();
            if (count > 0L) sum += count;
        }
        return sum;
    }

    private static long gcMillis() {
        long sum = 0L;
        for (java.lang.management.GarbageCollectorMXBean bean
                : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            long time = bean.getCollectionTime();
            if (time > 0L) sum += time;
        }
        return sum;
    }

    private float scaleOf(int areaSize) {
        return scaleOf(areaSize, zoom);
    }

    /** 按给定 zoom 算屏幕缩放：切层过渡时两张图各用各的 zoom，尺度才对得上。 */
    private float scaleOf(int areaSize, float zoomValue) {
        return areaSize * 0.46F * zoomValue * zoomBoost;
    }

    /** 一根柱子的四条边和颜色：等这一格采完算一次，之后每帧直接用（换图、换地块或改配色时重算）。 */
    private void prepareColumn(SiteField field, int column, int ci, int cj, int per, long key) {
        int fine = field.fine();
        int s0 = ci * per;
        int f0 = cj * per;
        int s1 = Math.min(fine - 1, s0 + per - 1);
        int f1 = Math.min(fine - 1, f0 + per - 1);
        float centerX = (s0 + s1) * 0.5F;
        float centerY = (f0 + f1) * 0.5F;
        float halfX = (s1 - s0 + 1) * 0.5F;
        float halfY = (f1 - f0 + 1) * 0.5F;
        // 横向撑开是 vertex() 统一做的，所以这里存的是数据空间的边 → 改柱子宽度也不用重算
        edgeX0[column] = model(fine, centerX - halfX);
        edgeX1[column] = model(fine, centerX + halfX);
        edgeY0[column] = model(fine, centerY - halfY);
        edgeY1[column] = model(fine, centerY + halfY);
        int cell = majorityCell(field, s0, f0, per);
        int cellX = cell >>> 16;
        int cellY = cell & 0xFFFF;
        colCellX[column] = cellX;
        colCellY[column] = cellY;
        colBiome[column] = field.biomeIndexAtCell(cellX, cellY);
        colRgb[column] = field.colorAtCell(cellX, cellY) & 0xFFFFFF;
        // 合并大块后取中位数，别让一个尖峰把整块抬起来
        columnMax[column] = medianSurface(field, s0, f0, per);
        colSeed[column] = worldSeed(field, ci, cj, per);
        applyTerrainLook(field, column, ci, cj, per, cellX, cellY);
        colHighlight[column] = matchesHighlight(field, colBiome[column]);
        colKey[column] = key;
        colPrepared[column] = true;
        // 这里<b>不动</b> colRevealSec：这一列的数据更新了（配色/高度/精读的粗场→真数据），
        // 它的几何本来就在，显形时刻该保留 —— 清掉就等于把这一列重播一遍淡入，
        // 一堆列同时更新时看起来就是「又扫了一轮」。真正需要清零的是「新进窗口的带子」，
        // 见 shiftColumnCache 的 clearRevealStrip。
        // 顺手把这一列的地物实例缓存填上：冷计算跟随 prepare 预算分摊 ——
        // 否则切层/加载时会出现「几千列同帧冷算」的 collectProps 突发（10-25 ms 量级）
        if (colBiome[column] >= 0) {
            propInstancesFor(field, column);
        }
    }

    /**
     * 给一根柱子算「地形模型」的观感：方向光、邻柱投影、等高线、抖动、雪线/岩石色、
     * 水面浅滩，以及侧壁的草皮→土石色带。全部在这里一次算好，渲染热路径不再加计算。
     */
    private void applyTerrainLook(SiteField field, int column, int ci, int cj, int per,
                                  int cellX, int cellY) {
        TerrainLook look = terrainLook(field, ci, cj, per, columnMax[column],
                colSeed[column], colRgb[column], colBiome[column]);
        colRgb[column] = look.rgb();
        colSeabed[column] = look.seabed();
        colSideTop[column] = look.sideTop();
        colSideBottom[column] = look.sideBottom();
        colWet[column] = look.wet();
    }

    /** {@link #terrainLook} 的结果：最终柱顶色、海床色、侧壁上/下色、干湿。 */
    record TerrainLook(int rgb, int seabed, int sideTop, int sideBottom, boolean wet) {}

    /**
     * 柱子观感的纯计算（{@link #applyTerrainLook} 抽出来共用）：落成动画逐格调同一份
     * 公式，交接帧的地形颜色才和精读逐位一致（2026-11-21 作者报「动画柱子颜色不一致」
     * —— 动画此前只有 colorAtCell 平色 + 单段渐变老方向光，沙盘这边后来加的山脊明暗/
     * 投影/等高线/边界/林冠抖动/雪线岩色/两段式侧壁它都没有）。
     *
     * @param baseRgb 基色（= colorAtCell，未乘观感系数）
     */
    static TerrainLook terrainLook(SiteField field, int ci, int cj, int per, int surface,
                                   long seed, int baseRgb, int biomeIndex) {
        int sea = field.seaLevel();
        int left = neighborSurface(field, ci - 1, cj, surface);
        int right = neighborSurface(field, ci + 1, cj, surface);
        int up = neighborSurface(field, ci, cj - 1, surface);
        int down = neighborSurface(field, ci, cj + 1, surface);
        BiomeInfo info = biomeIndex >= 0 && biomeIndex < field.biomes().size()
                ? field.biomes().get(biomeIndex) : null;
        // 湿色统一按真实地表判，和采样层（paintBlock/colorOf）一致：干河、坡上裙边格
        // 高出海平面就照陆地画，不然柱顶基色和观感层各说各话
        boolean wet = surface <= sea;
        // 四邻里有没有比我高（干地）的：有就是「岸」—— 加浪花、海床换浅沙色
        boolean shore = left > sea || right > sea || up > sea || down > sea;
        int top = baseRgb & 0xFFFFFF;
        double factor = 1.0;

        if (!wet) {
            // 山脊亮、谷底暗；对比度拉到肉眼能看见（以前只有 ±10%）。
            // 分母固定用 VERTICAL_BLOCKS：这是「等高线图的山体阴影」，按地形本身的坡度给明暗，
            // 不跟着画面上的竖向夸张走 —— 史诗地形把沙盘压成 1:1 之后，山脊仍然要看得出来。
            double ridge = (surface - (left + right + up + down) * 0.25) / VERTICAL_BLOCKS;
            factor *= 1.0 + Mth.clamp(ridge * 2.2, -0.28, 0.28);
            // 沿太阳方向（西北）在高度网格上走几步，真有山挡住就压暗
            int cellBlocks = Math.max(1, (int) Math.round(field.step() * per));
            boolean shadowed = false;
            for (int step = 1; step <= 6; step++) {
                int h = neighborSurface(field, ci - step, cj - step, surface);
                if (h - surface > step * cellBlocks * 0.8) {
                    shadowed = true;
                    break;
                }
            }
            if (shadowed) {
                factor *= 0.62;
            } else {
                double shade = Math.max(0, Math.max(left, up) - surface) / VERTICAL_BLOCKS;
                factor *= 1.0 - Math.min(0.30, shade * 1.2);
            }
            // 四周都比自己高：谷底接触阴影
            if (left > surface && right > surface && up > surface && down > surface) {
                factor *= 0.85;
            }
            // 高度带交界 + 群系边界各压一条暗线，区域才分得开
            int band = Math.floorDiv(surface, 20);
            if (band != Math.floorDiv(left, 20) || band != Math.floorDiv(right, 20)
                    || band != Math.floorDiv(up, 20) || band != Math.floorDiv(down, 20)) {
                factor *= 0.90;
            }
            if (biomeBorder(field, ci, cj, per, biomeIndex)) factor *= 0.86;
            // 树多的群系给更明显的林冠深浅：远看也不是一整片平色
            boolean woody = info != null && info.features() != null && info.features().trees() > 0;
            factor *= woody
                    ? 0.94 + hashTint(seed, 0) * 0.12
                    : 0.98 + hashTint(seed, 0) * 0.04;

            int above = surface - sea;
            if (above > 70) {
                double k = Math.min(0.60, (above - 70) / 120.0);
                top = BiomePalette.lerp(top, ROCK, (float) k);
                factor *= 1.0 - k * 0.06;
            }
            if (info != null) {
                // 热群系的高山不强行盖雪（沙漠/恶地那种山看着像石山才对）
                int snowStart = info.snowy() ? 30 : (info.temperature() < 0.5F ? 110 : 9999);
                if (above > snowStart) {
                    double k = Math.min(info.snowy() ? 0.90 : 0.80, (above - snowStart) / 80.0);
                    top = BiomePalette.lerp(top, SNOW, (float) k);
                }
            }
        } else {
            if (shore) {
                top = BiomePalette.lerp(top, FOAM, 0.38F);
            } else if (info != null && info.deepWater()) {
                top = BiomePalette.scale(top, 0.78);
            }
        }

        int rgb = BiomePalette.scale(top, factor) & 0xFFFFFF;
        // 海床色：水面是半透明的，这一层从底下透上来。浅滩是沙、温水海洋是暖沙、
        // 深海是墨蓝 —— 一片海才有深浅变化，不是统一一块蓝。
        int seabed = 0x102A3E;
        if (wet) {
            String path = info != null ? info.id().getPath() : "";
            boolean warm = path.contains("warm") || path.contains("lukewarm")
                    || path.contains("coral") || path.contains("reef");
            if (shore) {
                seabed = BiomePalette.lerp(0xD8C79C, top, 0.26F);
            } else if (warm) {
                seabed = BiomePalette.lerp(0xC6AE78, top, 0.52F);
            } else if (info != null && info.deepWater()) {
                seabed = BiomePalette.lerp(0x0D2436, top, 0.30F);
            } else {
                seabed = BiomePalette.lerp(0x1E4658, top, 0.48F);
            }
        }
        int sideTop = wet ? BiomePalette.lerp(top, DEEP_WATER, 0.15F)
                : BiomePalette.lerp(top, EARTH, 0.18F);
        // 水下的侧壁：上半截水色、下半截透出海床（沙/岩），才不像一整面蓝色的墙
        int sideBottom = wet ? BiomePalette.lerp(seabed, DEEP_WATER_DARK, 0.55F)
                : BiomePalette.lerp(top, ROCK, 0.78F);
        return new TerrainLook(rgb, seabed & 0xFFFFFF, sideTop & 0xFFFFFF,
                sideBottom & 0xFFFFFF, wet);
    }

    /** 相邻大块的群系不同：边界压暗，群系区域才一眼分得开。 */
    private static boolean biomeBorder(SiteField field, int ci, int cj, int per, int biome) {
        int mid = Math.max(0, per / 2);
        int[][] dirs = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
        for (int[] d : dirs) {
            int ni = ci + d[0];
            int nj = cj + d[1];
            if (ni < 0 || nj < 0 || ni >= field.columns() || nj >= field.columns()) continue;
            int x = Math.min(field.fine() - 1, ni * per + mid);
            int y = Math.min(field.fine() - 1, nj * per + mid);
            int b = field.biomeIndexAtCell(x, y);
            if (b != biome) return true;
        }
        return false;
    }

    /** 大块地表高度取 3×3 采样中位数，避免尖峰/凹坑决定整块高度。 */
    static int medianSurface(SiteField field, int s0, int f0, int per) {
        if (per <= 1) return field.surfaceAtCell(s0, f0);
        int fine = field.fine();
        // 静态复用数组：prepareColumn 每根都调这里（2048 根/帧），每次 new int[9] + new int[]
        // 是加载期 GC 的细项来源
        int[] vals = MEDIAN_SCRATCH;
        int n = 0;
        int pos = per / 2;
        int last = per - 1;
        for (int bj = 0; bj < 3; bj++) {
            for (int bi = 0; bi < 3; bi++) {
                int x = Math.min(fine - 1, s0 + (bi == 0 ? 0 : bi == 1 ? pos : last));
                int y = Math.min(fine - 1, f0 + (bj == 0 ? 0 : bj == 1 ? pos : last));
                vals[n++] = field.surfaceAtCell(x, y);
            }
        }
        Arrays.sort(vals, 0, n);
        return vals[n / 2];
    }

    /** {@link #medianSurface} 的复用缓冲（渲染线程专用，方法无重入）。 */
    private static final int[] MEDIAN_SCRATCH = new int[9];

    private static int neighborSurface(SiteField field, int ci, int cj, int fallback) {
        if (ci < 0 || cj < 0 || ci >= field.columns() || cj >= field.columns()) return fallback;
        int per = field.perColumn();
        int mid = Math.max(0, per / 2);
        int x = Math.min(field.fine() - 1, ci * per + mid);
        int y = Math.min(field.fine() - 1, cj * per + mid);
        return field.surfaceAtCell(x, y);
    }

    /**
     * 一根<b>柱子</b>的观感（顶色 + 侧壁上下色 + 山脊明暗），和精读 {@code prepareColumn} /
     * {@code applyTerrainLook} 走同一套取值：高度取 3×3 采样中位数、颜色取多数群系那一格。
     *
     * <p>落成动画的开场必须用这个，不能逐细格取值：大沙盘一根柱子盖 2×2 个细格，逐细格取
     * 会让一根柱子变成 4 根各自上色的小柱子，作者看到的「精读柱子是 2x2、动画不是」就是它。
     */
    static TerrainLook columnLook(SiteField field, int ciCol, int cjCol) {
        int per = Math.max(1, field.perColumn());
        int s0 = ciCol * per;
        int f0 = cjCol * per;
        int surface = medianSurface(field, s0, f0, per);
        int cell = majorityCell(field, s0, f0, per);
        int cellX = cell >>> 16;
        int cellY = cell & 0xFFFF;
        return terrainLook(field, ciCol, cjCol, per, surface,
                worldSeed(field, ciCol, cjCol, per),
                field.colorAtCell(cellX, cellY) & 0xFFFFFF,
                field.biomeIndexAtCell(cellX, cellY));
    }

    /** 同一根柱子的地表高度（方块）：和 {@link #columnLook} 的高度源是同一个中位数。 */
    static int columnSurface(SiteField field, int ciCol, int cjCol) {
        int per = Math.max(1, field.perColumn());
        return medianSurface(field, ciCol * per, cjCol * per, per);
    }

    /** 用世界坐标给一根柱子一个稳定种子：平移窗口时柱子内容不跳。 */
    static long worldSeed(SiteField field, int ci, int cj, int per) {
        int fine = field.fine();
        int mid = Math.max(0, per / 2);
        int cellX = Math.min(fine - 1, ci * per + mid);
        int cellY = Math.min(fine - 1, cj * per + mid);
        int blockX = field.centerX()
                + (int) Math.round((cellX - (fine - 1) * 0.5) * field.step());
        int blockZ = field.centerZ()
                + (int) Math.round((cellY - (fine - 1) * 0.5) * field.step());
        long h = blockX * 0x9E3779B97F4A7C15L ^ blockZ * 0xC2B2AE3D27D4EB4FL;
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        h *= 0x94D049BB133111EBL;
        h ^= h >>> 31;
        return h;
    }

    /** 0..1 的稳定哈希，用来做每根柱子的轻微色差/纹理。 */
    static float hashTint(long seed, int salt) {
        long h = seed + salt * 0x9E3779B97F4A7C15L;
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        h *= 0x94D049BB133111EBL;
        h ^= h >>> 31;
        return (h & 0xFF) / 255.0F;
    }

    
    /**
     * 只把某种群系的柱子颜色重算一遍，其余缓存原样留着。
     * 拖动取色方块时每帧都会改一次颜色，整张图重算（大沙盘几万根柱子）会看出掉帧。
     * 数组作为参数传进来：当前图和备用槽里另一张图的缓存都要跟着改。
     */
    private void retint(SiteField field, ResourceLocation id, int cells,
                        boolean[] prepared, int[] biome, int[] cellX, int[] cellY, int[] rgb) {
        List<BiomeInfo> biomes = field.biomes();
        cells = Math.min(cells, prepared.length);
        for (int column = 0; column < cells; column++) {
            if (!prepared[column]) continue;
            int b = biome[column];
            if (b < 0 || b >= biomes.size() || !biomes.get(b).id().equals(id)) continue;
            rgb[column] = field.colorAtCell(cellX[column], cellY[column]) & 0xFFFFFF;
        }
    }

    /**
     * 编辑模式：把正在调色的那个群系在图上标出来（null = 不标）。
     * 标记跟着柱子缓存算，所以换目标时整张缓存作废重算一次（只在点吸管时发生，拖动时不动）。
     */
    void setHighlightBiome(@Nullable ResourceLocation id) {
        if (java.util.Objects.equals(highlightBiome, id)) return;
        highlightBiome = id;
        Arrays.fill(colPrepared, false);
        if (altColPrepared != null) Arrays.fill(altColPrepared, false);
    }

    /** 这根柱子是不是正在调色那个群系。 */
    private boolean matchesHighlight(SiteField field, int biomeIndex) {
        if (highlightBiome == null) return false;
        List<BiomeInfo> biomes = field.biomes();
        return biomeIndex >= 0 && biomeIndex < biomes.size()
                && highlightBiome.equals(biomes.get(biomeIndex).id());
    }

    /**
     * 每帧只做<b>会变</b>的那部分：竖向比例、每根柱子这一帧画多高（渐入 + 整图高度比例）、
     * 淡入透明度。柱子的边和颜色走 {@link #prepareColumn} 的缓存，不再每帧重算。
     */
    private void collect(SiteField field, long now, int columns, int per, float heightScale) {
        ensureCapacity(columns * columns);
        ensureDrawnGrid(columns);
        ensureColumnPhase(columns);
        // 显形方式在帧首定一次：collect（CPU 侧 alpha）与之后的烘焙/绘制共用同一个值，
        // 不会出现「这帧前半按块、后半按逐柱」
        refreshRevealMode();
        // patch 入队去重戳按帧推进（shiftColumnCache 的重映射与本帧 markColumnPatch 共用）
        patchStampNow++;
        // site.instantReveal 或切层过渡打开时柱子不参与铺开动画：采到哪一格就画满哪一格
        boolean instant = revealInstantNow;
        int prefsVersion = SiteEditorPrefs.version();
        boolean sameField = field == preparedField;
        if (field != preparedField) {
            // 换图（大沙盘 ↔ 精读）：静止帧缓存里的顶点是另一张图的，直接作废（显存那份也是）
            geomValid = false;
            vboDirty = true;
            // 换了图 = 换了一轮加载：大沙盘的全局波前从头开始（否则新图会拿旧图的进度当基准）
            columnPlanner.reset();
            // patch 请求记的是「这张图的窗口槽位」，换图后不能按新图执行。但被丢请求的列
            // colPrepared/colKey 在缓存换手里依然匹配（stamp 跟 Cell 走），不会重新 prepare
            // —— 直接清队会留永久洞。有积压时把切走这张图的 colPrepared 全作废（切回来
            // 自动整窗重备自愈）；稳态（无积压）零代价。必须在 swapCaches 之前作废。
            if (patchCount > 0) {
                Arrays.fill(colPrepared, false);
                patchCount = 0;
            }
            if (field == altField) {
                // 切层过渡两张图每帧交替画：另一张图的柱子缓存整组换回来接着用，
                // 谁都不用重新 prepare
                swapCaches();
            } else {
                // 换到（可能）第三张图：现在这套缓存先挪去备用槽收着，
                // 新图的柱子从零准备；备用槽里那张图的缓存还是好的
                boolean versionJump = preparedVersion != prefsVersion;
                swapCaches();
                Arrays.fill(colPrepared, false);
                Arrays.fill(colNoFade, false);
                if (versionJump) {
                    // 备用槽收进来的是上一个配色版本的缓存，直接作废
                    Arrays.fill(altColPrepared, false);
                    if (altColNoFade != null) Arrays.fill(altColNoFade, false);
                }
                preparedField = field;
                preparedVersion = prefsVersion;
            }
        } else if (preparedVersion != prefsVersion) {
            // 编辑模式改了群系颜色：只动过一种就只重算那种柱子（拖着取色方块走色时才不卡），
            // 大面积变化（全部还原、载入配置）才整张图重算一次
            ResourceLocation single = SiteEditorPrefs.lastSingleChange();
            if (prefsVersion == preparedVersion + 1 && single != null) {
                retint(field, single, columns, colPrepared, colBiome, colCellX, colCellY, colRgb);
                if (altField != null) {
                    // 备用槽里另一张图的同一种群系也一并重着色，换手过去才是同一个颜色
                    retint(altField, single, capacity, altColPrepared, altColBiome,
                            altColCellX, altColCellY, altColRgb);
                }
            } else {
                Arrays.fill(colPrepared, false);
                Arrays.fill(colNoFade, false);
                if (altColPrepared != null) Arrays.fill(altColPrepared, false);
                if (altColNoFade != null) Arrays.fill(altColNoFade, false);
            }
            preparedVersion = prefsVersion;
        }
        int cells = columns * columns;
        // 地物实例缓存的「所属图」在这里对齐（collectProps 里也有一份同样的检查）——
        // 提前对齐是为了 prepareColumn 的预热不至于刚填就被 collectProps 清掉
        if (field != propCacheField) {
            Arrays.fill(propCache, null);
            Arrays.fill(propCacheKey, 0L);
            propCacheField = field;
        }
        // 拖动：窗口整体平移了（field 里的格子已经搬过去），柱子缓存按同样方向搬一遍，
        // 只有新进来的边条要重算。以前不搬 —— 每拖一格整窗 16k 根全部重算，
        // 分摊预算下正好是「画面从上往下一行一行长出来」。
        int shiftX = field.consumeWindowShiftX();
        int shiftY = field.consumeWindowShiftY();
        if (shiftX != 0 || shiftY != 0) lastShiftAt = now;
        if (sameField) {
            if (shiftX == SiteField.WINDOW_REBUILT || shiftY == SiteField.WINDOW_REBUILT) {
                Arrays.fill(colPrepared, false);
                Arrays.fill(colNoFade, false);
                // 窗口是整体重排的：冻结那份几何跟现在的窗口没有任何对应关系，
                // 补丁的槽位映射（colDrawn）也全废了 —— 必须整窗重建。
                geomValid = false;
                // 槽位 → 世界柱的映射全换了：排着的 patch 请求全是陈旧槽位，整队作废
                patchCount = 0;
                // 内容整体换了 = 新一轮加载：波前归零，新内容从中心重新铺
                columnPlanner.reset();
            } else if (shiftX != 0 || shiftY != 0) {
                shiftColumnCache(columns, per, field.fine(), shiftX, shiftY);
            }
        }
        readyColumns = 0;
        prepPending = 0;
        int base = field.seaLevel() - 4;
        // 竖向比例按字段给：史诗地形的大沙盘走 1:1 真实比例（见 reliefSpan），其余固定 300
        float span = reliefSpan(field, renderWidth);
        // 新柱子的准备（颜色/观感/高度）按帧分摊：采样是一次性交出成百上千根的，
        // 原来全挤在「它们刚变 ready 的那一帧」里算完 —— 采样结束那一帧尤其狠
        // （16 万根时是几百毫秒的硬卡），第一轮出图时每帧也在叠加十几毫秒。
        // 没轮到的柱子这一帧先不画（tops 置 -1，下一帧/下下帧再补），渐入动画本来就有，看不出来。
        // 预算设 0 或负数 = 关掉这个分摊（退回老行为，一次性算完）。
        boolean budgeted = PREPARE_BUDGET_NS > 0L;
        long prepDeadline = budgeted ? System.nanoTime() + PREPARE_BUDGET_NS : Long.MAX_VALUE;
        int maxPerFrame = budgeted ? PREPARE_MAX_PER_FRAME : Integer.MAX_VALUE;
        int preparedNow = 0;
        // 预算耗尽的旗标：一旦超时，本轮不再读时钟（512 档加载期剩余的 26 万槽位
        // 以前每槽都要付一次 System.nanoTime() ≈ 5ms/帧 白花在读时钟上）
        boolean prepOutOfBudget = !budgeted;
        // 准备顺序<b>从窗口中心向外</b>（不是行优先）。分摊预算用完时，剩下的柱子这一帧
        // 不画 —— 按行优先扫的话，画面会「从一头到另一头一排排刷出来」（拖动后整窗重算
        // 时最明显，作者 2026-11-27 21:5x 报的就是这个）；按中心向外扫，观感是
        // 「从中间一圈圈长出来」，和采样本身的顺序一致。
        int[] prepOrder = prepareOrder(columns);
        for (int pk2 = 0; pk2 < cells; pk2++) {
            int column = prepOrder[pk2];
            int ci = column % columns;
            int cj = column / columns;
            if (!field.ready(ci, cj)) {
                tops[column] = -1.0F;
                // colBakeTop 是 tile 烘焙的高度来源（emitRect 的 src），必须和 tops 一起置空，
                // 否则没就绪的柱子会带着上一轮的陈旧高度被烘进 tile
                colBakeTop[column] = -1.0F;
                colAlpha[column] = 0;
                continue;
            }
            long key = field.columnKey(ci, cj);
            if (!colPrepared[column] || colKey[column] != key) {
                if (preparedNow >= maxPerFrame || prepOutOfBudget
                        || System.nanoTime() > prepDeadline) {
                    // 这一帧的准备预算用完了：留到下一帧，别把一帧拖成几十上百毫秒。
                    // prepOutOfBudget 旗标让超时后的剩余槽位只查 boolean，
                    // 不再每槽读一次 System.nanoTime()（512 档加载期 ≈ 5ms/帧 白花在读时钟上）
                    prepOutOfBudget = prepOutOfBudget || budgeted;
                    tops[column] = -1.0F;
                    colBakeTop[column] = -1.0F;
                    colAlpha[column] = 0;
                    prepPending++;
                    continue;
                }
                prepareColumn(field, column, ci, cj, per, key);
                // 记下这一帧重算过哪些柱子：tile 化几何靠它把所在 tile（含边界邻居）标脏重烘
                preparedColumns[preparedNow] = column;
                preparedNow++;
            }
            readyOrder[readyColumns++] = column;
        }
        preparedThisFrame = preparedNow;
        fadingColumns = 0;
        fadingCount = 0;
        for (int k = 0; k < readyColumns; k++) {
            int column = readyOrder[k];
            int ci = column % columns;
            int cj = column / columns;
            // born 现在是微秒（含同帧逐柱错峰，见 SiteField#drawnAt）：CPU 淡入的 t 按微秒算，
            // 与 GPU（colBornSec）同一套数值 —— fallback 与 shader 路径自动一致
            long born = field.drawnAt(ci, cj, now);
            // 两条模式的 CPU 侧（legacy 路径 / colAlpha）参数各自独立，不混用：
            //   块：250/150ms、起点 0.25/0.35（那块地没有逐柱信息，只能整块渐入）
            //   逐柱：180/150ms、起点 0（一根柱子从完全透明升上来，才叫逐柱淡入）
            int fadeMs = columnRevealNow ? columnFadeMsOf(per)
                    : (per == 1 ? DETAIL_FADE_MS : FADE_MS);
            float floor = columnRevealNow ? 0.0F
                    : (per == 1 ? DETAIL_FADE_FLOOR : FADE_FLOOR);
            float t = instant || colNoFade[column] || fadeMs <= 0 ? 1.0F
                    : Mth.clamp((now * 1000L - born) / (fadeMs * 1000.0F), 0.0F, 1.0F);
            // 竖向比例按字段给：大沙盘在史诗地形下按覆盖范围等比压扁（见 SiteMapSampler），
            // 精读固定 VERTICAL_BLOCKS —— 两者各自的观感和采样步长是配对的
            float height = (columnMax[column] - base) / span * RELIEF;
            height = Mth.clamp(height, 0.002F, RELIEF * 1.15F);
            // 精读不做「从地皮里长出来」那段：柱子直接到位，只有一点透明度过渡。
            // 长高动画在快速拖动时最抢眼 —— 每根新柱子都要花时间站起来，看着就是慢半拍。
            float grow = per == 1 ? 1.0F : smooth(t);
            // colBakeTop 不含 heightScale：tile 几何烘这一份，切层的高度过渡在矩阵 mz 列里乘。
            // shader 路径烘 colFullHeight（最终高度，生长 GPU 算，地物用 UV0.y 豁免压扁）；
            // fallback 路径烘 colBakeTop（长高中这帧，动画期重烘）
            colFullHeight[column] = height;
            colBakeTop[column] = height * grow;
            tops[column] = height * grow * heightScale;
            // fade shader（精读）的出生时刻：只跟柱子自己第一次被画的时间走 ——
            // 拖进来的新边（colNoFade）也一样逐柱淡入（tile 路径没有冻结，不会把半透明冻住）；
            // 只有 site.instantReveal 配置要求完全无动画时才直接给个远远的过去。
            // 过渡的 instantColumns <b>不</b>在这里生效：已采到的柱子 born 早就是过去，
            // 天然瞬时；新到的柱子逐柱淡入，比「整块硬弹出」柔和得多。
            colBornSec[column] = (YardSiteConfig.SITE_INSTANT_REVEAL.get() || fadeMs <= 0)
                    ? -10000.0F
                    : (float) (born - fadeEpochMs * 1000L) * 1.0E-6F;
            // 圆形视野完全由屏幕空间遮罩（drawWindowMask）负责：几何不再按 edgeFade
            // 逐列渐隐/切割（30 号文档 §9），方窗内有数据的柱子一律照常画到数据边缘
            colAlpha[column] = (int) (255.0F * (floor + (1.0F - floor) * t));
            if (t < 1.0F) {
                fadingColumns++;
                if (fadingCount < fadingOrder.length) {
                    fadingOrder[fadingCount++] = column;
                }
            }
        }
    }

    /**
     * 窗口整体平移 (dx, dy) 格时，把柱子缓存按同样方向搬一遍：{@code 新[ci] = 旧[ci - dx]}。
     *
     * <p>和 {@code ChunkSitePlanner#syncWindowShift} 搬格子是同一套方向，搬完两边又对上了：
     * 旧的第 {@code ci-dx} 根柱子，正是现在该画在第 {@code ci} 根位置上的那块地。
     * 不搬的话，每拖一格所有列的身份键都会变（坐标变了），只能整窗重算 ——
     * 分摊预算下就是「画面从上往下一行行长出来」。
     *
     * <p>搬过去以后，新进来的边条（{@code dx>0} 时是左侧 {@code |dx|} 列）留着旧内容，
     * 但它们的 {@code colKey} 与新数据的键对不上，下一轮自然重算：每拖一格只算几十根。
     */
    private void shiftColumnCache(int columns, int per, int fine, int dx, int dy) {
        int span = columns * columns;
        if (Math.abs(dx) >= columns || Math.abs(dy) >= columns || colKey.length < span) {
            // 位移超过一个窗口宽：当成整体换内容，老实重算。
            // 这条路上冻结偏移没法累加（数据搬的量和矩阵平移量对不上了）→ 连几何一起作废。
            Arrays.fill(colPrepared, false);
            Arrays.fill(colNoFade, false);
            geomValid = false;
            // 内容整体换了：发牌游标复位
            columnPlanner.reset();
            // colPrepared 已全作废：丢掉 patch 请求会由整窗重备自愈
            patchCount = 0;
            return;
        }
        // 窗口一搬，「槽位号 → 世界柱」的映射变了：排着的 patch 请求按旧槽位执行会把旧数据
        // 写进错误的 tile 位置。但<b>不能清队</b>——被丢请求的列 colPrepared/colKey 搬移后
        // 依然匹配（stamp 跟 Cell 走），不会重新 prepare，也就永远没有几何 = 「拖多之后
        // 中间缺一块」的洞（30 号文档 §6）。按搬移量把请求重映射到同一根世界柱的新槽位。
        if (patchCount > 0) {
            remapPatchQueue(columns, dx, dy);
        }
        // 这一帧的窗口位移要记进「冻结偏移」：拖动节流时几何不重建，靠矩阵平移顶上
        // （内容仍然对 —— 数据跟着搬了；新进窗口的格子由补丁块补）
        //
        // 一列在模型空间里有多宽：法是用 model() 的换算（cell/(fine-1)*2-1），
        // 所以一列（per 个细格）= 2·per/(fine-1)。以前这里写死 2/columns ——
        // 精读 per=1、fine=columns 时每格偏小 0.8%，拖几十格能累积到半个格子，
        // 停下重建那一帧画面会「跳一下」。
        float colStep = 2.0F * Math.max(1, per) / Math.max(1, fine - 1);
        deferCellStep = colStep;
        deferCellX -= dx * colStep;
        deferCellY -= dy * colStep;
        windowShifted = true;
        // 显形时刻是「世界柱」的属性（tile 世界锚定，搬移后同一根柱子还是同一个显形时刻），
        // 跟着数据一起搬，不然搬过来的柱子会拿到邻居的显形时刻
        shiftArray(colRevealSec, columns, dx, dy);
        // 但 `shiftArray` 只搬不清：新进窗口的那条带子，槽位里留着「原来待在那儿的那根柱子」
        // 的显形时刻。新柱子继承它 = 几何在显存里、alpha 却按别人的时刻算 ——
        // 继承到「未来时刻」就是一块洞，过一会儿才回填（2026-11-29 实机黑框的主因之一）。
        // 所以带子上的显形时刻/到达时刻必须清零，让它们第一次进几何时重新计时。
        clearRevealStrip(columns, dx, dy);
        // 这些记的是「这块地的数据/观感」，跟着地块一起搬
        shiftArray(columnMax, columns, dx, dy);
        shiftArray(colRgb, columns, dx, dy);
        shiftArray(colSeed, columns, dx, dy);
        shiftArray(colSideTop, columns, dx, dy);
        shiftArray(colSideBottom, columns, dx, dy);
        shiftArray(colSeabed, columns, dx, dy);
        shiftArray(colWet, columns, dx, dy);
        shiftArray(colBiome, columns, dx, dy);
        shiftArray(colHighlight, columns, dx, dy);
        shiftArray(colPrepared, columns, dx, dy);
        shiftArray(colNoFade, columns, dx, dy);
        shiftArray(colKey, columns, dx, dy);
        // 柱子取的细格下标是「窗口内坐标」：搬过来的还是旧窗口的值，按平移量挪回去
        // （颜色不用改 —— 颜色属于地块，地块跟着搬了；但 retint / 悬浮提示要按新坐标查）
        shiftArray(colCellX, columns, dx, dy);
        shiftArray(colCellY, columns, dx, dy);
        int cellDx = dx * per;
        int cellDy = dy * per;
        if (cellDx != 0 || cellDy != 0) {
            for (int cj = 0; cj < columns; cj++) {
                for (int ci = 0; ci < columns; ci++) {
                    int column = cj * columns + ci;
                    colCellX[column] -= cellDx;
                    colCellY[column] -= cellDy;
                }
            }
        }
        // 四边是纯几何（只跟列号走）：搬过去会错位一格，按新列号重算一遍。
        // 16384 列 × 4 个数，比重算 terrainLook 便宜两个数量级。
        for (int cj = 0; cj < columns; cj++) {
            int f0 = cj * per;
            int f1 = Math.min(fine - 1, f0 + per - 1);
            float cy = (f0 + f1) * 0.5F;
            float hy = (f1 - f0 + 1) * 0.5F;
            for (int ci = 0; ci < columns; ci++) {
                int s0 = ci * per;
                int s1 = Math.min(fine - 1, s0 + per - 1);
                float cx = (s0 + s1) * 0.5F;
                float hx = (s1 - s0 + 1) * 0.5F;
                int column = cj * columns + ci;
                edgeX0[column] = model(fine, cx - hx);
                edgeX1[column] = model(fine, cx + hx);
                edgeY0[column] = model(fine, cy - hy);
                edgeY1[column] = model(fine, cy + hy);
            }
        }
        // 新露出来的那条边：缓存是搬过去的旧内容，标记未准备，下一轮按新数据重算。
        // 只算这条边（几十根），一帧内补完 —— 这就是拖动时不再「整屏刷一遍」的关键。
        // 新边同时标记「不渐入」：它是补边块画的一次性烘焙，渐入会被永久冻住（见 colNoFade）
        if (dx > 0) {
            markUnprepared(columns, columns - dx, columns, 0, columns);
            markNoFade(columns, columns - dx, columns, 0, columns);
        } else if (dx < 0) {
            markUnprepared(columns, 0, -dx, 0, columns);
            markNoFade(columns, 0, -dx, 0, columns);
        }
        if (dy > 0) {
            markUnprepared(columns, 0, columns, columns - dy, columns);
            markNoFade(columns, 0, columns, columns - dy, columns);
        } else if (dy < 0) {
            markUnprepared(columns, 0, columns, 0, -dy);
            markNoFade(columns, 0, columns, 0, -dy);
        }
    }

    /** 把一块矩形区域标成「不渐入」（搬窗口进来的新边，见 colNoFade）。 */
    private void markNoFade(int columns, int ci0, int ci1, int cj0, int cj1) {
        for (int cj = cj0; cj < cj1; cj++) {
            int base = cj * columns;
            Arrays.fill(colNoFade, base + ci0, base + ci1, true);
        }
    }

    /** 把一块矩形区域的柱子标记为「没准备」，下一轮 collect 会重算它。 */
    private void markUnprepared(int columns, int ci0, int ci1, int cj0, int cj1) {
        for (int cj = cj0; cj < cj1; cj++) {
            int base = cj * columns;
            Arrays.fill(colPrepared, base + ci0, base + ci1, false);
        }
    }

    /**
     * 方阵搬移：行内挪 {@code dx}、行间挪 {@code dy}，{@code 新[ci] = 旧[ci - dx]}。
     * 源和目标是同一个数组，重叠区由 {@link System#arraycopy} 自己按 memmove 处理。
     */
    /**
     * 窗口搬移后，把<b>新进窗口的那条带子</b>上的显形时刻清掉（{@link #shiftArray} 只搬不清）。
     *
     * <p><b>带子在哪一端，由 arraycopy 的方向决定，不是由「往哪边拖」决定。</b>
     * {@code shiftArray} 在 {@code dx>0} 时执行 {@code a[base] ← a[base+dx]}，搬完之后：
     * <pre>
     *   [base, base+columns-dx)          ← 搬过来的有效数据
     *   [base+columns-dx, base+columns)  ← 旧值残留 = 新进窗口的那条带子
     * </pre>
     * 所以 dx&gt;0 要清的是<b>右端</b> {@code columns-dx} 列，dx&lt;0 才是左端；纵向同理。
     *
     * <p>2026-11-29 19:4x 之前这里写反了（dx&gt;0 清左端）：结果是<b>新进窗口的列继承了
     * 上一根柱子的显形时刻（通常早已过去）→ 烘进来就满亮</b>，而真正搬过来的有效列被清零、
     * 又淡入一次。作者反复看到的「总有不遵循统一调度的柱子」就是这条带子。
     */
    private void clearRevealStrip(int columns, int dx, int dy) {
        if (dx > 0) {
            int from = columns - Math.min(dx, columns);
            for (int cj = 0; cj < columns; cj++) {
                int base = cj * columns;
                Arrays.fill(colRevealSec, base + from, base + columns, 0.0F);
                Arrays.fill(colBornSec, base + from, base + columns, 0.0F);
            }
        } else if (dx < 0) {
            int end = Math.min(-dx, columns);
            for (int cj = 0; cj < columns; cj++) {
                int base = cj * columns;
                Arrays.fill(colRevealSec, base, base + end, 0.0F);
                Arrays.fill(colBornSec, base, base + end, 0.0F);
            }
        }
        if (dy > 0) {
            int from = (columns - Math.min(dy, columns)) * columns;
            int end = columns * columns;
            Arrays.fill(colRevealSec, from, end, 0.0F);
            Arrays.fill(colBornSec, from, end, 0.0F);
        } else if (dy < 0) {
            int end = Math.min(-dy, columns) * columns;
            Arrays.fill(colRevealSec, 0, end, 0.0F);
            Arrays.fill(colBornSec, 0, end, 0.0F);
        }
    }

    private static void shiftArray(int[] a, int columns, int dx, int dy) {
        int rows = columns - Math.abs(dy);
        if (dy > 0) {
            System.arraycopy(a, dy * columns, a, 0, rows * columns);
        } else if (dy < 0) {
            System.arraycopy(a, 0, a, -dy * columns, rows * columns);
        }
        if (dx > 0) {
            int len = columns - dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base + dx, a, base, len);
            }
        } else if (dx < 0) {
            int len = columns + dx;
            int shift = -dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base, a, base + shift, len);
            }
        }
    }

    private static void shiftArray(float[] a, int columns, int dx, int dy) {
        int rows = columns - Math.abs(dy);
        if (dy > 0) {
            System.arraycopy(a, dy * columns, a, 0, rows * columns);
        } else if (dy < 0) {
            System.arraycopy(a, 0, a, -dy * columns, rows * columns);
        }
        if (dx > 0) {
            int len = columns - dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base + dx, a, base, len);
            }
        } else if (dx < 0) {
            int len = columns + dx;
            int shift = -dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base, a, base + shift, len);
            }
        }
    }

    private static void shiftArray(long[] a, int columns, int dx, int dy) {
        int rows = columns - Math.abs(dy);
        if (dy > 0) {
            System.arraycopy(a, dy * columns, a, 0, rows * columns);
        } else if (dy < 0) {
            System.arraycopy(a, 0, a, -dy * columns, rows * columns);
        }
        if (dx > 0) {
            int len = columns - dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base + dx, a, base, len);
            }
        } else if (dx < 0) {
            int len = columns + dx;
            int shift = -dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base, a, base + shift, len);
            }
        }
    }

    private static void shiftArray(boolean[] a, int columns, int dx, int dy) {
        int rows = columns - Math.abs(dy);
        if (dy > 0) {
            System.arraycopy(a, dy * columns, a, 0, rows * columns);
        } else if (dy < 0) {
            System.arraycopy(a, 0, a, -dy * columns, rows * columns);
        }
        if (dx > 0) {
            int len = columns - dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base + dx, a, base, len);
            }
        } else if (dx < 0) {
            int len = columns + dx;
            int shift = -dx;
            for (int row = 0; row < columns; row++) {
                int base = row * columns;
                System.arraycopy(a, base, a, base + shift, len);
            }
        }
    }

    /**
     * 计数排序，输出从远到近。
     *
     * <p>只用<b>地面深度</b>（柱子脚下那一点），不把柱顶高度算进去：柱子是竖直的，
     * 前后关系由脚下位置决定。把柱顶算进去会把远处的高山当成「离相机更近」，
     * 一转到某些角度它就压到近处低柱的前面 —— 相邻柱子/地物就会一会这个在前、
     * 一会那个在前，也就是看到的闪烁。桶也加细到 65536，边界抖动小到看不见。
     */
    private void sortByDepth(int columns) {
        Arrays.fill(counts, 0);
        for (int k = 0; k < readyColumns; k++) {
            int column = readyOrder[k];
            float mx = modelOf(columns, column % columns);
            float my = modelOf(columns, column / columns);
            float depth = r[6] * mx + r[7] * my;
            int slot = Mth.clamp((int) ((depth + 1.8F) * (BUCKETS / 3.6F)), 0, BUCKETS - 1);
            bucket[k] = slot;
            colBucket[column] = slot;
            counts[slot]++;
        }
        int sum = 0;
        for (int b = 0; b < BUCKETS; b++) {
            write[b] = sum;
            sum += counts[b];
        }
        for (int k = 0; k < readyColumns; k++) {
            sorted[write[bucket[k]]++] = readyOrder[k];
        }
    }

    /**
     * 本帧的模型深度极值：深度 = r·(gx, gy, mz)，gx/gy 乘过柱宽和精读平移、mz 是高度，
     * 三项的合成范围随相机角度、柱宽、平移变 —— 映射进深度带前必须按真实范围归一，
     * 不然远侧的深度会超出带端被远裁剪面整段裁掉（1.20.1 实测：从顶视图转过一定角度后，
     * 远侧低柱成片消失露出背景色；1.21.1 窗口宽没露馅而已）。
     */
    private void computeDepthRange() {
        float w = renderWidth;
        // <b>必须含冻结偏移</b>：拖动时顶点一个都没改，屏幕位置靠矩阵平移过去，
        // 而深度也是从「平移后的位置」算的。带子不跟着挪的话，拖出去的远端会落到带外
        // 被远裁剪面切掉 —— 作者 2026-11-27 报的「拖远了远处整片没了」就是这个。
        float sx = shiftX + deferCellX;
        float sy = shiftY + deferCellY;
        float gxMin = (sx - 1) * w;
        float gxMax = (sx + 1) * w;
        float gyMin = (sy - 1) * w;
        float gyMax = (sy + 1) * w;
        float low = Float.min(r[6] * gxMin, r[6] * gxMax)
                + Float.min(r[7] * gyMin, r[7] * gyMax)
                + Float.min(r[8] * 0.0F, r[8] * RELIEF);
        float high = Float.max(r[6] * gxMin, r[6] * gxMax)
                + Float.max(r[7] * gyMin, r[7] * gyMax)
                + Float.max(r[8] * 0.0F, r[8] * RELIEF);
        depthMin = low;
        depthMax = Math.max(high, low + 1.0E-4F);
    }

    private void buildRotation() {
        rotation.identity();
        rotation.rotateZ(roll);
        rotation.rotateX(pitch);
        rotation.rotateZ(yaw);
        rotation.get(raw);
        // JOML 按列存，这里摊成按行，省掉每次取数时的下标换算
        r[0] = raw[0];
        r[1] = raw[3];
        r[2] = raw[6];
        r[3] = raw[1];
        r[4] = raw[4];
        r[5] = raw[7];
        r[6] = raw[2];
        r[7] = raw[5];
        r[8] = raw[8];
    }

    /** 四个朝向的固定亮度（不再随相机变，见字段注释）。 */
    private void setFaceVisibility() {
        // 四个面的亮度：<b>固定太阳方向</b>（西北偏上），不再带「正对相机就亮」的补光。
        //
        // 为什么去掉补光：几何改成模型空间烘焙之后，旋转只换矩阵、不再重算颜色，
        // 亮度必须是烘焙时就定死的值 —— 跟着相机走的话，转一下颜色就对不上了。
        // 好处是转动时明暗完全稳定（原来的补光会让同一面墙随角度变亮变暗，看起来在闪）。
        // 取默认俯角下的补光值当基准，默认视角的观感和旧版几乎一致。
        faceEast = r[6] >= 0.0F;
        faceWest = r[6] < 0.0F;
        faceSouth = r[7] >= 0.0F;
        faceNorth = r[7] < 0.0F;
        lightEast = faceLight(1.0F, 0.0F, REF_VX, REF_VY);
        lightWest = faceLight(-1.0F, 0.0F, REF_VX, REF_VY);
        lightSouth = faceLight(0.0F, 1.0F, REF_VX, REF_VY);
        lightNorth = faceLight(0.0F, -1.0F, REF_VX, REF_VY);
    }

    /** 默认视角下相机在地面上的方向（单位向量），只用来定四个面的固定亮度。 */
    private static final float REF_VX;
    private static final float REF_VY;

    static {
        // 和 buildRotation() 同一套：Rz(roll)·Rx(pitch)·Rz(yaw)，取第三行的水平分量
        float sp = (float) Math.sin(DEFAULT_PITCH);
        float vx = sp * (float) Math.sin(DEFAULT_YAW);
        float vy = sp * (float) Math.cos(DEFAULT_YAW);
        float len = (float) Math.sqrt(vx * vx + vy * vy);
        REF_VX = len < 1.0E-4F ? 0.7071F : vx / len;
        REF_VY = len < 1.0E-4F ? 0.7071F : vy / len;
    }

    /** 一面墙的亮度：西北固定太阳（0.14）+ 正对相机补光（0.08），底噪 0.78。
     *  落成动画的地物也用同一个公式（入参换成冻结的精读旋转），交接前后地物亮度逐位一致。 */
    static float faceLight(float nx, float ny, float vx, float vy) {
        float sun = Math.max(0.0F, nx * -0.70710677F + ny * -0.70710677F);
        float view = Math.max(0.0F, nx * vx + ny * vy);
        return Math.min(1.0F, 0.78F + 0.14F * sun + 0.08F * view);
    }

    /**
     * 台阶墙「撑到一像素」用的<b>参考</b>竖向投影系数（= sin 俯角）。
     *
     * <p>实际值是 sin(俯角)，在 0.22~1.40 的俯仰范围里从 0.218 变到 0.985。几何烘焙在模型空间、
     * 墙高一旦写进顶点就固定了，所以这里只能取一个折中值：默认视角（0.95 rad ≈ 0.81）下墙约
     * 2 个设备像素，俯视略薄、平视略厚。取固定值的唯一目的是让<b>竖直转不用重建几何</b>。
     */
    private static final float WALL_VERT = floatProperty("yardsite.wall.vert", 0.60F);

    /** 细格序号（可以是半格）→ 模型坐标。 */
    private static float model(int fine, float cell) {
        return cell / (fine - 1) * 2.0F - 1.0F;
    }

    /** 柱子中心 → 模型坐标（排序算深度用）。 */
    private static float modelOf(int columns, int c) {
        return (c + 0.5F) / columns * 2.0F - 1.0F;
    }

    /**
     * 模型坐标 → 「模型空间烘焙坐标」，然后交给 {@link #emit}。
     *
     * <p>横向（地图平面）按 widthScale 撑开：柱子变粗的同时间距、底板、占地框一起拉开，
     * 所以永远正好拼合，不会挤成一团；高度轴不跟着撑，所以粗了就相对更矮更敦实，
     * 细了就相对更尖 —— 这才是一个看得见的「粗细」旋钮（滚轮缩放是整体等比放大，两者不同）。
     * shiftX/Y 是精读「中心停在两个区块之间」的那点差额：直接平移整块地形，拖动因此是
     * 连续滑动而不是攒满一格弹一下。
     */
    private void vertex(VertexConsumer c, float ox, float oy, float s,
                        float mx, float my, float mz, int argb) {
        float w = renderWidth;
        // 注意：这里<b>不加</b> shiftX/Y。精读的亚格平移是整张图的纯平移，放进屏幕矩阵就够了
        // （见 screenMatrix），这样拖动时 shift 一直在变也不用重建几何。
        emit(c, ox, oy, s, mx * w, my * w, mz, argb);
    }

    /**
     * 投影空间深度 → GUI 深度。
     *
     * <p>深度必须用<b>和顶点位置同一套坐标</b>（横向乘过 {@code renderWidth}、加过
     * {@code shiftX/Y}），否则柱宽 ≠ 1 或精读平移时，深度和位置对不上，遮挡就错。
     * 结果钳在安全带里：极端高度缩放也不会跑出 GUI 的可视深度范围被裁掉。
     */
    private float guiDepth(float depth) {
        if (!GPU_DEPTH || OLD_BAND) return 200.0F + 110.0F * depth;
        // 模型深度按本帧真实极值归一 → 平台标定的 [远端, 近端]：远端贴着远裁剪面内侧，
        // 近端留在 GUI 平面（文字/按钮所在的 z≈0）的远侧 —— 文字永远压在地形上面
        float t = Mth.clamp((depth - depthMin) / (depthMax - depthMin), 0.0F, 1.0F);
        return depthFarZ + (depthNearZ - depthFarZ) * t;
    }

    /**
     * 设备像素 / GUI 单位的比例（{@code Window#getGuiScale}）：
     * GUI 几何最后是按设备像素光栅化的，「一像素以下的薄片能不能稳住」由它决定。
     * 拿不到窗口（离线自检、无客户端）就按 2 倍算。
     */
    private static float deviceGuiScale() {
        if (guiScale > 0.0F) return guiScale;
        try {
            guiScale = (float) Math.max(1.0,
                    net.minecraft.client.Minecraft.getInstance().getWindow().getGuiScale());
        } catch (Throwable ignored) {
            guiScale = 2.0F;
        }
        return guiScale;
    }

    /**
     * 一面从 {@code low} 到 {@code high} 的墙：{@code (ax,ay)→(bx,by)} 是它的水平走向。
     *
     * <p><b>不足一像素的台阶要撑到一像素、画成单色</b>（见 {@link #minWall}）：竖向是
     * 300:1 压缩，一个方块的落差在沙盘上只有约半个像素。这种薄片有两个毛病，而且都只在旋转时
     * 露出来 —— ① 覆盖在 0 / 1 像素之间跳（屏幕空间走样，表现为「贴在岸边的亮点在闪」）；
     * ② 插值色会随亚像素位置在「顶色 ↔ 土石色」之间滑，同一个像素忽草色忽土色。
     * 撑到一像素之后它永远盖住同一行、颜色也不动了，海岸线才是一条稳定的细边。
     *
     * @return 这一面墙提交了几个四边形
     */
    private int wall(VertexConsumer c, float ox, float oy, float s,
                     float ax, float ay, float bx, float by,
                     float low, float high, int topRgb, int bottomRgb, int alpha,
                     float litTop, float litLow) {
        float h = high - low;
        if (bakeFixedTopology) {
            // 恒定拓扑：一定要发满 4 个顶点，哪怕高度是 0（零面积，不出像素）。
            // 这样这一列的顶点数就与邻居是否就绪 / 台阶多高无关，列级 patch 永远能就地改。
            if (h <= 0.001F) {
                int flat = shade(topRgb, litTop, alpha);
                vertex(c, ox, oy, s, ax, ay, low, flat);
                vertex(c, ox, oy, s, bx, by, low, flat);
                vertex(c, ox, oy, s, bx, by, low, flat);
                vertex(c, ox, oy, s, ax, ay, low, flat);
                return 1;
            }
            int lipTop = shade(topRgb, litTop, alpha);
            int dirtBottom = shade(bottomRgb, litLow, alpha);
            vertex(c, ox, oy, s, ax, ay, high, lipTop);
            vertex(c, ox, oy, s, bx, by, high, lipTop);
            vertex(c, ox, oy, s, bx, by, low, dirtBottom);
            vertex(c, ox, oy, s, ax, ay, low, dirtBottom);
            return 1;
        }
        if (h <= 0.001F) return 0;
        if (minWall > 0.0F && h < minWall) {
            // 亚像素台阶：抬到 minWall 高、单色（顶色），永远占满一整行，不会一闪一闪
            float raised = low + minWall;
            int flat = shade(topRgb, litTop, alpha);
            vertex(c, ox, oy, s, ax, ay, raised, flat);
            vertex(c, ox, oy, s, bx, by, raised, flat);
            vertex(c, ox, oy, s, bx, by, low, flat);
            vertex(c, ox, oy, s, ax, ay, low, flat);
            return 1;
        }
        float lip = Math.min(h, 0.012F);
        int lipTop = shade(topRgb, litTop, alpha);
        int lipBottom = shade(topRgb, litTop * 0.90F, alpha);
        int dirtTop = shade(topRgb, litTop * 0.72F, alpha);
        int dirtBottom = shade(bottomRgb, litLow, alpha);
        // 台阶矮到「色界在屏幕上不到 SEG_MIN_PX 像素」时就只画一段：
        // 两段是为了让侧面有草皮/泥土的硬色界，可屏幕上一两像素根本看不出来，
        // 而每根柱子两个可见侧面就是省下两个四边形（大沙盘一帧能省两三万）。
        boolean twoSeg = h > lip * 2.0F
                && (minWall <= 0.0F || h > minWall * WALL_SEG_MIN_PX);
        if (twoSeg) {
            // 上段草皮、下段泥土/岩石：中间留一条硬色界，侧面不再是单色渐变
            vertex(c, ox, oy, s, ax, ay, high, lipTop);
            vertex(c, ox, oy, s, bx, by, high, lipTop);
            vertex(c, ox, oy, s, bx, by, high - lip, lipBottom);
            vertex(c, ox, oy, s, ax, ay, high - lip, lipBottom);
            vertex(c, ox, oy, s, ax, ay, high - lip, dirtTop);
            vertex(c, ox, oy, s, bx, by, high - lip, dirtTop);
            vertex(c, ox, oy, s, bx, by, low, dirtBottom);
            vertex(c, ox, oy, s, ax, ay, low, dirtBottom);
            return 2;
        }
        vertex(c, ox, oy, s, ax, ay, high, lipTop);
        vertex(c, ox, oy, s, bx, by, high, lipTop);
        vertex(c, ox, oy, s, bx, by, low, dirtBottom);
        vertex(c, ox, oy, s, ax, ay, low, dirtBottom);
        return 1;
    }

    /**
     * 画一格的礁盘贴片（水格顶面之上 0.0002 ≈ 0.1 px）。
     *
     * <p>贴片和水面都是共面的，所以这里同样不能留半透明：45% 的水色先在 CPU 上和
     * 已成一层的水面色合成，提交的是不透明片（见 {@link #topFace}）。
     */
    private int drawReefPatches(VertexConsumer c, float ox, float oy, float s,
                                int column, float z, int alpha, int waterTop) {
        if (column >= reefStamp.length || reefStamp[column] != reefStampNow) return 0;
        int start = reefStart[column];
        int num = reefNum[column];
        int a = (int) (alpha * 0.45F);
        if (a <= 6 || num <= 0) return 0;
        for (int pI = 0; pI < num; pI++) {
            int at = (start + pI) * 4;
            // 偏移只留一丝：贴片和水面同高、靠「后画」叠上去。原来抬 0.0015（≈0.6 px）
            // 会让贴片从格子北沿探出去半个像素，旋转时也在跳。
            int patch = (a << 24) | (reefColor[start + pI] & 0xFFFFFF);
            quadFlat(c, ox, oy, s, reefRect[at], reefRect[at + 1],
                    reefRect[at + 2], reefRect[at + 3], z + 0.0002F,
                    over(patch, waterTop));
        }
        return num;
    }

    /**
     * 柱顶面。柱子够大时（见 render 里的 {@code micro}）拆成 2×2 小色块，像粗像素贴图；
     * 512 档一根柱子才两三个像素，就退回一整块，不浪费面数。
     *
     * @return 这一根柱子实际提交了几个四边形
     */
    private int topFace(VertexConsumer c, float ox, float oy, float s,
                        float x0, float x1, float y0, float y1, float z, int column,
                        int rgb, int seabedRgb, int alpha, boolean wet, long seed,
                        boolean micro) {
        if (wet) {
            // 水面只画<b>一层</b>不透明四边形：海床色（浅滩沙 / 温水暖沙 / 深海墨蓝，
            // 每格算好）与 72% 水色先在 CPU 上合成，深浅仍然来自海床色差。
            //
            // 以前是「不透明海床片 + 半透明水面片」叠在同一个 z 上，靠 LEQUAL 让后画的
            // 水面盖上去。共面的两层片在大平面上，GPU 逐像素的深度比较会出现 1 LSB 的
            // 翻转：翻过去的像素把水面整片拒掉，直接露出海床 —— 深水海床是近黑的
            // 0x0D2436，于是水面里冒出一片黑灰斑点。缩小时一格才几像素，斑点连同格子
            // 一起被平均成均匀色；放大到一格几十像素后，斑点被放大成成片的黑灰纹路，
            // 转/缩放视角时纹路还在游走（2026-11-24 作者报「放大后整片水域一起闪」）。
            //
            // 合成成一层之后：没有半透明、没有共面的第二层，既不会重复混合，也不存在
            // 「海床还是水面」的二选一抽样。水面也不再参与 2×2 细分（陆地格那套粗像素
            // 质感）—— 4 个 ±6% 的子片放大后是一张棋盘格，水的颗粒感交给海床色差就够。
            int waterAlpha = (int) (alpha * 0.72F);
            int seabed = shade(seabedRgb, 1.0F, alpha);
            int surface = over(tint(rgb, waterAlpha, seed, 1), seabed);
            quadFlat(c, ox, oy, s, x0, x1, y0, y1, z, surface);
            return 1 + drawReefPatches(c, ox, oy, s, column, z, alpha, surface);
        }
        if (micro) {
            float mx = (x0 + x1) * 0.5F;
            float my = (y0 + y1) * 0.5F;
            quadFlat(c, ox, oy, s, x0, mx, y0, my, z, tint(rgb, alpha, seed, 1));
            quadFlat(c, ox, oy, s, mx, x1, y0, my, z, tint(rgb, alpha, seed, 2));
            quadFlat(c, ox, oy, s, x0, mx, my, y1, z, tint(rgb, alpha, seed, 3));
            quadFlat(c, ox, oy, s, mx, x1, my, y1, z, tint(rgb, alpha, seed, 4));
            return 4;
        }
        vertex(c, ox, oy, s, x0, y0, z, tint(rgb, alpha, seed, 1));
        vertex(c, ox, oy, s, x1, y0, z, tint(rgb, alpha, seed, 2));
        vertex(c, ox, oy, s, x1, y1, z, tint(rgb, alpha, seed, 3));
        vertex(c, ox, oy, s, x0, y1, z, tint(rgb, alpha, seed, 4));
        return 1;
    }

    private static int tint(int rgb, int alpha, long seed, int salt) {
        return shade(rgb, 0.94F + hashTint(seed, salt) * 0.12F, alpha);
    }

    /**
     * 顶面微色块的 rgb（不带 alpha）：和 {@link #tint} 同一份公式。
     *
     * <p>落成动画的柱子顶面要和精读逐像素一致 —— 精读在 {@code micro} 档把一格顶面拆成
     * 2×2 小色块（粗像素贴图质感），动画只画一整块平色，作者一眼看出「柱子的材质不一样」。
     * 所以把这个抖动开放出去，两边用同一个 seed、同一个 salt。
     */
    static int tintRgb(int rgb, long seed, int salt) {
        return shade(rgb, 0.94F + hashTint(seed, salt) * 0.12F, 255) & 0xFFFFFF;
    }

    /**
     * 半透明色 {@code src} 叠在不透明色 {@code dst} 上，返回合成后的颜色（ARGB）。
     *
     * <p>用来把「海床 + 半透明水面」这种共面的两层片在 CPU 上先合成一层。GUI 里共面的
     * 两层片在放大后会出现逐像素的深度翻转（见 {@link #topFace}），合成成一层才是稳的。
     */
    private static int over(int src, int dst) {
        int sa = (src >>> 24) & 0xFF;
        if (sa >= 255) return src;
        if (sa <= 0) return dst;
        int da = (dst >>> 24) & 0xFF;
        int inv = 255 - sa;
        int outA = sa + da * inv / 255;
        if (outA <= 0) return 0;
        int sr = (src >> 16) & 0xFF;
        int sg = (src >> 8) & 0xFF;
        int sb = src & 0xFF;
        int dr = (dst >> 16) & 0xFF;
        int dg = (dst >> 8) & 0xFF;
        int db = dst & 0xFF;
        int r = (sr * sa + dr * da * inv / 255) / outA;
        int g = (sg * sa + dg * da * inv / 255) / outA;
        int b = (sb * sa + db * da * inv / 255) / outA;
        return (Mth.clamp(outA, 0, 255) << 24) | (Mth.clamp(r, 0, 255) << 16)
                | (Mth.clamp(g, 0, 255) << 8) | Mth.clamp(b, 0, 255);
    }

    /**
     * 收集这一帧所有地物实例。位置/形态/概率和以前一样，只是不再立刻画：
     * 每个实例记下自己的位置和深度桶，等和柱子侧壁一起按深度合并排序后再画。
     */
    private void collectProps(SiteField field) {
        propCount = 0;
        if (!showProps) {
            // 关掉地物也要把「按列索引」清空：补边会用 propColStart 取某一列的地物，
            // 残留上一帧的区间会画出已经不该存在的东西
            indexPropsByColumn(field.columns());
            return;
        }
        if (field != propCacheField) {
            // 换图：另一张图的格子版本号没有可比性，缓存整批作废
            Arrays.fill(propCache, null);
            Arrays.fill(propCacheKey, 0L);
            propCacheField = field;
        }
        int cols = field.columns();
        int nBiomes = field.biomes().size();
        boolean detail = field.detailView();
        float baseUnit = blockUnit(field);
        for (int k = 0; k < readyColumns; k++) {
            int column = readyOrder[k];
            float top = tops[column];
            if (top < 0.0F || colAlpha[column] <= 8) continue;
            int b = colBiome[column];
            if (b < 0 || b >= nBiomes) continue;
            // 两种视图共用：实例包按列缓存（键 = 列数据版本 × 配色版本），
            // 命中后每帧只剩装填（addProp）—— 大沙盘以前每帧现算全部实例
            PropInstance[] inst = propInstancesFor(field, column);
            float dx = edgeX1[column] - edgeX0[column];
            float dy = edgeY1[column] - edgeY0[column];
            for (PropInstance p : inst) {
                float unit = baseUnit * propScale(p.style(), detail) * sizeBase(detail)
                        * SiteEditorPrefs.size(p.style().ordinal(), detail);
                float px = edgeX0[column] + p.fx() * dx;
                float py = edgeY0[column] + p.fz() * dy;
                SiteLandmarkModels.Model model = SiteLandmarkModels.model(
                        p.style(), p.variant(), p.leaf(), p.accent());
                // 完整面片模式（PROP_LOD_ENABLED）才要面片：默认走分层近似盒，
                // 登记了也不会被画，白占内存
                SitePropMeshes.Ref meshRef = propLod ? SitePropMeshes.request(
                        p.style(), p.variant(), p.leaf(), p.accent()) : null;
                // 地物始终排在自己柱子之后：它站在柱顶上，不能被自己的柱顶盖掉。
                // 阴影已整体删除（2026-11-26），propShadow 只是无人消费的残留数据。
                addProp(column, px, py, top, unit, model, 0.0F, p.submerged(),
                        colBucket[column], meshRef);
                if (p.submerged()) {
                    // 礁盘贴片：足迹投到水格顶面上（海床之上、半透明水面之下）——
                    // 图块的一部分，任何俯仰角都不会被前面格子的水面叠层盖掉
                    addReefPatch(field, column, p.fx(), p.fz(), model,
                            unit, dx, dy, colRgb[column]);
                }
            }
        }
        indexPropsByColumn(cols);
    }

    /**
     * 按列计数排序一遍地物索引（{@link #propColStart} / {@link #propColOrder}）。
     *
     * <p>只给补边用：窗口搬了一格，新进窗口那一列的地物要跟着柱子一起重画，
     * 而 {@link #propColumn} 是按深度桶排过序的，同列不连续。
     * 成本 O(n + columns²)，每帧都做也无所谓（排序本来就 O(n log n)）。
     */
    private void indexPropsByColumn(int cols) {
        int cells = cols * cols;
        if (propColStart.length < cells + 1) propColStart = new int[cells + 1];
        if (propColCursor.length < cells) propColCursor = new int[cells];
        if (propColOrder.length < propCount) propColOrder = new int[Math.max(1024, propCount)];
        Arrays.fill(propColStart, 0, cells + 1, 0);
        for (int e = 0; e < propCount; e++) {
            int c = propColumn[e];
            if (c >= 0 && c < cells) propColStart[c + 1]++;
        }
        for (int i = 0; i < cells; i++) propColStart[i + 1] += propColStart[i];
        System.arraycopy(propColStart, 0, propColCursor, 0, cells);
        for (int e = 0; e < propCount; e++) {
            int c = propColumn[e];
            if (c >= 0 && c < cells) propColOrder[propColCursor[c]++] = e;
        }
    }

    /**
     * 这一格该摆哪些地物（带缓存）。键 = 列数据版本 × 配色/密度版本：
     * 拖动搬过来的格子 stamp 不变、颜色没改，版本就一样，于是平时一次都不用重算。
     *
     * <p>两种视图都走这里：精读 {@link #collectDetailProps}、大沙盘
     * {@link #collectSandboxProps}（大沙盘 2026-11-28 之前是每帧现算 ——
     * 满窗 40~80 万次 hashTint ≈ 3-8 ms/帧，是「tile 化了还卡」的主力之一）。
     */
    private PropInstance[] propInstancesFor(SiteField field, int column) {
        int prefsVersion = SiteEditorPrefs.version();
        long key = colKey[column] * 0x9E3779B97F4A7C15L ^ (prefsVersion * 0x2545F4914F6CDD1DL);
        PropInstance[] cached = propCache[column];
        if (cached != null && propCacheKey[column] == key) return cached;
        scratchProps.clear();
        if (field.detailView()) {
            collectDetailProps(field, colSeed[column], colBiome[column], colWet[column],
                    colRgb[column], scratchProps);
        } else {
            int b = colBiome[column];
            List<BiomeInfo> biomes = field.biomes();
            BiomeInfo info = b >= 0 && b < biomes.size() ? biomes.get(b) : null;
            Landmark landmark = info == null ? null : landmarkAt(field, b, colWet[column]);
            if (landmark != null) {
                float viewScale = 1.0F;
                int cols = field.columns();
                if (cols > 256) {
                    float f = 256.0F / cols;
                    viewScale = f * f;
                }
                collectSandboxProps(colSeed[column], info, landmark, viewScale,
                        colWet[column], colRgb[column], scratchProps);
            }
        }
        PropInstance[] built = scratchProps.isEmpty()
                ? NO_PROPS : scratchProps.toArray(new PropInstance[0]);
        propCache[column] = built;
        propCacheKey[column] = key;
        return built;
    }

    /**
     * 大沙盘一列的地物实例（按柱内比例给位置，水下沉色已烘进 leaf/accent）——
     * 纯函数，结果按「列数据版本 × 配色版本」缓存（见 {@link #propInstancesFor}）。
     * 内容与 2026-11-28 之前 collectProps 大沙盘分支逐位一致，只是抽出来可缓存。
     */
    private static void collectSandboxProps(long seed, BiomeInfo info, Landmark landmark,
                                            float viewScale, boolean wet, int cellRgb,
                                            List<PropInstance> out) {
        // 雪地不要草/花/枯枝/石块：白色草和白色石头都是这么来的
        if (info.snowy() && isSnowyGroundCover(landmark.style())) return;
        // 大沙盘：每根柱子按概率出 1～3 个图标。密度基准也乘在最终概率上
        // （编辑器里的「1.00 = 基准」，基准见 {@link #densityBase}）
        float probability = Mth.clamp(landmark.density() * viewScale * densityBase(false)
                * SiteEditorPrefs.density(landmark.style().ordinal(), false), 0.0F, 1.0F);
        // 水下的地物（珊瑚 / 海草）：沉到水面以下画，颜色按这格的水色压暗。
        // 以前珊瑚是<b>贴着水面</b>画的 —— 视角一低就露馅：整簇珊瑚明明压在水面上，
        // 却是一簇鲜艳、没有水色的东西，看起来是「摆在海上」而不是「长在海底」。
        boolean submerged = wet && isUnderwaterStyle(landmark.style());
        if (hashTint(seed, 200) <= probability) {
            for (int i = 0; i < landmark.count(); i++) {
                float fx = 0.08F + 0.84F * hashTint(seed, 201 + i);
                float fz = 0.08F + 0.84F * hashTint(seed, 211 + i);
                long instance = seed + (i + 1L) * 0x9E3779B97F4A7C15L;
                int variant = (int) (hashTint(instance, 251) * 8.0F);
                int leaf = landmark.leaf();
                int accent = landmark.accent();
                if (submerged) {
                    // 隔着水看：往水色里走、再整体压暗一档（模板缓存按颜色区分，每种水色只算一次）
                    int water = cellRgb & 0xFFFFFF;
                    float murk = landmark.style() == LandmarkStyle.CORAL ? 0.45F : 0.40F;
                    leaf = BiomePalette.scale(BiomePalette.lerp(leaf, water, murk), 0.92F);
                    accent = BiomePalette.scale(BiomePalette.lerp(accent, water, murk), 0.92F);
                }
                out.add(new PropInstance(landmark.style(), variant, leaf, accent,
                        fx, fz, submerged, false));
            }
        }
        // 林下的小草/花、水下的海草：把空地填起来，别让大片森林/海床只剩几个孤立的模型
        if (!info.snowy() && landmark.under() != null) {
            boolean underWater = wet && isUnderwaterStyle(landmark.under());
            if (!wet || underWater) {
                float underProbability = Mth.clamp(landmark.underDensity() * viewScale
                        * densityBase(false)
                        * SiteEditorPrefs.density(landmark.under().ordinal(), false), 0.0F, 1.0F);
                if (hashTint(seed, 520) <= underProbability) {
                    float fx = 0.10F + 0.80F * hashTint(seed, 521);
                    float fz = 0.10F + 0.80F * hashTint(seed, 522);
                    int variant = (int) (hashTint(seed, 523) * 8.0F);
                    int uLeaf = landmark.leaf();
                    int uAccent = landmark.accent();
                    if (underWater) {
                        int water = cellRgb & 0xFFFFFF;
                        uLeaf = BiomePalette.scale(BiomePalette.lerp(uLeaf, water, 0.40F), 0.92F);
                        uAccent = BiomePalette.scale(BiomePalette.lerp(uAccent, water, 0.40F), 0.92F);
                    }
                    out.add(new PropInstance(landmark.under(), variant, uLeaf, uAccent,
                            fx, fz, underWater, true));
                }
            }
        }
    }

    /**
     * 所有几何顶点都从这里出去：录制帧顺手记进缓存，普通帧直接写。
     *
     * <p><b>参数是模型空间坐标</b>（横向已经乘过 {@code renderWidth}、加过精读平移），
     * <b>不是屏幕坐标</b>。投影（旋转 + 缩放 + 平移 + 深度归一）在这里做一次：
     * <ul>
     *   <li>普通帧：直接用当前的 {@code r/ox/oy/s} 算出来写进缓冲；</li>
     *   <li>录制帧：把模型空间坐标原样存下来 —— 之后不管怎么转、怎么缩放、怎么拖，
     *       都只需要换一个矩阵，顶点一个都不用重算（见 {@link #screenMatrix}）。</li>
     * </ul>
     */
    private void emit(VertexConsumer c, float ox, float oy, float s,
                      float gx0, float gy0, float mz, int argb) {
        if (recording) {
            if (recordTarget == 0) {
                if ((recCount + 1) * 3 > geomPos.length) growGeometry(recCount + 1);
                int i = recCount * 3;
                // 存的是<b>不含精读平移</b>的模型坐标：平移交给矩阵，拖动就不用重建几何。
                // bakeOffset 平时是 0（整窗重建时就是 0）；烘 tile 时用它把窗口坐标
                // 换成 tile 局部坐标（见 bakeTile）—— tile 是世界锚定的，窗口搬动不用重烘。
                geomPos[i] = gx0 + bakeOffsetX;
                geomPos[i + 1] = gy0 + bakeOffsetY;
                geomPos[i + 2] = mz;
                geomColor[recCount] = argb;
                // fade 路径顺手记 UV0 双通道：x = 出生时刻（emitRect 逐柱切好），
                // y = 0（地形，z 参与生长缩放）或地物基准高度（drawProp 设置，z 不压扁只随基座上升）
                if (bakeRecordBorn) {
                    geomUV[recCount * 2] = bakeBornSec;
                    geomUV[recCount * 2 + 1] = bakeUVY;
                }
                recCount++;
            } else {
                // 补边块（见 edgeVbos）：单独一份数组，生成完就传进显存。
                //
                // 坐标必须<b>换回主几何那一套参考系</b>（t0 = 上次整窗重建时的窗口）：
                // 主几何按 t0 烘焙，画的时候靠矩阵里的 deferCell 平移到位；补边块是 t1 时刻
                // 按「当时的窗口」烘的，两套坐标差一个 deferCell(t1)。不补回来的话，
                // 每加一块就整体错位几格 —— 实测就是「拖动时边缘一条内容对不上」。
                if ((edgeCount + 1) * 3 > edgePos.length) growEdge(edgeCount + 1);
                int i = edgeCount * 3;
                edgePos[i] = gx0 + bakeOffsetX;
                edgePos[i + 1] = gy0 + bakeOffsetY;
                edgePos[i + 2] = mz;
                edgeColor[edgeCount] = argb;
                edgeCount++;
            }
        }
        // 烘焙几何用它自己那一套（含拖动冻结偏移）；村庄/落点/蓝图是按本帧窗口现算的坐标，
        // 只能用亚格平移 —— 否则拖动时会被多平移一遍（作者 2026-11-27 报的村庄底座错位）
        float gx = gx0 + (liveDraw ? shiftLiveGx : shiftGx);
        float gy = gy0 + (liveDraw ? shiftLiveGy : shiftGy);
        // 深度要和位置同一套坐标；关闭深度测试时仍用老算法（未乘 renderWidth），保持旧观感
        float depth = GPU_DEPTH ? (r[6] * gx + r[7] * gy + r[8] * mz)
                : (r[6] * gx / renderWidth + r[7] * gy / renderWidth + r[8] * mz);
        float z = GPU_DEPTH && overlayPass
                ? (OLD_BAND ? OLD_BAND_OVERLAY_Z : Platform.client().guiDepthOverlayZ())
                : guiDepth(depth);
        if (z < depthZMin) depthZMin = z;
        if (z > depthZMax) depthZMax = z;
        if (!suppressPut) {
            FastVertex.put(c, ox + s * (r[0] * gx + r[1] * gy + r[2] * mz),
                    oy + s * (r[3] * gx + r[4] * gy + r[5] * mz), z, argb);
        }
    }

    private void growGeometry(int wantVertices) {
        int cap = Math.max(8192, geomPos.length / 3);
        while (cap < wantVertices) cap *= 2;
        geomPos = Arrays.copyOf(geomPos, cap * 3);
        geomColor = Arrays.copyOf(geomColor, cap);
        geomUV = Arrays.copyOf(geomUV, cap * 2);
    }

    private void growEdge(int wantVertices) {
        int cap = Math.max(4096, edgePos.length / 3);
        while (cap < wantVertices) cap *= 2;
        edgePos = Arrays.copyOf(edgePos, cap * 3);
        edgeColor = Arrays.copyOf(edgeColor, cap);
    }

    /** 顶点回放（不显存时的退路）：按<b>当前</b>视角把模型空间坐标重新投影一遍。 */
    /**
     * 补丁块：把「窗口里<b>该有、主几何里却没有</b>」的格子补上，烘一次就<b>留在显存里</b>
     * （{@link #edgeVbos}），之后只随矩阵平移。
     *
     * <p>几何烘焙在模型空间，窗口搬动只是换矩阵 —— 旧顶点一个都不用改。缺的只有两类：
     * <ol>
     *   <li><b>窗口搬动后新露出来</b>的那一条边；</li>
     *   <li><b>重建那一刻还没采到</b>的格子 —— 这一类才是真正的坑：重建会把这些格子烘成
     *       「空」，而它一旦冻住就不再变（日志实证：`柱子 9688/16641` 冻着，缺的三千多格
     *       到旋转才回来）。上一版靠 {@code covered*}/{@code edgeMiss} 那套「边缘覆盖区间」
     *       去猜缺哪儿，猜不到窗内的洞，也没有任何机制回头补。</li>
     * </ol>
     *
     * <p>现在不再猜：重建那一帧把「哪些槽位真的烘进了几何」记进 {@link #colDrawn}
     * （t0 参考系，左右各带一整个窗口的余量），之后每帧扫一遍窗口，凡是「数据已经就绪 +
     * 在圆内看得见 + 表里没有」的格子都进这一帧的补丁。
     * 于是<b>窗内任何位置</b>的洞都会跟着采样长出来 —— 不用整窗重建，也不依赖方向、翻转、
     * 覆盖区间这些容易算错的状态。
     *
     * <p><b>为什么不每帧重画</b>：拖动 1 秒能搬一百多格，累计缺口会越铺越宽，每帧重画就回到
     * 「四十万四边形」那个量级。做成一块块小 VBO 之后，旧块不用动。
     *
     * <p><b>为什么不压缩细节</b>：作者 2026-11-26 明确要求花草一直完整显示。
     */
    /**
     * 补丁用的暂存数组（按窗口边长开一次，两张图共用；边长变了再开）。
     */
    private void ensurePatchBuffers(int cols) {
        if (rowCi0.length >= cols + 1 && patchCi0.length >= PATCH_MAX_RECTS) return;
        patchCi0 = new int[PATCH_MAX_RECTS];
        patchCi1 = new int[PATCH_MAX_RECTS];
        patchCj0 = new int[PATCH_MAX_RECTS];
        patchCj1 = new int[PATCH_MAX_RECTS];
        rowCi0 = new int[cols + 1];
        rowCi1 = new int[cols + 1];
    }

    /** 「已经画过」的网格：边长 3×列数、零点偏一整个窗口（见 {@link #colDrawn}）。 */
    private void ensureDrawnGrid(int cols) {
        int w = cols * 3;
        if (colDrawnW == w && colDrawn.length == w * w) return;
        colDrawnW = w;
        colDrawnBase = cols;
        colDrawn = new boolean[w * w];
    }

    /** t0 槽位 → {@link #colDrawn} 的下标（越界返回 -1）。 */
    private int drawnIndex(int ti, int tj) {
        int i = ti + colDrawnBase;
        int j = tj + colDrawnBase;
        if (i < 0 || j < 0 || i >= colDrawnW || j >= colDrawnW) return -1;
        return j * colDrawnW + i;
    }

    /**
     * 圆形窗口的<b>屏幕空间遮罩</b>：画在整张地形之后，圆外一律盖回底色，圆沿自己做渐隐。
     *
     * <p><b>为什么不再把收边烘进几何</b>：收边是<b>窗口</b>的属性（离圆心多远），而几何是按
     * <b>世界坐标</b>烘焙的 —— 一旦烘进顶点透明度，窗口一搬它就跟着地形漂。2026-11-27 在
     * 「烘进几何」这条路上来回改了三版，症状每次都一样：新旧之间一条半透明黑带
     * （漂进来的那圈）＋「多出来的部分」在重建时一下子消失（漂进来的那圈没了）。
     *
     * <p>现在几何里<b>只有数据</b>（完全不透明），窗口纯粹是每帧的屏幕空间遮罩：
     * 拖动 = 换矩阵（顶点一个都不用改），遮罩跟着窗口中心走 —— 圆外一个像素都不露，
     * 而且不需要任何裁剪（scissor 只能裁方块，正中那块方形边界就是这么来的）。
     *
     * <p>圆盘在屏幕上是<b>椭圆</b>（相机旋转把模型 XY 做了线性变换），所以按投影的 2×2
     * 系数（{@code r[0],r[1],r[3],r[4]}）逐段生成边界，别用圆去近似。
     */
    private void drawWindowMask(GuiGraphics g, float ox, float oy, float s) {
        // 圆心：和几何用同一套平移（模型 → 屏幕那一项，见 screenMatrix）
        float cx = ox + s * (r[0] * shiftGx + r[1] * shiftGy);
        float cy = oy + s * (r[3] * shiftGx + r[4] * shiftGy);
        // 半径：窗口在模型里是 ±1，而顶点发射时乘过 renderWidth（见 vertex），这里同步放大
        float rad = s * Math.max(0.05F, renderWidth);
        if (rad < 1.0F) return;
        int seg = WINDOW_MASK_SEGMENTS;
        // z 取 <b>界面平面</b>（0）：GUI 投影里这是最近的一层，地形在 -200~-800，
        // 所以 LEQUAL 一定通过、稳稳压在地形上面；文字/按钮也在这一层，之后画就盖得住遮罩。
        float z = 0.0F;
        // 不写深度：后面还要画界面，别让遮罩把它们的深度挡掉
        RenderSystem.depthMask(false);
        VertexConsumer c = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
        for (int i = 0; i < seg; i++) {
            double a0 = i * (Math.PI * 2.0 / seg);
            double a1 = (i + 1) * (Math.PI * 2.0 / seg);
            float c0 = (float) Math.cos(a0);
            float s0 = (float) Math.sin(a0);
            float c1 = (float) Math.cos(a1);
            float s1 = (float) Math.sin(a1);
            // ① 收边带：内沿透明 → 圆边不透明（把地形渐隐进底色）
            maskVertex(c, cx, cy, rad, WINDOW_MASK_INNER, c0, s0, WINDOW_MASK_COLOR & 0xFFFFFF, z);
            maskVertex(c, cx, cy, rad, 1.0F, c0, s0, WINDOW_MASK_COLOR, z);
            maskVertex(c, cx, cy, rad, 1.0F, c1, s1, WINDOW_MASK_COLOR, z);
            maskVertex(c, cx, cy, rad, WINDOW_MASK_INNER, c1, s1, WINDOW_MASK_COLOR & 0xFFFFFF, z);
            // ② 圆外：整片铺满底色（半径放到窗口的 6 倍，一定盖住屏幕四角）
            maskVertex(c, cx, cy, rad, 1.0F, c0, s0, WINDOW_MASK_COLOR, z);
            maskVertex(c, cx, cy, rad, WINDOW_MASK_FAR, c0, s0, WINDOW_MASK_COLOR, z);
            maskVertex(c, cx, cy, rad, WINDOW_MASK_FAR, c1, s1, WINDOW_MASK_COLOR, z);
            maskVertex(c, cx, cy, rad, 1.0F, c1, s1, WINDOW_MASK_COLOR, z);
        }
        // 必须当帧提交：这些顶点和其它界面元素共用一个缓冲，晚提交就会跟着别的状态画
        g.bufferSource().endBatch(RenderType.gui());
        RenderSystem.depthMask(true);
    }

    /** 遮罩上的一个点：模型单位半径 {@code rr}、角度 {@code (ca, sa)} → 屏幕坐标。 */
    private void maskVertex(VertexConsumer c, float cx, float cy, float rad, float rr,
                            float ca, float sa, int rgb, float z) {
        float mx = rr * (r[0] * ca + r[1] * sa);
        float my = rr * (r[3] * ca + r[4] * sa);
        FastVertex.put(c, cx + rad * mx, cy + rad * my, z, rgb);
    }

    private void updatePatchBlocks(float ox, float oy, float s, int cols,
                                   boolean micro, float globalAlpha) {
        if (!PATCH_ENABLED) {
            // 调试开关（-Dyardsite.patch=off）：不用补丁块，直接让主几何重建。
            // 拖动会卡（大沙盘一帧 35 ms 建模），但一定不会留下错位的块 ——
            // 用来判断「画面上的怪东西是不是补丁块造成的」。
            // 下一帧按当前窗口整窗重烘（这一帧已经画完了，来不及）
            geomValid = false;
            return;
        }
        // 方向：{@code dx>0} 是窗口整体往 +x 搬（数据也跟着搬，见 shiftColumnCache 的
        // {@code 新[ci] = 旧[ci+dx]}），所以<b>新露出来的是右侧</b>；{@code dy>0} 同理是下侧。
        //
        // 补丁块的坐标是<b>世界坐标</b>（烘焙时换回 t0 参考系，见 emit），所以拖回去、
        // 方向翻转都不用清 —— 清掉反而会把已经铺好的几十列瞬间变回空白。

        if (colDrawnW == 0) return;
        // 静止帧的快速通道：既没搬过窗口、烘的时候也没留洞、这一帧也没有新准备好的柱子
        // —— 一帧都不用扫。（第三个条件是 2026-11-28 补的：收尾重建那一刻还没准备好的格子
        // 不算洞（tops<0 跳过），等它们准备好之后若没有这条，快速通道会把扫描整个关掉，
        // 这些格子就只能等下一次整窗重建 —— 「拖动时缺一圈柱子直到下次重构」的元凶之一。）
        if (!patchHoles && deferCellX == 0.0F && deferCellY == 0.0F && preparedThisFrame == 0) {
            patchNeedCells = 0;
            return;
        }
        ensurePatchBuffers(cols);
        // 主几何是 t0 那一帧的窗口烘的，此后窗口一共搬了 (dx, dy) 格（数据也跟着搬了，
        // 见 shiftColumnCache），所以「当前窗口的第 (ci,cj) 格」就是「t0 窗口的第
        // (ci+dx, cj+dy) 格」—— 主几何里有没有它，就看 colDrawn 那一格。
        float cellModel = deferCellStep;
        if (cellModel <= 0.0F) cellModel = 2.0F / cols;
        int dx = Math.round(-deferCellX / cellModel);
        int dy = Math.round(-deferCellY / cellModel);
        // 这一帧要补的格子 → 合并成矩形（一个 VBO 装下这一帧所有缺口，不开一堆小 draw call）
        int rects = 0;
        patchBudgetLeft = PATCH_MAX_CELLS_PER_FRAME;
        patchNeedCells = 0;
        // 「还开着」的矩形：同一段列号在连续几行里都缺 → 合成一个矩形，少一些块
        int open = 0;
        for (int cj = 0; cj < cols; cj++) {
            // 这一行所有缺口段的列号区间
            int runs = 0;
            for (int ci = 0; ci < cols; ) {
                if (!needsPatch(cols, ci, cj, dx, dy)) {
                    ci++;
                    continue;
                }
                int s0 = ci;
                while (ci < cols && needsPatch(cols, ci, cj, dx, dy)) ci++;
                if (runs < rowCi0.length) {
                    rowCi0[runs] = s0;
                    rowCi1[runs] = ci - 1;
                    runs++;
                }
                patchNeedCells += ci - s0;
            }
            for (int a = 0; a < open; a++) openAlive[a] = false;
            for (int r = 0; r < runs; r++) {
                int s0 = rowCi0[r];
                int s1 = rowCi1[r];
                int hit = -1;
                for (int a = 0; a < open; a++) {
                    if (!openAlive[a] && openCi0[a] == s0 && openCi1[a] == s1 && openCj1[a] == cj - 1) {
                        hit = a;
                        break;
                    }
                }
                if (hit >= 0) {
                    openCj1[hit] = cj;
                    openAlive[hit] = true;
                    continue;
                }
                if (open < openCi0.length) {
                    openCi0[open] = s0;
                    openCi1[open] = s1;
                    openCj0[open] = cj;
                    openCj1[open] = cj;
                    openAlive[open] = true;
                    open++;
                } else {
                    // 碎片多到开不下了：这一段当单行收掉，别丢
                    rects = addPatchRect(rects, s0, s1, cj, cj);
                }
            }
            // 这一行没延续上的矩形（下一行接不上了）：现在就收掉
            for (int a = open - 1; a >= 0; a--) {
                if (openAlive[a]) continue;
                rects = addPatchRect(rects, openCi0[a], openCi1[a], openCj0[a], openCj1[a]);
                open--;
                openCi0[a] = openCi0[open];
                openCi1[a] = openCi1[open];
                openCj0[a] = openCj0[open];
                openCj1[a] = openCj1[open];
            }
            if (patchBudgetLeft <= 0) break;
        }
        for (int a = 0; a < open; a++) {
            rects = addPatchRect(rects, openCi0[a], openCi1[a], openCj0[a], openCj1[a]);
        }
        patchRects = rects;
        if (rects > 0) {
            // ── 攒一批再烘 ────────────────────────────────────────────────
            // 每帧都建一块的话：一块 = 一个 draw call（VBO 各自 bind + 传矩阵 + 特判 shader），
            // 而且每块只装几百格，烘焙/上传的固定开销占大头。攒到 PATCH_BATCH_CELLS 格、
            // 或者最多等 PATCH_BATCH_FRAMES 帧，一帧只建一块 —— draw call 少三分之二以上。
            // 推迟不要紧：colDrawn 没标记，下一帧照样会重新发现这些格子。
            if (patchNeedCells < PATCH_BATCH_CELLS && ++patchWaitFrames < PATCH_BATCH_FRAMES
                    && edgeVbos.size() < EDGE_MAX_BLOCKS) {
                return;
            }
            patchWaitFrames = 0;
            long pb0 = System.nanoTime();
            buildPatchBlock(ox, oy, s, cols, dx, dy, micro, globalAlpha);
            patchBakeNs += System.nanoTime() - pb0;
        } else {
            patchWaitFrames = 0;
            if (edgeVbos.size() >= EDGE_MAX_BLOCKS) {
                // 块堆满了：让主几何重建一次收尾（重建会把当时已经采到的格子全烘进去）
                edgeStuck = true;
            }
        }
    }

    /**
     * 把一块矩形放进「这一帧要补的」列表。
     *
     * <p>太高的矩形先按行切成几条：一帧烘几千格就是十几毫秒的顿（日志里出现过单帧
     * `补丁 136817 四边形`——一整条边被当成一个矩形烘下去了）。切完每条不超过
     * {@link #PATCH_MAX_CELLS_PER_FRAME} 格，一帧最多只收预算内的那几条，剩下的下一帧继续。
     *
     * <p>预算用完、或者矩形列表满了就<b>直接不要</b>：这一帧少补几格没关系，
     * {@link #colDrawn} 没标记，下一帧照样会再发现它们。
     */
    private int addPatchRect(int rects, int ci0, int ci1, int cj0, int cj1) {
        int w = ci1 - ci0 + 1;
        int rows = Math.max(1, PATCH_MAX_CELLS_PER_FRAME / w);
        for (int j0 = cj0; j0 <= cj1; j0 += rows) {
            int j1 = Math.min(cj1, j0 + rows - 1);
            int area = w * (j1 - j0 + 1);
            if (rects >= patchCi0.length || patchBudgetLeft <= 0) return rects;
            // 至少放进去一块（不然大缺口一帧也补不动）
            if (rects > 0 && area > patchBudgetLeft) return rects;
            patchCi0[rects] = ci0;
            patchCi1[rects] = ci1;
            patchCj0[rects] = j0;
            patchCj1[rects] = j1;
            patchBudgetLeft -= area;
            rects++;
        }
        return rects;
    }

    /**
     * 这一格要不要补：<b>数据已经就绪</b>、<b>在圆形窗口里看得见</b>，而<b>主几何里没有它</b>。
     *
     * <p>「主几何里没有」按 t0 参考系查（见 {@link #colDrawn}）。补过的记在
     * {@link #colDrawn} 里，不会同一格每帧重画（重画会是两批半透明叠一层，柱子发亮）。
     */
    private boolean needsPatch(int cols, int ci, int cj, int dx, int dy) {
        int column = cj * cols + ci;
        if (tops[column] < 0.0F) return false;
        int slot = drawnIndex(ci + dx, cj + dy);
        // 余量以外（理论上到不了：DEFER_MAX 会先触发重建）就当作已经有了，别乱补
        return slot >= 0 && !colDrawn[slot];
    }

    /**
     * 把「这一帧发现的缺口矩形」烘成<b>一块</b>补丁几何，上传成一个独立 VBO，
     * 并把烘进去的槽位记进 {@link #colDrawn}（同一格不再重复补）。
     *
     * @return 传进显存了没有（{@code false} = 什么都没画出来，一个槽位都不许标记）
     */
    private boolean buildPatchBlock(float ox, float oy, float s, int cols, int dx, int dy,
                                    boolean micro, float globalAlpha) {
        boolean wasRecording = recording;
        boolean wasSuppress = suppressPut;
        int wasTarget = recordTarget;
        float wasBakeX = bakeOffsetX;
        float wasBakeY = bakeOffsetY;
        boolean wasFullAlpha = bakeFullAlpha;
        recording = true;
        suppressPut = true;
        recordTarget = 1;
        bakeFullAlpha = true;
        // 换回 t0 参考系（见 emit 里的说明）
        bakeOffsetX = -deferCellX * renderWidth;
        bakeOffsetY = -deferCellY * renderWidth;
        edgeCount = 0;
        int n = 0;
        for (int r = 0; r < patchRects; r++) {
            n += emitRect(null, ox, oy, s, cols, patchCi0[r], patchCi1[r],
                    patchCj0[r], patchCj1[r], micro, globalAlpha);
        }
        bakeOffsetX = wasBakeX;
        bakeOffsetY = wasBakeY;
        bakeFullAlpha = wasFullAlpha;
        recordTarget = wasTarget;
        suppressPut = wasSuppress;
        recording = wasRecording;
        if (edgeCount <= 0) {
            edgeCount = 0;
            return false;
        }
        try {
            // 块堆满了：<b>不要</b>在这里 clearEdgeBlocks() —— 那会把已经铺好的补丁瞬间清空，
            // 而重建会把所有列一次性烘进主几何。置 edgeStuck → 下一帧整窗重建收尾。
            if (edgeVbos.size() >= EDGE_MAX_BLOCKS) {
                edgeCount = 0;
                edgeStuck = true;
                return false;
            }
            SiteVbo block = Platform.newVbo();
            block.upload(edgePos, edgeColor, edgeCount);
            edgeVbos.add(new EdgeBlock(block, System.nanoTime()));
            edgeQuads += n;
        } catch (Throwable t) {
            // 显存申请失败：清掉这一批，退回「主几何 + 空边」，别把画面弄坏
            edgeCount = 0;
            clearEdgeBlocks();
            return false;
        }
        edgeCount = 0;
        // 传进显存了才算补上（按 t0 参考系统一记：窗口再挪，这块地的槽位不变）
        for (int r = 0; r < patchRects; r++) {
            for (int cj = patchCj0[r]; cj <= patchCj1[r]; cj++) {
                int tj = cj + dy;
                for (int ci = patchCi0[r]; ci <= patchCi1[r]; ci++) {
                    int idx = drawnIndex(ci + dx, tj);
                    if (idx >= 0) colDrawn[idx] = true;
                }
            }
        }
        return true;
    }

    /** 矩形区间内的柱子 + 侧壁 + 地物（补边块与整窗重建共用同一套发射）。 */
    private int emitRect(VertexConsumer c, float ox, float oy, float s, int cols,
                         int ci0, int ci1, int cj0, int cj1, boolean micro, float globalAlpha) {
        boolean haveProps = propColStart.length >= cols * cols + 1;
        // 高度来源：tile 烘焙用 colBakeTop（不含切层 heightScale，比例在矩阵 mz 列乘）；
        // 旧路径用 tops 本身。see bakeTopSource
        float[] src = bakeTopSource != null ? bakeTopSource : tops;
        int n = 0;
        for (int cj = cj0; cj <= cj1; cj++) {
            for (int ci = ci0; ci <= ci1; ci++) {
                int column = cj * cols + ci;
                // 列级增量：recordRange 非空时逐列记「起点顶点 + 顶点数」（patch 回写用）
                boolean rec = recordRange != null;
                int vStart = rec ? recCount : 0;
                recordCi = ci;
                recordCj = cj;
                float top = src[column];
                if (top < 0.0F) {
                    if (rec) recordColRange(vStart, 0);
                    continue;
                }
                int alpha;
                if (bakeFullAlpha) {
                    // 补丁块：<b>不烘圆形收边</b>。收边是「窗口」的效果，而块是<b>世界坐标</b>的
                    // —— 烘进去一次就随矩阵一起走，那块地上会永久留一道半透明弧：拖几次叠几圈，
                    // 作者 2026-11-27 报的「一圈一圈的同心圆一样的柱子」就是这个。
                    // 块的淡入交给 drawEdgeBlocks 每帧改 shader color（见那里的说明）。
                    alpha = (int) (255.0F * globalAlpha);
                } else {
                    alpha = (int) (colAlpha[column] * globalAlpha);
                }
                if (alpha <= 0) {
                    if (rec) recordColRange(vStart, 0);
                    continue;
                }
                // fade 路径：这根柱子之后发射的所有顶点（顶面/四壁/地物）都带它的显形时刻；
                // UV0.y 先归零（地形顶点参与生长缩放），地物在 drawProp 里覆盖为基座高度。
                // 显形时刻（首次入几何时赋的）优先；没赋过（=0）退回数据被画到的时刻
                if (bakeRecordBorn) {
                    // 显形时刻只有一个来源：调度器。以前这里有个「没赋过就用数据到达时刻」的
                    // 兜底（colBornSec），那条路绕开调度、直接是过去值 —— 烘进来就满亮。
                    float rv = colRevealSec[column];
                    bakeBornSec = rv != 0.0F ? rv : nextRevealSec(column);
                    // 诊断：显形时刻不该是 0/负数（0 = shader 里 t 变成巨大值 → 满亮）。
                    if (bakeBornSec <= 0.0F) revealBadBorn++;
                    bakeUVY = 0.0F;
                }
                float x0 = edgeX0[column];
                float x1 = edgeX1[column];
                float y0 = edgeY0[column];
                float y1 = edgeY1[column];
                n += topFace(c, ox, oy, s, x0, x1, y0, y1, top, column, colRgb[column],
                        colSeabed[column], alpha, colWet[column], colSeed[column], micro);
                int sideTop = colSideTop[column];
                int sideBottom = colSideBottom[column];
                // 四壁的落点 = 邻居柱顶。邻里分三种：
                //   ① 窗口外（边界）→ 落到地面，地形有个明确的断面；
                //   ② 窗口内、已就绪 → 用它的柱顶，只画高出邻居的那一段；
                //   ③ 窗口内、还没就绪（还在采样 / prepare 没轮到）→ <b>发成零面积退化面</b>
                //      （low = top）：按 0 画会立起一整面深色侧壁，缺口周围一圈深色墙就是
                //      「黑框」（作者 2026-11-29 报的精读黑框）；直接不发又会改变这一列的顶点
                //      数，让列级 patch 全部退回整块重烘。退化面两头都躲开。
                boolean nbEast = ci + 1 < cols && tops[column + 1] >= 0.0F;
                boolean nbWest = ci > 0 && tops[column - 1] >= 0.0F;
                boolean nbSouth = cj + 1 < cols && tops[column + cols] >= 0.0F;
                boolean nbNorth = cj > 0 && tops[column - cols] >= 0.0F;
                if (bakeFixedTopology) {
                    // tile 烘焙：四面恒发，一列恒定 4 + 4×4 个顶点（道具另计）。邻居状态只
                    // 影响坐标，不影响数量 —— 这是列级 patch 能原地生效的前提。
                    float lowE = ci + 1 >= cols ? 0.0F
                            : nbEast ? Math.min(Math.max(src[column + 1], 0.0F), top) : top;
                    n += wall(c, ox, oy, s, x1, y0, x1, y1, lowE, top, sideTop, sideBottom,
                            alpha, lightEast, lightEast * 0.62F);
                    float lowW = ci <= 0 ? 0.0F
                            : nbWest ? Math.min(Math.max(src[column - 1], 0.0F), top) : top;
                    n += wall(c, ox, oy, s, x0, y1, x0, y0, lowW, top, sideTop, sideBottom,
                            alpha, lightWest, lightWest * 0.62F);
                    float lowS = cj + 1 >= cols ? 0.0F
                            : nbSouth ? Math.min(Math.max(src[column + cols], 0.0F), top) : top;
                    n += wall(c, ox, oy, s, x0, y1, x1, y1, lowS, top, sideTop, sideBottom,
                            alpha, lightSouth, lightSouth * 0.62F);
                    float lowN = cj <= 0 ? 0.0F
                            : nbNorth ? Math.min(Math.max(src[column - cols], 0.0F), top) : top;
                    n += wall(c, ox, oy, s, x1, y0, x0, y0, lowN, top, sideTop, sideBottom,
                            alpha, lightNorth, lightNorth * 0.62F);
                } else {
                    if (bakeAllFaces || r[6] > 0.0F) {
                        if (!(columnRevealNow && ci + 1 < cols && !nbEast)) {
                            float low = nbEast ? Math.max(src[column + 1], 0.0F) : 0.0F;
                            if (top > low) {
                                n += wall(c, ox, oy, s, x1, y0, x1, y1, low, top, sideTop,
                                        sideBottom, alpha, lightEast, lightEast * 0.62F);
                            }
                        }
                    }
                    if (bakeAllFaces || r[6] < 0.0F) {
                        if (!(columnRevealNow && ci > 0 && !nbWest)) {
                            float low = nbWest ? Math.max(src[column - 1], 0.0F) : 0.0F;
                            if (top > low) {
                                n += wall(c, ox, oy, s, x0, y1, x0, y0, low, top, sideTop,
                                        sideBottom, alpha, lightWest, lightWest * 0.62F);
                            }
                        }
                    }
                    if (bakeAllFaces || r[7] > 0.0F) {
                        if (!(columnRevealNow && cj + 1 < cols && !nbSouth)) {
                            float low = nbSouth ? Math.max(src[column + cols], 0.0F) : 0.0F;
                            if (top > low) {
                                n += wall(c, ox, oy, s, x0, y1, x1, y1, low, top, sideTop,
                                        sideBottom, alpha, lightSouth, lightSouth * 0.62F);
                            }
                        }
                    }
                    if (bakeAllFaces || r[7] < 0.0F) {
                        if (!(columnRevealNow && cj > 0 && !nbNorth)) {
                            float low = nbNorth ? Math.max(src[column - cols], 0.0F) : 0.0F;
                            if (top > low) {
                                n += wall(c, ox, oy, s, x1, y0, x0, y0, low, top, sideTop,
                                        sideBottom, alpha, lightNorth, lightNorth * 0.62F);
                            }
                        }
                    }
                }
                if (haveProps && !propsDeferred) {
                    for (int k = propColStart[column], end = propColStart[column + 1]; k < end; k++) {
                        n += drawProp(c, ox, oy, s, propColOrder[k], globalAlpha);
                    }
                }
                if (rec) recordColRange(vStart, recCount - vStart);
            }
        }
        return n;
    }

    /** 记一根柱子的顶点区间（tile 局部列下标 → [起点, 数量]，patch 回写寻址用）。 */
    private void recordColRange(int start, int count) {
        int li = (recordCj - recordRangeCz) * recordRangeW + (recordCi - recordRangeCx);
        if (li < 0 || li * 2 + 1 >= recordRange.length) return;
        recordRange[li * 2] = start;
        recordRange[li * 2 + 1] = count;
    }

    /**
     * 画所有补边块（主几何之后，同一套矩阵）。
     *
     * <p>每块按<b>块龄</b>淡入：{@code floor + (1-floor)·t}，和柱子渐入用同一组常量
     * （沙盘 520 ms / 精读 40 ms、起点 0.25 / 0.65）。块只烘焙一次，这是唯一能让它
     * 「淡进来」又不会把半透明冻进顶点的地方 —— 改的是 draw call 的 shader color。
     */
    private void drawEdgeBlocks(org.joml.Matrix4f modelView) {
        // 补丁块画的是「刚采到、还没烘进主几何」的格子 —— 它就应该像柱子那样<b>淡入</b>，
        // 而不是「啪」一下出现（作者 2026-11-27 23:4x：「没有动画，直接跳出来」）。
        //
        // 但必须<b>很短</b>：2026-11-27 22:5x 那版给了 520 ms（沙子 0.25 起、精读 0.65 起），
        // 结果整条新边长时间停在「半透明、像边缘柱子的颜色」，作者一眼就看出来了。
        // 现在 90 ms、0.25 起 → 6 帧就到底，只留下「长出来」的感觉，看不出半透明。
        // -Dyardsite.patch.fade=0 可关掉。
        long now = System.nanoTime();
        float fadeNs = PATCH_FADE_MS * 1.0E6F;
        boolean fade = fadeNs > 0.0F;
        boolean any = false;
        for (int i = 0, n = edgeVbos.size(); i < n; i++) {
            EdgeBlock b = edgeVbos.get(i);
            if (!fade) {
                b.vbo.draw(modelView);
                continue;
            }
            float t = Mth.clamp((now - b.bornNs) / fadeNs, 0.0F, 1.0F);
            float a = PATCH_FADE_FLOOR + (1.0F - PATCH_FADE_FLOOR) * (t * t * (3.0F - 2.0F * t));
            b.vbo.draw(modelView, a);
            any = true;
        }
        if (any) {
            // 别把这份 alpha 留给后面的村庄/覆盖层
            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    /** 补丁块淡入时长（毫秒）与起始透明度，见 {@link #drawEdgeBlocks}。 */
    private static final float PATCH_FADE_MS =
            Float.parseFloat(System.getProperty("yardsite.patch.fade", "90"));
    private static final float PATCH_FADE_FLOOR = 0.25F;

    private void clearEdgeBlocks() {
        for (int i = 0, n = edgeVbos.size(); i < n; i++) {
            try {
                edgeVbos.get(i).vbo.close();
            } catch (Throwable ignored) {
                // 关不掉也就是漏一个 GL 名，下次世界重载会回收
            }
        }
        edgeVbos.clear();
        edgeCount = 0;
        patchRects = 0;
        edgeStuck = false;
        bakeOffsetX = 0.0F;
        bakeOffsetY = 0.0F;
    }

    private void replayGeometry(VertexConsumer c, float ox, float oy, float s) {
        int n = geomCount;
        float r0 = r[0];
        float r1 = r[1];
        float r2 = r[2];
        float r3 = r[3];
        float r4 = r[4];
        float r5 = r[5];
        float r6 = r[6];
        float r7 = r[7];
        float r8 = r[8];
        float invW = 1.0F / Math.max(1.0E-6F, renderWidth);
        float sx0 = shiftGx;
        float sy0 = shiftGy;
        for (int i = 0, p = 0; i < n; i++, p += 3) {
            float gx = geomPos[p] + sx0;
            float gy = geomPos[p + 1] + sy0;
            float mz = geomPos[p + 2];
            float z = guiDepth(GPU_DEPTH ? (r6 * gx + r7 * gy + r8 * mz)
                    : (r6 * gx * invW + r7 * gy * invW + r8 * mz));
            FastVertex.put(c, ox + s * (r0 * gx + r1 * gy + r2 * mz),
                    oy + s * (r3 * gx + r4 * gy + r5 * mz), z, geomColor[i]);
        }
    }

    /**
     * 把录制下来的顶点一次性传进显存（B 方案）。
     *
     * <p>只在「画面刚停下来」那一帧调用：拖动/旋转过程中每帧都重建几何，这时候上传等于
     * 每帧多付一次几 MB 的传输，反而更慢。停下来之后传一次，后面每帧只剩 draw call。
     *
     * <p>失败就永久关掉（{@link #vboBroken}）：某些光影/Oculus 组合下拿不到干净的 GL 状态，
     * 与其每帧抛异常，不如退回 A 方案（顶点回放），观感一样只是慢几个毫秒。
     */
    /** 开始 GPU 计时（顺带把上一次的结果读出来，available 才读，避免 stall）。 */
    private void gpuQueryStart() {
        if (gpuQueryBroken || !GPU_DEPTH) return;
        try {
            if (gpuQueryId == 0) gpuQueryId = org.lwjgl.opengl.GL15.glGenQueries();
            if (org.lwjgl.opengl.GL15.glGetQueryObjecti(gpuQueryId,
                    org.lwjgl.opengl.GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                gpuNs = org.lwjgl.opengl.GL33.glGetQueryObjectui64(gpuQueryId,
                        org.lwjgl.opengl.GL15.GL_QUERY_RESULT);
            }
            org.lwjgl.opengl.GL33.glBeginQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED, gpuQueryId);
            gpuQueryActive = true;
        } catch (Throwable t) {
            gpuQueryBroken = true;
        }
    }

    private void gpuQueryEnd() {
        if (!gpuQueryActive) return;
        gpuQueryActive = false;
        try {
            org.lwjgl.opengl.GL33.glEndQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED);
        } catch (Throwable t) {
            gpuQueryBroken = true;
        }
    }

    private void uploadGeometryToVbo() {
        vboDirty = false;
        int n = geomCount;
        if (n <= 0) return;
        long t0 = System.nanoTime();
        try {
            if (vbo == null) vbo = Platform.newVbo();
            vbo.upload(geomPos, geomColor, n);
            lastUploadNs = System.nanoTime() - t0;
        } catch (Throwable t) {
            vboBroken = true;
            if (vbo != null) {
                try {
                    vbo.close();
                } catch (Throwable ignored) {
                    // 关不掉就算了，反正不再用
                }
                vbo = null;
            }
            YardSiteLog.warn("显存缓冲不可用，退回顶点回放（帧率会低一些）：" + t);
        }
    }

    // ── tile 化几何：烘焙与绘制（世界锚定分块，2026-11-28）────────────────
    //
    // 旧路径（冻结 + 补丁块）的全部参考系换算在这里不存在：tile 由世界柱坐标锚定，
    // 窗口搬动只是「可见 tile 集合」的差分。烘焙复用 emitRect（顶面 + 四壁 + 地物），
    // 绘制逐块一次 draw call，每块自己的矩阵（世界平移）+ 整体透明度。

    /** 取这张图的 tile 缓存（没有就建；最多留两张 —— 切层过渡期间两张图每帧都要画）。 */
    private SiteTileCache tileCacheFor(SiteField field, int columns, long nowMs) {
        SiteTileCache cache = tileCaches.get(field);
        if (cache == null) {
            if (tileCaches.size() >= 2) {
                SiteField oldest = null;
                long oldestAt = Long.MAX_VALUE;
                for (Map.Entry<SiteField, SiteTileCache> e : tileCaches.entrySet()) {
                    if (e.getValue().lastUsedMs() < oldestAt) {
                        oldestAt = e.getValue().lastUsedMs();
                        oldest = e.getKey();
                    }
                }
                if (oldest != null) {
                    tileCaches.remove(oldest).closeAll();
                }
            }
            cache = new SiteTileCache(columns);
            tileCaches.put(field, cache);
        }
        cache.touch(nowMs);
        return cache;
    }

    /** GL 出问题（显存路径不可用）时整批释放；下一帧起 {@code tilePath} 不成立，退回旧路径。 */
    private void closeTileCaches() {
        for (SiteTileCache c : tileCaches.values()) {
            c.closeAll();
        }
        tileCaches.clear();
    }

    // 诊断行用的两个只读小方法（tile 路径）
    private int cacheTileCount(SiteField field) {
        SiteTileCache c = tileCaches.get(field);
        return c == null ? 0 : c.size();
    }

    private int tileDirtyCount(SiteField field) {
        SiteTileCache c = tileCaches.get(field);
        return c == null ? 0 : c.dirtyCount();
    }

    /**
     * tile 的「画法」指纹：会改变顶点内容的输入（柱宽、缩放档、微色块、配色版本、地物开关、
     * 群系高亮）。相机（旋转/缩放/平移）、整体透明度、切层高度比例都<b>不在</b>里面 ——
     * 它们是绘制时的矩阵列 / shader color，换了不用重烘任何 tile。
     */
    private long tileStyleStamp(float scale, boolean micro) {
        long h = 0x9E3779B97F4A7C15L;
        h = h * 31 + Float.floatToIntBits(renderWidth);
        // 缩放档位：顶面微色块、地物色片/粗模分档跟绝对像素走，跨档要重烘
        h = h * 31 + (long) Math.floor(Math.log(Math.max(1.0E-4F, scale)) * 4.0F);
        h = h * 31 + (micro ? 1 : 0);
        h = h * 31 + SiteEditorPrefs.version();
        h = h * 31 + (showProps ? 1 : 0);
        h = h * 31 + (highlightBiome == null ? 0 : highlightBiome.hashCode());
        return h;
    }

    /** 柱子所在 tile（含边界邻居）标脏：邻柱数据变了，跨 tile 的侧壁也要跟着重烘。 */
    private void markTileDirtyByColumn(SiteTileCache cache, SiteField field, int column) {
        int columns = field.columns();
        int T = cache.tileCols();
        int ci = column % columns;
        int cj = column / columns;
        markTile(cache, field.originColumnX() + ci, field.originColumnZ() + cj);
        int mx = Math.floorMod(ci, T);
        int mz = Math.floorMod(cj, T);
        if (mx == 0 && ci > 0) {
            markTile(cache, field.originColumnX() + ci - 1, field.originColumnZ() + cj);
        }
        if (mx == T - 1 && ci < columns - 1) {
            markTile(cache, field.originColumnX() + ci + 1, field.originColumnZ() + cj);
        }
        if (mz == 0 && cj > 0) {
            markTile(cache, field.originColumnX() + ci, field.originColumnZ() + cj - 1);
        }
        if (mz == T - 1 && cj < columns - 1) {
            markTile(cache, field.originColumnX() + ci, field.originColumnZ() + cj + 1);
        }
    }

    private void markTile(SiteTileCache cache, int worldColX, int worldColZ) {
        cache.markDirty(SiteTileCache.key(Math.floorDiv(worldColX, cache.tileCols()),
                Math.floorDiv(worldColZ, cache.tileCols())));
    }

    // ── 列级增量烘焙（shader 路径）────────────────────────────────────
    /** 待 patch 的列（窗口列下标）；跨帧排队，预算内消化。 */
    private int[] patchReqCols = new int[256];
    private int patchCount;
    /** patch 入队去重戳（按槽位记 {@link #patchStampNow} 帧号）：同帧同一列只入队一次。 */
    private int[] patchReqStamp = new int[0];
    /** 去重戳的帧号，collect 开头自增。 */
    private int patchStampNow;
    /** 列区间记录器（bakeTile/patchColumn 发射期间非空，emitRect 逐列写入）。 */
    private int[] recordRange;
    private int recordRangeW;
    private int recordRangeCx;
    private int recordRangeCz;
    /** emitRect 当前发射的列（recordColRange 算局部下标用）。 */
    private int recordCi;
    private int recordCj;
    /** 诊断：本帧 patch 了 / 因顶点数不符退回整块重烘的列数。 */
    private int tilePatchedThisFrame;
    private int tileRebakedThisFrame;

    /**
     * 窗口搬移 (dx, dy) 后把 patch 请求队列重映射到新槽位（同一根世界柱）。
     *
     * <p>搬移方向是「新[ci] = 旧[ci+dx]」（{@link #shiftArray}）：旧槽位 N 的世界柱
     * {@code 旧origin + N} 在新窗口里落在槽位 {@code N − dx}。越界（搬出窗口）的请求丢弃
     * ——对应列已出窗，tile 随 freeOutside 释放，拖回来整块重烘。去重用 {@link #patchReqStamp}。
     */
    private void remapPatchQueue(int columns, int dx, int dy) {
        int n = patchCount;
        patchCount = 0;
        for (int k = 0; k < n; k++) {
            int slot = patchReqCols[k];
            int ci = slot % columns - dx;
            int cj = slot / columns - dy;
            if (ci < 0 || ci >= columns || cj < 0 || cj >= columns) continue;
            int remapped = cj * columns + ci;
            if (patchReqStamp[remapped] == patchStampNow) continue;
            patchReqStamp[remapped] = patchStampNow;
            if (patchCount + 1 > patchReqCols.length) {
                patchReqCols = Arrays.copyOf(patchReqCols, Math.max(256, patchReqCols.length * 2));
            }
            patchReqCols[patchCount++] = remapped;
        }
    }

    /**
     * 记一笔列级 patch 请求：这一列的数据变了，它自己的顶点和 4 邻居朝它的侧壁
     * （墙的落点=这根柱顶）都要重发射。邻居和它哪怕不在同一块 tile 也各自成请求
     * —— 列级粒度下「边界邻居标脏整块」的近似不再需要。
     *
     * <p>邻居只在<b>自己也就绪且已准备</b>时才入队：未就绪的邻居（还没采到/没准备好）
     * 手里没有任何有效数据可重发射（{@code colFullHeight} 等数组对未就绪槽位留着的是
     * 搬移前的旧值），原样入队会把旧数据写进 tile 的错误位置 —— 那是「加载后残留
     * 黑痕」的来源之一（30 号文档问题二）。未就绪邻居的侧壁由整块烘焙按 0 高度兜底
     * （见 emitRect），等它就绪后自然会被 patch 成真值。
     */
    private void markColumnPatch(SiteField field, int column) {
        enqueuePatch(column);
        int columns = field.columns();
        int ci = column % columns;
        int cj = column / columns;
        if (ci > 0) {
            int n = column - 1;
            if (colPrepared[n] && tops[n] >= 0.0F) enqueuePatch(n);
        }
        if (ci < columns - 1) {
            int n = column + 1;
            if (colPrepared[n] && tops[n] >= 0.0F) enqueuePatch(n);
        }
        if (cj > 0) {
            int n = column - columns;
            if (colPrepared[n] && tops[n] >= 0.0F) enqueuePatch(n);
        }
        if (cj < columns - 1) {
            int n = column + columns;
            if (colPrepared[n] && tops[n] >= 0.0F) enqueuePatch(n);
        }
    }

    /** 入队一笔 patch 请求；同帧同一列只入队一次（{@link #patchReqStamp} 帧号去重）。 */
    private void enqueuePatch(int column) {
        if (patchReqStamp[column] == patchStampNow) return;
        patchReqStamp[column] = patchStampNow;
        if (patchCount + 1 > patchReqCols.length) {
            patchReqCols = Arrays.copyOf(patchReqCols, Math.max(256, patchReqCols.length * 2));
        }
        patchReqCols[patchCount++] = column;
    }

    /**
     * 重发射一根柱子并原地写回它所在 tile 的 VBO 区间（其余顶点一个字节不动）。
     *
     * @return true = patch 成功；false = 退回了整块重烘（顶点数变了 / 该列还没有区间 /
     *         这帧刚整块烘过）
     */
    private boolean patchColumn(SiteField field, SiteTileCache cache, int column,
                                int columns, int per, long style, long now, long nowMs,
                                boolean micro, boolean fadePath) {
        // 就绪门：未准备/这一帧没被画到的列（没采到、prepare 预算没轮到、刚搬过窗口）
        // 手里的 colFullHeight/colBornSec 是陈旧值（这俩数组不参与窗口搬移、也不对
        // 未就绪槽位清零），拿它们重发射只会把旧数据写进 tile 的错误位置。跳过 ——
        // tile 里若还有它以前烘的旧几何，那也是当时真采到的世界数据，画着没错；
        // 等它就绪后会经 markColumnPatch 重新入队。
        if (!colPrepared[column] || tops[column] < 0.0F) return true;
        int T = cache.tileCols();
        int ci = column % columns;
        int cj = column / columns;
        int tw = Math.floorDiv(field.originColumnX() + ci, T);
        int tz = Math.floorDiv(field.originColumnZ() + cj, T);
        long key = SiteTileCache.key(tw, tz);
        SiteTileCache.Tile tile = cache.tile(key);
        if (tile != null && tile.lastBakeAt == nowMs) {
            // 这一帧刚被整块烘过：内容已经包含这次变化了，不是失败
            return true;
        }
        if (tile == null || tile.style != style || tile.faded != fadePath
                || tile.colRange == null) {
            // 这块 tile 还不存在/画法不同/这帧刚整块烘过：内容已由整块烘焙覆盖
            return false;
        }
        int cs = tw * T - field.originColumnX();
        int ds = tz * T - field.originColumnZ();
        int li = (cj - ds) * T + (ci - cs);
        if (li < 0 || li * 2 + 1 >= tile.colRange.length) return false;
        int start = tile.colRange[li * 2];
        int oldCount = tile.colRange[li * 2 + 1];
        // 首次进几何的列（旧区间为空）两条模式走完全不同的路：
        //   块：tile 没凑齐就不写（凑齐后整块重烘、成组淡入）；凑齐了才写。
        //   逐柱：<b>不走 patch</b> —— 顶点数从 0 变正数只能整块重烘，硬写只会触发整块重烘。
        //         交给烘焙队列（它每帧用 countTileColumns 看见这批新列，按节流重烘）。
        if (oldCount == 0) {
            if (columnRevealNow) return true;
            if (!tileComplete(field, columns, T, tw, tz)) {
                cache.markDirty(key);
                return true;
            }
        }
        // 显形赋值：已显形列（旧区间非空）保持 colRevealSec 原值不动 —— 重烘/配色/
        // 邻居墙/补齐都不重播动画；首次进几何（0）以及拖动期间的占位值要重新排期
        if (colRevealSec[column] == 0.0F) {
            colRevealSec[column] = nextRevealSec(column);
        }
        boolean wasRecording = recording;
        boolean wasSuppress = suppressPut;
        int wasTarget = recordTarget;
        float wasBakeX = bakeOffsetX;
        float wasBakeY = bakeOffsetY;
        boolean wasFullAlpha = bakeFullAlpha;
        boolean wasAllFaces = bakeAllFaces;
        boolean wasFixedTopology = bakeFixedTopology;
        float[] wasTopSrc = bakeTopSource;
        boolean wasRecordBorn = bakeRecordBorn;
        boolean wasPropRelative = bakePropRelative;
        recording = true;
        suppressPut = true;
        recordTarget = 0;
        // 大块渲染：同 bakeTile —— 满 alpha、最终高度，淡入在绘制时按块算
        bakeFullAlpha = true;
        bakeAllFaces = true;
        bakeFixedTopology = true;
        bakeTopSource = colFullHeight;
        bakeRecordBorn = fadePath;
        bakePropRelative = fadePath;
        recordRange = null;
        bakeOffsetX = -model(field.fine(), cs * per) * renderWidth;
        bakeOffsetY = -model(field.fine(), ds * per) * renderWidth;
        recCount = 0;
        emitRect(null, 0.0F, 0.0F, 0.0F, columns, ci, ci, cj, cj, micro, 1.0F);
        bakeOffsetX = wasBakeX;
        bakeOffsetY = wasBakeY;
        bakeFullAlpha = wasFullAlpha;
        bakeAllFaces = wasAllFaces;
        bakeFixedTopology = wasFixedTopology;
        bakeTopSource = wasTopSrc;
        bakeRecordBorn = wasRecordBorn;
        bakePropRelative = wasPropRelative;
        recordTarget = wasTarget;
        suppressPut = wasSuppress;
        recording = wasRecording;
        if (recCount != oldCount) {
            // 顶点数变了（两段墙的档位翻转等）：原地放不下，退回整块重烘 —— 一列一生
            // 只会翻一次，量很小
            bakeTile(field, cache, key, columns, per, style, now, nowMs, micro);
            return false;
        }
        if (recCount > 0) {
            try {
                tile.vbo.patchVertices(start, geomPos, geomColor, fadePath ? geomUV : null,
                        0, recCount);
            } catch (RuntimeException ex) {
                // 定位不到这块 tile 的 VBO（见 SiteVbo#patchVertices）：退回整块重烘。
                // 宁可慢一轮，也不能把别的块的顶点写坏（实机「拖动后黑色长条」）。
                bakeTile(field, cache, key, columns, per, style, now, nowMs, micro);
                return false;
            }
        }
        return true;
    }

    /**
     * tile 路径每帧的一轮：标脏 → 排烘焙队列（按离窗口中心的距离）→ 预算内能烘几块烘几块 →
     * 释放出窗的 tile。
     */
    private void updateAndBakeTiles(SiteField field, int columns, int per, float scale,
                                    long now, long nowMs, boolean micro) {
        SiteTileCache cache = tileCacheFor(field, columns, nowMs);
        int T = cache.tileCols();
        boolean shaderReady = Platform.client().fadeShaderReady();
        // fade shader 可用性翻转（首次加载 / 资源重载 / 注册失败）：顶点格式换了，全部重烘
        if (shaderReady != fadeReadyLast) {
            fadeReadyLast = shaderReady;
            cache.markAllDirty();
        }
        // fade 路径服务两种视图：生长/淡入全在 GPU（born 属性），动画期零重烘零 patch
        boolean fadePath = shaderReady;
        long style = tileStyleStamp(scale, micro);
        if (style != tileStyleStamp) {
            // 画法变了（柱宽/缩放档/配色…）：全部重烘，预算分摊到后续帧
            tileStyleStamp = style;
            cache.markAllDirty();
        }
        // 这一帧重新 prepare 过的柱子（数据变了）：shader 路径走<b>列级 patch</b>
        //（只重发射该列，顶点数不符退回整块重烘）；fallback 整块标脏重烘
        if (shaderReady) {
            for (int k = 0; k < preparedThisFrame && k < preparedColumns.length; k++) {
                markColumnPatch(field, preparedColumns[k]);
            }
        } else {
            // fallback（shader 不可用）：整块标脏重烘。大块渲染下没有生长动画，
            // 不需要任何渐入追帧 —— 几何烘出来就是最终高度、满 alpha
            for (int k = 0; k < preparedThisFrame && k < preparedColumns.length; k++) {
                markTileDirtyByColumn(cache, field, preparedColumns[k]);
            }
        }
        int originColX = field.originColumnX();
        int originColZ = field.originColumnZ();
        int tw0 = Math.floorDiv(originColX, T);
        int tw1 = Math.floorDiv(originColX + columns - 1, T);
        int tz0 = Math.floorDiv(originColZ, T);
        int tz1 = Math.floorDiv(originColZ + columns - 1, T);
        // 圆形窗口粗剔除：tile 中心离窗口中心超过「半径 + tile 对角线」就整块不烘
        double half = (columns - 1) * 0.5;
        double centerWx = originColX + half;
        double centerWz = originColZ + half;
        double cull = half + T * 0.75 + 1.0;
        int rangeCells = (tw1 - tw0 + 1) * (tz1 - tz0 + 1);
        if (tileQueue.length < rangeCells) {
            tileQueue = new long[Math.max(256, rangeCells)];
            tileQueueDist = new float[tileQueue.length];
            tileQueueGrow = new boolean[tileQueue.length];
        }
        ensureColumnPhase(columns);
        // 显形调度：本帧时钟（每列都要判「手停了没」，别在 nextRevealSec 里读系统钟）。
        // 必须放在粗剔除参数算好之后：逐柱前沿要知道「哪些列压根不会被烘」，
        // 否则被剔除区里那些永远进不了几何的列会被当成「一直欠着」把前沿永久钉在外圈
        // （实机日志静止时恒定的「圈 72/96」就是这个，128 档算出来正好 73）。
        // 每帧只喂给「当前这一个」调度器：逐柱推进相位前沿，块模式记下本帧时刻。
        // 两者没有任何共同的中间状态。
        if (columnRevealNow) {
            ensureRenderable(field, columns, T, cull);
            columnPlanner.beginFrame(clockSec(), columns, colPhase, colRevealSec, tops,
                    colRenderable);
        } else {
            blockPlanner.beginFrame(clockSec());
        }
        tileQueueLen = 0;
        tileBakedThisFrame = 0;
        tileFreedThisFrame = 0;
        tileGrownThisFrame = 0;
        tileEmptyQueued = 0;
        pendingGeomCols = 0;
        for (int tz = tz0; tz <= tz1; tz++) {
            for (int tw = tw0; tw <= tw1; tw++) {
                double dx = (tw + 0.5) * T - centerWx;
                double dz = (tz + 0.5) * T - centerWz;
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist > cull) continue;
                long key = SiteTileCache.key(tw, tz);
                SiteTileCache.Tile t = cache.tile(key);
                boolean need = t == null || t.style != style || cache.isDirty(key)
                        || (t.faded != fadePath);
                boolean grow = false;
                if (!columnRevealNow) {
                    // 块模式：完整性门控 + 按距离排。
                    //
                    // <b>已经烘好、又没被标脏的块必须在这里就出去。</b> 少了这一句，队列每帧
                    // 会把「窗口里全部凑齐的块」重新排一遍：按离中心距离排序 + 每帧预算只够
                    // 烘十几块 → 永远先烘最近那圈、它们烘完还是 `!need` 又被排进来，外面那圈
                    // 永远轮不到。实机表现就是「中间有地形、外面一圈块一直不渲染」，
                    // 而且每帧白烧 12~16ms（日志：队列 60~69 / 空 39~52 / 烘 16~18 块、画 21 块）。
                    if (!need) continue;
                    if (!tileComplete(field, columns, T, tw, tz)) {
                        // 未凑齐的块不（重）烘：等数据到齐后整块一次淡入。
                        // 但贴着地图边界 / 采样永久失败的格子可能永远凑不齐，那就 2.5s 后
                        // 按现有的画 —— 否则那里会留一个永久不渲染的 16×16 空块。
                        Long since = tileWaitSince.get(key);
                        if (since == null) {
                            if (tileWaitSince.size() > 4096) tileWaitSince.clear();
                            tileWaitSince.put(key, nowMs);
                            continue;
                        }
                        if (nowMs - since < COLUMN_FIRST_WAIT_MS) continue;
                        // 超时：按现有数据烘（缺的列随后到货会走 patchColumn 补进来）
                    } else if (!tileWaitSince.isEmpty()) {
                        tileWaitSince.remove(key);
                    }
                } else {
                    countTileColumns(t, field, columns, T, tw, tz);
                    pendingGeomCols += tileCountMissing;
                    boolean dataShort = tileCountReady < tileCountCells;
                    // 「这块从什么时候开始没备好」：① 决定波前能不能越过它；② 决定新块等多久才准烘。
                    Long since = null;
                    if (tileCountMissing > 0 || dataShort) {
                        since = tileWaitSince.get(key);
                        if (since == null) {
                            if (tileWaitSince.size() > 4096) tileWaitSince.clear();
                            tileWaitSince.put(key, nowMs);
                            since = nowMs;
                        }
                    } else if (!tileWaitSince.isEmpty()) {
                        tileWaitSince.remove(key);
                    }
                    if (tileCountMissing == 0 && !need) continue;
                    // 新块：至少**一半**数据就绪才第一次烘。
                    // 只有 6% 就烘 → 先冒出零零散散几根、旁边全空；非要 100% 才烘 →
                    // 整块 256 根同时进几何，波前一过就整块弹出（作者说的「变成块渲染」）。
                    // 一半 + 超时兜底（地图边缘 / 采样失败的格子可能永远不到）是两头都避开的位置。
                    if (t == null && dataShort && tileCountReady * 2 < tileCountCells
                            && nowMs - since < COLUMN_FIRST_WAIT_MS) {
                        continue;
                    }
                    // 增量重烘节流：只攒了几根、而且刚烘过 → 先不动（避免「来一根烘一次」）
                    if (!need && tileCountMissing < COLUMN_GROW_MIN_COLS
                            && nowMs - t.lastBakeAt < COLUMN_GROW_MAX_WAIT_MS) {
                        continue;
                    }
                    grow = !need && tileCountMissing > 0;
                }
                // 排序键只有一个：**离窗口中心的距离**。
                //
                // 试过两版别的排法，都制造了「先出来的和后补的不是一个顺序」：
                // ① 只按距离（最早）：新露出来的一片在最外圈，永远排队尾；
                // ② 先按「有没有几何」二分、再按距离：烘过一半的块被当成「已经有内容」降到最低档，
                //    于是「里边空一块、等外圈全烘完才回填」（作者 2026-11-29 两次反馈）。
                // 现在不再分类：**谁缺几何、谁就按离中心由近到远排**，和采样顺序、显形相位同一条轴。
                if (t == null || t.verts <= 0) tileEmptyQueued++;
                tileQueueGrow[tileQueueLen] = grow;
                tileQueue[tileQueueLen] = key;
                tileQueueDist[tileQueueLen] = (float) dist;
                tileQueueLen++;
            }
        }
        // 烘焙预算：积压时放宽到 12ms；画面上有洞时也放宽（洞是持续可见的缺陷，
        // 掉两三帧只是一瞬，所以有洞时宁可多花时间）。几何越早备好越好 —— 显形时刻
        // 写在顶点里，提前进显存只会 alpha=0 待着（fsh discard，连深度都不写）。
        long budgetNs = TILE_BAKE_BUDGET_NS;
        if (tileQueueLen > 4) {
            budgetNs = Math.min(TILE_BAKE_BUDGET_NS * 4, 12_000_000L);
        }
        if (pendingGeomCols >= COLUMN_HOLE_COLS) {
            budgetNs = Math.max(budgetNs, 12_000_000L);
        }
        if (columnRevealNow && !shaderReady && !columnFallbackLogged) {
            columnFallbackLogged = true;
            YardSiteLog.warn("逐柱淡入需要 GPU 淡入着色器（yardsite:terrain），当前不可用，"
                    + "本局退回块淡入；把 site.sandboxReveal 改成 BLOCK 可消掉这条提示");
        }
        long deadline = System.nanoTime() + budgetNs;
        tileBakeNsThisFrame = 0L;
        // 几何一律「越早备好越好」：显形时刻写在顶点里，几何提前进显存只会让它 alpha=0
        // 待着（fsh 直接 discard，连深度都不写），到点自动淡入。
        // 反过来限制烘焙（背压）会让几何迟到 —— 那时 born 已经过去，柱子整片「啪」地全亮，
        // 正是作者看到的「一部分先出来、另一部分过一会儿才补」。
        for (int q = 0; q < tileQueueLen; q++) {
            if (q >= TILE_BAKE_MAX_PER_FRAME || System.nanoTime() > deadline) break;
            long bakeT0 = System.nanoTime();
            bakeTile(field, cache, tileQueue[q], columns, per, style, now, nowMs, micro);
            tileBakeNsThisFrame += System.nanoTime() - bakeT0;
            if (vboBroken) break;
            tileBakedThisFrame++;
            if (tileQueueGrow[q]) tileGrownThisFrame++;
        }
        // ── 列级 patch：内容变化的列只重发射那一列（≤几十微秒/列），
        // 顶点数不符（两段墙翻转等）退回整块重烘。预算内消化，没消化完的跨帧排队
        tilePatchedThisFrame = 0;
        tileRebakedThisFrame = 0;
        if (shaderReady && patchCount > 0) {
            // 积压时放宽：拖动停下后要把整批占位列的 born 重写一遍（几千列），
            // 2ms 的常态预算要几十帧才消化完 —— 那就是「一根根冒出来」而不是整批扫。
            long patchBudget = patchCount > 400
                    ? Math.min(TILE_PATCH_BUDGET_NS * 4, 8_000_000L) : TILE_PATCH_BUDGET_NS;
            long patchDeadline = System.nanoTime() + patchBudget;
            int processed = 0;
            while (processed < patchCount) {
                if (System.nanoTime() > patchDeadline) break;
                int column = patchReqCols[processed];
                processed++;
                if (patchColumn(field, cache, column, columns, per, style, now, nowMs, micro,
                        fadePath)) {
                    tilePatchedThisFrame++;
                } else {
                    tileRebakedThisFrame++;
                }
                if (vboBroken) break;
            }
            // 没消化完的请求搬到队首，下一帧继续（patch 请求不丢）
            int remain = patchCount - processed;
            if (remain > 0) {
                System.arraycopy(patchReqCols, processed, patchReqCols, 0, remain);
            }
            patchCount = remain;
        } else {
            patchCount = 0;
        }
        tileFreedThisFrame = cache.freeOutside(tw0, tw1, tz0, tz1);
    }

    /**
     * 这块 tile 覆盖的窗口槽位里，所有列都就绪（tops &gt;= 0）了吗。
     * 完整性门控的判据：不完整就不显形，等数据到齐后整块一次淡入。
     * tops &lt; 0 包括「没采到」和「prepare 预算没轮到」两种，都会在随后几帧内就绪。
     */
    private boolean tileComplete(SiteField field, int columns, int T, int tw, int tz) {
        int cs = tw * T - field.originColumnX();
        int ds = tz * T - field.originColumnZ();
        int ci0 = Math.max(0, cs);
        int ci1 = Math.min(columns, cs + T);
        int cj0 = Math.max(0, ds);
        int cj1 = Math.min(columns, ds + T);
        for (int cj = cj0; cj < cj1; cj++) {
            int base = cj * columns;
            for (int ci = ci0; ci < ci1; ci++) {
                if (tops[base + ci] < 0.0F) return false;
            }
        }
        return true;
    }

    /**
     * 烘一块 tile：可见段的柱子（顶面 + 四壁 + 地物）烘进共享 scratch，上传成这块自己的 VBO。
     *
     * <p>顶点是 <b>tile 局部坐标</b>（借 {@link #bakeOffsetX} 把窗口坐标平移过去）：tile 由
     * 世界柱坐标锚定，窗口搬动之后这块的局部坐标不变 —— 逐块画时由矩阵放回窗口位置。
     * 透明度照常烘进顶点（大沙盘的渐入/长高是逐柱的，烘的时候还在变的 tile 每帧重烘）；
     * 精读（per==1）烘满 alpha，整块淡入交给绘制时的 shader color（见 {@link #drawTileSet}）。
     */
    private void bakeTile(SiteField field, SiteTileCache cache, long key, int columns, int per,
                          long style, long now, long nowMs, boolean micro) {
        int T = cache.tileCols();
        int tw = SiteTileCache.keyX(key);
        int tz = SiteTileCache.keyZ(key);
        int fine = field.fine();
        // 这块 tile 覆盖的窗口槽位范围（钳进窗口；tile 可以只和窗口交上一部分）
        int cs = tw * T - field.originColumnX();
        int ce = cs + T;
        int ds = tz * T - field.originColumnZ();
        int de = ds + T;
        int ci0 = Math.max(0, cs);
        int ci1 = Math.min(columns, ce);
        int cj0 = Math.max(0, ds);
        int cj1 = Math.min(columns, de);
        SiteTileCache.Tile tile = cache.tile(key);
        if (tile == null) tile = new SiteTileCache.Tile();
        if (ci0 >= ci1 || cj0 >= cj1) {
            // 与窗口方框不相交（粗剔除漏网的）：记一块空 tile，别每帧重试
            tile.verts = 0;
            tile.style = style;
            tile.animating = false;
            // faded 也要记上：队列的 need 判定含「顶点格式对不对得上」，漏记会让这块
            // 每帧都被判成要重烘（逐柱模式没有完整性门控兜着，会真的每帧烘一遍）
            tile.faded = Platform.client().fadeShaderReady();
            cache.put(key, tile);
            return;
        }
        boolean wasRecording = recording;
        boolean wasSuppress = suppressPut;
        int wasTarget = recordTarget;
        float wasBakeX = bakeOffsetX;
        float wasBakeY = bakeOffsetY;
        boolean wasFullAlpha = bakeFullAlpha;
        boolean wasAllFaces = bakeAllFaces;
        boolean wasFixedTopology = bakeFixedTopology;
        float[] wasTopSrc = bakeTopSource;
        boolean wasRecordBorn = bakeRecordBorn;
        boolean wasPropRelative = bakePropRelative;
        // fade shader 服务两种视图（2026-11-28 第二版）：大沙盘的地物用 UV0.y 豁免
        // z 压扁（基座跟随生长上升、形状不变形），生长动画零重烘 —— 上一版
        // 「大沙盘不走 shader」的纸片教训由这个豁免解决
        boolean fadePath = Platform.client().fadeShaderReady();
        recording = true;
        suppressPut = true;
        recordTarget = 0;
        // 大块渲染：顶点永远烘满 alpha、最终高度（没有生长/逐柱淡入，追帧重烘整条删除）；
        // 块的淡入在绘制时按 tile 的显形时刻算（见 drawTileSet）
        bakeFullAlpha = true;
        bakeAllFaces = true;
        bakeFixedTopology = true;
        bakeTopSource = colFullHeight;
        bakeRecordBorn = fadePath;
        bakePropRelative = fadePath;
        // tile 左下角在窗口参考系里的模型坐标（乘过柱宽）：烘进去的顶点减掉它，就是 tile 局部坐标
        float orgGx = model(fine, cs * per) * renderWidth;
        float orgGy = model(fine, ds * per) * renderWidth;
        bakeOffsetX = -orgGx;
        bakeOffsetY = -orgGy;
        recCount = 0;
        int quads = 0;
        tile.ovCount = 0;
        int ovCap = tile.ovValue.length / 5;
        // 列区间表：每列在 VBO 里的 [起点, 顶点数]，列级 patch 的寻址依据。
        // 旧区间先留一份快照：显形赋值要靠它判断「这根柱子是不是第一次进几何」——
        // 旧区间为空 = 没显形过 → 这次落笔才显形；非空 = 已显形过 → 保持原显形时刻
        // （重烘/配色不重播动画）
        int[] oldRange = tile.colRange;
        if (tile.colRange == null || tile.colRange.length < 2 * T * T) {
            oldRange = null;
            tile.colRange = new int[2 * T * T];
        } else {
            oldRange = oldRange.clone();
        }
        Arrays.fill(tile.colRange, 0);
        recordRange = tile.colRange;
        recordRangeW = T;
        recordRangeCx = cs;
        recordRangeCz = ds;
        // 这块里最晚的显形时刻：块动画「演完」的时刻 = 它 + 淡入时长（村庄靠这个门控）
        float maxRevealSec = 0.0F;
        for (int cj = cj0; cj < cj1; cj++) {
            int run = -1;
            for (int ci = ci0; ci <= ci1; ci++) {
                int column = cj * columns + ci;
                // vis=false 也可能是「这一行扫完了」（ci==ci1），统一在 else 分支收段
                boolean vis = ci < ci1 && tops[column] >= 0.0F;
                if (vis) {
                    if (run < 0) run = ci;
                    // 显形时刻：第一次进几何时从「信号」领一次，之后永不改（重烘/配色/邻居墙
                    // 都不重播动画）。公式只看相位与前沿，与块、与领牌先后<b>无关</b>，
                    // 所以不需要排序 —— 同一圈里的柱子不管谁先烘到，拿到的时刻都一样。
                    if (colRevealSec[column] == 0.0F) {
                        colRevealSec[column] = nextRevealSec(column);
                    }
                    if (colRevealSec[column] > maxRevealSec) maxRevealSec = colRevealSec[column];
                    if (colHighlight[column]) {
                        // 群系高亮是半透明贴地层，必须排在所有不透明几何之后（同旧路径 replayOverlays）：
                        // 烘进 tile VBO 会写深度，把后面的地形拒出洞来。按 tile 记一份，绘制时统一重放。
                        // 坐标存 <b>tile 局部</b>（和顶点同一套 bakeOffset 换算）：以前存「烘焙当时的
                        // 窗口坐标」，窗口一搬 replay 还按旧坐标画 —— 高亮留在原地错位（残留痕迹）。
                        if (tile.ovCount >= ovCap) {
                            ovCap = Math.max(16, tile.ovCount * 2);
                            tile.ovValue = Arrays.copyOf(tile.ovValue, ovCap * 5);
                            tile.ovColor = Arrays.copyOf(tile.ovColor, ovCap);
                        }
                        int at = tile.ovCount * 5;
                        tile.ovValue[at] = edgeX0[column] + bakeOffsetX;
                        tile.ovValue[at + 1] = edgeX1[column] + bakeOffsetX;
                        tile.ovValue[at + 2] = edgeY0[column] + bakeOffsetY;
                        tile.ovValue[at + 3] = edgeY1[column] + bakeOffsetY;
                        tile.ovValue[at + 4] = bakeTopSource[column] + 0.004F;
                        tile.ovColor[tile.ovCount] = 0x44FFFFFF;
                        tile.ovCount++;
                    }
                } else if (run >= 0) {
                    quads += emitRect(null, 0.0F, 0.0F, 0.0F, columns, run, ci - 1, cj, cj,
                            micro, 1.0F);
                    run = -1;
                }
            }
            if (run >= 0) {
                quads += emitRect(null, 0.0F, 0.0F, 0.0F, columns, run, ci1 - 1, cj, cj,
                        micro, 1.0F);
            }
        }
        bakeOffsetX = wasBakeX;
        bakeOffsetY = wasBakeY;
        bakeFullAlpha = wasFullAlpha;
        bakeAllFaces = wasAllFaces;
        bakeFixedTopology = wasFixedTopology;
        bakeTopSource = wasTopSrc;
        bakeRecordBorn = wasRecordBorn;
        bakePropRelative = wasPropRelative;
        recordRange = null;
        recordTarget = wasTarget;
        suppressPut = wasSuppress;
        recording = wasRecording;
        tile.verts = recCount;
        tile.style = style;
        tile.lastBakeAt = nowMs;
        // 大块渲染没有逐柱生长/淡入，没有「还在动画」的 tile —— 追帧重烘整条删除
        tile.animating = false;
        tile.faded = fadePath;
        if (tile.bornAt == 0L && recCount > 0) tile.bornAt = now;
        // 块动画「演完」的时刻只记一次（第一次烘出内容那批的最晚显形时刻）：
        // 村庄等它 + 淡入时长过完才出现（见 villageRevealMul）。重烘/后来补列都不改，
        // 否则已经出现的房子会因为补了几根柱子而闪一下。
        if (tile.revealEndSec == 0.0F && recCount > 0 && maxRevealSec > 0.0F) {
            tile.revealEndSec = maxRevealSec;
        }
        if (recCount > 0) {
            try {
                if (tile.vbo == null) tile.vbo = Platform.newVbo();
                if (fadePath) {
                    tile.vbo.uploadFaded(geomPos, geomColor, geomUV, recCount);
                } else {
                    tile.vbo.upload(geomPos, geomColor, recCount);
                }
            } catch (Throwable t) {
                // 显存路径出问题：整批释放，下一帧退回旧渲染路径（画面不会坏）
                vboBroken = true;
                tile.vbo = null;
                tile.verts = 0;
                YardSiteLog.warn("tile 显存缓冲不可用，退回旧渲染路径：" + t);
                closeTileCaches();
                return;
            }
        }
        cache.put(key, tile);
    }

    /**
     * 画一张图的全部可见 tile：每块自己的矩阵（tile 世界平移放回窗口位置）+ 整体透明度。
     *
     * <p>精读（per==1）的淡入在这里做：块是整批出现的，整块一起淡入比逐柱重烘便宜得多
     * （90 ms 那套补丁块淡入的教训是「太长会像半透明补丁」，这里沿用精读柱子自己的
     * 190 ms 档，观感和旧路径的逐柱渐入几乎一致 —— 一个 tile 内的柱子本来就是
     * 前后几帧里一起采到的）。
     *
     * @return 画了多少个四边形（诊断）
     */
    private int drawTileSet(SiteField field, float scale, float originX, float originY,
                            float globalAlpha, float heightScale, long now) {
        SiteTileCache cache = tileCaches.get(field);
        if (cache == null) return 0;
        int T = cache.tileCols();
        int columns = field.columns();
        int fine = field.fine();
        int per = field.perColumn();
        int originColX = field.originColumnX();
        int originColZ = field.originColumnZ();
        int tw0 = Math.floorDiv(originColX, T);
        int tw1 = Math.floorDiv(originColX + columns - 1, T);
        int tz0 = Math.floorDiv(originColZ, T);
        int tz1 = Math.floorDiv(originColZ + columns - 1, T);
        boolean instant = revealInstantNow;
        // 不再有「占位时刻 / 松手重扫」：每根柱子的 born 一次定死（到了就长），
        // 所以这里也不需要 HoldAlpha（传 -1 = 关掉 shader 里的占位分支）。
        float holdAlpha = -1.0F;
        int quads = 0;
        tileDrawnThisFrame = 0;
        for (int tz = tz0; tz <= tz1; tz++) {
            for (int tw = tw0; tw <= tw1; tw++) {
                SiteTileCache.Tile t = cache.tile(SiteTileCache.key(tw, tz));
                if (t == null || t.verts <= 0 || t.vbo == null) continue;
                // tile 左下角在窗口参考系里的模型坐标（乘过柱宽）：矩阵里平移回去
                float gx = model(fine, (tw * T - originColX) * per) * renderWidth;
                float gy = model(fine, (tz * T - originColZ) * per) * renderWidth;
                org.joml.Matrix4f mv = screenMatrix(scale, originX, originY, heightScale, gx, gy);
                if (t.faded) {
                    // 显形时刻烘在顶点里，GPU 按它算 alpha —— 柱子直接是最终高度、不生长：
                    //   块模式：同帧落笔的内容共享一个显形时刻，整块一起淡入（250/150ms）；
                    //   逐柱模式：每根柱子按径向相位各有自己的时刻，从中心向外一根根升上来
                    //             （单根 180/150ms，起点 0）。
                    // site.instantReveal / 切层过渡要求直接显形（时长 ≈0）
                    boolean column = columnRevealNow;
                    float fadeSec = column
                            ? columnPlanner.fadeSec(per, instant)
                            : blockPlanner.fadeSec(per, instant);
                    t.vbo.drawFaded(mv, globalAlpha, clockSec(), fadeSec, 0.0F, false, holdAlpha);
                } else {
                    // 没有 fade shader（整个动画通道不可用）：退回整块淡入，两模式都只能这样。
                    // 逐柱模式在 updateAndBakeTiles 里已经打过一条 warn，不是静默改档。
                    float a = globalAlpha;
                    int blockMs = per == 1 ? BLOCK_FADE_MS_DETAIL : BLOCK_FADE_MS;
                    if (!instant && blockMs > 0) {
                        float ft = Mth.clamp((now - t.bornAt) / (float) blockMs, 0.0F, 1.0F);
                        a *= ft * ft * (3.0F - 2.0F * ft);
                    }
                    t.vbo.draw(mv, a);
                }
                quads += t.verts / 4;
                tileDrawnThisFrame++;
            }
        }
        // drawFaded 会设 shader color，别把它留给后面的村庄/覆盖层
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        return quads;
    }

    /** fade 纪元以来的秒数（GPU 时钟；born 也是相对同一纪元的秒）。 */
    private float clockSec() {
        return (float) ((System.currentTimeMillis() - fadeEpochMs) * 0.001);
    }

    /** 大块渲染的整块淡入时长（秒）：沙盘 250ms、精读 150ms；
     *  site.instantReveal / 切层过渡 → ≈0（直接显形）。{@code -Dyardsite.block.fade[.detail]} 可调。 */
    private static float blockFadeSecOf(int per, boolean instant) {
        if (instant) return 0.001F;
        return (per == 1 ? BLOCK_FADE_MS_DETAIL : BLOCK_FADE_MS) / 1000.0F;
    }

    /** 逐柱淡入的单根柱子时长（秒）：沙盘 180ms、精读 150ms —— 必须短于柱子的登场间隔，
     *  否则相邻柱子的淡入完全重叠、看不出先后（块淡入那套 250/150 不参与）。
     *  site.instantReveal / 切层过渡 → ≈0（直接显形）。 */
    private static float columnFadeSecOf(int per, boolean instant) {
        if (instant) return 0.001F;
        return (per == 1 ? COLUMN_FADE_MS_DETAIL : COLUMN_FADE_MS) / 1000.0F;
    }

    /** 同上，纳秒侧（CPU 淡入 fallback 与 colAlpha 用）。 */
    private static int columnFadeMsOf(int per) {
        return per == 1 ? COLUMN_FADE_MS_DETAIL : COLUMN_FADE_MS;
    }

    /**
     * 配置里的选区地图显形方式；配置未加载 / 旧配置缺键时按默认<b>块加载</b>。
     * （逐柱暂时停用：默认档回到 BLOCK，改配置成 {@code site.sandboxReveal = COLUMN} 仍可试。）
     */
    private static SandboxRevealStyle sandboxRevealStyle() {
        try {
            if (YardSiteConfig.isLoaded()) return YardSiteConfig.SANDBOX_REVEAL.get();
        } catch (RuntimeException ignored) {
            // 配置还没装好：用默认值，别让渲染线程在启动第一帧炸掉
        }
        return SandboxRevealStyle.BLOCK;
    }

    /**
     * 帧首定「这一帧按哪种方式显形」。<b>一个配置项，两条互斥的路</b>：
     * 命中 COLUMN 就是纯逐柱（无门控、逐柱淡入、180ms），命中 BLOCK 就是纯块加载
     * （完整性门控、整块 250/150ms），没有第三种混合状态。
     */
    private void refreshRevealMode() {
        columnRevealNow = sandboxRevealStyle() == SandboxRevealStyle.COLUMN;
        revealInstantNow = YardSiteConfig.SITE_INSTANT_REVEAL.get() || instantColumns;
        // 这里是「这一帧用哪个调度器」的<b>唯一</b>决定点。两个 planner 各自持有全部状态，
        // 切换时一起 reset —— 逐柱的相位前沿绝不可能漏到块模式，反之亦然。
        if (columnRevealNow != plannerWasColumn) {
            plannerWasColumn = columnRevealNow;
            columnPlanner.reset();
            blockPlanner.reset();
        }
        columnPlanner.configure(COLUMN_SWEEP_SEC, COLUMN_FADE_MS, COLUMN_FADE_MS_DETAIL);
        blockPlanner.configure(BLOCK_FADE_MS, BLOCK_FADE_MS_DETAIL);
    }

    /**
     * 一根柱子在「从中心向外」这条波里的相位：到窗口中心的距离 / 窗口对角半径（0=正中心，1=四角）。
     *
     * <p>逐柱显形的先后<b>只</b>看它，与块（tile）无关 —— 全窗共用一条相位轴，
     * 块只是几何装在哪，不参与排期。
     */
    private static float wavePhase(int ci, int cj, int columns) {
        float half = (columns - 1) * 0.5F;
        float dx = ci - half;
        float dz = cj - half;
        float maxR = Math.max(1.0F, half * 1.4142136F);
        return (float) Math.sqrt(dx * dx + dz * dz) / maxR;
    }

    /** 相位表：只跟柱子的窗口坐标有关，换图/换档时才重算。 */
    private void ensureColumnPhase(int columns) {
        int cells = columns * columns;
        if (colPhaseColumns == columns && colPhase.length >= cells) return;
        colPhase = new float[cells];
        colLayer = new int[cells];
        for (int cj = 0; cj < columns; cj++) {
            int rowBase = cj * columns;
            for (int ci = 0; ci < columns; ci++) {
                float ph = wavePhase(ci, cj, columns);
                colPhase[rowBase + ci] = ph;
                int L = (int) (ph * COLUMN_LAYERS);
                colLayer[rowBase + ci] = L >= COLUMN_LAYERS ? COLUMN_LAYERS - 1 : L;
            }
        }
        colPhaseColumns = columns;
    }

    /**
     * 每根柱子「会不会被烘进几何」：所在 tile 落在圆形粗剔除之外的，一律 false。
     *
     * <p>为什么要给调度器看这个：被剔除的 tile 永远不会烘，那些列的 {@code colRevealSec}
     * 就永远是 0（「还没显形」）。逐柱前沿的判据是「最靠内的未显形列」，于是前沿被这些
     * 永远不会有几何的角列钉在 0.76 上再也不动（128 档算出来 73/96，和实机日志静止时
     * 常驻的「圈 72/96」完全吻合）。被钉住的前沿会连带把之后所有新内容的出生时刻推到
     * {@code now + (相位 − 0.76) × 2.4s} —— 拖动时边缘那一圈总是慢半拍。
     *
     * <p>代价只有「窗口搬动时重填一次」（整块 fill + 四个角），16k 个 boolean ≈ 十几微秒，
     * 只在窗口原点 / 列数 / tile 边长变化时才做。
     */
    private void ensureRenderable(SiteField field, int columns, int T, double cull) {
        int cells = columns * columns;
        if (colRenderable.length < cells) {
            colRenderable = new boolean[cells];
            renderableCells = -1;
        }
        int ox = field.originColumnX();
        int oz = field.originColumnZ();
        if (ox == renderableOx && oz == renderableOz && columns == renderableCols
                && T == renderableTile && renderableCells == cells) {
            return;
        }
        renderableOx = ox;
        renderableOz = oz;
        renderableCols = columns;
        renderableTile = T;
        renderableCells = cells;
        Arrays.fill(colRenderable, 0, cells, true);
        double half = (columns - 1) * 0.5;
        double centerWx = ox + half;
        double centerWz = oz + half;
        int tw0 = Math.floorDiv(ox, T);
        int tw1 = Math.floorDiv(ox + columns - 1, T);
        int tz0 = Math.floorDiv(oz, T);
        int tz1 = Math.floorDiv(oz + columns - 1, T);
        for (int tz = tz0; tz <= tz1; tz++) {
            for (int tw = tw0; tw <= tw1; tw++) {
                double dx = (tw + 0.5) * T - centerWx;
                double dz = (tz + 0.5) * T - centerWz;
                if (Math.sqrt(dx * dx + dz * dz) <= cull) continue;
                int ci0 = Math.max(0, tw * T - ox);
                int ci1 = Math.min(columns, tw * T - ox + T);
                int cj0 = Math.max(0, tz * T - oz);
                int cj1 = Math.min(columns, tz * T - oz + T);
                if (ci0 >= ci1) continue;
                for (int cj = cj0; cj < cj1; cj++) {
                    int base = cj * columns;
                    Arrays.fill(colRenderable, base + ci0, base + ci1, false);
                }
            }
        }
    }

    /**
     * 一根柱子「第一次进几何」时领到的显形时刻 —— 只做转发，规则全在调度器里。
     *
     * <p>逐柱 → {@link RevealColumnPlanner}（相位前沿，只增不减，迟到即现在），
     * 块 → {@link RevealBlockPlanner}（本帧同刻）。这里没有第二个判断，也不允许加。
     *
     * <p>返回值不能是 0：0 是「这根柱子还没有显形时刻」的哨兵（见 {@code colRevealSec}）。
     */
    private float nextRevealSec(int column) {
        float now = clockSec();
        if (revealInstantNow) return now;
        return columnRevealNow
                ? columnPlanner.bornFor(column, now)
                : blockPlanner.bornFor(column, now);
    }

    /** 诊断：逐柱模式扫到第几圈（-1 = 没有待显形内容 / 块模式）。 */
    private int currentRevealLayer() {
        return columnRevealNow ? columnPlanner.frontLayer(COLUMN_LAYERS) : -1;
    }

    /** {@link #countTileColumns} 的结果：塔进窗口的格数 / 就绪柱数 / 已就绪但还没进几何的柱数。 */
    private int tileCountCells;
    private int tileCountReady;
    private int tileCountMissing;

    /**
     * 数一块 tile（钳进窗口的那部分）：<b>就绪柱数</b> 与 <b>已就绪但还没进几何的柱数</b>。
     *
     * <p>后者就是烘焙队列的排序依据 —— 一块 tile 缺得越多，越该先烘。一条规则同时管住
     * 三种情况（2026-11-29 实机反馈的两个怪象都由它决定）：
     * <ul>
     *   <li>新露出来的整块：缺 256 根 → 最优先；</li>
     *   <li>刚进窗口、才采到几根柱子的块：缺 3 根 → 优先级极低，等它攒多一点再烘
     *       （否则就是「零零散散几根柱子先冒出来，旁边还是空的」）；</li>
     *   <li>已经画好、只补几根的增量重烘：优先级最低，绝不挡着大洞。</li>
     * </ul>
     *
     * <p>256 次数组读，每帧每块一次，可忽略。
     */
    private void countTileColumns(SiteTileCache.Tile tile, SiteField field, int columns,
                                  int T, int tw, int tz) {
        // colRange 为 null = 这块从没烘过 / 烘过但一根也没发射：所有就绪列都算「缺」
        int[] range = tile == null ? null : tile.colRange;
        int cs = tw * T - field.originColumnX();
        int ds = tz * T - field.originColumnZ();
        int cells = 0;
        int ready = 0;
        int missing = 0;
        for (int lj = 0; lj < T; lj++) {
            int cj = ds + lj;
            if (cj < 0 || cj >= columns) continue;
            int rowBase = cj * columns;
            int liBase = lj * T;
            for (int lii = 0; lii < T; lii++) {
                int ci = cs + lii;
                if (ci < 0 || ci >= columns) continue;
                cells++;
                int column = rowBase + ci;
                boolean lacking;
                if (tops[column] < 0.0F) {
                    lacking = true;                       // 数据还没采到（不算 missing）
                } else {
                    ready++;
                    if (range == null) {
                        lacking = true;                   // 有数据但整块没烘过
                    } else {
                        int li = liBase + lii;
                        lacking = li * 2 + 1 >= range.length || range[li * 2 + 1] == 0;
                    }
                    if (lacking) missing++;               // 有数据、没进几何 → 真正缺的几何
                }
            }
        }
        tileCountCells = cells;
        tileCountReady = ready;
        tileCountMissing = missing;
    }

    /**
     * 诊断用：把当前窗口的块状态画成一张字符图（每 2 秒一行，只在 {@code -Dyardsite.debug=true} 时算）。
     *
     * <pre>
     *   #  = 这块数据齐了、也都进几何了（正常）
     *   H  = 缺 {COLUMN_HOLE_COLS} 根以上（肉眼能看出一个洞）
     *   +  = 只缺几根（增量重烘正在补）
     *   .  = 一根数据都没有（还在采样 / 还没轮到）
     *   空格 = 圆形窗口之外（不烘）
     * </pre>
     *
     * 行与行用 {@code |} 分隔。一眼就能看出洞是「散点」「整块」还是「一整圈」——
     * 这三种形状对应完全不同的成因，光看文字描述分不清（作者 2026-11-29 的反馈就卡在这里）。
     */
    private String tileShapeMap(SiteField field) {
        SiteTileCache cache = tileCaches.get(field);
        if (cache == null) return "-";
        int T = cache.tileCols();
        int columns = field.columns();
        int originColX = field.originColumnX();
        int originColZ = field.originColumnZ();
        int tw0 = Math.floorDiv(originColX, T);
        int tw1 = Math.floorDiv(originColX + columns - 1, T);
        int tz0 = Math.floorDiv(originColZ, T);
        int tz1 = Math.floorDiv(originColZ + columns - 1, T);
        double half = (columns - 1) * 0.5;
        double centerWx = originColX + half;
        double centerWz = originColZ + half;
        double cull = half + T * 0.75 + 1.0;
        StringBuilder sb = new StringBuilder((tw1 - tw0 + 2) * (tz1 - tz0 + 1) + 8);
        for (int tz = tz0; tz <= tz1; tz++) {
            if (tz > tz0) sb.append('|');
            for (int tw = tw0; tw <= tw1; tw++) {
                double dx = (tw + 0.5) * T - centerWx;
                double dz = (tz + 0.5) * T - centerWz;
                if (Math.sqrt(dx * dx + dz * dz) > cull) {
                    sb.append(' ');
                    continue;
                }
                SiteTileCache.Tile t = cache.tile(SiteTileCache.key(tw, tz));
                countTileColumns(t, field, columns, T, tw, tz);
                if (tileCountReady == 0) {
                    sb.append('.');
                } else if (tileCountMissing == 0) {
                    sb.append('#');
                } else if (tileCountMissing >= COLUMN_HOLE_COLS) {
                    sb.append('H');
                } else {
                    sb.append('+');
                }
            }
        }
        return sb.toString();
    }

    /** 重放各 tile 记下的半透明贴地层（群系高亮）：排在所有不透明几何之后，不写深度。
     *
     * <p>贴层坐标是 <b>tile 局部</b>（见 bakeTile）：逐 tile 加上模型平移放回窗口位置，
     * 平移换算与 drawTileSet 的矩阵完全同款 —— vertex() 在 r[] 旋转前加模型偏移，
     * 等价于矩阵里 pre-rotation 的 translate（见 screenMatrix），拖动后不会错位。 */
    private int replayTileOverlays(SiteField field, VertexConsumer c, float ox, float oy,
                                   float s, float globalAlpha) {
        SiteTileCache cache = tileCaches.get(field);
        if (cache == null) return 0;
        int T = cache.tileCols();
        int columns = field.columns();
        int fine = field.fine();
        int per = field.perColumn();
        int originColX = field.originColumnX();
        int originColZ = field.originColumnZ();
        int tw0 = Math.floorDiv(originColX, T);
        int tw1 = Math.floorDiv(originColX + columns - 1, T);
        int tz0 = Math.floorDiv(originColZ, T);
        int tz1 = Math.floorDiv(originColZ + columns - 1, T);
        int n = 0;
        for (int tz = tz0; tz <= tz1; tz++) {
            for (int tw = tw0; tw <= tw1; tw++) {
                SiteTileCache.Tile t = cache.tile(SiteTileCache.key(tw, tz));
                if (t == null || t.ovCount <= 0) continue;
                float gx = model(fine, (tw * T - originColX) * per) * renderWidth;
                float gy = model(fine, (tz * T - originColZ) * per) * renderWidth;
                for (int i = 0; i < t.ovCount; i++) {
                    int at = i * 5;
                    int argb = t.ovColor[i];
                    int a = Mth.clamp((int) (((argb >>> 24) & 0xFF) * globalAlpha), 0, 255);
                    quadFlat(c, ox, oy, s,
                            t.ovValue[at] + gx, t.ovValue[at + 1] + gx,
                            t.ovValue[at + 2] + gy, t.ovValue[at + 3] + gy,
                            t.ovValue[at + 4], (a << 24) | (argb & 0xFFFFFF));
                    n++;
                }
            }
        }
        return n;
    }

    /**
     * tile 路径的过渡旧图：直接画那张图自己的 tile 缓存（它过渡期间没人动它），
     * 整体透明度/高度比例走 shader color 和矩阵 mz 列 —— 和 {@link #renderSnapshot} 同一套观感，
     * 只是几何来源从「偷换来的主 VBO」变成「那张图一直在用的 tile 集合」。
     */
    private void renderTilesOutgoing(GuiGraphics g, SiteField field, float scale,
                                     float originX, float originY, float globalAlpha,
                                     float heightScale) {
        float alpha = Mth.clamp(globalAlpha, 0.0F, 1.0F);
        if (alpha <= 0.004F) return;
        SiteTileCache cache = tileCaches.get(field);
        if (cache == null) return;
        shiftGx = shiftX * renderWidth;
        shiftGy = shiftY * renderWidth;
        shiftLiveGx = shiftGx;
        shiftLiveGy = shiftGy;
        // 这条路径在 collect/computeDepthRange 之前就返回了：深度带自己算一次，
        // 否则用的是上一帧（可能是另一张图）的范围，远端会被裁剪面切掉
        computeDepthRange();
        depthZMin = Float.MAX_VALUE;
        depthZMax = -Float.MAX_VALUE;
        RenderSystem.depthMask(false);
        g.flush();
        org.lwjgl.opengl.GL11.glDepthMask(true);
        if (!NO_CLEAR) {
            org.lwjgl.opengl.GL11.glClear(org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT);
        }
        com.mojang.blaze3d.platform.GlStateManager._depthMask(true);
        gpuQueryStart();
        RenderSystem.disableCull();
        RenderSystem.depthMask(true);
        drawTileSet(field, scale, originX, originY, alpha, heightScale, System.currentTimeMillis());
        com.mojang.blaze3d.systems.RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
        // 村庄：冻结时深拷贝的那几栋（模型坐标 + 本帧相机），alpha 乘整场透明度
        liveDraw = true;
        VertexConsumer consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
        for (int v = 0; v < snapshotVillageCount; v++) {
            drawVillage(consumer, originX, originY, scale, snapshotVillages[v], alpha);
        }
        g.bufferSource().endBatch(RenderType.gui());
        if (snapshotOvCount > 0) {
            RenderSystem.depthMask(false);
            VertexConsumer overlays = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
            for (int i = 0; i < snapshotOvCount; i++) {
                int at = i * 6;
                quadFlat(overlays, originX, originY, scale,
                        snapshotOvValue[at], snapshotOvValue[at + 1],
                        snapshotOvValue[at + 2], snapshotOvValue[at + 3],
                        snapshotOvValue[at + 4], mulAlpha(snapshotOvColor[i], alpha));
            }
            g.bufferSource().endBatch(RenderType.gui());
        }
        liveDraw = false;
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        gpuQueryEnd();
    }

    /**
     * 这一帧几何的全部输入指纹：视角矩阵、缩放、平移、柱宽、整体透明度/高度、微色块、
     * 数据版本、每根柱子的柱顶与透明度、配色/开关、结构标记数量。
     * 任何一项变了就重算 —— 漏一项的画面表现是「冻住不动」。
     */
    /**
     * 内容指纹：几何<b>本身</b>需不需要重算，只取决于这些输入。
     *
     * <p><b>相机（视角 r、缩放 scale、屏幕原点 origin）一律不在里面</b>：几何烘焙在模型空间，
     * 这三样只是画的时候那个矩阵的系数（见 {@link #screenMatrix}）。所以旋转、缩放、拖动
     * 一帧都不用重建 —— 顶点还是显存里那一份，每帧只换一个 uniform。
     *
     * <p>在里面的是「会改变顶点/颜色本身」的东西：柱宽、精读平移、整体透明度/高度、数据版本
     * 与每根柱子的柱顶、地物数量、选中格、结构标记数量。
     *
     * <p>唯一妥协是两处<b>按屏幕像素分档</b>的判据（它们会改顶点数和画法）：
     * <ul>
     *   <li>{@code scale}：按 1.28 倍一档。顶面 2×2 微色块、地物色片/分层都跟绝对像素走，
     *       跨档不重建的话放大后还停在粗档；</li>
     * </ul>
     * 缩放只在跨档时重建一次，档内滚动完全免费。
     *
     * <p><b>俯角刻意不进指纹</b>：台阶墙「撑到一像素」的高度用的是固定参考值
     * （见 {@link #WALL_VERT}），所以竖直转（俯仰）也不用重建 —— 上一版把它按 1.4 倍
     * 一档塞进来，竖直转每跨一档就卡一下。
     */
    /**
     * 「内容签名」：<b>不含</b>「哪些柱子已经就绪 / 柱高 / 透明度」的那一半指纹。
     *
     * <p>为什么单独拆出来：拖动时窗口边上的新格子会一批批变就绪，它们已经由补边块画掉了
     * （见 {@link #updatePatchBlocks}），不需要整窗重建。但改配色、换落点、开关地物这些
     * <b>真的改变画法</b>的事必须马上重建。用这一半指纹区分：它一样 → 只是新格子，
     * 可以放心冻结；它变了 → 老实重建。
     */
    private long contentSignature(float scale, float globalAlpha, float heightScale,
                                  boolean micro, int selectedCellX, int selectedCellY) {
        long h = styleSignature(scale, globalAlpha, heightScale, micro, selectedCellX, selectedCellY);
        // 数据/动画那一半：这两项一变，几何就必须重烘
        h = h * 31 + preparedVersion;
        // 「还有柱子正在渐入」也算：渐入是烘在顶点 alpha 里的，走完得再烘一次，
        // 否则那批柱子会永远停在 65% 的透明度（看着就是「新采的地方一直有点暗」）。
        h = h * 31 + (fadingColumns > 0 ? 1 : 0);
        return h;
    }

    /**
     * <b>画法</b>指纹：只含「怎么画」，<b>不含「数据有没有更新」</b>。
     *
     * <p>拖动冻结用它判断「能不能沿用上一份几何」。上一版用的是
     * {@link #contentSignature}（含 {@code preparedVersion}），于是<b>拖动时只要新采到一格、
     * 柱子重算一次，整窗就得重建</b>：日志实证精读刚开始拖是
     * {@code 每帧建模 29 ms / 帧间隔 63.6 ms}，拖一段之后采样追上了才变成
     * {@code 冻结 25 格 / 帧间隔 16.6 ms} —— 作者 2026-11-27 23:4x 报的
     * 「精读刚拖还是老一套、拖一段就跟沙盘一样了」就是这个。
     *
     * <p>新采到的格子本来就不需要重建：它们没进过几何，补丁块会补（见 updatePatchBlocks）。
     */
    private long styleSignature(float scale, float globalAlpha, float heightScale,
                                boolean micro, int selectedCellX, int selectedCellY) {
        long h = 0x9E3779B97F4A7C15L;
        h = h * 31 + Float.floatToIntBits(renderWidth);
        // 缩放档位（不是缩放本身）：见方法注释
        h = h * 31 + (long) Math.floor(Math.log(Math.max(1.0E-4F, scale)) * 4.0F);
        // 精读窗口只画朝相机的两面 → 「相机在哪个象限」决定画哪两面，必须进指纹。
        // 它只在转过 90° 时变一次（r6/r7 的符号），所以旋转几乎不重建。
        h = h * 31 + (bakeAllFaces ? 7 : ((r[6] >= 0.0F ? 1 : 0) | (r[7] >= 0.0F ? 2 : 0)));
        // 精读的亚格平移<b>不在</b>指纹里：它是整张图的纯平移，交给屏幕矩阵（见 screenMatrix），
        // 所以拖动时 shift 每帧都在变也不用重建 —— 以前它在这里，精读一拖就每帧重建一次
        // （650k 四边形、2.6M 顶点，一帧 90 ms，作者报「区块精读拖动很卡」）。
        h = h * 31 + Float.floatToIntBits(globalAlpha);
        h = h * 31 + Float.floatToIntBits(heightScale);
        h = h * 31 + (micro ? 1 : 0);
        h = h * 31 + SiteEditorPrefs.version();
        h = h * 31 + (showProps ? 1 : 0);
        h = h * 31 + (showStructures ? 1 : 0);
        // structureMarkers.size() 不在这里了：村庄是<b>每帧现画</b>的（见 collectVillages /
        // drawVillage），不进几何缓存。以前它在指纹里，于是拖动时一旦探到新的村庄就整窗重建
        // （40 ms 建模 + 30 ms 传显存）—— 拖动中那几次 40 ms 的顿就是它。
        h = h * 31 + (highlightBiome == null ? 0 : highlightBiome.hashCode());
        h = h * 31 + System.identityHashCode(preparedField);
        // 选中的落点框/金柱是在柱子循环里画的（不是 overlay），必须算进指纹
        h = h * 31 + selectedCellX;
        h = h * 31 + selectedCellY;
        // 灌数据阶段「先不画地物」也是一种画法，必须进指纹（切回来要重建一次）
        h = h * 31 + (propsDeferred ? 1 : 0);
        return h;
    }

    private long shapeSignature(int columns, float scale, float globalAlpha, float heightScale,
                                boolean micro, int selectedCellX, int selectedCellY) {
        long h = contentSignature(scale, globalAlpha, heightScale, micro, selectedCellX, selectedCellY);
        h = h * 31 + readyColumns;
        h = h * 31 + prepPending;
        h = h * 31 + propCount;
        // ── 柱高/透明度 ────────────────────────────────────────────────────
        // 平时<b>量化</b>后再进指纹：静止不动时这些值一帧一帧都一样，量化既不损观感也省比较。
        // 但<b>动画正在播</b>的时候必须用精确值 —— 量化过的渐入是「12 级跳」（520 ms 的渐入
        // 每 43 ms 跳一档透明度、柱高每 1/64 跳一档），作者 2026-11-27 一句「动画和 PPT 一样」
        // 就是它：整张图一起跳，比逐帧重建的 25 fps 难看得多。
        //
        // 代价只有十几毫秒/帧，而且这段时间正好是「灌数据先不放地物」（见 propsDeferred），
        // 几何只剩柱子 —— 逐帧重建扛得住。判据用「还有柱子在渐入」+「刚开图那一波」。
        boolean animating = fadingColumns > 0 || revealStartNs != 0L;
        for (int k = 0; k < readyColumns; k++) {
            int col = readyOrder[k];
            if (animating) {
                h = h * 31 + Float.floatToIntBits(tops[col]);
                h = h * 31 + colAlpha[col];
            } else {
                h = h * 31 + Math.round(tops[col] * 64.0F);
                h = h * 31 + (colAlpha[col] >> 4);
            }
        }
        return h;
    }

    /**
     * 画的时候用的矩阵：模型空间 → 屏幕（并与 GUI 基础模型视图矩阵复合）。
     *
     * <pre>
     * screenX = ox + s·(r0·gx + r1·gy + r2·mz)
     * screenY = oy + s·(r3·gx + r4·gy + r5·mz)
     * z       = a·(r6·gx + r7·gy + r8·mz) + b          // 见 guiDepth 的那条归一化直线
     * </pre>
     *
     * <p><b>必须乘上 {@code RenderSystem.getModelViewMatrix()}（GUI 的基础矩阵）</b>：
     * 1.20.1 的 GUI 基础矩阵里带着 z 方向平移（实测 m32 = -10000），顶点最后是
     * {@code ProjMat · MV · v}。第一版直接把这个矩阵当成完整模型视图，z 少了那 -10000，
     * 整份几何落到深度带外面 —— 平移一下整屏沙盘消失、只剩覆盖层那几根线（2026-11-26 实机）。
     *
     * <p>深度直线和 {@link #guiDepth} 完全一致（只是不做端点 clamp）：端点沿用的是
     * {@link #computeDepthRange()} 算出来的本帧真实范围，所以旋转时也不会跑出深度带。
     */
    private org.joml.Matrix4f screenMatrix(float scale, float originX, float originY) {
        return screenMatrix(scale, originX, originY, 1.0F, 0.0F, 0.0F);
    }

    private org.joml.Matrix4f screenMatrix(float scale, float originX, float originY, float mzScale) {
        return screenMatrix(scale, originX, originY, mzScale, 0.0F, 0.0F);
    }

    /**
     * @param mzScale 高度轴的额外倍数（切层过渡里旧图「压下去」那一档）。
     *                几何是烘焙好的，改不了顶点，但高度在矩阵里就是<b>一列</b>：把 mz 那一列
     *                乘上去，等于整张图在高度方向缩放 —— 顶点一个都不用重算。
     * @param tileX   tile 几何用的<b>模型空间平移</b>（窗口参考系，已乘柱宽）：tile 顶点是
     *                tile 局部坐标，逐块画的时候用这一项把它放回窗口位置。普通几何传 0。
     */
    private org.joml.Matrix4f screenMatrix(float scale, float originX, float originY,
                                           float mzScale, float tileX, float tileY) {
        float span = Math.max(1.0E-5F, depthMax - depthMin);
        float a = (depthNearZ - depthFarZ) / span;
        float b = depthFarZ - a * depthMin;
        float hz = Math.abs(mzScale) < 1.0E-4F ? 1.0F : mzScale;
        float gx = shiftGx + tileX;
        float gy = shiftGy + tileY;
        // 按<b>列主序</b>平铺（下标 = 列 × 4 + 行），也就是 {@code Matrix4f.set(float[])} 的约定。
        //
        // 别改成 m00/m01/… 那串点名赋值：JOML 的字段名是 m[列][行]（实测 m32 才是 z 平移），
        // 照「行优先」的理解写出来正好是转置矩阵 —— 平移量会落进透视那一行（w 分量），
        // 顶点被 w 除一下整屏飞出画面。上一版平移后「沙盘全没了、只剩几根线」就是这个。
        float[] m = matrixScratch;
        m[0] = scale * r[0];
        m[1] = scale * r[3];
        m[2] = a * r[6];
        m[3] = 0.0F;
        m[4] = scale * r[1];
        m[5] = scale * r[4];
        m[6] = a * r[7];
        m[7] = 0.0F;
        m[8] = scale * r[2] * hz;
        m[9] = scale * r[5] * hz;
        m[10] = a * r[8] * hz;
        m[11] = 0.0F;
        // 精读的亚格平移（shiftGx/Gy）也在这里补：几何烘焙里没有它，所以拖动时
        // 只要平移这一项跟着变，顶点一个都不用重算。tile 路径再加上本块的平移。
        m[12] = originX + scale * (r[0] * gx + r[1] * gy);
        m[13] = originY + scale * (r[3] * gx + r[4] * gy);
        m[14] = b + a * (r[6] * gx + r[7] * gy);
        m[15] = 1.0F;
        affineScratch.set(m);
        return viewMatrix.set(RenderSystem.getModelViewMatrix()).mul(affineScratch);
    }

    /** 逐格收集的暂存表（渲染线程专用，避免每次分配）。 */
    private final java.util.ArrayList<PropInstance> scratchProps = new java.util.ArrayList<>();

    /**
     * 显存回放开关（B 方案）：静止帧只发一次 draw call，不再把几十万顶点重写一遍、
     * 也不再每帧 {@code glBufferData} 几 MB。{@code -Dyardsite.vbo=false} 可关掉退回 A 方案。
     */
    private static final boolean VBO_ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("yardsite.vbo", "true"));
    private SiteVbo vbo;
    /** 显存里那份几何已经过期（数据/视角变了），下一次静止帧要重传。 */
    private boolean vboDirty = true;
    /** 显存路径出过一次问题就永久关掉，别每帧抛异常。 */
    private boolean vboBroken;

    // ── tile 化几何（世界锚定分块，2026-11-28 重构）──────────────────────
    /**
     * 按世界坐标分块的几何缓存路径。{@code -Dyardsite.tiles=off} 退回「冻结 + 补丁块」旧路径。
     *
     * <p>拖动 = 换矩阵 + 增量烘新进窗口的 tile（每块一两毫秒、按帧预算摊）；
     * 没有 t0 参考系、没有 colDrawn、没有补丁块、没有冻结偏移 —— 旧路径上那类
     * 「拖动时缺一圈柱子」的显示 Bug 在这条路径上结构性不存在。
     */
    private static final boolean TILE_PATH =
            !"off".equalsIgnoreCase(System.getProperty("yardsite.tiles", "on"));
    /** 每帧留给 tile 烘焙的时间预算（纳秒），{@code -Dyardsite.tile.ms} 可调。 */
    private static final long TILE_BAKE_BUDGET_NS = prepareBudgetNanos("yardsite.tile.ms", 3.0F);
    /** fallback 动画追帧的降频间隔：520ms 渐入量化 8 档（≈65ms/档），重烘量砍 ~2/3。 */
    // 大块渲染后「tile 还在动画」这个概念已删（tile.animating 恒为 false，无追帧重烘）；
    // TILE_ANIM_INTERVAL_MS 与 fallback 渐入追帧一并移除。
    /** 每帧列级 patch 的时间预算（纳秒），{@code -Dyardsite.patchcol.ms} 可调。 */
    private static final long TILE_PATCH_BUDGET_NS = prepareBudgetNanos("yardsite.patchcol.ms", 2.0F);
    /** 一帧最多烘多少块（时间预算在小机器上被单块成本带偏时的数量兜底）。 */
    /**
     * 每帧最多烘多少块（时间预算才是硬上限，这只是防单块超贵的第二道闸）。
     * 大块渲染下块是「凑齐才整块烘」，拖动时希望多块并行淡入加快铺开（30 号文档 §7），
     * 上限放宽到 24；实际每帧烘几块由时间预算决定。
     */
    private static final int TILE_BAKE_MAX_PER_FRAME = 24;
    /** 每张图一份 tile 缓存（过渡期间两张图都要画）；最多留两张，第三张进来时淘汰最久没用的。 */
    private final java.util.HashMap<SiteField, SiteTileCache> tileCaches = new java.util.HashMap<>();
    /** 画法指纹：变了 = 所有 tile 重烘（预算分摊）。 */
    private long tileStyleStamp;
    /** 本帧重烘/画了多少（诊断）。 */
    private int tileBakedThisFrame;
    private int tileDrawnThisFrame;
    private int tileFreedThisFrame;
    /** 本帧因为「又到货了几根柱子」而重烘的块数（逐柱模式的增量重烘，诊断用）。 */
    private int tileGrownThisFrame;
    /** 本帧排进队列的「还没有任何几何」的块数（诊断：这些就是画面上的空洞）。 */
    private int tileEmptyQueued;
    /**
     * 「这块还没采齐、先不烘」的起始时刻（毫秒），键 = tile 键。
     * 只在从没烘过的块上用到；正常几十毫秒内就删掉（那块烘完就不再走这条路）。
     */
    private final java.util.HashMap<Long, Long> tileWaitSince = new java.util.HashMap<>();
    /** 数据已就绪、却还没进几何的柱子数（队列扫描时累加，诊断 + 预算判定）。 */
    private int pendingGeomCols;
    /** 本帧烘焙花掉的纳秒（诊断：逐柱模式每帧增量重烘，最需要盯的就是它）。 */
    private long tileBakeNsThisFrame;
    /**
     * tile 烘焙队列（本帧要烘的键）。
     *
     * <p>排序键是 {@code (优先级, 离窗口中心的距离)}：<b>空洞优先</b> —— 还没有几何的块
     * （拖动后新露出来那一片）永远排在「已经有内容、只是又来了一根柱子」的增量重烘前面。
     * 曾经只按距离排，新露出的一片在窗口最外圈（距离最大）→ 永远排在队尾，于是屏幕上
     * 先出现一块块黑洞，等内圈那些增量重烘把预算吃干之后才轮到自己（作者 2026-11-29
     * 报的「黑框、渲染顺序不对」）。同类内部仍按距离升序，空洞也就从内往外填。
     */
    private long[] tileQueue = new long[256];
    private float[] tileQueueDist = new float[256];
    /** 与 {@link #tileQueue} 平行：这一项是不是「又到货了几根柱子」触发的增量重烘。 */
    private boolean[] tileQueueGrow = new boolean[256];
    private int tileQueueLen;
    /**
     * 这一帧重新 prepare 过的柱子（{@link #collect} 记录）：tile 脏标记的依据。
     * 「数据变了但 tile 没重烘」的表现就是画面停在旧内容 —— 和旧路径 P2 同病，这里从源头标脏。
     */
    private int[] preparedColumns = new int[0];
    /**
     * 本帧还在渐入/长高的柱子（圆内可见的）：fallback 路径的 tile 追帧标脏只扫这个数组，
     * 不再每帧遍历全部 readyColumns（加载期 10-26 万列/帧的扫描 + Long 装箱白付）。
     */
    private int[] fadingOrder = new int[0];
    private int fadingCount;
    // ── fade shader 路径（出生时刻属性 + yardsite:terrain 着色器）──────────
    /**
     * 烘焙 scratch 的 UV0 通道（与 geomPos/geomColor 平行，growGeometry 一起长）：
     * 每顶点两个 float —— x = 出生时刻（秒）、y = 0 地形 / 地物基座高度。
     */
    private float[] geomUV = new float[0];
    /** 本帧烘的 tile 是不是 fade 路径（顶点带 UV0，满 alpha/满高度）。 */
    private boolean bakeRecordBorn;
    /** 当前正在发射的柱子的出生时刻（emit 写进 geomUV 用，emitRect 逐柱切换）。 */
    private float bakeBornSec;
    /** 诊断：烘进几何时显形时刻非正（= 会立刻满亮）的列数。正常应恒为 0。 */
    private int revealBadBorn;
    /** 当前正在发射的顶点的 UV0.y（emit 写进 geomUV 用：0=地形缩放，>0=地物基座高度）。 */
    private float bakeUVY;
    /** fade 路径烘地物：z 相对基座（UV0.y 载基座），形状不随生长压扁。 */
    private boolean bakePropRelative;
    /** 上一帧 fade shader 的可用状态：翻转时全量标脏重烘（顶点格式换了）。 */
    private boolean fadeReadyLast;
    // ── 静止帧快速通道的指纹（上一帧的地物/村庄输入没变就复用上一帧结果）──
    private long lastPropsSig;
    private boolean lastPropsValid;
    private long lastVillagesSig;
    private boolean lastVillagesValid;
    // 诊断：旧路径几何方法（renderLegacyGeometry）里的局部量，诊断行在 render 里拼，走字段过桥
    /** 诊断：本帧 collect（柱子准备/地物收集的入口）耗时。 */
    private long statCollectNs;
    /** collectProps 的耗时（诊断行盲区补计量：加载期每帧全量登记，之前只能靠差值倒推）。 */
    private long statPropsNs;
    /** collectVillages 的耗时（诊断行盲区补计量，同上）。 */
    private long statVillagesNs;
    private int statQuadsProp;
    private boolean statGeomHit;
    private boolean statVboDraw;
    private boolean statFrozenDrag;
    private int statFreezeLimit;

    // ── 切层过渡：旧图的「显存快照」──────────────────────────────────────
    /**
     * 大沙盘 ↔ 区块精读的过渡里，<b>正在淡出的那张图</b>用这份冻住的显存几何画。
     *
     * <p>为什么需要它：过渡期间每帧要画两张图，而两张图每帧都要换手（{@code field != preparedField}
     * → 几何整份作废），于是<b>每帧各重建一次</b> —— 光这一项就是 30~60 ms/帧，过渡直接变成
     * 「PPT 翻页」（作者 2026-11-27 报「动画和 PPT 一样」）。
     *
     * <p>但旧图在过渡期间其实<b>只是变透明</b>（自动衔接的 outHeight 恒为 1，缩放在矩阵里），
     * 顶点一个都不用动。所以过渡开始那一刻把当前 VBO 整个<b>接管</b>过来（只是换个引用，
     * 一次拷贝都不做；主缓存随即腾空，留给新图重建），之后每帧只换矩阵 + {@code setShaderColor}
     * 的整体透明度 —— 和补边块淡入用的是同一招。村庄和覆盖层跟着快照一份（十几栋、几千个四边形）。
     *
     * <p>过渡结束由界面调 {@link #clearSnapshot()} 释放。
     */
    private SiteVbo snapshotVbo;
    /** 快照里的圆形收边环（和主几何一样接管过来，见 {@link #freezeForTransition}）。 */
    /** 快照属于哪张图（不是这张图的渲染请求就别用）。 */
    private SiteField snapshotField;
    /** 快照里的村庄（深拷贝，池子里的那些对象下一轮会被覆盖）。 */
    private VillageDraw[] snapshotVillages = new VillageDraw[0];
    private int snapshotVillageCount;
    /** 快照里的覆盖层（群系高亮 / 水面薄膜），坐标是模型空间的，跟着矩阵走。 */
    private int[] snapshotOvKind = new int[0];
    private float[] snapshotOvValue = new float[0];
    private int[] snapshotOvColor = new int[0];
    private int snapshotOvCount;
    /** 这一帧画的是「正在淡出的旧图」（界面在调 {@code render} 之前置位）。 */
    private boolean outgoingPass;

    /**
     * 连续多少帧「几何在变」（拖动 / 旋转 / 缩放中）。1 帧以上就算「在动」。
     * 拖动时画面在动，细节看不出来，可以放心降级；一停下来立刻恢复完整细节。
     */
    private int motionFrames;
    /** 上一帧的相机指纹（见 render 开头）：只有它变了才算「画面在动」。 */
    private long camSignature;
    /**
     * 沙盘自己这一帧在 GPU 上花了多久（{@code GL_TIME_ELAPSED} 查询，异步读上一帧的结果）。
     *
     * <p>为什么要它：diag 里的「帧数/秒」是<b>整个游戏</b>的帧率 —— 沙盘界面打开时世界还在后台
     * 渲染，那个数字根本不能说明沙盘花了多少。这个值才是沙盘几何真正的 GPU 成本。
     */
    private int gpuQueryId;
    private long gpuNs = -1L;
    private boolean gpuQueryActive;
    private boolean gpuQueryBroken;

    /** 空结果（这一格没地物）：缓存里用它，别每帧新建空数组。 */
    private static final PropInstance[] NO_PROPS = new PropInstance[0];

    /**
     * 每列「这一格摆哪些地物」的缓存（精读）。
     *
     * <p>它只由「这格的数据版本 + 配色/密度版本」决定 —— 视角、缩放、柱宽、平移都不影响它
     * （位置存的是柱内比例 fx/fz）。以前每帧对 16k 根柱子重跑 `collectDetailProps`：
     * 几十万次 hashTint，外加几千个 PropInstance 的分配，是那阵子 GC 偏多的一个来源。
     */
    private PropInstance[][] propCache = new PropInstance[0][];
    private long[] propCacheKey = new long[0];
    private SiteField propCacheField;

    // ── 几何缓存（模型空间）──────────────────────────────────────────────
    /**
     * 上一帧录下来的顶点：<b>模型空间</b> xyz + ARGB。
     *
     * <p>存模型坐标（不是屏幕坐标）是这套做法的关键：旋转/缩放/平移只是换一个矩阵，
     * 顶点一个都不用动。内容不变时连 {@code topFace/wall/box/emitModel} 那一整串
     * 都不用跑，直接 {@code vbo.draw(matrix)} 一次画完（Sodium「只在变化时重建」的思路）。
     */
    private float[] geomPos = new float[0];
    private int[] geomColor = new int[0];
    /** 缓存的顶点数 / 四边形数 / 已就绪柱数（诊断用；命中帧 readyColumns 会被清零）。 */
    private int geomCount;
    private int geomQuads;
    private int geomReadyColumns;
    /** 录制那一版几何时的内容指纹（见 {@link #shapeSignature}）。 */
    private long geomShapeSig;
    /** 录制那一版几何时的「内容指纹」那一半（见 {@link #contentSignature}）。 */
    private long geomContentSig;
    /** 上次重建时的<b>画法</b>指纹（见 {@link #styleSignature}）：拖动冻结拿它判「能不能沿用」。 */
    private long geomStyleSig;
    /** 上一次「顶点传进显存」花了多久（诊断：这是重建那一帧的主要成本）。 */
    private long lastUploadNs = -1L;
    /** 模型空间 → 屏幕的矩阵（每帧重建，避免分配）。 */
    private final org.joml.Matrix4f viewMatrix = new org.joml.Matrix4f();
    /** 上面那个矩阵里「模型空间 → GUI 像素」那一段（不含 GUI 基础模型视图）。 */
    private final org.joml.Matrix4f affineScratch = new org.joml.Matrix4f();
    /** 列主序平铺的 16 个分量（见 screenMatrix：JOML 的点名赋值是 m[列][行]，容易写反）。 */
    private final float[] matrixScratch = new float[16];
    private boolean geomValid;
    /** 这一帧是不是在录制（录制帧照常提交，只是顺手把顶点记下来）。 */
    private boolean recording;
    /**
     * 正在烘补边块：{@link #emitRect} 的透明度只算圆形边缘，不算时间淡入。
     *
     * <p>块的淡入由 {@link #drawEdgeBlocks} 每帧改 shader color 完成 —— 那才是「逐帧连续」的，
     * 烘进顶点就只能烘一次（块不变），等于把某一瞬间的透明度焊死。
     */
    private boolean bakeFullAlpha;
    /**
     * tile 烘焙期间指向 {@link #colBakeTop}（不含切层 heightScale 的柱顶）：emitRect / drawProp
     * 从这里取高度。null = 按默认用 {@link #tops}（旧路径立即模式/补丁块，几何本来就含 heightScale）。
     * 见 {@link #bakeTile} —— 过渡期间烘 tile 若用了含 heightScale 的高度，比例会烤死在顶点里。
     */
    private float[] bakeTopSource;
    private int recCount;

    // ── 补边块：拖动时真正「零重建」的关键 ────────────────────────────────
    /**
     * 窗口搬动后新进窗口的那几列/行，生成一次就<b>留在显存里</b>，之后只随矩阵平移。
     *
     * <p>为什么不是每帧重画：拖动 1 秒能搬一百多格，累计的缺边会越铺越宽，每帧重画就是
     * 又回到「四十万四边形」那个量级。做成「一块块小 VBO」之后，一帧只生成这一帧新进来的
     * 那几列（1~2 ms），旧块一个顶点都不用动 —— 于是拖动可以完全不重建主几何。
     *
     * <p>重建主几何时整批清掉（主 VBO 已经包含全部内容了）。
     */
    private final java.util.List<EdgeBlock> edgeVbos = new java.util.ArrayList<>();

    /**
     * 一块补边几何 + 它的「出生时刻」。
     *
     * <p>块只烘焙一次，所以逐顶点的淡入没法再改（会被永久冻住，见 {@link #colNoFade}）；
     * 但块本身是一次 draw call —— 按块龄给一个<b>整体 alpha</b>（{@code setShaderColor}）
     * 就能让它淡进来，等于免费。拖动时新露出来的那条边因此还是「渐显」而不是「啪一下」。
     */
    private static final class EdgeBlock {
        final SiteVbo vbo;
        final long bornNs;

        EdgeBlock(SiteVbo vbo, long bornNs) {
            this.vbo = vbo;
            this.bornNs = bornNs;
        }
    }
    private float[] edgePos = new float[0];
    private int[] edgeColor = new int[0];
    private int edgeCount;
    /** 0 = 写主缓存，1 = 写补边块（emit 分流用）。 */
    private int recordTarget;
    /**
     * 只录制、不往当前帧的缓冲里写（生成补边块时用）。
     * 补边块是给<b>下一帧</b>画准备的，当帧再写一遍就重复画了。
     */
    private boolean suppressPut;
    /**
     * t0 参考系里「<b>已经画过</b>」的格子：主几何烘进去的 + 补丁块补过的。
     *
     * <p>索引是「t0 槽位 + {@link #colDrawnBase}」，网格边长 {@link #colDrawnW} = 3×列数，
     * 左右各留一整个窗口的余量 —— 这一层余量是<b>必须</b>的：
     *
     * <p>窗口搬出去 dx 格之后，前面（新露出来那一侧）的格子在 t0 里就是 {@code ci+dx >= cols}，
     * 落在原来那张表外面。第一版只开了 cols² 的表，那些格子「补了也记不下来」→ 每帧都判定
     * 成「还没画」→ <b>每帧把整条边重烘一遍</b>，还叠着画（alpha 混合）：
     * 作者 2026-11-27 19:30 报的「拖动变卡了 / 拖到边界还是出这个 Bug」就是它 ——
     * 拖得越远（dx 越大）落在外面的格子越多，越卡、叠得越花。
     */
    private boolean[] colDrawn = new boolean[0];
    /** {@link #colDrawn} 的边长（= 3×列数）。 */
    private int colDrawnW;
    /** {@link #colDrawn} 的零点偏移（= 列数）。 */
    private int colDrawnBase;
    /** 补丁矩形列表（一帧一张 VBO，装这一帧发现的所有缺口）。 */
    private int[] patchCi0 = new int[0];
    private int[] patchCi1 = new int[0];
    private int[] patchCj0 = new int[0];
    private int[] patchCj1 = new int[0];
    /** 这一帧发现了几块矩形。 */
    private int patchRects;
    /** 这一帧「想补」多少格（诊断：一直不为 0 说明采样还跟不上拖动）。 */
    private int patchNeedCells;
    /**
     * 上次整窗重建时有没有留下「有数据却没烘进去」的格子。
     * 静止帧靠它决定要不要扫一遍找缺口（没有就整段跳过，零成本）。
     */
    private boolean patchHoles;
    /** 这一帧还能补多少格（{@link #PATCH_MAX_CELLS_PER_FRAME}）。 */
    private int patchBudgetLeft;
    /** 扫缺口用的暂存：每行的段、以及「跨行还开着」的矩形（同一段列号在连续几行都缺 → 合成一块）。 */
    private int[] rowCi0 = new int[0];
    private int[] rowCi1 = new int[0];
    private final int[] openCi0 = new int[PATCH_MAX_OPEN_RECTS];
    private final int[] openCi1 = new int[PATCH_MAX_OPEN_RECTS];
    private final int[] openCj0 = new int[PATCH_MAX_OPEN_RECTS];
    private final int[] openCj1 = new int[PATCH_MAX_OPEN_RECTS];
    private final boolean[] openAlive = new boolean[PATCH_MAX_OPEN_RECTS];
    /** 一帧最多塞几块矩形（再多就下一帧继续，反正没补过的下一帧还会被发现）。 */
    private static final int PATCH_MAX_RECTS = 96;
    /** 一帧最多补多少格：缺口大时摊到几帧，别一帧烘十几毫秒。 */
    private static final int PATCH_MAX_CELLS_PER_FRAME = 2600;
    /** 调试开关：{@code -Dyardsite.patch=off} 关掉补丁块（拖动每帧重建，卡但一定对）。 */
    private static final boolean PATCH_ENABLED =
            !"off".equalsIgnoreCase(System.getProperty("yardsite.patch", "on"));
    /**
     * 攒够这么多格就立刻烘（否则最多再等 {@link #PATCH_BATCH_FRAMES} 帧）。
     *
     * <p>为什么攒：一块补丁 = 一个 draw call。每帧都建的话拖动时能堆到上百个块，
     * 光 bind/shader/矩阵就吃掉一两毫秒；而每块只装几百格，烘焙的固定开销也不划算。
     */
    private static final int PATCH_BATCH_CELLS = 600;
    /** 攒这么久（帧）之后无论如何烘一次 —— 采样很慢时也别让画面一格一格地挤出来。 */
    private static final int PATCH_BATCH_FRAMES = 1;
    /** 距离上一次烘补丁过了几帧（见 {@link #PATCH_BATCH_FRAMES}）。 */
    private int patchWaitFrames;
    /** 「跨行合并」最多同时开几块矩形。 */
    private static final int PATCH_MAX_OPEN_RECTS = 96;
    /** 补边块最多堆这么多块，超过就老实重建一次（否则越铺越多、显存和 draw call 都涨）。 */
    private static final int EDGE_MAX_BLOCKS = 160;
    /** 补边块烘焙时的坐标偏移：把「当时窗口」的坐标换回主几何那套 t0 参考系（见 emit）。 */
    private float bakeOffsetX;
    private float bakeOffsetY;

    // ── 圆形窗口遮罩 ────────────────────────────────────────────────────
    /**
     * 圆外铺的颜色（见 {@link #drawWindowMask}）。
     *
     * <p>必须和 <b>界面底色</b>完全一致（{@code YardSiteScreen} 的背景用的就是它），
     * 否则圆边会有一圈色差。也必须是<b>不透明</b>的：遮罩要盖住「几何里有、窗口外」的那些
     * 柱子，透一点就会漏出来 —— 拖动时窗口外沿那圈半透明残影就是这么来的。
     */
    static final int WINDOW_MASK_COLOR = 0xFF0A0E16;
    /** 遮罩内沿（模型半径 1.0 = 圆边）：从这儿渐隐到圆边。 */
    private static final float WINDOW_MASK_INNER = 0.90F;
    /** 遮罩外沿：圆外要铺满整屏，6 倍半径足够盖住任何缩放下的屏幕四角。 */
    private static final float WINDOW_MASK_FAR = 6.0F;
    /** 遮罩按多少段近似椭圆：144 段在 4K 下圆边误差也小于一个像素。 */
    private static final int WINDOW_MASK_SEGMENTS = 144;

    private boolean edgeStuck;
    /**
     * 首帧/灌数据阶段：<b>几何里先不放地物</b>（花草树占四边形六成）。
     *
     * <p>采样是一批一批进来的，每进一批签名就变 → 每帧整窗重建（40 万四边形、45 ms）
     * 再传显存（35 ms）—— 这就是作者说的「刚开始加载沙盘很卡」。
     * 灌数据时只画柱子，重建掉到十几毫秒，可以每 140 ms 重建一次；数据稳下来立刻做一次
     * 完整重建，草木花一次性出现（观感上像是「长完地形再长植被」）。
     *
     * <p>拖动<b>不算</b>这一档（判据里排除了刚搬过窗口的 400 ms）：作者明确要求拖动时
     * 花草一直完整显示。
     */
    private boolean propsDeferred;
    /**
     * 这次「刚打开这张图」的起点（纳秒，0 = 已经铺完了）。从换图开始，到「全部准备完 +
     * 渐入走完」或者超过 {@link #DEFER_PROPS_MAX_MS} 为止，这一档里先不放地物。
     */
    private long revealStartNs;
    /** {@link #revealStartNs} 属于哪张图（换图就开始新的一轮）。 */
    private SiteField revealField;
    /** 这一帧新准备的柱子数（诊断 + 判断「还在灌数据」）。 */
    private int preparedThisFrame;
    /** 这一帧还在渐入（透明度没到满）的柱子数：还在长就意味着几何每帧都在变。 */
    private int fadingColumns;
    /** 上一次窗口有动静（整格搬移<b>或</b>亚格平移）的时刻（毫秒）：区分「拖动」和「灌数据」。 */
    private long lastShiftAt;
    /** 上一帧的亚格平移量，用来判断「这一帧窗口动没动」。 */
    private float lastShiftXf;
    private float lastShiftYf;
    /**
     * 停手多久之后收尾重建一次（毫秒）。
     *
     * <p>拖动期间主几何是冻结的（只换矩阵），新进窗口的格子和期间采到的洞由补丁块顶。
     * 停手后重建一次把这些合进主几何：补丁块释放、draw call 回到 1 个。
     * 只做一次（重建后 {@code deferCell} 归零，判据不成立），代价是一次 47 ms 建模 —— 
     * 这时候手已经松开了，看不出来。
     */
    private static final long SETTLE_REBUILD_MS = 300L;

    /** 这一帧结构地物（树/蘑菇）里画成盒子的实例数（诊断）。 */
    private int propBoxes;

    /**
     * 记一片礁盘贴片：沉水地物的足迹投到水格顶面上（海床之上、半透明水面之下）。
     * 它是图块渲染的一部分，<b>任何俯仰角都不会被前面格子的水面叠层盖掉</b> ——
     * 俯视时「透过水看礁盘」就靠它（沉水的 3D 本体会被水面的深度写入挡掉）。
     */
    private void addReefPatch(SiteField field, int column, float fx, float fz,
                              SiteLandmarkModels.Model model, float unit,
                              float dx, float dy, int cellRgb) {
        int columns = field.columns();
        if (reefStamp.length < columns * columns) {
            reefStamp = new int[columns * columns];
            reefStart = new int[columns * columns];
            reefNum = new int[columns * columns];
            reefStampNow = 1;
        }
        if (reefStamp[column] != reefStampNow) {
            reefStamp[column] = reefStampNow;
            reefStart[column] = reefCount;
            reefNum[column] = 0;
        }
        float halfX = model.footprintX() * unit;
        float halfY = model.footprintY() * unit;
        float cx = edgeX0[column] + fx * dx;
        float cy = edgeY0[column] + fz * dy;
        // 夹在格子内（足迹可能比格子大）
        float x0 = Math.max(cx - halfX, edgeX0[column]);
        float x1 = Math.min(cx + halfX, edgeX1[column]);
        float y0 = Math.max(cy - halfY, edgeY0[column]);
        float y1 = Math.min(cy + halfY, edgeY1[column]);
        if (x1 <= x0 || y1 <= y0) return;
        if (reefCount >= reefRect.length / 4) {
            int cap = Math.max(256, reefCount * 2);
            reefRect = Arrays.copyOf(reefRect, cap * 4);
            reefColor = Arrays.copyOf(reefColor, cap);
        }
        int at = reefCount * 4;
        reefRect[at] = x0;
        reefRect[at + 1] = x1;
        reefRect[at + 2] = y0;
        reefRect[at + 3] = y1;
        // 颜色向水色压 35%：贴片隔着半透明水面看，颜色不能太扎眼
        reefColor[reefCount] = BiomePalette.lerp(model.blobColor(), cellRgb & 0xFFFFFF, 0.35F);
        reefCount++;
        reefNum[column]++;
    }

    /**
     * 一条地物实例（精读与交接动画共用的取数结果）：{@code fx/fz} 是柱内的比例位置，
     * {@code leaf/accent} 已经做完了水下沉色的那步。
     */
    record PropInstance(LandmarkStyle style, int variant, int leaf, int accent,
                        float fx, float fz, boolean submerged, boolean under) {
    }

    /** 群系 → 地标的缓存（键 = (群系 id, 水面)）：逐格取数每帧上万次，别每次重建记录。 */
    private static final java.util.concurrent.ConcurrentHashMap<Long, Landmark> LANDMARK_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** {@link #landmarkFor} / {@link #waterLandmarkFor} 的按群系缓存版（水面决定走哪个）。 */
    static Landmark landmarkFor(BiomeInfo info, boolean wet) {
        long key = ((long) info.id().hashCode() << 1) | (wet ? 1L : 0L);
        Landmark cached = LANDMARK_CACHE.get(key);
        if (cached != null) return cached;
        Landmark built = wet ? waterLandmarkFor(info) : landmarkFor(info);
        if (built != null) LANDMARK_CACHE.put(key, built);
        return built;
    }

    /**
     * 精读参数下这一格该摆哪些地物（主地物 + 林下层/海草），世界哈希稳定 ——
     * 落成动画开场用同一条路取数，交接前后每棵树的位置/种类/颜色完全一致。
     * 密度基准和编辑倍数都在这里乘（乘在钳过的最终概率上，0 才是真的不出）。
     */
    static void collectDetailProps(SiteField field, long seed, int biomeIndex, boolean wet,
                                   int cellRgb, List<PropInstance> out) {
        List<BiomeInfo> biomes = field.biomes();
        if (biomeIndex < 0 || biomeIndex >= biomes.size()) return;
        BiomeInfo info = biomes.get(biomeIndex);
        Landmark landmark = landmarkFor(info, wet);
        if (landmark == null) return;
        // 雪地不要草/花/枯枝/石块：白色草和白色石头都是这么来的
        if (info.snowy() && isSnowyGroundCover(landmark.style())) return;
        float probability = Math.min(0.85F, Math.max(0.32F, landmark.density() * 5.0F));
        int count = Math.max(landmark.count(), detailCount(landmark.style()));
        if (landmark.style() == LandmarkStyle.CORAL) {
            // 精读一格就是一个区块：温水海里每格都铺珊瑚会连成一片花斑，
            // 按「两三格一丛珊瑚礁」来摆
            probability = Math.min(0.22F, Math.max(0.08F, landmark.density() * 2.0F));
            count = 2;
        }
        probability = Mth.clamp(probability * densityBase(true)
                * SiteEditorPrefs.density(landmark.style().ordinal(), true), 0.0F, 1.0F);
        if (hashTint(seed, 200) <= probability) {
            for (int i = 0; i < count; i++) {
                float fx = 0.08F + 0.84F * hashTint(seed, 201 + i);
                float fz = 0.08F + 0.84F * hashTint(seed, 211 + i);
                long instance = seed + (i + 1L) * 0x9E3779B97F4A7C15L;
                int variant = (int) (hashTint(instance, 251) * 8.0F);
                int leaf = landmark.leaf();
                int accent = landmark.accent();
                boolean submerged = wet && isUnderwaterStyle(landmark.style());
                if (submerged) {
                    // 隔着水看：往水色里走、再整体压暗一档
                    int water = cellRgb & 0xFFFFFF;
                    float murk = landmark.style() == LandmarkStyle.CORAL ? 0.45F : 0.40F;
                    leaf = BiomePalette.scale(BiomePalette.lerp(leaf, water, murk), 0.92F);
                    accent = BiomePalette.scale(BiomePalette.lerp(accent, water, murk), 0.92F);
                }
                out.add(new PropInstance(landmark.style(), variant, leaf, accent,
                        fx, fz, submerged, false));
            }
        }
        // 林下的小草/花、水下的海草：把空地填起来，别让大片森林/海床只剩几个孤立的模型
        if (!info.snowy() && landmark.under() != null) {
            boolean underWater = wet && isUnderwaterStyle(landmark.under());
            if (!wet || underWater) {
                float underProbability = underWater
                        ? Math.min(0.45F, Math.max(0.12F, landmark.underDensity() * 2.0F))
                        : Math.min(0.70F, Math.max(0.30F, landmark.underDensity() * 3.0F));
                underProbability = Mth.clamp(underProbability * densityBase(true)
                        * SiteEditorPrefs.density(landmark.under().ordinal(), true), 0.0F, 1.0F);
                if (hashTint(seed, 520) <= underProbability) {
                    float fx = 0.10F + 0.80F * hashTint(seed, 521);
                    float fz = 0.10F + 0.80F * hashTint(seed, 522);
                    int variant = (int) (hashTint(seed, 523) * 8.0F);
                    int uLeaf = landmark.leaf();
                    int uAccent = landmark.accent();
                    if (underWater) {
                        int water = cellRgb & 0xFFFFFF;
                        uLeaf = BiomePalette.scale(BiomePalette.lerp(uLeaf, water, 0.40F), 0.92F);
                        uAccent = BiomePalette.scale(BiomePalette.lerp(uAccent, water, 0.40F), 0.92F);
                    }
                    out.add(new PropInstance(landmark.under(), variant, uLeaf, uAccent,
                            fx, fz, underWater, true));
                }
            }
        }
    }

    /** 水下画的地物（要沉到水面以下 + 按水色压暗）：睡莲、浮冰是浮在水面上的，不算。 */
    static boolean isUnderwaterStyle(LandmarkStyle style) {
        return style == LandmarkStyle.CORAL || style == LandmarkStyle.SEA_GRASS;
    }

    private void ensurePropCapacity(int want) {
        if (want <= propCapacity) return;
        int cap = Math.max(256, propCapacity);
        while (cap < want) cap *= 2;
        propColumn = Arrays.copyOf(propColumn, cap);
        propX = Arrays.copyOf(propX, cap);
        propY = Arrays.copyOf(propY, cap);
        propZ = Arrays.copyOf(propZ, cap);
        propUnit = Arrays.copyOf(propUnit, cap);
        propShadow = Arrays.copyOf(propShadow, cap);
        propSubmerged = Arrays.copyOf(propSubmerged, cap);
        propModel = Arrays.copyOf(propModel, cap);
        propMeshRef = Arrays.copyOf(propMeshRef, cap);
        propBucket = Arrays.copyOf(propBucket, cap);
        propSorted = Arrays.copyOf(propSorted, cap);
        propCapacity = cap;
    }

    private int depthBucket(float px, float py) {
        float depth = r[6] * px + r[7] * py;
        return Mth.clamp((int) ((depth + 1.8F) * (BUCKETS / 3.6F)), 0, BUCKETS - 1);
    }

    /** 雪地里不要这些「地面覆盖物」：白色草、花、枯枝、石块看起来都像白色杂物。 */
    static boolean isSnowyGroundCover(LandmarkStyle style) {
        return style == LandmarkStyle.GRASS || style == LandmarkStyle.FLOWERS
                || style == LandmarkStyle.SUNFLOWERS || style == LandmarkStyle.DEAD_BUSH
                || style == LandmarkStyle.ROCK;
    }

    /**
     * 记录一个地物实例；深度用实例自己的位置，而不是它所在柱子的中心。
     * {@code minBucket} 用来把水面地物压到自己柱顶之后（否则会被半透明水面盖暗）。
     */
    private void addProp(int column, float px, float py, float top, float unit,
                         SiteLandmarkModels.Model model, float shadow, boolean submerged,
                         int minBucket, SitePropMeshes.Ref meshRef) {
        ensurePropCapacity(propCount + 1);
        int e = propCount++;
        propColumn[e] = column;
        propX[e] = px;
        propY[e] = py;
        propZ[e] = top;
        propUnit[e] = unit;
        propShadow[e] = shadow;
        propModel[e] = model;
        propMeshRef[e] = meshRef;
        propSubmerged[e] = submerged;
        int bucket = depthBucket(px, py);
        propBucket[e] = Math.max(bucket, minBucket);
    }

    /**
     * 按深度桶给地物实例排序（计数排序，桶和柱子共用）。
     * 同桶内再按实例自己的精确地面深度排一次：地物被抬到自己柱子的桶之后，
     * 同柱几个实例的相对前后仍然保留，不会因为同桶而按插入顺序乱掉。
     */
    private void sortProps() {
        if (propCount == 0) return;
        Arrays.fill(counts, 0);
        for (int e = 0; e < propCount; e++) counts[propBucket[e]]++;
        int sum = 0;
        for (int b = 0; b < BUCKETS; b++) {
            write[b] = sum;
            sum += counts[b];
        }
        for (int e = 0; e < propCount; e++) propSorted[write[propBucket[e]]++] = e;
        int start = 0;
        for (int b = 0; b < BUCKETS; b++) {
            int end = start + counts[b];
            for (int i = start + 1; i < end; i++) {
                int idx = propSorted[i];
                float key = propDepth(idx);
                int j = i - 1;
                while (j >= start && propDepth(propSorted[j]) > key) {
                    propSorted[j + 1] = propSorted[j];
                    j--;
                }
                propSorted[j + 1] = idx;
            }
            start = end;
        }
    }

    private float propDepth(int e) {
        return r[6] * propX[e] + r[7] * propY[e];
    }

    /**
     * 画一个地物实例（阴影 + 模型）。
     *
     * <p>沉水地物（珊瑚、海草）<b>完全沉底、不画 3D</b> —— 沉在水下的几何会被水面
     * 顶面的深度写入整片挡掉，画了也白画；观感全部由图块上的礁盘贴片负责
     * （见 topFace / collectProps）。
     */
    private int drawProp(VertexConsumer c, float ox, float oy, float s, int e,
                         float globalAlpha) {
        int column = propColumn[e];
        // fade 路径烘满 alpha（淡入由 shader 按出生时刻算，烘进去会跟 shader 叠一遍变哑火）
        int alpha = (int) ((bakeRecordBorn ? 255 : colAlpha[column]) * globalAlpha);
        if (alpha <= 8) return 0;
        float unit = propUnit[e];
        float px = propX[e];
        float py = propY[e];
        float z;
        if (bakePropRelative) {
            // fade 路径：形状相对基座发射（z 全为偏移，从 0 起算），基座（最终高度）
            // 载入 UV0.y —— GPU 的生长只抬基座，树以完整尺寸上升、不被压扁
            //（观感与旧路径「地物跟着柱顶完整尺寸上升」一致）
            z = 0.0F;
            bakeUVY = colFullHeight[column];
        } else {
            // fallback tile 烘焙 / 立即模式：propZ 已含 grow·heightScale（旧路径几何就是这么烘的）
            z = propZ[e];
            bakeUVY = 0.0F;
        }
        SiteLandmarkModels.Model model = propModel[e];
        if (model == null) return 0;
        int quads = 0;
        // 地物阴影已经整体去掉（作者 2026-11-26：效果不明显、还一直在闪/串层）。
        // propShadow 的数值还留在实例里（addProp 的入参），只是没人再拿它画东西了。
        // 屏幕尺寸估算：横向像素 = 模板跨度 × (方块→模型→像素)，竖向另算，取大的
        float pxPerBlock = unit * s * renderWidth;
        float extent = Math.max(model.footprintX(),
                Math.max(model.footprintY(), model.heightBlocks()));
        float screenPx = extent * pxPerBlock;
        // 沉水地物（珊瑚/海草）完全沉底：不画 3D（沉在水下的几何会被水面顶面的
        // 深度写入整片挡掉，画了也白画）—— 观感全部由图块上的礁盘贴片负责
        if (propSubmerged[e]) return 0;
        // 以前这里按「整棵投影后落在面板外」剔除实例。那个判据同时依赖视角和屏幕原点，
        // 而几何现在是模型空间烘焙（视角变化不重建），判据一变就会让缓存内容跟着视角变 ——
        // 实测被剔掉的实例只有十几个，省不下什么，直接去掉。
        // 色片档只按「真的小到看不出形状」判，不随「画面在不在动」变：
        // 大沙盘的树只有 6~11 px，按屏幕尺寸一刀切会把整棵树压成贴在柱顶的水平色片 ——
        // 视角一压低就看不见、俯视又出现（2026-11-26 作者报「某些角度树全没了」）。
        // 结构地物（树/蘑菇/仙人掌）用很严的 3 px；贴地小草花不设色片档（见上面那行注释）。
        // 色片档已删（2026-11-28 作者拍板）：原「<3px 画水平薄片」的校准与实际换算失配 ——
        // 精读默认缩放下树的屏幕尺寸正好 2.6~4px，大部分树/蘑菇天然落进色片档，
        // 水平薄片在任何角度都像纸片。现在结构地物永远画分层近似盒（一棵树十几个四边形）。
        if (model.structure()) {
            if (propLod && screenPx < PROP_PROXY_PX) {
                // 性能模式的中档：几到十几像素画分层粗模（按 NBT 的层切，见
                // SiteLandmarkModels.decimate，十来个四边形）
                quads += emitModel(c, ox, oy, s, px, py, z, unit, model.lod(), alpha);
                return quads;
            }
            if (propLod) {
                // 完整面片模式（PROP_LOD_ENABLED=true）：村庄同一条链的贴图面 + AO，
                // 一棵树两三百个四边形 —— 只给放大对比用，盒子模板兜底
                SitePropMeshes.Ref meshRef = propMeshRef[e];
                SurfaceMesh mesh = meshRef == null ? null : meshRef.mesh();
                if (mesh != null && mesh.count > 0) {
                    quads += drawPropMesh(c, ox, oy, s, px, py, z, unit,
                            model.heightBlocks(), meshRef, mesh, alpha);
                } else {
                    quads += emitModel(c, ox, oy, s, px, py, z, unit, model, alpha);
                }
                return quads;
            }
            // 默认：分层近似盒 —— 按 NBT 的层切、每层一个外包围盒子，
            // 轮廓贴近原版剪影，一棵树十几个四边形（作者定的方案：不整棵渲染面片）
            propBoxes++;
            quads += emitModel(c, ox, oy, s, px, py, z, unit, model.lod(), alpha);
            return quads;
        }
        // 贴地小地物（草花/海草/睡莲/珊瑚碎）：<b>永远画完整模型</b>。
        //
        // 2026-11-26 作者要求：不要因为「屏幕上小」或「画面在动」就把它们压成色片 ——
        // 草花压成一片在精读里看得很明显。拖动的流畅度改用「补边」来换
        // （见 {@link #updatePatchBlocks}：几何冻结 + 矩阵平移，新进的列做成独立小 VBO），
        // 不再靠减细节。
        if (propLod && screenPx < PROP_PROXY_PX) {
            quads += emitModel(c, ox, oy, s, px, py, z, unit, model.lod(), alpha);
            return quads;
        }
        quads += emitModel(c, ox, oy, s, px, py, z, unit, model, alpha);
        return quads;
    }
        /**
     * 画一个地物的<b>真实面片</b>（{@link SurfaceMesh}）：村庄面片同一条链，多三件事 ——
     * ① 深度偏移（沉到水下的珊瑚要抬回水面之前，否则整簇被柱顶拒掉，见 {@link #drawProp}）；
     * ② 水下压色（按面高度往水色里混，根部糊、梢头清，和盒子那条路一个观感）；
     * ③ 不转朝向（盒子模板也不转，变体差异靠 NBT 本身）。
     *
     * <p>颜色里已经带了明暗和墙角遮蔽（建面片时算好的），这里不再乘视图光照；
     * 背面剔除、亚像素剔除、从远到近提交和 {@link #drawVillageMesh} 一模一样
     * （共用同一组暂存数组：两处绝不同帧交叠，顺序提交是安全的）。
     *
     * @param k      一格方块 = 多少模型单位（unit × scaleOf，和盒子模板同一个值）
     * @param hRef   模型总高（模型单位，盒子模板的 heightBlocks）：水下压色的渐变基准
     */
    private int drawPropMesh(VertexConsumer c, float ox, float oy, float s,
                             float mx, float my, float baseZ, float unit,
                             float hRef, SitePropMeshes.Ref ref, SurfaceMesh mesh, int alpha) {
        if (alpha <= 4) return 0;
        int n = mesh.count;
        ensureVillageCapacity(n);
        float r0 = r[0];
        float r1 = r[1];
        float r2 = r[2];
        float r3 = r[3];
        float r4 = r[4];
        float r5 = r[5];
        float r6 = r[6];
        float r7 = r[7];
        float r8 = r[8];
        float w = renderWidth;
        float k = unit * ref.scale();
        float halfX = ref.sizeX() * 0.5F;
        float halfZ = ref.sizeZ() * 0.5F;
        float minDepth = Float.MAX_VALUE;
        float maxDepth = -Float.MAX_VALUE;
        int kept = 0;
        for (int i = 0; i < n; i++) {
            float lnx = mesh.normal[i * 3];
            float upn = mesh.normal[i * 3 + 1];
            float lnz = mesh.normal[i * 3 + 2];
            // 背面剔除：法线背着相机（深度行指向观察者）
            if (mesh.cull[i] != 0 && lnx * r6 + lnz * r7 + upn * r8 <= 0.0F) continue;
            int at = i * 12;
            int sc = kept * 8;
            float bx0 = Float.MAX_VALUE;
            float bx1 = -Float.MAX_VALUE;
            float by0 = Float.MAX_VALUE;
            float by1 = -Float.MAX_VALUE;
            float sumX = 0.0F;
            float sumY = 0.0F;
            float sumZ = 0.0F;
            for (int v = 0; v < 4; v++) {
                float lx = (mesh.pos[at + v * 3] - halfX) * k;
                float lz = (mesh.pos[at + v * 3 + 2] - halfZ) * k;
                float ly = mesh.pos[at + v * 3 + 1] * k;
                float px = mx + lx;
                float py = my + lz;
                float pz = baseZ + ly;
                sumX += (px + shiftX) * w;
                sumY += (py + shiftY) * w;
                sumZ += pz;
                float sx = ox + s * (r0 * (px + shiftX) * w + r1 * (py + shiftY) * w + r2 * pz);
                float sy = oy + s * (r3 * (px + shiftX) * w + r4 * (py + shiftY) * w + r5 * pz);
                vmeshScreen[sc + v * 2] = sx;
                vmeshScreen[sc + v * 2 + 1] = sy;
                if (sx < bx0) bx0 = sx;
                if (sx > bx1) bx1 = sx;
                if (sy < by0) by0 = sy;
                if (sy > by1) by1 = sy;
            }
            if ((bx1 - bx0) * (by1 - by0) < PROP_MESH_MIN_PX) continue;
            float depth = r6 * (sumX * 0.25F) + r7 * (sumY * 0.25F) + r8 * (sumZ * 0.25F);
            vmeshDepth[kept] = depth;
            vmeshSrc[kept] = i;
            if (depth < minDepth) minDepth = depth;
            if (depth > maxDepth) maxDepth = depth;
            kept++;
        }
        if (kept == 0) return 0;

        // 从远到近（深度小的先画）：计数排序，1024 个桶，桶内保持原顺序
        float span = Math.max(1.0E-5F, maxDepth - minDepth);
        java.util.Arrays.fill(vmeshCounts, 0);
        for (int q = 0; q < kept; q++) {
            int bucket = (int) ((vmeshDepth[q] - minDepth) / span * (VMESH_BUCKETS - 1));
            vmeshCounts[bucket]++;
        }
        int sum = 0;
        for (int b = 0; b < VMESH_BUCKETS; b++) {
            vmeshWrite[b] = sum;
            sum += vmeshCounts[b];
        }
        for (int q = 0; q < kept; q++) {
            int bucket = (int) ((vmeshDepth[q] - minDepth) / span * (VMESH_BUCKETS - 1));
            vmeshOrder[vmeshWrite[bucket]++] = q;
        }

        for (int q = 0; q < kept; q++) {
            int slot = vmeshOrder[q];
            int sc = slot * 8;
            int at = vmeshSrc[slot] * 4;
            float z = guiDepth(GPU_DEPTH ? vmeshDepth[slot]
                    : vmeshDepth[slot] / Math.max(1.0E-6F, w));
            for (int v = 0; v < 4; v++) {
                int rgb = mesh.color[at + v] & 0xFFFFFF;
                // 直接写屏幕坐标：这条路径<b>不进几何缓存</b>（地物面片在 PROP_LOD 打开时才有，
                // 默认关闭），所以走 FastVertex 而不是 emit（emit 的入参是模型空间坐标）
                FastVertex.put(c, vmeshScreen[sc + v * 2], vmeshScreen[sc + v * 2 + 1], z,
                        (alpha << 24) | rgb);
            }
        }
        return kept;
    }

    /** 精读一格（16×16）里该摆多少个：树 1～2 棵，草花 4～5 簇。 */
    static int detailCount(LandmarkStyle style) {
        return switch (style) {
            case GRASS -> 6;
            case FLOWERS, SUNFLOWERS -> 4;
            case BAMBOO, LILY -> 3;
            case CORAL -> 2;
            case SEA_GRASS -> 3;
            case OAK, BIRCH, SPRUCE, SNOWY_SPRUCE, CHERRY, SWAMP, DARK_FOREST,
                    CACTUS, DEAD_BUSH -> 2;
            case JUNGLE, MUSHROOM, ACACIA, ICE_SPIKE, ROCK, SNOW_MOUND, HOODOO,
                    ICE_FLOE -> 1;
        };
    }

    /**
     * 小地物（花草/珊瑚/浮冰）相对大树的比例放大。大树本身已经按柱数放到了恒定屏显尺寸，
     * 这里只要把「比树矮很多」的小东西拉到大约 6～8 像素即可：花草约 1.8～2 倍树的比例，
     * 珊瑚/浮冰更矮一些。倍数不能给太大，否则花草会长得和树一样高。
     */
    static float propScale(LandmarkStyle style, boolean detail) {
        if (detail) {
            return switch (style) {
                case FLOWERS, SUNFLOWERS, DEAD_BUSH -> 2.6F;
                case GRASS -> 4.2F;
                case LILY -> 2.2F;
                case CORAL -> 1.5F;
                case SEA_GRASS -> 1.5F;
                case ICE_SPIKE -> 1.2F;
                case ICE_FLOE, SNOW_MOUND, ROCK -> 1.3F;
                default -> 1.0F;
            };
        }
        return switch (style) {
            case FLOWERS, SUNFLOWERS, DEAD_BUSH -> 1.8F;
            case GRASS -> 3.2F;
            case LILY -> 1.7F;
            case CORAL -> 1.35F;
            case SEA_GRASS -> 1.3F;
            case ICE_SPIKE -> 1.4F;
            case ICE_FLOE, SNOW_MOUND, ROCK -> 1.2F;
            default -> 1.0F;
        };
    }

        /** 记一张贴地的半透明平面片；关闭 GPU 深度时就地画（老渲染靠顺序，挪到最后会反过来）。 */
    private void flatOverlay(VertexConsumer c, float ox, float oy, float s,
                             float x0, float x1, float y0, float y1, float z, int argb) {
        if (!GPU_DEPTH) {
            quadFlat(c, ox, oy, s, x0, x1, y0, y1, z, argb);
            return;
        }
        int i = ensureOverlay();
        int at = i * 6;
        ovKind[i] = OV_FLAT;
        ovValue[at] = x0;
        ovValue[at + 1] = x1;
        ovValue[at + 2] = y0;
        ovValue[at + 3] = y1;
        ovValue[at + 4] = z;
        ovColor[i] = argb;
    }

    /**
     * 水面薄膜：珊瑚/海草沉到水面以下之后，还要有一层水色<b>盖在它们身上</b>，
     * 才像「隔着水看」而不是「贴在水面上的一张图」。
     *
     * <p>它按覆盖层排在所有不透明几何之后画，所以必须自带深度偏移（{@code bias}）：
     * 珊瑚自己被抬到了水面之前，不抬这一层的话 LEQUAL 会把它整片拒掉。
     */
    private int ensureOverlay() {
        if ((ovCount + 1) * 6 > ovValue.length) {
            int cap = Math.max(64, ovKind.length);
            while (cap <= ovCount) cap *= 2;
            int[] kind = new int[cap];
            float[] value = new float[cap * 6];
            int[] color = new int[cap];
            System.arraycopy(ovKind, 0, kind, 0, ovCount);
            System.arraycopy(ovValue, 0, value, 0, ovCount * 6);
            System.arraycopy(ovColor, 0, color, 0, ovCount);
            ovKind = kind;
            ovValue = value;
            ovColor = color;
        }
        return ovCount++;
    }

    /**
     * 把所有排队中的覆盖层一次性画完（在不透明几何之后、合批之前）。
     *
     * <p>现在只剩<b>平面类</b>：群系高亮、水面薄膜。它们都贴在柱顶面上、带正确的深度，
     * 所以照常测深度 —— 被前面的山挡住就该看不见。
     *
     * <p>地物阴影和村庄接触阴影（原来走 pass=1 那批自定义 RenderType）已经整体删除
     * （作者 2026-11-26：方片阴影效果不明显，还反复出「浮在地物上面 / 闪 / 串层」的 Bug）。
     */
    private int replayOverlays(VertexConsumer c, float ox, float oy, float s) {
        int n = ovCount;
        for (int i = 0; i < n; i++) {
            int at = i * 6;
            quadFlat(c, ox, oy, s, ovValue[at], ovValue[at + 1], ovValue[at + 2],
                    ovValue[at + 3], ovValue[at + 4], ovColor[i]);
        }
        // 这里不清 ovCount：命中缓存的帧主循环不跑，高亮/薄膜只有靠「重放上一帧记的」。
        // 归零由重算帧开头做（见 render 里 geomHit 的 else 分支）。
        return n;
    }

    /**
     * 大沙盘地物图标的基准：<b>一棵 5 格宽的树占图宽的多少</b>。
     *
     * <p>取 {@code 1.25/128}：128 柱年代一棵树正好占 1.25 根柱子 —— 那套观感是作者认可的基准。
     *
     * <p>为什么用「图宽的比例」而不是「几根柱子」：柱子数 / 覆盖半径一变，同一个「1.25 根柱子」
     * 在屏幕上的大小就跟着变。老公式为了补偿这一点，让图标柱子数随柱数涨（{@code iconCols}），
     * 结果 64 柱的史诗沙盘又落回 1.25 根（= 屏显放大一倍），只好再乘 0.5 拉回来 ——
     * 于是「原版 ±2000 和兼容 ±8000 的地物大小不一样」（作者 2026-11-26 反馈）。
     * 改成占图宽的比例之后，任何半径、任何柱数、任何缩放，地物在图上的相对大小都一致。
     */
    private static final float SANDBOX_ICON_FRACTION = 1.25F / 128.0F;
    /**
     * 史诗地形的大沙盘上再放大一档。
     *
     * <p>那张图 4 倍宽、一根柱子盖 167 格方块，同样的屏显尺寸落在图上更零碎（作者：「地物太小了」）。
     * 不能无限放大：竖向是压扁的，图标太高会跟山抢戏，1.5 倍是「看得出是树/房子」又不像塔的位置。
     */
    private static final float EPIC_ICON_BOOST = 1.5F;

    /**
     * 侧壁台阶低于这么多<b>像素</b>时只画一段（草皮/泥土的色界看不出来）。
     * {@code -Dyardsite.wallseg.px=0} 关掉这个 LOD（回到永远两段）。
     */
    private static final float WALL_SEG_MIN_PX =
            Float.parseFloat(System.getProperty("yardsite.wallseg.px", "3.0"));

    /** 这张图的地物图标占图宽的比例（史诗沙盘放大一档，见 {@link #EPIC_ICON_BOOST}）。 */
    private static float sandboxIconFraction(SiteField field) {
        return field.reliefSpan() > 1.0F
                ? SANDBOX_ICON_FRACTION * EPIC_ICON_BOOST
                : SANDBOX_ICON_FRACTION;
    }

    /**
     * 模板尺寸：地物模型以「一个方块 = 1」为单位描述，这里给出这一格方块对应的模型单位。
     *
     * <p>大沙盘当图标：一棵 5 格宽的树恒定占图宽的 {@link #SANDBOX_ICON_FRACTION}（史诗沙盘 ×
     * {@link #EPIC_ICON_BOOST}），与柱数、覆盖半径、缩放都无关 —— 大沙盘/精读之间、原版/史诗之间
     * 的相对大小因此一致。
     *
     * <p>精读则接近真实比例并略放大（2.1×），放大后才看得到树冠层次。
     */
    private static float blockUnit(SiteField field) {
        if (field.detailView()) {
            return 2.0F / ((field.fine() - 1) * (float) field.step()) * 2.1F;
        }
        // 图宽 = 2 个模型单位；5 格宽的树占 fraction 个图宽
        return 2.0F * sandboxIconFraction(field) / 5.0F;
    }

        private int emitModel(VertexConsumer c, float ox, float oy, float s,
                          float px, float py, float z, float unit,
                          SiteLandmarkModels.Model model, int alpha) {
        SiteLandmarkModels.Part[] parts = model.parts();
        // 提交顺序不再按视角排（原来是为了「没有深度测试时靠后画的盖住前面的」）。
        // 现在每个面都带正确的投影深度、GPU 用 LEQUAL 逐像素判前后，顺序只影响批处理，
        // 而按视角排会让几何内容和相机绑定 —— 那就不能只换矩阵了。这里用原顺序。
        int quads = 0;
        for (int idx = 0; idx < parts.length; idx++) {
            SiteLandmarkModels.Part part = parts[idx];
            quads += box(c, ox, oy, s, px + part.x() * unit, py + part.y() * unit,
                    z + part.z() * unit, part.hx() * unit, part.hy() * unit,
                    part.h() * unit, part.top(), part.side(), alpha);
        }
        return quads;
    }
    private Landmark landmarkAt(SiteField field, int index, boolean wet) {
        int n = field.biomes().size();
        // 调色板是跟着采样往外长的：首帧只有几个群系，缓存数组要跟着扩（老条目原样保留）
        Landmark[] cache = landmarkCaches.get(field);
        if (cache == null || cache.length < n * 2) {
            Landmark[] grown = new Landmark[n * 2];
            if (cache != null) {
                System.arraycopy(cache, 0, grown, 0, cache.length);
            }
            landmarkCaches.put(field, grown);
            cache = grown;
        }
        int slot = index * 2 + (wet ? 1 : 0);
        Landmark cached = cache[slot];
        if (cached == null) {
            BiomeInfo info = field.biomes().get(index);
            cached = wet ? waterLandmarkFor(info) : landmarkFor(info);
            if (cached == null) cached = NO_LANDMARK;
            cache[slot] = cached;
        }
        return cached == NO_LANDMARK ? null : cached;
    }

    private static Landmark land(LandmarkStyle style, int leaf, int accent, int count,
                                 float density, LandmarkStyle under, float underDensity) {
        return new Landmark(style, leaf, accent, count, density, under, underDensity);
    }

    private static Landmark water(LandmarkStyle style, int leaf, int accent, int count,
                                  float density) {
        return new Landmark(style, leaf, accent, count, density, null, 0.0F);
    }

    /**
     * 原版群系 → 地标小模型；水面的珊瑚/睡莲/浮冰在 {@link #waterLandmarkFor}。
     * 密度是「每根柱子出现地标的概率」，count 是出现时摆几个；精读/大柱数再摊薄。
     */
    static Landmark landmarkFor(BiomeInfo info) {
        String path = info.id().getPath();
        if (path.contains("caves") || path.equals("deep_dark")) return null;
        if (!info.id().getNamespace().equals("minecraft")) {
            return fallbackLandmark(info, path);
        }
        switch (path) {
            case "cherry_grove":
                return land(LandmarkStyle.CHERRY, 0xE895BF, 0xE87AA8, 2, 0.070F,
                        LandmarkStyle.FLOWERS, 0.09F);
            case "jungle":
                return land(LandmarkStyle.JUNGLE, 0x2E6B3A, 0x4F8F4A, 1, 0.045F,
                        LandmarkStyle.GRASS, 0.12F);
            case "sparse_jungle":
                return land(LandmarkStyle.JUNGLE, 0x2E6B3A, 0x4F8F4A, 1, 0.025F,
                        LandmarkStyle.GRASS, 0.07F);
            case "bamboo_jungle":
                return land(LandmarkStyle.BAMBOO, 0x7FAE4A, 0x9FD06A, 2, 0.045F,
                        LandmarkStyle.GRASS, 0.09F);
            case "dark_forest":
                return land(LandmarkStyle.DARK_FOREST, 0x1E3A24, 0x2E5A34, 3, 0.060F,
                        LandmarkStyle.GRASS, 0.10F);
            case "birch_forest":
            case "old_growth_birch_forest":
                return land(LandmarkStyle.BIRCH, 0x6FAE4A, 0x8FCB68, 2, 0.060F,
                        LandmarkStyle.GRASS, 0.11F);
            case "taiga":
            case "old_growth_pine_taiga":
            case "old_growth_spruce_taiga":
            case "grove":
            case "snowy_slopes":
                return land(LandmarkStyle.SPRUCE, 0x1F4D2E, 0x2E6B3A, 2, 0.060F,
                        LandmarkStyle.GRASS, 0.11F);
            case "snowy_taiga":
                return land(LandmarkStyle.SNOWY_SPRUCE, 0x1F4D2E, 0xE8F2F4, 2, 0.050F,
                        LandmarkStyle.SNOW_MOUND, 0.07F);
            case "snowy_plains":
                return land(LandmarkStyle.SNOW_MOUND, 0xE7F0F5, 0xFFFFFF, 2, 0.030F,
                        LandmarkStyle.GRASS, 0.06F);
            case "ice_spikes":
                return land(LandmarkStyle.ICE_SPIKE, 0xEAF6FF, 0x9EC8E8, 2, 0.030F,
                        null, 0.0F);
            case "desert":
                return land(LandmarkStyle.CACTUS, 0x3E7A3A, 0xE8C84A, 2, 0.030F,
                        LandmarkStyle.DEAD_BUSH, 0.03F);
            case "badlands":
            case "wooded_badlands":
                return land(LandmarkStyle.DEAD_BUSH, 0x8A6A3A, 0xB89A5A, 2, 0.025F,
                        LandmarkStyle.ROCK, 0.03F);
            case "eroded_badlands":
                return land(LandmarkStyle.HOODOO, 0xC87A4A, 0xE0B080, 2, 0.030F,
                        LandmarkStyle.DEAD_BUSH, 0.04F);
            case "savanna":
            case "savanna_plateau":
            case "windswept_savanna":
                return land(LandmarkStyle.ACACIA, 0x8A9A3A, 0xA8B84A, 1, 0.035F,
                        LandmarkStyle.GRASS, 0.08F);
            case "swamp":
            case "mangrove_swamp":
                return land(LandmarkStyle.SWAMP, 0x2F4F2F, 0x4F7A4A, 2, 0.040F,
                        LandmarkStyle.GRASS, 0.08F);
            case "mushroom_fields":
                return land(LandmarkStyle.MUSHROOM, 0xC85A48, 0xFFF6E8, 2, 0.040F,
                        null, 0.0F);
            case "sunflower_plains":
                return land(LandmarkStyle.SUNFLOWERS, 0xE8C84A, 0x8A5A2A, 3, 0.045F,
                        LandmarkStyle.GRASS, 0.05F);
            case "flower_forest":
            case "meadow":
                return land(LandmarkStyle.FLOWERS, 0xE06A9A, 0xE8C84A, 3, 0.050F,
                        LandmarkStyle.GRASS, 0.06F);
            case "plains":
                return land(LandmarkStyle.GRASS, 0x4C8B4F, 0xE8C84A, 4, 0.075F,
                        LandmarkStyle.FLOWERS, 0.07F);
            case "flowering_forest":
                return land(LandmarkStyle.OAK, 0x3E7A32, 0x5A9A44, 2, 0.090F,
                        LandmarkStyle.FLOWERS, 0.12F);
            case "forest":
            case "windswept_forest":
                return land(LandmarkStyle.OAK, 0x3E7A32, 0x5A9A44, 2, 0.090F,
                        LandmarkStyle.GRASS, 0.12F);
            case "stony_shore":
            case "stony_peaks":
            case "windswept_hills":
            case "windswept_gravelly_hills":
                return land(LandmarkStyle.ROCK, 0x9A9A94, 0x76766E, 2, 0.030F,
                        LandmarkStyle.GRASS, 0.03F);
            case "beach":
            case "snowy_beach":
                return null;
            default:
                return fallbackLandmark(info, path);
        }
    }

    /**
     * 水面下的群系细节：温水海洋是「珊瑚 + 海草」，普通/冷水海洋是成片的海草/海带，
     * 沼泽是睡莲，冻洋是浮冰。这些都是<b>水下</b>的地物（见 {@code isUnderwaterStyle}），
     * 只有睡莲和浮冰浮在水面上。
     */
    static Landmark waterLandmarkFor(BiomeInfo info) {
        String path = info.id().getPath();
        int seagrass = BiomePalette.lerp(0x3E8F62, info.rgb() & 0xFFFFFF, 0.35F);
        if (path.contains("warm") || path.contains("lukewarm") || path.contains("coral")
                || path.contains("reef")) {
            // 珊瑚礁：珊瑚是主角，海草是林下的那一层
            return land(LandmarkStyle.CORAL, 0xE06A8A, 0x6AE0C8, 3, 0.11F,
                    LandmarkStyle.SEA_GRASS, 0.16F);
        }
        if (path.equals("swamp") || path.equals("mangrove_swamp")) {
            return water(LandmarkStyle.LILY, 0x4F8F4A, 0xFFDDEB, 2, 0.09F);
        }
        if (path.contains("frozen") || path.contains("ice")) {
            return water(LandmarkStyle.ICE_FLOE, 0xEAF6FF, 0xBFD8E8, 2, 0.05F);
        }
        if (path.contains("ocean") || path.contains("sea")) {
            // 普通/冷水海洋：贴海底的一层海草，稀疏一点（每格 1 簇）
            return water(LandmarkStyle.SEA_GRASS, seagrass, 0x9AD08A, 2, 0.05F);
        }
        return null;
    }

    /**
     * 模组群系（Terralith 等）和没列到的原版群系：按名字/地物画像兜底，
     * 至少给一个能辨认的植被标识，不然大沙盘会整片空掉。
     */
    private static Landmark fallbackLandmark(BiomeInfo info, String path) {
        int base = info.rgb() & 0xFFFFFF;
        boolean woody = path.contains("cherry") || path.contains("sakura") || path.contains("bamboo")
                || path.contains("jungle") || path.contains("forest") || path.contains("wood")
                || path.contains("grove") || path.contains("taiga") || path.contains("swamp")
                || path.contains("marsh") || path.contains("tree") || path.contains("rainforest")
                || path.contains("boreal") || path.contains("pine") || path.contains("spruce")
                || path.contains("fir");
        boolean flowery = path.contains("flower") || path.contains("bloom") || path.contains("blossom")
                || path.contains("meadow") || path.contains("field") || path.contains("lavender")
                || path.contains("floral") || path.contains("lush");
        // Terralith 这类模组群系：石头/沙地/火山等荒芜地形不要按「有草 feature」给它长草。
        // 名字里带这些词的，只给石块 + 枯枝，不再铺草。
        boolean barren = path.contains("stone") || path.contains("rock") || path.contains("peak")
                || path.contains("cliff") || path.contains("crag") || path.contains("badland")
                || path.contains("mesa") || path.contains("dune") || path.contains("desert")
                || path.contains("ash") || path.contains("scorch") || path.contains("barren")
                || path.contains("volcan") || path.contains("basalt") || path.contains("gravel")
                || path.contains("caldera") || path.contains("wasteland") || path.contains("salt");
        if (barren && !woody && !flowery) {
            return land(LandmarkStyle.ROCK, 0x9A9A94, 0x76766E, 1, 0.025F,
                    LandmarkStyle.DEAD_BUSH, 0.03F);
        }
        if (woody) {
            LandmarkStyle style;
            if (path.contains("cherry") || path.contains("sakura") || path.contains("blossom")) {
                style = LandmarkStyle.CHERRY;
            } else if (path.contains("bamboo")) {
                style = LandmarkStyle.BAMBOO;
            } else if (path.contains("jungle") || path.contains("rainforest")) {
                style = LandmarkStyle.JUNGLE;
            } else if (path.contains("taiga") || path.contains("pine") || path.contains("spruce")
                    || path.contains("fir") || path.contains("boreal")) {
                style = LandmarkStyle.SPRUCE;
            } else if (path.contains("savanna")) {
                style = LandmarkStyle.ACACIA;
            } else if (path.contains("swamp") || path.contains("marsh") || path.contains("mangrove")) {
                style = LandmarkStyle.SWAMP;
            } else {
                style = LandmarkStyle.OAK;
            }
            int leaf = BiomePalette.lerp(defaultLeaf(style), base, 0.28F);
            int accent = style == LandmarkStyle.CHERRY ? 0xE87AA8 : shadeRgb(leaf, 1.18F);
            return land(style, leaf, accent, style == LandmarkStyle.JUNGLE ? 1 : 2, 0.040F,
                    LandmarkStyle.GRASS, 0.08F);
        }
        FeatureProfile features = info.features();
        if (flowery || (features != null && features.flowers() > 0)) {
            int leaf = BiomePalette.lerp(0x4C8B4F, base, 0.25F);
            int accent = BiomePalette.lerp(0xE8C84A, base, 0.30F);
            return land(LandmarkStyle.FLOWERS, leaf, accent,
                    features == null ? 3 : Math.min(4, Math.max(2, features.flowers())), 0.045F,
                    LandmarkStyle.GRASS, 0.05F);
        }
        if (features != null && (features.trees() > 0 || features.grass() > 0)) {
            // 没有植被的群系 map color 多是灰/棕；绿色通道不占优就不硬塞草
            int r = (base >> 16) & 0xFF;
            int g = (base >> 8) & 0xFF;
            boolean greenish = g > r + 4
                    || path.contains("grass") || path.contains("field") || path.contains("prairie");
            if (!greenish) return null;
            if (features.trees() > 0) {
                int leaf = BiomePalette.lerp(0x3E7A32, base, 0.28F);
                return land(LandmarkStyle.OAK, leaf, shadeRgb(leaf, 1.18F),
                        Math.min(3, Math.max(1, features.trees())), 0.040F,
                        LandmarkStyle.GRASS, 0.08F);
            }
            int leaf = BiomePalette.lerp(0x4C8B4F, base, 0.28F);
            return land(LandmarkStyle.GRASS, leaf, 0xE8C84A, 2, 0.035F, null, 0.0F);
        }
        return null;
    }

    private static int defaultLeaf(LandmarkStyle style) {
        return switch (style) {
            case CHERRY -> 0xE895BF;
            case BIRCH -> 0x6FAE4A;
            case DARK_FOREST -> 0x1E3A24;
            case JUNGLE -> 0x2E6B3A;
            case SPRUCE, SNOWY_SPRUCE -> 0x1F4D2E;
            case ACACIA -> 0x8A9A3A;
            case SWAMP -> 0x2F4F2F;
            case BAMBOO -> 0x7FAE4A;
            case CACTUS -> 0x3E7A3A;
            case MUSHROOM -> 0xC85A48;
            case SUNFLOWERS -> 0xE8C84A;
            case DEAD_BUSH -> 0x8A6A3A;
            default -> 0x3E7A32;
        };
    }

    /** 一个群系的地标画像：形态、主/辅色、数量、密度，以及林下填充（可空）。 */
    record Landmark(LandmarkStyle style, int leaf, int accent, int count, float density,
                            LandmarkStyle under, float underDensity) {
    }

    /** 底面薄板（金边已经不要了，画着不好看）。 */
    private void floor(VertexConsumer c, float ox, float oy, float s, float alpha) {
        int plate = shade(PLATE & 0xFFFFFF, 1.0F, (int) (0xF2 * alpha));
        quadFlat(c, ox, oy, s, -1.0F, 1.0F, -1.0F, 1.0F, 0.0F, plate);
    }

    private void quadFlat(VertexConsumer c, float ox, float oy, float s,
                          float x0, float x1, float y0, float y1, float z, int argb) {
        vertex(c, ox, oy, s, x0, y0, z, argb);
        vertex(c, ox, oy, s, x1, y0, z, argb);
        vertex(c, ox, oy, s, x1, y1, z, argb);
        vertex(c, ox, oy, s, x0, y1, z, argb);
    }

    /**
     * 落点处画出建筑真正要占的地块，让玩家看得见这一块放不放得下；一层金面 + 四边立起一点边。
     *
     * <p>没有联动方（独立安装，只选出生点）时不画框：占地尺寸由
     * {@link dev.yard.site.api.SiteLink#plot()} 提供，门廊往 -z 一侧多让出几格，
     * 所以框不是以落点为中心的对称矩形。
     */
    private void footprint(VertexConsumer c, float ox, float oy, float s, SiteField field,
                           int cellX, int cellY, float z, float alpha) {
        SitePlan.Plot plot = SiteText.plot();
        if (plot == null) return;
        int fine = field.fine();
        int centerBlockX = field.centerX() + (int) Math.round((cellX - (fine - 1) / 2.0) * field.step());
        int centerBlockZ = field.centerZ() + (int) Math.round((cellY - (fine - 1) / 2.0) * field.step());
        int x0 = centerBlockX - plot.width() / 2;
        int z0 = centerBlockZ - plot.innerDepth() / 2;
        float px0 = worldX(field, x0);
        float px1 = worldX(field, x0 + plot.width());
        float pz0 = worldZ(field, z0 - plot.porch());
        float pz1 = worldZ(field, z0 + plot.depth() - plot.porch());
        int fill = shade(GOLD & 0xFFFFFF, 1.0F, (int) (0x4C * alpha));
        int lip = shade(GOLD & 0xFFFFFF, 1.0F, (int) (0xB0 * alpha));
        quadFlat(c, ox, oy, s, px0, px1, pz0, pz1, z, fill);
        float height = 0.02F;
        edge(c, ox, oy, s, px0, pz0, px1, pz0, z, height, lip);
        edge(c, ox, oy, s, px1, pz0, px1, pz1, z, height, lip);
        edge(c, ox, oy, s, px1, pz1, px0, pz1, z, height, lip);
        edge(c, ox, oy, s, px0, pz1, px0, pz0, z, height, lip);
    }

    // ── 结构图层 ────────────────────────────────────────────────────────

    private void ensureMarkerCapacity(int n) {
        if (markerRefs.length >= n) return;
        markerRefs = new dev.yard.site.worldgen.SiteStructureMarker[n];
        markerScreenX = new int[n];
        markerScreenY = new int[n];
        markerHitRadius = new int[n];
    }

    /**
     * 大沙盘这一帧最多画几栋村庄屋：默认<b>不设上限</b>（返回 {@link Integer#MAX_VALUE}）。
     *
     * <p>以前是固定 16：图钉和模型一多会糊屏、也拖渲染，所以按离视线焦点近选。现在全画，
     * 免得「大沙盘看不到、进精读才冒出来」。真遇到海量村庄拖帧，用
     * {@code -Dyardsite.village.max=32} 临时压回；设 0 或留空都是不限。
     */
    private static int villageLimit() {
        String raw = System.getProperty("yardsite.village.max");
        if (raw == null) return Integer.MAX_VALUE;
        try {
            int n = Integer.parseInt(raw.trim());
            return n <= 0 ? Integer.MAX_VALUE : n;
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    /**
     * 收集这一帧要画的村庄：算好每栋的位置、尺寸、深度桶，<b>绘制留到合并阶段</b>。
     *
     * <p>村庄以前画在 overlay 层（永远压在柱子上），玩家看到的是「房子浮在所有地形前面」。
     * 现在它和柱子共用一套深度桶（{@code (r6·mx + r7·my)} 映射到 65536 个桶），在合并循环里
     * 按桶插进柱子序列：前面的柱子能挡住房子，房子也能挡住身后的柱子。
     *
     * <p>浮空问题仍靠这三点解决：
     * <ul>
     *   <li>房子的基准落在周围一圈柱子的<b>局部最高柱顶</b>，周围地形不会高过它；</li>
     *   <li>下面补一段石基到<b>局部最低柱顶</b>，坡地上也不会露出悬空的底；</li>
     *   <li>柱顶上再画一块接触阴影。</li>
     * </ul>
     * 中心仍取结构候选的放置点，大小按估算半径微调，是「可能生成的位置」，不是精确包围盒。
     *
     * @return 这一帧要画的村庄数量
     */
    private int collectVillages(SiteField field, float globalAlpha,
                                float ox, float oy, float s, float focusX, float focusZ) {
        villageCount = 0;
        int n = structureMarkers.size();
        ensureMarkerCapacity(n);
        markerCount = 0;
        if (!showStructures || globalAlpha <= 0.03F) return 0;
        int fine = field.fine();
        float half = (fine - 1) * 0.5F;
        // 按「这张图」判断，而不是按界面当前模式：切层过渡时旧沙盘也要按沙盘的规则
        boolean detail = field.detailView();
        int reach = (int) Math.ceil((fine - 1) * field.step() * 0.5) + 64;
        float unit = villageUnit(field);
        int columns = field.columns();
        // 房子大致盖 3×3 根柱子：往周围各看 1 格，找局部最高/最低柱顶
        int span = 1;
        // 不设上限：视野里的村庄全部画出来（大沙盘以前固定「最多 16 栋」，按离视线焦点
        // 近选 —— 于是图外远片区的村庄一直不显示，进精读却冒出来）。要临时压回时用
        // -Dyardsite.village.max=N；0/缺省 = 不限。
        int cap = detail ? Integer.MAX_VALUE : villageLimit();
        // picked 缓冲跨帧复用（渲染线程专用）：collectVillages 每帧都跑，
        // 两笔 new 是白付的分配（数量级随 marker 数走）
        int want = Math.min(cap, n);
        if (villagePick.length < want) {
            villagePick = new int[Math.max(64, want)];
            villagePickDist = new float[villagePick.length];
        }
        int[] picked = villagePick;
        float[] pickedDist = villagePickDist;
        // 本轮的实际上限（缓冲可能比它大，上一帧的更大容量不能撑破 villageLimit）
        int limit = want;
        int pickedCount = 0;
        float worstDist = -1.0F;
        int worstAt = -1;
        for (int i = 0; i < n; i++) {
            dev.yard.site.worldgen.SiteStructureMarker marker = structureMarkers.get(i);
            if (marker.kind() != dev.yard.site.worldgen.SiteStructureMarker.Kind.VILLAGE) continue;
            long dx = marker.x() - (long) field.centerX();
            long dz = marker.z() - (long) field.centerZ();
            if (Math.abs(dx) > reach || Math.abs(dz) > reach) continue;
            float mx = worldX(field, marker.x());
            float my = worldZ(field, marker.z());
            if (mx < -1.1F || mx > 1.1F || my < -1.1F || my > 1.1F) continue;
            float dist = (marker.x() - focusX) * (marker.x() - focusX)
                    + (marker.z() - focusZ) * (marker.z() - focusZ);
            if (pickedCount < limit) {
                picked[pickedCount] = i;
                pickedDist[pickedCount] = dist;
                if (dist > worstDist) {
                    worstDist = dist;
                    worstAt = pickedCount;
                }
                pickedCount++;
            } else if (dist < worstDist) {
                picked[worstAt] = i;
                pickedDist[worstAt] = dist;
                worstDist = -1.0F;
                for (int pI = 0; pI < pickedCount; pI++) {
                    if (pickedDist[pI] > worstDist) {
                        worstDist = pickedDist[pI];
                        worstAt = pI;
                    }
                }
            }
        }
        // 近的先建（画序后面由深度桶决定，这里只影响同名悬停的先后）
        for (int pI = 1; pI < pickedCount; pI++) {
            int idx = picked[pI];
            float key = pickedDist[pI];
            int j = pI - 1;
            while (j >= 0 && pickedDist[j] > key) {
                pickedDist[j + 1] = pickedDist[j];
                picked[j + 1] = picked[j];
                j--;
            }
            pickedDist[j + 1] = key;
            picked[j + 1] = idx;
        }
        int shown = 0;
        for (int pickI = 0; pickI < pickedCount; pickI++) {
            int i = picked[pickI];
            dev.yard.site.worldgen.SiteStructureMarker marker = structureMarkers.get(i);
            long dx = marker.x() - (long) field.centerX();
            long dz = marker.z() - (long) field.centerZ();
            float mx = worldX(field, marker.x());
            float my = worldZ(field, marker.z());
            int cellX = Mth.clamp(Math.round((marker.x() - field.centerX()) / (float) field.step() + half),
                    0, fine - 1);
            int cellY = Mth.clamp(Math.round((marker.z() - field.centerZ()) / (float) field.step() + half),
                    0, fine - 1);
            int column = columnOf(field, cellX, cellY);
            if (tops[column] < 0.0F) continue;
            // 跟着柱子的淡入/圆形边缘一起淡：精读窗口外圈、切层过渡时不留下一个实心村庄
            int alpha = (int) (245.0F * globalAlpha * (colAlpha[column] / 255.0F));
            if (alpha <= 8) continue;

            // 局部最高柱顶：房子落在这里，周围柱子不会高过它，不会被埋到只剩屋顶
            int ci = column % columns;
            int cj = column / columns;
            float localMax = tops[column];
            float localMin = tops[column];
            for (int dj = -span; dj <= span; dj++) {
                int nj = cj + dj;
                if (nj < 0 || nj >= columns) continue;
                for (int di = -span; di <= span; di++) {
                    int ni = ci + di;
                    if (ni < 0 || ni >= columns) continue;
                    float t = tops[ni + nj * columns];
                    if (t < 0.0F) continue;
                    if (t > localMax) localMax = t;
                    if (t < localMin) localMin = t;
                }
            }
            float base = localMax;
            // 一栋房子代替整个村庄：尺寸不再跟村庄包围盒走，只留一点点按体型浮动
            float radiusScale = Mth.clamp(
                    0.95F + (marker.radiusBlocks() - 64.0F) / 220.0F, 0.90F, 1.30F);
            long seed = ((long) marker.x() << 32) ^ marker.z() ^ 0x51A3F00DL;
            // 代表房：优先用解析出来的原版 NBT 模板（按村庄类别随机一栋 + 随机朝向，
            // 同一座村庄永远同一栋），原版文件读不到再退回手工村屋模板
            SiteVillageTemplates.Pick pick = SiteVillageTemplates.pick(villageType(marker), seed);
            int rot = pick == null ? 0 : pick.rot();
            // 编辑模式「结构」页里每栋房子的大小倍数（默认 1）；一个倍率同时作用在
            // 房子、石基、接触阴影和悬停命中半径上，缩小时不会露出悬空的石基
            float sizeMul = SiteEditorPrefs.villageScale(villageType(marker),
                    pick == null ? null : pick.house().name);
            float u = unit * radiusScale * sizeMul;
            SiteLandmarkModels.Model model;
            if (pick == null) {
                int variant = (int) (hashTint(seed, 330) * 4.0F);
                model = SiteLandmarkModels.village(villageType(marker), variant);
            } else {
                model = pick.house().boxes(rot);
            }
            // 面片（落成 D 段那套真实几何）：建好就用它，没有就画地图色盒子
            SurfaceMesh mesh = pick == null ? null : pick.house().mesh;

            VillageDraw v = villageDraw(villageCount);
            v.mx = mx;
            v.my = my;
            // 脚下那块 tile：绘制时用它门控「等块动画演完再出现」
            SiteTileCache vCache = tileCaches.get(field);
            if (vCache != null) {
                int vT = vCache.tileCols();
                v.tileKey = SiteTileCache.key(
                        Math.floorDiv(field.originColumnX() + ci, vT),
                        Math.floorDiv(field.originColumnZ() + cj, vT));
            } else {
                v.tileKey = 0L;
            }
            v.base = base;
            v.u = u;
            v.modelBase = base - 0.10F * u;
            v.halfW = model.footprintX() * u;
            v.halfD = model.footprintY() * u;
            // 石基：补到局部最低柱顶再往下 0.6 格；最多 5 格高，悬崖边也不会拖出一根石柱
            v.plinthBottom = Math.min(Math.max(localMin - 0.6F * u, base - 5.0F * u),
                    base - 0.15F * u);
            v.mz = base + model.heightBlocks() * u * 0.55F;
            v.rot = rot;
            v.alpha = alpha;
            v.mesh = mesh;
            v.model = model;
            v.house = pick == null ? null : pick.house();
            float depth = r[6] * mx + r[7] * my;
            v.bucket = Mth.clamp((int) ((depth + 1.8F) * (BUCKETS / 3.6F)), 0, BUCKETS - 1);
            villageCount++;

            float gx = (mx + shiftX) * renderWidth;
            float gy = (my + shiftY) * renderWidth;
            markerScreenX[markerCount] = Math.round(ox + s * (r[0] * gx + r[1] * gy + r[2] * v.mz));
            markerScreenY[markerCount] = Math.round(oy + s * (r[3] * gx + r[4] * gy + r[5] * v.mz));
            // 悬停命中跟着房子的屏幕大小走：默认至少 20px，放大后覆盖整个屋顶
            markerHitRadius[markerCount] = Math.max(20,
                    Math.round(10.0F * u * s * renderWidth));
            markerRefs[markerCount] = marker;
            markerCount++;
            shown++;
        }
        sortVillagesByBucket();
        return villageCount;
    }

    /** 复用实例，避免每帧 new 十几个对象。 */
    private VillageDraw villageDraw(int index) {
        if (index >= villageDraws.length) {
            int cap = Math.max(16, villageDraws.length * 2);
            while (cap <= index) cap *= 2;
            VillageDraw[] grown = new VillageDraw[cap];
            System.arraycopy(villageDraws, 0, grown, 0, villageDraws.length);
            villageDraws = grown;
        }
        VillageDraw v = villageDraws[index];
        if (v == null) {
            v = new VillageDraw();
            villageDraws[index] = v;
        }
        return v;
    }

    /** 按深度桶升序（远→近）；数量是十几个，插入排序最省事。 */
    private void sortVillagesByBucket() {
        for (int i = 1; i < villageCount; i++) {
            VillageDraw key = villageDraws[i];
            int j = i - 1;
            while (j >= 0 && villageDraws[j].bucket > key.bucket) {
                villageDraws[j + 1] = villageDraws[j];
                j--;
            }
            villageDraws[j + 1] = key;
        }
    }

    /**
     * 村庄「等脚下那块地的显形动画演完」的系数：<b>0 = 这一帧不画</b>，1 = 正常。
     *
     * <p>房子是每帧现画的（不进 tile 几何），以前只跟着 {@code colAlpha}（= 数据到货）淡，
     * 于是「地形还在一层层往外升，房子已经站在空中」。现在按脚下那块 tile 的显形时刻门控：
     * 块里最晚的柱子显形时刻 + 淡入时长 = 这块「演完」的时刻，过了它房子才开始出来
     * （再用 {@link #VILLAGE_APPEAR_SEC} 淡进来，避免硬弹）。
     *
     * <p>查不到块（旧路径 / 缓存没建 / 这块没有 GPU 淡入）一律返回 1，退回原来的行为。
     */
    private float villageRevealMul(SiteField field, VillageDraw v) {
        if (!tileGeometryLive || v.tileKey == 0L) return 1.0F;
        SiteTileCache cache = tileCaches.get(field);
        if (cache == null) return 1.0F;
        SiteTileCache.Tile t = cache.tile(v.tileKey);
        // 块还没烘出几何：房子绝不能先冒出来（它脚下的地形还没有）
        if (t == null || t.verts <= 0) return 0.0F;
        if (!t.faded) return 1.0F;
        int per = field.perColumn();
        float fade = columnRevealNow
                ? columnPlanner.fadeSec(per, revealInstantNow)
                : blockPlanner.fadeSec(per, revealInstantNow);
        float done = t.revealEndSec + fade;
        float elapsed = clockSec() - done;
        return elapsed <= 0.0F ? 0.0F : Mth.clamp(elapsed / VILLAGE_APPEAR_SEC, 0.0F, 1.0F);
    }

    /** 画一栋村庄：石基 + 接触阴影 + 房子（面片优先，没有就画地图色盒子）。 */
    private void drawVillage(VertexConsumer c, float ox, float oy, float s, VillageDraw v,
                             float alphaMul) {
        float u = v.u;
        int alpha = alphaMul >= 0.999F ? v.alpha : (int) (v.alpha * alphaMul);
        if (alpha <= 0) return;
        // 石基（接触阴影已经和地物阴影一起整体去掉，见 drawProp 的注释）
        box(c, ox, oy, s, v.mx, v.my, v.plinthBottom, v.halfW + 0.4F * u, v.halfD + 0.4F * u,
                Math.max(0.02F * u, v.base - v.plinthBottom), 0x9A9A94, 0x76766E, alpha);
        if (v.mesh != null && v.mesh.count > 0) {
            SiteVillageTemplates.House house = v.house;
            drawVillageMesh(c, ox, oy, s, v.mx, v.my, v.modelBase,
                    house.scale() * u, house.sizeX(), house.sizeZ(), v.mesh, v.rot, alpha);
        } else {
            SiteLandmarkModels.Part[] parts = v.model.parts();
            int[] order = v.model.depthOrder(r[6], r[7], r[8]);
            for (int idx : order) {
                SiteLandmarkModels.Part part = parts[idx];
                box(c, ox, oy, s, v.mx + part.x() * u, v.my + part.y() * u,
                        v.modelBase + part.z() * u, part.hx() * u, part.hy() * u,
                        part.h() * u, part.top(), part.side(), alpha);
            }
        }
    }

    // ── 村庄面片（落成 D 段那套真实几何）────────────────────────────────

    /** 面片投影后的屏幕坐标（每面 4 个点 = 8 个 float），按<b>剔除后</b>的紧凑下标存。 */
    private float[] vmeshScreen = new float[0];
    /** 每面的深度（画家算法用），跟 {@link #vmeshScreen} 同一个紧凑下标。 */
    private float[] vmeshDepth = new float[0];
    /** 紧凑下标 → 面表里的原面下标。颜色必须用它去索引，不能用紧凑下标。 */
    private int[] vmeshSrc = new int[0];
    /** 排完序的面下标（紧凑下标）。 */
    private int[] vmeshOrder = new int[0];
    /** 计数排序的桶（从远到近）。 */
    private final int[] vmeshCounts = new int[VMESH_BUCKETS];
    private final int[] vmeshWrite = new int[VMESH_BUCKETS];
    private static final int VMESH_BUCKETS = 1024;
    /** 屏幕上小于这么多像素的面直接不画（图标只有二十来像素，室内/背面细节全是白画的）。 */
    private static final float VMESH_MIN_PX = 0.30F;
    /**
     * 地物面片的亚像素阈值，比村庄的低一截：一棵树在沙盘上只有几像素，每张叶子面
     * 就 0.2～0.4px²，按村庄那档剔的话整棵树只剩几个点。地物是紧凑小物，没有
     * 「屋里看不见的面」，每面省的那一点不值得把树剔散。
     */
    private static final float PROP_MESH_MIN_PX = 0.08F;

    private void ensureVillageCapacity(int count) {
        if (vmeshDepth.length >= count) return;
        int cap = Math.max(256, vmeshDepth.length);
        while (cap < count) cap *= 2;
        vmeshScreen = new float[cap * 8];
        vmeshDepth = new float[cap];
        vmeshSrc = new int[cap];
        vmeshOrder = new int[cap];
    }

    // ── 结构面板的缩略图 ────────────────────────────────────────────────

    /** 缩略图用的投影坐标（每面 4 个点 = 8 个 float）。 */
    private float[] thumbScreen = new float[0];
    private float[] thumbDepth = new float[0];
    private int[] thumbOrder = new int[0];
    /** 紧凑下标 → 原面下标（颜色要按原面索引）。 */
    private int[] thumbSrc = new int[0];
    private final float[] thumbBounds = new float[6];

    /**
     * 一栋房子的等轴缩略图（编辑模式「结构」页用）。
     *
     * <p>和主视图无关：固定等轴视角、按包围盒归一化到框里，背面剔除 + 从远到近提交。
     * 颜色直接用面表里的（贴图均色 × 明暗 × 墙角遮蔽）。
     *
     * @param x,y  框的左上角（GUI 坐标）
     * @param size 框的边长
     * @return 画没画（没建好面片时返回 false，调用方画个占位）
     */
    boolean drawVillageThumb(VertexConsumer c, SiteVillageTemplates.House house,
                             float x, float y, float size) {
        SurfaceMesh mesh = house == null ? null : house.mesh;
        if (mesh == null || mesh.count == 0) return false;
        int n = mesh.count;
        if (thumbDepth.length < n) {
            int cap = Math.max(512, thumbDepth.length);
            while (cap < n) cap *= 2;
            thumbScreen = new float[cap * 8];
            thumbDepth = new float[cap];
            thumbOrder = new int[cap];
            thumbSrc = new int[cap];
        }
        // 等轴：right = (1,0,-1)/√2，up = (1,0,1)/√6 再抬 2y/√6
        final float rx = 0.70710677F;
        final float ry = 0.40824828F;
        final float ryY = 0.81649655F;
        float[] bounds = thumbBounds;
        mesh.bounds(bounds);
        float minSx = Float.MAX_VALUE;
        float maxSx = -Float.MAX_VALUE;
        float minSy = Float.MAX_VALUE;
        float maxSy = -Float.MAX_VALUE;
        for (int corner = 0; corner < 8; corner++) {
            float cx = (corner & 1) == 0 ? bounds[0] : bounds[3];
            float cy = (corner & 2) == 0 ? bounds[1] : bounds[4];
            float cz = (corner & 4) == 0 ? bounds[2] : bounds[5];
            float px = rx * (cx - cz);
            float py = ry * (cx + cz) - ryY * cy;
            minSx = Math.min(minSx, px);
            maxSx = Math.max(maxSx, px);
            minSy = Math.min(minSy, py);
            maxSy = Math.max(maxSy, py);
        }
        float span = Math.max(1.0E-4F, Math.max(maxSx - minSx, maxSy - minSy));
        float scale = (size - 6.0F) / span;
        float originX = x + size * 0.5F - (minSx + maxSx) * 0.5F * scale;
        float originY = y + size * 0.5F - (minSy + maxSy) * 0.5F * scale;

        float minDepth = Float.MAX_VALUE;
        float maxDepth = -Float.MAX_VALUE;
        int kept = 0;
        for (int i = 0; i < n; i++) {
            // 背面剔除：视线从 (+1,+1,+1) 方向打过来
            if (mesh.cull[i] != 0) {
                float dot = mesh.normal[i * 3] + mesh.normal[i * 3 + 1] + mesh.normal[i * 3 + 2];
                if (dot <= 0.0F) continue;
            }
            int at = i * 12;
            int sc = kept * 8;
            float sumX = 0.0F;
            float sumY = 0.0F;
            float sumZ = 0.0F;
            for (int v = 0; v < 4; v++) {
                float wx = mesh.pos[at + v * 3];
                float wy = mesh.pos[at + v * 3 + 1];
                float wz = mesh.pos[at + v * 3 + 2];
                sumX += wx;
                sumY += wy;
                sumZ += wz;
                thumbScreen[sc + v * 2] = originX + rx * (wx - wz) * scale;
                thumbScreen[sc + v * 2 + 1] = originY + (ry * (wx + wz) - ryY * wy) * scale;
            }
            // 深度用和投影一致的方向：x+y+z 越大越靠近相机
            float depth = sumX + sumY + sumZ;
            thumbDepth[kept] = depth;
            thumbSrc[kept] = i;
            minDepth = Math.min(minDepth, depth);
            maxDepth = Math.max(maxDepth, depth);
            kept++;
        }
        if (kept == 0) return false;
        // 从远到近：深度小的先画（桶排序，桶内保持原顺序）
        float spanD = Math.max(1.0E-5F, maxDepth - minDepth);
        int buckets = 256;
        java.util.Arrays.fill(vmeshCounts, 0);
        for (int q = 0; q < kept; q++) {
            int bucket = (int) ((thumbDepth[q] - minDepth) / spanD * (buckets - 1));
            vmeshCounts[bucket]++;
        }
        int sum = 0;
        for (int b = 0; b < buckets; b++) {
            vmeshWrite[b] = sum;
            sum += vmeshCounts[b];
        }
        for (int q = 0; q < kept; q++) {
            int bucket = (int) ((thumbDepth[q] - minDepth) / spanD * (buckets - 1));
            thumbOrder[vmeshWrite[bucket]++] = q;
        }
        for (int q = 0; q < kept; q++) {
            int slot = thumbOrder[q];
            int at = thumbSrc[slot] * 4;
            int sc = slot * 8;
            for (int v = 0; v < 4; v++) {
                // 缩略图在面板里，用 GUI 平面深度；颜色里已经带明暗
                c.addVertex(thumbScreen[sc + v * 2], thumbScreen[sc + v * 2 + 1], 0.0F)
                        .setColor(0xFF000000 | (mesh.color[at + v] & 0xFFFFFF));
            }
        }
        return true;
    }

    /**
     * 画一栋村庄房：<b>真实面片</b>（{@link SurfaceMesh}），和落成动画 D 段同一条链。
     *
     * <p>几何是"每格方块的真实模型面 + 贴图平均色 + 顶点级墙角遮蔽"，颜色里已经带了明暗，
     * 所以这里不再乘视图光照，只做三件事：背面剔除、亚像素剔除、从远到近提交。
     *
     * @param k      一格方块 = 多少模型单位（已含 13.5 格归一化和图标缩放）
     * @param sizeX  房子在方块里的横向尺寸（本地坐标从 0 开始，要居中）
     * @param rot    朝向：0～3 个 90°
     */
    private void drawVillageMesh(VertexConsumer c, float ox, float oy, float s,
                                 float mx, float my, float baseZ, float k,
                                 int sizeX, int sizeZ, SurfaceMesh mesh, int rot, int alpha) {
        if (alpha <= 4) return;
        int n = mesh.count;
        ensureVillageCapacity(n);
        int turned = rot & 3;
        float r0 = r[0];
        float r1 = r[1];
        float r2 = r[2];
        float r3 = r[3];
        float r4 = r[4];
        float r5 = r[5];
        float r6 = r[6];
        float r7 = r[7];
        float r8 = r[8];
        float w = renderWidth;
        float halfX = sizeX * 0.5F;
        float halfZ = sizeZ * 0.5F;
        float minDepth = Float.MAX_VALUE;
        float maxDepth = -Float.MAX_VALUE;
        int kept = 0;
        for (int i = 0; i < n; i++) {
            float lnx = mesh.normal[i * 3];
            float upn = mesh.normal[i * 3 + 1];
            float lnz = mesh.normal[i * 3 + 2];
            float nx;
            float ny;
            switch (turned) {
                case 1 -> {
                    nx = lnz;
                    ny = -lnx;
                }
                case 2 -> {
                    nx = -lnx;
                    ny = -lnz;
                }
                case 3 -> {
                    nx = -lnz;
                    ny = lnx;
                }
                default -> {
                    nx = lnx;
                    ny = lnz;
                }
            }
            // 背面剔除：法线背着相机（深度行指向观察者）
            if (mesh.cull[i] != 0 && nx * r6 + ny * r7 + upn * r8 <= 0.0F) continue;
            int at = i * 12;
            int sc = kept * 8;
            float bx0 = Float.MAX_VALUE;
            float bx1 = -Float.MAX_VALUE;
            float by0 = Float.MAX_VALUE;
            float by1 = -Float.MAX_VALUE;
            float sumX = 0.0F;
            float sumY = 0.0F;
            float sumZ = 0.0F;
            for (int v = 0; v < 4; v++) {
                float lx = (mesh.pos[at + v * 3] - halfX) * k;
                float lz = (mesh.pos[at + v * 3 + 2] - halfZ) * k;
                float ly = mesh.pos[at + v * 3 + 1] * k;
                float gx;
                float gy;
                switch (turned) {
                    case 1 -> {
                        gx = lz;
                        gy = -lx;
                    }
                    case 2 -> {
                        gx = -lx;
                        gy = -lz;
                    }
                    case 3 -> {
                        gx = -lz;
                        gy = lx;
                    }
                    default -> {
                        gx = lx;
                        gy = lz;
                    }
                }
                float px = mx + gx;
                float py = my + gy;
                float pz = baseZ + ly;
                // 深度必须在<b>投影空间</b>里累加：x/y 和顶点投影一样乘了 renderWidth，
                // z 不乘。以前这里漏了 w，x/y 的贡献被放大几百倍，排序基本按平面位置走，
                // 面与面互相盖反 —— 画出来就是一坨乱色。
                sumX += (px + shiftX) * w;
                sumY += (py + shiftY) * w;
                sumZ += pz;
                float sx = ox + s * (r0 * (px + shiftX) * w + r1 * (py + shiftY) * w + r2 * pz);
                float sy = oy + s * (r3 * (px + shiftX) * w + r4 * (py + shiftY) * w + r5 * pz);
                vmeshScreen[sc + v * 2] = sx;
                vmeshScreen[sc + v * 2 + 1] = sy;
                if (sx < bx0) bx0 = sx;
                if (sx > bx1) bx1 = sx;
                if (sy < by0) by0 = sy;
                if (sy > by1) by1 = sy;
            }
            if ((bx1 - bx0) * (by1 - by0) < VMESH_MIN_PX) continue;
            float depth = r6 * (sumX * 0.25F) + r7 * (sumY * 0.25F) + r8 * (sumZ * 0.25F);
            vmeshDepth[kept] = depth;
            vmeshSrc[kept] = i;
            if (depth < minDepth) minDepth = depth;
            if (depth > maxDepth) maxDepth = depth;
            kept++;
        }
        if (kept == 0) return;

        // 从远到近（深度小的先画）：计数排序，1024 个桶，桶内保持原顺序
        float span = Math.max(1.0E-5F, maxDepth - minDepth);
        java.util.Arrays.fill(vmeshCounts, 0);
        for (int q = 0; q < kept; q++) {
            int bucket = (int) ((vmeshDepth[q] - minDepth) / span * (VMESH_BUCKETS - 1));
            vmeshCounts[bucket]++;
        }
        int sum = 0;
        for (int b = 0; b < VMESH_BUCKETS; b++) {
            vmeshWrite[b] = sum;
            sum += vmeshCounts[b];
        }
        for (int q = 0; q < kept; q++) {
            int bucket = (int) ((vmeshDepth[q] - minDepth) / span * (VMESH_BUCKETS - 1));
            vmeshOrder[vmeshWrite[bucket]++] = q;
        }

        for (int q = 0; q < kept; q++) {
            int slot = vmeshOrder[q];
            int sc = slot * 8;
            // 颜色按<b>原面下标</b>取：slot 是剔除后的紧凑下标，直接拿去索引 color 会错位
            // （视角一变被剔除的面不同，错位量就变，整栋房子的颜色跟着全变）。
            int at = vmeshSrc[slot] * 4;
            // 深度已经是投影空间（横向乘过 renderWidth、加过 shift），直接进 GUI 深度带；
            // 关闭深度测试时还原老算法（除回模型单位），观感和以前一致
            float z = guiDepth(GPU_DEPTH ? vmeshDepth[slot]
                    : vmeshDepth[slot] / Math.max(1.0E-6F, w));
            for (int v = 0; v < 4; v++) {
                int argb = (alpha << 24) | (mesh.color[at + v] & 0xFFFFFF);
                // 屏幕坐标直接写：村庄<b>不进几何缓存</b>（见 render 里的村庄循环），
                // 所以不走 emit（它的入参是模型空间坐标）
                FastVertex.put(c, vmeshScreen[sc + v * 2], vmeshScreen[sc + v * 2 + 1], z, argb);
            }
        }
    }

    /** 村庄模型里一格方块对应的模型单位：大沙盘当图标（约 2.4 个树图标宽），精读接近真实比例。 */
    private static float villageUnit(SiteField field) {
        if (field.detailView()) {
            float perBlock = 2.0F / ((field.fine() - 1) * (float) field.step());
            return Math.max(perBlock, 0.00055F) * 1.35F;
        }
        // 和树用同一套「图标占图宽的比例」：15 格宽的村屋 ≈ 2.4 个树图标。
        // 以前同样写死成 iconCols（柱数），而且没有史诗沙盘那半档，于是房子和树的大小比例
        // 在原版/史诗之间也对不上 —— 2026-11-26 一起收进 sandboxIconFraction。
        return 2.0F * sandboxIconFraction(field) * 2.4F / 15.0F;
    }

    private static SiteLandmarkModels.VillageType villageType(
            dev.yard.site.worldgen.SiteStructureMarker marker) {
        String path = marker.structureId().getPath();
        if (path.contains("desert")) return SiteLandmarkModels.VillageType.DESERT;
        if (path.contains("savanna")) return SiteLandmarkModels.VillageType.SAVANNA;
        if (path.contains("snowy")) return SiteLandmarkModels.VillageType.SNOWY;
        if (path.contains("taiga")) return SiteLandmarkModels.VillageType.TAIGA;
        return SiteLandmarkModels.VillageType.PLAINS;
    }

    /**
     * 一个带明暗的方块。两面还是四面，看 {@link #bakeAllFaces}：
     *
     * <ul>
     *   <li><b>大沙盘：四面 + 顶面全画</b>。几何是模型空间烘焙的 —— 转视角只换一个矩阵，
     *       顶点不再重算。只要「画哪几个面」还跟着相机走，转一下就得重建整份几何，
     *       旋转帧率就永远上不去。全画之后几何与视角无关，背面由深度测试挡住
     *       （GPU 只有 0.1 ms，用得起），观感完全一样 —— 不透明面不可能被背面盖掉。
     *       代价四边形 +67%，但大沙盘 45 万四边形读显存后是 0 ms，无所谓。</li>
     *   <li><b>精读窗口：只画朝相机的两个侧面</b>。那边地物是真实密度，1.3 万格、65 万四边形，
     *       一帧重建要 90 ms —— 拖动窗口时一帧都省不得。所以退回到「只画看得见的两面」
     *       （四边形 -40%），并把「相机在哪个象限」塞进内容指纹：只有转过 90° 才重建一次。</li>
     * </ul>
     */
    private int box(VertexConsumer c, float ox, float oy, float s,
                    float cx, float cy, float z, float hx, float hy, float h,
                    int topRgb, int sideRgb, int alpha) {
        float x0 = cx - hx;
        float x1 = cx + hx;
        float y0 = cy - hy;
        float y1 = cy + hy;
        int n = 1;
        if (bakeAllFaces || faceEast) {
            boxQuad(c, ox, oy, s, x1, y0, x1, y1, z, z + h, shadeRgb(sideRgb, lightEast), alpha);
            n++;
        }
        if (bakeAllFaces || faceWest) {
            boxQuad(c, ox, oy, s, x0, y1, x0, y0, z, z + h, shadeRgb(sideRgb, lightWest), alpha);
            n++;
        }
        if (bakeAllFaces || faceSouth) {
            boxQuad(c, ox, oy, s, x0, y1, x1, y1, z, z + h, shadeRgb(sideRgb, lightSouth), alpha);
            n++;
        }
        if (bakeAllFaces || faceNorth) {
            boxQuad(c, ox, oy, s, x1, y0, x0, y0, z, z + h, shadeRgb(sideRgb, lightNorth), alpha);
            n++;
        }
        quadFlat(c, ox, oy, s, x0, x1, y0, y1, z + h, (alpha << 24) | (topRgb & 0xFFFFFF));
        return n;
    }

    private void boxQuad(VertexConsumer c, float ox, float oy, float s,
                         float ax, float ay, float bx, float by,
                         float low, float high, int rgb, int alpha) {
        int color = (alpha << 24) | (rgb & 0xFFFFFF);
        vertex(c, ox, oy, s, ax, ay, high, color);
        vertex(c, ox, oy, s, bx, by, high, color);
        vertex(c, ox, oy, s, bx, by, low, color);
        vertex(c, ox, oy, s, ax, ay, low, color);
    }

    private static int shadeRgb(int rgb, float factor) {
        int r = Mth.clamp((int) (((rgb >> 16) & 255) * factor), 0, 255);
        int g = Mth.clamp((int) (((rgb >> 8) & 255) * factor), 0, 255);
        int b = Mth.clamp((int) ((rgb & 255) * factor), 0, 255);
        return (r << 16) | (g << 8) | b;
    }

    // ── 旅社蓝图 ────────────────────────────────────────────────────────

    /**
     * 把 {@link SiteBlueprint} 画成金色线框：每根线按自己的 delay/rise 从下往上长，
     * 底下压一块半透明金面表示占地。全部用世界坐标换到沙盘的模型空间，和柱子共用投影。
     */
    private void drawBlueprint(VertexConsumer c, float ox, float oy, float s, SiteField field) {
        float base = field.seaLevel() - 4;
        int alpha = (int) (255.0F * blueprintAlpha);
        // 建筑竖向用「方块等比」而不是地形的固定比例；1.5 倍只是让楼层分得开一点。
        // 基准面要和柱子同一个竖向比例，否则史诗地形那种压扁过的沙盘上，蓝图会浮在半空
        float baseZ = worldY(blueprint.baseY, base, reliefSpan(field, renderWidth));
        float perBlock = 2.0F / ((field.fine() - 1) * (float) field.step()) * 1.5F;

        // 占地金面 + 四边（比线框暗一档）
        float px0 = worldX(field, blueprint.plotMinX);
        float px1 = worldX(field, blueprint.plotMaxX);
        float pz0 = worldZ(field, blueprint.plotMinZ);
        float pz1 = worldZ(field, blueprint.plotMaxZ);
        float py = baseZ + 0.004F;
        int fill = ((int) (0x30 * blueprintAlpha) << 24) | (SiteBlueprint.GOLD & 0xFFFFFF);
        int lip = ((int) (0xB0 * blueprintAlpha) << 24) | (SiteBlueprint.GOLD & 0xFFFFFF);
        quadFlat(c, ox, oy, s, px0, px1, pz0, pz1, py, fill);
        float w = 0.003F;
        quadFlat(c, ox, oy, s, px0, px1, pz0 - w, pz0 + w, py, lip);
        quadFlat(c, ox, oy, s, px0, px1, pz1 - w, pz1 + w, py, lip);
        quadFlat(c, ox, oy, s, px0 - w, px0 + w, pz0, pz1, py, lip);
        quadFlat(c, ox, oy, s, px1 - w, px1 + w, pz0, pz1, py, lip);

        for (BlueprintBox b : blueprint.boxes) {
            if (blueprintElapsed < b.delayMs()) continue;
            float t = Mth.clamp((blueprintElapsed - b.delayMs()) / (float) Math.max(1, b.riseMs()),
                    0.0F, 1.0F);
            float topBlock = b.minY() + (b.maxY() - b.minY()) * smooth(t);
            float x0 = worldX(field, b.minX());
            float x1 = worldX(field, b.maxX());
            float z0 = worldZ(field, b.minZ());
            float z1 = worldZ(field, b.maxZ());
            float yb = baseZ + (b.minY() - blueprint.baseY) * perBlock;
            float yt = baseZ + (topBlock - blueprint.baseY) * perBlock;
            float h = Math.max(0.001F, yt - yb);
            int a = (int) (alpha * (0.55F + 0.45F * t));
            int argb = (a << 24) | (b.color() & 0xFFFFFF);
            float e = 0.0024F;
            // 四根角柱：横竖各一条薄片，任意角度都看得见
            for (int k = 0; k < 4; k++) {
                float cx = (k & 1) == 0 ? x0 : x1;
                float cz = (k & 2) == 0 ? z0 : z1;
                edge(c, ox, oy, s, cx, cz, cx + e, cz, yb, h, argb);
                edge(c, ox, oy, s, cx, cz, cx, cz + e, yb, h, argb);
            }
            // 顶面四条边，跟着上升的高度走
            if (t > 0.02F) {
                quadFlat(c, ox, oy, s, x0, x1, z0 - e, z0 + e, yt, argb);
                quadFlat(c, ox, oy, s, x0, x1, z1 - e, z1 + e, yt, argb);
                quadFlat(c, ox, oy, s, x0 - e, x0 + e, z0, z1, yt, argb);
                quadFlat(c, ox, oy, s, x1 - e, x1 + e, z0, z1, yt, argb);
            }
        }

        // 蓝图搭完之后，一层很淡的扫描线慢慢从地基扫到屋顶：等世界的时候画面还在动，
        // 但不是镜头绕圈。2.6 秒一轮，扫完从头开始。
        if (blueprintElapsed > blueprint.durationMs) {
            float sweep = ((blueprintElapsed - blueprint.durationMs) % 2600L) / 2600.0F;
            float scanZ = baseZ + sweep * blueprint.heightBlocks * perBlock;
            int plane = ((int) (0x12 * blueprintAlpha) << 24) | (SiteBlueprint.GOLD & 0xFFFFFF);
            int line = ((int) (0x66 * blueprintAlpha) << 24) | (SiteBlueprint.GOLD_BRIGHT & 0xFFFFFF);
            quadFlat(c, ox, oy, s, px0, px1, pz0, pz1, scanZ, plane);
            float e = 0.002F;
            quadFlat(c, ox, oy, s, px0, px1, pz0 - e, pz0 + e, scanZ, line);
            quadFlat(c, ox, oy, s, px0, px1, pz1 - e, pz1 + e, scanZ, line);
            quadFlat(c, ox, oy, s, px0 - e, px0 + e, pz0, pz1, scanZ, line);
            quadFlat(c, ox, oy, s, px1 - e, px1 + e, pz0, pz1, scanZ, line);
        }
    }

    /** 世界方块坐标 → 沙盘模型 x（横向，和柱子同一套换算）。 */
    private static float worldX(SiteField field, float blockX) {
        float cell = (blockX - field.centerX()) / (float) field.step()
                + (field.fine() - 1) * 0.5F;
        return model(field.fine(), cell);
    }

    private static float worldZ(SiteField field, float blockZ) {
        float cell = (blockZ - field.centerZ()) / (float) field.step()
                + (field.fine() - 1) * 0.5F;
        return model(field.fine(), cell);
    }

    /** 世界 y → 模型 z：和 {@link #collect} 里柱子高度用的 base/span 完全一致。 */
    private static float worldY(float blockY, float base, float span) {
        return (blockY - base) / span * RELIEF;
    }

    /**
     * 这张图的竖向比例：多少格世界高度铺满 {@link #RELIEF}。
     *
     * <p>精读、常规沙盘都用固定 {@link #VERTICAL_BLOCKS}（300），行为历来如此。
     *
     * <p><b>史诗地形的大沙盘走真实比例</b>（1 格高 = 1 格宽）：它的水平跨度 ±8000，一根柱子代表
     * 两三百格方块，如果竖向还按 300 格铺满，竖着就被放大十倍 —— 又尖又不真实。这里按
     * 「一根柱子多少方块」反推：柱宽倍数拉大时整张图横向撑开，横向每单位对应的方块变少，
     * 竖向就跟着等量收，所以 1 格高永远等于 1 格宽（见 {@code SiteField#reliefSpan}）。
     */
    private static float reliefSpan(SiteField field, float widthScale) {
        float base = field.reliefSpan();
        if (base <= 1.0F) return VERTICAL_BLOCKS;
        return base / Math.max(0.05F, widthScale);
    }

    private void edge(VertexConsumer c, float ox, float oy, float s,
                      float ax, float ay, float bx, float by, float z, float lip, int argb) {
        vertex(c, ox, oy, s, ax, ay, z, argb);
        vertex(c, ox, oy, s, bx, by, z, argb);
        vertex(c, ox, oy, s, bx, by, z + lip, argb);
        vertex(c, ox, oy, s, ax, ay, z + lip, argb);
    }

    /**
     * 落点标：一根金色细立柱（受光四棱柱 + 同宽亮色柱头 + 顶端光晕），从底面立到柱顶上方。
     *
     * <p>宽度<b>跟着格子走</b>（半宽 = 0.35 根柱子）：以前是写死的 0.028 —— 在精读里约
     * 3.6 格宽，比选中的那格还宽；柱头又是柱身的 2 倍宽、光晕 ±3.2 倍半宽悬在半空，
     * 整体像一根插在地上的金蘑菇，作者反馈「太粗大、很怪」。收细成一根针之后高度不变
     * （之前作者嫌矮的那次反馈，靠的是高度和亮度，不是粗），亮金 + 柱头光晕照样显眼。
     */
    private void pin(VertexConsumer c, float ox, float oy, float s, SiteField field, int column,
                     float top, float alpha) {
        int per = field.perColumn();
        int fine = field.fine();
        int ci = column % field.columns();
        int cj = column / field.columns();
        float mx = model(fine, ci * per + (per - 1) * 0.5F);
        float my = model(fine, cj * per + (per - 1) * 0.5F);
        // 半宽 = 0.35 根柱子（精读一格 / 大沙盘一根柱子的 0.35 倍）：细针，永远不比格子宽
        float w = 2.0F / field.columns() * 0.35F;
        int a = (int) (255.0F * alpha);
        int gold = GOLD & 0xFFFFFF;
        int goldSide = shade(gold, 0.88F, 255);
        // 柱身：受光四棱柱（box 的四个受光面 + 亮顶），从底面立到柱顶上方
        float bodyTop = top + 0.20F;
        box(c, ox, oy, s, mx, my, 0.0F, w, w, bodyTop, gold, goldSide, a);
        // 发光柱头：和柱身同宽的亮色段（以前 2 倍宽，等轴下是个金蘑菇头）
        float capH = 0.04F;
        box(c, ox, oy, s, mx, my, bodyTop, w, w, capH,
                0xFFF7DC, shade(0xFFF7DC, 0.85F, 255), a);
        // 光晕：贴着柱头顶面的一小片亮金（以前 ±3.2 倍半宽悬在半空，看着像误放的透明板）
        int halo = ((int) (110.0F * alpha) << 24) | 0xFFFFE1;
        quadFlat(c, ox, oy, s, mx - w * 2.2F, mx + w * 2.2F, my - w * 2.2F, my + w * 2.2F,
                bodyTop + capH + 0.004F, halo);
    }

    /**
     * 一根柱子取自哪个细格：大沙盘一根柱子盖 2×2 细格，取其中占多数的群系（打平取左上）；
     * 精读一格就是一格，直接取。不做混合，所以边界是硬边。
     *
     * @return 高 16 位 = cellX，低 16 位 = cellY
     */
    static int majorityCell(SiteField field, int i, int j, int per) {
        if (per <= 1) {
            return (i << 16) | (j & 0xFFFF);
        }
        if (per > 2) {
            return sampledMajority(field, i, j, per);
        }
        int i1 = Math.min(field.fine() - 1, i + 1);
        int j1 = Math.min(field.fine() - 1, j + 1);
        int b0 = field.biomeIndexAtCell(i, j);
        int b1 = field.biomeIndexAtCell(i1, j);
        int b2 = field.biomeIndexAtCell(i, j1);
        int b3 = field.biomeIndexAtCell(i1, j1);
        int c0 = 1 + eq(b0, b1) + eq(b0, b2) + eq(b0, b3);
        int c1 = eq(b1, b0) + 1 + eq(b1, b2) + eq(b1, b3);
        int c2 = eq(b2, b0) + eq(b2, b1) + 1 + eq(b2, b3);
        int c3 = eq(b3, b0) + eq(b3, b1) + eq(b3, b2) + 1;
        int best = c0;
        int x = i;
        int y = j;
        if (c1 > best) {
            best = c1;
            x = i1;
            y = j;
        }
        if (c2 > best) {
            best = c2;
            x = i;
            y = j1;
        }
        if (c3 > best) {
            x = i1;
            y = j1;
        }
        return (x << 16) | (y & 0xFFFF);
    }

    /** LOD 大块：3×3 采样取多数群系，返回其中一个细格坐标。 */
    private static int sampledMajority(SiteField field, int i, int j, int per) {
        int fine = field.fine();
        int[] pos = {0, per / 2, per - 1};
        int[] sx = new int[9];
        int[] sy = new int[9];
        int[] sv = new int[9];
        int n = 0;
        for (int bj = 0; bj < 3; bj++) {
            for (int bi = 0; bi < 3; bi++) {
                int x = Math.min(fine - 1, i + pos[bi]);
                int y = Math.min(fine - 1, j + pos[bj]);
                sx[n] = x;
                sy[n] = y;
                sv[n] = field.biomeIndexAtCell(x, y);
                n++;
            }
        }
        int bestCount = -1;
        int bestX = sx[0];
        int bestY = sy[0];
        for (int a = 0; a < n; a++) {
            int count = 0;
            for (int b = 0; b < n; b++) {
                if (sv[b] == sv[a]) count++;
            }
            if (count > bestCount) {
                bestCount = count;
                bestX = sx[a];
                bestY = sy[a];
            }
        }
        return (bestX << 16) | (bestY & 0xFFFF);
    }

    private static int eq(int a, int b) {
        return a == b ? 1 : 0;
    }

    private static int shade(int rgb, float factor, int alpha) {
        int rr = Mth.clamp((int) (((rgb >> 16) & 255) * factor), 0, 255);
        int gg = Mth.clamp((int) (((rgb >> 8) & 255) * factor), 0, 255);
        int bb = Mth.clamp((int) ((rgb & 255) * factor), 0, 255);
        return (rr << 16) | (gg << 8) | bb | (Mth.clamp(alpha, 0, 255) << 24);
    }

    // ── 点选 ────────────────────────────────────────────────────────────

    /**
     * 从鼠标位置沿视线往模型里走，第一个撞上的柱子就是玩家看到的这一格。
     * 命中按<b>格子</b>判定（跟柱子画多宽无关），所以宽度调成细的时候点缝里也能选中那一格。
     *
     * @return 命中时写出细格坐标（{@link #pickCellX} / {@link #pickCellY}）
     */
    boolean pick(SiteField field, double guiX, double guiY, int areaX, int areaY, int areaSize) {
        int columns = field.columns();
        int per = field.perColumn();
        int fine = field.fine();
        float scale = scaleOf(areaSize);
        if (scale <= 0.0F) return false;
        // 第一帧还没画过（柱子顶全是空的）就点不到，别拿空数组当数据
        if (columns * columns > capacity) return false;
        float w = widthScale;
        float a = (float) ((guiX - (areaX + areaSize / 2.0F + panX)) / scale);
        float b = (float) ((guiY - (areaY + areaSize / 2.0F + panY)) / scale);
        // 屏幕点 = 中心 + 缩放·M·(横向撑开后的模型点)：先按撑开空间反算，再把横向除回来
        float qx = r[0] * a + r[3] * b;
        float qy = r[1] * a + r[4] * b;
        float qz = r[2] * a + r[5] * b;
        // 深度行 = 视线方向（单位长度），t 越大越靠近观察者
        float dx = r[6];
        float dy = r[7];
        float dz = r[8];
        for (float t = 3.2F; t > -3.2F; t -= MARCH_STEP) {
            // 画面是数据空间先加 originShift、再撑 w，所以反算要先把这两步退回去
            float mx = (qx + dx * t) / w - shiftX;
            float my = (qy + dy * t) / w - shiftY;
            // 最外圈柱子的边超出地面正方形半格，边界放宽一点才点得到
            if (mx < -1.02F || mx > 1.02F || my < -1.02F || my > 1.02F) continue;
            float mz = qz + dz * t;
            if (mz < 0.0F) continue;
            float fx = (mx + 1.0F) * 0.5F * (fine - 1);
            float fy = (my + 1.0F) * 0.5F * (fine - 1);
            int ci = Mth.clamp((int) Math.floor((fx + 0.5F) / per), 0, columns - 1);
            int cj = Mth.clamp((int) Math.floor((fy + 0.5F) / per), 0, columns - 1);
            int column = cj * columns + ci;
            float top = tops[column];
            if (top >= 0.0F && mz <= top) {
                pickCellX = Mth.clamp(Math.round(fx), 0, fine - 1);
                pickCellY = Mth.clamp(Math.round(fy), 0, fine - 1);
                return true;
            }
        }
        return false;
    }

    /** 细格 → 所属柱子。 */
    int columnOf(SiteField field, int cellX, int cellY) {
        int per = field.perColumn();
        return Mth.clamp(cellY / per, 0, field.columns() - 1) * field.columns()
                + Mth.clamp(cellX / per, 0, field.columns() - 1);
    }

    private static float smooth(float t) {
        return t * t * (3.0F - 2.0F * t);
    }
}
