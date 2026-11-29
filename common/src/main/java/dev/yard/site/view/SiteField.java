package dev.yard.site.view;

import java.util.List;

/**
 * 一张「能画成三维沙盘」的地形字段：大沙盘（一格 = 约 15.6 方块）和区块精读
 * （一格 = 1 区块 = 16 方块）都实现这个接口，渲染器只认接口，两种视图共用同一套
 * 柱子、渐入和点选逻辑。
 *
 * <p>格子分两层：<b>细格</b>是有颜色/群系的最小单位，<b>柱子</b>是画出来的一格
 * （大沙盘一根柱子盖 2×2 个细格，精读一格就是一根柱子）。接口里带 {@code Cell} 的方法
 * 用细格坐标，其余用柱子坐标。
 */
interface SiteField {

    /** 每边的柱子数。 */
    int columns();

    /** 一根柱子盖住几个细格（每边）。 */
    int perColumn();

    /** 每边的细格数（模型坐标换算的分母是 {@code fine() - 1}）。 */
    int fine();

    /** 一个细格代表多少方块。 */
    double step();

    /** 图中心的方块坐标。 */
    int centerX();

    int centerZ();

    int seaLevel();

    int minY();

    int maxY();

    /**
     * 这根柱子现在代表哪一块地（身份键）。精读的窗口中心会随拖动挪，同一根柱子对应的区块
     * 会变，渲染器靠这个键判断「柱子缓存（边、颜色、地表 y）」还能不能用。
     */
    long columnKey(int ci, int cj);

    /** 这根柱子算完了吗（颜色、地表高度都已经写好才能画）。 */
    boolean ready(int ci, int cj);

    /**
     * 这根柱子第一次被画面看见的时间（渐入动画的起点，<b>微秒</b>）。
     * 由字段自己记账：中心随拖动移动时，同一格不会因为换窗口而重新淡入；
     * 重新进入窗口的格子（拖动新露出的边）由字段把 born 清零，下一帧重新淡入（30 号文档）。
     *
     * <p>微秒而不是毫秒：同帧批发的新柱子在字段内按「中心向外」顺序做逐柱错峰
     * （{@link #REVEAL_STAGGER_US}），错峰步长小于 1 毫秒 —— 见 30 号文档问题一。
     */
    long drawnAt(int ci, int cj, long now);

    /**
     * 同帧新柱淡入起点的逐柱错峰步长（微秒）：{@code drawnAt} 给同帧第一次被画的柱子
     * 按调用顺序（渲染器是中心向外）依次推迟 born，把「prepare 预算/缓存命中」批发出来的
     * 同帧 born 摊开成连续逐柱波 —— GPU 按 born 逐柱算淡入/生长，零额外开销。
     * {@code 0} = 关（退回批发 born，观感是一块一块出）。
     */
    long REVEAL_STAGGER_US = Math.max(0L, Long.getLong("yardsite.reveal.stagger.us", 60L));

    /**
     * 逐柱错峰的小状态机：同一帧内每根新柱的序号递增，换帧归零。
     * 各字段实现持有一份（渲染线程专用，不需要并发）。
     */
    final class RevealStagger {
        private long nowMs = Long.MIN_VALUE;
        private int seq;

        /** 本帧第 seq 根新柱的出生时刻（微秒）：帧基准 + 序号 × {@link #REVEAL_STAGGER_US}。 */
        public long born(long frameNowMs) {
            if (frameNowMs != nowMs) {
                nowMs = frameNowMs;
                seq = 0;
            }
            return frameNowMs * 1000L + (long) seq++ * REVEAL_STAGGER_US;
        }
    }

    /**
     * 细格颜色 0xRRGGBB（含山体阴影）。<b>画的时候现算</b>：底色调 {@link BiomePalette#colorFor}
     * 按当前配色（编辑模式可以改群系颜色）解析，所以改完色不用重采样，渲染器只要重算那几种柱子。
     */
    int colorAtCell(int cellX, int cellY);

    /** 细格在 {@link #biomes()} 里的下标。 */
    int biomeIndexAtCell(int cellX, int cellY);

    /** 细格所属柱子的地表 y。 */
    int surfaceAtCell(int cellX, int cellY);

    List<BiomeInfo> biomes();

    /** 进度条：已经算完多少 / 总共多少。 */
    int progress();

    int progressTotal();

    /** 全部采样完成了吗。 */
    boolean full();

    /** 日志/标题里叫什么（大沙盘、区块精读）。 */
    String label();

    /**
     * 这张视图是「精读」吗（一格一个区块、地物按真实比例摆）。
     *
     * <p>为什么不用 {@link #perColumn()}{@code == 1} 判断：大沙盘一根柱子盖 2×2 细格
     * （{@code perColumn() == 2}），而它现在是<b>圆形窗口</b>了 —— 尺寸、地物、村庄都要按
     * 「概览图标」那一套算。两件事本来就无关，硬绑在一起以后再加视图就会互相牵扯。
     */
    default boolean detailView() {
        return perColumn() == 1;
    }

