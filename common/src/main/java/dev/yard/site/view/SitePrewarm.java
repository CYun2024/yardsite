package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 首开预热：沙盘第一次打开总要多花一秒左右，之后再开就流畅 —— 那一秒是「冷启动」
 * 的固定成本，不是哪一步算法慢：几百个类第一次加载、热点方法第一次全靠解释执行
 * （噪声密度求值这类热点要跑几千次 JIT 才肯编译）、TerraBlender 区域表/群系 R 树/
 * 噪声基础设施第一次建。这些成本只在 JVM 生命周期里出现一次，所以
 * <b>提前到玩家还在建世界界面打字的时候</b>，在后台用一张迷你图把它们全部跑掉：
 *
 * <ul>
 *   <li>{@code CreateWorldScreen.init} 就 {@link #kick}（见 CreateWorldScreenMixin）——
 *       从界面出现到玩家点「创建新的世界」通常有好几秒，足够预热跑完；</li>
 *   <li>迷你图走和真沙盘<b>完全相同的代码路径</b>（{@link SiteMapSampler} 构造 + 采样 +
 *       结构扫描，只是柱子数压到二十根、线程两条、优先级最低），所以真沙盘打开时
 *       类已加载、方法已编译、静态表已建好；</li>
 *   <li>玩家手快点进沙盘也不怕：预热是 MIN 优先级，真采样（NORM-2）随时把它压下去，
 *       两边跑的还是同一批方法，JIT 的编译档案互相通用，抢的那点 CPU 不白花。</li>
 * </ul>
 *
 * <p>一次 JVM 只预热一次（{@link #STARTED}）：退出世界再来建第二个世界时类本来就是热的。
 */
public final class SitePrewarm {

    /** 预热图的柱子档位：20×20=400 个高度点，对跑热 JIT 足够（一次高度探针内部就是上百次密度求值）。 */
    private static final int WARMUP_COLUMNS = 20;
    /** 预热图的半径：只影响 step 换算和结构扫描窗，给个常规小值即可。 */
    private static final int WARMUP_RADIUS = 256;
    /** 预热采样线程数：目的在跑热代码不在吞吐，两条足够，多了反而抢核。 */
    private static final int WARMUP_THREADS = 2;

    private static final AtomicBoolean STARTED = new AtomicBoolean();

    private SitePrewarm() {}

    /** 在建世界界面（CreateWorldScreen.init）调；一次 JVM 只生效一次，其余调用直接返回。 */
    public static void kick(WorldCreationContext context) {
        if (context == null) return;
        if (!STARTED.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> run(context), "yardsite-prewarm");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    private static void run(WorldCreationContext context) {
        long started = System.currentTimeMillis();
        try {
            // 村庄模板和落成外观本来就要后台解析，顺路提前（幂等，真沙盘那边再调只是空转）
            SiteVillageTemplates.prewarm();
            dev.yard.site.structure.SurfaceLooks.prewarm();

            try (SiteMapSampler sampler = new SiteMapSampler(context, WARMUP_RADIUS,
                    WARMUP_COLUMNS, Thread.MIN_PRIORITY, WARMUP_THREADS)) {
                sampler.build(() -> false);
                // 结构扫描把 createForNormal/possibleBiomes（含 TerraBlender 群系表）跑热，
                // 顺便预热扫描器自己的类；迷你图上这是一眨眼的活
                sampler.scanStructures(() -> false);
                // 高度查询的固定开销/每格成本拆解：定位「1.20.1 慢 3.9 倍」在哪一层
                sampler.debugHeightCostBreakdown();
            }
            YardSiteLog.debug("首开预热完成：" + (System.currentTimeMillis() - started) + " ms");
        } catch (Throwable t) {
            // 预热是锦上添花，任何失败都别影响正常开图
            YardSiteLog.debug("首开预热失败（不影响正常流程）：" + t);
        }
    }
}
