package dev.yard.site.view;

/**
 * 沙盘界面的帧时间分解（诊断用，全静态、无分配）。
 *
 * <p>为什么要拆：diag 里的「帧数/秒」只能说明「一帧平均多少毫秒」，说明不了这些毫秒花在哪 ——
 * 沙盘自己的 CPU 是 0 ms、GPU 只有 0.1 ms，可帧率还是 40 上下。所以这里分别记：
 * <ul>
 *   <li>{@link #intervalNs}：与上一帧的间隔（真实帧时间，包含 Minecraft 主循环里我们之外的一切）；</li>
 *   <li>{@link #screenNs}：整个 {@code YardSiteScreen.render} 的耗时；</li>
 *   <li>{@link #mapNs}：其中沙盘那一层（{@code drawMap}）的耗时。</li>
 * </ul>
 * 三者一比就知道该优化谁：间隔远大于 screen → 时间不在我们这里；
 * screen 远大于 map → 时间在按钮/文字/侧边栏。
 */
final class SiteFrameStats {

    private SiteFrameStats() {}

    static long lastFrameNs;
    static long intervalNs;
    static long screenNs;
    static long mapNs;
    /** 每帧在主线程建地物/村庄面片的时间（{@code pumpMeshes/pump}）。 */
    static long pumpNs;

    static void beginFrame(long now) {
        if (lastFrameNs != 0L) intervalNs = now - lastFrameNs;
        lastFrameNs = now;
    }

    static void endFrame(long ns) {
        screenNs = ns;
    }

    static String ms(long ns) {
        return ns <= 0L ? "?" : String.format(java.util.Locale.ROOT, "%.1f", ns / 1.0E6);
    }
}
