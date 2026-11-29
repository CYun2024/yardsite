package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import dev.yard.site.YardSiteConfig;
import dev.yard.site.compat.EpicTerrainCompat;
import dev.yard.site.schematic.Schematic;
import dev.yard.site.schematic.SchematicTransform;
import dev.yard.site.structure.SchematicStructure;
import dev.yard.site.structure.SurfaceLooks;
import dev.yard.site.worldgen.SiteSelection;
import dev.yard.site.worldgen.SiteStructureMarker;
import dev.yard.site.platform.Vertices;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.worldselection.CreateWorldScreen;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 建世界时的「群系选区」图：点「创建世界」先看到出生点附近 ±N 格的三维地形沙盘。
 *
 * <p><b>创建只在区块精读里点</b>：大沙盘只负责挑大致方位，主按钮是「进入区块精读」，没选点就落在
 * 图心（原版出生点猜测位置）。想完全不干涉就别点这张图，从「返回」退回原版建世界界面。
 *
 * <h2>两层视图</h2>
 * <ul>
 *   <li><b>大沙盘</b>：±{@code site.selectRadius} 格（认到史诗地形按 ±{@code site.selectRadiusEpic}
 *       加宽），柱子和采样点随范围一起长（128 根柱子起、半径翻倍升一档，上限
 *       {@code site.sandboxColumns}），群系细格始终是柱子的 2 倍边长，用来挑大致方位；</li>
 *   <li><b>区块精读</b>：双击柱子或点「进入区块精读」进去，一格 = 一个区块，窗口是中心
 *       向外 32 区块；中心随拖动挪、新露出的边增量采样、采过的走缓存，选点就钉在区块上
 *       （见 {@link ChunkSitePlanner}）。「返回大沙盘」可以换地方重来。</li>
 * </ul>
 *
 * <p>两层共用 {@link SiteTerrainRenderer}：都是「一格一色的方柱子 + 四面墙 + 从中心向外长出来」，
 * 切换时播一段过渡（旧图淡出下沉、新图淡入长高、镜头轻推近），切换过程里随时能转视角。
 *
 * <h2>编辑模式（右上角开关，默认关）</h2>
 * 给作者自己用的调参入口，玩家看到的界面不受影响。打开后屏幕右边出现一块面板，分两页：
 * 「视图参数」是两根柱子宽度滑条（大沙盘、区块精读各一根，切层时自动顺过去）和取色工具，
 * 「群系调色」是一块 2D 取色方块加一条色相条 —— 吸管点一格（或按住 Alt 点）就选中那个群系，
 * 拖一下整张图里这种群系立刻变色，图上还会把它的范围提亮。存进
 * {@link SiteEditorPrefs}（{@code config/yardsite/site_biome_colors.json}），下次建世界还在。
 */
public class YardSiteScreen extends Screen {

    private static final int GOLD = 0xFFFFD24A;
    private static final int TEXT_SUB = 0xFFD4D9E4;
    private static final int TEXT_HINT = 0xFFA6AEBE;
    /** 左键按下到松开只动了这么点距离，算「单击选定」而不是「转视角」。 */
    private static final double CLICK_DRAG_LIMIT = 4.0;
    /** 大沙盘 ↔ 区块精读的过渡时长（毫秒）。 */
    private static final int TRANSITION_MS = 620;
    /** 自动衔接的过渡时长：短而快 —— 淡出拖得长就像「两张图糊在一起」，宁可利落。 */
    private static final int AUTO_TRANSITION_MS = 480;
    /**
     * 自动衔接的镜头动量：切层不是急停 —— 用户正在缩放，镜头顺着这个方向继续走一小段，
     * 边淡边减速停下。进精读顺势再推近一点，回沙盘顺势再拉远一点；
     * 没有这一段的话，缩放手一松画面立刻定住，就是「生硬」的来源之一。
     */
    private static final float AUTO_ENTER_DRIFT = 1.10F;
    private static final float AUTO_BACK_DRIFT = 0.92F;
    /**
     * 大沙盘放大到「一屏多少格方块」时自动进精读。
     *
     * <p><b>门槛按覆盖范围标定，不是写死的 zoom</b>：zoom 只管「整张图矩形在屏幕上多大」，
     * 图多宽跟它无关 —— 同样 zoom 5，「±2000 的沙盘」一屏是 800 格、「±8000 的」就是 3200 格。
     * 以前写死 5.0，史诗地形（覆盖半径 8000，放到最大 12× 也只有 667~1333 格一屏）
     * 永远够不到，于是「大沙盘放到最大也进不去精读」。
     * 现在按「一屏 800 格」判定（= ±2000 时 zoom 5.0，常规世界行为逐位不变），
     * 覆盖范围多大就自动折算成对应的 zoom（史诗 ±4000 → zoom 10）。
     */
    private static final float AUTO_ENTER_BLOCKS = 800.0F;
    /** 折算出来的进入门槛不低于这个值：范围特别小的沙盘不该一进去就跳精读。 */
    private static final float AUTO_ENTER_ZOOM_MIN = 2.5F;
    /**
     * 精读缩小到「进入时等效大沙盘缩放」的这个比例就自动回沙盘。
     * 阈值必须换算成大沙盘口径再比：精读的 zoom 和大沙盘的 zoom 不是同一把尺子
     * （两者一格代表的方块数不同），以前直接拿精读的 1.15 比，等于要缩到整张窗口都装进屏幕才回。
     */
    private static final float AUTO_BACK_RATIO = 0.80F;
    /**
     * 回沙盘门槛的下限，换算成「精读自己缩到多少」：0.75 = 把窗口缩到四分之三宽就该退回去。
     *
     * <p>为什么要这个下限：老门槛是「进入时的沙盘缩放 × 0.8」，精读缩到最小（0.6）折成沙盘口径
     * 大约就是 {@code 0.6 × 跨度比} —— 沙盘宽 2 倍以上时，这个下限就比老门槛还大，
     * 门槛落到够不到的地方，表现为「小沙盘缩到最小也回不到大沙盘」。
     * 换成「精读自身缩到 0.75」再折回沙盘口径，门槛一定在可达区间里。
     *
     * <p>取 0.75 而不是更接近 1 的值：史诗沙盘跨度是精读窗口的十几倍，两层能重叠的区间很窄，
     * 门槛贴得太近会「刚进去滚一格就弹回来」。
     */
    private static final float AUTO_BACK_DETAIL_ZOOM = 0.75F;
    private static final long AUTO_LOCK_MS = 700L;
    private static final long AUTO_MIN_HOLD_MS = 700L;
    /** 两次单击隔这么久以内算双击。 */
    private static final int DOUBLE_CLICK_MS = 420;
    /** 虚拟按钮：正在拖面板里的某个控件（见 {@link #dragTarget}）。 */
    private static final int DRAG_NONE = 0;
    private static final int DRAG_SANDBOX_W = 1;
    private static final int DRAG_DETAIL_W = 2;
    private static final int DRAG_HUE = 3;
    private static final int DRAG_SV = 4;
    /** 结构页里某栋房子的大小滑条（哪一栋看 {@code structDragRow}）。 */
    private static final int DRAG_STRUCT = 5;
    /** 面板四页。 */
    private static final int TAB_VIEW = 0;
    private static final int TAB_COLOR = 1;
    private static final int TAB_PROPS = 2;
    private static final int TAB_STRUCT = 3;
    /** 面板里滑条/色相条/取色方块的公共宽度。 */
    private static final int SLIDER_W = 130;
    private static final int PANEL_W = 178;
    /** 柱子粗细（横向撑开倍数）的范围：1.0 = 正好拼合，越小越细露缝，越大越互相压住。 */
    private static final float WIDTH_MIN = 0.5F;
    private static final float WIDTH_MAX = 2.0F;

