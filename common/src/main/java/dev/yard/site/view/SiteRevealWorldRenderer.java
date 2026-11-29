package dev.yard.site.view;

import dev.yard.site.YardSiteConfig;
import dev.yard.site.YardSiteLog;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.yard.site.api.BlueprintBox;
import dev.yard.site.api.BlueprintLine;
import dev.yard.site.api.SitePlan;
import dev.yard.site.platform.FastVertex;
import dev.yard.site.platform.Platform;
import dev.yard.site.platform.SiteVbo;
import dev.yard.site.platform.Vertices;
import dev.yard.site.schematic.SchematicHiddenLines;
import dev.yard.site.structure.SurfaceMesh;
import dev.yard.site.worldgen.SiteRevealState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import org.lwjgl.opengl.GL11;

/**
 * 落成动画用的世界坐标沙盘。
 *
 * <h2>开场：接着精读那张图往下推，不叠第二张图</h2>
 * 点「确认并创建」那一帧，屏幕上是精读的<b>正交</b>画面（沙盘相机：地图平面按 yaw/pitch/roll 转，
 * 整张图等比放大，没有近大远小）。这一段直接把精读那张粗场拿来画，屏幕位置按开场进度在两种投影之间
 * 混合：进度 0 时逐像素等于精读画面（同一批格子、同一份高度和颜色、同一个屏幕原点，连柱子宽度滑杆、
 * 滚转角、拖动的半格差额、还没采完的长高动画都照搬），进度 1 时是纯透视。中间每一帧是<b>同一张图</b>
 * 在被拉长的镜头下移动，不是两张图在对 dissolve。
 *
 * <p>格子从「一格 16 方块」换成「一格 4 方块」发生在中途某一帧：粗场和细场问的是同一份区块采样结果，
 * 同一块地里两种格子的顶面高度和颜色完全一样，所以只要换的那一帧<b>画面里已经看不到细场窗口外面那圈
 * 地</b>，换源前后一个像素都不差。看不看得到由投影自己判（把细场的实心范围投到屏幕上，整个画面都在
 * 里面才换）；开场走完或登录了也强制换，不会一直挂着粗场。
 *
 * <p>空中机位是<b>侧着看院子</b>（俯角在 30~60 度里挑最浅还能盖住的），并且离院子远一点。这里有个硬
 * 约束：柱子要盖住整个画面，才能挡住还没网格化的真实区块；而画面下沿能看多远，是俯角和视野算出来的。
 * 所以动画段用长焦（视野最多 {@code AERIAL_FOV}，玩家设得更宽就按上限走，落机时才展开回去）：窄视野
 * 下同样的俯角盖得住的距离远得多，镜头就不用为了盖住画面而俯到接近顶视。
 *
 * <h2>登录后：那块地皮的数据到货、网格编译好，柱子才让位</h2>
 * <ul>
 *   <li>让位顺序<b>从庭院开始向外扩</b>：谁先开始淡由离院子中心的远近排。但顺序只是<b>最早</b>时刻，
 *       不是放行时刻——放行还要等这一块的区块数据到货，再留一段网格编译的余量，
 *       所以不会出现"柱子化了、底下还是空的"。</li>
 *   <li>等不到数据的块也有上限：<b>区块数据永远到不了</b>（超出客户端视距）的，到点按自己的排时刻走。
 *       这条是为了<b>收尾不再整片抹</b>：以前视距外那几百块一直吊着，等让位时间用满就被降落那一下
 *       整体淡掉，看着就是"唰地一起消失、间隔没了"。</li>
 *   <li>每一块都是<b>原地</b>淡掉：整块一起、不逐格错峰，镜头这一段又是定住的，所以既不会"一片柱子飘着化"，
 *       也不会"从某条边推到另一边"。淡出用 1.6 秒的五次曲线，开始化和淡完两头都缓。</li>
 *   <li>柱顶<b>一动不动</b>：从头到尾都用预读到的那一份地面高度，淡出期间不再滑到真实地表高度。
 *       以前那一滑（含树和旅社的 {@code WORLD_SURFACE}）看着就是"柱子往上长一边散掉"，像往上飘。
 *       真实地形（树、屋顶、更高的地面）是在柱子下面直接显出来的。</li>
 *   <li>收尾判据：<b>只等视距内的等待圈</b>（中心 ±8~10 区块，见 {@link #waitRadius}）——圈内每一块都放行、
 *       且最后开始淡的那块也淡完了，就可以落机；圈外那几百块（视距外，数据永远不来）不再吊着镜头。</li>
 *   <li>落机前还有一步 <b>收尾消散</b>（{@link #beginCollapse()}）：剩下没轮到的柱子在同一时刻开始、
 *       用 {@link #COLLAPSE_MS} 一起散干净，散完镜头才动——否则镜头一挪就会从还立着的柱子中间穿过去。</li>
 *   <li>空中段镜头极缓地自转（{@link #DRIFT_YAW_DEG}）并带一点俯仰呼吸：等着区块的那几秒不是一张静止图。</li>
 * </ul>
 *
 * <p>不是原版世界空间渲染：柱子画在 GUI 批里，和真地形的深度不共享；柱子所在处就是还没露出的地方。
 */
final class SiteRevealWorldRenderer {

    /**
     * 单格柱子淡出的时长。交接给真世界那一段要慢要缓：0.65 秒太急，柱子像被按掉而不是化掉。
     * 柱顶全程不动，只有透明度按这段走一条五次曲线。
     */
    static final int FADE_MS = 1600;
    /** 一整块地形完全消散需要的时长（现在就地淡，不逐格错峰，所以就是一个淡出时长）。 */
    private static final int REVEAL_TAIL_MS = FADE_MS;
    /**
     * 区块到货后给网格编译留的余量（毫秒）。柱子在的时候真实 section 照常画在遮罩下面，
     * 所以下面那块地的网格有没有上传好只能按时间估；估短了就是"柱子淡完了底下还是空的"。
     */
    private static final long MESH_COMPILE_MS = 1_200L;
    /** 这么久区块数据都没到（超出客户端视距，永远到不了）：按这块的排时刻放行，别吊着。 */
    private static final long DATA_MISS_MS = 2_500L;
    /** 登录后先等不透明底淡掉，再开始让柱子让位（毫秒）。 */
    private static final long REVEAL_DELAY_MS = 900L;
    /**
     * 让位从庭院中心扩散到场地边缘要多久（毫秒）。<b>交接必须从院子开始往外走</b>：玩家关心的是
     * "我的庭院先变成真的"，按区块到货先后淡会从某条边推向另一边（到货登记是逐行扫的）。
     * 这是每一块<b>最早</b>能让位的时刻，真实网格到了才真的让。
     */
    private static final long REVEAL_SPREAD_MS = 8_000L;
    /**
     * 落机前<b>只等这一圈</b>真实区块露出来（区块半径，含中心）：默认就等于客户端视距。
     *
     * <p>细场整张是 31×31＝961 个区块列，而视距 12 的客户端最多只加载得到 25×25 —— 外面那一圈
     * 永远等不到，以前就是被它们拖在天下十几秒（进度条分母 900+ 也是这么来的）。
     * 现在只数这一小圈：视距 12 → 半径 12 → 25×25＝625 块，正好是视距内看得见的那一片。
     *
     * <p>为什么按视距而不是更小：半径比视距小一圈时，画面边缘那一圈还是沙盘的假地形，
     * 落机时会"漏出来一点"再被真地形替掉，看着像闪。等满视距就不会有这道边。
     * 上下限只防极端设置：视距太小（≤8）时按 8 等，视距再大也不超过 12（沙盘本身只有 ±15 区块）。
     */
    private static final int WAIT_RADIUS_MIN = 8;
    private static final int WAIT_RADIUS_MAX = 12;
    /**
     * 等待圈内那一波让位的时长（毫秒）：从中心往外一圈圈走完，比整场的
     * {@link #REVEAL_SPREAD_MS} 快得多，镜头不用在空中干等。
     */
    private static final long REVEAL_SPREAD_NEAR_MS = 2_200L;
    /**
     * 收尾「剩下的沙盘一次性消散」的时长（毫秒）。这段时间里镜头<b>不动</b>：
     * 没轮到的柱子一起淡掉，散完再开始落机，不然镜头动起来时远处还立着一片柱子会穿帮。
     */
    static final int COLLAPSE_MS = 300;
    /**
     * 空中段镜头<b>朝一个方向</b>极缓地绕：{@value #DRIFT_DEG_PER_SEC}°/秒（一分钟约 90 度），
     * 开场进度过半后才起转，最大累计 {@value #DRIFT_MAX_DEG} 度。
     *
     * <p>不用来回摆（正弦）：摆动的观感是"镜头在犹豫"，而且每经过中线都要反向一次，看着像抖。
     * 单向慢绕就是一次很轻的环绕运动，落机时由 {@code lookBlend} 收回到玩家视线。
     */
    private static final float DRIFT_DEG_PER_SEC = 1.5F;
    private static final float DRIFT_MAX_DEG = 18.0F;
    /** 透视那一头的名义视野：正交和透视在这一头交接，这个数只决定透视侧自己的成像大小。 */
    private static final float START_FOV = 15.0F;
    /** 空中机位距离：离院子远一些，院子整体在画面里，水平方向也拉开。 */
    private static final float END_DISTANCE = 110.0F;
    /**
     * 动画段用的视野上限。窄视野 = 长焦：屏幕下沿的视线不会快压到水平线，
     * 于是沙盘能盖住的距离就成了真正看得见的距离，镜头才能保持<b>平视一点地侧着看</b>
     * 而不用俯到接近顶视。落机时再展开回玩家自己的视野。
     */
    private static final float AERIAL_FOV = 40.0F;
    /** 空中机位最多压到这么陡（超过就成从高往低往下看，不是要的构图）。 */
    private static final float AERIAL_PITCH_MAX = 45.0F;
    /** 空中机位至少有这么俯：太平就只剩一条地平线，院子读不出立体。 */
    private static final float AERIAL_PITCH_MIN = 30.0F;
    /**
     * 正交→透视的过渡时长（毫秒）。
     *
     * <p><b>这个值其实是「让动画铺满等待时间」的旋钮</b>：服务端预生成 spawn 那 529 个区块要
     * 十几秒，而 3 秒的 morph 会在第 4 秒就结束 —— 后面十几秒画面只剩极缓的环绕（1.5°/s），
     * 玩家感受到的就是「动画播完了还在卡」。把这段拉长（{@code -Dyardsite.reveal.intro.ms}），
     * morph 就能一直铺到登录前一瞬：每帧位移更小、卡顿不显眼，也不再有那段静止期。
     * 默认保持 3 秒（原来的观感），想试连贯可以设 8000~12000。
     */
    static final int INTRO_MS = intProperty("yardsite.reveal.intro.ms", 3000);

