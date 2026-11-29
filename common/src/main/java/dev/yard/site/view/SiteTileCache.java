package dev.yard.site.view;

import dev.yard.site.platform.SiteVbo;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;

/**
 * <b>世界锚定的 tile 几何缓存</b>：把沙盘几何按固定大小的 tile（若干根柱子见方）分块，
 * 每块一份独立 VBO。这是「冻结 + 补丁块」那套机制的替代品（2026-11-28 重构）。
 *
 * <h2>为什么按世界坐标分块</h2>
 * 旧方案的主几何是「上次整窗重建那一刻的窗口」烘的（t0 参考系），窗口搬动后要靠
 * {@code deferCell} 矩阵平移 + {@code colDrawn} 槽位表 + 补丁块去补「该有但没有」的格子 ——
 * 三套状态互相咬合，边界条件极多（补丁槽位映射、接缝、重复绘制、收尾重建时机），
 * 拖动时的显示 Bug 全部出在这一层。
 *
 * <p>tile 的键是<b>世界柱坐标</b>（{@code SiteField#originColumnX()} + 槽位，按 tile 大小整除）：
 * 窗口搬动只改变「槽位 ↔ 世界」的映射，<b>tile 键不变</b> —— 已烘的 tile 一个顶点都不用动，
 * 新进窗口的 tile 按预算烘出来，出窗的 tile 直接释放。没有参考系换算，没有补丁，没有冻结。
 *
 * <h2>生命周期</h2>
 * <ul>
 *   <li><b>缺</b>：窗口覆盖到但还没烘 → 进本帧烘焙队列（按离窗口中心的距离排序，预算分摊）；</li>
 *   <li><b>脏</b>：tile 里的柱子重新 prepare 过 / tile 里的柱子还在长高（大沙盘渐入）
 *       / 画法指纹变了 → 重烘。边界柱子连<b>邻 tile</b> 一起标脏，接缝侧壁才不会停在旧邻高；</li>
 *   <li><b>出窗</b>：直接 close 释放（采样缓存还在，拖回来重烘只要一两毫秒）。</li>
 * </ul>
 *
 * <p>每张图（大沙盘 / 精读 / 过渡里的另一张）各一份缓存，由渲染器按 {@link SiteField} 持有，
 * 最多保留两张（切层过渡两张图每帧都要画）。
 */
final class SiteTileCache {

    /** 一块 tile 每边覆盖多少根柱子：按图的柱数取 columns/8，钳在 8~32。 */
    static int tileSizeFor(int columns) {
        return Math.max(8, Math.min(32, columns / 8));
    }

    /** 一块已烘的 tile：顶点在显存里，附带它自己的半透明贴地覆盖层（群系高亮）。 */
    static final class Tile {
        /** null = 空 tile（还没有数据 / 整块在圆外），画的时候直接跳过。 */
        SiteVbo vbo;
        /** 顶点数；0 = 空内容。 */
        int verts;
        /** 烘焙时的画法指纹（柱宽/缩放档/配色版本…），对不上就整块重烘。 */
        long style;
        /** 第一次烘出<b>内容</b>的时刻（毫秒）：fallback 的整块淡入起点。0 = 还没有内容。 */
        long bornAt;
        /**
         * 这块<b>第一次烘出内容</b>时，块内所有柱子最晚的那个显形时刻（相对 fade 纪元的秒，
         * {@code 0} = 还没烘过）：加上淡入时长就是「这块的显形动画演完」的时刻。
         *
         * <p>村庄模型靠它判断「脚下这块地演完了没有」——房子必须等块动画过完再出现，
         * 不然就是「地形还在一层层升，房子已经站在空中」。只在第一次烘出内容时写一次
         * （之后重烘/补齐都不会改）：柱子的显形时刻一进几何就定死，block 不会重播，
         * 所以第一次那批的最晚时刻就是这块真正的「演完时刻」，写成常量才不会让已经出现的
         * 房子因为后来补了几根柱子而闪一下。
         */
        float revealEndSec;
        /** 烘的时候 tile 里还有柱子在长高/渐入（fallback）→ 到 {@link #lastBakeAt} 降频间隔就重烘。 */
        boolean animating;
        /** 最近一次烘焙的时刻（毫秒）：动画追帧降频用（fallback 渐入量化 ~65ms 一档）。 */
        long lastBakeAt;
        /**
         * 列顶点区间表（列级增量 patch 的寻址依据）：局部列下标
         * {@code li = (cj - ds) * tileCols + (ci - cs)} → {@code colRange[li*2]} = 起点顶点、
         * {@code colRange[li*2+1]} = 顶点数。整块烘焙时由 emitRect 逐列写入。
         */
        int[] colRange;
        /** 顶点带「出生时刻」属性（fade shader 路径）：绘制走 drawFaded，动画 GPU 算。 */
        boolean faded;
        /** 这块 tile 的贴地覆盖层（半透明，统一在不透明几何之后重放）：每 5 个 float 一组 x0,x1,y0,y1,z + 1 个 color。 */
        float[] ovValue = new float[0];
        int[] ovColor = new int[0];
        int ovCount;
    }