    private final CreateWorldScreen parent;
    private final WorldCreationContext context;
    private final Runnable onProceed;
    private final int radius;
    private final ExecutorService samplerExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "yard-site-map");
        thread.setDaemon(true);
        return thread;
    });
    /** 结构扫描单独一条线程：和地形采样并行跑，村庄才不用等整张图采完。 */
    private final ExecutorService scanExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "yard-site-structures");
        thread.setDaemon(true);
        // 优先级和采样线程对齐（NORM-2）：扫描哪天再变重，也不能压过采样和渲染
        thread.setPriority(Thread.NORM_PRIORITY - 2);
        return thread;
    });
    private final Map<ResourceLocation, Component> nameCache = new HashMap<>();
    private final ConcurrentLinkedQueue<SiteMapSampler.View> results = new ConcurrentLinkedQueue<>();
    private final SiteTerrainRenderer terrain = new SiteTerrainRenderer();

    private final CompletableFuture<Void> worker;
    private final long startedAt = System.currentTimeMillis();
    private volatile boolean cancelled;
    private volatile String sampleError;

    /** 大沙盘（采完也留着，从精读回来不用重采）。 */
    private SiteMapSampler.View sandbox;
    /**
     * 大沙盘的采样器：采完之后<b>不关</b> —— 窗口可拖，拖到新地方要按需补采。
     * 界面关掉时才 {@link SiteMapSampler#close()}。
     */
    private volatile SiteMapSampler sampler;
    /** 上次结构扫描的中心（方块）：拖远了要补扫一次，村庄标记才不会消失。 */
    private int structScanX = Integer.MIN_VALUE;
    private int structScanZ = Integer.MIN_VALUE;
    /** 结构重扫的冷却时刻（毫秒）：拖得远也别一路狂扫。 */
    private long structRescanAt;
    /**
     * 结构集的候选位置（真实放置逻辑，和地形采样同一份注册表/种子）。
     *
     * <p>用 {@link CopyOnWriteArrayList}：扫描在后台线程边扫边往里塞，渲染线程每帧遍历，
     * 复制写让「扫到一个就画一个」不用加锁，也不会看到半截列表。
     */
    private final List<SiteStructureMarker> structures = new CopyOnWriteArrayList<>();
    /**
     * 这张图要不要村庄：史诗地形下关掉（作者要求）。
     *
     * <p>那种世界±8000 的范围里村庄密到糊满整张图，还会挡住地形；而且结构扫描本身要跑一遍
     * 全部群系候选，省掉它也快一截。关掉后连扫描都不启动，L 键也不再切。
     */
    private final boolean villages;
    private boolean showStructures;
    private boolean showProps = true;
    /** 区块精读：懒创建，缓存跟着界面活到关掉为止。 */
    private ChunkSitePlanner planner;
    private boolean detailMode;
    private long transitionEndAt;
    private boolean transitionToDetail;
    /** 过渡期间顺带着把缩放从旧图的默认值挪到新图的默认值（0 = 已就位）。 */
    private float transitionZoomFrom;
    private float transitionZoomTo;
    /** 新图起步的缩放：自动衔接时等于目标值（开始时尺度就对齐），手动时从这里推到默认值。 */
    private float transitionMatchZoom;
    /** 旧图过渡开始时的屏幕平移（新图精读用 0；回沙盘时新图每帧重算）。 */
    private float transitionFromPanX;
    private float transitionFromPanY;
    /** 自动衔接：只交叉淡化，不做下沉/长高/推近。 */
    private boolean transitionAuto;
    /** 回沙盘时把精读中心这个方块（可以是小数，避免半格跳）放回屏幕正中。 */
    private float transitionAnchorBlockX;
    private float transitionAnchorBlockZ;
    /** 进精读时旧沙盘屏幕中心的世界方块：淡出期间按它重算 pan，推近时边界不漂。 */
    private float transitionOutAnchorBlockX;
    private float transitionOutAnchorBlockZ;
    /** 自动切换的冷却 / 进精读后的最短停留，避免在阈值附近来回弹。 */
    private long autoLockUntil;
    private long detailEnteredAt;
    /** 这次进精读时的「等效大沙盘缩放」：回沙盘阈值按它的比例算，两边才是同一把尺子。 */
    private float autoBackZoom = 1.25F;
    /** 精读里那个落点是自动进入时补的，自动返回时应该清掉。 */
    private boolean selectionFromAuto;
    private final float[] panScratch = new float[2];

    private int mapX;
    private int mapY;
    private int mapSize;

    // ── 编辑模式（作者用：柱子宽度 + 群系调色）────────────────────────────

    /** 右上角开关：打开才看得到柱子宽度、取色工具这些。关着就是给玩家看的那张图。 */
    private boolean editMode;
    /** 面板当前页：参数（宽度/工具）或调色。 */
    private int panelTab = TAB_VIEW;
    /** 大沙盘柱子宽度：两根分开存，切层时顺过去（语义同旧版，横向撑开、高度不撑）。 */
    /** 上一帧的鼠标位置：1.20.1 的 renderBackground 没有鼠标参数，生成源码里用它。 */
    private int lastMouseX;
    private int lastMouseY;
    /** 这一帧的背景层（压暗 + 沙盘）画过没有：1.20.2+ 由框架调 renderBackground，1.20.1 只能自己补。 */
    private boolean backdropDrawn;
    private float sandboxWidth = 1.0F;
    /** 区块精读柱子宽度。 */
    private float detailWidth = 1.0F;
    /** 吸管工具：开着时左键点柱子 = 选那种群系去调色，不改选点。 */
    private boolean eyedropper;
    /** 正在调色的群系（null = 没选，调色页显示提示）。 */
    private ResourceLocation colorTarget;
    /** 调色页当前 HSV（0..1）。 */
    private float targetHue;
    private float targetSat;
    private float targetVal;
    /** 正在拖面板里的哪个控件。 */
    private int dragTarget = DRAG_NONE;
    /** 这一帧登记的可点区域（工具切换、色块、恢复原色、编辑模式开关都用它）。 */
    private final List<Hotspot> hotspots = new ArrayList<>();
    /** 面板几何：卡片本身 + 每根滑条 + 取色方块 + 色相条（画的时候算，点击时复用）。 */
    private int panelX;
    private int panelY = 42;
    private int panelH;
    private final int[] sandboxSliderRect = new int[4];
    private final int[] detailSliderRect = new int[4];
    private final int[] hueRect = new int[4];
    private final int[] svRect = new int[4];
    /** 右上角「编辑模式」开关的矩形（一直能点，所以要单独记）。 */
    private final int[] toggleRect = new int[4];
    /** 编辑模式「地物」页：滑动的列表 + 每种地物两个数值框（密度/大小）。 */
    private final List<PropField> propFields = new ArrayList<>();
    private final int[] propsListRect = new int[4];
    /** 地物页的滚动位置（像素）。 */
    private int propScroll;
    /** 地物页现在调的是哪张图：false = 大沙盘，true = 区块精读。 */
    private boolean propTargetDetail;
    /**
     * 正在编辑的数值框（点一下方框进入输入，回车/点别处确认，Esc 取消）。
     * 输入过程中每敲一个键就<b>现改现看</b>（不落盘），确认才写配置文件。
     */
    private int propEditStyle = -1;
    private int propEditAxis;
    private final StringBuilder propEditText = new StringBuilder();
    /** 刚聚焦时整段选中：第一个数字直接替换旧值，不用先删。 */
    private boolean propEditSelectAll;
    /** 聚焦时的原值：Esc 取消 / 输入非法回退用它。 */
    private float propEditOriginal;
    /** 编辑框这一帧画在哪（点击别处确认的命中用；每帧重建）。 */
    private final int[] propEditRect = new int[4];
    /** 这一帧编辑框画过没有：被滚动出去就自动确认，不然值留在看不见的地方。 */
    private boolean propEditSeen;
    /** 切层过渡期间顺过去的柱子宽度（-1 = 已经就位）。 */
    private float transitionWidthTo = -1.0F;
    private float transitionWidthFrom = 1.0F;
    private final float[] hsvScratch = new float[3];

    private int dragButton = -1;
    private double dragDistance;
    /** 屏幕拖动 → 窗口中心该挪的格数（精读用），复用同一份数组避免每帧分配。 */
    private final float[] dragOut = new float[2];
    private long lastClickAt;
    private int lastClickColumn = -1;

    /** 这一帧鼠标指到的地方（命中才有值）。 */
    private boolean hoverHit;
    private int hoverCellX;
    private int hoverCellY;

    private boolean hasSelection;
    private int selectedCellX;
    private int selectedCellY;
    private int selectedX;
    private int selectedZ;

    public YardSiteScreen(CreateWorldScreen parent, WorldCreationContext context, Runnable onProceed) {
        super(SiteText.screenTitle());
        this.parent = parent;
        this.context = context;
        this.onProceed = onProceed;
        // 史诗地形那种山系上万格宽的世界按配置加宽图（site.selectRadiusEpic），别的世界照旧
        this.radius = EpicTerrainCompat.selectRadius(context.worldgenLoadContext(),
                YardSiteConfig.SITE_SELECT_RADIUS.get(), YardSiteConfig.SITE_SELECT_RADIUS_EPIC.get());
        // 史诗地形不显示村庄（连带不扫描）：那种地形上村庄会铺满整张图，也挡地形
        this.villages = !EpicTerrainCompat.isEpicTerrain(context.worldgenLoadContext());
        this.showStructures = this.villages;
        // 编辑模式的参数是存盘的（config/yardsite/site_biome_colors.json）：上次调好的宽度/配色这次还在
        SiteEditorPrefs.load();
        this.sandboxWidth = SiteEditorPrefs.sandboxWidth();
        this.detailWidth = SiteEditorPrefs.detailWidth();
        terrain.setWidthScale(detailMode ? detailWidth : sandboxWidth);
        this.worker = CompletableFuture.runAsync(this::sampleInBackground, samplerExecutor);
        YardSiteLog.debug("打开群系选区图：种子 " + context.options().seed()
                + "，范围 ±" + radius + " 格");
    }

    /** 后台：先把活数据交给界面，再从中心向外一边采一边让界面往外画。 */
    private void sampleInBackground() {
        long started = System.currentTimeMillis();
        SiteMapSampler sampler = null;
        try {
            sampler = new SiteMapSampler(context, radius);
            // 采完<b>不关</b>：窗口可以一直拖，新地方要按需补采（见 SiteMapSampler 的窗口说明）。
            // 界面关掉时才 close（removed）。
            this.sampler = sampler;
            SiteMapSampler.View view = sampler.view();
            results.add(view);
            YardSiteLog.debug("选址图初始化（生成器/噪声）："
                    + (System.currentTimeMillis() - started) + " ms，从中心 "
                    + view.centerX + "," + view.centerZ + " 向外采样（圆形窗口、可拖动）");
            long buildStart = System.currentTimeMillis();
            YardSiteLog.debug(SiteFullSampleBench.describe());
            // 诊断（-Dyardsite.bench.chunks=256）：把大沙盘整片区域按「一格 = 一个区块」全采一遍，
            // 和下面的地形采样并行跑，用来量「预采整层精读」的成本。
            Thread bench = SiteFullSampleBench.enabled()
                    ? SiteFullSampleBench.start(context, view.centerX, view.centerZ, started)
                    : null;
            // 结构扫描和地形采样<b>并行</b>：以前是采样全跑完才扫结构，所以村庄总是等整张图
            // 长完才冒出来。现在两边同时开，扫到一个就往列表里塞一个，村庄跟着柱子一起长。
            // 史诗地形下不画村庄 → 连扫描都不启动（那一趟也要跑满所有群系候选）。
            this.structScanX = view.centerX;
            this.structScanZ = view.centerZ;
            final SiteMapSampler scanSampler = sampler;
            CompletableFuture<Void> scan = villages
                    ? CompletableFuture.runAsync(() -> publishStructures(scanSampler), scanExecutor)
                    : CompletableFuture.completedFuture(null);
            try {
                sampler.build(() -> cancelled);
                if (!cancelled) {
                    YardSiteLog.debug("选址图采完（群系 " + view.fine + "×" + view.fine + " 细格、柱子 "
                            + view.columns + "×" + view.columns + " 根）：+"
                            + (System.currentTimeMillis() - buildStart) + " ms（累计 "
                            + (System.currentTimeMillis() - started) + " ms）");
                }
            } finally {
                // 等扫描收尾（sampler 还要留着，不能先关）
                try {
                    scan.join();
                } catch (RuntimeException ignored) {
                    // publishStructures 自己已经记过日志
                }
                if (bench != null) {
                    try {
                        bench.join();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    YardSiteLog.debug("全采诊断合计：大沙盘 + 区块全采 = "
                            + (System.currentTimeMillis() - started) + " ms");
                }
            }
        } catch (Throwable t) {
            // 采样失败/取消：这条线程到此为止，采样器也一起关掉（不然 pump 还在后台转）
            if (sampler != null) sampler.close();
            if (this.sampler == sampler) this.sampler = null;
            if (!cancelled) {
                Throwable cause = t.getCause() == null ? t : t.getCause();
                sampleError = cause.getMessage() == null ? cause.toString() : cause.getMessage();
                YardSiteLog.warn("选址图采样失败：" + cause);
            }
        }
    }

    /** 结构扫描（后台线程）：扫到一个就往 {@link #structures} 里塞一个，界面当帧就能画。 */
    private void publishStructures(SiteMapSampler sampler) {
        try {
            List<SiteStructureMarker> all = sampler.scanStructures(() -> cancelled, marker -> {
                if (!cancelled) structures.add(marker);
            });
            YardSiteLog.debug("结构候选扫描完成：" + all.size() + " 个（村庄随扫随画）");
        } catch (Throwable t) {
            if (!cancelled) YardSiteLog.warn("结构候选扫描失败：" + t);
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    protected void init() {
        // 沙盘阶段就后台读投影文件、算好落成要用的模型面/贴图色：点「确认并创建」时不再卡这一下
        SurfaceLooks.prewarm();
        // 原版村庄模板也在后台解析（读游戏 jar 里的 NBT）：第一栋村庄上画时不卡这一下
        CompletableFuture.runAsync(SiteVillageTemplates::prewarm);
        // 沙盘占满中间：只留一圈边给四个角的字和按钮
        this.mapSize = Math.min(this.width - 20, this.height - 56);
        this.mapX = (this.width - mapSize) / 2;
        this.mapY = Math.max(6, (this.height - mapSize) / 2 - 6);
        this.panelX = this.width - 12 - PANEL_W;
        this.panelH = Math.max(110, this.height - 34 - panelY);
        rebuildButtons();
    }

    /** 按钮从屏幕右下角往左排。 */
    private void rebuildButtons() {
        this.clearWidgets();
        int y = this.height - 26;
        int right = this.width - 10;
        // 大沙盘不给直接创建：先落到区块精读（一格 = 一个区块）把落点钉准，创建只在精读里点
        if (detailMode) {
            right = addButtonRight(right, y, 120, "yardsite.screen.button.create", b -> proceed());
            right = addButtonRight(right, y, 76, "yardsite.screen.button.backToSandbox", b -> backToSandbox(false));
        } else if (sandbox != null) {
            right = addButtonRight(right, y, 120, "yardsite.screen.button.detail", b -> enterDetailForCreate());
        }
        right = addButtonRight(right, y, 68, "yardsite.screen.button.resetView", b -> {
            SiteField field = active();
            if (field != null) terrain.resetView(field);
        });
        if (hasSelection) {
            right = addButtonRight(right, y, 72, "yardsite.screen.button.clearSelection", b -> clearSelection());
        }
        addButtonRight(right, y, 56, "yardsite.screen.button.back", b -> goBack());
    }

    /**
     * 从右往左放一颗按钮。
     *
     * <p>宽度取「最小宽度」和「文字宽度 + 16」里的大者：原来写死 120/76/68/72/56，中文刚好，
     * 英文（长 1.5～2 倍）会顶出按钮。最小宽度按中文那套留着，中文界面看起来不变。
     */
    private int addButtonRight(int right, int y, int minWidth, String key, Button.OnPress action) {
        Component text = Component.translatable(key);
        int width = Math.max(minWidth, this.font.width(text) + 16);
        int x = right - width;
        this.addRenderableWidget(Button.builder(text, action).bounds(x, y, width, 20).build());
        return x - 6;
    }

    @Override
    public void tick() {
        SiteMapSampler.View next = results.poll();
        if (next != null) {
            sandbox = next;
            terrain.setZoom(next.defaultZoom());
            rebuildButtons();
        }
        maybeRescanStructures();
    }

    /**
     * 大沙盘拖到远方之后补扫一次结构：村庄标记是「窗口中心 ± 半径」扫出来的，
     * 换了地方不重扫的话，新地方一栋村庄都不会显示。
     *
     * <p>只在中心挪出<b>整整一个半径</b>之后才触发（拖几十格不扫），并且有冷却 ——
     * 结构扫描要跑几秒，拖一路就扫一路会把采样线程饿着。
     */
    private void maybeRescanStructures() {
        if (!villages || detailMode || sandbox == null) return;
        SiteMapSampler s = sampler;
        if (s == null || structScanX == Integer.MIN_VALUE) return;
        long now = System.currentTimeMillis();
        if (now < structRescanAt) return;
        long dx = (long) sandbox.centerX() - structScanX;
        long dz = (long) sandbox.centerZ() - structScanZ;
        if (dx * dx + dz * dz < (long) radius * radius) return;
        structScanX = sandbox.centerX();
        structScanZ = sandbox.centerZ();
        structRescanAt = now + 2000L;
        // 旧标记全在新窗口外（不画），清掉再扫，列表不会越积越大
        structures.clear();
        try {
            CompletableFuture.runAsync(() -> publishStructures(s), scanExecutor);
        } catch (RuntimeException closing) {
            // 界面正在关：扫描线程已经停了，不用管
        }
    }

    // ── 两层视图 ────────────────────────────────────────────────────────

    /** 现在正在操作的那张图。 */
    private SiteField active() {
        if (detailMode && planner != null) return planner.field();
        return sandbox;
    }

    /** 过渡期间要淡出的那张图（进精读=大沙盘淡出，回大沙盘=精读淡出）。 */
    private SiteField outgoing() {
        if (System.currentTimeMillis() >= transitionEndAt) return null;
        return transitionToDetail ? sandbox : (planner == null ? null : planner.field());
    }

    /**
     * 进区块精读：一格 = 一个区块。
     *
     * @param auto true = 滚轮放大自动进入：按屏幕中心对齐、缩放按尺度匹配，只做交叉淡化
     */
    private void enterDetail(int blockX, int blockZ, boolean auto) {
        long now = System.currentTimeMillis();
        // 切层动画没播完就再点按钮/双击：忽略，免得四张图叠在一起
        if (now < transitionEndAt) return;
        // 旧沙盘这一帧的 pan 留给淡出的那张图；新精读从 0 开始（区块中心就在屏幕中心）
        transitionFromPanX = terrain.panX();
        transitionFromPanY = terrain.panY();
        SiteField oldField = active();
        int[] outCenter = oldField == null
                ? new int[]{blockX, blockZ} : centerBlock(oldField);
        transitionOutAnchorBlockX = outCenter[0];
        transitionOutAnchorBlockZ = outCenter[1];
        if (planner == null) {
            planner = new ChunkSitePlanner(context, blockX, blockZ, sandbox);
            planner.start();
        } else {
            planner.setCenter(blockX, blockZ);
        }
        detailMode = true;
        transitionToDetail = true;
        transitionAuto = auto;
        transitionEndAt = now + (auto ? AUTO_TRANSITION_MS : TRANSITION_MS);
        // 旧图（大沙盘）这一帧的几何冻进显存快照：过渡期间它只变透明，不用每帧重建
        // （见 SiteTerrainRenderer#freezeForTransition）
        terrain.freezeForTransition();
        SiteField field = planner.field();
        transitionZoomFrom = terrain.zoom();
        // 回沙盘的门槛跟这次进入时的尺度走：进入 5×，缩到等效 4× 左右就回，
        // 不用像以前那样一直缩到精读窗口整张都装进屏幕。
        autoBackZoom = backZoomThreshold(terrain.zoom(), field);
        // 新图从「和沙盘每方块像素一样」的缩放起步；自动衔接就停在这里，手动再推到默认缩放
        transitionMatchZoom = sandbox == null ? field.defaultZoom()
                : detailZoomFor(terrain.zoom(), sandbox, field);
        transitionZoomTo = auto ? transitionMatchZoom * AUTO_ENTER_DRIFT : field.defaultZoom();
        transitionWidthFrom = terrain.widthScale();
        transitionWidthTo = detailWidth;
        transitionAnchorBlockX = blockX;
        transitionAnchorBlockZ = blockZ;
        autoLockUntil = now + AUTO_LOCK_MS;
        detailEnteredAt = now;
        if (auto) {
            if (hasSelection) {
                // 保留玩家原来的选点，只把它折算到精读窗口的格子里
                selectedCellX = cellOfBlock(field, selectedX, field.centerX());
                selectedCellY = cellOfBlock(field, selectedZ, field.centerZ());
            } else {
                int center = field.fine() / 2;
                selectAt(center, center);
                selectionFromAuto = true;
            }
        } else {
            int center = field.fine() / 2;
            selectAt(center, center);
            selectionFromAuto = false;
        }
        YardSiteLog.debug("进入区块精读（" + (auto ? "自动" : "手动") + "）：中心 " + blockX + "," + blockZ
                + "（区块 " + Math.floorDiv(blockX, 16) + "," + Math.floorDiv(blockZ, 16) + "）"
                + "，窗口半径 " + (planner == null ? ChunkSitePlanner.RADIUS : planner.radius()) + " 区块，缩放 "
                + String.format(java.util.Locale.ROOT, "%.2f", transitionZoomTo));
        rebuildButtons();
    }

    /**
     * 大沙盘那颗主按钮：带当前落点进小沙盘；一个点都没选就用图心（原版出生点猜测位置）。
     * 进层后中心落在哪、落点就在哪，所以这条路径一定有一个钉在区块上的落点。
     */
    private void enterDetailForCreate() {
        SiteField field = active();
        if (field == null) return;
        enterDetail(hasSelection ? selectedX : field.centerX(),
                hasSelection ? selectedZ : field.centerZ(), false);
    }

    /**
     * 回大沙盘。自动返回时保留玩家选点（自动补的那个落点清掉）；手动按钮仍按旧行为清空选点。
     */
    private void backToSandbox(boolean auto) {
        long now = System.currentTimeMillis();
        if (now < transitionEndAt) return;
        SiteField detail = planner == null ? null : planner.field();
        float centerX;
        float centerZ;
        if (detail != null) {
            // 用「连续中心」而不是取整后的区块中心：精读中心停在两区块之间时，
            // 差的那半格（最多 8 个方块）会让回沙盘的一瞬间横跳。
            // 中心从规划器直接拿（和拖动、夹紧同一套换算），不再靠 originShift 反推。
            if (planner != null) {
                centerX = planner.continuousCenterX();
                centerZ = planner.continuousCenterZ();
            } else {
                float halfSpan = (detail.fine() - 1) * (float) detail.step() * 0.5F;
                centerX = detail.centerX() - detail.originShiftX() * halfSpan;
                centerZ = detail.centerZ() - detail.originShiftY() * halfSpan;
            }
            if (sandbox != null) {
                // 窗口化之后没有边界了：把大沙盘的窗口中心直接挪到精读看到的地方，
                // 切层结束就是「同一个位置、换了个尺度」，不再需要把锚点夹回旧网格里。
                sandbox.centerOnBlock(centerX, centerZ);
            }
        } else {
            centerX = sandbox == null ? 0.0F : sandbox.centerX();
            centerZ = sandbox == null ? 0.0F : sandbox.centerZ();
        }
        detailMode = false;
        transitionToDetail = false;
        transitionAuto = auto;
        transitionEndAt = now + (auto ? AUTO_TRANSITION_MS : TRANSITION_MS);
        // 旧图（精读窗口）冻进显存快照，过渡期间不再每帧重建
        terrain.freezeForTransition();
        transitionZoomFrom = terrain.zoom();
        transitionMatchZoom = sandbox == null ? terrain.zoom()
                : sandboxZoomFor(terrain.zoom(), sandbox, detail);
        transitionZoomTo = auto ? transitionMatchZoom * AUTO_BACK_DRIFT
                : (sandbox == null ? terrain.zoom() : sandbox.defaultZoom());
        transitionWidthFrom = terrain.widthScale();
        transitionWidthTo = sandboxWidth;
        transitionFromPanX = 0.0F;
        transitionFromPanY = 0.0F;
        transitionAnchorBlockX = centerX;
        transitionAnchorBlockZ = centerZ;
        autoLockUntil = now + AUTO_LOCK_MS;
        if (auto) {
            if (selectionFromAuto) {
                hasSelection = false;
            } else if (hasSelection && sandbox != null) {
                selectedCellX = cellOfBlock(sandbox, selectedX, sandbox.centerX());
                selectedCellY = cellOfBlock(sandbox, selectedZ, sandbox.centerZ());
            }
        } else {
            hasSelection = false;
        }
        selectionFromAuto = false;
        rebuildButtons();
    }

    /** 沙盘跨度（世界方块）。自动衔接只在窗口装得下时开。 */
    private static float spanOf(SiteField field) {
        return (field.fine() - 1) * (float) field.step();
    }

    /** 让精读屏幕上的「每方块像素」和沙盘一致时的缩放。 */
    private float detailZoomFor(float sandboxZoom, SiteField sandbox, SiteField detail) {
        if (sandbox == null || detail == null) return 2.0F;
        float sandboxSpan = spanOf(sandbox);
        float detailSpan = spanOf(detail);
        if (sandboxSpan <= 0.0F) return detail.defaultZoom();
        float ratio = detailSpan / sandboxSpan;
        float widthRatio = sandboxWidth / Math.max(0.01F, detailWidth);
        return Mth.clamp(sandboxZoom * ratio * widthRatio, 1.05F, 12.0F);
    }

    /** 让沙盘屏幕上的「每方块像素」和精读一致时的缩放。 */
    private float sandboxZoomFor(float detailZoom, SiteField sandbox, SiteField detail) {
        if (sandbox == null) return terrain.zoom();
        if (detail == null) return sandbox.defaultZoom();
        float sandboxSpan = spanOf(sandbox);
        float detailSpan = spanOf(detail);
        if (detailSpan <= 0.0F) return sandbox.defaultZoom();
        float ratio = sandboxSpan / detailSpan;
        float widthRatio = detailWidth / Math.max(0.01F, sandboxWidth);
        return Mth.clamp(detailZoom * ratio * widthRatio, 0.6F, 12.0F);
    }

    /**
     * 精读缩放折成大沙盘口径，<b>不夹在缩放上限里</b>：只用来比门槛，不能拿去设 zoom。
     *
     * <p>为什么不复用 {@link #sandboxZoomFor}：那个会把结果夹进 0.6~12（要拿去设真实缩放），
     * 而史诗地形跨度是精读窗口的七八倍，折出来的等效值轻松超过 12 —— 一夹就永远够不到门槛，
     * 表现就是「小沙盘缩到最小也回不到大沙盘」。
     */
    private float sandboxZoomEquivalent(float detailZoom, SiteField detail) {
        if (sandbox == null || detail == null) return detailZoom;
        float detailSpan = spanOf(detail);
        if (detailSpan <= 0.0F) return detailZoom;
        float ratio = spanOf(sandbox) / detailSpan;
        float widthRatio = detailWidth / Math.max(0.01F, sandboxWidth);
        return detailZoom * ratio * widthRatio;
    }

    private boolean autoDetailAllowed() {
        return sandbox != null;
    }

    /**
     * 自动进精读的 zoom 门槛：按「这一屏铺多少格方块」折算成当前沙盘的 zoom。
     *
     * <p>常规沙盘（跨度 4000）折出来正好是老的 5.0；史诗地形跨度 8000 折成 10，
     * 跨度再大也不超过 11（缩放上限 12 留一格余量），保证滚到底一定够得到。
     */
    private float autoEnterZoom() {
        if (sandbox == null) return 5.0F;
        float span = spanOf(sandbox);
        if (span <= 0.0F) return 5.0F;
        float zoom = span / AUTO_ENTER_BLOCKS;
        return Mth.clamp(zoom, Math.min(AUTO_ENTER_ZOOM_MIN, 11.0F), 11.0F);
    }

    /**
     * 回沙盘门槛（沙盘口径的 zoom）：进入时的 0.8 倍，但夹在「精读自身缩到
     * {@link #AUTO_BACK_DETAIL_ZOOM} 对应的沙盘缩放」和它的 6 倍之间。
     *
     * <p>下面的下限是可达性保证：精读的最小 zoom 是 0.6，等效沙盘缩放最小只有
     * {@code 0.6 × 沙盘跨度 / 精读跨度}，门槛必须不小于它的一半左右才点得着。
     */
    private float backZoomThreshold(float sandboxZoom, SiteField detail) {
        float scaled = sandboxZoom * AUTO_BACK_RATIO;
        if (sandbox == null || detail == null) return Mth.clamp(scaled, 1.10F, 6.0F);
        float spanRatio = spanOf(sandbox) / Math.max(1.0F, spanOf(detail));
        float floor = Math.max(1.10F, AUTO_BACK_DETAIL_ZOOM * spanRatio);
        return Mth.clamp(scaled, floor, 6.0F * Math.max(1.0F, spanRatio));
    }

    /** 屏幕中心那一格对应的方块坐标；点不到就用图心（沙盘还没采到中心时）。 */
    private int[] centerBlock(SiteField field) {
        double cx = mapX + mapSize / 2.0;
        double cy = mapY + mapSize / 2.0;
        if (terrain.pick(field, cx, cy, mapX, mapY, mapSize)) {
            return new int[]{blockForCell(field, terrain.pickCellX, true),
                    blockForCell(field, terrain.pickCellY, false)};
        }
        return new int[]{field.centerX(), field.centerZ()};
    }

    /**
     * 滚轮放大到顶前先把精读中心采起来：真正切层时中心区块已经就绪，不会看到一块空洞。
     * 0.60×（约 3.0×）就开始采：从 3.0 到 5.0 还有几格滚轮的时间，精读窗口中心的高度图
     * 基本采完，切过去时柱子是「已经在那里」而不是一边切一边长出来。
     */
    private void maybePrefetch() {
        if (detailMode || planner != null || !autoDetailAllowed()) return;
        if (System.currentTimeMillis() < transitionEndAt) return;
        if (terrain.zoom() < autoEnterZoom() * 0.60F) return;
        SiteField field = active();
        if (field == null) return;
        int[] block = centerBlock(field);
        planner = new ChunkSitePlanner(context, block[0], block[1], sandbox);
        planner.start();
        YardSiteLog.debug("预采样区块精读：中心 " + block[0] + "," + block[1]);
    }

    /** 滚轮后的自动换层：放大到阈值进精读、缩小到阈值回沙盘。 */
    private void maybeAutoSwitch() {
        long now = System.currentTimeMillis();
        if (now < autoLockUntil || now < transitionEndAt) return;
        if (!detailMode) {
            if (!autoDetailAllowed()) return;
            SiteField field = active();
            if (field == null || terrain.zoom() < autoEnterZoom()) return;
            int[] block = centerBlock(field);
            enterDetail(block[0], block[1], true);
        } else {
            // 换算成大沙盘口径再比：精读 zoom 直接比 1.15 会缩过头
            SiteField detail = planner == null ? null : planner.field();
            float equivalent = sandbox == null
                    ? terrain.zoom() : sandboxZoomEquivalent(terrain.zoom(), detail);
            if (equivalent > autoBackZoom) return;
            if (now - detailEnteredAt < AUTO_MIN_HOLD_MS) return;
            backToSandbox(true);
        }
    }

    /**
     * 拖动视图：<b>两张图都挪「窗口中心」</b>（世界坐标）。
     *
     * <p>2026-11-27 之前大沙盘是「像素平移画面」——图只有 ±半径那么大，拖出去就是空白，
     * 所以那其实是条硬边界。现在大沙盘也是圆形窗口、按需采样（见 {@link SiteMapSampler}），
     * 拖动就是换地方看地形，没有边界。
     */
    private void dragView(double dragX, double dragY) {
        SiteField field = active();
        if (field == null) return;
        terrain.dragToCells(field, mapSize, dragX, dragY, dragOut);
        // dragToCells 给的是「细格」位移；窗口中心按「柱子」算（大沙盘一根柱 = 2 个细格）
        int per = Math.max(1, field.perColumn());
        field.moveCenterByColumn(dragOut[0] / per, dragOut[1] / per);
    }

    // ── 渲染 ────────────────────────────────────────────────────────────

    @Override
    public void renderBackground(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.renderBackground(g, mouseX, mouseY, partialTick);
        // 纯色底：圆形窗口的遮罩（SiteTerrainRenderer#drawWindowMask）圆外铺的就是这个色，
        // 两边必须是同一个值 —— 否则圆边会出现一圈色差。也用不透明色：遮罩必须能盖住
        // 「几何里有、窗口外」的柱子，透一点就会漏出残影。
        g.fill(0, 0, this.width, this.height, SiteTerrainRenderer.WINDOW_MASK_COLOR);
        // 沙盘画在背景这一层：按钮和字都在它上面，不会被挡
        long mapStart = System.nanoTime();
        drawMap(g, mouseX, mouseY);
        SiteFrameStats.mapNs = System.nanoTime() - mapStart;
        backdropDrawn = true;
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        long screenStart = System.nanoTime();
        SiteFrameStats.beginFrame(screenStart);
        this.lastMouseX = mouseX;
        this.lastMouseY = mouseY;
        // 1.20.2 起框架会在 render 之前自己调 renderBackground；1.20.1 的 Screen 里没有这一下，
        // 不补的话沙盘整层都不会画（画面上只剩上一张界面的残影），落成动画也不会推进。
        if (!backdropDrawn) {
            renderBackground(g, mouseX, mouseY, partialTick);
        }
        backdropDrawn = false;
        // 村庄面片必须在客户端主线程建（要查烘焙模型和贴图平均色），每帧一栋，
        // 没建好的先画地图色盒子 —— 绝不阻塞画面
        long pumpStart = System.nanoTime();
        SiteVillageTemplates.pumpMeshes(1);
        // 地物面片（树/蘑菇/珊瑚）同一套规矩：主线程分帧建，建好前画地图色盒子
        SitePropMeshes.pump(2);
        SiteFrameStats.pumpNs = System.nanoTime() - pumpStart;
        super.render(g, mouseX, mouseY, partialTick);
        // 面板画在沙盘之后：它盖住右边一小块，但那一小块以外的转视角、选点、吸管都照常
        drawEditPanel(g, mouseX, mouseY);
        drawTopLeft(g);
        drawProgress(g);
        drawBottomLeft(g);
        if ((hoverHit || terrain.markerAt(mouseX, mouseY) != null)
                && !pointerInPanel(mouseX, mouseY)) {
            drawHover(g, mouseX, mouseY);
        }
        SiteFrameStats.endFrame(System.nanoTime() - screenStart);
    }

    private void drawMap(GuiGraphics g, int mouseX, int mouseY) {
        SiteField field = active();
        if (field == null) {
            drawNotice(g);
            return;
        }
        if (hasSelection && field != null) {
            // 窗口中心会随拖动挪（两张图都是），落点要按存下的方块坐标重新折算成格子，
            // 标记才不会飘；跑出窗口就传 -1（不画），别把它顶在窗口边上。
            selectedCellX = cellInWindow(field, selectedX, field.centerX());
            selectedCellY = cellInWindow(field, selectedZ, field.centerZ());
        }

        long now = System.currentTimeMillis();
        SiteField fading = outgoing();
        boolean transitioning = fading != null;
        float ease = 1.0F;
        float p = 1.0F;
        if (transitioning) {
            int duration = transitionAuto ? AUTO_TRANSITION_MS : TRANSITION_MS;
            p = 1.0F - Mth.clamp((transitionEndAt - now) / (float) duration, 0.0F, 1.0F);
            // smootherstep：起止的加速度都是 0，换图不会在头尾突然「顿」一下
            ease = p * p * p * (p * (p * 6.0F - 15.0F) + 10.0F);
        } else if (transitionZoomTo > 0.0F || transitionWidthTo >= 0.0F) {
            // 过渡刚结束：把持久相机落到新图的值上，并把 pan 定下来
            float settleWidth = transitionWidthTo >= 0.0F ? transitionWidthTo : currentWidth();
            if (transitionZoomTo > 0.0F) {
                terrain.setZoom(transitionZoomTo);
                terrain.setWidthScale(settleWidth);
                if (transitionToDetail || sandbox == null) {
                    terrain.setPan(0.0, 0.0);
                } else {
                    terrain.panToBlock(sandbox, transitionAnchorBlockX, transitionAnchorBlockZ,
                            mapSize, transitionZoomTo, settleWidth, panScratch);
                    terrain.setPan(panScratch[0], panScratch[1]);
                }
                transitionZoomTo = 0.0F;
            }
            if (transitionWidthTo >= 0.0F) {
                terrain.setWidthScale(transitionWidthTo);
                transitionWidthTo = -1.0F;
            }
        }
        // 手动切层保留推近感；自动衔接给一个很小的「呼吸式」推近再回原位：
        // 两张图尺度仍然对齐，但画面像镜头在动，不像两张图硬切。
        if (transitioning && transitionAuto) {
            terrain.setZoomBoost(1.0F + 0.03F * (float) Math.sin(Math.PI * p));
        } else if (transitioning) {
            terrain.setZoomBoost(0.84F + 0.16F * ease);
        } else {
            terrain.setZoomBoost(1.0F);
        }

        hoverHit = !transitioning && pickAt(field, mouseX, mouseY);
        if (hoverHit) {
            hoverCellX = terrain.pickCellX;
            hoverCellY = terrain.pickCellY;
        }
        int hoverColumn = hoverHit ? terrain.columnOf(field, hoverCellX, hoverCellY) : -1;
        int selCellX = hasSelection ? selectedCellX : -1;
        int selCellY = hasSelection ? selectedCellY : -1;

        terrain.setStructureMarkers(structures, showStructures);
        terrain.setMicroTiles(true);
        terrain.setShowProps(showProps);
        terrain.setInstantColumns(transitioning && transitionAuto);

        // ── 不裁面板，窗口由圆形遮罩负责 ──────────────────────────────────
        // 2026-11-27 23:2x：这里曾经用 scissor 裁到 panel 方块，结果地图变成屏幕正中一块
        // 方形、两侧留黑（作者：「地形该铺满整屏」）。scissor 只能裁矩形，而我们的窗口是圆的。
        // 现在地形照常铺满整屏，「窗口」由 SiteTerrainRenderer 每帧画在地形之后的
        // 屏幕空间遮罩负责（圆外盖回底色、圆沿渐隐）—— 那才真正「裁剪按窗口来」。

        if (transitioning) {
            // 两张图各用各的缩放/柱宽/平移：旧图保持自己的尺度淡出，新图按匹配好的尺度淡入。
            // 自动衔接的缩放用 ease-out（起始速度最大、越来越慢）：用户滚轮的缩放手感是连续的，
            // 切层后镜头顺着原方向继续推/拉一小段（AUTO_*_DRIFT）再停，而不是戛然而止。
            float zoomEase = transitionAuto ? 1.0F - (1.0F - p) * (1.0F - p) * (1.0F - p) : ease;
            float incomingZoom = Mth.lerp(zoomEase, transitionMatchZoom, transitionZoomTo);
            float incomingWidth = transitionWidthTo >= 0.0F
                    ? transitionWidthTo : (transitionToDetail ? detailWidth : sandboxWidth);
            float outZoom = transitionZoomFrom;
            float outWidth = transitionWidthFrom;
            float outPanX;
            float outPanY;
            float inPanX;
            float inPanY;
            if (transitionToDetail) {
                // 旧沙盘也每帧按锚点重算 pan：自动衔接有一点点推近，不重算的话
                // 推近会以图心为轴，边界处的世界点会漂。
                if (sandbox != null) {
                    terrain.panToBlock(sandbox, transitionOutAnchorBlockX,
                            transitionOutAnchorBlockZ,
                            mapSize, outZoom, outWidth, panScratch);
                    outPanX = panScratch[0];
                    outPanY = panScratch[1];
                } else {
                    outPanX = transitionFromPanX;
                    outPanY = transitionFromPanY;
                }
                inPanX = 0.0F;
                inPanY = 0.0F;
            } else {
                outPanX = 0.0F;
                outPanY = 0.0F;
                if (sandbox == null) {
                    inPanX = 0.0F;
                    inPanY = 0.0F;
                } else {
                    terrain.panToBlock(sandbox, transitionAnchorBlockX, transitionAnchorBlockZ,
                            mapSize, incomingZoom, incomingWidth, panScratch);
                    inPanX = panScratch[0];
                    inPanY = panScratch[1];
                }
            }
            float outHeight = transitionAuto ? 1.0F : 1.0F - 0.55F * ease;
            float inHeight = transitionAuto ? 1.0F : 0.45F + 0.55F * ease;
            float outAlpha;
            float inAlpha;
            if (transitionAuto) {
                // 真交叉淡化 + 快速淡出：新图整张先画在底下（从头就看得见），旧图压在上面
                // 按 (1-p)² 掉得很快 —— 前 1/3 就淡掉一半，不会像 smootherstep 那样
                // 先按着不动再慢吞吞地换图。
                outAlpha = (1.0F - p) * (1.0F - p);
                inAlpha = 1.0F;
            } else {
                outAlpha = 1.0F - ease;
                inAlpha = ease;
            }
            if (transitionAuto) {
                terrain.render(g, field, mapX, mapY, mapSize, now, hoverColumn, selCellX, selCellY,
                        incomingZoom, incomingWidth, inPanX, inPanY, inAlpha, inHeight);
                // 旧图淡完就不用再画一遍整张图了（512 档的大沙盘一帧好几个毫秒）
                if (outAlpha > 0.02F) {
                    // 告诉渲染器「这一笔是正在淡出的旧图」：它有一份显存快照就只画快照
                    terrain.setOutgoingPass(true);
                    terrain.render(g, fading, mapX, mapY, mapSize, now, -1, -1, -1,
                            outZoom, outWidth, outPanX, outPanY, outAlpha, outHeight);
                    terrain.setOutgoingPass(false);
                }
            } else {
                terrain.setOutgoingPass(true);
                terrain.render(g, fading, mapX, mapY, mapSize, now, -1, -1, -1,
                        outZoom, outWidth, outPanX, outPanY, outAlpha, outHeight);
                terrain.setOutgoingPass(false);
                terrain.render(g, field, mapX, mapY, mapSize, now, hoverColumn, selCellX, selCellY,
                        incomingZoom, incomingWidth, inPanX, inPanY, inAlpha, inHeight);
            }
        } else {
            terrain.render(g, field, mapX, mapY, mapSize, now, hoverColumn, selCellX, selCellY,
                    terrain.zoom(), currentWidth(), terrain.panX(), terrain.panY(), 1.0F, 1.0F);
        }
        terrain.setZoomBoost(1.0F);
        terrain.setInstantColumns(false);
        terrain.setOutgoingPass(false);
        // 过渡结束：放掉旧图那份显存快照（重复调用无害）
        if (!transitioning && terrain.hasSnapshot()) {
            terrain.clearSnapshot();
        }
    }

    /** 图还没开始往外长（正在定位出生点、建噪声）时中间放一行字，进度在右边。 */
    private void drawNotice(GuiGraphics g) {
        int centerX = this.width / 2;
        int centerY = this.height / 2;
        if (sampleError != null) {
            drawCentered(g, tr("yardsite.screen.notice.failed", sampleError), centerX, centerY - 20, 0xFFFF8A80);
            drawCentered(g, tr("yardsite.screen.notice.failedHint"),
                    centerX, centerY - 6, TEXT_SUB);
            return;
        }
        drawCentered(g, tr("yardsite.screen.notice.locating"), centerX, centerY - 6, 0xFFE8E8F0);
    }

    /**
     * 左上角：标题 + 当前视图 + 操作说明。
     *
     * <p>操作说明按可用宽度折行（英文比中文长得多，原来那一行会顶到屏幕外）：
     * 折出来几行，编辑模式那句就往下顺几行，不重叠。
     */
    private void drawTopLeft(GuiGraphics g) {
        SiteField field = active();
        g.drawString(this.font, tr(detailMode ? "yardsite.screen.title.detail" : "yardsite.screen.title.sandbox"),
                8, 6, GOLD, true);
        String center = field == null ? ""
                : tr("yardsite.screen.sub.center", field.centerX(), field.centerZ());
        String sub = detailMode
                ? tr("yardsite.screen.sub.detail", context.options().seed(),
                        planner == null ? ChunkSitePlanner.RADIUS : planner.radius(), center)
                : tr("yardsite.screen.sub.sandbox", context.options().seed(), radius, center);
        g.drawString(this.font, sub, 8, 18, TEXT_SUB, true);

        int maxWidth = Math.max(120, this.width - 20);
        int y = 30;
        List<String> hints = new ArrayList<>(3);
        wrapLines(tr(detailMode ? "yardsite.screen.hint.detail" : "yardsite.screen.hint.sandbox"),
                maxWidth, hints);
        for (String line : hints) {
            g.drawString(this.font, line, 8, y, TEXT_HINT, true);
            y += 10;
        }
        // 史诗地形下没有村庄图层，提示里就不提 L 了
        g.drawString(this.font, villages
                        ? tr("yardsite.screen.hint.layers",
                        tr(showStructures ? "yardsite.screen.toggle.on" : "yardsite.screen.toggle.off"),
                        tr(showProps ? "yardsite.screen.toggle.on" : "yardsite.screen.toggle.off"))
                        : tr("yardsite.screen.hint.layers.novillage",
                        tr(showProps ? "yardsite.screen.toggle.on" : "yardsite.screen.toggle.off")),
                8, y, TEXT_HINT, true);
        y += 10;
        if (editMode) {
            y += 1;
            List<String> editHints = new ArrayList<>(2);
            wrapLines(tr(eyedropper ? "yardsite.screen.hint.edit.pick" : "yardsite.screen.hint.edit.normal"),
                    maxWidth, editHints);
            for (String line : editHints) {
                g.drawString(this.font, line, 8, y, GOLD, true);
                y += 10;
            }
        }
        // 结构模式的状态行：正常情况是可选装饰（structure.showInfo，默认关）；
        // 读不了文件 / 没设置文件是"配错了"，不受开关控制，一定显示，不然作者只会看到图上没框。
        if (SchematicStructure.enabled()) {
            Schematic schematic = SchematicStructure.get();
            boolean problem = schematic == null;
            if (problem || YardSiteConfig.STRUCTURE_SHOW_INFO.get()) {
                y += 2;
                String line;
                if (problem) {
                    // 一份文件都没有 ≠ 文件读不了：前者要告诉作者该往哪放，后者才是"这个文件有问题"
                    line = SchematicStructure.missing()
                            ? tr("yardsite.screen.structure.missing")
                            : tr("yardsite.screen.structure.error", SchematicStructure.lastError());
                } else {
                    SchematicTransform transform = SchematicStructure.transform();
                    line = tr("yardsite.screen.structure.info", schematic.name,
                            transform.width(schematic.sizeX, schematic.sizeZ),
                            transform.depth(schematic.sizeX, schematic.sizeZ),
                            schematic.sizeY, transform.describe());
                }
                drawTrimmed(g, line, 8, y, maxWidth, problem ? 0xFFFF8A80 : GOLD);
            }
        }
    }

    /** 右上角一行状态 + 屏幕右边缘一根细竖条。 */
    private void drawProgress(GuiGraphics g) {
        SiteField field = active();
        int total = field == null ? 1 : Math.max(1, field.progressTotal());
        int done = field == null ? 0 : Math.min(field.progress(), total);
        int barW = 4;
        // 编辑模式的面板占了右边，竖条挪到面板左边，别压在面板底下
        int barX = editMode ? panelX - barW - 4 : this.width - barW - 4;
        int barTop = 44;
        int barBottom = this.height - 40;
        g.fill(barX, barTop, barX + barW, barBottom, 0x50FFFFFF);
        g.fill(barX, barTop, barX + barW, barTop + (barBottom - barTop) * done / total, GOLD);

        String line;
        if (sampleError != null) {
            line = tr("yardsite.screen.progress.error");
        } else if (field == null) {
            line = tr("yardsite.screen.progress.prepare");
        } else if (field.full()) {
            line = tr(detailMode ? "yardsite.screen.progress.done.detail"
                    : "yardsite.screen.progress.done.sandbox", field.biomes().size());
        } else {
            line = tr(detailMode ? "yardsite.screen.progress.running.detail"
                            : "yardsite.screen.progress.running.sandbox",
                    done * 100 / total,
                    Math.max(0L, (System.currentTimeMillis() - startedAt) / 1000L),
                    field.biomes().size());
        }
        int right = editMode ? barX - 4 : this.width - 14;
        drawTrimmedRight(g, line, right, 6, this.width / 2,
                sampleError != null ? 0xFFFF8A80 : TEXT_SUB);
    }

    // ── 编辑模式面板 ────────────────────────────────────────────────────

    /**
     * 面板上一个可点区域。自定义控件（开关、页签、工具、色块）都在画的这一帧登记进来，
     * 点击时按登记的矩形命中 —— 只有面板会盖住的那一小块沙盘点不到，其余照常。
     */
    private record Hotspot(int x, int y, int w, int h, Runnable action) {}

    /** 这一帧鼠标位置（chip 画的时候要知道有没有压着）。 */
    private double uiMouseX;
    private double uiMouseY;

    /** 当前这一层用的柱子宽度。 */
    private float currentWidth() {
        return detailMode ? detailWidth : sandboxWidth;
    }

    /** 右上角「编辑模式」开关：打开才看得见柱子宽度和取色工具。 */
    private void toggleEditMode() {
        editMode = !editMode;
        if (!editMode) {
            eyedropper = false;
            colorTarget = null;
            dragTarget = DRAG_NONE;
            terrain.setHighlightBiome(null);
            SiteEditorPrefs.save();
        }
    }

    /**
     * 画编辑 UI：开关一直在，打开后再画右边那块面板。
     *
     * <p>面板分三页 —— 「视图参数」放两根柱子宽度 + 工具 + 已改过的群系、「调色」放取色方块、
     * 「地物」放每种地物的密度/大小。分页是因为界面高度按 GUI 缩放算下来常常只有一百多格，
     * 一屏放不下全部还压住太多沙盘。
     */
    private void drawEditPanel(GuiGraphics g, int mouseX, int mouseY) {
        this.uiMouseX = mouseX;
        this.uiMouseY = mouseY;
        this.hotspots.clear();
        this.propFields.clear();
        this.propsListRect[2] = 0;
        this.sandboxSliderRect[2] = 0;
        this.detailSliderRect[2] = 0;
        this.hueRect[2] = 0;
        this.svRect[2] = 0;

        int toggleW = 74;
        int toggleX = this.width - 12 - toggleW;
        this.toggleRect[0] = toggleX;
        this.toggleRect[1] = 15;
        this.toggleRect[2] = toggleW;
        this.toggleRect[3] = 14;
        chip(g, toggleX, 15, toggleW, 14,
                tr(editMode ? "yardsite.editor.toggle.on" : "yardsite.editor.toggle"),
                this::toggleEditMode, editMode);
        if (!editMode) return;

        // 卡片按这一页需要的内容高度来（撑到底会把右边一大片沙盘白白盖住）；窗口太矮就压缩
        int want = switch (panelTab) {
            case TAB_COLOR -> 238;
            case TAB_PROPS, TAB_STRUCT -> this.height - 34 - panelY;
            default -> SiteEditorPrefs.customCount() > 0 ? 192 : 164;
        };
        this.panelH = Math.min(want, this.height - 34 - panelY);
        g.fill(panelX, panelY, panelX + PANEL_W, panelY + panelH, 0xE612141B);
        g.fill(panelX, panelY, panelX + PANEL_W, panelY + 1, 0x4DFFFFFF);
        int tabW = (PANEL_W - 22) / 4;
        chip(g, panelX + 4, panelY + 4, tabW, 13, tr("yardsite.editor.tab.view"),
                () -> panelTab = TAB_VIEW, panelTab == TAB_VIEW);
        chip(g, panelX + 6 + tabW, panelY + 4, tabW, 13, tr("yardsite.editor.tab.color"),
                () -> panelTab = TAB_COLOR, panelTab == TAB_COLOR);
        chip(g, panelX + 8 + tabW * 2, panelY + 4, tabW, 13, tr("yardsite.editor.tab.props"),
                () -> {
                    panelTab = TAB_PROPS;
                    // 打开这一页时默认对着「现在看的这张图」，改完立刻能看见效果
                    propTargetDetail = detailMode;
                }, panelTab == TAB_PROPS);
        chip(g, panelX + 10 + tabW * 3, panelY + 4, tabW, 13, tr("yardsite.editor.tab.struct"),
                () -> panelTab = TAB_STRUCT, panelTab == TAB_STRUCT);

        if (panelTab == TAB_VIEW) {
            drawViewTab(g, panelY + 23);
        } else if (panelTab == TAB_COLOR) {
            drawColorTab(g, panelY + 23);
        } else if (panelTab == TAB_PROPS) {
            drawPropsTab(g, panelY + 23);
        } else {
            drawStructTab(g, panelY + 23);
        }
    }

    /** 「视图参数」页：两根柱子宽度滑条（大沙盘/精读各一根）+ 工具切换 + 已改过的群系。 */
    private void drawViewTab(GuiGraphics g, int y) {
        int x = panelX + 8;
        int innerW = PANEL_W - 16;
        int bottom = panelY + panelH - 4;
        drawTrimmed(g, tr("yardsite.editor.title.width"), x, y, innerW, GOLD);
        y += 12;
        drawSlider(g, sandboxSliderRect, x, y, tr("yardsite.editor.slider.sandbox"), sandboxWidth, detailMode);
        y += 24;
        drawSlider(g, detailSliderRect, x, y, tr("yardsite.editor.slider.detail"), detailWidth, !detailMode);
        y += 24;
        if (y + 10 <= bottom) {
            drawTrimmed(g, tr(detailMode ? "yardsite.editor.widthHint.top"
                    : "yardsite.editor.widthHint.bottom"), x, y, innerW, TEXT_HINT);
            y += 14;
        }
        if (y + 26 > bottom) return;
        g.drawString(this.font, tr("yardsite.editor.tools"), x, y, GOLD, true);
        y += 12;
        int half = (innerW - 4) / 2;
        chip(g, x, y, half, 14, tr("yardsite.editor.tool.select"), () -> eyedropper = false, !eyedropper);
        chip(g, x + half + 4, y, half, 14, tr("yardsite.editor.tool.pick"), () -> eyedropper = true, eyedropper);
        y += 18;
        if (y + 10 > bottom) return;
        drawTrimmed(g, tr("yardsite.editor.altHint"), x, y, innerW, TEXT_HINT);
        y += 13;
        int count = SiteEditorPrefs.customCount();
        if (y + 11 > bottom) return;
        String title = tr("yardsite.editor.changed", count);
        g.drawString(this.font, title, x, y, TEXT_SUB, true);
        List<ResourceLocation> ids = SiteEditorPrefs.orderedIds();
        int chipX = Math.min(x + this.font.width(title) + 6, panelX + PANEL_W - 8 - 12 * 9);
        int shown = 0;
        for (ResourceLocation id : ids) {
            Integer rgb = SiteEditorPrefs.colorOf(id);
            if (rgb == null) continue;
            if (chipX + 11 > panelX + PANEL_W - 8) break;
            int px = chipX;
            int py = y - 1;
            g.fill(px, py, px + 11, py + 10, 0xFF000000 | rgb);
            if (id.equals(colorTarget)) outline(g, px - 1, py - 1, 13, 12, GOLD);
            hotspots.add(new Hotspot(px - 2, py - 2, 15, 14, () -> focusBiome(id, naturalRgb(id))));
            chipX += 13;
            shown++;
        }
        if (ids.size() > shown && chipX + 14 <= panelX + PANEL_W - 6) {
            g.drawString(this.font, "+" + (ids.size() - shown), chipX + 2, y, TEXT_HINT, true);
        }
        y += 15;
        if (count > 0 && y + 14 <= bottom) {
            chip(g, x, y, 60, 14, tr("yardsite.editor.resetAll"), () -> {
                SiteEditorPrefs.clearAll();
                colorTarget = null;
                terrain.setHighlightBiome(null);
            }, false);
            drawTrimmed(g, tr("yardsite.editor.saved"), x + 66, y + 3, innerW - 66, TEXT_HINT);
        }
    }

    // ── 地物页：每种地物的密度 / 大小 ──────────────────────────────────

    /** 地物页里一行的高度（一行：色块 + 名字 + 密度框 + 大小框）。 */
    private static final int PROP_ROW_H = 17;
    /** 数值框的宽高（列头上写「密度 / 大小」，框里只放数值）。 */
    private static final int PROP_FIELD_W = 40;
    private static final int PROP_FIELD_H = 13;
    /** 一个数值框：哪一个（种类下标 + 轴）。轴 0 = 密度，1 = 大小。 */
    private record PropField(int[] rect, int style, int axis) {}

    // ── 结构页：村庄房型的随机池 + 每栋大小 ────────────────────────────

    /** 结构页一行的高度（左边缩略图 40 + 行距）。 */
    private static final int STRUCT_ROW_H = 44;
    /** 缩略图的边长。 */
    private static final int STRUCT_THUMB = 40;
    /** 当前看的是哪一类村庄（{@link SiteLandmarkModels.VillageType} 下标）。 */
    private int structType = SiteLandmarkModels.VillageType.PLAINS.ordinal();
    private int structScroll;
    private final int[] structListRect = new int[4];
    /** 这一帧每行的大小滑条（命中用；每帧重建）。 */
    private final List<StructRow> structRows = new ArrayList<>();
    private record StructRow(int[] rect, SiteLandmarkModels.VillageType type,
                             SiteVillageTemplates.House house) {}
    /** 正在拖的那一行（拖的是哪栋房子，滚动列表也不会拖错行）。 */
    @org.jetbrains.annotations.Nullable
    private StructRow structDragRow;
    private final int[] structDragRect = new int[4];

    /**
     * 「地物」页：上面切换「大沙盘 / 区块精读」，下面一张可滚动的清单 ——
     * 每种地物一行，左边是色块和名字，右边两个<b>数值框</b>（密度、大小）。
     *
     * <p>倍数不再用滑条拖：点一下框直接键入数字（回车/点别处确认，Esc 取消），
     * 拖滑条不好精确落在想要的值上（2026-11-20 作者要求）。输入时每敲一个键
     * 现改现看，确认才写配置文件。
     *
     * <p>两套参数<b>分开存</b>：大沙盘的地物是图标（本来就疏），精读一格是 16 方块的实景，
     * 同一个倍数在两边看起来完全不是一回事，所以必须各调各的（和柱子宽度一样）。
     */
    private void drawPropsTab(GuiGraphics g, int y) {
        int x = panelX + 8;
        int innerW = PANEL_W - 16;
        int bottom = panelY + panelH - 4;
        int half = (innerW - 4) / 2;
        chip(g, x, y, half, 13, tr("yardsite.editor.slider.sandbox"),
                () -> {
                    commitPropEdit();
                    propTargetDetail = false;
                }, !propTargetDetail);
        chip(g, x + half + 4, y, half, 13, tr("yardsite.editor.slider.detail"),
                () -> {
                    commitPropEdit();
                    propTargetDetail = true;
                }, propTargetDetail);
        y += 16;
        drawTrimmed(g, tr("yardsite.editor.props.hint"), x, y, innerW, TEXT_HINT);
        y += 11;

        LandmarkStyle[] styles = LandmarkStyle.values();
        // 列头：和下面每行的数值框对齐，框里只放数字就不用每行写「密度/大小」了
        int box1X = x + innerW - PROP_FIELD_W * 2 - 4;
        drawTrimmedRight(g, tr("yardsite.editor.props.density"), box1X + PROP_FIELD_W - 3, y - 1,
                PROP_FIELD_W, TEXT_HINT);
        drawTrimmedRight(g, tr("yardsite.editor.props.size"),
                box1X + PROP_FIELD_W * 2 + 1, y - 1, PROP_FIELD_W, TEXT_HINT);
        int listTop = y + 10;
        int footerH = 16;
        int listH = Math.max(0, bottom - footerH - listTop);
        int content = styles.length * PROP_ROW_H;
        propScroll = Mth.clamp(propScroll, 0, Math.max(0, content - listH));
        propsListRect[0] = x - 2;
        propsListRect[1] = listTop;
        propsListRect[2] = innerW + 4;
        propsListRect[3] = listH;

        propEditSeen = false;
        g.enableScissor(x - 2, listTop, x - 2 + innerW + 4, listTop + listH);
        for (int i = 0; i < styles.length; i++) {
            int rowY = listTop + i * PROP_ROW_H - propScroll;
            if (rowY + PROP_ROW_H < listTop || rowY > listTop + listH) continue;
            drawPropRow(g, x, rowY, innerW, styles[i]);
        }
        g.disableScissor();
        // 正在编辑的那行被滚出了视野：值还留在看不见的框里没意义，就地确认
        if (propEditStyle >= 0 && !propEditSeen) commitPropEdit();

        // 滚动条：内容比窗口高才画
        if (content > listH) {
            int barH = Math.max(12, listH * listH / content);
            int barY = listTop + (listH - barH) * propScroll / Math.max(1, content - listH);
            g.fill(panelX + PANEL_W - 4, listTop, panelX + PANEL_W - 2, listTop + listH, 0x30FFFFFF);
            g.fill(panelX + PANEL_W - 4, barY, panelX + PANEL_W - 2, barY + barH, 0x90FFD24A);
        }

        int footerY = bottom - 13;
        int changed = SiteEditorPrefs.propChangedCount(propTargetDetail);
        chip(g, x, footerY, 52, 13, tr("yardsite.editor.resetAll"), () -> {
            // 全部还原：大沙盘和精读两张图的所有密度/大小一起回到 1
            SiteEditorPrefs.resetProps(false);
            SiteEditorPrefs.resetProps(true);
            SiteEditorPrefs.save();
        }, false);
        drawTrimmed(g, tr("yardsite.editor.props.changed", changed), x + 56, footerY + 2,
                innerW - 56, TEXT_HINT);
    }

    /** 一行地物：色块 + 名字 + 密度/大小两个数值框（点框键入数字）。 */
    private void drawPropRow(GuiGraphics g, int x, int y, int innerW, LandmarkStyle style) {
        int styleIndex = style.ordinal();
        float density = SiteEditorPrefs.density(styleIndex, propTargetDetail);
        float size = SiteEditorPrefs.size(styleIndex, propTargetDetail);
        boolean changed = density != 1.0F || size != 1.0F;
        g.fill(x, y + 4, x + 8, y + 12, 0xFF000000 | SiteLandmarkModels.swatchColor(style));

        int box1X = x + innerW - PROP_FIELD_W * 2 - 4;
        int box2X = box1X + PROP_FIELD_W + 4;
        drawTrimmed(g, tr("yardsite.editor.style." + style.name().toLowerCase(java.util.Locale.ROOT)),
                x + 11, y + 4, Math.max(20, box1X - x - 13), changed ? GOLD : TEXT_SUB);
        propFieldBox(g, box1X, y, styleIndex, 0, density, changed);
        propFieldBox(g, box2X, y, styleIndex, 1, size, changed);
    }

    /**
     * 一个数值框：灰框 + 当前倍数；被点中的那个变成输入框（金框 + 光标）。
     * 框的矩形同时登记进 {@link #propFields} 给点击命中用。
     */
    private void propFieldBox(GuiGraphics g, int x, int y, int styleIndex, int axis,
                              float value, boolean changed) {
        int[] rect = {x, y + 2, PROP_FIELD_W, PROP_FIELD_H};
        boolean editing = propEditStyle == styleIndex && propEditAxis == axis;
        if (editing) {
            propEditRect[0] = rect[0];
            propEditRect[1] = rect[1];
            propEditRect[2] = rect[2];
            propEditRect[3] = rect[3];
            propEditSeen = true;
        }
        propFields.add(new PropField(rect, styleIndex, axis));

        g.fill(x, rect[1], x + PROP_FIELD_W, rect[1] + PROP_FIELD_H, 0x66000000);
        outline(g, x, rect[1], PROP_FIELD_W, PROP_FIELD_H, editing ? GOLD : 0x38FFFFFF);
        if (editing) {
            // 输入中：文字 + 闪烁光标；非法时字变红提醒（确认时回退旧值）
            String text = propEditText.toString();
            int textX = Math.min(x + 3, x + PROP_FIELD_W - 4 - this.font.width(text));
            g.drawString(this.font, text, textX, rect[1] + 3,
                    propEditValid() ? TEXT_SUB : 0xFFFF7070, true);
            if ((System.currentTimeMillis() / 380) % 2 == 0) {
                int caret = Math.min(textX + this.font.width(text), x + PROP_FIELD_W - 3);
                g.fill(caret, rect[1] + 3, caret + 1, rect[1] + PROP_FIELD_H - 3, 0xFFD2B24A);
            }
        } else {
            String text = String.format(java.util.Locale.ROOT, "%.2f", value);
            g.drawString(this.font, text, x + PROP_FIELD_W - 3 - this.font.width(text),
                    rect[1] + 3, changed ? TEXT_SUB : TEXT_HINT, true);
        }
    }

    /** 输入框里的字现在是不是个合法倍数（空串也算：还没开始打）。 */
    private boolean propEditValid() {
        if (propEditText.isEmpty()) return true;
        return parsePropEdit() >= 0.0F;
    }

    /** 把输入框内容解析成倍数；读不出返回 -1。 */
    private float parsePropEdit() {
        if (propEditText.isEmpty()) return -1.0F;
        try {
            float value = Float.parseFloat(propEditText.toString());
            return Float.isFinite(value) ? value : -1.0F;
        } catch (NumberFormatException bad) {
            return -1.0F;
        }
    }

    /** 开始编辑一个数值框：先把上一个框确认掉，再预填当前值（整段选中，打字即替换）。 */
    private void beginPropEdit(int style, int axis) {
        commitPropEdit();
        propEditStyle = style;
        propEditAxis = axis;
        propEditOriginal = axis == 0
                ? SiteEditorPrefs.density(style, propTargetDetail)
                : SiteEditorPrefs.size(style, propTargetDetail);
        propEditText.setLength(0);
        propEditText.append(String.format(java.util.Locale.ROOT, "%.2f", propEditOriginal));
        propEditSelectAll = true;
        propEditSeen = false;
    }

    /** 确认当前输入：合法就生效（超范围钳回去），非法回退原值；然后写盘。 */
    private void commitPropEdit() {
        if (propEditStyle < 0) return;
        float parsed = parsePropEdit();
        applyPropEditValue(parsed >= 0.0F ? parsed : propEditOriginal);
        propEditStyle = -1;
        propEditText.setLength(0);
        SiteEditorPrefs.save();
    }

    /** Esc / 输入作废：回退到聚焦时的原值，不写盘。 */
    private void cancelPropEdit() {
        if (propEditStyle < 0) return;
        applyPropEditValue(propEditOriginal);
        propEditStyle = -1;
        propEditText.setLength(0);
    }

    /** 把一个倍数写进正在编辑的那个框（密度/大小），下一帧图上就能看见。 */
    private void applyPropEditValue(float value) {
        if (propEditAxis == 0) {
            SiteEditorPrefs.setDensity(propEditStyle, propTargetDetail, value);
        } else {
            SiteEditorPrefs.setSize(propEditStyle, propTargetDetail, value);
        }
    }

    /** 敲了一个字符：整段选中就清空重来；只收数字和小数点，敲完立刻现改现看（不落盘）。 */
    private void typePropEdit(char chr) {
        if (propEditSelectAll) {
            propEditText.setLength(0);
            propEditSelectAll = false;
        }
        boolean digit = chr >= '0' && chr <= '9';
        boolean dot = chr == '.' && propEditText.indexOf(".") < 0;
        if (!digit && !dot) return;
        if (propEditText.length() >= 7) return;
        propEditText.append(chr);
        float parsed = parsePropEdit();
        if (parsed >= 0.0F) applyPropEditValue(parsed);
    }

    /** 退格/删除：删掉末位；整段选中时先清空。删完照样现改现看。 */
    private void backspacePropEdit() {
        if (propEditSelectAll) {
            propEditText.setLength(0);
            propEditSelectAll = false;
            return;
        }
        if (propEditText.isEmpty()) return;
        propEditText.setLength(propEditText.length() - 1);
        float parsed = parsePropEdit();
        if (parsed >= 0.0F) applyPropEditValue(parsed);
    }

    // ── 结构页：村庄房型的随机池 + 每栋大小 ────────────────────────────

    /**
     * 「结构」页：按村庄类型列出随机池里的原版房型。
     *
     * <p>每行一栋房子：左边是<b>等轴缩略图</b>（真面片，不是名字），右边是
     * 「参不参与随机」的勾选框和大小滑条。移出随机池的整行压暗，一眼能看出它不会被选中。
     * 参数写进 {@code site_biome_colors.json} 的 {@code village} 段，下次打开还在。
     */
    private void drawStructTab(GuiGraphics g, int y) {
        int x = panelX + 8;
        int innerW = PANEL_W - 16;
        int bottom = panelY + panelH - 4;
        SiteLandmarkModels.VillageType[] types = SiteLandmarkModels.VillageType.values();
        int gap = 3;
        int chipW = (innerW - (types.length - 1) * gap) / types.length;
        for (int i = 0; i < types.length; i++) {
            final int index = i;
            chip(g, x + i * (chipW + gap), y, chipW, 13,
                    tr("yardsite.editor.village." + types[i].name().toLowerCase(java.util.Locale.ROOT)),
                    () -> {
                        structType = index;
                        structScroll = 0;
                    }, structType == i);
        }
        y += 16;
        structRows.clear();
        structListRect[2] = 0;
        int typeIndex = Mth.clamp(structType, 0, types.length - 1);
        SiteLandmarkModels.VillageType type = types[typeIndex];
        List<SiteVillageTemplates.House> houses = SiteVillageTemplates.houses(type);
        if (houses.isEmpty()) {
            drawTrimmed(g, tr("yardsite.editor.village.none"), x, y, innerW, TEXT_SUB);
            return;
        }
        drawTrimmed(g, tr("yardsite.editor.village.hint"), x, y, innerW, TEXT_HINT);
        y += 11;
        int footerH = 16;
        int listTop = y;
        int listH = Math.max(0, bottom - footerH - listTop);
        int content = houses.size() * STRUCT_ROW_H;
        structScroll = Mth.clamp(structScroll, 0, Math.max(0, content - listH));
        structListRect[0] = x - 2;
        structListRect[1] = listTop;
        structListRect[2] = innerW + 4;
        structListRect[3] = listH;

        g.enableScissor(x - 2, listTop, x - 2 + innerW + 4, listTop + listH);
        for (int i = 0; i < houses.size(); i++) {
            int rowY = listTop + i * STRUCT_ROW_H - structScroll;
            if (rowY + STRUCT_ROW_H < listTop || rowY > listTop + listH) continue;
            drawStructRow(g, x, rowY, innerW, type, houses.get(i));
        }
        // 缩略图是顶点流画的：在 scissor 还开着的时候冲一次，裁切才生效
        g.flush();
        g.disableScissor();

        if (content > listH) {
            int barH = Math.max(12, listH * listH / content);
            int barY = listTop + (listH - barH) * structScroll / Math.max(1, content - listH);
            g.fill(panelX + PANEL_W - 4, listTop, panelX + PANEL_W - 2, listTop + listH, 0x30FFFFFF);
            g.fill(panelX + PANEL_W - 4, barY, panelX + PANEL_W - 2, barY + barH, 0x90FFD24A);
        }

        int footerY = bottom - 13;
        chip(g, x, footerY, 52, 13, tr("yardsite.editor.resetAll"), () -> {
            SiteEditorPrefs.resetVillages();
            SiteEditorPrefs.save();
        }, false);
        drawTrimmed(g, tr("yardsite.editor.village.changed", SiteEditorPrefs.villageChangedCount()),
                x + 56, footerY + 2, innerW - 56, TEXT_HINT);
    }

    /** 一行房型：缩略图 + 名字 + 参与随机的勾 + 大小滑条。 */
    private void drawStructRow(GuiGraphics g, int x, int rowY, int innerW,
                               SiteLandmarkModels.VillageType type,
                               SiteVillageTemplates.House house) {
        boolean enabled = SiteEditorPrefs.villageEnabled(type, house.name);
        float scale = SiteEditorPrefs.villageScale(type, house.name);

        g.fill(x, rowY, x + STRUCT_THUMB, rowY + STRUCT_THUMB, 0xFF12141A);
        VertexConsumer consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
        if (!terrain.drawVillageThumb(consumer, house, x, rowY, STRUCT_THUMB)) {
            // 面片还没建好：占位块。pumpMeshes 每帧在建，几帧后就有图
            g.fill(x + 8, rowY + STRUCT_THUMB - 13, x + STRUCT_THUMB - 8,
                    rowY + STRUCT_THUMB - 6, 0xFF2A2E38);
        }
        if (!enabled) {
            // 移出随机池：压一层暗
            g.fill(x, rowY, x + STRUCT_THUMB, rowY + STRUCT_THUMB, 0x99000000);
        }

        int textX = x + STRUCT_THUMB + 5;
        int boxSize = 13;
        int boxX = x + innerW - boxSize;
        drawTrimmed(g, house.name, textX, rowY + 1,
                Math.max(20, boxX - textX - 3), enabled ? TEXT_SUB : TEXT_HINT);
        g.fill(boxX, rowY + 1, boxX + boxSize, rowY + 1 + boxSize,
                enabled ? 0x80FFD24A : 0x30FFFFFF);
        if (enabled) {
            g.fill(boxX + 3, rowY + 4, boxX + boxSize - 3, rowY + boxSize - 2, 0xFF23262E);
        }
        hotspots.add(new Hotspot(boxX - 1, rowY, boxSize + 2, boxSize + 2, () -> {
            SiteEditorPrefs.setVillageEnabled(type, house.name, !enabled);
            SiteEditorPrefs.save();
        }));

        String text = "×" + String.format(java.util.Locale.ROOT, "%.2f", scale);
        int textW = this.font.width(text);
        g.drawString(this.font, text, x + innerW - textW, rowY + 17,
                scale != 1.0F ? TEXT_SUB : TEXT_HINT, true);
        int trackW = Math.max(30, innerW - STRUCT_THUMB - 5 - textW - 4);
        int trackY = rowY + 31;
        propTrack(g, textX, trackY, trackW, (scale - SiteEditorPrefs.VILLAGE_MIN)
                / (SiteEditorPrefs.VILLAGE_MAX - SiteEditorPrefs.VILLAGE_MIN), scale != 1.0F);
        structRows.add(new StructRow(new int[]{textX, trackY - 5, trackW, 15}, type, house));
    }

    /** 一根地物滑条：轨道 + 已填部分 + 滑块（和柱子宽度那根同一个样式）。 */
    private void propTrack(GuiGraphics g, int x, int y, int w, float t, boolean active) {
        float clamped = Mth.clamp(t, 0.0F, 1.0F);
        g.fill(x, y, x + w, y + 3, 0x50FFFFFF);
        g.fill(x, y, x + Math.round(w * clamped), y + 3, active ? 0x80FFD24A : 0x40FFFFFF);
        int knob = x + Math.round(w * clamped);
        g.fill(knob - 2, y - 3, knob + 3, y + 9, active ? GOLD : 0xB08C94A6);
    }

    /** 「群系调色」页：原色/现色对比 + 取色方块 + 色相条 + 还原/关闭。 */
    private void drawColorTab(GuiGraphics g, int y) {
        int x = panelX + 8;
        int innerW = PANEL_W - 16;
        if (colorTarget == null) {
            drawTrimmed(g, tr("yardsite.editor.color.none"), x, y, innerW, TEXT_SUB);
            drawTrimmed(g, tr("yardsite.editor.color.noneHint1"), x, y + 12, innerW, TEXT_HINT);
            drawTrimmed(g, tr("yardsite.editor.color.noneHint2"), x, y + 22, innerW, TEXT_HINT);
            return;
        }
        int natural = naturalRgb(colorTarget);
        Integer custom = SiteEditorPrefs.colorOf(colorTarget);
        int shownRgb = custom == null ? Mth.hsvToRgb(targetHue, targetSat, targetVal) & 0xFFFFFF : custom;
        drawTrimmed(g, biomeName(colorTarget).getString(), x, y, innerW, GOLD);
        y += 11;
        drawTrimmed(g, colorTarget.toString(), x, y, innerW, TEXT_HINT);
        y += 12;
        // 左边原版色、右边现在图上用的色，改完当场能对比
        g.fill(x, y, x + 22, y + 11, 0xFF000000 | natural);
        g.fill(x + 26, y, x + 48, y + 11, 0xFF000000 | shownRgb);
        drawTrimmed(g, tr("yardsite.editor.color.compare", SiteEditorPrefs.hex(shownRgb)), x + 52, y + 2,
                innerW - 52, TEXT_SUB);
        y += 16;
        if (BiomePalette.isWaterBiome(colorTarget)) {
            drawTrimmed(g, tr("yardsite.editor.color.water"), x, y, innerW, TEXT_HINT);
            y += 11;
        }
        // 取色方块能拿多少高度就拿多少（小 GUI 缩放时也别把按钮挤出去）
        int boxH = Mth.clamp(panelY + panelH - (y + 8 + 16 + 20), 34, 92);
        drawColorBox(g, x, y, innerW, boxH);
        y += boxH + 5;
        drawHueBar(g, x, y, innerW, 8);
        y += 13;
        int half = (innerW - 4) / 2;
        chip(g, x, y, half, 14, tr("yardsite.editor.color.restore"), () -> {
            SiteEditorPrefs.clear(colorTarget);
            rgbToHsv(natural, hsvScratch);
            targetHue = hsvScratch[0];
            targetSat = hsvScratch[1];
            targetVal = hsvScratch[2];
        }, false);
        chip(g, x + half + 4, y, half, 14, tr("yardsite.editor.color.close"), () -> {
            colorTarget = null;
            terrain.setHighlightBiome(null);
            SiteEditorPrefs.save();
        }, false);
    }

    /** 一块 2D 取色方块：横着是饱和、竖着是明暗（上亮下暗），左边白、右边最纯。 */
    private void drawColorBox(GuiGraphics g, int x, int y, int w, int h) {
        svRect[0] = x;
        svRect[1] = y;
        svRect[2] = w;
        svRect[3] = h;
        int full = Mth.hsvToRgb(targetHue, 1.0F, 1.0F) & 0xFFFFFF;
        g.fill(x, y, x + w, y + h, 0xFF000000 | full);
        for (int i = 0; i < w; i++) {
            int alpha = (int) (255.0F * (1.0F - i / (float) w));
            g.fill(x + i, y, x + i + 1, y + h, (alpha << 24) | 0xFFFFFF);
        }
        for (int j = 0; j < h; j++) {
            int alpha = (int) (255.0F * j / (float) h);
            g.fill(x, y + j, x + w, y + j + 1, alpha << 24);
        }
        outline(g, x - 1, y - 1, w + 2, h + 2, 0x66FFFFFF);
        int cx = x + (int) (targetSat * (w - 1));
        int cy = y + (int) ((1.0F - targetVal) * (h - 1));
        outline(g, cx - 3, cy - 3, 7, 7, 0xFF0A0C12);
        outline(g, cx - 2, cy - 2, 5, 5, GOLD);
    }

    /** 色相条：整条铺开 360°，金色一竖是当前色相。 */
    private void drawHueBar(GuiGraphics g, int x, int y, int w, int h) {
        hueRect[0] = x;
        hueRect[1] = y;
        hueRect[2] = w;
        hueRect[3] = h;
        for (int i = 0; i < w; i++) {
            int rgb = Mth.hsvToRgb(i / (float) w, 1.0F, 1.0F) & 0xFFFFFF;
            g.fill(x + i, y, x + i + 1, y + h, 0xFF000000 | rgb);
        }
        int mark = x + (int) (targetHue * (w - 1));
        g.fill(mark - 1, y - 2, mark + 2, y + h + 2, 0xFF0A0C12);
        g.fill(mark, y - 2, mark + 1, y + h + 2, GOLD);
    }

    /** 一根滑条：上面一行是名字和当前倍数，下面一行是轨道；几何写进 rect 供点击命中。 */
    private void drawSlider(GuiGraphics g, int[] rect, int x, int y, String label, float value,
                            boolean dim) {
        String valueText = "×" + String.format(java.util.Locale.ROOT, "%.2f", value);
        int textColor = dim ? TEXT_HINT : TEXT_SUB;
        g.drawString(this.font, label, x, y, textColor, true);
        g.drawString(this.font, valueText, x + SLIDER_W - this.font.width(valueText), y,
                dim ? TEXT_HINT : GOLD, true);
        int trackY = y + 11;
        g.fill(x, trackY, x + SLIDER_W, trackY + 3, 0x50FFFFFF);
        float t = (value - WIDTH_MIN) / (WIDTH_MAX - WIDTH_MIN);
        int knob = x + (int) (SLIDER_W * Mth.clamp(t, 0.0F, 1.0F));
        g.fill(knob - 2, trackY - 3, knob + 3, trackY + 9, dim ? 0xB08C94A6 : GOLD);
        rect[0] = x;
        rect[1] = trackY - 5;
        rect[2] = SLIDER_W;
        rect[3] = 15;
    }

    /** 画一个自定义小块按钮并登记点击；选中态描金、压着提亮。 */
    private void chip(GuiGraphics g, int x, int y, int w, int h, String text,
                      Runnable action, boolean active) {
        boolean hot = x <= uiMouseX && uiMouseX <= x + w && y <= uiMouseY && uiMouseY <= y + h;
        g.fill(x, y, x + w, y + h, active ? 0xF033363F : hot ? 0xE0262A34 : 0xC01A1D26);
        if (active) outline(g, x, y, w, h, GOLD);
        drawCentered(g, text, x + w / 2, y + (h - 9) / 2, active ? GOLD : TEXT_SUB);
        if (action != null) hotspots.add(new Hotspot(x, y, w, h, action));
    }

    /** 吸管/色块选定一个群系：跳到调色页，并把图上这种群系的顶面提亮。 */
    private void focusBiome(ResourceLocation id, int naturalRgb) {
        colorTarget = id;
        panelTab = TAB_COLOR;
        editMode = true;
        terrain.setHighlightBiome(id);
        Integer custom = SiteEditorPrefs.colorOf(id);
        rgbToHsv(custom == null ? naturalRgb : custom, hsvScratch);
        targetHue = hsvScratch[0];
        targetSat = hsvScratch[1];
        targetVal = hsvScratch[2];
    }

    /** 这个群系原版是什么色（在当前这张图的调色板里查；查不到退回自定义色）。 */
    private int naturalRgb(ResourceLocation id) {
        SiteField field = active();
        if (field != null) {
            for (BiomeInfo info : field.biomes()) {
                if (info.id().equals(id)) return info.rgb();
            }
        }
        Integer custom = SiteEditorPrefs.colorOf(id);
        return custom == null ? 0x808080 : custom;
    }

    /** 把 HSV 写成这个群系的底色：渲染器按版本只重算这种群系的柱子，所以拖动是顺的。 */
    private void pushColor() {
        if (colorTarget == null) return;
        SiteEditorPrefs.setColor(colorTarget, Mth.hsvToRgb(targetHue, targetSat, targetVal) & 0xFFFFFF);
    }

    /** 0xRRGGBB → [色相, 饱和, 明度]（和 {@link Mth#hsvToRgb} 同一套定义）。 */
    private static void rgbToHsv(int rgb, float[] out) {
        int r = (rgb >> 16) & 0xFF;
        int gg = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        int max = Math.max(r, Math.max(gg, b));
        int min = Math.min(r, Math.min(gg, b));
        float delta = max - min;
        out[2] = max / 255.0F;
        out[1] = max == 0 ? 0.0F : delta / max;
        if (delta <= 0.0F) {
            out[0] = 0.0F;
            return;
        }
        float hue;
        if (max == r) {
            hue = (gg - b) / delta + (gg < b ? 6.0F : 0.0F);
        } else if (max == gg) {
            hue = (b - r) / delta + 2.0F;
        } else {
            hue = (r - gg) / delta + 4.0F;
        }
        out[0] = hue / 6.0F;
    }

    /** 点在面板控件上 → 返回拖动编号，没点中返回 {@link #DRAG_NONE}。 */
    private int uiHit(double x, double y) {
        if (!editMode) return DRAG_NONE;
        if (panelTab == TAB_VIEW) {
            if (inRect(sandboxSliderRect, x, y)) return DRAG_SANDBOX_W;
            if (inRect(detailSliderRect, x, y)) return DRAG_DETAIL_W;
        } else if (panelTab == TAB_COLOR) {
            if (inRect(svRect, x, y)) return DRAG_SV;
            if (inRect(hueRect, x, y)) return DRAG_HUE;
        } else if (panelTab == TAB_PROPS) {
            // 点数值框 = 开始输入（回车/点别处确认，Esc 取消）；不再是滑条
            for (PropField field : propFields) {
                if (!inRect(field.rect(), x, y)) continue;
                beginPropEdit(field.style(), field.axis());
                return DRAG_NONE;
            }
        } else {
            for (StructRow row : structRows) {
                if (!inRect(row.rect(), x, y)) continue;
                structDragRow = row;
                System.arraycopy(row.rect(), 0, structDragRect, 0, 4);
                return DRAG_STRUCT;
            }
        }
        return DRAG_NONE;
    }

    private static boolean inRect(int[] rect, double x, double y) {
        return rect[2] > 0 && x >= rect[0] - 2 && x <= rect[0] + rect[2] + 2
                && y >= rect[1] - 2 && y <= rect[1] + rect[3] + 2;
    }

    private Hotspot hotspotAt(double x, double y) {
        for (Hotspot spot : hotspots) {
            if (x >= spot.x() && x <= spot.x() + spot.w() && y >= spot.y() && y <= spot.y() + spot.h()) {
                return spot;
            }
        }
        return null;
    }

    /** 把当前拖动目标按鼠标位置换算成参数值。 */
    private void applyDrag(double x, double y) {
        switch (dragTarget) {
            case DRAG_SANDBOX_W -> {
                sandboxWidth = sliderValue(sandboxSliderRect, x);
                SiteEditorPrefs.setSandboxWidth(sandboxWidth);
                terrain.setWidthScale(currentWidth());
            }
            case DRAG_DETAIL_W -> {
                detailWidth = sliderValue(detailSliderRect, x);
                SiteEditorPrefs.setDetailWidth(detailWidth);
                terrain.setWidthScale(currentWidth());
            }
            case DRAG_HUE -> {
                targetHue = Mth.clamp((float) ((x - hueRect[0]) / hueRect[2]), 0.0F, 1.0F);
                pushColor();
            }
            case DRAG_SV -> {
                targetSat = Mth.clamp((float) ((x - svRect[0]) / svRect[2]), 0.0F, 1.0F);
                targetVal = 1.0F - Mth.clamp((float) ((y - svRect[1]) / svRect[3]), 0.0F, 1.0F);
                pushColor();
            }
            case DRAG_STRUCT -> {
                if (structDragRow != null) {
                    float t = Mth.clamp((float) ((x - structDragRect[0]) / structDragRect[2]), 0.0F, 1.0F);
                    SiteEditorPrefs.setVillageScale(structDragRow.type(), structDragRow.house().name,
                            Mth.lerp(t, SiteEditorPrefs.VILLAGE_MIN, SiteEditorPrefs.VILLAGE_MAX));
                }
            }
            default -> {
            }
        }
    }

    private static float sliderValue(int[] rect, double x) {
        float t = Mth.clamp((float) ((x - rect[0]) / rect[2]), 0.0F, 1.0F);
        return WIDTH_MIN + t * (WIDTH_MAX - WIDTH_MIN);
    }

    /** 鼠标压在这块面板（含右上角开关）上 —— 这时候别再画格子的悬浮提示。 */
    private boolean pointerInPanel(double x, double y) {
        if (inRect(toggleRect, x, y)) return true;
        return editMode && x >= panelX - 2 && x <= panelX + PANEL_W + 2
                && y >= panelY && y <= panelY + panelH + 2;
    }

    /** 左下角：选点结果，没选点时说要怎么选；字放不下就折行，不截掉。 */
    private void drawBottomLeft(GuiGraphics g) {
        // 小窗口下别把可用宽度算成 7px（右下角那排按钮至少占 420 的逻辑宽，但字得先能看）
        int maxWidth = Math.max(160, this.width - 420);
        List<String> lines = new ArrayList<>();
        int hintFrom = Integer.MAX_VALUE;
        if (sampleError != null) {
            wrapLines(tr("yardsite.screen.bottom.failed"), maxWidth, lines);
        } else {
            wrapLines(selectionLine(), maxWidth, lines);
            SiteField field = active();
            if (field != null && !field.full()) {
                hintFrom = lines.size();
                wrapLines(tr(detailMode ? "yardsite.screen.bottom.sampling.detail"
                        : "yardsite.screen.bottom.sampling.sandbox"), maxWidth, lines);
            }
            if (field != null) {
                lines.add(tr("yardsite.screen.bottom.scale",
                        Math.round(field.step() * field.perColumn())));
            }
        }
        // 整块贴着屏幕底部往上排：多出来的行往上长，不会压到右下角那排按钮
        int y = this.height - 10 - lines.size() * 11;
        for (int i = 0; i < lines.size(); i++) {
            int color = sampleError != null ? 0xFFFF8A80 : (i < hintFrom ? 0xFFE4E8F0 : TEXT_HINT);
            g.drawString(this.font, lines.get(i), 8, y, color);
            y += 11;
        }
    }

    /** 按字体宽度把一行字折成多行：能在全角空格/逗号处断就从那里断，否则按宽度硬断。 */
    private void wrapLines(String text, int maxWidth, List<String> out) {
        // 一行至少放一个字符：窗口窄到连一个汉字都放不下时（例如 854×480、GUI 缩放 2 → 逻辑宽 427），
        // 不设这个下限 start 永远不前进，会每帧往 out 里塞空串直到 java.lang.OutOfMemoryError
        int limit = Math.max(this.font.width("字"), maxWidth);
        int start = 0;
        while (start < text.length()) {
            int end = start;
            int width = 0;
            int lastBreak = -1;
            while (end < text.length()) {
                int w = this.font.width(String.valueOf(text.charAt(end)));
                if (end > start && width + w > limit) break;
                width += w;
                char c = text.charAt(end);
                if (c == '　' || c == '，' || c == ' ') lastBreak = end + 1;
                end++;
            }
            if (end >= text.length()) {
                out.add(text.substring(start));
                return;
            }
            int cut = lastBreak > start + 4 ? lastBreak : end;
            out.add(text.substring(start, cut));
            start = cut;
        }
    }

    private String selectionLine() {
        SiteField field = active();
        if (!hasSelection || field == null) {
            return tr(detailMode ? "yardsite.screen.select.none.detail" : "yardsite.screen.select.none.sandbox",
                    SiteText.place().getString());
        }
        // 窗口可以拖：落点跑到窗口外时 selectedCellX/Y 是 -1，直接说「采样中」
        if (selectedCellX < 0 || selectedCellY < 0) {
            return tr("yardsite.screen.select.sampling", selectedX, selectedZ);
        }
        int b = field.biomeIndexAtCell(selectedCellX, selectedCellY);
        List<BiomeInfo> biomes = field.biomes();
        if (b < 0 || b >= biomes.size()) {
            // 刚进精读、或窗口挪到还没采到的地方：那一格连群系都还没有，别去查调色板
            return tr("yardsite.screen.select.sampling", selectedX, selectedZ);
        }
        BiomeInfo biome = biomes.get(b);
        int height = field.surfaceAtCell(selectedCellX, selectedCellY);
        boolean water = height <= field.seaLevel();
        String prefix = detailMode
                ? tr("yardsite.screen.select.prefix.detail",
                        Math.floorDiv(selectedX, 16), Math.floorDiv(selectedZ, 16))
                : tr("yardsite.screen.select.prefix.sandbox", selectedX, selectedZ);
        String waterNote = water
                ? tr(SiteText.hasPlot() ? "yardsite.screen.select.water.plot" : "yardsite.screen.select.water")
                : "";
        String exactNote = detailMode ? tr("yardsite.screen.select.exact") : "";
        return tr("yardsite.screen.select.line", prefix, selectedX, selectedZ,
                biomeName(biome.id()).getString(), height, waterNote, exactNote);
    }

    private void drawHover(GuiGraphics g, int mouseX, int mouseY) {
        SiteField field = active();
        if (field == null) return;
        SiteStructureMarker marker = terrain.markerAt(mouseX, mouseY);
        if (!hoverHit && marker == null) return;

        List<String> lines = new ArrayList<>(6);
        if (hoverHit) {
            int b = field.biomeIndexAtCell(hoverCellX, hoverCellY);
            if (b >= 0 && b < field.biomes().size()) {
                BiomeInfo biome = field.biomes().get(b);
                int height = field.surfaceAtCell(hoverCellX, hoverCellY);
                int blockX = blockForCell(field, hoverCellX, true);
                int blockZ = blockForCell(field, hoverCellY, false);
                lines.add(tr("yardsite.screen.hover.biome", biomeName(biome.id()).getString()));
                if (detailMode) {
                    lines.add(tr("yardsite.screen.hover.detail",
                            Math.floorDiv(blockX, 16), Math.floorDiv(blockZ, 16), blockX, blockZ));
                } else {
                    lines.add(tr("yardsite.screen.hover.coords", blockX, blockZ));
                }
                lines.add(height <= field.seaLevel()
                        ? tr("yardsite.screen.hover.height.water", height)
                        : tr("yardsite.screen.hover.height", height));
            }
        }
        if (marker != null) {
            lines.add(tr("yardsite.screen.hover.structure",
                    structureName(marker.structureId()).getString()));
        }
        if (editMode && eyedropper) {
            lines.add(tr("yardsite.screen.hover.eyedropper"));
        }
        if (lines.isEmpty()) return;

        int w = 0;
        for (String line : lines) w = Math.max(w, this.font.width(line));
        w += 10;
        int h = lines.size() * 10 + 5;
        int tx = Mth.clamp(mouseX + 12, 4, this.width - w - 4);
        int ty = Mth.clamp(mouseY + 12, 4, this.height - h - 4);
        g.fill(tx, ty, tx + w, ty + h, 0xF01A1D26);
        outline(g, tx, ty, w, h, 0xFFC9A227);
        for (int i = 0; i < lines.size(); i++) {
            g.drawString(this.font, lines.get(i), tx + 5, ty + 4 + i * 10, 0xFFE8E8F0, false);
        }
    }

    private Component biomeName(ResourceLocation id) {
        return nameCache.computeIfAbsent(id, key -> {
            String translationKey = "biome." + key.getNamespace() + "." + key.getPath();
            if (Language.getInstance().has(translationKey)) return Component.translatable(translationKey);
            // 模组群系没带中文翻译时只能退回名字本身（下划线换成空格，至少不是裸 ID）
            return Component.literal(key.getPath().replace('_', ' '));
        });
    }

    /** 结构名：原版/模组带了 structure.* 翻译就用，否则把 id 的 path 变成可读文本。 */
    private Component structureName(ResourceLocation id) {
        String translationKey = "structure." + id.getNamespace() + "." + id.getPath();
        if (Language.getInstance().has(translationKey)) return Component.translatable(translationKey);
        String path = id.getPath().replace('_', ' ');
        return Component.literal(Character.toUpperCase(path.charAt(0)) + path.substring(1));
    }

    /**
     * 界面上的一行字。
     *
     * <p>文案本体在 {@code assets/yardsite/lang/*.json}，代码里只出现译键；这里取的是
     * 「当前语言解析后的字符串」—— 这套界面全是按 {@code font.width(String)} 排版的，
     * 拿字符串比拿 {@link Component} 更好算宽度、折行。
     */
    private static String tr(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }

    private void drawTrimmed(GuiGraphics g, String text, int x, int y, int maxWidth, int color) {
        String shown = text;
        if (this.font.width(shown) > maxWidth) {
            while (shown.length() > 1 && this.font.width(shown + "…") > maxWidth) {
                shown = shown.substring(0, shown.length() - 1);
            }
            shown = shown + "…";
        }
        g.drawString(this.font, shown, x, y, color, true);
    }

    private void drawTrimmedRight(GuiGraphics g, String text, int right, int y, int maxWidth, int color) {
        String shown = text;
        if (this.font.width(shown) > maxWidth) {
            while (shown.length() > 1 && this.font.width(shown + "…") > maxWidth) {
                shown = shown.substring(0, shown.length() - 1);
            }
            shown = shown + "…";
        }
        g.drawString(this.font, shown, right - this.font.width(shown), y, color, true);
    }

    private void drawCentered(GuiGraphics g, String text, int centerX, int y, int color) {
        g.drawString(this.font, text, centerX - this.font.width(text) / 2, y, color, true);
    }

    private static void outline(GuiGraphics g, int x, int y, int w, int h, int color) {
        g.fill(x, y, x + w, y + 1, color);
        g.fill(x, y + h - 1, x + w, y + h, color);
        g.fill(x, y, x + 1, y + h, color);
        g.fill(x + w - 1, y, x + w, y + h, color);
    }

    // ── 坐标换算 ────────────────────────────────────────────────────────

    /** 细格 → 方块坐标（两种视图同一套算法，只是每格多少方块不一样）。 */
    private static int blockForCell(SiteField field, int cell, boolean xAxis) {
        int center = xAxis ? field.centerX() : field.centerZ();
        return center + (int) Math.round((cell - (field.fine() - 1) / 2.0) * field.step());
    }

    /** 方块坐标 → 细格（窗口中心挪动后要靠它把落点钉回原来的地块）。 */
    private static int cellOfBlock(SiteField field, int block, int center) {
        return Mth.clamp(Math.round((block - center) / (float) field.step() + (field.fine() - 1) / 2.0F),
                0, field.fine() - 1);
    }

    /** 方块坐标 → 细格（窗口坐标）；跑出窗口返回 -1（标记不画）。 */
    private static int cellInWindow(SiteField field, int block, int center) {
        double half = (field.fine() - 1) * 0.5;
        double cell = (block - center) / field.step() + half;
        if (cell < -0.5 || cell > field.fine() - 0.5) return -1;
        return Mth.clamp((int) Math.round(cell), 0, field.fine() - 1);
    }

    private boolean pickAt(SiteField field, double mouseX, double mouseY) {
        return field != null && terrain.pick(field, mouseX, mouseY, mapX, mapY, mapSize);
    }

    // ── 交互 ────────────────────────────────────────────────────────────

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // 正在输入数值框时点了别处 = 就地确认（点回同一个框不算）
        if (propEditStyle >= 0 && !inRect(propEditRect, mouseX, mouseY)) {
            commitPropEdit();
        }
        Hotspot spot = hotspotAt(mouseX, mouseY);
        if (spot != null) {
            spot.action().run();
            return true;
        }
        int hit = uiHit(mouseX, mouseY);
        if (hit != DRAG_NONE) {
            dragTarget = hit;
            applyDrag(mouseX, mouseY);
            return true;
        }
        if (super.mouseClicked(mouseX, mouseY, button)) {
            return true;
        }
        // 面板卡片上其他位置（标题、说明字）也吃掉，别穿过去点到后面的沙盘
        if (editMode && pointerInPanel(mouseX, mouseY)) return true;
        // 切层动画中相机是两张图各一套，别拿它去拾取
        if (System.currentTimeMillis() < transitionEndAt) return true;
        if (button == 0 && altDown()) {
            // 按住 Alt 点一格 = 直接取那个群系的颜色（不用先进编辑模式选吸管）
            SiteField field = active();
            if (pickAt(field, mouseX, mouseY)) {
                pickBiomeAt(terrain.pickCellX, terrain.pickCellY);
                return true;
            }
        }
        if (button == 0 || button == 1 || button == 2) {
            dragButton = button;
            dragDistance = 0.0;
            return true;
        }
        return false;
    }

    /** Alt 有没有按着（左右都算）。 */
    private boolean altDown() {
        long window = this.minecraft.getWindow().getWindow();
        return GLFW.glfwGetKey(window, GLFW.GLFW_KEY_LEFT_ALT) == GLFW.GLFW_PRESS
                || GLFW.glfwGetKey(window, GLFW.GLFW_KEY_RIGHT_ALT) == GLFW.GLFW_PRESS;
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
        if (dragTarget != DRAG_NONE) {
            applyDrag(mouseX, mouseY);
            return true;
        }
        if (dragButton == 0) {
            terrain.dragRotate(dragX, dragY, false);
            dragDistance += Math.abs(dragX) + Math.abs(dragY);
            return true;
        }
        if (dragButton == 1) {
            // 右键 = 挪窗口（两张图一样：窗口中心跟着手走，拖到哪儿采到哪儿，没有边界）
            // 切层动画期间挪会只动其中一张图，边界对齐就断了：等动画播完再拖。
            if (System.currentTimeMillis() < transitionEndAt) return true;
            dragView(dragX, dragY);
            return true;
        }
        if (dragButton == 2) {
            terrain.dragRotate(dragX, dragY, true);
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (dragTarget != DRAG_NONE) {
            dragTarget = DRAG_NONE;
            // 拖完才写盘：拖动中一秒能改几十次，别每次都落文件
            SiteEditorPrefs.save();
            return true;
        }
        if (dragButton != button) return super.mouseReleased(mouseX, mouseY, button);
        dragButton = -1;
        if (button != 0 || dragDistance > CLICK_DRAG_LIMIT) return true;
        if (System.currentTimeMillis() < transitionEndAt) return true;

        SiteField field = active();
        if (!pickAt(field, mouseX, mouseY)) return true;
        if (eyedropper) {
            // 吸管模式下这一格只用来选群系，不改选点、也不双击进精读
            pickBiomeAt(terrain.pickCellX, terrain.pickCellY);
            return true;
        }
        int column = terrain.columnOf(field, terrain.pickCellX, terrain.pickCellY);
        long now = System.currentTimeMillis();
        // 同一格上连着点两下 = 进区块精读
        if (now - lastClickAt <= DOUBLE_CLICK_MS && column == lastClickColumn && !detailMode) {
            selectAt(terrain.pickCellX, terrain.pickCellY);
            enterDetail(selectedX, selectedZ, false);
            lastClickAt = 0L;
            return true;
        }
        lastClickAt = now;
        lastClickColumn = column;
        selectAt(terrain.pickCellX, terrain.pickCellY);
        selectionFromAuto = false;
        return true;
    }

    /** 吸管：把这一格的群系设为调色目标（格子没采到就什么都不做）。 */
    private void pickBiomeAt(int cellX, int cellY) {
        SiteField field = active();
        if (field == null) return;
        int b = field.biomeIndexAtCell(cellX, cellY);
        List<BiomeInfo> biomes = field.biomes();
        if (b < 0 || b >= biomes.size()) return;
        BiomeInfo info = biomes.get(b);
        focusBiome(info.id(), info.rgb());
        YardSiteLog.debug("选址取色：" + info.id() + " 现色 #"
                + SiteEditorPrefs.hex(naturalRgb(info.id())));
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (editMode && pointerInPanel(mouseX, mouseY)) {
            // 地物页的清单可以滚：滚轮压在这块面板上就是翻列表，别把沙盘缩放抢走
            if (panelTab == TAB_PROPS && inRect(propsListRect, mouseX, mouseY)) {
                propScroll -= (int) Math.round(scrollY * 18.0);
                if (propScroll < 0) propScroll = 0;
                return true;
            }
            if (panelTab == TAB_STRUCT && inRect(structListRect, mouseX, mouseY)) {
                structScroll -= (int) Math.round(scrollY * STRUCT_ROW_H);
                if (structScroll < 0) structScroll = 0;
                return true;
            }
            return false;
        }
        if (active() != null && scrollY != 0.0) {
            // 两张图都绕<b>画面中心</b>缩放：窗口中心就摆在画面正中（pan 恒为 0），
            // 以鼠标为不动点缩放会把画面推歪，和"拖动 = 挪中心"打架。
            terrain.zoomBy(scrollY > 0.0 ? 1 : -1);
            maybePrefetch();
            maybeAutoSwitch();
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean charTyped(char chr, int modifiers) {
        // 数值框输入：数字和小数点进框，其余不管（keyPressed 已经把别的键全吃掉了）
        if (propEditStyle >= 0) {
            typePropEdit(chr);
            return true;
        }
        return super.charTyped(chr, modifiers);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // 正在数值框里打字：回车确认、Esc 取消、退格删字；其余按键全部吃掉，
        // 别让 L/K/R/T/M 这些图上快捷键和面板的 ESC 分层退出抢键
        if (propEditStyle >= 0) {
            switch (keyCode) {
                case GLFW.GLFW_KEY_ENTER, GLFW.GLFW_KEY_KP_ENTER -> commitPropEdit();
                case GLFW.GLFW_KEY_ESCAPE -> cancelPropEdit();
                case GLFW.GLFW_KEY_BACKSPACE, GLFW.GLFW_KEY_DELETE -> backspacePropEdit();
                default -> {
                }
            }
            return true;
        }
        if (SchematicStructure.enabled()) {
            // 结构模式：这一局临时改朝向（不写配置文件），方便对着光影/地形试哪一面好看
            if (keyCode == GLFW.GLFW_KEY_T) {
                SchematicStructure.cycleRotation();
                return true;
            }
            if (keyCode == GLFW.GLFW_KEY_M) {
                SchematicStructure.cycleMirror();
                return true;
            }
        }
        if (keyCode == GLFW.GLFW_KEY_R && active() != null) {
            terrain.resetView(active());
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_L) {
            if (!villages) return true;   // 史诗地形下没有村庄图层，按键不生效
            showStructures = !showStructures;
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_K) {
            showProps = !showProps;
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_ESCAPE && editMode) {
            // ESC 分层退：先收面板页 → 再放下吸管 → 最后才关整个界面
            if (panelTab != TAB_VIEW) {
                if (panelTab == TAB_COLOR) {
                    colorTarget = null;
                    terrain.setHighlightBiome(null);
                }
                panelTab = TAB_VIEW;
                return true;
            }
            if (eyedropper) {
                eyedropper = false;
                return true;
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    /**
     * 点某一格 = <b>玩家自己选的落点</b>：{@code selectionFromAuto} 跟着清掉。
     * 否则 {@link #proceed()} 会把落点换成「窗口中心」，把玩家真正点的那一格覆盖掉。
     */
    private void selectAt(int cellX, int cellY) {
        SiteField field = active();
        if (field == null) return;
        selectedCellX = cellX;
        selectedCellY = cellY;
        selectedX = blockForCell(field, cellX, true);
        selectedZ = blockForCell(field, cellY, false);
        hasSelection = true;
        selectionFromAuto = false;
    }

    private void clearSelection() {
        hasSelection = false;
        selectionFromAuto = false;
        if (detailMode && planner != null) {
            // 小沙盘里创建就钉在选中的那一格，不能没有落点：清掉等于退回窗口正中。
            // 这个「窗口正中」不是玩家点的，所以仍然算自动落点（创建时跟着此刻的窗口中心走）。
            int center = planner.field().fine() / 2;
            selectAt(center, center);
            selectionFromAuto = true;
        }
        rebuildButtons();
    }

    private void proceed() {
        // 切层还没播完时相机还是旧图的值，交给落成动画会跳；等过渡结束再点
        if (System.currentTimeMillis() < transitionEndAt) return;
        long seed = context.options().seed();
        // 玩家一次都没点过格（进入精读时自动补的那个落点、或者清过选点）：落点跟
        // 「此刻精读窗口的中心」走。否则拖了半天没找到想要的、直接点创建，落点还停在
        // 进精读时那个图心 —— 镜头得飞回几十万格外，玩家会以为卡住了。
        int siteX = selectedX;
        int siteZ = selectedZ;
        boolean followsView = false;
        if (selectionFromAuto) {
            SiteField field = active();
            if (field != null) {
                siteX = field.centerX();
                siteZ = field.centerZ();
                followsView = true;
            }
        }
        selectedX = siteX;
        selectedZ = siteZ;
        // 记下「这个建世界界面已经处理过」，再次触发 onCreate（比如数据包校验失败后重试）不再弹图
        SiteSelection.setPass(parent, seed);
        // 只有精读里能走到这里，落点必定钉在区块上，服务端不再就近挪位
        SiteSelection.offer(siteX, siteZ, seed, true);
        YardSiteLog.debug("选址确认：x=" + siteX + ", z=" + siteZ
                + (followsView ? "（没选点，取精读窗口中心）" : "")
                + "，按区块精确定位，种子 " + seed);
        handoffToReveal(siteX, siteZ);
        cancelled = true;
        onProceed.run();
    }

    /**
     * 把精读场、当前视角和沙盘在屏幕上的位置交给进世界前那段落成动画。
     *
     * <p>动画开场要<b>接着同一张图</b>往下推镜头，所以除了相机快照，还得给它精读那帧的图区
     * （{@code mapX/mapY/mapSize}）：正交画面不是压在屏幕正中，而是压在这块区域的中心。
     * 交给出去之后要把 {@code planner} 摘干净，不然 {@link #removed()} 会替动画界面把线程关掉。
     */
    private void handoffToReveal(int siteX, int siteZ) {
        if (!YardSiteConfig.SITE_REVEAL_ANIM.get()) return;
        ChunkSitePlanner reveal = planner;
        if (reveal == null) return;
        planner = null;
        SiteRevealHandoff.offer(reveal, terrain.snapshot(), mapX, mapY, mapSize,
                siteX, siteZ);
    }

    private void goBack() {
        this.minecraft.setScreen(parent);
    }

    @Override
    public void onClose() {
        goBack();
    }

    @Override
    public void removed() {
        cancelled = true;
        if (editMode) SiteEditorPrefs.save();
        if (worker != null) worker.cancel(true);
        samplerExecutor.shutdownNow();
        scanExecutor.shutdownNow();
        if (planner != null) planner.close();
        // 大沙盘的采样器是常驻的（窗口能拖，随时要补采），界面关掉才停
        if (sampler != null) sampler.close();
    }
}
