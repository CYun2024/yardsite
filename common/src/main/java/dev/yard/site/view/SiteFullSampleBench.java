package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import net.minecraft.client.gui.screens.worldselection.WorldCreationContext;

/**
 * 诊断：把大沙盘整片覆盖区按「一格 = 一个区块」全采一遍，估「预采整层精读」的成本。
 *
 * <h2>开关</h2>
 * {@code -Dyardsite.bench.chunks=256}（值是每边区块数）。不开的时候这个类一行都不跑，
 * 也不建任何线程 —— 正常玩不受影响。
 *
 * <h2>测的是什么</h2>
 * 大沙盘（{@link SiteMapSampler}）是 128×128 根柱子、每根约盖 31 格，整片约 256×256 区块；
 * 这里就在<b>同一片区域</b>上按区块粒度全采（256×256 = 65536 个点），而且和它<b>并行</b>跑，
 * 于是日志里的数字就是「两者同时开工」时的真实墙钟，不是各自独跑的理想值。
 *
 * <p>采样走的是 {@link ChunkSitePlanner#benchRect}，和精读平时补窗格用的是同一个 {@code sample}：
 * 群系 + 区块中心列地表（水域免高度采样），所以这个耗时可以直接当预采的预算。
 */
final class SiteFullSampleBench {

    private SiteFullSampleBench() {
    }

    /**
     * 每边区块数；{@code <= 0} 表示不开。
     *
     * <p>两个入口都认：JVM 参数 {@code -Dyardsite.bench.chunks=256}，或者环境变量
     * {@code YARDSITE_BENCH_CHUNKS=256}（有些启动器把 JVM 参数塞在不好改的地方，用环境变量更省事）。
     */
    static int side() {
        int side = Integer.getInteger("yardsite.bench.chunks", 0);
        if (side <= 0) {
            String env = System.getenv("YARDSITE_BENCH_CHUNKS");
            if (env != null && !env.isBlank()) {
                side = parse(env);
            }
        }
        if (side <= 0) {
            // 启动器把 -D 写进了「游戏参数」而不是「JVM 参数」的情况：那时候它只出现在命令行里，
            // 系统属性拿不到。这里从命令行兜一层，省得为这种小事折腾半天。
            side = parseAfter(System.getProperty("sun.java.command", ""), "-Dyardsite.bench.chunks=");
        }
        return Math.max(0, side);
    }

    private static int parse(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static int parseAfter(String text, String marker) {
        int at = text.indexOf(marker);
        if (at < 0) return 0;
        int from = at + marker.length();
        int to = from;
        while (to < text.length() && (Character.isDigit(text.charAt(to)) || text.charAt(to) == '-')) {
            to++;
        }
        return to > from ? parse(text.substring(from, to)) : 0;
    }

    /** 日志用：把开关状态说清楚，免得「以为开了其实没开」。 */
    static String describe() {
        int side = side();
        if (side <= 0) {
            return "全采诊断：关闭（要开就加 -Dyardsite.bench.chunks=256 或环境变量 YARDSITE_BENCH_CHUNKS=256）";
        }
        return "全采诊断：开启，每边 " + side + " 区块（" + (side * side) + " 点，与大沙盘并行）";
    }

    static boolean enabled() {
        return side() > 0;
    }

    /**
     * 起一条后台线程跑全采。
     *
     * @param epochMillis 大沙盘开始采样时的 {@code currentTimeMillis}，用来算「距开始多久」
     * @return 线程本身；调用方 join 一下就拿到两者合计的收尾时刻
     */
    static Thread start(WorldCreationContext context, int blockX, int blockZ, long epochMillis) {
        int side = side();
        Thread thread = new Thread(() -> {
            long t0 = System.currentTimeMillis();
            YardSiteLog.debug("全采诊断：开工（每边 " + side + " 区块，" + (side * side) + " 点）");
            try (ChunkSitePlanner planner = new ChunkSitePlanner(context, blockX, blockZ)) {
                long built = System.currentTimeMillis();
                long ms = planner.benchRect(side, () -> true);
                YardSiteLog.debug("全采诊断：建 RandomState " + (built - t0) + " ms；区块 "
                        + side + "×" + side + " 全采（与大沙盘并行）" + ms + " ms，"
                        + "距大沙盘开始 " + (System.currentTimeMillis() - epochMillis) + " ms");
            } catch (Throwable t) {
                YardSiteLog.warn("全采诊断失败：" + t);
            }
        }, "yard-site-bench");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 2);
        thread.start();
        return thread;
    }
}