    /**
     * 拖动：把窗口中心推 {@code dColX}/{@code dColZ} 个<b>柱子格</b>（小数 = 连续滑动）。
     *
     * <p>两种视图都是「窗口跟着手走」：精读一格 = 一个区块，大沙盘一格 = 一根柱子
     * （约 31 方块）。渲染器负责把屏幕位移换算成格位移
     * （{@code SiteTerrainRenderer#dragToCells}），这里只管改中心。
     *
     * <p>默认不动：不支持拖中心的实现（落成动画里的固定视图）什么都不做。
     */
    default void moveCenterByColumn(double dColX, double dColZ) {
    }

    /** 复位/切图时的默认缩放（精读窗口方块数少得多，默认要小，否则一屏装不下）。 */
    float defaultZoom();

    /**
     * 这张图当前要不要画底面板：精读是圆形窗口，方板子的四个角会戳在圆外面，所以不画。
     */
    boolean showsFloor();

    /**
     * 窗口中心的<b>连续</b>偏移（模型空间，地面 [-1,1]²）：精读把中心挪在两个区块之间时，
     * 整块地形按这个量平移，而不是"攒满一格弹一下"。大沙盘中心固定，返回 0。
     */
    float originShiftX();

    float originShiftY();

    /**
     * {@link #consumeWindowShiftX()} 的「整体重排」标记：窗口不是平移过去、而是换了内容
     * （跳很远、进出精读），渲染器那份柱子缓存只能全部作废重算。
     */
    int WINDOW_REBUILT = Integer.MIN_VALUE;

    /**
     * 自上次询问以来，窗口中心整体平移了几格（拖动时 ±1、±2），<b>取走即清零</b>。
     *
     * <p>为什么要这个：拖动时窗口里的格子是「搬」过去的（{@code ChunkSitePlanner#syncWindowShift}），
     * 数据跟着格子换了列，但内容只是平移 —— 渲染器的柱子缓存（颜色、地表 y、四边、侧壁色）
     * 按同样方向搬一遍就还能用。不搬就只能整窗重算：分摊预算下正好表现成
     * 「拖一格，画面从上往下刷一遍」。
     *
     * <p>返回 {@link #WINDOW_REBUILT} = 这一帧窗口是整体重排的，缓存全作废。
     */
    default int consumeWindowShiftX() {
        return 0;
    }

    default int consumeWindowShiftY() {
        return 0;
    }

    /**
     * 这一格的边缘渐隐系数（0 = 透明，1 = 不透明）。<b>只有落成动画</b>
     * （{@code SiteRevealWorldRenderer}）用它做圆形收边；大沙盘/精读两张地图视图
     * 恒返回 1 —— 几何不按圆切割，圆形视野由屏幕空间遮罩负责（30 号文档 §9）。
     */
    float edgeFade(int ci, int cj);

    /**
     * 窗口 0 号槽位（左上角柱）的<b>世界柱坐标</b>（x/z 两个轴）。
     *
     * <p>槽位 (ci,cj) 是随窗口漂移的相对坐标；世界坐标才是稳定的锚。tile 化的几何缓存
     * （{@code SiteTileCache}）用它把「世界柱 → tile 键」算出来：窗口搬动只改变槽位
     * 到世界的映射，tile 键不变 —— 已烘的 tile 因此不用重烘。
     *
     * <p>大沙盘：窗口左上角柱 = {@code originColX/Z}。精读：一格 = 一个区块，
     * 0 号槽位 = {@code originChunkX - radius}。
     */
    int originColumnX();

    int originColumnZ();

    /**
     * 这张图自定义的竖向比例：多少格世界高度铺满 {@link SiteTerrainRenderer#RELIEF}
     * （<b>柱宽倍数 = 1 时</b>的值；柱子被拉粗时渲染器会自己按 1:1 折算）。{@code <= 1} = 没有自定义，
     * 用固定的 {@link SiteTerrainRenderer#VERTICAL_BLOCKS}（300）。
     *
     * <p>只有「史诗地形下的大沙盘」会给一个自定义值：它的水平跨度是 ±8000，一个格子代表两三百格
     * 方块，竖向必须按<b>同样的方块长度</b>换算（1 格高 = 1 格宽），才是真实比例 —— 见
     * {@code site.epicRelief}。精读（一格 16 方块）本来就在 1:1 附近，用固定 300。
     */
    float reliefSpan();

    /** 把竖向比例朝 {@code target} 挪一小步（每帧一次，涨快降慢）。 */
    void easeReliefSpan(float target);
}
