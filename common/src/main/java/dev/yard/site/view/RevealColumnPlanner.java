package dev.yard.site.view;

/**
 * <b>逐柱加载的显形调度</b>——整个类里只有「列」和「相位」，没有任何 tile / 块 / 批次的概念。
 *
 * <p>规则只有两条：
 *
 * <pre>
 *   前沿相位 frontPhase  ← <b>只增不减</b>，最多每秒推进 1/sweep
 *   一圈的时刻 born      = now − frontPhase×sweep + 相位×sweep
 *                        = now + (相位 − frontPhase) × sweep   （小于 now 压到 now+20ms）
 * </pre>
 *
 * <p><b>第一条是硬约束：前沿永不回退。</b>回退看起来只是「重新扫一遍」，但它同时会把
 * {@code epoch = now − front×sweep} 往后挪 —— 时间轴整体平移，<b>已经排好、还没显形的
 * 外侧内容就被后到的内侧内容超过了</b>：外面先亮、里面后补，正是这条通道造成的。
 * 换图 / 整窗重建这类「内容整体换掉」的情况由渲染器显式 {@link #reset()} 开新的一轮，
 * 不需要也不允许靠回退来实现。
 *
 * <p>第二条：迟到即现在。内容到达时前沿已经扫过去了（born 算出来是过去）→ 直接按
 * {@code now + 一帧} 显形。拖动时新露出来的那条边、补采到的零星列都走这条路，
 * 所以拖动期间永远是「一根根立刻淡入」，不会被排到 1~2 秒之后。
 *
 * <p>前沿的「上限」是最靠内的那一圈<b>还没显形</b>的列 —— 包括还没采到数据的列，
 * 这样外侧内容不会抢在内侧数据到货前先亮。两种列不参与结算：
 *
 * <ul>
 *   <li>{@code renderable[c] == false}：所在 tile 被圆形粗剔除，永远不会烘。让它们参与
 *       就会把前沿永久钉在外圈（实机日志静止时恒定的「圈 72/96」）；</li>
 *   <li>低于 {@code exemptBelow} 的圈：卡住超过 {@link #STALL_SEC} 仍没数据 → 判定为
 *       永远不会有数据（地图边界外 / 采样失败），抬高上限放前沿过去。这条是<b>粘性</b>的，
 *       以前只改当帧局部变量，下一帧又按全量算回去，前沿会反复被拽回同一圈。</li>
 * </ul>
 *
 * <p>没有「批」、没有「起点」、没有「本轮扫完再开一轮」：前沿是一条连续的轴，内容来多少
 * 就往前推多少，永远不会出现「两块内容各自一个时间轴」。
 */
public final class RevealColumnPlanner {

    /** 领到时刻到真正淡入之间的最小提前量（秒）：一帧左右，保证「不会烘进来就满亮」。 */
    private static final float LEAD_SEC = 0.02F;
    /** 前沿卡住这么久 → 认定卡住它的那些列永远不会有数据，抬高上限放它过去。 */
    private static final float STALL_SEC = 1.0F;
    /** 豁免的余量：抬到卡住那一圈之外一点点，避免同一圈下一帧又卡住（反复触发）。 */
    private static final float EXEMPT_EPS = 1.0E-3F;

    private float sweepSec = 2.4F;
    private float fadeMs = 180.0F;
    private float fadeMsDetail = 150.0F;

    /** 相位前沿（0..1）；&lt;0 = 现在没有待显形的内容。 */
    private float frontPhase = -1.0F;
    /** 使 born = epoch + 相位×sweep 的那条时间轴的原点；只在前沿前进/卡住时随 now 平移。 */
    private float epochSec = -1.0F;
    private float lastNowSec = -1.0F;
    /** 前沿上次「真的往前走了」的时刻：用来判断它是不是被永久没数据的列卡死了。 */
    private float lastAdvanceSec = -1.0F;
    /** 免疫圈：相位低于它的列不再参与「卡前沿」（判定为永远不会有数据的列）。粘性。 */
    private float exemptBelow = 0.0F;
    /** 上一帧的列数：换了列数 = 相位表换了一套语义，状态整体作废。 */
    private int lastColumns = -1;

    private float[] phase = new float[0];
    private float[] reveal = new float[0];
    private float[] tops = new float[0];
    private boolean[] renderable = null;

    // scan 的结果（避免为一个三返回值的方法再开一个对象）
    private float scanGap;
    private float scanReady;
    private boolean scanAny;

    public void configure(float sweep, float fadeMs, float fadeMsDetail) {
        this.sweepSec = Math.max(0.2F, sweep);
        this.fadeMs = fadeMs;
        this.fadeMsDetail = fadeMsDetail;
    }