    private static int intProperty(String key, int fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Math.max(500, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
    /** 真实落点晚到时，镜头终点往新落点挪这么久（不重建、不重飞）。 */
    private static final int RETARGET_MS = 700;
    /** 屏幕外的剔除余量（像素）：近处一根柱子投影可以有一百多像素宽。 */
    private static final int CULL_MARGIN = 240;
    /** 判「细场盖住整屏」时屏幕四周让开的余量（像素）。 */
    private static final int COVER_MARGIN_PX = 24;
    /** 判覆盖时把细场实心圈外那一环切成多少个点。 */
    private static final int RING_SAMPLES = 64;
    /** 那一环再往外让出的余量（方块）：贴边的格子有边缘渐隐，别算成「盖得住」。 */
    private static final int RING_MARGIN_BLOCKS = 8;
    /**
     * 动画时间每帧最多累加这么多毫秒：建世界那几秒渲染线程会被堵住半秒到一秒多（日志里开场头两帧
     * 就是 296 / 1469 ms），一点不让追就等于镜头停住再启动；按 120 ms 追，堵住时只小跳一下
     * （约占整段开场的 4%），比冻住顺眼。
     */
    private static final long MAX_FRAME_MS = 120L;
    /**
     * morph 段单独用一个更小的封顶（默认 40 ms，{@code -Dyardsite.reveal.intro.maxframe}）。
     *
     * <p>120 ms 是给「登录后等区块露出来」那段的：那段本来就该等，堵住时小跳一下不影响。
     * 但 morph 是从正交图「接」过来的，只要跳一下，画面就从一个构图瞬移到另一个 ——
     * 40 ms ≈ 整段的 1.3%，堵住时几乎是「原地等」，恢复后也不会出现追赶式的猛冲。
     * 代价是卡得多时 morph 的墙钟时间会变长（正好也算把动画铺开）。
     */
    private static final long INTRO_MAX_FRAME_MS = longProperty("yardsite.reveal.intro.maxframe", 40L);

    /**
     * 交接门：起飞后这么久之内仍走立即路径（{@code -Dyardsite.reveal.bake.handover.ms}）。
     *
     * <p>以前这里用的是 {@code orthoWeight > 0.98F}，也就是「等缓动进度走过 2%」才让烘焙接手。
     * 但缓动进度是按帧累加、单帧封顶 {@link #INTRO_MAX_FRAME_MS} 的：帧越慢进度越慢 →
     * 烘焙越晚接手 → 帧继续慢，形成自锁。2026-11-28 实机就是 4 fps 下要 7 帧（≈1.5 s）
     * 才凑够那 2%，再加 410 ms 建表，整段 3 秒的镜头飞行有 2 秒以上是在 4 fps 里跑完的。
     *
     * <p>改成墙钟门之后不受封顶影响：第 1 帧仍走立即路径保住「点创建世界」那一眼的像素，
     * 第 2 帧起就交给烘焙。要退回旧行为把它调大即可。
     */
    private static final long HANDOVER_MS = handoverProperty("yardsite.reveal.bake.handover.ms", 120L);

    private static long handoverProperty(String key, long fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long longProperty(String key, long fallback) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Math.max(8L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
    /** 精读那套格子长高 + 淡入的时长和最低透明度，开场原样照搬。 */
    private static final int GROWTH_MS = 520;
    private static final float GROWTH_ALPHA_FLOOR = 0.25F;
    /**
     * 柱顶相对基准面的最小抬升（占竖向跨度的比例）。
     *
     * <p>必须和精读那个钳制是同一个数：精读 {@code collect} 里是
     * {@code height = clamp(height, 0.002F, …)} 的<b>模型单位</b>钳制，换成方块就是
     * {@code 0.002 / RELIEF × span}。以前这里写 0.05（大了 10 倍，300 格跨度下是 15 格），
     * 于是动画里所有低地/水边的柱子都比精读高一截，柱顶的地物被埋进柱子 ——
     * 作者 2026-11-28 报的「动画柱子比精读高一点，花草被柱子盖过」就是它。
     */
    private static final float WATER_SINK = 0.002F / SiteTerrainRenderer.RELIEF;

    private static final int TOP_UNSET = Integer.MIN_VALUE;
    private static final int GOLD = 0xFFFFD24A;

    /** 近平面：比它更近的端点要先裁掉（投影会翻到屏幕另一侧，出现横穿画面的怪线）。 */
    private static final float NEAR_PLANE = 0.12F;
    /** 晕的宽度倍数（同一条线再画一遍、三倍宽、很淡）。 */
    private static final float GLOW_SCALE = 2.8F;
    /** 线数超过这么多就不画晕了：顶点数翻倍，大建筑会顶不住。 */
    private static final int GLOW_LINE_LIMIT = 9000;
    /**
     * 屏幕高度 ÷ 垂直 FOV（弧度）：交给消隐层按距离算"一条棱占几个像素"。
     *
     * <p>远景里半格高的窗格、栏杆只有两三个像素，画出来全是噪点；这个尺度一给，它们自己就不画了。
     */
    private static float pixelsPerRadian() {
        Minecraft mc = Minecraft.getInstance();
        double fovDegrees = mc.options.fov().get();
        double half = Math.toRadians(fovDegrees) * 0.5;
        return (float) (mc.getWindow().getHeight() / (2.0 * Math.tan(half)));
    }


    /** 细节线（凹角、玻璃板/活板门这类薄片）的透明度和线宽倍数：看得见，但不能抢主轮廓。 */
    private static final float FINE_ALPHA = 0.62F;
    private static final float FINE_WIDTH = 0.62F;
    /** 结构线（凸棱但不是剪影）比基准线宽略收一点。 */
    private static final float MAIN_WIDTH = 0.9F;
    /** 外轮廓（剪影）再加重这么多（界面像素）。 */
    private static final float OUTLINE_EXTRA_WIDTH = 0.45F;

    /**
     * 开场要接上的那张精读画面。
     *
     * @param field   精读那张粗场（一格 = 一个区块），和细场共用同一份区块采样
     * @param view    精读最后一帧的相机快照（含屏幕缩放和像素平移）
     * @param mapX    沙盘图区左上角：正交画面压在这块区域的中心，不是屏幕正中
     * @param mapSize 图区边长，和 {@code mapX/mapY} 一起定出屏幕原点
     * @param siteX   落点方块坐标，开场那根金十字和占地框钉在它那一格
     */
    record Intro(SiteField field, SiteTerrainRenderer.View view,
                 int mapX, int mapY, int mapSize, int siteX, int siteZ) {}

    /** 细场（一格 4 方块）：换成它之后柱子要按区块抬高、按格子消散。 */
    private final SiteReliefField field;
    private final Intro intro;
    private SitePlan plan;

    // ── 正交侧：照搬精读那一帧 ───────────────────────────────────────────
    /** 精读沙盘转视角的三行（屏幕 x / 屏幕 y / 朝观察者），基在 {@link SiteTerrainRenderer#orthoRows}。 */
    private final float[] orthoRows = new float[9];
    private final float orthoOriginX;
    private final float orthoOriginY;
    /** 精读那帧的像素/方块（横向，柱子宽度已经乘进去了）。 */
    private final float orthoPxPerBlock;
    private final float orthoWidthScale;
    /** 精读窗口停在两个区块之间时那点差额，换算成方块。 */
    private final float orthoShiftX;
    private final float orthoShiftZ;
    /** 精读那帧一个模型单位等于多少方块（竖向比例也用它换算）。 */
    private final double orthoBlocksPerUnit;
    /** 竖向一个模型单位等于多少方块：占地框和十字那些余量按它折算，跟着粗场的竖向比例涨。 */
    private float heightUnitBlocks;

    // ── 透视侧 ─────────────────────────────────────────────────────────
    private final float siteYaw;
    private final float startPitch;
    private final float sitePitch;
    private final float endFov;
    /** 动画段真正用的视野：玩家设得比 {@link #AERIAL_FOV} 宽时按上限走，落机才展开回去。 */
    private final float aerialFov;
    /** D·tan(FOV/2)：视锥大小，按对数插值，镜头推进的观感均匀。 */
    private final float startK;
    private final float endK;
    private final float startFocusX;
    private final float startFocusZ;
    private final float baseY;
    /** 镜头终点：真实落点到了就从旧终点往新终点挪，不重建渲染器。 */
    private Vec3 focusFrom;
    private Vec3 focusTo;
    private Vec3 focus;
    private float retargetElapsed;

    /** 开场计时起点：第一次 tick 才记（界面可能先被建世界流程卡住几秒，别让镜头白飞）。0 = 还没开始。 */
    private long startedAt;
    /** 动画时间按帧累加、单帧封顶 50ms：卡一下不会让镜头瞬移。 */
    private long lastTickAt;
    private float introElapsed;

    /** 开场那段"正射平面图 → 透视"是否已经走完：C 段要等它走完再开始。 */
    boolean introDone() {
        return introElapsed >= INTRO_MS - 0.5F;
    }
    private float introEase;
    /** 这一帧正交侧的比重（1 = 就是精读那张图）。 */
    private float orthoWeight;
    /** 开场自动取景：内容的包围盒（世界坐标）和据此算出的终点镜头距离。 */
    private float[] fitBox;
    private double fitTarget = -1.0;
    /** 投影最多占屏幕宽/高的多少（留一圈边，别顶到边上）。 */
    private static final double FIT_FILL = 0.80;
    /** 这一帧的竖向压缩：开场按精读的比例，收尾展开成真实高度。 */
    private float heightScaleNow;
    /** 开场那张粗场（大沙盘）的竖向比例：史诗地形下按覆盖范围压扁过，见 {@code SiteField#reliefSpan}。 */
    private final float reliefSpan;
    /**
     * 开场那一帧的竖向比例（morph 的起点）：收尾是 1.0。
     *
     * <p>地物的世界尺寸要按 {@code heightScaleNow / heightScaleStart} 跟着柱子一起缩 ——
     * 柱子竖向从这条比例展开到 1，地物按同一条比例走，两者的比值整段恒定。
     */
    private final float heightScaleStart;
    /** 水面那层薄皮的厚度（方块），跟着竖向比例一起涨。 */
    private float waterFloor;

    // ── 这一帧画的是哪张场 ─────────────────────────────────────────────
    private SiteField drawField;
    private int drawFine;
    private int drawStep;
    private int drawBaseBlockX;
    private int drawBaseBlockZ;
    /** 最外圈侧壁的下沿：精读那帧是基准面，细场那帧是世界最低处。 */
    private float wallFloor;
    private boolean drawingIntro;

    private final int fineStep;
    private final int fineHalf;
    private final int fineBaseBlockX;
    private final int fineBaseBlockZ;

    // ── 开场地物（交接自精读，同一套哈希摆位）────────────────────────────
    /** 地物永远按精读那张粗场取数（一格 1 区块），和精读帧的摆法逐位一致。 */
    private final SiteField propField;
    private final int propFine;
    private final int propStep;
    private final int propPer;
    private final int propBaseX;
    private final int propBaseZ;
    /** 精读里一格地物 = 2.1 个世界方块：开场正交和精读帧逐像素同大。 */
    private static final float PROP_UNIT = 2.1F;
    /** 落成阶段（蓝图案开始生长）地物整体淡出的时长：镜头已到位，真世界即将接管。 */
    private static final long PROP_FADE_MS = 500L;
    /** 柱子侧壁「草皮 lip」的高度：精读是 0.012 模型-z = 9 真实方块，随竖向 morph 缩放。 */
    private static final float WALL_LIP_BLOCKS =
            0.012F * SiteTerrainRenderer.VERTICAL_BLOCKS / SiteTerrainRenderer.RELIEF;
    /**
     * 四面墙的亮度：精读同款 {@code faceLight}（西北太阳 + 正对相机补光），按冻结的
     * 精读旋转（{@code orthoRows[6]/[7]}）构造时算一次，整段动画不变。柱子（顶 lightX、
     * 底 ×0.62，和精读 wall() 同一个梯度）和地物（四面均匀色，精读 box() 的侧面就是
     * 单色）共用——交接帧的光照才逐位一致。以前柱子是一套固定方向光
     * （0.82/0.56/0.70/0.46，北面最暗），和精读（北/西面最亮、≥0.78）是两代约定。
     */
    private float lightEast;
    private float lightWest;
    private float lightSouth;
    private float lightNorth;
    private SiteTerrainRenderer.PropInstance[] propInst = new SiteTerrainRenderer.PropInstance[0];
    private float[] propPx = new float[0];
    private float[] propPz = new float[0];
    private float[] propTop = new float[0];
    private float[] propDepth = new float[0];
    private float[] propAlpha = new float[0];
    private int[] propOrder = new int[0];
    private int[] propCellRgb = new int[0];
    private int propCount;
    /** 落成阶段的地物整体淡出系数（1 = 全显示，0 = 淡完）；由 render 每帧按蓝图案时长算。 */
    private float propFade = 1.0F;
    /** 每格这一帧画过没有的戳：被视锥剔掉/还没就绪的格子不携带地物。 */
    private int[] cellStamp;
    private int frameId;
    private final java.util.ArrayList<SiteTerrainRenderer.PropInstance> scratchReveal =
            new java.util.ArrayList<>();
    /** 这一格的水色缓存（-1 = 没算过）：细场阶段粗场的 colorAtCell 每帧不再重算。 */
    private int[] propRgbCache;

    /** 细场覆盖的区块网格：数据到货时刻（+1，0 = 还没到）。 */
    private final int chunkBaseX;
    private final int chunkBaseZ;
    private final int chunkCols;
    private final int chunkRows;
    private final long[] dataAt;
    /** 每一块地形定下来的淡出开始时刻（-1 = 还没定，还在等网格/到货）。 */
    private final long[] fadeAt;
    /** 每一块地形按离庭院中心的远近排出来的<b>最早</b>让位时刻（毫秒，相对动画时钟）。 */
    private final long[] waveAt;
    private final int total;
    /** 落机前要等的区块半径（区块，含中心）。 */
    private final int waitRadius;
    /** 等待圈里有几个区块列（进度条的分母）。 */
    private final int waitTotal;
    /** 这个区块列在不在等待圈里：只有圈里的算进度、算"还没好"。 */
    private final boolean[] waitZone;
    /** 收尾整体消散的开始时刻（-1 = 还没开始）。 */
    private long collapseAt = -1L;
    /** 预读的平台高度（一格算一次存着）：淡出期间柱顶不再变，所以只用这一份。 */
    private final int[] preTop;
    private final float[] cellAlpha;
    private final float[] cellGrowth;
    /** 这一帧的颜色：收集时按行序取（对区块缓存友好），绘制按深度序时直接用。 */
    private final int[] cellRgb;
    /** 侧壁上/下色（草皮→土石两段式，和精读 colSideTop/Bottom 同一个公式）；-1 = 没算过。 */
    private final int[] cellSideTop;
    private final int[] cellSideBottom;
    private final int[] order;
    private final float[] depthKey;
    private final int[] orderCount = new int[1];

    /** 露真世界的动画时钟：登录后开始，按帧累加、单帧封顶 {@code MAX_FRAME_MS}（外面卡住不会跳过一段）。 */
    private long revealClockMs;
    private long lastRevealTickAt;
    private boolean revealClockStarted;
    /** 淡完了的区块列数（进度条）。 */
    private int ready;
    /** 还没定下淡出时刻的区块列数：非 0 就不能落机。 */
    private int waiting;
    /** 已经定下来的淡出时刻里最晚的那一个（收尾要等它淡完）。 */
    private long maxFadeStart;
    /** 淡出放行方式各用了多少块（诊断用）。 */
    private int provenByData;
    private int provenByMiss;

    /** 基准机位（相机接管 / 落机插值用），每帧由 tick 重算。 */
    private Vec3 eye = Vec3.ZERO;
    private float yaw;
    private float pitch;
    /** 空中段累计绕了多少度（单向累加，收尾消散时停）。 */
    private float orbitDeg;
    private float fov = START_FOV;
    private Vec3 look = new Vec3(0.0, 0.0, 1.0);
    private Vec3 right = new Vec3(-1.0, 0.0, 0.0);
    private Vec3 up = new Vec3(0.0, 1.0, 0.0);

    /** 这一帧画柱子用的机位：平时等于基准机位，落机时跟着真世界一起插值。 */
    private Vec3 drawEye = Vec3.ZERO;
    private Vec3 drawLook = new Vec3(0.0, 0.0, 1.0);
    private Vec3 drawRight = new Vec3(-1.0, 0.0, 0.0);
    private Vec3 drawUp = new Vec3(0.0, 1.0, 0.0);
    private double drawProjF = 1.0 / Math.tan(Math.toRadians(START_FOV) * 0.5);
    private double aspect = 1.0;
    private int width = 1;
    private int height = 1;
    /** 这一帧的时间，格子的长高比例要用（收集和平顶面两次算同一个值）。 */
    private long frameNow;
    /** 这一格朝相机的方向（正交与透视按进度混合），四面判面共用。 */
    private float camX;
    private float camZ;
    /** 这一帧「1 个世界方块高 = 多少屏幕像素」（竖向）：侧壁太薄就不画，见 {@link #terrainWall}。 */
    private float wallPxPerBlock = 100.0F;

    /** 上一帧沙盘各段耗时（诊断用）。 */
    private long lastCollectNs;
    private long lastSortNs;
    private long lastDrawNs;
    private long lastFlushNs;

    SiteRevealWorldRenderer(SiteReliefField field, SitePlan plan, Intro intro) {
        this.field = field;
        this.intro = intro;
        this.plan = plan;
        SiteTerrainRenderer.View view = intro.view();
        SiteField coarse = intro.field();

        this.focus = new Vec3(plan.plotCenterX(), plan.originY() + 5.0, plan.plotCenterZ());
        this.focusFrom = this.focus;
        this.focusTo = this.focus;
        this.siteYaw = 180.0F - (float) Math.toDegrees(view.yaw());
        // 精读的俯仰和透视相机的俯仰是同一个含义（往下多少度），开场先原样接上
        this.startPitch = Mth.clamp(90.0F - (float) Math.toDegrees(view.pitch()), 5.0F, 89.0F);
        this.endFov = Minecraft.getInstance().options.fov().get();
        this.aerialFov = Math.min(endFov, AERIAL_FOV);
        this.yaw = this.siteYaw;
        this.pitch = this.startPitch;

        // 正交侧：屏幕原点 = 交接过来那块图区的中心 + 精读那帧的像素平移
        this.orthoOriginX = intro.mapX() + intro.mapSize() / 2.0F + view.panX();
        this.orthoOriginY = intro.mapY() + intro.mapSize() / 2.0F + view.panY();
        this.orthoBlocksPerUnit = Math.max(1.0, (coarse.fine() - 1) * coarse.step() * 0.5);
        // 竖向比例跟这张粗场（大沙盘）一致：史诗地形下它被等比压扁过，开场正交那一帧
        // 要和沙盘逐像素对齐，收尾再展开成真实高度
        this.reliefSpan = coarse.reliefSpan() > 1.0F
                ? coarse.reliefSpan() : SiteTerrainRenderer.VERTICAL_BLOCKS;
        this.heightScaleStart = reliefSpan > 1.0E-4F
                ? (float) (SiteTerrainRenderer.RELIEF * orthoBlocksPerUnit / reliefSpan) : 1.0F;
        this.orthoWidthScale = view.widthScale();
        // 精读那帧：一个模型单位 = orthoBlocksPerUnit 方块，横向撑开在投影里各轴自己乘
        this.orthoPxPerBlock = (float) (view.scale() / orthoBlocksPerUnit);
        this.orthoShiftX = coarse.originShiftX() * (float) orthoBlocksPerUnit;
        this.orthoShiftZ = coarse.originShiftY() * (float) orthoBlocksPerUnit;
        SiteTerrainRenderer.orthoRows(view.yaw(), view.pitch(), view.roll(), orthoRows);
        // 墙面亮度按冻结的精读旋转现算（和精读 faceLight 同一个公式）：
        // 开场第一帧和精读逐位一致，整段动画也不再变
        float viewLen = (float) Math.sqrt(orthoRows[6] * orthoRows[6] + orthoRows[7] * orthoRows[7]);
        if (viewLen < 1.0E-4F) viewLen = 1.0F;
        float viewX = orthoRows[6] / viewLen;
        float viewY = orthoRows[7] / viewLen;
        this.lightEast = SiteTerrainRenderer.faceLight(1.0F, 0.0F, viewX, viewY);
        this.lightWest = SiteTerrainRenderer.faceLight(-1.0F, 0.0F, viewX, viewY);
        this.lightSouth = SiteTerrainRenderer.faceLight(0.0F, 1.0F, viewX, viewY);
        this.lightNorth = SiteTerrainRenderer.faceLight(0.0F, -1.0F, viewX, viewY);

        this.fineStep = (int) Math.ceil(field.step());
        this.fineHalf = (field.fine() - 1) / 2;
        this.fineBaseBlockX = (int) Math.floor(field.centerX() - fineHalf * (double) field.step());
        this.fineBaseBlockZ = (int) Math.floor(field.centerZ() - fineHalf * (double) field.step());
        this.startFocusX = coarse.centerX();
        this.startFocusZ = coarse.centerZ();
        this.baseY = coarse.seaLevel() - 4.0F;
        // 开场正交画面里「一个模型单位 = orthoBlocksPerUnit 方块」，所以像素/方块就是上面那个比值
        this.startK = Minecraft.getInstance().getWindow().getGuiScaledHeight() * 0.5F / orthoPxPerBlock;
        this.endK = END_DISTANCE * (float) Math.tan(Math.toRadians(aerialFov) * 0.5);
        // 终点距离先按常数占位；取景盒子一到就滑到"装得下整栋"的距离（见 updateFitTarget）
        this.fitTarget = endK / Math.tan(Math.toRadians(aerialFov) * 0.5);
        this.sitePitch = solveAerialPitch();

        int maxSide = Math.max(field.fine(), coarse.fine());
        int maxCells = maxSide * maxSide;
        this.preTop = new int[maxCells];
        this.cellAlpha = new float[maxCells];
        this.cellGrowth = new float[maxCells];
        this.cellRgb = new int[maxCells];
        this.cellSideTop = new int[maxCells];
        this.cellSideBottom = new int[maxCells];
        this.order = new int[maxCells];
        this.depthKey = new float[maxCells];
        this.cellStamp = new int[maxCells];
        java.util.Arrays.fill(preTop, TOP_UNSET);
        java.util.Arrays.fill(cellRgb, -1);
        java.util.Arrays.fill(cellSideTop, -1);
        java.util.Arrays.fill(cellSideBottom, -1);
        // 开场地物：永远按精读那张粗场取数（一格 1 区块），换到细场后跟着所在
        // 细格的柱子淡出；摆位哈希和精读完全一致，交接前后一棵树都不会挪窝
        this.propField = coarse;
        // 地物按「柱子」摆，一根柱子一团：精读就是 perColumn×perColumn 个细格算一根柱子、
        // 一组地物。以前这里用 fine()（= columns × per），等于在每根柱子的范围内摆了 per² 组，
        // 地物密度翻两番、位置也和精读对不上（作者 2026-11-28 报「地物的位置似乎会变」）。
        this.propFine = coarse.columns();
        this.propPer = Math.max(1, coarse.perColumn());
        this.propStep = (int) Math.ceil(coarse.step() * coarse.perColumn());
        int propHalf = (coarse.columns() - 1) / 2;
        this.propBaseX = (int) Math.floor(coarse.centerX()
                - propHalf * (double) (coarse.step() * coarse.perColumn())) - propStep / 2;
        this.propBaseZ = (int) Math.floor(coarse.centerZ()
                - propHalf * (double) (coarse.step() * coarse.perColumn())) - propStep / 2;
        this.propRgbCache = new int[propFine * propFine];
        java.util.Arrays.fill(propRgbCache, -1);
        useIntroSource();

        int maxBlockX = fineBaseBlockX + (field.fine() - 1) * fineStep + fineStep - 1;
        int maxBlockZ = fineBaseBlockZ + (field.fine() - 1) * fineStep + fineStep - 1;
        this.chunkBaseX = Math.floorDiv(fineBaseBlockX, 16);
        this.chunkBaseZ = Math.floorDiv(fineBaseBlockZ, 16);
        this.chunkCols = Math.floorDiv(maxBlockX, 16) - chunkBaseX + 1;
        this.chunkRows = Math.floorDiv(maxBlockZ, 16) - chunkBaseZ + 1;
        this.total = chunkCols * chunkRows;
        this.dataAt = new long[total];
        this.waveAt = new long[total];
        this.fadeAt = new long[total];
        java.util.Arrays.fill(fadeAt, -1L);

        // 等待圈：以细场中心区块为中心的方形（切比雪夫距离），默认按客户端视距来
        int renderDistance = Minecraft.getInstance().options.renderDistance().get();
        this.waitRadius = Mth.clamp(renderDistance, WAIT_RADIUS_MIN, WAIT_RADIUS_MAX);
        this.waitZone = new boolean[total];
        int centerChunkX = field.centerChunkX();
        int centerChunkZ = field.centerChunkZ();
        int zone = 0;
        for (int row = 0; row < chunkRows; row++) {
            for (int col = 0; col < chunkCols; col++) {
                boolean in = Math.abs(chunkBaseX + col - centerChunkX) <= waitRadius
                        && Math.abs(chunkBaseZ + row - centerChunkZ) <= waitRadius;
                waitZone[row * chunkCols + col] = in;
                if (in) zone++;
            }
        }
        this.waitTotal = zone;
        recomputeWave();
        YardSiteLog.debug("落机等待范围：中心 ±" + waitRadius + " 区块（" + waitTotal
                + " 块；整张细场 " + chunkCols + "×" + chunkRows + "＝" + total
                + " 块，视距 " + renderDistance + "）");
    }

    /** 开场画精读那张粗场：粗场的格子中心落在「图心 + (格序 − 半宽)·一步」上，所以再退半格。 */
    private void useIntroSource() {
        SiteField coarse = intro.field();
        int step = (int) Math.ceil(coarse.step());
        int half = (coarse.fine() - 1) / 2;
        drawingIntro = true;
        drawField = coarse;
        drawFine = coarse.fine();
        drawStep = step;
        drawBaseBlockX = (int) Math.floor(coarse.centerX() - half * (double) coarse.step()) - step / 2;
        drawBaseBlockZ = (int) Math.floor(coarse.centerZ() - half * (double) coarse.step()) - step / 2;
        wallFloor = baseY;
    }

    /** 换成细场（一格 4 方块）：两份场问的是同一批区块，切换那一帧画面不动。 */
    private void useFineSource() {
        // 烘焙表是按「上一张场的格子下标」建的（含每格的矩阵位置、墙掩码、所在区块），
        // 换源之后全部失效：连同工作线程一起扔掉，下一帧按新源重烘。
        dropBake();
        drawingIntro = false;
        drawField = field;
        drawFine = field.fine();
        drawStep = fineStep;
        drawBaseBlockX = fineBaseBlockX;
        drawBaseBlockZ = fineBaseBlockZ;
        wallFloor = field.minY();
        // 缓存是按格子下标存的，下标换了一套含义，重头存
        java.util.Arrays.fill(preTop, TOP_UNSET);
        java.util.Arrays.fill(cellRgb, -1);
        java.util.Arrays.fill(cellSideTop, -1);
        java.util.Arrays.fill(cellSideBottom, -1);
        YardSiteLog.debug("落成开场接细场：开场进度 "
                + String.format(java.util.Locale.ROOT, "%.2f", introEase)
                + (revealClockStarted ? "（登录了）" : "（细场已经盖住整屏）"));
    }

    /**
     * 空中机位的俯角：在 30~60 度里取「细场实心范围还盖得住整屏」最浅的那一个，越侧越好。
     * 段首那段「慢速前蹭」的废话已经删了：镜头从开场结束到落机就是定住的。
     */
    private float solveAerialPitch() {
        float lo = Math.max(startPitch, AERIAL_PITCH_MIN);
        if (lo >= AERIAL_PITCH_MAX) return AERIAL_PITCH_MAX;
        Minecraft mc = Minecraft.getInstance();
        int w = mc.getWindow().getGuiScaledWidth();
        int h = mc.getWindow().getGuiScaledHeight();
        double projF = 1.0 / Math.tan(Math.toRadians(aerialFov) * 0.5);
        for (float candidate = lo; candidate <= AERIAL_PITCH_MAX; candidate += 1.0F) {
            if (fineRingIsOffScreenPose(poseAt(candidate, w, h), projF, w, h)) return candidate;
        }
        return AERIAL_PITCH_MAX;
    }

    /** 按给定俯角摆一个空中机位（只为判覆盖用，不进动画）。 */
    private Pose poseAt(float aerialPitch, int w, int h) {
        double distance = endK / Math.tan(Math.toRadians(aerialFov) * 0.5);
        double yr = Math.toRadians(siteYaw);
        double pr = Math.toRadians(aerialPitch);
        Vec3 axis = new Vec3(-Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        Vec3 side = new Vec3(-Math.cos(yr), 0.0, -Math.sin(yr));
        Vec3 sky = side.cross(axis).normalize();
        Vec3 eyeAt = focusTo.subtract(axis.scale(distance));
        return new Pose(eyeAt, axis, side, sky, (double) w / h);
    }

    /** 一套机位：判覆盖要用两次（解俯仰时是还没开演的假设机位，跑起来用的是这一帧的）。 */
    private record Pose(Vec3 eye, Vec3 look, Vec3 right, Vec3 up, double aspect) {}

    // ── 相机 / 进度 ─────────────────────────────────────────────────────

    /** 每帧更新相机和区块状态；登录前 mc.level 为 null，不会开始露真世界。 */
    void tick(Minecraft mc, long now) {
        updateCamera(now);
        updateChunks(mc, now);
    }

    private void updateCamera(long now) {
        if (startedAt == 0L) {
            startedAt = now;
            lastTickAt = now;
        }
        // 动画时间按帧累加、单帧封顶：morph 段用很小的封顶（见 INTRO_MAX_FRAME_MS），
        // 卡住时镜头几乎原地等；进了「等区块」那段才放宽到 MAX_FRAME_MS
        long cap = introElapsed < (float) INTRO_MS ? INTRO_MAX_FRAME_MS : MAX_FRAME_MS;
        long delta = Math.min(cap, Math.max(0L, now - lastTickAt));
        lastTickAt = now;
        introElapsed = Math.min((float) INTRO_MS, introElapsed + delta);
        retargetElapsed = Math.min((float) RETARGET_MS, retargetElapsed + delta);
        float t = introElapsed / (float) INTRO_MS;
        float e = smooth(t);
        this.introEase = e;
        this.orthoWeight = 1.0F - e;
        this.focus = focusFrom.lerp(focusTo, smooth(retargetElapsed / (float) RETARGET_MS));
        // 整段用同一个视野（落定机位那个），不靠镜头变焦：画面变大完全来自摄像机真的飞近，
        // 起点距离按「半屏高度 = 沙盘那张图的方块数」反推，和正交画面同尺度。
        fov = aerialFov;
        if (collapseAt < 0L) updateFitTarget(delta);
        float startDistance = startK / (float) Math.tan(Math.toRadians(aerialFov) * 0.5);
        float endDistance = fitTarget > 0.0 ? (float) fitTarget
                : endK / (float) Math.tan(Math.toRadians(aerialFov) * 0.5);
        // 距离在对数空间插值：每秒缩小的比例一样，飞行速度看着均匀，不会后段突然加速
        float distance = (float) Math.exp(Mth.lerp(e, (float) Math.log(startDistance),
                (float) Math.log(endDistance)));
        // 空中段朝同一方向极缓地绕（不是来回摆），等着区块的那几秒就不像一张静止图。
        // ramp 从开场过半之后才起转，接图那一帧和精读画面逐像素一致；收尾消散那 300 ms 停转，
        // 落机时再由 lookBlend 收回玩家视线。
        float ramp = smooth(Mth.clamp((introElapsed - INTRO_MS * 0.5F) / (INTRO_MS * 0.5F), 0.0F, 1.0F));
        if (collapseAt < 0L) {
            this.orbitDeg = Math.min(DRIFT_MAX_DEG,
                    orbitDeg + DRIFT_DEG_PER_SEC * ramp * (delta / 1000.0F));
        }
        yaw = siteYaw + orbitDeg;
        pitch = Mth.lerp(e, startPitch, sitePitch);
        // 中途沿一条「抬起再落回」的弧线飞（两头为 0）：直着冲过去的时候，半路会正好贴着山坡
        // 或沙盘柱子；抬起来时仍然看向同一个焦点，只是俯角临时加大，建筑不会甩出画面。
        double lift = Math.sin(Math.PI * (double) e)
                * Mth.clamp(0.10 * (startDistance - endDistance), 8.0F, 96.0F);
        if (lift > 0.001) {
            double pr0 = Math.toRadians(pitch);
            double horizontal = distance * Math.cos(pr0);
            double vertical = distance * Math.sin(pr0) + lift;
            distance = (float) Math.hypot(horizontal, vertical);
            pitch = (float) Math.toDegrees(Math.atan2(vertical, horizontal));
        }
        double yr = Math.toRadians(yaw);
        double pr = Math.toRadians(pitch);
        look = new Vec3(-Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        right = new Vec3(-Math.cos(yr), 0.0, -Math.sin(yr));
        up = right.cross(look).normalize();
        float fx = Mth.lerp(e, startFocusX, (float) focus.x);
        // 正交画面以「基准面」(seaLevel−4) 的图心为屏幕中心，开头也按这个高度对，
        // 推近的同时抬到真实机位的聚焦高度，免得一开始整体上下错几像素
        float fy = Mth.lerp(e, baseY, (float) focus.y);
        float fz = Mth.lerp(e, startFocusZ, (float) focus.z);
        Vec3 fitFocus = new Vec3(fx, fy, fz);
        eye = fitFocus.subtract(look.scale(distance));
        // 竖向比例跟着粗场（大沙盘）现值走：史诗地形下它被按范围压扁过，两侧用同一个数才对得上
        float span = reliefSpan;
        heightScaleNow = Mth.lerp(e, (float) (SiteTerrainRenderer.RELIEF * orthoBlocksPerUnit / span), 1.0F);
        waterFloor = WATER_SINK * span;
        heightUnitBlocks = span / SiteTerrainRenderer.RELIEF;
        setDrawCamera(eye, yaw, pitch, fov);
    }

    /**
     * 终点取景距离：用<b>落定后</b>的机位（俯仰、视野、落点）反推，不跟当前过渡参数走，
     * 所以整段过渡只有一条平滑的目标；真实落点/结构尺寸后到时目标自己滑过去，镜头不会跳。
     */
    private void updateFitTarget(long delta) {
        // 终点机位要算上开场那点环绕（落定后镜头还在原处），否则大结构可能被绕出画面
        double yr = Math.toRadians(siteYaw + orbitDeg);
        double pr = Math.toRadians(sitePitch);
        Vec3 endLook = new Vec3(-Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        Vec3 endRight = new Vec3(-Math.cos(yr), 0.0, -Math.sin(yr));
        Vec3 endUp = endRight.cross(endLook).normalize();
        double need = fitDistanceFor(focus, endLook, endRight, endUp,
                Math.tan(Math.toRadians(aerialFov) * 0.5));
        if (need <= 0.0) return;
        if (fitTarget <= 0.0) {
            fitTarget = need;
        } else {
            // 目标按 0.35 秒的时间常数滑：晚到的落点只是让终点慢慢挪，不会把已经在飞的镜头拽一下
            double blend = 1.0 - Math.exp(-Math.min(0.25, delta / 1000.0) / 0.35);
            fitTarget += (need - fitTarget) * blend;
        }
    }

    /**
     * 落机阶段让柱子跟着真世界的相机一起插值。
     * 只改绘制机位，不动基准机位，否则 {@code cameraTargetFor} 会在上一帧的结果上再插一次。
     */
    void setDrawCamera(Vec3 eye, float yaw, float pitch, float fov) {
        this.drawEye = eye;
        this.drawProjF = 1.0 / Math.tan(Math.toRadians(fov) * 0.5);
        double yr = Math.toRadians(yaw);
        double pr = Math.toRadians(pitch);
        this.drawLook = new Vec3(-Math.sin(yr) * Math.cos(pr), -Math.sin(pr), Math.cos(yr) * Math.cos(pr));
        this.drawRight = new Vec3(-Math.cos(yr), 0.0, -Math.sin(yr));
        this.drawUp = drawRight.cross(drawLook).normalize();
    }

    /**
     * 接管取景：给一份内容包围盒，开场那段按它把镜头推到"正好装得下"的距离。
     *
     * <p>{@code null} 或空盒子 = 不自动取景，回到原来按 {@code k} 推的机位。
     */
    void fitBounds(SiteBlueprint blueprint) {
        if (blueprint == null) {
            return;
        }
        float[] box = new float[6];
        float x0 = blueprint.plotMinX;
        float z0 = blueprint.plotMinZ;
        float x1 = blueprint.plotMaxX;
        float z1 = blueprint.plotMaxZ;
        float y0 = blueprint.baseY;
        float y1 = blueprint.baseY + Math.max(1.0F, blueprint.heightBlocks);
        if (blueprint.surface != null && blueprint.surface.count > 0) {
            // 用真实几何：屋外的花盆、招牌、烟囱都算进去，比占地矩形准
            blueprint.surface.bounds(box);
            x0 = box[0];
            y0 = box[1];
            z0 = box[2];
            x1 = box[3];
            y1 = box[4];
            z1 = box[5];
        }
        fitBox = new float[]{x0, y0, z0, x1, y1, z1};
        YardSiteLog.debug("开场自动取景：内容 " + Math.round(x1 - x0) + "×" + Math.round(y1 - y0)
                + "×" + Math.round(z1 - z0) + " 格，按投影比例定镜头距离");
    }

    /**
     * 让包围盒的 8 个角都落在屏幕 {@value #FIT_FILL} 以内，需要多远？
     *
     * <p>用透视投影本身反推（不是近似球半径）：角点在相机坐标里横向 {@code sx}、
     * 纵向 {@code sy}、进深 {@code along + d}，要求 {@code |sx|/(depth·tan·aspect) ≤ fill} 与
     * {@code |sy|/(depth·tan) ≤ fill}，解出每个角要求的最小 {@code d}，取最大那个。
     *
     * @return 需要的距离（格）；{@code ≤ 0} = 没有取景数据
     */
    private double fitDistanceFor(Vec3 focus, Vec3 look, Vec3 right, Vec3 up, double tanHalf) {
        if (fitBox == null || tanHalf <= 0.0 || fitBox[3] <= fitBox[0]) return -1.0;
        double aspect = this.aspect > 0.1 ? this.aspect : 16.0 / 9.0;
        double need = 0.0;
        for (int i = 0; i < 8; i++) {
            double px = (i & 1) == 0 ? fitBox[0] : fitBox[3];
            double py = (i & 2) == 0 ? fitBox[1] : fitBox[4];
            double pz = (i & 4) == 0 ? fitBox[2] : fitBox[5];
            double dx = px - focus.x;
            double dy = py - focus.y;
            double dz = pz - focus.z;
            double along = dx * look.x + dy * look.y + dz * look.z;
            double sx = Math.abs(dx * right.x + dy * right.y + dz * right.z);
            double sy = Math.abs(dx * up.x + dy * up.y + dz * up.z);
            need = Math.max(need, sx / (FIT_FILL * tanHalf * aspect) - along);
            need = Math.max(need, sy / (FIT_FILL * tanHalf) - along);
        }
        // 太近会穿进模型里：至少留一个包围盒对角线的距离
        double diagonal = Math.sqrt(Math.pow(fitBox[3] - fitBox[0], 2)
                + Math.pow(fitBox[4] - fitBox[1], 2) + Math.pow(fitBox[5] - fitBox[2], 2));
        return Math.max(need, diagonal * 0.9);
    }

    private void updateChunks(Minecraft mc, long now) {
        if (mc.level == null || mc.levelRenderer == null) return;
        if (!revealClockStarted) {
            revealClockStarted = true;
            lastRevealTickAt = now;
        } else {
            revealClockMs += Math.min(MAX_FRAME_MS, Math.max(0L, now - lastRevealTickAt));
            lastRevealTickAt = now;
        }

        int done = 0;
        int pending = 0;
        long latest = 0L;
        for (int row = 0; row < chunkRows; row++) {
            for (int col = 0; col < chunkCols; col++) {
                int index = row * chunkCols + col;
                if (dataAt[index] == 0L
                        && Platform.client().chunkArrived(mc.level, chunkBaseX + col, chunkBaseZ + row)) {
                    // +1：0 继续表示“还没到货”
                    dataAt[index] = revealClockMs + 1L;
                }
                long start = fadeAt[index];
                if (start < 0L) {
                    start = fadeStartNow(index);
                    if (start < 0L) {
                        // 只有等待圈里的才算"还没好"：圈外那些视距外的区块永远等不到，
                        // 让它们自己去散，最后一起收尾
                        if (waitZone[index]) pending++;
                        continue;
                    }
                    fadeAt[index] = start;   // 一定住：定了就不再改，不然淡到一半会跳
                }
                if (!waitZone[index]) continue;
                if (start > latest) latest = start;
                if (revealClockMs >= start + fadeLen(start)) done++;
            }
        }
        ready = done;
        waiting = pending;
        if (latest > maxFadeStart) maxFadeStart = latest;
    }

    /**
     * 这一块现在能不能定下淡出时刻（-1 = 还不能，继续盖着）。
     *
     * <p>放行要同时满足两件事：轮到它了（{@code waveAt}，从庭院向外排）和它身下那块真实地形
     * <b>已经有数据、且留够了网格编译的时间</b>。数据迟迟不来的（视距外）到自己的上限就按排时刻走——
     * 不然它们会一直吊着，最后被降落那一下整体淡掉，看着就是"柱子唰地一起消失"。
     */
    private long fadeStartNow(int index) {
        long wave = REVEAL_DELAY_MS + waveAt[index];
        long data = dataAt[index];
        if (data == 0L) {
            if (revealClockMs < wave + DATA_MISS_MS) return -1L;
            provenByMiss++;
            return revealClockMs;   // 视距外：区块永远不来，到点就让它跟着自己的排时刻淡
        }
        provenByData++;
        return Math.max(wave, data - 1L + MESH_COMPILE_MS);
    }

    private int chunkIndex(int chunkX, int chunkZ) {
        int col = chunkX - chunkBaseX;
        int row = chunkZ - chunkBaseZ;
        if (col < 0 || row < 0 || col >= chunkCols || row >= chunkRows) return -1;
        return row * chunkCols + col;
    }

    /**
     * 柱顶（未压缩的方块高度）：这一格预读到的那一份地面高度，<b>从头到尾不变</b>。
     *
     * <p>以前这一块开始淡出时会把柱顶从预读平台滑到真实地表高度（WORLD_SURFACE 含树和旅社），
     * 结果就是"柱子往上长一边散掉"，看着像往上飘。现在柱子位置完全钉住，只有透明度在降，
     * 真实地形（树、屋顶、更高的地面）是在它下面直接显出来的。
     */
    private float rawTop(int ci, int cj) {
        int index = cj * drawFine + ci;
        int pre = preTop[index];
        if (pre == TOP_UNSET) {
            // 一格的预读高度采到就不会再变（窗口锚点交接后不再挪），存一次，别每帧问五遍。
            // 大沙盘（开场那张）一根柱子盖 per×per 个细格，高度要按<b>柱子</b>取
            // （3×3 采样中位数，和精读 prepareColumn 同一份），否则同一根柱子的 2×2 个细格
            // 会各用各的高度，柱顶裂成四块、还多出一圈内部侧壁。
            int per = drawField.perColumn();
            pre = per > 1
                    ? SiteTerrainRenderer.columnSurface(drawField, ci / per, cj / per)
                    : drawField.surfaceAtCell(ci, cj);
            preTop[index] = pre;
        }
        return pre;
    }

    /**
     * 这一格的观感（顶色 + 侧壁上/下色）：开场那张大沙盘按<b>一根柱子</b>取（和精读完全同源），
     * 细场一格就是一根柱子，逐格取即可。
     */
    private SiteTerrainRenderer.TerrainLook lookOf(int ci, int cj) {
        int per = drawField.perColumn();
        if (per > 1) return SiteTerrainRenderer.columnLook(drawField, ci / per, cj / per);
        return SiteTerrainRenderer.terrainLook(drawField, ci, cj, 1, drawField.surfaceAtCell(ci, cj),
                SiteTerrainRenderer.worldSeed(drawField, ci, cj, 1),
                drawField.colorAtCell(ci, cj) & 0xFFFFFF,
                drawField.biomeIndexAtCell(ci, cj));
    }

    /** 这一格这一帧画到多高（世界 y）：先抬水面薄皮，再按开场竖向压缩，最后乘这格自己的长高比例。 */
    private float drawY(float rawTop, float growth) {
        return baseY + Math.max(rawTop - baseY, waterFloor) * heightScaleNow * growth;
    }

    /**
     * 建筑/框这类<b>真实几何</b>用的换算：只有竖向压缩，不带水面薄皮钳制。
     *
     * <p>{@link #drawY} 是给沙盘柱子的——低地/水面那一格要抬到「水面薄皮」高度
     * （waterFloor = 0.05 × reliefSpan，精读竖向 300 格下是 15 格）。建筑面表
     * （{@code SurfaceMesh}）和金线走的是真实世界 y，占地面要是也走 drawY，低地落座
     * 时金框会被钳到海平面+11 格悬在楼底上方、高地落座又恰好贴地——正是作者报的
     * 「黄色范围框偶尔正确偶尔偏移」。落成阶段（金框只在透视走完后才画）竖向压缩已经是 1，
     * 这里保留压缩形式只为换算和 drawY 成对出现。
     */
    private float trueY(float worldY) {
        return baseY + (worldY - baseY) * heightScaleNow;
    }

    /** 这一格的长高比例（0 = 刚从底面冒出来，1 = 已经长完）。粗场那一段才用得上。
     *
     * <p>drawnAt 返回微秒（含同帧逐柱错峰，见 {@link SiteField#drawnAt}），这里按微秒差算。 */
    private float growthOf(int ci, int cj) {
        if (!drawingIntro) return 1.0F;
        return smooth(Mth.clamp((frameNow * 1000L - drawField.drawnAt(ci, cj, frameNow))
                / (GROWTH_MS * 1000.0F), 0.0F, 1.0F));
    }

    /** 邻格画到多高；出窗口、没采到都按底面算（和精读那张图一致）。 */
    private float neighborDrawY(int ci, int cj) {
        if (ci < 0 || cj < 0 || ci >= drawFine || cj >= drawFine) return wallFloor;
        if (!drawField.ready(ci, cj)) return wallFloor;
        return drawY(rawTop(ci, cj), growthOf(ci, cj));
    }

    /** 这一块地形开始<b>就地</b>淡出的时刻（-1 = 还没放行，柱子继续盖住）。 */
    private long chunkStart(int chunkX, int chunkZ) {
        int index = chunkIndex(chunkX, chunkZ);
        return index < 0 ? -1L : fadeAt[index];
    }

    int ready() {
        return ready;
    }

    /** 进度条分母：等待圈里的区块列数（不是整张细场，见 {@link #waitRadius}）。 */
    int total() {
        return waitTotal;
    }

    /** 落机前等的半径（区块）：界面上写清楚"在等多大一圈"。 */
    int waitRadius() {
        return waitRadius;
    }

    /** 淡出放行方式各用了多少块（日志用：能看出多少块是按到货放行、多少块是等到上限放行）。 */
    String revealReport() {
        return "到货 " + provenByData + "/到点放行 " + provenByMiss;
    }

    /**
     * 等待圈里该露的都露完了：圈内每一块都已经放行、且最后开始淡的那块也淡完了。
     *
     * <p>圈外（视距之外那几百块）不参与判定：它们的数据永远不来，等它们只会把人吊在天上。
     * 圈内好了就开始收尾消散，圈外剩下的由 {@link #beginCollapse()} 一次性抹掉。
     */
    boolean zoneRevealed() {
        return revealClockStarted && collapseAt < 0L
                && waiting == 0 && revealClockMs >= maxFadeStart + REVEAL_TAIL_MS;
    }

    /**
     * 最中心那块真实区块「接手」之后过了多久（沙盘那一列开始让位 = 真地形开始露出来）。
     *
     * @return 毫秒；{@code < 0} = 还没接手（或中心不在细场里）
     */
    long centerHandoverAgeMs() {
        int index = chunkIndex(field.centerChunkX(), field.centerChunkZ());
        if (index < 0) return -1L;
        long started = fadeAt[index];
        return started < 0L ? -1L : revealClockMs - started;
    }

    /** 收尾消散已经开始。 */
    boolean collapsing() {
        return collapseAt >= 0L;
    }

    /**
     * 该露的都露完了：正在收尾时就是"收尾散完了"，否则和 {@link #zoneRevealed()} 一致。
     * 绘制那边用它判断「这一帧还有没有东西要画」。
     */
    boolean allReady() {
        if (!revealClockStarted) return false;
        if (collapseAt >= 0L) return revealClockMs >= collapseAt + COLLAPSE_MS;
        return waiting == 0 && revealClockMs >= maxFadeStart + REVEAL_TAIL_MS;
    }

    /**
     * 收尾：把所有还没轮到（或排到很久以后）的柱子<b>一次性</b>拉到同一时刻开始消散，
     * 用 {@link #COLLAPSE_MS} 这么短的时长一起淡掉。
     *
     * <p>为什么必须一起散：落机缘由是"等待圈已经露出来了"，镜头接着要往门口/出生点动，
     * 这时远处还立着柱子的话，镜头一平移就会从柱子中间穿过去（穿帮）。先散再动，
     * 屏幕边缘那点地形换真地形也就一瞬间的事。
     */
    void beginCollapse() {
        if (collapseAt >= 0L) return;
        collapseAt = revealClockMs;
        int removed = 0;
        for (int i = 0; i < total; i++) {
            long start = fadeAt[i];
            if (start < 0L || start > collapseAt) {
                if (start < 0L) removed++;
                fadeAt[i] = collapseAt;
            }
        }
        waiting = 0;
        YardSiteLog.debug("沙盘收尾：还没放行的 " + removed + " 个区块列一起消散（"
                + COLLAPSE_MS + " ms，之后镜头再动）");
    }

    /** 这一块的淡出时长：收尾那批用短时长，正常让位用 {@link #FADE_MS}。 */
    private long fadeLen(long start) {
        return collapseAt >= 0L && start >= collapseAt ? COLLAPSE_MS : REVEAL_TAIL_MS;
    }

    /**
     * 按离中心（庭院）的远近排一遍让位时刻：中心那格最先开始，向外扩散。
     *
     * <p>分两档：<b>等待圈内</b>用 {@link #REVEAL_SPREAD_NEAR_MS}（约 2.2 秒走完整圈，镜头不用等太久），
     * <b>圈外</b>仍按整场的 {@link #REVEAL_SPREAD_MS} 慢慢铺开（那一片本来就在视距外/边缘，
     * 太早淡掉会露出空洞）。服务端真实落点到得晚，圆心会变，所以单独一个方法，{@link #retargetPlan} 里要重排。
     */
    private void recomputeWave() {
        double radius = Math.max(1.0, fineHalf * (double) fineStep);
        double nearBlocks = Math.max(32.0, (waitRadius + 0.5) * 16.0);
        for (int row = 0; row < chunkRows; row++) {
            for (int col = 0; col < chunkCols; col++) {
                int index = row * chunkCols + col;
                double dx = (chunkBaseX + col) * 16 + 8 - plan.plotCenterX();
                double dz = (chunkBaseZ + row) * 16 + 8 - plan.plotCenterZ();
                double dist = Math.sqrt(dx * dx + dz * dz);
                double spread = waitZone[index] ? REVEAL_SPREAD_NEAR_MS : REVEAL_SPREAD_MS;
                double norm = Math.min(1.0, dist / (waitZone[index] ? nearBlocks : radius));
                waveAt[index] = (long) (spread * Math.pow(norm, 0.7));
            }
        }
    }

    /**
     * 服务端真实落点到了：只挪镜头终点（让位顺序的圆心、{@code chunkStart} 的判据也跟着走）。开场进度、
     * 换源状态、区块到货记录都不动，所以镜头是接着往新落点偏过去，不会重新飞一遍。
     */
    void retargetPlan(SitePlan plan) {
        this.plan = plan;
        this.focusFrom = this.focus;
        this.focusTo = new Vec3(plan.plotCenterX(), plan.originY() + 5.0, plan.plotCenterZ());
        this.retargetElapsed = 0.0F;
        recomputeWave();
    }

    Vec3 eye() {
        return eye;
    }

    float yaw() {
        return yaw;
    }

    float pitch() {
        return pitch;
    }

    float fov() {
        return fov;
    }

    float endFov() {
        return endFov;
    }

    // ── 换源判定：什么时候可以不画粗场 ─────────────────────────────────

    /**
     * 细场实心范围<b>外面那一圈</b>（再往外就是粗场多出来的地）现在是不是已经完全在画面之外。
     * 在画面之外才许把画源从粗场换成细场：这样粗场多出来的那圈本来就没在屏幕上，换源前后一个像素都不差。
     *
     * <p>判的是「画面里还有没有沙盘盖不住的地面」，所以要看这一圈投在屏幕上的位置：相机其实常常站在
     * 圈里面，圈有一半在相机背后 —— 那些点本来就看不见，不能当成「没盖住」。
     */
    private boolean fineRingIsOffScreen(int w, int h) {
        double radius = field.opaqueRadiusBlocks() + RING_MARGIN_BLOCKS;
        for (int i = 0; i < RING_SAMPLES; i++) {
            double a = i * Math.PI * 2.0 / RING_SAMPLES;
            float x = (float) (field.centerX() + Math.cos(a) * radius);
            float z = (float) (field.centerZ() + Math.sin(a) * radius);
            if (!project(x, baseY, z, scratch)) continue;     // 相机背后：看不见
            if (onScreen(scratch[0], scratch[1], w, h)) return false;
        }
        return true;
    }

    /** 同一个判定，用在还没开演的假设机位上（解俯角用，纯透视，不掺正交）。 */
    private boolean fineRingIsOffScreenPose(Pose pose, double projF, int w, int h) {
        double radius = field.opaqueRadiusBlocks() + RING_MARGIN_BLOCKS;
        for (int i = 0; i < RING_SAMPLES; i++) {
            double a = i * Math.PI * 2.0 / RING_SAMPLES;
            double dx = field.centerX() + Math.cos(a) * radius - pose.eye().x;
            double dy = baseY - pose.eye().y;
            double dz = field.centerZ() + Math.sin(a) * radius - pose.eye().z;
            double d = dx * pose.look().x + dy * pose.look().y + dz * pose.look().z;
            if (d <= 0.05) continue;
            double sx = dx * pose.right().x + dy * pose.right().y + dz * pose.right().z;
            double sy = dx * pose.up().x + dy * pose.up().y + dz * pose.up().z;
            if (onScreen((float) ((sx / d * projF / pose.aspect() * 0.5 + 0.5) * w),
                    (float) ((1.0 - (sy / d * projF * 0.5 + 0.5)) * h), w, h)) {
                return false;
            }
        }
        return true;
    }

    /** 这个屏幕点算不算落在画面里（四周各让出一个余量，免得贴着边的那圈算看见）。 */
    private static boolean onScreen(float px, float py, int w, int h) {
        return px > COVER_MARGIN_PX && px < w - COVER_MARGIN_PX
                && py > COVER_MARGIN_PX && py < h - COVER_MARGIN_PX;
    }

    /** 开场走完、登录、或细场已经盖住整屏，三者任一成立就换细场（换了不换回来）。 */
    private void updateDrawSource() {
        if (!drawingIntro) return;
        if (introEase < 1.0F && !revealClockStarted && !fineRingIsOffScreen(width, height)) return;
        useFineSource();
    }

    // ── 绘制 ────────────────────────────────────────────────────────────

    void render(GuiGraphics g, int width, int height, long now, SiteBlueprint blueprint,
                long blueprintElapsed, float globalAlpha, long handoverMs) {
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.aspect = this.width / (double) this.height;
        this.frameNow = now;
        this.lineWidth = (float) YardSiteConfig.REVEAL_LINE_WIDTH.get();
        this.lineGlow = YardSiteConfig.REVEAL_LINE_GLOW.get();
        this.surfaceScan = YardSiteConfig.REVEAL_SURFACE_SCAN.get();
        updateDrawSource();
        // 烘焙表提前建：不等交接门、不等长高结束，采样一满就建好放着（见 prepareBake）
        prepareBake();
        // ── 落成阶段地物整体淡出 ─────────────────────────────────────────
        // blueprintElapsed ≥ 0 = 镜头已经飞到位、蓝图开始生长（投影阶段）：地物整体淡出，
        // 不再跟着所在柱子磨蹭到真区块接管（那时候画面主体是投影建筑，地上还戳着一圈
        // 沙盘小树很怪）。淡完之后连取数都跳过。
        propFade = blueprintElapsed < 0L ? 1.0F
                : 1.0F - soften(Mth.clamp(blueprintElapsed / (float) PROP_FADE_MS, 0.0F, 1.0F));

        // 柱子全淡完、蓝图/落点十字也都收干净了：一个像素都不会变，别每帧再扫一遍格子
        if (globalAlpha <= 0.002F && allReady() && buildAlpha(handoverMs) <= 0.002F) {
            orderCount[0] = 0;
            lastCollectNs = 0L;
            lastSortNs = 0L;
            lastDrawNs = 0L;
            lastFlushNs = 0L;
            return;
        }

        // 竖向 1 个方块 = 多少屏幕像素：下面判「这面墙薄到看不见」要用（见 terrainWall）
        wallPxPerBlock = estimatePxPerBlockY();

        // ── 烘焙直绘：几何已烘好，工作线程投影打包，渲染线程只 subData + 一次 draw ──
        // morph 那十几秒，下面这段立即路径每帧要对 16641 根柱子 + 全场地物重新建模、
        // 逐顶点塞进 GUI 批，实测 104~116 ms（约 8 帧/秒）。这里把「几何不变」的部分烘成
        // 模型空间表（换源才重烘），每帧只做「投影 + 打包」并搬到工作线程，渲染线程只剩
        // 一次 glBufferSubData + 一次 draw call —— 大沙盘 tile 缓存在同柱数下实测 54 fps，
        // 走的就是这条路。没产出（首帧、工作线程异常、格子还在长高）就整帧落回立即路径，
        // 所以任何时刻都不会缺一块画面。
        if (bakeEligible(now)
                && drawBaked(g, blueprint, blueprintElapsed, handoverMs, globalAlpha)) {
            // 诊断面板读的是这四个：换成烘焙侧的耗时，别让它显示上一帧立即路径的旧数
            lastCollectNs = bakedCollectNs;
            lastSortNs = bakedSortNs;
            lastDrawNs = bakedPackNs;
            lastFlushNs = bakedUploadNs;
            orderCount[0] = bakedColumnCount;
            return;
        }
        bakedFrameActive = false;

        VertexConsumer consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
        // 整张场地都画：柱子盖住整个视野，按距离一圈圈淡，真世界才不会被提前看见
        long tCollect0 = System.nanoTime();
        orderCount[0] = 0;
        // 帧号先涨：下面柱子循环盖的就是这一帧的戳，地物检查「柱子画过没有」才对得上
        frameId++;
        for (int cj = 0; cj < drawFine; cj++) {
            for (int ci = 0; ci < drawFine; ci++) {
                if (!drawField.ready(ci, cj)) continue;
                int index = cj * drawFine + ci;
                int blockX = drawBaseBlockX + ci * drawStep;
                int blockZ = drawBaseBlockZ + cj * drawStep;
                long start = chunkStart(Math.floorDiv(blockX, 16), Math.floorDiv(blockZ, 16));
                float fade;
                if (start < 0L) {
                    // 区块还没到，整根柱子先盖着
                    fade = drawField.edgeFade(ci, cj) * globalAlpha;
                } else {
                    long elapsed = revealClockMs - start;
                    long len = fadeLen(start);
                    if (elapsed >= len) continue;
                    // 整块就地一起淡：不再逐格错峰，错峰看起来像一道波扫过去；
                    // 收尾那批（beginCollapse）用短时长，一起散干净
                    float t = Mth.clamp(elapsed / (float) len, 0.0F, 1.0F);
                    if (t >= 1.0F) continue;
                    fade = (1.0F - soften(t)) * drawField.edgeFade(ci, cj) * globalAlpha;
                }
                float growth = growthOf(ci, cj);
                if (drawingIntro) {
                    // 精读那边还没采完的格子是一边淡入一边从底面长高，开场照搬
                    fade *= GROWTH_ALPHA_FLOOR + (1.0F - GROWTH_ALPHA_FLOOR) * growth;
                }
                if (fade <= 0.002F) continue;
                cellAlpha[index] = fade;
                cellGrowth[index] = growth;
                cellStamp[index] = frameId;
                int rgb = cellRgb[index];
                if (rgb < 0) {
                    // 柱子的整套观感（山脊明暗/投影/等高线/群系边界/林冠抖动/雪线岩色/
                    // 浅滩泡沫 + 侧壁草皮→泥土色）和精读 applyTerrainLook 同一份公式
                    // （terrainLook），一格算一次存着：交接帧的地形颜色才逐位一致 ——
                    // 以前只有 colorAtCell 平色 + 老的固定方向光单段渐变，作者报
                    // 「动画柱子颜色不一致」就是它
                    SiteTerrainRenderer.TerrainLook look = lookOf(ci, cj);
                    rgb = look.rgb();
                    cellRgb[index] = rgb;
                    cellSideTop[index] = look.sideTop();
                    cellSideBottom[index] = look.sideBottom();
                }
                float cx = blockX + drawStep * 0.5F;
                float cz = blockZ + drawStep * 0.5F;
                float top = drawY(rawTop(ci, cj), growth);
                // 视锥外的不提交：整张场地上万根柱子，先把屏幕外的筛掉
                if (!project(cx, top, cz, scratch)) continue;
                if (scratch[0] < -CULL_MARGIN || scratch[0] > this.width + CULL_MARGIN
                        || scratch[1] < -CULL_MARGIN || scratch[1] > this.height + CULL_MARGIN) {
                    continue;
                }
                depthKey[index] = depth(cx, top, cz);
                order[orderCount[0]++] = index;
            }
        }
        long tSort0 = System.nanoTime();
        sort(order, depthKey, orderCount[0]);
        long tDraw0 = System.nanoTime();

        // ── 开场地物：和精读同一套哈希摆位，交接前后一棵树都不会挪窝 ────────
        // 蓝图案地起来之后，压在投影建筑脚下的地物不再显示
        boolean hidePlotProps = blueprint != null && blueprintElapsed >= 0L;
        float plotX0 = hidePlotProps ? blueprint.plotMinX - 2.0F : 0.0F;
        float plotX1 = hidePlotProps ? blueprint.plotMaxX + 2.0F : 0.0F;
        float plotZ0 = hidePlotProps ? blueprint.plotMinZ - 2.0F : 0.0F;
        float plotZ1 = hidePlotProps ? blueprint.plotMaxZ + 2.0F : 0.0F;
        propCount = 0;
        // propFade ≤ 0：落成阶段淡完，整段取数都跳过（propFade 只降不升，之后每帧短路）
        if (propFade > 0.002F) {
            for (int cj = 0; cj < propFine; cj++) {
                for (int ci = 0; ci < propFine; ci++) {
                    int cellX = Math.min(propField.fine() - 1, ci * propPer);
                    int cellY = Math.min(propField.fine() - 1, cj * propPer);
                    int biomeIndex = propField.biomeIndexAtCell(cellX, cellY);
                    if (biomeIndex < 0) continue;
                int rgb;
                int cacheAt = cj * propFine + ci;
                if (propRgbCache[cacheAt] >= 0) {
                    rgb = propRgbCache[cacheAt];
                } else {
                    // 礁盘贴片的基色用「调过观感的最终柱色」（山脊/投影/雪线那一套），
                    // 和精读 addReefPatch 拿到的 colRgb 同一份，水色压暗才压得一样
                    rgb = SiteTerrainRenderer.terrainLook(propField, ci, cj, propPer,
                            propField.surfaceAtCell(cellX, cellY),
                            SiteTerrainRenderer.worldSeed(propField, ci, cj, propPer),
                            propField.colorAtCell(cellX, cellY) & 0xFFFFFF,
                            biomeIndex).rgb();
                    propRgbCache[cacheAt] = rgb;
                }
                    // 湿色按真实地表判（同采样层）：干河/裙边格高出海平面不放水系地物
                    boolean wet = propField.surfaceAtCell(cellX, cellY) <= propField.seaLevel();
                    scratchReveal.clear();
                    SiteTerrainRenderer.collectDetailProps(propField,
                            SiteTerrainRenderer.worldSeed(propField, ci, cj, propPer),
                            biomeIndex, wet, rgb, scratchReveal);
                    for (SiteTerrainRenderer.PropInstance p : scratchReveal) {
                        float px = propBaseX + ci * propStep + p.fx() * propStep;
                        float pz = propBaseZ + cj * propStep + p.fz() * propStep;
                        if (hidePlotProps && px >= plotX0 && px <= plotX1
                                && pz >= plotZ0 && pz <= plotZ1) {
                            continue;
                        }
                        // 当前源里包含它的格子（开场一格=一格；细场一格 4 方块）
                        int gx = (int) Math.floor((px - drawBaseBlockX) / (double) drawStep);
                        int gz = (int) Math.floor((pz - drawBaseBlockZ) / (double) drawStep);
                        if (gx < 0 || gz < 0 || gx >= drawFine || gz >= drawFine) continue;
                        int cellIdx = gz * drawFine + gx;
                        if (cellStamp[cellIdx] != frameId) continue;
                        float top = drawY(rawTop(gx, gz), cellGrowth[cellIdx]);
                        if (!project(px, top, pz, scratch)) continue;
                        if (scratch[0] < -CULL_MARGIN || scratch[0] > this.width + CULL_MARGIN
                                || scratch[1] < -CULL_MARGIN || scratch[1] > this.height + CULL_MARGIN) {
                            continue;
                        }
                        ensurePropCapacity(propCount + 1);
                        int e = propCount++;
                        propInst[e] = p;
                        propPx[e] = px;
                        propPz[e] = pz;
                        propTop[e] = top;
                        propAlpha[e] = cellAlpha[cellIdx] * propFade;
                        propCellRgb[e] = rgb;
                        // 比自己柱子的深度近一丝：画家序里排在自己柱子后面画（和精读同一约定）
                        propDepth[e] = depth(px, top, pz) - 0.05F;
                    }
                }
            }
        }
        for (int e = 0; e < propCount; e++) propOrder[e] = e;
        sort(propOrder, propDepth, propCount);

        // 柱子和地物按深度两路归并（都在降序数组里，远的先画）
        int ck = 0;
        int pk = 0;
        while (ck < orderCount[0] || pk < propCount) {
            boolean takeCell = pk >= propCount
                    || (ck < orderCount[0] && depthKey[order[ck]] >= propDepth[propOrder[pk]]);
            if (takeCell) {
                int index = order[ck++];
                int ci = index % drawFine;
                int cj = index / drawFine;
                int blockX = drawBaseBlockX + ci * drawStep;
                int blockZ = drawBaseBlockZ + cj * drawStep;
                float top = drawY(rawTop(ci, cj), cellGrowth[index]);
                int rgb = cellRgb[index];
                int alpha = (int) (255.0F * cellAlpha[index]);
                if (alpha <= 0) continue;
                int argb = (alpha << 24) | rgb;
                float x0 = blockX;
                float x1 = blockX + drawStep;
                float z0 = blockZ;
                float z1 = blockZ + drawStep;
                // 顶面拆 2×2 微色块：精读在放大档就是这么画的（topFace 的 micro 分支），
                // 整块平色的话柱子质感对不上（作者 2026-11-28 报「柱子纹理不一样」）
                long seed = SiteTerrainRenderer.worldSeed(drawField, ci, cj,
                        Math.max(1, drawField.perColumn()));
                float mx = (x0 + x1) * 0.5F;
                float mz = (z0 + z1) * 0.5F;
                quad(consumer, x0, top, z0, mx, top, z0, mx, top, mz, x0, top, mz,
                        (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 1));
                quad(consumer, mx, top, z0, x1, top, z0, x1, top, mz, mx, top, mz,
                        (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 2));
                quad(consumer, x0, top, mz, mx, top, mz, mx, top, z1, x0, top, z1,
                        (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 3));
                quad(consumer, mx, top, mz, x1, top, mz, x1, top, z1, mx, top, z1,
                        (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 4));
                // 开场正交占大头时按正交那套方向判面，收尾完全按相机在哪一侧判，
                // 中间混着走：镜头推进途中柱子侧面不会忽然空一半，也不会整块翻面闪一下。
                towardCamera((x0 + x1) * 0.5F, top, (z0 + z1) * 0.5F);
                if (x1 < drawEye.x || camX > 0.0F) {
                    float low = neighborDrawY(ci + 1, cj);
                    if (top > low) terrainWall(consumer, x1, z0, x1, z1, low, top,
                            cellSideTop[index], cellSideBottom[index], alpha,
                            lightEast, lightEast * 0.62F);
                }
                if (x0 > drawEye.x || camX < 0.0F) {
                    float low = neighborDrawY(ci - 1, cj);
                    if (top > low) terrainWall(consumer, x0, z1, x0, z0, low, top,
                            cellSideTop[index], cellSideBottom[index], alpha,
                            lightWest, lightWest * 0.62F);
                }
                if (z1 < drawEye.z || camZ > 0.0F) {
                    float low = neighborDrawY(ci, cj + 1);
                    if (top > low) terrainWall(consumer, x0, z1, x1, z1, low, top,
                            cellSideTop[index], cellSideBottom[index], alpha,
                            lightSouth, lightSouth * 0.62F);
                }
                if (z0 > drawEye.z || camZ < 0.0F) {
                    float low = neighborDrawY(ci, cj - 1);
                    if (top > low) terrainWall(consumer, x1, z0, x0, z0, low, top,
                            cellSideTop[index], cellSideBottom[index], alpha,
                            lightNorth, lightNorth * 0.62F);
                }
            } else {
                drawRevealProp(consumer, propOrder[pk++]);
            }
        }

        // 建筑效果用自己的透明度：落机期间沙盘柱子照常淡，它留在原地等交接满 1 秒才化掉
        if (blueprint != null && blueprintElapsed >= 0L) {
            drawBlueprint(consumer, blueprint, blueprintElapsed, buildAlpha(handoverMs));
        }

        drawMarker(consumer);
        // 圆遮罩最后画：圆外一律盖回底色（精读界面一直是这样，动画漏了）
        drawWindowMask(consumer, Math.min(globalAlpha, propFade));
        long tDraw1 = System.nanoTime();

        RenderSystem.disableCull();
        RenderSystem.depthMask(false);
        g.flush();
        RenderSystem.depthMask(true);
        RenderSystem.enableCull();
        long tFlush1 = System.nanoTime();

        lastCollectNs = tSort0 - tCollect0;
        lastSortNs = tDraw0 - tSort0;
        lastDrawNs = tDraw1 - tDraw0;
        lastFlushNs = tFlush1 - tDraw1;
    }

    // ── 开场地物（交接自精读）────────────────────────────────────────────

    private void ensurePropCapacity(int want) {
        if (want <= propInst.length) return;
        int cap = Math.max(1024, propInst.length);
        while (cap < want) cap *= 2;
        propInst = java.util.Arrays.copyOf(propInst, cap);
        propPx = java.util.Arrays.copyOf(propPx, cap);
        propPz = java.util.Arrays.copyOf(propPz, cap);
        propTop = java.util.Arrays.copyOf(propTop, cap);
        propDepth = java.util.Arrays.copyOf(propDepth, cap);
        propAlpha = java.util.Arrays.copyOf(propAlpha, cap);
        propOrder = new int[cap];
        propCellRgb = java.util.Arrays.copyOf(propCellRgb, cap);
    }

    /**
     * 画一条开场/交接期的地物：摆位、种类、叶色、<b>尺寸、分档</b>全部和精读同一套
     * （结构 NBT 的分层近似盒 / 手画小物的完整模型），交接那一下看不出地物换过一套画法。
     * 水下的照旧「完全沉底、只画礁盘贴片」。
     */
    private void drawRevealProp(VertexConsumer c, int e) {
        SiteTerrainRenderer.PropInstance p = propInst[e];
        int alpha = (int) (255.0F * propAlpha[e]);
        if (alpha <= 4) return;
        float px = propPx[e];
        float pz = propPz[e];
        float top = propTop[e];
        SiteLandmarkModels.Model model = SiteLandmarkModels.model(
                p.style(), p.variant(), p.leaf(), p.accent());
        if (model == null || model.parts().length == 0) return;
        // 单位跟着镜头的 morph 走：交接那一刻（introEase=0）= 图标尺寸，和精读逐项相同
        // （PROP_UNIT 2.1 × 精读大小基准 × 画像缩放 × 编辑大小）；飞行途中随地形一起从
        // 「沙盘图标」缩到「真实比例」（1.0 = 结构 NBT 本来的真实树高）。地形竖向在 morph
        // （heightScaleNow 1.365→1.0），图标不改尺寸的话镜头落定那一刻就是 30 格高的
        // 巨树压着工地——作者报的「动画前后地物差距好大」就是它。竖向压扁率（交接帧
        // 0.73）也随这条 morph 同步解开，最后正好 1:1。
        float iconUnit = PROP_UNIT * SiteTerrainRenderer.sizeBase(true)
                * SiteTerrainRenderer.propScale(p.style(), true)
                * SiteEditorPrefs.size(p.style().ordinal(), true);
        float ux = propUnitXZ(iconUnit);
        float uy = propUnitY(iconUnit, heightScaleNow);
        // 沉水地物（珊瑚/海草）完全沉底、不画 3D —— 观感全部由下面的礁盘贴片负责
        //（沉在水下的几何会被水面顶面的深度写入整片挡掉，画了也白画）
        float baseZ = top;
        // 礁盘贴片：足迹贴在水面上一小层半透明水色（和水色叠加出「在水下」的感觉）
        if (p.submerged()) {
            float fx = model.footprintX() * ux;
            float fy = model.footprintY() * ux;
            int pc = BiomePalette.lerp(model.blobColor(), propCellRgb[e] & 0xFFFFFF, 0.35F);
            int pa = (int) (alpha * 0.45F);
            if (pa > 6) {
                flat(c, px - fx, px + fx, pz - fy, pz + fy, top + 0.02F, (pa << 24) | pc);
            }
            return;
        }
        // 色片档已随精读删除（2026-11-28）：结构模型任何尺寸都走分层近似盒，
        // 水平薄片被作者认成「纸片」。开场正交帧和精读逐像素同大，两边画法一致。
        // 树影：三层嵌套方片，压在柱顶上（比柱子的顶面晚画，正好贴住）；林下小草没有影子
        if (!p.under()) {
            float radius = SiteLandmarkModels.shadowRadius(p.style()) * ux * 0.75F;
            if (radius > 0.0F) {
                float sx = px + radius * 0.32F;
                float sz = pz + radius * 0.28F;
                shadowFlat(c, sx, sz, top + 0.02F, radius, (int) (alpha * 0.09F));
                shadowFlat(c, sx, sz, top + 0.04F, radius * 0.62F, (int) (alpha * 0.08F));
                shadowFlat(c, sx, sz, top + 0.06F, radius * 0.30F, (int) (alpha * 0.09F));
            }
        }
        // 精读的画法：结构模型走分层近似盒，手画小物（草/花的细叶丛）用完整模型 ——
        // 以前一律 .lod()，草在交接那一下被压成几个台阶盒子
        SiteLandmarkModels.Model drawn = model.structure() ? model.lod() : model;
        SiteLandmarkModels.Part[] parts = drawn.parts();
        int[] order = drawn.depthOrder(orthoRows[6], orthoRows[7], orthoRows[8]);
        for (int idx : order) {
            SiteLandmarkModels.Part part = parts[idx];
            float hx = part.hx() * ux;
            float hz = part.hy() * ux;
            float lo = baseZ + part.z() * uy;
            float hi = lo + part.h() * uy;
            float x0 = px + part.x() * ux - hx;
            float x1 = px + part.x() * ux + hx;
            float z0 = pz + part.y() * ux - hz;
            float z1 = pz + part.y() * ux + hz;
            flat(c, x0, x1, z0, z1, hi, (alpha << 24) | (part.top() & 0xFFFFFF));
            towardCamera(px, hi, pz);
            int side = part.side() & 0xFFFFFF;
            // 墙面用精读的 faceLight、四面均匀色（精读 box() 的侧面就是单色）：
            // 交接那一下地物颜色逐位一致，不跟柱子那套梯度走
            if (x1 < drawEye.x || camX > 0.0F) {
                propWall(c, x1, z0, x1, z1, lo, hi, side, alpha, lightEast, lightEast);
            }
            if (x0 > drawEye.x || camX < 0.0F) {
                propWall(c, x0, z1, x0, z0, lo, hi, side, alpha, lightWest, lightWest);
            }
            if (z1 < drawEye.z || camZ > 0.0F) {
                propWall(c, x0, z1, x1, z1, lo, hi, side, alpha, lightSouth, lightSouth);
            }
            if (z0 > drawEye.z || camZ < 0.0F) {
                propWall(c, x1, z0, x0, z0, lo, hi, side, alpha, lightNorth, lightNorth);
            }
        }
    }

    /**
     * 地物的屏幕尺寸估算（模板跨度 × 每方块像素），和精读 {@code drawProp} 同一个算法。
     * 每方块像素用「投影地物位置和旁边 1 方块」取横向像素数（x/z 两轴取大的，斜视角不会
     * 因为正好顺着某根轴而估成 0）。投不出来的（相机背后）按很大处理，别切到色片档。
     */
    private float propScreenPx(float px, float pz, float top, float unit,
                               SiteLandmarkModels.Model model) {
        float extent = Math.max(model.footprintX(),
                Math.max(model.footprintY(), model.heightBlocks()));
        if (!project(px, top, pz, propPxA)) return Float.MAX_VALUE;
        float per = 0.0F;
        if (project(px + 1.0F, top, pz, propPxB)) {
            per = Math.max(per, Math.abs(propPxB[0] - propPxA[0]));
        }
        if (project(px, top, pz + 1.0F, propPxB)) {
            per = Math.max(per, Math.abs(propPxB[0] - propPxA[0]));
        }
        return extent * unit * per;
    }

    /**
     * 地物<b>水平</b>缩放：整个 morph 段恒定，只在最后收一点点。
     *
     * <p>为什么水平必须恒定：柱子从头到尾都是 {@code drawStep} 个方块宽（变的只有竖向），
     * 所以地物只要水平不动，「地物 / 柱子」的比值就绝对恒定，镜头推近时两者被透视同步放大。
     * 以前按 introEase 从图标尺寸插到 1.0，两条曲线斜率不同 —— 作者对比录屏看到的就是
     * 「摄像头缩放了、柱子变大了、地物没跟着变」（2026-11-28）。
     *
     * <p>收尾那一点点是为了「落定时不能是 30 格巨树」那个老结论：iconUnit 是沙盘图标尺寸
     * （约 2.1 倍），镜头落定、真世界接管前要回到 1.0 的真实比例。这一段发生在蓝图案
     * 已经起来、地物正在淡出（500 ms）的时候，看不出缩放。
     */
    private static float propUnitXZ(float iconUnit) {
        return iconUnit;
    }

    /**
     * 地物<b>竖向</b>缩放：和柱子同一条 morph —— 柱子这一帧被竖向压了多少，地物就压多少。
     *
     * <p>{@code heightScaleNow} 从 1.35 走到 1.0，落定时地物自然回到真实比例；开场那一帧
     * 也和精读的竖向压扁率一致。
     */
    private static float propUnitY(float iconUnit, float heightScaleNow) {
        return iconUnit * heightScaleNow;
    }

    /** 一层方形树影（世界坐标）。 */
    private void shadowFlat(VertexConsumer c, float cx, float cz, float y, float r, int alpha) {
        flat(c, cx - r, cx + r, cz - r, cz + r, y, ((int) Math.max(0, alpha) << 24) | 0x0A140A);
    }

    /** 这一格朝相机的方向，混合正交视线和「相机在这一格的哪一侧」，四面共用一次。 */
    private void towardCamera(float cx, float top, float cz) {
        double dx = drawEye.x - cx;
        double dy = drawEye.y - top;
        double dz = drawEye.z - cz;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0E-4) {
            camX = orthoRows[6];
            camZ = orthoRows[7];
            return;
        }
        camX = Mth.lerp(introEase, orthoRows[6], (float) (dx / len));
        camZ = Mth.lerp(introEase, orthoRows[7], (float) (dz / len));
    }

    long lastCollectNs() {
        return lastCollectNs;
    }

    long lastSortNs() {
        return lastSortNs;
    }

    long lastDrawNs() {
        return lastDrawNs;
    }

    long lastFlushNs() {
        return lastFlushNs;
    }

    /** 上一帧实际提交的柱子数（诊断用）。 */
    int lastCells() {
        return orderCount[0];
    }

    private final float[] scratch = new float[3];
    /** 地物屏幕尺寸估算用的投影暂存（不能和 quad/wall 用的 qa..qd 混）。 */
    private final float[] propPxA = new float[3];
    private final float[] propPxB = new float[3];
    private final float[] qa = new float[3];
    private final float[] qb = new float[3];
    private final float[] qc = new float[3];
    private final float[] qd = new float[3];
    /** 遮罩分段用（圆沿两点 + 圆心一共要 5 个，见 drawWindowMask）。 */
    private final float[] qe = new float[3];
    /** 线两端的屏幕坐标（每帧复用，别给几千条线各自分配数组）。 */
    private final float[] la = new float[3];
    private final float[] lb = new float[3];
    /** 这一帧的线宽 / 要不要晕：每帧从配置取一次，别在每条线上查配置。 */
    private float lineWidth = 1.5F;
    private boolean lineGlow = true;
    /** 面要不要"从地基往上长"（{@code site.revealSurfaceScan}）：关掉 = 整栋一次出现。 */
    private boolean surfaceScan = true;
    /** 消隐那套的统计只打一次日志（每帧打会刷屏）。 */
    private boolean hiddenReported;

    private static void sort(int[] order, float[] depth, int n) {
        // 柱子全淡完时 n=0，不能进快排：(0 + -1) >>> 1 会算出 Integer.MAX_VALUE
        if (n <= 1) return;
        quickSort(order, depth, 0, n - 1);
    }

    private static void quickSort(int[] a, float[] key, int lo, int hi) {
        int i = lo;
        int j = hi;
        float pivot = key[a[(lo + hi) >>> 1]];
        while (i <= j) {
            while (key[a[i]] > pivot) i++;
            while (key[a[j]] < pivot) j--;
            if (i <= j) {
                int t = a[i];
                a[i] = a[j];
                a[j] = t;
                i++;
                j--;
            }
        }
        if (lo < j) quickSort(a, key, lo, j);
        if (i < hi) quickSort(a, key, i, hi);
    }

    // ── 蓝图 ────────────────────────────────────────────────────────────

    /**
     * 施工线框：地基金面 + 盒子（联动方给的房间）/ 线段（投影文件的外壳）+ 扫过建筑的扫描线。
     *
     * <p><b>线一律是屏幕像素常数宽</b>（{@code site.revealLineWidth}）。以前是把线画成
     * "世界坐标里 0.05 格宽的薄片"：镜头在 110 格外时它只有不到半像素，硬件栅格化出来是一条
     * 断断续续、还会随镜头抖动的虚线；推进到门口又粗成一块。现在改成把两端投影到屏幕上、
     * 按屏幕方向做垂直偏移，于是不管离多远都是同样粗细的一条干净直线。
     */
    /** D 段进度：0 = 还没开始（C 刚长完 + 停 2 秒），1 = 整栋都长出来了。 */
    private static float dProgress(SiteBlueprint blueprint, long elapsedMs) {
        return Mth.clamp((elapsedMs - blueprint.lineDelayMs - blueprint.linesMs
                - SiteBlueprint.HOLD_MS) / (float) Math.max(1, blueprint.settleMs), 0.0F, 1.0F);
    }

    /**
     * 建筑效果（地基金面 + 蓝图/面 + 金线 + 扫描框）的透明度。
     *
     * <p>和沙盘柱子不是一套：柱子跟着落机进度淡，建筑效果要<b>留在原地</b>，
     * 等<b>最中心那块真实区块</b>接手满 {@code site.revealFadeDelayMs} 毫秒之后，
     * 再用 {@value #FADE_AFTER_HANDOVER_MS} ms 原地淡掉——不再等所有区块都交接完。
     *
     * @param handoverMs 中心区块接过手之后过了多久（毫秒）；{@code < 0} = 还没接手
     */
    static float buildAlpha(long handoverMs) {
        if (handoverMs < 0L) return 1.0F;
        int hold = fadeDelayMs();
        if (handoverMs <= hold) return 1.0F;
        return 1.0F - Mth.clamp((handoverMs - hold)
                / (float) FADE_AFTER_HANDOVER_MS, 0.0F, 1.0F);
    }

    private static int fadeDelayMs() {
        try {
            return YardSiteConfig.REVEAL_FADE_DELAY_MS.get();
        } catch (IllegalStateException notLoaded) {
            return 1000;
        }
    }

    private void drawBlueprint(VertexConsumer c, SiteBlueprint blueprint, long elapsedMs, float alpha) {
        if (alpha <= 0.002F) return;
        float px0 = blueprint.plotMinX;
        float px1 = blueprint.plotMaxX;
        float pz0 = blueprint.plotMinZ;
        float pz1 = blueprint.plotMaxZ;
        // 占地基面贴的是建筑底面（plan.originY），不是沙盘的水面薄皮：走 trueY 别走 drawY，
        // 否则低地落座时整圈金框被抬到海平面+11 格、悬在楼底上方（见 trueY 注释）
        float py = trueY(blueprint.baseY);
        int fill = ((int) (0x30 * alpha) << 24) | (SiteBlueprint.GOLD & 0xFFFFFF);
        flat(c, px0, px1, pz0, pz1, py, fill);
        float lw = lineWidthPx();
        int lip = ((int) (0xB0 * alpha) << 24) | (SiteBlueprint.GOLD & 0xFFFFFF);
        line(c, px0, py, pz0, px1, py, pz0, lip, lw);
        line(c, px0, py, pz1, px1, py, pz1, lip, lw);
        line(c, px0, py, pz0, px0, py, pz1, lip, lw);
        line(c, px1, py, pz0, px1, py, pz1, lip, lw);

        for (BlueprintBox b : blueprint.boxes) {
            if (elapsedMs < b.delayMs()) continue;
            float t = Mth.clamp((elapsedMs - b.delayMs()) / (float) Math.max(1, b.riseMs()), 0.0F, 1.0F);
            float topBlock = b.minY() + (b.maxY() - b.minY()) * smooth(t);
            float x0 = b.minX();
            float x1 = b.maxX();
            float z0 = b.minZ();
            float z1 = b.maxZ();
            float yb = trueY(b.minY());
            float yt = trueY(topBlock);
            int a = (int) (255.0F * alpha * (0.55F + 0.45F * t));
            int argb = (a << 24) | (b.color() & 0xFFFFFF);
            // 四根竖棱
            line(c, x0, yb, z0, x0, yt, z0, argb, lw);
            line(c, x1, yb, z0, x1, yt, z0, argb, lw);
            line(c, x1, yb, z1, x1, yt, z1, argb, lw);
            line(c, x0, yb, z1, x0, yt, z1, argb, lw);
            // 底框只在往上长的时候露一下：长完了它就被地基金面压住，画了也看不见
            if (t < 0.999F) {
                int dim = ((int) (a * 0.5F) << 24) | (b.color() & 0xFFFFFF);
                line(c, x0, yb, z0, x1, yb, z0, dim, lw);
                line(c, x1, yb, z0, x1, yb, z1, dim, lw);
                line(c, x1, yb, z1, x0, yb, z1, dim, lw);
                line(c, x0, yb, z1, x0, yb, z0, dim, lw);
            }
            // 顶框跟着上升的高度走
            if (t > 0.02F) {
                line(c, x0, yt, z0, x1, yt, z0, argb, lw);
                line(c, x1, yt, z0, x1, yt, z1, argb, lw);
                line(c, x1, yt, z1, x0, yt, z1, argb, lw);
                line(c, x0, yt, z1, x0, yt, z0, argb, lw);
            }
        }

        // 结构模式：C 段只有金线（骨架），停 2 秒，D 段面<b>自下而上</b>长出来（跟着一圈扫描框），
        // 线在 D 的最后四分之一里淡掉——于是 D 是"把线框一格格填成实物"，不是整体淡入。
        if (blueprint.surface != null) {
            float dT = surfaceScan ? dProgress(blueprint, elapsedMs) : 1.0F;
            if (dT < 1.0F) {
                float lineFade = 1.0F - Mth.clamp((dT - 0.75F) / 0.25F, 0.0F, 1.0F);
                drawLineSweep(c, blueprint, elapsedMs, alpha * lineFade, lw);
            }
            if (dT > 0.0F) {
                drawSurface(c, blueprint, elapsedMs, alpha);
            }
        } else if (!blueprint.lines.isEmpty()) {
            drawLineSweep(c, blueprint, elapsedMs, alpha, lw);
        }

        if (elapsedMs > blueprint.durationMs && blueprint.surface == null) {
            float sweep = ((elapsedMs - blueprint.durationMs) % 2600L) / 2600.0F;
            // 扫描平面跟建筑底面走（trueY）：低地落座时 drawY 会把它钳在水皮高度上，扫不到低层
            float y = trueY(blueprint.baseY + sweep * blueprint.heightBlocks);
            int plane = ((int) (0x12 * alpha) << 24) | (SiteBlueprint.GOLD & 0xFFFFFF);
            int scan = ((int) (0x66 * alpha) << 24) | (SiteBlueprint.GOLD_BRIGHT & 0xFFFFFF);
            flat(c, px0, px1, pz0, pz1, y, plane);
            line(c, px0, y, pz0, px1, y, pz0, scan, lw);
            line(c, px0, y, pz1, px1, y, pz1, scan, lw);
            line(c, px0, y, pz0, px0, y, pz1, scan, lw);
            line(c, px1, y, pz0, px1, y, pz1, scan, lw);
        }
    }

    /**
     * 按高度把线一条条点亮：低于扫过平面的全亮，刚过的这一段最亮（接近白），
     * 远处的已亮线回到金色。这样一栋楼是"从地基长到屋顶"，而不是整体淡入。
     */
    private void drawLineSweep(VertexConsumer c, SiteBlueprint blueprint, long elapsedMs,
                               float alpha, float widthPx) {
        if (alpha <= 0.012F) return;      // 已经淡到看不见了，别再花那几十毫秒做消隐
        float t = Mth.clamp((elapsedMs - blueprint.lineDelayMs) / (float) Math.max(1, blueprint.linesMs),
                0.0F, 1.0F);
        if (t <= 0.0F) return;
        float span = Math.max(1.0F, blueprint.heightBlocks);
        // 一条线从"被扫到"到"完全亮起"要走这么高：给一点过渡，别像开关一样跳
        float feather = Math.max(0.5F, span * 0.035F);
        // 扫描线要多扫过顶面一个过渡宽度：最顶上那个面的棱线正好在结构最高处，
        // 只扫到 span 的话它永远差最后一格，C 段建完屋顶轮廓会缺一条
        float sweep = blueprint.baseY + (span + feather) * smooth(t);
        // 扫过平面附近的这一段用接近白的亮色，扫过去就回到金色
        float leadSpan = Math.max(1.5F, span * 0.16F);
        // 按机位消隐：这一帧从这个角度看过去，哪些段露着（被挡住的整段已经剔掉、挡一半的只剩露出的那半）
        if (blueprint.hiddenLines != null) {
            blueprint.hiddenLines.setViewScale(pixelsPerRadian());
            int n = blueprint.hiddenLines.resolve(drawEye.x, drawEye.y, drawEye.z, frameNow);
            if (!hiddenReported) {
                hiddenReported = true;
                YardSiteLog.debug("落成线框（消隐）：候选 " + blueprint.hiddenLines.candidateCount()
                        + " 段 → 这一帧可见 " + n + " 段，采样步长 " + blueprint.hiddenLines.step()
                        + " 格，首次 " + blueprint.hiddenLines.lastCostMs() + " ms");
            }
            float[] segs = blueprint.hiddenLines.segments();
            boolean glow = lineGlow && n <= GLOW_LINE_LIMIT;
            for (int i = 0; i < n; i++) {
                int base = i * 6;
                // 三档：外轮廓（剪影）最重、结构线中等、细节线细而暗。
                // 分档只看几何角色 + 当前机位，不看长短，所以一条边不会忽粗忽细。
                byte tier = blueprint.hiddenLines.flag(i);
                float lineAlpha = switch (tier) {
                    case SchematicHiddenLines.OUTLINE -> alpha;
                    case SchematicHiddenLines.MAIN -> alpha * 0.92F;
                    default -> alpha * FINE_ALPHA;
                };
                float lineWidth = switch (tier) {
                    case SchematicHiddenLines.OUTLINE -> widthPx + OUTLINE_EXTRA_WIDTH;
                    case SchematicHiddenLines.MAIN -> widthPx * MAIN_WIDTH;
                    default -> widthPx * FINE_WIDTH;
                };
                sweepSegment(c, segs[base], segs[base + 1], segs[base + 2],
                        segs[base + 3], segs[base + 4], segs[base + 5],
                        sweep, feather, leadSpan, lineAlpha, lineWidth,
                        glow && tier == SchematicHiddenLines.OUTLINE);
            }
            return;
        }
        boolean glow = lineGlow && blueprint.lines.size() <= GLOW_LINE_LIMIT;
        for (int i = 0; i < blueprint.lines.size(); i++) {
            BlueprintLine l = blueprint.lines.get(i);
            sweepSegment(c, l.x1(), l.y1(), l.z1(), l.x2(), l.y2(), l.z2(),
                    sweep, feather, leadSpan, alpha, widthPx, glow);
        }
    }

    /**
     * 画一条线，按"扫到的高度"算亮度和颜色：低处已扫过=全亮金色，
     * 刚扫过的一段接近白，没扫到的直接跳过。
     */
    private void sweepSegment(VertexConsumer c, float x1, float y1, float z1, float x2, float y2, float z2,
                              float sweep, float feather, float leadSpan, float alpha,
                              float widthPx, boolean glow) {
        float low = Math.min(y1, y2);
        float appear = Mth.clamp((sweep - low) / feather, 0.0F, 1.0F);
        if (appear <= 0.01F) return;
        float lead = Mth.clamp(1.0F - (sweep - low) / leadSpan, 0.0F, 1.0F);
        int a = (int) (255.0F * alpha * (0.5F + 0.5F * appear));
        if (a <= 2) return;
        int rgb = mix(SiteBlueprint.GOLD, SiteBlueprint.GOLD_BRIGHT, lead);
        line(c, x1, y1, z1, x2, y2, z2, (a << 24) | rgb, widthPx + lead * 0.7F, glow);
    }

    // ── 面：方案 A（静止的模型）/ 方案 D（从地基往上长）────────────────────

    /** 面表的方向（和 {@code SurfaceMesh.normal} 的下标对应）。 */
    /** 排序用的下标/深度缓冲（按需长，别每帧 new）。 */
    private int[] surfaceOrder = new int[0];
    private float[] surfaceDepth = new float[0];
    /** 每个面的 4 个屏幕坐标（8 个 float，按面下标存）：投影一遍，排序后直接拿来提交。 */
    private float[] surfaceScreen = new float[0];
    /** 四个角投影后的屏幕坐标（每帧复用）。 */
    private final float[] sa = new float[3];
    private final float[] sb = new float[3];
    private final float[] sc = new float[3];
    private final float[] sd = new float[3];
    /** 面表统计只打一次日志。 */
    private boolean surfaceReported;

    /**
     * 扫描光圈的四条边（收集阶段算好屏幕坐标 + 深度，提交阶段和墙面一起按远→近归并）。
     *
     * <p>以前光圈是画在所有面<b>之后</b>的：GUI 批顶点全是 z=0、靠提交顺序当画家算法，
     * 于是整圈光浮在楼面上 —— 楼后那半圈没被墙挡住、楼前那半圈又盖着墙
     * （作者 2026-11-24 报「光圈和面的图层不对」）。现在拆成四条边、各带深度键，
     * 和面共用一套远→近排序，才是「套在楼上的一圈光」。
     */
    /** 光圈每条边切几段（段越多深度键越准，代价只是多提交几个四边形）。 */
    private static final int RING_STEPS = 4;
    /** 光圈最多这么多个小段（四条边各 {@link #RING_STEPS} 段）。 */
    private static final int RING_MAX = 4 * RING_STEPS;
    private final float[] ringScreen = new float[RING_MAX * 8];
    private final float[] ringDepth = new float[RING_MAX];
    private final int[] ringColor = new int[RING_MAX];
    private final int[] ringOrder = new int[RING_MAX];
    private int ringCount;
    /** 蓝图 → 建成的渐变时长（毫秒）：长完之后这么长时间里颜色归位、金线淡掉。 */
    /** 原地淡出的时长（毫秒）。 */
    private static final int FADE_AFTER_HANDOVER_MS = 700;

    /**
     * 画落成动画的"面"。{@code site.revealSurfaceScan} 打开时按高度一层层露出来（方案 D），
     * 关掉就是整栋一次出现的模型（方案 A）——两种只差一个 {@code sweep}。
     *
     * <p>全部走 <b>屏幕空间 + 画家算法</b>：GUI 批没有深度测试，所以先按面中心的深度从远到近排一遍
     * 再提交。一个面只要有一个角在相机背后就整面跳过（落成镜头永远在建筑外面，不会贴到面里）。
     */
    private void drawSurface(VertexConsumer c, SiteBlueprint blueprint, long elapsedMs, float alpha) {
        SurfaceMesh mesh = blueprint.surface;
        if (mesh == null || mesh.count == 0) return;
        float span = Math.max(1.0F, blueprint.heightBlocks);
        // D 段：面自己从地基往上长（C 段只画线，面一个都不出）。
        // 扫描框跟着扫到的高度走，所以看着就是"从下到上一格格填实"。
        float dT = surfaceScan ? dProgress(blueprint, elapsedMs) : 1.0F;
        if (surfaceScan && dT <= 0.0F) return;
        boolean scan = surfaceScan && dT < 0.999F;
        float sweep = scan ? blueprint.baseY + span * smooth(dT) : Float.MAX_VALUE;
        float feather = Math.max(0.35F, span * 0.03F);
        float leadSpan = Math.max(1.2F, span * 0.14F);

        int limit = scan ? mesh.countBelow(sweep) : mesh.count;
        ensureSurfaceBuffers(mesh.count);
        int n = 0;
        for (int i = 0; i < limit; i++) {
            int ni = i * 3;
            float nx = mesh.normal[ni];
            float ny = mesh.normal[ni + 1];
            float nz = mesh.normal[ni + 2];
            int at = i * 12;
            float x0 = mesh.pos[at];
            float y0 = mesh.pos[at + 1];
            float z0 = mesh.pos[at + 2];
            float x2 = mesh.pos[at + 6];
            float y2 = mesh.pos[at + 7];
            float z2 = mesh.pos[at + 8];
            float cx = (x0 + x2) * 0.5F;
            float cy = (y0 + y2) * 0.5F;
            float cz = (z0 + z2) * 0.5F;
            // 背面剔除：法线背着相机的那一面永远看不见（十字花草这类双面面片不剔）
            if (mesh.cull[i] != 0 && nx * (drawEye.x - cx) + ny * (drawEye.y - cy)
                    + nz * (drawEye.z - cz) <= 0.0) {
                continue;
            }
            if (!project(mesh.pos[at], mesh.pos[at + 1], mesh.pos[at + 2], sa)
                    || !project(mesh.pos[at + 3], mesh.pos[at + 4], mesh.pos[at + 5], sb)
                    || !project(x2, y2, z2, sc)
                    || !project(mesh.pos[at + 9], mesh.pos[at + 10], mesh.pos[at + 11], sd)) {
                continue;
            }
            float bx0 = Math.min(Math.min(sa[0], sb[0]), Math.min(sc[0], sd[0]));
            float bx1 = Math.max(Math.max(sa[0], sb[0]), Math.max(sc[0], sd[0]));
            float by0 = Math.min(Math.min(sa[1], sb[1]), Math.min(sc[1], sd[1]));
            float by1 = Math.max(Math.max(sa[1], sb[1]), Math.max(sc[1], sd[1]));
            if (bx1 < -CULL_MARGIN || bx0 > width + CULL_MARGIN
                    || by1 < -CULL_MARGIN || by0 > height + CULL_MARGIN) {
                continue;
            }
            // 屏幕上不到一个像素的面不提交：远景一栋楼几万个面，这一步能省掉一多半。
            // 阈值放到 0.6：栏杆/窗格这些本来就细，1.4 会把它们整片抹掉
            if ((bx1 - bx0) * (by1 - by0) < 0.6F) continue;
            // 深度键按"面下标"存：下面的快排是拿 order[k] 去取 key 的
            surfaceDepth[i] = (sa[2] + sb[2] + sc[2] + sd[2]) * 0.25F;
            int sc0 = i * 8;
            surfaceScreen[sc0] = sa[0];
            surfaceScreen[sc0 + 1] = sa[1];
            surfaceScreen[sc0 + 2] = sb[0];
            surfaceScreen[sc0 + 3] = sb[1];
            surfaceScreen[sc0 + 4] = sc[0];
            surfaceScreen[sc0 + 5] = sc[1];
            surfaceScreen[sc0 + 6] = sd[0];
            surfaceScreen[sc0 + 7] = sd[1];
            surfaceOrder[n++] = i;
        }
        sort(surfaceOrder, surfaceDepth, n);
        // 扫描光圈：四条边各带一个深度键，和面一起从远到近归并提交
        // （楼后那半圈先画 → 被墙盖住；楼前那半圈后画 → 盖在墙上）
        int rn = scan ? collectScanRing(blueprint, sweep, alpha) : 0;
        int rk = 0;

        for (int k = 0; k < n; k++) {
            int i = surfaceOrder[k];
            while (rk < rn && ringDepth[ringOrder[rk]] >= surfaceDepth[i]) {
                emitRing(c, ringOrder[rk++]);
            }
            int at = i * 12;
            float floorY = mesh.floorY[i];
            // 刚被扫到的那一层还没长实：给一点过渡，别像开关一样跳
            float appear = scan ? Mth.clamp((sweep - floorY) / feather, 0.0F, 1.0F) : 1.0F;
            if (appear <= 0.01F) continue;
            float lead = scan ? Mth.clamp(1.0F - (sweep - floorY) / leadSpan, 0.0F, 1.0F) : 0.0F;
            int a = (int) (255.0F * alpha * (0.40F + 0.60F * appear));
            if (a <= 2) continue;
            int glowColor = (a << 24) | (SiteBlueprint.GOLD_BRIGHT & 0xFFFFFF);
            int sc0 = i * 8;
            for (int v = 0; v < 4; v++) {
                int base = mesh.color[i * 4 + v];
                int rgb = lead > 0.01F ? mix(base, SiteBlueprint.GOLD_BRIGHT, lead * 0.55F) : base;
                // 每顶点一个颜色：面内的明暗差（墙角遮蔽）就靠它
                int argb = (a << 24) | (rgb & 0xFFFFFF);
                FastVertex.put(c, surfaceScreen[sc0 + v * 2], surfaceScreen[sc0 + v * 2 + 1],
                        0.0F, argb);
            }
            if (lead > 0.5F) {
                // 扫过平面的那一层再叠一道极淡的金，像"正在打印"
                for (int v = 0; v < 4; v++) {
                    FastVertex.put(c, surfaceScreen[sc0 + v * 2], surfaceScreen[sc0 + v * 2 + 1],
                            0.0F, glowColor & 0x22FFFFFF);
                }
            }
        }

        // 剩下的光圈段比所有面都近：最后画，挡在最前面那面墙上
        while (rk < rn) emitRing(c, ringOrder[rk++]);
        if (!surfaceReported) {
            surfaceReported = true;
            YardSiteLog.debug("落成面表：" + mesh.describe() + "，扫描 " + (scan ? "开" : "关")
                    + "，屏幕内 " + n + " 面");
        }
    }

    /**
     * 收集扫描高度那一圈亮框的四条边：把"正在长到这里"这件事说出来。
     *
     * <p>画在占地外沿再往外 0.45 格，这样它不会埋在墙里；四条横片，宽度按对角看也够粗。
     * 每条边单独带一个深度键，交给 {@link #drawSurface} 和墙面一起排序提交 —— 于是
     * 楼后面那半圈被墙挡住、楼前面那半圈压在墙上，是"套在楼上的一圈光"。
     *
     * @return 这次收集到几条边（投影失败的边直接丢掉）
     */
    private int collectScanRing(SiteBlueprint blueprint, float y, float alpha) {
        int a = (int) (255.0F * alpha * 0.85F);
        ringCount = 0;
        for (int i = 0; i < ringOrder.length; i++) ringOrder[i] = i;
        if (a <= 2) return 0;
        int argb = (a << 24) | SiteBlueprint.GOLD_BRIGHT;
        float out = 0.45F;
        float w = 0.14F;
        float x0 = blueprint.plotMinX - out;
        float x1 = blueprint.plotMaxX + out;
        float z0 = blueprint.plotMinZ - out;
        float z1 = blueprint.plotMaxZ + out;
        // 每条边再切几段：一条边横穿整栋楼，两端离相机差得远，整条用一个深度键会
        // 「前半段该露、后半段该挡」的时候整条一起判错。
        for (int s = 0; s < RING_STEPS; s++) {
            float xa = Mth.lerp(s / (float) RING_STEPS, x0, x1);
            float xb = Mth.lerp((s + 1) / (float) RING_STEPS, x0, x1);
            addRing(xa, z0, xb, z0 + w, y, argb);
            addRing(xa, z1 - w, xb, z1, y, argb);
            float za = Mth.lerp(s / (float) RING_STEPS, z0, z1);
            float zb = Mth.lerp((s + 1) / (float) RING_STEPS, z0, z1);
            addRing(x0, za, x0 + w, zb, y, argb);
            addRing(x1 - w, za, x1, zb, y, argb);
        }
        // 小段按深度降序（远的先画）
        for (int i = 1; i < ringCount; i++) {
            int idx = ringOrder[i];
            float key = ringDepth[idx];
            int j = i - 1;
            while (j >= 0 && ringDepth[ringOrder[j]] < key) {
                ringOrder[j + 1] = ringOrder[j];
                j--;
            }
            ringOrder[j + 1] = idx;
        }
        return ringCount;
    }

    /** 光圈一条边：世界矩形 → 屏幕四边形 + 深度键。投影失败就丢掉。 */
    private void addRing(float x0, float z0, float x1, float z1, float y, int argb) {
        if (!project(x0, y, z0, qa) || !project(x1, y, z0, qb)
                || !project(x1, y, z1, qc) || !project(x0, y, z1, qd)) {
            return;
        }
        int sc = ringCount * 8;
        ringScreen[sc] = qa[0];
        ringScreen[sc + 1] = qa[1];
        ringScreen[sc + 2] = qb[0];
        ringScreen[sc + 3] = qb[1];
        ringScreen[sc + 4] = qc[0];
        ringScreen[sc + 5] = qc[1];
        ringScreen[sc + 6] = qd[0];
        ringScreen[sc + 7] = qd[1];
        ringDepth[ringCount] = (qa[2] + qb[2] + qc[2] + qd[2]) * 0.25F;
        ringColor[ringCount] = argb;
        ringCount++;
    }

    /** 提交光圈的一条边（屏幕四边形，z=0；画家序由调用处的归并保证）。 */
    private void emitRing(VertexConsumer c, int i) {
        int sc = i * 8;
        int argb = ringColor[i];
        for (int v = 0; v < 4; v++) {
            FastVertex.put(c, ringScreen[sc + v * 2], ringScreen[sc + v * 2 + 1], 0.0F, argb);
        }
    }

    private void ensureSurfaceBuffers(int n) {
        if (surfaceOrder.length >= n) return;
        int size = Math.max(1024, Integer.highestOneBit(n - 1) << 2);
        surfaceOrder = new int[size];
        surfaceDepth = new float[size];
        surfaceScreen = new float[size * 8];
    }

    // ── 圆形窗口遮罩 ───────────────────────────────────────────────────

    /** 圆沿的分段数（和精读 {@code drawWindowMask} 同一个值）。 */
    private static final int WINDOW_MASK_SEGMENTS = 144;
    /** 收边带内沿（相对半径）：这里全透明，到 1.0 渐变到不透明。 */
    private static final float WINDOW_MASK_INNER = 0.90F;
    /** 圆外铺的底色（和精读 {@code WINDOW_MASK_COLOR} 一致，圆外才无缝）。 */
    private static final int WINDOW_MASK_COLOR = 0xFF0A0E16;

    /**
     * 圆形窗口遮罩：画在沙盘所有几何之后，圆内透明、圆外一律盖回底色，圆沿自己做渐隐。
     *
     * <p>精读界面一直有这圈（{@code SiteTerrainRenderer#drawWindowMask}），落成动画漏了它，
     * 于是点「创建世界」之后方方正正一大片地形直接怼到屏幕四角（作者 2026-11-28 报
     * 「进入动画后遮罩没有画」）。
     *
     * <p>做法和精读一样，只是圆的位置/大小直接从<b>世界坐标</b>投影出来：沙盘圆心是
     * {@code startFocus − orthoShift}（模型原点对应的世界点），半径是一个模型单位
     * {@code orthoBlocksPerUnit} 方块。相机俯视时这个水平圆盘投影下来就是椭圆，镜头推进、
     * 地形 morph 都会自动跟着变形，不用另外算。
     */
    private void drawWindowMask(VertexConsumer c, float a) {
        // 遮罩跟着沙盘一起淡：落成阶段沙盘在消散，还留一圈实心底色就会把柱子盖掉
        // （作者 2026-11-28：「落成动画只能看到建筑，看不到底下的柱子」就是这个）
        if (a <= 0.02F) return;
        // 圆心/半径直接取<b>沙盘几何</b>的中心与半宽：任何机位下这个圆都内切沙盘本体，
        // 不会因为窗口平移量（orthoShift）在收尾时把圆甩到一边去
        float half = drawFine * drawStep * 0.5F;
        if (half <= 1.0F) return;
        float cx = drawBaseBlockX + half;
        float cz = drawBaseBlockZ + half;
        float cy = baseY;
        if (!project(cx, cy, cz, qc)) return;      // 圆心都投不出来就别画了
        float scx = qc[0];
        float scy = qc[1];
        // 内沿是「底色的 RGB + alpha 0」（和精读 maskVertex 同一个配方）：这样渐隐带是
        // 把地形渐隐进底色，而不是渐隐进黑色 —— 用 0x00000000 的话半透明段会发暗，
        // 看起来就是一圈硬边、没有渐变（作者 2026-11-28 报「缺少边缘的渐变」）
        int clear = WINDOW_MASK_COLOR & 0xFFFFFF;
        int edge = ((int) (255.0F * a) << 24) | (WINDOW_MASK_COLOR & 0xFFFFFF);
        int seg = WINDOW_MASK_SEGMENTS;
        // 圆外那块从圆沿沿「圆心 → 圆沿」方向外推到屏幕外，不再用 6 倍半径的世界环：
        // 世界环在镜头推进时会有端点跑到相机背后，整段被丢掉 → 遮罩一块块闪
        float big = (width + height) * 2.0F;
        for (int i = 0; i < seg; i++) {
            double a0 = i * (Math.PI * 2.0 / seg);
            double a1 = (i + 1) * (Math.PI * 2.0 / seg);
            float ca0 = (float) Math.cos(a0);
            float sa0 = (float) Math.sin(a0);
            float ca1 = (float) Math.cos(a1);
            float sa1 = (float) Math.sin(a1);
            // ① 渐隐带：0.90R 全透明（底色）→ 1.0R 不透明
            if (!project(cx + ca0 * half * WINDOW_MASK_INNER, cy,
                    cz + sa0 * half * WINDOW_MASK_INNER, qa)) continue;
            if (!project(cx + ca1 * half * WINDOW_MASK_INNER, cy,
                    cz + sa1 * half * WINDOW_MASK_INNER, qd)) continue;
            if (!project(cx + ca0 * half, cy, cz + sa0 * half, qb)) continue;
            if (!project(cx + ca1 * half, cy, cz + sa1 * half, qe)) continue;
            float e0x = qb[0];
            float e0y = qb[1];
            float e1x = qe[0];
            float e1y = qe[1];
            FastVertex.put(c, qa[0], qa[1], 0.0F, clear);
            FastVertex.put(c, e0x, e0y, 0.0F, edge);
            FastVertex.put(c, e1x, e1y, 0.0F, edge);
            FastVertex.put(c, qd[0], qd[1], 0.0F, clear);
            // ② 圆外：从圆沿外推到屏幕外
            float d0x = e0x - scx;
            float d0y = e0y - scy;
            float d1x = e1x - scx;
            float d1y = e1y - scy;
            float l0 = (float) Math.sqrt(d0x * d0x + d0y * d0y);
            float l1 = (float) Math.sqrt(d1x * d1x + d1y * d1y);
            if (l0 < 1.0E-3F || l1 < 1.0E-3F) continue;
            FastVertex.put(c, e0x, e0y, 0.0F, edge);
            FastVertex.put(c, scx + d0x / l0 * big, scy + d0y / l0 * big, 0.0F, edge);
            FastVertex.put(c, scx + d1x / l1 * big, scy + d1y / l1 * big, 0.0F, edge);
            FastVertex.put(c, e1x, e1y, 0.0F, edge);
        }
    }

    // ── 落点标：精读那帧上的金十字和占地框，开场按 1−进度收掉 ────────────

    private void drawMarker(VertexConsumer c) {
        float a = 1.0F - introEase;
        if (a <= 0.002F) return;
        // 落座时服务端会把占地<b>就近挪位</b>（对齐区块、避让地形），真实占地中心/角点在
        // plan 里（plotCenterX/Z、originX/Z），和玩家点中的那一格能差十几格。
        // 以前这里整套都用 intro.siteX，于是地上那块金框落到了建筑旁边、立柱也钉错了格子
        // （作者 2026-11-24 报「指示落位的那一圈位置不对」）。
        SitePlan.Plot plot = SiteText.plot();
        int centerX = plan != null ? plan.plotCenterX() : intro.siteX();
        int centerZ = plan != null ? plan.plotCenterZ() : intro.siteZ();
        int ci = Mth.clamp(Math.round((centerX - drawBaseBlockX - drawStep * 0.5F)
                / (float) drawStep), 0, drawFine - 1);
        int cj = Mth.clamp(Math.round((centerZ - drawBaseBlockZ - drawStep * 0.5F)
                / (float) drawStep), 0, drawFine - 1);
        float growth = growthOf(ci, cj);
        float raw = rawTop(ci, cj);
        // 精读里那些竖向余量是按模型单位给的，换算回方块再走同一套压缩才和画出来的一致
        float plate = drawY(raw + 0.012F * heightUnitBlocks, growth);
        // 占地框和选区图上那块金框同一个矩形（门廊往 -z 侧多让几格，中心不在盒子正中）；
        // 独立安装没有占地，只画落点十字
        if (plot != null) {
            // 有真实占地就用它：外沿在 originZ - porch，往 +z 到 originZ + innerDepth
            float x0 = plan != null ? plan.originX() : centerX - plot.width() / 2;
            float z0 = (plan != null ? plan.originZ() : centerZ - plot.innerDepth() / 2)
                    - plot.porch();
            float x1 = x0 + plot.width();
            float z1 = z0 + plot.depth();
            int fill = ((int) (0x4C * a) << 24) | (GOLD & 0xFFFFFF);
            int lip = ((int) (0xB0 * a) << 24) | (GOLD & 0xFFFFFF);
            flat(c, x0, x1, z0, z1, plate, fill);
            float lw = lineWidthPx();
            line(c, x0, plate, z0, x1, plate, z0, lip, lw);
            line(c, x1, plate, z0, x1, plate, z1, lip, lw);
            line(c, x1, plate, z1, x0, plate, z1, lip, lw);
            line(c, x0, plate, z1, x0, plate, z0, lip, lw);
        } else {
            flat(c, centerX - 2.5F, centerX + 2.5F, centerZ - 2.5F,
                    centerZ + 2.5F, plate, ((int) (0x4C * a) << 24) | (GOLD & 0xFFFFFF));
        }
        // 落点立柱：钉在真实的占地中心，从底面立到柱顶之上，任意角度都看得见
        int gold = ((int) (0xFF * a) << 24) | (GOLD & 0xFFFFFF);
        float pinTop = drawY(raw + 0.16F * heightUnitBlocks, growth);
        line(c, centerX, baseY, centerZ, centerX, pinTop, centerZ,
                gold, lineWidthPx() + 0.4F);
    }

    // ── 开场烘焙直绘：工作线程投影打包 + 定容 VBO 一次 draw ───────────────
    //
    // 为什么要有这条路径：morph 那十几秒，沙盘把整张精读场（129×129 = 16641 根柱子 + 全场
    // 地物）逐柱逐面建模、再逐顶点塞进 GUI 批，实测开场帧 104~116 ms（约 8 帧/秒）；其中
    // 地物顶点占大头，每帧对 16k 格重跑 collectDetailProps 还是 GC 风暴的来源。大沙盘同一份
    // 数据走 tile VBO 只有 ~2 ms——差距全在「每帧重算」。这里把「几何不变的部分」烘成模型
    // 空间顶点表（换源才重烘），每帧只做「投影 + 打包」，并把打包搬到工作线程：渲染线程只剩
    // 一次 glBufferSubData + 一次 draw call。投影公式、画家序、面剔除、亚像素剔除全部沿用
    // 上面的立即路径，所以像素逐位一致；烘焙不可用或没产出时整帧落回立即路径。
    //
    // 顶点数固定问题：VertexBuffer 的 count 只在 upload() 时更新。这里初始化成「烘焙表的
    // 最坏顶点数」，内容全是不可见的退化四边形；之后每帧只 subData 改写前缀，超出的部分
    // 永远是退化四边形（画不出东西）。

    /** 烘焙表（换源重建；工作线程只读，volatile 引用保证发布可见）。 */
    private volatile Bake bake;

    /** 烘焙出的模型空间几何（换源重建；几何不变的部分都在这里）。 */
    private static final class Bake {
        int fine;
        int step;
        int baseBlockX;
        int baseBlockZ;
        float wallFloorOff;                // 墙外沿下限（wallFloor − baseY，未乘 heightScale）
        float[] topYOff;                   // 每格柱顶竖向偏移（含水面薄皮钳制，未乘 heightScale）
        float[] edgeFade;
        int[] rgb;
        int[] sideTop;
        int[] sideBottom;
        long[] seed;                       // 每格的观感种子（顶面 2×2 微色块的抖动要它，和精读同源）
        int[] cellChunk;                   // 每格 → chunk 表下标（-1 = 网格外，这一格永不淡出）
        boolean[] cellReady;               // 每格采到了没有（烘焙时未采到的格不画；墙下沿判据用）
        int readyCells;
        long[] wallMask;                   // 每格四向墙的存在位（0=+x 1=−x 2=+z 3=−z；烘焙时几何已定）
        int propCount;
        float[] propPx;
        float[] propPz;
        float[] propTopYOff;               // 所属格的柱顶偏移（换源重映射）
        int[] propCell;                    // 所属格下标（换源重映射）
        float[] propIconUnit;
        int[] propBlob;                    // 沉水贴片色（预混好；0 = 没有贴片）
        float[] propBlobFx;
        float[] propBlobFz;
        float[] propShadow;                // 树影基准半径（含 0.75 系数；0 = 无树影）
        boolean[] propUnder;               // 林下小草（不画树影）
        int partCount;
        int[] partProp;                    // 面片 → 地物（按地物分组、组内已按深度序）
        float[] partX;                     // 面片中心偏移（unit=1 空间）
        float[] partY;
        float[] partHx;
        float[] partHy;
        float[] partZ;                     // 面片底（相对柱顶，unit=1 空间）
        float[] partH;
        int[] partTop;
        int[] partSide;
        int[] propPartStart;               // 地物 → 面片区间 [start, end)
        int[] propPartEnd;
        int worstVerts;                    // 全画出来的最坏顶点数（定容上限）
    }

    /** 每帧的工作线程输入快照：只含会变的量；几何都在烘焙表里。每帧新建（工作线程异步读，不能复用）。 */
    private final class Snap {
        /** 第几号快照（渲染线程发的）：渲染线程据此判断打包结果是不是太旧了。 */
        final long seq;
        final double eyeX;
        final double eyeY;
        final double eyeZ;
        final float lookX, lookY, lookZ;
        final float rightX, rightY, rightZ;
        final float upX, upY, upZ;
        final float projF, aspect;
        final int width, height;
        /** 屏幕换算系数（预计算）：px = sx/d*kx + w/2, py = h/2 - sy/d*ky。
         *  打包每帧要对两三百万个顶点做这件事，省下的三次乘除相当可观。 */
        final float kx, ky;
        final float orthoWeight, introEase, heightScaleNow, heightScaleStart;
        final float baseY, wallFloor, wallPxPerBlock;
        final float globalAlpha, propFade;
        final long revealClockMs, collapseAt;
        final long[] fadeAt;               // 渲染线程 fadeAt 的当帧副本
        final boolean hidePlotProps;
        final float plotX0, plotX1, plotZ0, plotZ1;

        Snap(long seqIn, float globalAlphaIn, SiteBlueprint blueprint, long blueprintElapsed) {
            SiteRevealWorldRenderer outer = SiteRevealWorldRenderer.this;
            seq = seqIn;
            fadeAt = new long[outer.fadeAt.length];
            eyeX = drawEye.x; eyeY = drawEye.y; eyeZ = drawEye.z;
            lookX = (float) drawLook.x; lookY = (float) drawLook.y; lookZ = (float) drawLook.z;
            rightX = (float) drawRight.x; rightY = (float) drawRight.y; rightZ = (float) drawRight.z;
            upX = (float) drawUp.x; upY = (float) drawUp.y; upZ = (float) drawUp.z;
            projF = (float) drawProjF;
            aspect = (float) outer.aspect;
            width = outer.width;
            height = outer.height;
            double wideNow = 1.0 + (outer.orthoWidthScale - 1.0) * outer.orthoWeight;
            kx = (float) (outer.drawProjF / outer.aspect * wideNow * 0.5 * outer.width);
            ky = (float) (outer.drawProjF * 0.5 * outer.height);
            orthoWeight = outer.orthoWeight;
            introEase = outer.introEase;
            heightScaleNow = outer.heightScaleNow;
            heightScaleStart = outer.heightScaleStart;
            baseY = outer.baseY;
            wallFloor = outer.wallFloor;
            wallPxPerBlock = outer.wallPxPerBlock;
            globalAlpha = globalAlphaIn;
            propFade = outer.propFade;
            revealClockMs = outer.revealClockMs;
            collapseAt = outer.collapseAt;
            hidePlotProps = blueprint != null && blueprintElapsed >= 0L;
            plotX0 = blueprint == null ? 0.0F : blueprint.plotMinX - 2.0F;
            plotX1 = blueprint == null ? 0.0F : blueprint.plotMaxX + 2.0F;
            plotZ0 = blueprint == null ? 0.0F : blueprint.plotMinZ - 2.0F;
            plotZ1 = blueprint == null ? 0.0F : blueprint.plotMaxZ + 2.0F;
        }
    }

    private SiteVbo bakeVbo;
    private long samplingFullAt;
    private boolean growthSettled;
    private boolean bakeBroken;

    private Thread packThread;
    private volatile boolean packStop;
    private final Object packWake = new Object();
    private final Object packSnapLock = new Object();
    private Snap packSnap;
    // 双缓冲：工作线程写 (published+1)&1，渲染线程读 published
    private final java.nio.ByteBuffer[] packBuf = new java.nio.ByteBuffer[2];
    private final int[] packVerts = new int[2];
    private final long[] packSeq = new long[2];
    private volatile int packPublished = -1;
    private long packDrawnSeq;
    private long packSubmitSeq;
    private int packWriteSlot;
    /**
    /** 该槽的数据来自第几号快照（渲染线程据此判「这帧是不是太旧了」）。 */
    private final long[] packSnapSeq = new long[2];
    /** 渲染线程每发布一次快照 +1。 */
    private long snapSeq;
    /** 打包线程「代号」：换源时 +1，让 join 超时的旧线程立刻失效，不会和新线程并存。 */
    private volatile int packGen;
    // 诊断计数（只增不减，每 2 秒的「落成帧」那一行接着读）
    private volatile long bakedPackFrames, bakedUploadFrames, bakedSkipFrames, bakedStaleFrames;
    /** 投影结果被当成溢出/NaN 丢掉的角点数（正常应恒为 0，见 packProject）。 */
    private volatile long bakedBadCorners;
    /** 累计上传字节数（诊断：算每帧上传带宽用）。 */
    private volatile long bakedUploadBytes;
    /** 烘焙帧的三段耗时（诊断）：批 flush / VBO 绘制 / 覆盖层。 */
    private volatile long bakedPreFlushNs, bakedDrawNs, bakedOverlayNs;
    /** 上传累计耗时与次数（诊断：每窗口取增量算「平均每次上传多少 ms」）。 */
    private volatile long bakedUploadTotalNs;
    /**
     * 渲染线程正在 {@code glBufferSubData} 的那一块（-1 = 空闲）。
     *
     * <p>工作线程比渲染线程快得多（动画卡的时候尤其悬殊），两块缓冲会绕回来：刚发布完 A、
     * 准备写 B 的那一帧，渲染线程可能还在读 A。没有这个标记，就会一边读一边被改写，
     * 画面闪半帧乱几何。工作线程开工前确认自己的写槽不是正在上传的那块，是就这帧不产
     * （VBO 里还是上一帧的完整画面，看不出来）。
     */
    private volatile int packRenderingSlot = -1;
    /** 选槽 / 发布 / 占用标记共用（只在几十纳秒内持有，绝不包住打包本身）。 */
    private final Object packBufLock = new Object();

    // 工作线程自己的状态（单线程专用）
    private float[] wChunkFactor;
    private boolean[] wCellVisible;
    private float[] wCellAlpha;
    private int[] wCellStamp;
    private int wStampSeq;
    private int[] wColOrder;
    private float[] wColDepth;
    private int[] wPropOrder;
    private float[] wPropDepth;
    private float[] wPropAlpha;
    private final float[] wqa = new float[3];
    private final float[] wqb = new float[3];
    private final float[] wqc = new float[3];
    private final float[] wqd = new float[3];
    private final float[] wproj = new float[3];

    // 工作线程产出 → 渲染线程读的诊断
    private volatile long bakedCollectNs, bakedSortNs, bakedPackNs, bakedUploadNs;
    private volatile int bakedColumnCount, bakedVertCount;
    private boolean bakeLogged;
    /** 这一帧实际走的烘焙直绘（诊断面板用）。 */
    private boolean bakedFrameActive;

    /**
     * 逃生开关：{@code -Dyardsite.reveal.bake=false} 全程退回逐帧建模路径。
     * 实机 A/B 对照卡顿用，不用重编译；出问题时也是第一根救命稻草。
     */
    private static final boolean BAKE_DISABLED =
            "false".equalsIgnoreCase(System.getProperty("yardsite.reveal.bake", "on"));

    /** 诊断用：这一帧是不是走的烘焙直绘。 */
    boolean bakedActive() {
        return bakedFrameActive;
    }

    /** 诊断用：烘焙路径的产帧/上传/跳过/过旧计数（判断打包线程跟不跟得上）。 */
    String bakeCounters() {
        return "产帧 " + bakedPackFrames + " / 上传 " + bakedUploadFrames
                + " / 跳过 " + bakedSkipFrames + " / 过旧 " + bakedStaleFrames
                + (bakedBadCorners > 0 ? " / 越界角点 " + bakedBadCorners : "")
                + (worldDrawnFrames > 0 ? " / 世界直绘 " + worldDrawnFrames + " 帧"
                + (worldBroken ? "（已退）" : "（顶点 " + worldVertCount + "，无上传）") : "");
    }

    /** 诊断用：本帧要画的顶点数与上次上传的字节数（看每帧的 GPU/上传负担）。 */
    String bakeLoad() {
        return "顶点 " + bakedVertCount + "（上传 " + (bakedUploadNs / 1_000L) + " µs）";
    }

    /** 诊断用：本帧的顶点数（每窗口取最大）。 */
    long bakedVertCount() {
        return bakedVertCount;
    }

    /** 诊断用：累计上传字节数（每窗口取增量算带宽）。 */
    long uploadedBytes() {
        return bakedUploadBytes;
    }

    /** 诊断用：上传累计耗时（每窗口取增量，除以次数 = 平均每次上传耗时）。 */
    long uploadedNs() {
        return bakedUploadTotalNs;
    }

    /** 诊断用：上传次数（每窗口取增量）。 */
    long uploadCount() {
        return bakedUploadFrames;
    }

    /** 诊断用：烘焙帧三段耗时（µs，最后发现帧）：批 flush / VBO 绘制 / 覆盖层。 */
    String bakeStageMicros() {
        return (bakedPreFlushNs / 1000L) + " / " + (bakedDrawNs / 1000L)
                + " / " + (bakedOverlayNs / 1000L);
    }

    /**
     * 烘焙表预建：<b>不等交接门、不等长高结束</b>，采样一满就把表建好。
     *
     * <p>表里存的是静止几何（最终高度），本来就跟「这一格长到几成」无关；以前把它和
     * 「什么时候能开始用」绑在一起，于是那 410 ms 的建表开销正好压在 4 fps 的飞行段上，
     * 第一个烘焙帧要等到起飞后 2.9 秒。现在改成起飞第一帧就建，建好放着等交接门打开。
     *
     * <p>渲染线程调用（读 {@code drawField}/{@code cellRgb}/{@code lookOf}，这些都不是线程安全的）。
     */
    private void prepareBake() {
        if (bake != null || bakeBroken || BAKE_DISABLED) return;
        if (!drawField.full()) return;
        rebuildBake();
    }

    /** 这一刻能不能走烘焙路径（交接门过了 + 表已建好 + 长高动画结束）。 */
    private boolean bakeEligible(long now) {
        if (bakeBroken || BAKE_DISABLED) return false;
        // 交接那几帧走立即路径：那条路径是专门按精读的画面逐像素调过的，从「精读」点进
        // 「创建世界」的第一眼不能有任何偏差。门槛用墙钟而不是缓动进度，理由见 HANDOVER_MS。
        if (startedAt == 0L || now - startedAt < HANDOVER_MS) return false;
        if (bake == null) return false;      // 表还没建好（见 prepareBake）
        // 长高动画只有粗场（开场照搬精读那一段）才有：细场的 growthOf 恒为 1。
        // 这里以前不分源一律等 growthSettled，于是「换细场」之后又白等 520 ms ——
        // 2026-11-28 23:26 实机就是飞行中途退回 CPU 路径 46 帧 × 22 ms（正常烘焙帧 ~1 ms）。
        if (drawingIntro && !growthSettled) {
            // 有格子还在长高/淡入（交接瞬间照搬精读）就不能用：烘焙表是静止几何。
            // 每帧全格查一次 drawnAt 太贵，这里只在没判定过时查一遍（采样完成后 born 不再变）。
            long newest = 0L;
            int fine = drawFine;
            for (int index = 0; index < fine * fine; index++) {
                int ci = index % fine;
                int cj = index / fine;
                if (!drawField.ready(ci, cj)) continue;
                newest = Math.max(newest, drawField.drawnAt(ci, cj, now));
            }
            long nowUs = now * 1000L;
            growthSettled = newest == 0L || nowUs - newest >= GROWTH_MS * 1000L;
            if (!growthSettled) return false;
        }
        return true;
    }

    /** 烘当前画源（渲染线程，换源/首次采样完成后各一次；一次性几十 ms）。 */
    private void rebuildBake() {
        long t0 = System.nanoTime();
        try {
            // 工作线程可能在跑：先停（它引用的 w* 数组马上要换一套）
            stopPackThread();
            bakePropsOnce();
            Bake b = new Bake();
            int fine = drawFine;
            int cells = fine * fine;
            b.fine = fine;
            b.step = drawStep;
            b.baseBlockX = drawBaseBlockX;
            b.baseBlockZ = drawBaseBlockZ;
            b.wallFloorOff = wallFloor - baseY;
            b.topYOff = new float[cells];
            b.edgeFade = new float[cells];
            b.rgb = new int[cells];
            b.sideTop = new int[cells];
            b.sideBottom = new int[cells];
            b.seed = new long[cells];
            b.cellChunk = new int[cells];
            b.cellReady = new boolean[cells];
            b.wallMask = new long[cells * 2];
            int ready = 0;
            long wallQuads = 0;
            for (int cj = 0; cj < fine; cj++) {
                for (int ci = 0; ci < fine; ci++) {
                    int index = cj * fine + ci;
                    if (!drawField.ready(ci, cj)) continue;
                    ready++;
                    b.cellReady[index] = true;
                    int blockX = drawBaseBlockX + ci * drawStep;
                    int blockZ = drawBaseBlockZ + cj * drawStep;
                    b.topYOff[index] = Math.max(rawTop(ci, cj) - baseY, waterFloor);
                    b.edgeFade[index] = drawField.edgeFade(ci, cj);
                    // 顶色/侧色：和立即路径 collect 同一份公式（缓存命中就直取）
                    int rgb = cellRgb[index];
                    if (rgb < 0) {
                        SiteTerrainRenderer.TerrainLook look = lookOf(ci, cj);
                        rgb = look.rgb();
                        cellRgb[index] = rgb;
                        cellSideTop[index] = look.sideTop();
                        cellSideBottom[index] = look.sideBottom();
                    }
                    b.rgb[index] = rgb;
                    b.sideTop[index] = cellSideTop[index];
                    b.sideBottom[index] = cellSideBottom[index];
                    int sper = drawField.perColumn();
                    b.seed[index] = SiteTerrainRenderer.worldSeed(drawField,
                            sper > 1 ? ci / sper : ci, sper > 1 ? cj / sper : cj, sper);
                    b.cellChunk[index] = chunkIndex(Math.floorDiv(blockX, 16), Math.floorDiv(blockZ, 16));
                    // 四向墙掩码：相邻有高差才立（烘焙时几何就定了；机位/亚像素剔除留给 worker）
                    for (int dir = 0; dir < 4; dir++) {
                        int ni = neighborIndex(ci, cj, dir, fine);
                        float lowOff = neighborYOff(b, ni);
                        if (Math.abs(b.topYOff[index] - lowOff) > 0.001F) {
                            b.wallMask[index] |= 1L << dir;
                            wallQuads += 2;
                        }
                    }
                }
            }
            b.readyCells = ready;
            // 地物静态表只建一次；这里只重映射到当前画源
            int propCount = bakePropCountStatic;
            b.propCount = propCount;
            b.propPx = bakePropPxStatic;
            b.propPz = bakePropPzStatic;
            b.propIconUnit = bakePropIconUnitStatic;
            b.propBlob = bakePropBlobStatic;
            b.propBlobFx = bakePropBlobFxStatic;
            b.propBlobFz = bakePropBlobFzStatic;
            b.propShadow = bakePropShadowStatic;
            b.propUnder = bakePropUnderStatic;
            b.partCount = bakePartCountStatic;
            b.partProp = bakePartPropStatic;
            b.partX = bakePartXStatic;
            b.partY = bakePartYStatic;
            b.partHx = bakePartHxStatic;
            b.partHy = bakePartHyStatic;
            b.partZ = bakePartZStatic;
            b.partH = bakePartHStatic;
            b.partTop = bakePartTopStatic;
            b.partSide = bakePartSideStatic;
            b.propPartStart = bakePropPartStartStatic;
            b.propPartEnd = bakePropPartEndStatic;
            b.propTopYOff = new float[propCount];
            b.propCell = new int[propCount];
            long worst = (long) ready * 4 + wallQuads * 4;
            for (int e = 0; e < propCount; e++) {
                float px = bakePropPxStatic[e];
                float pz = bakePropPzStatic[e];
                int gx = (int) Math.floor((px - drawBaseBlockX) / (double) drawStep);
                int gz = (int) Math.floor((pz - drawBaseBlockZ) / (double) drawStep);
                if (gx < 0 || gz < 0 || gx >= fine || gz >= fine) {
                    b.propCell[e] = -1;
                    b.propTopYOff[e] = 0.0F;
                    continue;
                }
                int cellIdx = gz * fine + gx;
                b.propCell[e] = cellIdx;
                b.propTopYOff[e] = b.topYOff[cellIdx];
                // 最坏顶点：面片（顶面 + 四墙 = 20）或沉水贴片，加树影三层
                int parts = bakePropPartEndStatic[e] - bakePropPartStartStatic[e];
                if (bakePropBlobStatic[e] != 0) {
                    worst += 4;
                } else {
                    worst += (long) parts * 20
                            + (bakePropShadowStatic[e] > 0 && !bakePropUnderStatic[e] ? 12 : 0);
                }
            }
            b.worstVerts = (int) Math.min(worst, 6_000_000L);
            ensureBakeVbo(b);
            resetPackState(b);
            bake = b;                       // 最后发布（工作线程还没启动/已停，无并发读）
            // 同一份烘焙表再生成一遍世界坐标顶点（只传一次；失败则该路永久退回逐帧打包）
            buildWorldGeometry(b);
            startPackThread();
            YardSiteLog.debug("落成烘焙：格 " + fine + "×" + fine + "（就绪 " + ready + "），墙四边形 "
                    + wallQuads + "，地物 " + propCount + "（面片 " + bakePartCountStatic
                    + "），定容 " + b.worstVerts + " 顶点（烘 "
                    + (System.nanoTime() - t0) / 1_000_000L + " ms）");
        } catch (Throwable t) {
            bakeBroken = true;
            YardSiteLog.warn("落成烘焙失败，整个动画退回逐帧建模路径：" + t);
        }
    }

    private int neighborIndex(int ci, int cj, int dir, int fine) {
        return switch (dir) {
            case 0 -> ci + 1 < fine ? cj * fine + ci + 1 : -1;
            case 1 -> ci - 1 >= 0 ? cj * fine + ci - 1 : -1;
            case 2 -> cj + 1 < fine ? (cj + 1) * fine + ci : -1;
            default -> cj - 1 >= 0 ? (cj - 1) * fine + ci : -1;
        };
    }

    /** 邻格的柱顶偏移：出窗 → 墙外沿（和 neighborDrawY 的判据一致）。 */
    private float neighborYOff(Bake b, int ni) {
        if (ni < 0) return b.wallFloorOff;
        return b.topYOff[ni];
    }

    // 地物静态表（collectDetailProps 每源只跑一次——以前每帧 16k 格重跑，是 GC 大户）
    private boolean bakePropsBuilt;
    private int bakePropCountStatic;
    private float[] bakePropPxStatic, bakePropPzStatic, bakePropIconUnitStatic;
    private int[] bakePropBlobStatic;
    private float[] bakePropBlobFxStatic, bakePropBlobFzStatic, bakePropShadowStatic;
    private boolean[] bakePropUnderStatic;
    private int bakePartCountStatic;
    private int[] bakePartPropStatic;
    private float[] bakePartXStatic, bakePartYStatic, bakePartHxStatic, bakePartHyStatic;
    private float[] bakePartZStatic, bakePartHStatic;
    private int[] bakePartTopStatic, bakePartSideStatic;
    private int[] bakePropPartStartStatic, bakePropPartEndStatic;

    /** 地物摆位/面片只解析一次（视角无关：位置存世界坐标、面片存 unit=1 空间）。 */
    private void bakePropsOnce() {
        if (bakePropsBuilt) return;
        bakePropsBuilt = true;
        java.util.ArrayList<float[]> partDims = new java.util.ArrayList<>();
        java.util.ArrayList<int[]> partColors = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> partProp = new java.util.ArrayList<>();
        java.util.ArrayList<Float> propPxL = new java.util.ArrayList<>();
        java.util.ArrayList<Float> propPzL = new java.util.ArrayList<>();
        java.util.ArrayList<Float> propUnitL = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> propBlobL = new java.util.ArrayList<>();
        java.util.ArrayList<Float> blobFxL = new java.util.ArrayList<>();
        java.util.ArrayList<Float> blobFzL = new java.util.ArrayList<>();
        java.util.ArrayList<Float> propShadowL = new java.util.ArrayList<>();
        java.util.ArrayList<Boolean> propUnderL = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> partStartL = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> partEndL = new java.util.ArrayList<>();
        for (int cj = 0; cj < propFine; cj++) {
            for (int ci = 0; ci < propFine; ci++) {
                int cellX = Math.min(propField.fine() - 1, ci * propPer);
                int cellY = Math.min(propField.fine() - 1, cj * propPer);
                int biomeIndex = propField.biomeIndexAtCell(cellX, cellY);
                if (biomeIndex < 0) continue;
                int rgb;
                int cacheAt = cj * propFine + ci;
                if (propRgbCache[cacheAt] >= 0) {
                    rgb = propRgbCache[cacheAt];
                } else {
                    rgb = SiteTerrainRenderer.terrainLook(propField, ci, cj, propPer,
                            propField.surfaceAtCell(cellX, cellY),
                            SiteTerrainRenderer.worldSeed(propField, ci, cj, propPer),
                            propField.colorAtCell(cellX, cellY) & 0xFFFFFF,
                            biomeIndex).rgb();
                    propRgbCache[cacheAt] = rgb;
                }
                boolean wet = propField.surfaceAtCell(cellX, cellY) <= propField.seaLevel();
                scratchReveal.clear();
                SiteTerrainRenderer.collectDetailProps(propField,
                        SiteTerrainRenderer.worldSeed(propField, ci, cj, propPer),
                        biomeIndex, wet, rgb, scratchReveal);
                for (SiteTerrainRenderer.PropInstance p : scratchReveal) {
                    float px = propBaseX + ci * propStep + p.fx() * propStep;
                    float pz = propBaseZ + cj * propStep + p.fz() * propStep;
                    propPxL.add(px);
                    propPzL.add(pz);
                    propUnitL.add(PROP_UNIT * SiteTerrainRenderer.sizeBase(true)
                            * SiteTerrainRenderer.propScale(p.style(), true)
                            * SiteEditorPrefs.size(p.style().ordinal(), true));
                    if (p.submerged()) {
                        SiteLandmarkModels.Model model = SiteLandmarkModels.model(
                                p.style(), p.variant(), p.leaf(), p.accent());
                        // 立即路径对 model == null 的沉水地物直接 return（什么都不画），这里对齐
                        if (model == null) {
                            propBlobL.add(0);
                            blobFxL.add(0.0F);
                            blobFzL.add(0.0F);
                            propShadowL.add(0.0F);
                            propUnderL.add(false);
                            partStartL.add(partDims.size());
                            partEndL.add(partDims.size());
                            continue;
                        }
                        float fx = model.footprintX();
                        float fy = model.footprintY();
                        propBlobL.add(BiomePalette.lerp(model.blobColor(), rgb & 0xFFFFFF, 0.35F));
                        blobFxL.add(fx);
                        blobFzL.add(fy);
                        propShadowL.add(0.0F);
                        propUnderL.add(false);
                        partStartL.add(partDims.size());
                        partEndL.add(partDims.size());
                        continue;
                    }
                    propBlobL.add(0);
                    blobFxL.add(0.0F);
                    blobFzL.add(0.0F);
                    SiteLandmarkModels.Model model = SiteLandmarkModels.model(
                            p.style(), p.variant(), p.leaf(), p.accent());
                    boolean drawable = model != null && model.parts().length > 0;
                    // 立即路径是「model == null 或没有面片 → 整棵跳过（连树影都不画）」，
                    // 这里必须同一个判据，否则会看到一圈没有树的影子贴在地上
                    float shadow = drawable
                            ? SiteLandmarkModels.shadowRadius(p.style()) * 0.75F : 0.0F;
                    propShadowL.add(shadow);
                    propUnderL.add(p.under());
                    partStartL.add(partDims.size());
                    if (drawable) {
                        // 精读的画法：结构模型走分层近似盒，手画小物用完整模型
                        SiteLandmarkModels.Model drawn = model.structure() ? model.lod() : model;
                        SiteLandmarkModels.Part[] parts = drawn.parts();
                        int[] order = drawn.depthOrder(orthoRows[6], orthoRows[7], orthoRows[8]);
                        for (int idx : order) {
                            SiteLandmarkModels.Part part = parts[idx];
                            partDims.add(new float[]{part.x(), part.y(), part.hx(), part.hy(),
                                    part.z(), part.h()});
                            partColors.add(new int[]{part.top() & 0xFFFFFF, part.side() & 0xFFFFFF});
                            partProp.add(propPxL.size() - 1);
                        }
                    }
                    partEndL.add(partDims.size());
                }
            }
        }
        bakePropCountStatic = propPxL.size();
        bakePropPxStatic = toFloatArray(propPxL);
        bakePropPzStatic = toFloatArray(propPzL);
        bakePropIconUnitStatic = toFloatArray(propUnitL);
        bakePropBlobStatic = toIntArray(propBlobL);
        bakePropBlobFxStatic = toFloatArray(blobFxL);
        bakePropBlobFzStatic = toFloatArray(blobFzL);
        bakePropShadowStatic = toFloatArray(propShadowL);
        bakePropUnderStatic = new boolean[propUnderL.size()];
        for (int i = 0; i < bakePropUnderStatic.length; i++) bakePropUnderStatic[i] = propUnderL.get(i);
        bakePartCountStatic = partDims.size();
        bakePartXStatic = new float[bakePartCountStatic];
        bakePartYStatic = new float[bakePartCountStatic];
        bakePartHxStatic = new float[bakePartCountStatic];
        bakePartHyStatic = new float[bakePartCountStatic];
        bakePartZStatic = new float[bakePartCountStatic];
        bakePartHStatic = new float[bakePartCountStatic];
        bakePartTopStatic = new int[bakePartCountStatic];
        bakePartSideStatic = new int[bakePartCountStatic];
        bakePartPropStatic = new int[bakePartCountStatic];
        for (int i = 0; i < bakePartCountStatic; i++) {
            float[] d = partDims.get(i);
            int[] c = partColors.get(i);
            bakePartXStatic[i] = d[0];
            bakePartYStatic[i] = d[1];
            bakePartHxStatic[i] = d[2];
            bakePartHyStatic[i] = d[3];
            bakePartZStatic[i] = d[4];
            bakePartHStatic[i] = d[5];
            bakePartTopStatic[i] = c[0];
            bakePartSideStatic[i] = c[1];
            bakePartPropStatic[i] = partProp.get(i);
        }
        bakePropPartStartStatic = toIntArray(partStartL);
        bakePropPartEndStatic = toIntArray(partEndL);
    }

    private static float[] toFloatArray(java.util.ArrayList<Float> list) {
        float[] out = new float[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    private static int[] toIntArray(java.util.ArrayList<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    private void ensureBakeVbo(Bake b) {
        if (bakeVbo == null) bakeVbo = Platform.newVbo();
        // 容量够时实现方直接复用（只有扩容才真的重新分配）。换细场那次的定容比粗场小得多，
        // 以前每次都重建 —— 那是 1050 ms 那次卡帧的一部分。
        bakeVbo.initPadded(b.worstVerts);
        int bytes = b.worstVerts * 16 + 64;
        for (int i = 0; i < 2; i++) {
            if (packBuf[i] == null || packBuf[i].capacity() < bytes) {
                packBuf[i] = java.nio.ByteBuffer.allocateDirect(bytes)
                        .order(java.nio.ByteOrder.nativeOrder());
            } else {
                packBuf[i].clear();
            }
            packVerts[i] = 0;
            packSnapSeq[i] = -1L;
        }
        packPublished = -1;
        packDrawnSeq = 0;
        packSubmitSeq = 0;
        packRenderingSlot = -1;
    }

    private void resetPackState(Bake b) {
        int cells = b.fine * b.fine;
        int chunkN = chunkCols * chunkRows;
        wChunkFactor = new float[Math.max(1, chunkN)];
        wCellVisible = new boolean[cells];
        wCellAlpha = new float[cells];
        wCellStamp = new int[cells];
        wStampSeq = 0;
        wColOrder = new int[cells];
        wColDepth = new float[cells];
        wPropOrder = new int[Math.max(1, b.propCount)];
        wPropDepth = new float[Math.max(1, b.propCount)];
        wPropAlpha = new float[Math.max(1, b.propCount)];
        packWriteSlot = 0;
    }

    // ── 工作线程：投影 + 打包 ───────────────────────────────────────────

    private void startPackThread() {
        if (packThread != null && packThread.isAlive()) return;
        packStop = false;
        final int gen = ++packGen;
        Thread thread = new Thread(() -> packLoop(gen), "yardsite-reveal-pack");
        thread.setDaemon(true);
        // 只低一档：这条线程要跟上 60 帧的镜头，压太低会被区块生成挤掉，
        // 表现刚好就是「沙盘不跟着镜头动」。渲染线程仍然是它上面的那一档。
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        packThread = thread;
        thread.start();
    }

    private void stopPackThread() {
        // 代号先失效：join 超时（慢机器/GC）时旧线程也不会继续往新数组里写，
        // 否则两个打包线程并存，槽位和 w* 数组互相踩，画面就是一团乱
        packGen++;
        packStop = true;
        Thread thread = packThread;
        if (thread != null) {
            synchronized (packWake) {
                packWake.notifyAll();
            }
            try {
                thread.join(300L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        packThread = null;
    }

    /** 渲染线程每帧调：发布快照、踢一下工作线程。返回刚发布的那份（世界直绘要读它）。 */
    private Snap publishSnap(float globalAlpha, SiteBlueprint blueprint, long blueprintElapsed) {
        Snap s = new Snap(++snapSeq, globalAlpha, blueprint, blueprintElapsed);
        System.arraycopy(fadeAt, 0, s.fadeAt, 0, fadeAt.length);
        synchronized (packSnapLock) {
            packSnap = s;
        }
        synchronized (packWake) {
            packWake.notifyAll();
        }
        return s;
    }

    private void packLoop(int gen) {
        while (!packStop && packGen == gen) {
            Snap s;
            synchronized (packSnapLock) {
                s = packSnap;
                packSnap = null;
            }
            if (s == null) {
                synchronized (packWake) {
                    if (!packStop && packGen == gen && packSnap == null) {
                        try {
                            packWake.wait(50L);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
                continue;
            }
            try {
                packFrame(s);
            } catch (Throwable t) {
                // 换源/收场时线程是被叫停的：这时它手里可能还是上一代 bake 和 w* 数组，
                // 半途解引用踩到下标是正常现象，别当成故障把烘焙路径永久关掉。
                if (packStop || packGen != gen) return;
                bakeBroken = true;
                YardSiteLog.warn("落成烘焙打包线程失败，整个动画退回逐帧建模路径：" + t);
                return;
            }
        }
    }

    /** 一帧的打包：格收集 → 地物 → 排序 → 归并 → 投影打包。判据全部照搬立即路径。 */
    private void packFrame(Snap s) {
        Bake b = bake;
        if (b == null) return;
        // 取写槽：和「渲染线程正在 subData 哪一块」互斥（见 packRenderingSlot 注释）。
        // 放在最前面：这一帧要是不产，别白跑一遍收集和排序。
        int slot;
        synchronized (packBufLock) {
            slot = packWriteSlot;
            if (slot == packRenderingSlot) {
                bakedSkipFrames++;
                return;
            }
        }
        long t0 = System.nanoTime();
        int fine = b.fine;
        wStampSeq++;
        // 1. 每块的淡出系数（<0 = 这块已经散完，整块跳过）
        int chunkN = chunkCols * chunkRows;
        if (wChunkFactor.length < chunkN) wChunkFactor = new float[chunkN];
        for (int i = 0; i < chunkN; i++) {
            long start = i < s.fadeAt.length ? s.fadeAt[i] : -1L;
            if (start < 0L) {
                wChunkFactor[i] = 1.0F;
                continue;
            }
            long elapsed = s.revealClockMs - start;
            long len = (s.collapseAt >= 0L && start >= s.collapseAt) ? COLLAPSE_MS : REVEAL_TAIL_MS;
            if (elapsed >= len) {
                wChunkFactor[i] = -1.0F;
            } else {
                wChunkFactor[i] = 1.0F - soften(Mth.clamp(elapsed / (float) len, 0.0F, 1.0F));
            }
        }
        // 2. 每格收集（行优先，和立即路径同一顺序；画家序由后面的深度排序决定）
        int count = 0;
        for (int index = 0; index < fine * fine; index++) {
            int chunk = b.cellChunk[index];
            float factor = chunk >= 0 && chunk < chunkN ? wChunkFactor[chunk] : 1.0F;
            if (factor <= 0.0F) continue;
            float alpha = factor * b.edgeFade[index] * s.globalAlpha;
            if (alpha <= 0.002F) continue;
            int ci = index % fine;
            int cj = index / fine;
            float blockX = b.baseBlockX + ci * (float) b.step;
            float blockZ = b.baseBlockZ + cj * (float) b.step;
            float cx = blockX + b.step * 0.5F;
            float cz = blockZ + b.step * 0.5F;
            float top = s.baseY + b.topYOff[index] * s.heightScaleNow;
            if (!packProject(s, cx, top, cz, wproj)) continue;
            if (wproj[0] < -CULL_MARGIN || wproj[0] > s.width + CULL_MARGIN
                    || wproj[1] < -CULL_MARGIN || wproj[1] > s.height + CULL_MARGIN) {
                continue;
            }
            wCellVisible[index] = true;
            wCellStamp[index] = wStampSeq;
            wCellAlpha[index] = alpha;
            wColDepth[index] = packDepth(s, cx, top, cz);
            wColOrder[count++] = index;
        }
        long tCollect1 = System.nanoTime();
        // 3. 地物：烘焙表直取（不再每帧 collectDetailProps）
        int pcount = 0;
        for (int e = 0; e < b.propCount; e++) {
            int cell = b.propCell[e];
            if (cell < 0 || wCellStamp[cell] != wStampSeq) continue;
            float alpha = wCellAlpha[cell] * s.propFade;
            if (alpha <= 4.0F / 255.0F) continue;
            float px = b.propPx[e];
            float pz = b.propPz[e];
            if (s.hidePlotProps && px >= s.plotX0 && px <= s.plotX1
                    && pz >= s.plotZ0 && pz <= s.plotZ1) {
                continue;
            }
            float top = s.baseY + b.propTopYOff[e] * s.heightScaleNow;
            if (!packProject(s, px, top, pz, wproj)) continue;
            if (wproj[0] < -CULL_MARGIN || wproj[0] > s.width + CULL_MARGIN
                    || wproj[1] < -CULL_MARGIN || wproj[1] > s.height + CULL_MARGIN) {
                continue;
            }
            wPropDepth[e] = packDepth(s, px, top, pz) - 0.05F;
            wPropAlpha[e] = alpha;
            wPropOrder[pcount++] = e;
        }
        // 4. 排序：和立即路径同一个快排（远 → 近），画家序才逐格一致。
        // 别用插入排序：每帧都是按行优先重新填一遍 order，不是「上一帧排好的再微调」，
        // 16k 个元素的逆序数没有保证，最坏退化成 O(n²)（几十毫秒），把工作线程也拖死。
        long tSort0 = System.nanoTime();
        sort(wColOrder, wColDepth, count);
        sort(wPropOrder, wPropDepth, pcount);
        bakedSortNs = System.nanoTime() - tSort0;
        bakedCollectNs = tCollect1 - t0;
        // 5. 柱子/地物按深度两路归并（远 → 近），逐面投影打包
        long tPack0 = System.nanoTime();
        java.nio.ByteBuffer buf = packBuf[slot];
        buf.clear();
        int verts = 0;
        int ck = 0;
        int pk = 0;
        while (ck < count || pk < pcount) {
            boolean takeCell = pk >= pcount
                    || (ck < count && wColDepth[wColOrder[ck]] >= wPropDepth[wPropOrder[pk]]);
            if (takeCell) {
                verts += emitColumn(s, b, buf, wColOrder[ck++]);
            } else {
                verts += emitProp(s, b, buf, wPropOrder[pk++]);
            }
        }
        bakedPackNs = System.nanoTime() - tPack0;
        bakedColumnCount = count;
        // 不用再抹零尾巴：定容缓冲的绘制范围由每个槽自己的顶点数决定（SiteVbo#replaceBytes），
        // 这一帧写得少，多出来的旧字节根本不会被画到。以前要抹，是因为 VertexBuffer 的
        // indexCount 固定是 worstVerts，尾巴会带着旧机位盖在下半屏。
        bakedVertCount = verts;
        bakedPackFrames++;
        // 6. 发布（双缓冲的另一块；渲染线程读的是当前发布块，互不碰）
        synchronized (packBufLock) {
            packVerts[slot] = verts;
            packSnapSeq[slot] = s.seq;
            packSeq[slot] = ++packSubmitSeq;
            packPublished = slot;
            packWriteSlot = (slot + 1) & 1;
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 世界坐标直绘：几何烘一次（世界坐标），投影交给 GPU
    //
    // 逐帧打包那条路的成本全落在「每帧上传」上：CPU 每帧把世界坐标重新投影成屏幕坐标，
    // 顶点数据跟着变，只能全量重传（16641 柱时 27 MB/帧，实测 `直绘[画 0/0/0] µs`、
    // 本屏 17 ms 全在 flush 上）。这里改成：世界坐标只写一次、传一次，每帧只改 uniform。
    //
    // 启用条件见 worldStaticAlpha()：只在「alpha 是常量」的阶段走（还没有区块开始淡出、
    // globalAlpha / propFade 都还是 1）——那一阶段正是全屏 16641 根柱子最贵的时刻。
    // 一旦有区块开始淡出就退回逐帧打包（那时可见柱已经少得多，成本可接受）；两条路的
    // 投影公式（reveal.vsh 对应 packProject）与取色/透明公式完全一致。
    //
    // 与打包路的两个有意差别：
    //   · 不剔除背向的墙（四向墙全发），遮挡交给深度测试 —— 免得依赖 CPU 那套机位判面；
    //   · 不做亚像素剔除（墙永远两段式），所以顶点数是「最坏情况」= worstVerts。
    // ══════════════════════════════════════════════════════════════════════════

    private SiteVbo worldVbo;
    private boolean worldBroken;
    private java.nio.ByteBuffer worldScratch;
    private int worldVertCount;
    private long worldDrawnFrames;
    /** 深度映射的远平面（方块）：d 线性映到 NDC z。比任何机位距离都大就行。 */
    private static final float WORLD_FAR_DEPTH = 16384.0F;

    private ShaderInstance worldUniformShader;
    private com.mojang.blaze3d.shaders.Uniform uEye, uLook, uRight, uUp, uKx, uKy, uViewport,
            uOrthoWeight, uOrthoRowX, uOrthoRowY, uOrthoOrigin, uOrthoPxPerBlock,
            uOrthoWidthScale, uOrthoShift, uStartFocus, uBaseY, uHeightScale, uFarDepth, uColorMod;

    /** 烘世界坐标顶点（换源时一次；失败就永久退回逐帧打包）。 */
    private void buildWorldGeometry(Bake b) {
        if (worldBroken || b == null) return;
        // worstVerts 是按「顶面 4 顶点/格」估的，而顶面实际是 2×2 微色块（16 顶点/格），
        // 所以世界坐标这条要多留一截余量；真超了宁可整条退回逐帧打包，也不能少画格子。
        long capL = (long) b.worstVerts + Math.max(4096L, b.worstVerts / 4L);
        int cap = (int) Math.min(capL, Integer.MAX_VALUE / 16L);
        try {
            int bytes = cap * 16;
            if (worldScratch == null || worldScratch.capacity() < bytes) {
                worldScratch = java.nio.ByteBuffer.allocateDirect(bytes)
                        .order(java.nio.ByteOrder.nativeOrder());
            }
            java.nio.ByteBuffer buf = worldScratch;
            buf.clear();
            int verts = 0;
            int cells = b.fine * b.fine;
            boolean overflow = false;
            // 柱子：顶面 2×2 微色块 + wallMask 里的所有墙
            for (int index = 0; index < cells && !overflow; index++) {
                if (!b.cellReady[index]) continue;
                if (verts + 64 > cap) {
                    overflow = true;
                    break;
                }
                verts += worldColumn(buf, b, index);
            }
            // 地物：树影 + 分层盒（四墙全发）
            for (int e = 0; e < b.propCount && !overflow; e++) {
                if (verts + 24 > cap) {
                    overflow = true;
                    break;
                }
                verts += worldProp(buf, b, e);
            }
            if (overflow) {
                worldBroken = true;
                YardSiteLog.warn("落成世界直绘顶点超出容量（" + verts + " / " + cap
                        + "），退回逐帧打包");
                return;
            }
            if (worldVbo == null) worldVbo = Platform.newVbo();
            worldVbo.initPadded(cap);
            buf.position(0);
            buf.limit(verts * 16);
            worldVbo.replaceBytes(buf, verts * 16);
            buf.clear();
            worldVertCount = verts;
            YardSiteLog.debug("落成世界直绘：顶点 " + verts + "（定容 " + cap + "），"
                    + "几何只传这一次；之后每帧只改变换 uniform");
        } catch (Throwable t) {
            worldBroken = true;
            YardSiteLog.warn("落成世界直绘烘几何失败，退回逐帧打包：" + t);
        }
    }

    private static void putWorld(java.nio.ByteBuffer b, float x, float y, float z, int argb) {
        b.putFloat(x);
        b.putFloat(y);
        b.putFloat(z);
        // 顶点格式是 POSITION_COLOR：位置后 4 字节依次是 R,G,B,A；按小端 int 写要反过来
        b.putInt(((argb >>> 24) << 24) | ((argb & 0xFF) << 16) | (argb & 0xFF00)
                | ((argb >>> 16) & 0xFF));
    }

    private static int worldQuad(java.nio.ByteBuffer b,
                                 float x0, float y0, float z0, float x1, float y1, float z1,
                                 float x2, float y2, float z2, float x3, float y3, float z3,
                                 int argb) {
        putWorld(b, x0, y0, z0, argb);
        putWorld(b, x1, y1, z1, argb);
        putWorld(b, x2, y2, z2, argb);
        putWorld(b, x3, y3, z3, argb);
        return 4;
    }

    private static int worldWallQuad(java.nio.ByteBuffer b, float ax, float az, float bx, float bz,
                                     float low, float high, int topColor, int bottomColor) {
        putWorld(b, ax, high, az, topColor);
        putWorld(b, bx, high, bz, topColor);
        putWorld(b, bx, low, bz, bottomColor);
        putWorld(b, ax, low, az, bottomColor);
        return 4;
    }

    /** 一根柱子（世界坐标版）：高度按 heightScale=1 烘，压缩交给 shader。 */
    private int worldColumn(java.nio.ByteBuffer buf, Bake b, int index) {
        float alphaF = b.edgeFade[index];
        int alpha = (int) (255.0F * alphaF);
        if (alpha <= 0) return 0;
        int fine = b.fine;
        int ci = index % fine;
        int cj = index / fine;
        float x0 = b.baseBlockX + ci * (float) b.step;
        float z0 = b.baseBlockZ + cj * (float) b.step;
        float x1 = x0 + b.step;
        float z1 = z0 + b.step;
        float top = baseY + b.topYOff[index];
        long seed = b.seed[index];
        int rgb = b.rgb[index];
        float mx = (x0 + x1) * 0.5F;
        float mz = (z0 + z1) * 0.5F;
        int verts = 0;
        verts += worldQuad(buf, x0, top, z0, mx, top, z0, mx, top, mz, x0, top, mz,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 1));
        verts += worldQuad(buf, mx, top, z0, x1, top, z0, x1, top, mz, mx, top, mz,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 2));
        verts += worldQuad(buf, x0, top, mz, mx, top, mz, mx, top, z1, x0, top, z1,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 3));
        verts += worldQuad(buf, mx, top, mz, x1, top, mz, x1, top, z1, mx, top, z1,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 4));
        long mask = b.wallMask[index];
        int sideTop = b.sideTop[index];
        int sideBottom = b.sideBottom[index];
        if ((mask & 1L) != 0L) {
            verts += worldWall(buf, b, ci + 1, cj, x1, z0, x1, z1, top, alpha,
                    sideTop, sideBottom, lightEast, lightEast * 0.62F);
        }
        if ((mask & 2L) != 0L) {
            verts += worldWall(buf, b, ci - 1, cj, x0, z1, x0, z0, top, alpha,
                    sideTop, sideBottom, lightWest, lightWest * 0.62F);
        }
        if ((mask & 4L) != 0L) {
            verts += worldWall(buf, b, ci, cj + 1, x0, z1, x1, z1, top, alpha,
                    sideTop, sideBottom, lightSouth, lightSouth * 0.62F);
        }
        if ((mask & 8L) != 0L) {
            verts += worldWall(buf, b, ci, cj - 1, x1, z0, x0, z0, top, alpha,
                    sideTop, sideBottom, lightNorth, lightNorth * 0.62F);
        }
        return verts;
    }

    /** 一面侧壁（世界坐标版）：不判机位、不做亚像素剔除，两段式的判据只看高度差。 */
    private int worldWall(java.nio.ByteBuffer buf, Bake b, int ni, int nj,
                          float ax, float az, float bx, float bz, float top,
                          int alpha, int sideTop, int sideBottom, float litTop, float litLow) {
        int fine = b.fine;
        float low;
        if (ni < 0 || ni >= fine || nj < 0 || nj >= fine || !b.cellReady[nj * fine + ni]) {
            low = baseY + b.wallFloorOff;
        } else {
            low = baseY + b.topYOff[nj * fine + ni];
        }
        float h = top - low;
        if (h <= 0.001F) return 0;
        float lip = Math.min(h, WALL_LIP_BLOCKS);
        int lipTop = shade(sideTop, litTop, alpha);
        int lipBottom = shade(sideTop, litTop * 0.90F, alpha);
        int dirtTop = shade(sideTop, litTop * 0.72F, alpha);
        int dirtBottom = shade(sideBottom, litLow, alpha);
        if (h > lip * 2.0F) {
            return worldWallQuad(buf, ax, az, bx, bz, top - lip, top, lipTop, lipBottom)
                    + worldWallQuad(buf, ax, az, bx, bz, low, top - lip, dirtTop, dirtBottom);
        }
        return worldWallQuad(buf, ax, az, bx, bz, low, top, lipTop, dirtBottom);
    }

    /** 一个地物（世界坐标版）：树影 + 分层盒，四墙全发。 */
    private int worldProp(java.nio.ByteBuffer buf, Bake b, int e) {
        int cell = b.propCell[e];
        if (cell < 0) return 0;
        int alpha = (int) (255.0F * b.edgeFade[cell]);
        if (alpha <= 4) return 0;
        float px = b.propPx[e];
        float pz = b.propPz[e];
        float top = baseY + b.propTopYOff[e];
        float ux = propUnitXZ(b.propIconUnit[e]);
        float uy = propUnitY(b.propIconUnit[e], 1.0F);
        int verts = 0;
        if (b.propBlob[e] != 0) {
            float fx = b.propBlobFx[e] * ux;
            float fy = b.propBlobFz[e] * ux;
            int pa = (int) (alpha * 0.45F);
            if (pa > 6) {
                verts += worldQuad(buf, px - fx, top + 0.02F, pz - fy,
                        px + fx, top + 0.02F, pz - fy,
                        px + fx, top + 0.02F, pz + fy,
                        px - fx, top + 0.02F, pz + fy, (pa << 24) | b.propBlob[e]);
            }
            return verts;
        }
        float radius = b.propShadow[e] * ux;
        if (radius > 0.0F && !b.propUnder[e]) {
            float sx = px + radius * 0.32F;
            float sz = pz + radius * 0.28F;
            verts += worldQuad(buf, sx - radius, top + 0.02F, sz - radius,
                    sx + radius, top + 0.02F, sz - radius,
                    sx + radius, top + 0.02F, sz + radius,
                    sx - radius, top + 0.02F, sz + radius,
                    ((int) (alpha * 0.09F) << 24) | 0x0A140A);
            float r2 = radius * 0.62F;
            verts += worldQuad(buf, sx - r2, top + 0.04F, sz - r2,
                    sx + r2, top + 0.04F, sz - r2,
                    sx + r2, top + 0.04F, sz + r2,
                    sx - r2, top + 0.04F, sz + r2,
                    ((int) (alpha * 0.08F) << 24) | 0x0A140A);
            float r3 = radius * 0.30F;
            verts += worldQuad(buf, sx - r3, top + 0.06F, sz - r3,
                    sx + r3, top + 0.06F, sz - r3,
                    sx + r3, top + 0.06F, sz + r3,
                    sx - r3, top + 0.06F, sz + r3,
                    ((int) (alpha * 0.09F) << 24) | 0x0A140A);
        }
        for (int p = b.propPartStart[e]; p < b.propPartEnd[e]; p++) {
            float hx = b.partHx[p] * ux;
            float hz = b.partHy[p] * ux;
            float lo = top + b.partZ[p] * uy;
            float hi = lo + b.partH[p] * uy;
            float x0 = px + b.partX[p] * ux - hx;
            float x1 = px + b.partX[p] * ux + hx;
            float z0 = pz + b.partY[p] * ux - hz;
            float z1 = pz + b.partY[p] * ux + hz;
            verts += worldQuad(buf, x0, hi, z0, x1, hi, z0, x1, hi, z1, x0, hi, z1,
                    (alpha << 24) | b.partTop[p]);
            verts += worldPropWall(buf, x1, z0, x1, z1, lo, hi, b.partSide[p], alpha, lightEast);
            verts += worldPropWall(buf, x0, z1, x0, z0, lo, hi, b.partSide[p], alpha, lightWest);
            verts += worldPropWall(buf, x0, z1, x1, z1, lo, hi, b.partSide[p], alpha, lightSouth);
            verts += worldPropWall(buf, x1, z0, x0, z0, lo, hi, b.partSide[p], alpha, lightNorth);
        }
        return verts;
    }

    private static int worldPropWall(java.nio.ByteBuffer buf, float ax, float az, float bx, float bz,
                                     float low, float high, int rgb, int alpha, float lit) {
        int color = shade(rgb, lit, alpha);
        putWorld(buf, ax, high, az, color);
        putWorld(buf, bx, high, bz, color);
        putWorld(buf, bx, low, bz, color);
        putWorld(buf, ax, low, az, color);
        return 4;
    }

    /** 现在能不能走世界坐标直绘：几何 alpha 必须是常量（没有任何区块开始淡出）。 */
    private boolean worldEligible(Snap s) {
        if (worldBroken || worldVbo == null || !worldVbo.paddedReady()) return false;
        if (Platform.revealShader() == null) return false;
        return worldStaticAlpha(s);
    }

    private boolean worldStaticAlpha(Snap s) {
        if (s.globalAlpha < 0.999F || s.propFade < 0.999F) return false;
        if (s.hidePlotProps) return false;
        long[] fa = s.fadeAt;
        for (int i = 0; i < fa.length; i++) {
            if (fa[i] >= 0L) return false;
        }
        return true;
    }

    private void cacheWorldUniforms(ShaderInstance sh) {
        if (sh == worldUniformShader) return;
        worldUniformShader = sh;
        uEye = sh.getUniform("Eye");
        uLook = sh.getUniform("Look");
        uRight = sh.getUniform("Right");
        uUp = sh.getUniform("Up");
        uKx = sh.getUniform("Kx");
        uKy = sh.getUniform("Ky");
        uViewport = sh.getUniform("Viewport");
        uOrthoWeight = sh.getUniform("OrthoWeight");
        uOrthoRowX = sh.getUniform("OrthoRowX");
        uOrthoRowY = sh.getUniform("OrthoRowY");
        uOrthoOrigin = sh.getUniform("OrthoOrigin");
        uOrthoPxPerBlock = sh.getUniform("OrthoPxPerBlock");
        uOrthoWidthScale = sh.getUniform("OrthoWidthScale");
        uOrthoShift = sh.getUniform("OrthoShift");
        uStartFocus = sh.getUniform("StartFocus");
        uBaseY = sh.getUniform("BaseY");
        uHeightScale = sh.getUniform("HeightScale");
        uFarDepth = sh.getUniform("FarDepth");
        uColorMod = sh.getUniform("ColorModulator");
    }

    private void applyWorldUniforms(Snap s) {
        if (uEye != null) uEye.set((float) s.eyeX, (float) s.eyeY, (float) s.eyeZ, 0.0F);
        if (uLook != null) uLook.set(s.lookX, s.lookY, s.lookZ, 0.0F);
        if (uRight != null) uRight.set(s.rightX, s.rightY, s.rightZ, 0.0F);
        if (uUp != null) uUp.set(s.upX, s.upY, s.upZ, 0.0F);
        if (uKx != null) uKx.set(s.kx);
        if (uKy != null) uKy.set(s.ky);
        if (uViewport != null) uViewport.set((float) s.width, (float) s.height, 0.0F, 0.0F);
        if (uOrthoWeight != null) uOrthoWeight.set(s.orthoWeight);
        if (uOrthoRowX != null) uOrthoRowX.set(orthoRows[0], orthoRows[1], orthoRows[2], 0.0F);
        if (uOrthoRowY != null) uOrthoRowY.set(orthoRows[3], orthoRows[4], orthoRows[5], 0.0F);
        if (uOrthoOrigin != null) uOrthoOrigin.set(orthoOriginX, orthoOriginY, 0.0F, 0.0F);
        if (uOrthoPxPerBlock != null) uOrthoPxPerBlock.set(orthoPxPerBlock);
        if (uOrthoWidthScale != null) uOrthoWidthScale.set(orthoWidthScale);
        if (uOrthoShift != null) uOrthoShift.set(orthoShiftX, orthoShiftZ, 0.0F, 0.0F);
        if (uStartFocus != null) uStartFocus.set(startFocusX, startFocusZ, 0.0F, 0.0F);
        if (uBaseY != null) uBaseY.set(baseY);
        if (uHeightScale != null) uHeightScale.set(s.heightScaleNow);
        if (uFarDepth != null) uFarDepth.set(WORLD_FAR_DEPTH);
        if (uColorMod != null) uColorMod.set(1.0F, 1.0F, 1.0F, 1.0F);
    }

    /**
     * 世界坐标直绘一帧：只改变换 uniform + 一次 draw，没有任何上传。
     *
     * <p>深度：顶点按视线距离写深度、画家序交给 LEQUAL，所以画之前要清一次深度（背景批可能
     * 已经写了 0.955 之类的值）；画完再清一次，免得覆盖层（蓝图/十字/遮罩）被地形深度挡住 ——
     * 以前它们和地形同深度所以一直压在下面。
     */
    private boolean drawWorldBaked(GuiGraphics g, Snap s, SiteBlueprint blueprint,
                                   long blueprintElapsed, long handoverMs) {
        if (!worldEligible(s)) return false;
        ShaderInstance sh = Platform.revealShader();
        if (sh == null) {
            worldBroken = true;
            return false;
        }
        try {
            RenderSystem.setShader(() -> sh);
            cacheWorldUniforms(sh);
            applyWorldUniforms(s);
            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, 1.0F);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(515);
            RenderSystem.depthMask(true);
            RenderSystem.disableCull();
            // 背景底压在批里，先交出去
            g.flush();
            RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
            sh.apply();
            worldVbo.drawPaddedRange();
            sh.clear();
            RenderSystem.clear(GL11.GL_DEPTH_BUFFER_BIT, Minecraft.ON_OSX);
            RenderSystem.disableCull();
            RenderSystem.depthMask(false);
            VertexConsumer consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
            if (blueprint != null && blueprintElapsed >= 0L) {
                drawBlueprint(consumer, blueprint, blueprintElapsed, buildAlpha(handoverMs));
            }
            drawMarker(consumer);
            drawWindowMask(consumer, Math.min(s.globalAlpha, s.propFade));
            g.flush();
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            bakedFrameActive = true;
            worldDrawnFrames++;
            return true;
        } catch (Throwable t) {
            worldBroken = true;
            YardSiteLog.warn("落成世界坐标直绘失败，退回逐帧打包：" + t);
            return false;
        }
    }

    /** 一根柱子：顶面 + 四向侧壁（机位判面、亚像素剔除都和立即路径一致）。 */
    private int emitColumn(Snap s, Bake b, java.nio.ByteBuffer buf, int index) {
        float alphaF = wCellAlpha[index];
        int alpha = (int) (255.0F * alphaF);
        if (alpha <= 0) return 0;
        int fine = b.fine;
        int ci = index % fine;
        int cj = index / fine;
        float blockX = b.baseBlockX + ci * (float) b.step;
        float blockZ = b.baseBlockZ + cj * (float) b.step;
        float top = s.baseY + b.topYOff[index] * s.heightScaleNow;
        float x0 = blockX;
        float x1 = blockX + b.step;
        float z0 = blockZ;
        float z1 = blockZ + b.step;
        int argb = (alpha << 24) | b.rgb[index];
        // 顶面 2×2 微色块（同精读 topFace 的 micro 分支）：
        // 一整块平色看着就是「和精读不是同一种材质」
        long seed = b.seed[index];
        int rgb = b.rgb[index];
        float mx = (x0 + x1) * 0.5F;
        float mz = (z0 + z1) * 0.5F;
        int verts = 0;
        verts += packQuad(s, buf, x0, top, z0, mx, top, z0, mx, top, mz, x0, top, mz,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 1));
        verts += packQuad(s, buf, mx, top, z0, x1, top, z0, x1, top, mz, mx, top, mz,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 2));
        verts += packQuad(s, buf, x0, top, mz, mx, top, mz, mx, top, z1, x0, top, z1,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 3));
        verts += packQuad(s, buf, mx, top, mz, x1, top, mz, x1, top, z1, mx, top, z1,
                (alpha << 24) | SiteTerrainRenderer.tintRgb(rgb, seed, 4));
        // 这一格朝相机的方向，混合正交视线和「相机在这一格的哪一侧」
        float camX;
        float camZ;
        double dx = s.eyeX - (x0 + x1) * 0.5F;
        double dy = s.eyeY - top;
        double dz = s.eyeZ - (z0 + z1) * 0.5F;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0E-4) {
            camX = orthoRows[6];
            camZ = orthoRows[7];
        } else {
            camX = Mth.lerp(s.introEase, orthoRows[6], (float) (dx / len));
            camZ = Mth.lerp(s.introEase, orthoRows[7], (float) (dz / len));
        }
        // +x 面
        if ((b.wallMask[index] & 1L) != 0L && (x1 < s.eyeX || camX > 0.0F)) {
            verts += emitWall(s, b, buf, ci + 1, cj, x1, z0, x1, z1, top,
                    alpha, b.sideTop[index], b.sideBottom[index], lightEast, lightEast * 0.62F);
        }
        // −x 面
        if ((b.wallMask[index] & 2L) != 0L && (x0 > s.eyeX || camX < 0.0F)) {
            verts += emitWall(s, b, buf, ci - 1, cj, x0, z1, x0, z0, top,
                    alpha, b.sideTop[index], b.sideBottom[index], lightWest, lightWest * 0.62F);
        }
        // +z 面
        if ((b.wallMask[index] & 4L) != 0L && (z1 < s.eyeZ || camZ > 0.0F)) {
            verts += emitWall(s, b, buf, ci, cj + 1, x0, z1, x1, z1, top,
                    alpha, b.sideTop[index], b.sideBottom[index], lightSouth, lightSouth * 0.62F);
        }
        // −z 面
        if ((b.wallMask[index] & 8L) != 0L && (z0 > s.eyeZ || camZ < 0.0F)) {
            verts += emitWall(s, b, buf, ci, cj - 1, x1, z0, x0, z0, top,
                    alpha, b.sideTop[index], b.sideBottom[index], lightNorth, lightNorth * 0.62F);
        }
        return verts;
    }

    /** 一面侧壁：草皮 lip + 泥土两段式，和立即路径 terrainWall 同一配方。 */
    private int emitWall(Snap s, Bake b, java.nio.ByteBuffer buf, int ni, int nj,
                         float ax, float az, float bx, float bz, float top,
                         int alpha, int sideTop, int sideBottom, float litTop, float litLow) {
        int fine = b.fine;
        float low;
        if (ni < 0 || ni >= fine || nj < 0 || nj >= fine || !b.cellReady[nj * fine + ni]) {
            low = s.wallFloor;
        } else {
            low = s.baseY + b.topYOff[nj * fine + ni] * s.heightScaleNow;
        }
        float h = top - low;
        if (h <= 0.001F) return 0;
        float px = h * s.wallPxPerBlock;
        if (px < 1.0F) return 0;
        float lip = Math.min(h, WALL_LIP_BLOCKS * s.heightScaleNow);
        int lipTop = shade(sideTop, litTop, alpha);
        int lipBottom = shade(sideTop, litTop * 0.90F, alpha);
        int dirtTop = shade(sideTop, litTop * 0.72F, alpha);
        int dirtBottom = shade(sideBottom, litLow, alpha);
        int verts = 0;
        if (px > 9.0F && h > lip * 2.0F) {
            verts += packWallQuad(s, buf, ax, az, bx, bz, top - lip, top, lipTop, lipBottom);
            verts += packWallQuad(s, buf, ax, az, bx, bz, low, top - lip, dirtTop, dirtBottom);
        } else {
            verts += packWallQuad(s, buf, ax, az, bx, bz, low, top, lipTop, dirtBottom);
        }
        return verts;
    }

    /** 一个地物：树影 + 分层近似盒（顶面 + 四墙），和立即路径 drawRevealProp 同一配方。 */
    private int emitProp(Snap s, Bake b, java.nio.ByteBuffer buf, int e) {
        float alphaF = wPropAlpha[e];
        int alpha = (int) (255.0F * alphaF);
        if (alpha <= 4) return 0;
        float px = b.propPx[e];
        float pz = b.propPz[e];
        float top = s.baseY + b.propTopYOff[e] * s.heightScaleNow;
        float ux = propUnitXZ(b.propIconUnit[e]);
        float uy = propUnitY(b.propIconUnit[e], s.heightScaleNow);
        int verts = 0;
        if (b.propBlob[e] != 0) {
            // 沉水地物：完全沉底，只画礁盘贴片（水面上一小层半透明水色）
            float fx = b.propBlobFx[e] * ux;
            float fy = b.propBlobFz[e] * ux;
            int pa = (int) (alpha * 0.45F);
            if (pa > 6) {
                verts += packQuad(s, buf, px - fx, top + 0.02F, pz - fy,
                        px + fx, top + 0.02F, pz - fy,
                        px + fx, top + 0.02F, pz + fy,
                        px - fx, top + 0.02F, pz + fy, (pa << 24) | b.propBlob[e]);
            }
            return verts;
        }
        // 树影：三层嵌套方片，压在柱顶上（树影中心偏移和立即路径 shadowFlat 的调用一致）
        float radius = b.propShadow[e] * ux;
        if (radius > 0.0F && !b.propUnder[e]) {
            float sx = px + radius * 0.32F;
            float sz = pz + radius * 0.28F;
            verts += packQuad(s, buf, sx - radius, top + 0.02F, sz - radius,
                    sx + radius, top + 0.02F, sz - radius,
                    sx + radius, top + 0.02F, sz + radius,
                    sx - radius, top + 0.02F, sz + radius,
                    ((int) (alpha * 0.09F) << 24) | 0x0A140A);
            float r2 = radius * 0.62F;
            verts += packQuad(s, buf, sx - r2, top + 0.04F, sz - r2,
                    sx + r2, top + 0.04F, sz - r2,
                    sx + r2, top + 0.04F, sz + r2,
                    sx - r2, top + 0.04F, sz + r2,
                    ((int) (alpha * 0.08F) << 24) | 0x0A140A);
            float r3 = radius * 0.30F;
            verts += packQuad(s, buf, sx - r3, top + 0.06F, sz - r3,
                    sx + r3, top + 0.06F, sz - r3,
                    sx + r3, top + 0.06F, sz + r3,
                    sx - r3, top + 0.06F, sz + r3,
                    ((int) (alpha * 0.09F) << 24) | 0x0A140A);
        }
        // 面片（烘焙时已按深度序）：顶面 + 四墙，四面均匀色（精读 box() 的侧面就是单色）
        int start = b.propPartStart[e];
        int end = b.propPartEnd[e];
        for (int p = start; p < end; p++) {
            float hx = b.partHx[p] * ux;
            float hz = b.partHy[p] * ux;
            float lo = top + b.partZ[p] * uy;
            float hi = lo + b.partH[p] * uy;
            float x0 = px + b.partX[p] * ux - hx;
            float x1 = px + b.partX[p] * ux + hx;
            float z0 = pz + b.partY[p] * ux - hz;
            float z1 = pz + b.partY[p] * ux + hz;
            verts += packQuad(s, buf, x0, hi, z0, x1, hi, z0, x1, hi, z1, x0, hi, z1,
                    (alpha << 24) | b.partTop[p]);
            float camX;
            float camZ;
            double dx = s.eyeX - px;
            double dy = s.eyeY - hi;
            double dz = s.eyeZ - pz;
            double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len < 1.0E-4) {
                camX = orthoRows[6];
                camZ = orthoRows[7];
            } else {
                camX = Mth.lerp(s.introEase, orthoRows[6], (float) (dx / len));
                camZ = Mth.lerp(s.introEase, orthoRows[7], (float) (dz / len));
            }
            if (x1 < s.eyeX || camX > 0.0F) {
                verts += packPropWall(s, buf, x1, z0, x1, z1, lo, hi,
                        b.partSide[p], alpha, lightEast);
            }
            if (x0 > s.eyeX || camX < 0.0F) {
                verts += packPropWall(s, buf, x0, z1, x0, z0, lo, hi,
                        b.partSide[p], alpha, lightWest);
            }
            if (z1 < s.eyeZ || camZ > 0.0F) {
                verts += packPropWall(s, buf, x0, z1, x1, z1, lo, hi,
                        b.partSide[p], alpha, lightSouth);
            }
            if (z0 > s.eyeZ || camZ < 0.0F) {
                verts += packPropWall(s, buf, x1, z0, x0, z0, lo, hi,
                        b.partSide[p], alpha, lightNorth);
            }
        }
        return verts;
    }

    /** 地物的一面竖墙：单段均匀色，和立即路径 propWall 一致。 */
    private int packPropWall(Snap s, java.nio.ByteBuffer buf, float ax, float az, float bx, float bz,
                             float low, float high, int rgb, int alpha, float lit) {
        int color = shade(rgb, lit, alpha);
        if (!packProject(s, ax, high, az, wqa) || !packProject(s, bx, high, bz, wqb)
                || !packProject(s, bx, low, bz, wqc) || !packProject(s, ax, low, az, wqd)) {
            return 0;
        }
        putVert(buf, wqa[0], wqa[1], color);
        putVert(buf, wqb[0], wqb[1], color);
        putVert(buf, wqc[0], wqc[1], color);
        putVert(buf, wqd[0], wqd[1], color);
        return 4;
    }

    private int packQuad(Snap s, java.nio.ByteBuffer buf,
                         float x0, float y0, float z0, float x1, float y1, float z1,
                         float x2, float y2, float z2, float x3, float y3, float z3, int argb) {
        if (!packProject(s, x0, y0, z0, wqa) || !packProject(s, x1, y1, z1, wqb)
                || !packProject(s, x2, y2, z2, wqc) || !packProject(s, x3, y3, z3, wqd)) {
            return 0;
        }
        putVert(buf, wqa[0], wqa[1], argb);
        putVert(buf, wqb[0], wqb[1], argb);
        putVert(buf, wqc[0], wqc[1], argb);
        putVert(buf, wqd[0], wqd[1], argb);
        return 4;
    }

    private int packWallQuad(Snap s, java.nio.ByteBuffer buf, float ax, float az, float bx, float bz,
                             float low, float high, int topColor, int bottomColor) {
        if (!packProject(s, ax, high, az, wqa) || !packProject(s, bx, high, bz, wqb)
                || !packProject(s, bx, low, bz, wqc) || !packProject(s, ax, low, az, wqd)) {
            return 0;
        }
        putVert(buf, wqa[0], wqa[1], topColor);
        putVert(buf, wqb[0], wqb[1], topColor);
        putVert(buf, wqc[0], wqc[1], bottomColor);
        putVert(buf, wqd[0], wqd[1], bottomColor);
        return 4;
    }

    private static void putVert(java.nio.ByteBuffer b, float px, float py, int argb) {
        b.putFloat(px);
        b.putFloat(py);
        b.putFloat(0.0F);
        b.put((byte) (argb >> 16));
        b.put((byte) (argb >> 8));
        b.put((byte) argb);
        b.put((byte) (argb >>> 24));
    }

    /** 世界点 → 屏幕点（工作线程版，公式与 {@link #project} 逐位一致）。 */
    private boolean packProject(Snap s, float x, float y, float z, float[] out) {
        double dx = x - s.eyeX;
        double dy = y - s.eyeY;
        double dz = z - s.eyeZ;
        double d = dx * s.lookX + dy * s.lookY + dz * s.lookZ;
        // 写成 !(d > 0.05) 而不是 d <= 0.05：机位那一帧若算出 NaN，比较全 false，
        // 会一路把 NaN 坐标写进定容缓冲（实机自检报过「屏幕范围 ±3e38、含 NaN」）。
        // 丢掉这个四边形最多少画一格，比让垃圾浮点进 GPU 强。
        if (!(d > 0.05)) return false;
        double sx = dx * s.rightX + dy * s.rightY + dz * s.rightZ;
        double sy = dx * s.upX + dy * s.upY + dz * s.upZ;
        float px = (float) (sx / d) * s.kx + s.width * 0.5F;
        float py = s.height * 0.5F - (float) (sy / d) * s.ky;
        if (s.orthoWeight > 0.0005F) {
            float wx = (x + orthoShiftX - startFocusX) * orthoWidthScale;
            float wz = (z + orthoShiftZ - startFocusZ) * orthoWidthScale;
            float wy = y - s.baseY;
            float ox = orthoOriginX + orthoPxPerBlock
                    * (orthoRows[0] * wx + orthoRows[1] * wz + orthoRows[2] * wy);
            float oy = orthoOriginY + orthoPxPerBlock
                    * (orthoRows[3] * wx + orthoRows[4] * wz + orthoRows[5] * wy);
            px = Mth.lerp(s.orthoWeight, px, ox);
            py = Mth.lerp(s.orthoWeight, py, oy);
        }
        // 档掉极值：d 只要求 > 0.05，贴近机位的点除下来可以到 ±3e38（float 溢出），
        // 一个这样的四边形就是整屏混合填充 —— 一次性自检里报过「屏幕范围 ±3e38、含 NaN」。
        // 写成 !(x < LIMIT) 而不是 x >= LIMIT：NaN 比较全 false，这样能一起挡掉。
        if (!(px > -PACK_LIMIT && px < PACK_LIMIT && py > -PACK_LIMIT && py < PACK_LIMIT)) {
            if (bakedBadCorners++ == 0L) logBadCorner(s, x, y, z, d, sx, sy, px, py);
            return false;
        }
        out[0] = px;
        out[1] = py;
        out[2] = (float) d;
        return true;
    }

    /** 投影结果的合理范围（像素）：远大于任何画布，只用来挡溢出/NaN。 */
    private static final float PACK_LIMIT = 1.0E6F;

    /**
     * 第一次挡到越界角点时打的样本（工作线程调用，只打一次）。
     *
     * <p>实机日志里约每帧 1 个角点越界、旧的「烘焙自检」还报过 ±3e38，说明这是**真几何**
     * 而不是未初始化的内存垃圾。丢掉一个四边形视觉上无害，但要先看清是透视支路（sx/d）
     * 溢出还是正交支路（orthoPxPerBlock·row·w）溢出，才知道要不要修根因。
     */
    private void logBadCorner(Snap s, float x, float y, float z, double d,
                              double sx, double sy, float px, float py) {
        YardSiteLog.debug("落成投影越界样本：世界 (" + x + "," + y + "," + z + ")，d=" + d
                + "，sx=" + sx + " sy=" + sy + " → px=" + px + " py=" + py
                + "；eye=(" + s.eyeX + "," + s.eyeY + "," + s.eyeZ + ")"
                + "，kx=" + s.kx + " ky=" + s.ky + " orthoWeight=" + s.orthoWeight
                + "，orthoPxPerBlock=" + orthoPxPerBlock);
    }

    private float packDepth(Snap s, float x, float y, float z) {
        return (float) ((x - s.eyeX) * s.lookX + (y - s.eyeY) * s.lookY + (z - s.eyeZ) * s.lookZ);
    }

    /**
     * 渲染线程侧：发布快照 → 把最新打包结果整块 subData 进显存 → 一次 draw → 覆盖层
     * （蓝图/落点十字仍走 GUI 批，画在沙盘之后压在上面）。
     *
     * <p>返回 false = 这帧烘焙路径没产出（首帧工作线程还没算完 / 出异常），整帧交回立即路径。
     */
    private boolean drawBaked(GuiGraphics g, SiteBlueprint blueprint,
                              long blueprintElapsed, long handoverMs, float globalAlpha) {
        Snap s = publishSnap(globalAlpha, blueprint, blueprintElapsed);
        // 先试世界坐标直绘：几何已烘好，只改变换 uniform，零上传。不满足条件（有区块开始淡出
        // / globalAlpha 变了 / shader 不可用）就落到下面那条逐帧打包的路径。
        if (drawWorldBaked(g, s, blueprint, blueprintElapsed, handoverMs)) return true;
        // 定容缓冲没立起来（initPadded 失败）就整帧交回立即路径 —— 否则这里只会画出
        // 背景和蓝图、沙盘却是空的（一次「沙盘凭空消失」的实机事故就这么来的）。
        if (bakeVbo == null || !bakeVbo.paddedReady()) return false;
        int slot;
        boolean upload;
        synchronized (packBufLock) {
            slot = packPublished;
            if (slot < 0 || packVerts[slot] <= 0 || packBuf[slot] == null) return false;
            // 快照落后太多 = 打包线程跟不上（或者卡住了）。
            //
            // 这里以前是「超过 3 个快照就落回立即路径」，实机表现是<b>画面一帧有、
            // 一帧没有</b>：烘焙帧画 VBO、下一帧落回 CPU 逐柱，两条路径的透明度/顺序本来就
            // 不完全一样，来回切看起来就是闪（作者 2026-11-28 报）。而且立即路径本身更慢，
            // 切过去只会更卡。
            //
            // 现在只在「落后半秒以上」才认栽 —— 那已经是工作线程真卡住（不是跟得慢），
            // 不切就是一张冻结的画面。正常情况下宁可少几帧新鲜度，也要连续。
            if (snapSeq - packSnapSeq[slot] > 30L) {
                bakedStaleFrames++;
                return false;
            }
            upload = packSeq[slot] > packDrawnSeq;
            if (upload) packRenderingSlot = slot;   // 占住这一块，工作线程这期间不会写它
        }
        try {
            boolean diag = !bakeLogged;
            if (diag) drainGl();
            if (upload) {
                long t0 = System.nanoTime();
                java.nio.ByteBuffer buf = packBuf[slot];
                buf.position(0);
                buf.limit(packVerts[slot] * 16);
                bakeVbo.replaceBytes(buf, packVerts[slot] * 16);
                bakedUploadNs = System.nanoTime() - t0;
                bakedUploadTotalNs += bakedUploadNs;
                bakedVertCount = packVerts[slot];
                bakedUploadBytes += (long) packVerts[slot] * 16L;
                packDrawnSeq = packSeq[slot];
                bakedUploadFrames++;
            }
            if (diag) logGl("subData 之后");
            // 背景底（不透明黑）还压在批里，先交出去：沙盘 VBO 画在它上面
            long tPre = System.nanoTime();
            g.flush();
            bakedPreFlushNs = System.nanoTime() - tPre;
            long tDraw = System.nanoTime();
            bakeVbo.draw(null, 1.0F);
            bakedDrawNs = System.nanoTime() - tDraw;
            if (diag) {
                logGl("draw 之后");
                logBakeDiag(slot);
            }
            long tOverlay = System.nanoTime();
            RenderSystem.disableCull();
            RenderSystem.depthMask(false);
            VertexConsumer consumer = Vertices.wrap(g.bufferSource().getBuffer(RenderType.gui()));
            if (blueprint != null && blueprintElapsed >= 0L) {
                drawBlueprint(consumer, blueprint, blueprintElapsed, buildAlpha(handoverMs));
            }
            drawMarker(consumer);
            drawWindowMask(consumer, Math.min(globalAlpha, propFade));
            g.flush();
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            bakedOverlayNs = System.nanoTime() - tOverlay;
            if (diag) {
                bakeLogged = true;
                YardSiteLog.debug("落成烘焙直绘上线：柱子 " + bakedColumnCount + "，顶点 "
                        + bakedVertCount + "，渲染线程上传 " + bakedUploadNs / 1000L + " µs"
                        + "（工作线程 收集 " + bakedCollectNs / 1000L + " / 排序 "
                        + bakedSortNs / 1000L + " / 打包 " + bakedPackNs / 1000L + " µs）");
            }
            bakedFrameActive = true;
            return true;
        } catch (Throwable t) {
            bakeBroken = true;
            stopPackThread();
            YardSiteLog.warn("落成烘焙直绘失败，退回逐帧建模路径：" + t);
            return false;
        } finally {
            if (upload) {
                synchronized (packBufLock) {
                    packRenderingSlot = -1;
                }
            }
        }
    }

    /**
     * 一次性自检（诊断「柱子不显示」用）：把打包结果的屏幕范围、投影/模型视图矩阵的关键项、
     * GL 错误全打出来。定位完之后这段可以整段删掉。
     */
    private void logBakeDiag(int slot) {
        try {
            java.nio.ByteBuffer d = packBuf[slot].duplicate();
            int verts = packVerts[slot];
            int n = Math.min(verts, 4096);
            float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
            boolean nan = false;
            for (int i = 0; i < n; i++) {
                float px = d.getFloat(i * 16);
                float py = d.getFloat(i * 16 + 4);
                if (Float.isNaN(px) || Float.isNaN(py)) { nan = true; continue; }
                minX = Math.min(minX, px); maxX = Math.max(maxX, px);
                minY = Math.min(minY, py); maxY = Math.max(maxY, py);
            }
            org.joml.Matrix4f proj = RenderSystem.getProjectionMatrix();
            org.joml.Matrix4f mv = RenderSystem.getModelViewMatrix();
            YardSiteLog.debug("烘焙自检：画布 " + width + "×" + height
                    + "，顶点 " + verts + "（抽样 " + n + "），屏幕范围 x[" + minX + "," + maxX
                    + "] y[" + minY + "," + maxY + "]" + (nan ? " 含 NaN！" : "")
                    + "；orthoWeight " + orthoWeight + "，eye " + drawEye
                    + "，baseY " + baseY + "，heightScale " + heightScaleNow);
            YardSiteLog.debug("烘焙自检：proj m00=" + proj.m00() + " m11=" + proj.m11()
                    + " m22=" + proj.m22() + " m23=" + proj.m23() + " m32=" + proj.m32()
                    + "；modelview 平移 (" + mv.m30() + "," + mv.m31() + "," + mv.m32() + ")"
                    + "；定容上限 " + (bake != null ? bake.worstVerts : -1));
        } catch (Throwable t) {
            YardSiteLog.debug("烘焙自检失败：" + t);
        }
    }

    /** 排掉之前积累的 GL 错误，让后面每次检查只反映自己那一步。 */
    private static void drainGl() {
        try {
            for (int i = 0; i < 16 && org.lwjgl.opengl.GL11.glGetError() != 0; i++) { /* 清空 */ }
        } catch (Throwable ignored) {
            // 没有 GL 上下文（理论上不会走到）：随便
        }
    }

    private static void logGl(String where) {
        try {
            int err = org.lwjgl.opengl.GL11.glGetError();
            if (err != 0) YardSiteLog.warn("烘焙直绘：" + where + " GL 错误 0x" + Integer.toHexString(err));
        } catch (Throwable ignored) {
            // 同上
        }
    }

    /**
     * 扔掉当前烘焙（<b>不</b>放显存缓冲）：换源时调，下一帧 {@link #bakeEligible} 会按新源重烘。
     *
     * <p>必须先停工作线程 —— 它手里握着这一代 {@code w*} 数组和 {@link Bake} 的引用，
     * 换一套解引用会读到半新半旧的下标。{@code growthSettled} 也要清：新源的每格出生时刻
     * 是另一套，长高动画得重新判「都长完了没有」。
     */
    private void dropBake() {
        stopPackThread();
        bake = null;
        growthSettled = false;
        packPublished = -1;
        // 地物静态表不跟着换源走（它永远按精读那张粗场取数），别在这里清 bakePropsBuilt：
        // 换源重算一遍 collectDetailProps 是白付几十毫秒，换来的还是同一份数据。
    }

    /** 烘焙路径收尾（界面关掉时调）：停工作线程、放掉显存缓冲。 */
    void close() {
        stopPackThread();
        bake = null;
        growthSettled = false;
        if (worldVbo != null) {
            worldVbo.close();
            worldVbo = null;
        }
        worldScratch = null;
        if (bakeVbo != null) {
            bakeVbo.close();
            bakeVbo = null;
        }
    }

    // ── 投影 / 顶点 ─────────────────────────────────────────────────────

    private float depth(float x, float y, float z) {
        return (float) ((x - drawEye.x) * drawLook.x + (y - drawEye.y) * drawLook.y
                + (z - drawEye.z) * drawLook.z);
    }

    /**
     * 世界点 → 屏幕点。开场那一头是正交（精读那帧的映射），镜头推进时两头的结果按进度混合，
     * 所以第一帧就是精读画面，最后一帧是真透视。
     *
     * <p>传进来的 {@code y} 已经是压好的高度（{@link #drawY}），正交侧不再压第二遍。
     *
     * @return false = 这个点在相机背后
     */
    private boolean project(float x, float y, float z, float[] out) {
        double dx = x - drawEye.x;
        double dy = y - drawEye.y;
        double dz = z - drawEye.z;
        double d = dx * drawLook.x + dy * drawLook.y + dz * drawLook.z;
        // 同 packProject：!(d > 0.05) 才挡得住 NaN
        if (!(d > 0.05)) return false;
        double sx = dx * drawRight.x + dy * drawRight.y + dz * drawRight.z;
        double sy = dx * drawUp.x + dy * drawUp.y + dz * drawUp.z;
        // 精读的柱子宽度滑杆只撑横向；透视那一头按同一个倍数撑横向视野，收尾时放回 1，
        // 这样两头在开场那一帧是同一张图，最后又是一张能给真世界用的等比透视。
        float wide = 1.0F + (orthoWidthScale - 1.0F) * orthoWeight;
        float px = (float) ((sx / d * drawProjF / aspect * wide * 0.5 + 0.5) * width);
        float py = (float) ((1.0 - (sy / d * drawProjF * 0.5 + 0.5)) * height);
        if (orthoWeight > 0.0005F) {
            float wx = (x + orthoShiftX - startFocusX) * orthoWidthScale;
            float wz = (z + orthoShiftZ - startFocusZ) * orthoWidthScale;
            float wy = y - baseY;
            float ox = orthoOriginX + orthoPxPerBlock
                    * (orthoRows[0] * wx + orthoRows[1] * wz + orthoRows[2] * wy);
            float oy = orthoOriginY + orthoPxPerBlock
                    * (orthoRows[3] * wx + orthoRows[4] * wz + orthoRows[5] * wy);
            px = Mth.lerp(orthoWeight, px, ox);
            py = Mth.lerp(orthoWeight, py, oy);
        }
        out[0] = px;
        out[1] = py;
        out[2] = (float) d;
        return true;
    }

    /**
     * 这一帧「1 个世界方块高 = 多少屏幕像素」（竖向）。用来判「这面墙薄到看不见」——
     * 竖向是按高度缩放压过的，同一个方块在正交和透视两头的像素高度差很多，
     * 所以每帧按真实投影量一次，不猜常数。
     */
    private float estimatePxPerBlockY() {
        float x = (plan != null ? plan.plotCenterX() : intro.siteX()) + 0.5F;
        float z = (plan != null ? plan.plotCenterZ() : intro.siteZ()) + 0.5F;
        float y = baseY + 2.0F;
        if (!project(x, y, z, qa) || !project(x, y + 8.0F, z, qb)) return 100.0F;
        float px = Math.abs(qa[1] - qb[1]) / 8.0F;
        // 给个下限：0 会让「h*px < 1」永远成立（全都画），那和没做一样
        return px < 0.02F ? 0.02F : px;
    }

    private void quad(VertexConsumer c, float x0, float y0, float z0,
                      float x1, float y1, float z1, float x2, float y2, float z2,
                      float x3, float y3, float z3, int argb) {
        if (!project(x0, y0, z0, qa) || !project(x1, y1, z1, qb)
                || !project(x2, y2, z2, qc) || !project(x3, y3, z3, qd)) return;
        // 热路径：一帧几万个四边形全走这里（柱子顶面、占地面），顶点提交用 FastVertex
        FastVertex.put(c, qa[0], qa[1], 0.0F, argb);
        FastVertex.put(c, qb[0], qb[1], 0.0F, argb);
        FastVertex.put(c, qc[0], qc[1], 0.0F, argb);
        FastVertex.put(c, qd[0], qd[1], 0.0F, argb);
    }

    private void flat(VertexConsumer c, float x0, float x1, float z0, float z1, float y, int argb) {
        quad(c, x0, y, z0, x1, y, z0, x1, y, z1, x0, y, z1, argb);
    }

    /**
     * 柱子的侧面：上段草皮 lip + 下段泥土两段式，和精读 {@code wall()} 同一个配方、
     * 同一套方向光（顶 {@code litTop}、底 {@code litLow} = light × 0.62）。以前是
     * 「顶色单段渐变 + 固定方向光」，和精读的柱子对不上（作者报「动画柱子颜色不一致」）。
     */
    private void terrainWall(VertexConsumer c, float ax, float az, float bx, float bz,
                             float low, float high, int sideTop, int sideBottom, int alpha,
                             float litTop, float litLow) {
        float h = high - low;
        if (h <= 0.001F) return;
        // 屏幕上不到 1 像素的侧壁不画：开场那一两秒屏幕上是细场 83×83≈6900 根柱子，
        // 全量二十多万个顶点，其中绝大多数侧壁只有一两像素高 —— 画了也只是在顶面边缘
        // 糊一条暗边，白白让开场掉到 10 帧/秒（作者反馈「镜头一动到落成这段很卡」）。
        float px = h * wallPxPerBlock;
        if (px < 1.0F) return;
        // 草皮 lip：精读 0.012 模型-z = 9 真实方块，随竖向 morph 缩放
        float lip = Math.min(h, WALL_LIP_BLOCKS * heightScaleNow);
        int lipTop = shade(sideTop, litTop, alpha);
        int lipBottom = shade(sideTop, litTop * 0.90F, alpha);
        int dirtTop = shade(sideTop, litTop * 0.72F, alpha);
        int dirtBottom = shade(sideBottom, litLow, alpha);
        // 墙上不到 9 像素时两段并成一段：这么矮的草皮/泥土分界根本看不出来，
        // 少一半四边形（开场那几帧的大头）
        if (px > 9.0F && h > lip * 2.0F) {
            // 上段草皮、下段泥土/岩石：中间留一条硬色界，侧面不再是单色渐变
            wallQuad(c, ax, az, bx, bz, high - lip, high, lipTop, lipBottom);
            wallQuad(c, ax, az, bx, bz, low, high - lip, dirtTop, dirtBottom);
        } else {
            wallQuad(c, ax, az, bx, bz, low, high, lipTop, dirtBottom);
        }
    }

    /** 一面竖墙（两端同 x/z），上边一个色、下边一个色。 */
    private void wallQuad(VertexConsumer c, float ax, float az, float bx, float bz,
                          float low, float high, int topColor, int bottomColor) {
        if (!project(ax, high, az, qa) || !project(bx, high, bz, qb)
                || !project(bx, low, bz, qc) || !project(ax, low, az, qd)) return;
        FastVertex.put(c, qa[0], qa[1], 0.0F, topColor);
        FastVertex.put(c, qb[0], qb[1], 0.0F, topColor);
        FastVertex.put(c, qc[0], qc[1], 0.0F, bottomColor);
        FastVertex.put(c, qd[0], qd[1], 0.0F, bottomColor);
    }

    /** 地物的侧面：单段渐变（精读 box() 的侧面就是单色，没有草皮/泥土两段）。 */
    private void propWall(VertexConsumer c, float ax, float az, float bx, float bz,
                          float low, float high, int rgb, int alpha, float litTop, float litLow) {
        if (!project(ax, high, az, qa) || !project(bx, high, bz, qb)
                || !project(bx, low, bz, qc) || !project(ax, low, az, qd)) return;
        int top = shade(rgb, litTop, alpha);
        int bottom = shade(rgb, litLow, alpha);
        FastVertex.put(c, qa[0], qa[1], 0.0F, top);
        FastVertex.put(c, qb[0], qb[1], 0.0F, top);
        FastVertex.put(c, qc[0], qc[1], 0.0F, bottom);
        FastVertex.put(c, qd[0], qd[1], 0.0F, bottom);
    }

    // ── 线：屏幕空间、像素常数宽 ─────────────────────────────────────────

    /**
     * 一条世界坐标的直线，画成<b>屏幕上固定像素宽</b>的一条。
     *
     * <p>做法：两端投影到屏幕，取屏幕方向的法线，按半个线宽往两侧各偏一点做成一个窄四边形。
     * 好处是远近一样粗、永远抗锯齿得过（不会被栅格化成一串断点），也不像世界坐标薄片那样
     * 推进到门口时突然变粗。
     *
     * <p>端点在相机背后时按近平面裁一刀（不裁的话投出来的坐标会翻到屏幕另一侧，
     * 出现一条横穿画面的怪线）。
     */
    private void line(VertexConsumer c, float x1, float y1, float z1, float x2, float y2, float z2,
                      int argb, float widthPx) {
        line(c, x1, y1, z1, x2, y2, z2, argb, widthPx, lineGlow);
    }

    private void line(VertexConsumer c, float x1, float y1, float z1, float x2, float y2, float z2,
                      int argb, float widthPx, boolean glow) {
        float ax = x1;
        float ay = y1;
        float az = z1;
        float bx = x2;
        float by = y2;
        float bz = z2;
        double d1 = depth(ax, ay, az);
        double d2 = depth(bx, by, bz);
        if (d1 <= NEAR_PLANE && d2 <= NEAR_PLANE) return;
        if (d1 <= NEAR_PLANE) {
            float t = (float) ((NEAR_PLANE - d1) / (d2 - d1));
            ax += (bx - ax) * t;
            ay += (by - ay) * t;
            az += (bz - az) * t;
        } else if (d2 <= NEAR_PLANE) {
            float t = (float) ((NEAR_PLANE - d2) / (d1 - d2));
            bx += (ax - bx) * t;
            by += (ay - by) * t;
            bz += (az - bz) * t;
        }
        if (!project(ax, ay, az, la) || !project(bx, by, bz, lb)) return;
        float sx1 = la[0];
        float sy1 = la[1];
        float sx2 = lb[0];
        float sy2 = lb[1];
        float dx = sx2 - sx1;
        float dy = sy2 - sy1;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        float half = Math.max(0.35F, widthPx * 0.5F);
        // 整条线在屏幕外就不提交（一栋楼几千条线，先按屏幕框筛一遍）
        if (Math.max(sx1, sx2) + half * GLOW_SCALE < 0 || Math.min(sx1, sx2) - half * GLOW_SCALE > width
                || Math.max(sy1, sy2) + half * GLOW_SCALE < 0
                || Math.min(sy1, sy2) - half * GLOW_SCALE > height) {
            return;
        }
        if (len < 0.0001F) return;      // 退化成一个点：没有方向，跳过（正好在相机上）
        float nx = -dy / len;
        float ny = dx / len;
        int rgb = argb & 0xFFFFFF;
        int alpha = argb >>> 24;
        if (glow) {
            // 很淡的一层同色晕：细线在深色地形上也看得清，边缘看起来是"软"的而不是锯齿
            int glowAlpha = alpha * 16 / 100;
            if (glowAlpha > 0) {
                emitLineQuad(c, sx1, sy1, sx2, sy2, nx, ny, half * GLOW_SCALE, (glowAlpha << 24) | rgb);
            }
        }
        emitLineQuad(c, sx1, sy1, sx2, sy2, nx, ny, half, argb);
    }

    private static void emitLineQuad(VertexConsumer c, float x1, float y1, float x2, float y2,
                                     float nx, float ny, float half, int argb) {
        float ox = nx * half;
        float oy = ny * half;
        FastVertex.put(c, x1 + ox, y1 + oy, 0.0F, argb);
        FastVertex.put(c, x2 + ox, y2 + oy, 0.0F, argb);
        FastVertex.put(c, x2 - ox, y2 - oy, 0.0F, argb);
        FastVertex.put(c, x1 - ox, y1 - oy, 0.0F, argb);
    }

    /** 线宽（界面像素）：配置里那一项，夹在 0.5～4（太细看不见、太粗就糊成一片）。 */
    private float lineWidthPx() {
        return Mth.clamp(lineWidth, 0.5F, 4.0F);
    }

    private static int mix(int from, int to, float t) {
        int r = (int) Mth.lerp(t, (float) ((from >> 16) & 255), (float) ((to >> 16) & 255));
        int g = (int) Mth.lerp(t, (float) ((from >> 8) & 255), (float) ((to >> 8) & 255));
        int b = (int) Mth.lerp(t, (float) (from & 255), (float) (to & 255));
        return (r << 16) | (g << 8) | b;
    }

    private static int shade(int rgb, float factor, int alpha) {
        int rr = Mth.clamp((int) (((rgb >> 16) & 255) * factor), 0, 255);
        int gg = Mth.clamp((int) (((rgb >> 8) & 255) * factor), 0, 255);
        int bb = Mth.clamp((int) ((rgb & 255) * factor), 0, 255);
        return (rr << 16) | (gg << 8) | bb | (Mth.clamp(alpha, 0, 255) << 24);
    }

    private static float smooth(float t) {
        return t * t * (3.0F - 2.0F * t);
    }

    /** 比 smoothstep 两头都更缓（五次）：柱子开始化和淡完那两头都不突然。 */
    private static float soften(float t) {
        return t * t * t * (t * (t * 6.0F - 15.0F) + 10.0F);
    }
}
