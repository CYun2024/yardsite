package dev.yard.site.view;

/**
 * <b>块加载的显形调度</b>——整个类里只有「同帧一起淡入」，没有任何相位 / 圈 / 逐柱概念。
 *
 * <p>规则：<b>同一帧首次进几何的柱子共用一个显形时刻</b>（= 这一帧的时钟），
 * 整块一起淡入。块之间由「完整性门控」隔开（凑齐 16×16 才烘），所以视觉单位就是块，
 * 与「柱子到得多早」无关。
 *
 * <p>与 {@link RevealColumnPlanner} 完全独立：两者没有任何共享状态、没有运行期切换、
 * 也不会互相「借用」参数。渲染器每帧只用其中一个。
 */
public final class RevealBlockPlanner {

    private float fadeMs = 250.0F;
    private float fadeMsDetail = 150.0F;
    /** 本帧新内容的显形时刻；&lt;0 = 本帧还没有内容进来。 */
    private float bornSec = -1.0F;

    public void configure(float fadeMs, float fadeMsDetail) {
        this.fadeMs = fadeMs;
        this.fadeMsDetail = fadeMsDetail;
    }

    /** 每帧开头调一次：这一帧进几何的块，显形时刻统一取现在。 */
    public void beginFrame(float now) {
        bornSec = now;
    }

    /** 一根柱子第一次进几何时的显形时刻（秒）：同帧同刻。 */
    public float bornFor(int column, float now) {
        return bornSec > 0.0F ? bornSec : now;
    }

    /** 整块的淡入时长（秒）。 */
    public float fadeSec(int per, boolean instant) {
        if (instant) return 0.001F;
        return (per == 1 ? fadeMsDetail : fadeMs) / 1000.0F;
    }

    public void reset() {
        bornSec = -1.0F;
    }
}