    /**
     * 每帧开头调一次：把前沿朝「最靠内的未显形圈」推进（只增不减）。
     *
     * @param renderable 每列「会不会进几何」；null = 全部参与（单元测试 / 旧调用）。
     * @return 当前前沿相位（0..1）；-1 = 没有待显形的内容
     */
    public float beginFrame(float now, int columns, float[] phase, float[] reveal, float[] tops,
                            boolean[] renderable) {
        if (columns != lastColumns) {
            // 列数变了：colPhase 整表换语义（相位 = 到窗口中心的距离），旧前沿没有意义
            lastColumns = columns;
            reset();
        }
        this.phase = phase;
        this.reveal = reveal;
        this.tops = tops;
        this.renderable = renderable;
        int n = Math.min(columns * columns,
                Math.min(phase.length, Math.min(reveal.length, tops.length)));
        scan(n, exemptBelow);
        // 停滞保险：卡住太久就豁免「卡住前沿的那一圈」，这一帧重新统计。
        // 条件里的 minGap < minReady 是「卡住它的列<b>没数据</b>」—— 如果它是就绪的，
        // 那就不是死角，而是几何还没烘到，前沿本来就该等（等烘完自然往前走）。
        if (frontPhase >= 0.0F && lastAdvanceSec >= 0.0F
                && now - lastAdvanceSec > STALL_SEC
                && scanAny && scanGap < 1.0F && scanGap < scanReady) {
            exemptBelow = Math.max(exemptBelow, scanGap + EXEMPT_EPS);
            scan(n, exemptBelow);
        }
        if (!scanAny) {
            // 一根待显形的都没有：前沿归位，下一批内容来了就从它自己的最内圈重新起扫
            frontPhase = -1.0F;
            epochSec = -1.0F;
            lastNowSec = now;
            return -1.0F;
        }
        float prevFront = frontPhase;
        if (frontPhase < 0.0F) {
            // 新的一轮：从最靠内的未显形圈起步
            frontPhase = scanGap;
        } else {
            // 追，但每帧最多推进 dt/sweep。**不回退**：比前沿更靠内的迟到内容不拽轴，
            // 它们落在前沿之后 → bornFor 压到现在 → 立刻淡入（迟到即现在）。
            float dt = lastNowSec < 0.0F ? 0.0F : Math.max(0.0F, now - lastNowSec);
            frontPhase = Math.max(frontPhase, Math.min(scanGap, frontPhase + dt / sweepSec));
        }
        // 让「frontPhase 这一圈」正好对应 now：born = now + (相位 − 前沿) × sweep。
        // 前沿只增 → 卡住时这条轴跟着 now 平移（等数据），前进时它不动（一条固定的时钟）。
        epochSec = now - frontPhase * sweepSec;
        lastNowSec = now;
        if (prevFront < 0.0F || frontPhase > prevFront + 1.0E-4F) lastAdvanceSec = now;
        return frontPhase;
    }

    /**
     * 统计「还没显形、且会进几何、且不低于免疫圈」的列里，最靠内的相位（含没数据的列），
     * 以及其中最靠内的<b>已就绪</b>列。
     */
    private void scan(int n, float floor) {
        float gap = 1.0F;
        float ready = 1.0F;
        boolean any = false;
        boolean[] ok = renderable;
        int okLen = ok == null ? 0 : ok.length;
        for (int c = 0; c < n; c++) {
            if (reveal[c] != 0.0F) continue;
            // 剔除区 / 免疫圈不参与：它们永远不会有几何，参与就会把前沿钉死
            if (ok != null && c < okLen && !ok[c]) continue;
            float ph = phase[c];
            if (ph < floor) continue;
            any = true;
            if (ph < gap) gap = ph;
            if (tops[c] >= 0.0F && ph < ready) ready = ph;
        }
        scanGap = gap;
        scanReady = ready;
        scanAny = any;
    }

    /** 一根柱子第一次进几何时的显形时刻（秒）。永远 ≥ now + 一帧，不会烘进来就满亮。 */
    public float bornFor(int column, float now) {
        float earliest = now + LEAD_SEC;
        if (epochSec < 0.0F || column < 0 || column >= phase.length) return earliest;
        float born = epochSec + phase[column] * sweepSec;
        // 比前沿靠内（已经被扫过 / 迟到）：现在就开始；靠外：等前沿走到。绝不回填到过去。
        return born < earliest ? earliest : born;
    }

    /** 单根柱子的淡入时长（秒）。 */
    public float fadeSec(int per, boolean instant) {
        if (instant) return 0.001F;
        return (per == 1 ? fadeMsDetail : fadeMs) / 1000.0F;
    }

    /** 诊断：当前前沿对应的圈号（-1 = 没有在扫）。 */
    public int frontLayer(int layers) {
        if (frontPhase < 0.0F) return -1;
        int L = (int) (frontPhase * layers);
        return L >= layers ? layers - 1 : L;
    }

    public void reset() {
        frontPhase = -1.0F;
        epochSec = -1.0F;
        lastNowSec = -1.0F;
        lastAdvanceSec = -1.0F;
        // 换了内容 = 之前判定「永远没数据」的圈不再作数，重新判一次
        exemptBelow = 0.0F;
    }
}