    /** tile 键：x 在高 32 位、z 在低 32 位（z 按无符号折回，负坐标也不碰撞）。 */
    static long key(int tx, int tz) {
        return ((long) tx << 32) | (tz & 0xFFFFFFFFL);
    }

    static int keyX(long key) {
        return (int) (key >> 32);
    }

    static int keyZ(long key) {
        return (int) key;
    }

    private final int tileCols;
    private final Map<Long, Tile> tiles = new HashMap<>();
    /** 待重烘的 tile 键：内容脏（柱子重新 prepare）或画法整批失效时标进来。 */
    private final HashSet<Long> dirty = new HashSet<>();
    /** 最近一次使用（毫秒）：渲染器按「最多留两张图的缓存」淘汰最久没用的那份。 */
    private long lastUsedMs;

    SiteTileCache(int columns) {
        this.tileCols = tileSizeFor(columns);
        this.lastUsedMs = System.currentTimeMillis();
    }

    int tileCols() {
        return tileCols;
    }

    int size() {
        return tiles.size();
    }

    int dirtyCount() {
        return dirty.size();
    }

    Tile tile(long key) {
        return tiles.get(key);
    }

    void put(long key, Tile tile) {
        tiles.put(key, tile);
        dirty.remove(key);
    }

    void markDirty(long key) {
        dirty.add(key);
    }

    boolean isDirty(long key) {
        return dirty.contains(key);
    }

    /** 画法整批变了（柱宽/缩放档/配色版本…）：所有 tile 重烘，预算分摊到后续帧。 */
    void markAllDirty() {
        dirty.addAll(tiles.keySet());
    }

    /**
     * 释放窗口范围之外的所有 tile（出窗即弃：采样缓存还在，拖回来重烘只要一两毫秒）。
     *
     * @return 释放了多少块
     */
    int freeOutside(int tx0, int tx1, int tz0, int tz1) {
        int freed = 0;
        Iterator<Map.Entry<Long, Tile>> it = tiles.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, Tile> e = it.next();
            long key = e.getKey();
            int kx = keyX(key);
            int kz = keyZ(key);
            if (kx < tx0 || kx > tx1 || kz < tz0 || kz > tz1) {
                closeTile(e.getValue());
                dirty.remove(key);
                it.remove();
                freed++;
            }
        }
        return freed;
    }

    void touch(long nowMs) {
        lastUsedMs = nowMs;
    }

    long lastUsedMs() {
        return lastUsedMs;
    }

    /** GL 出问题（显存路径不可用）时整批释放，渲染器会退回旧渲染路径。 */
    void closeAll() {
        for (Tile t : tiles.values()) {
            closeTile(t);
        }
        tiles.clear();
        dirty.clear();
    }

    private static void closeTile(Tile t) {
        if (t == null) return;
        if (t.vbo != null) {
            try {
                t.vbo.close();
            } catch (Throwable ignored) {
                // 关不掉也就是漏一个 GL 名
            }
            t.vbo = null;
        }
        t.verts = 0;
    }
}
