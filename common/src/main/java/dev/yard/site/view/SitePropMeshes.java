package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import dev.yard.site.schematic.Schematic;
import dev.yard.site.schematic.SchematicTransform;
import dev.yard.site.structure.SurfaceLook;
import dev.yard.site.structure.SurfaceLooks;
import dev.yard.site.structure.SurfaceMesh;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 地物面片：<b>树 / 巨大蘑菇 / 珊瑚走村庄那套真实面片</b>（2026-11-20 第九轮）。
 *
 * <p>以前这些地物虽然吃的是原版结构 NBT，但画的是「地图色盒子」—— 每个方块一块
 * 纯色方砖，树冠是一坨色块、珊瑚是几根彩柱，等轴下一眼就是塑料。村庄在第四轮已经
 * 换成 {@code Schematic → SurfaceLooks（烘焙模型面 + 贴图平均色）→ SurfaceMesh（光照 + AO）}
 * 的真实面片，这里复用同一条链：树皮有纹理色、叶冠有贴图的斑驳和缝隙、蘑菇伞有白点、
 * 珊瑚有它自己的鲜色，转视角颜色也不会跳（颜色全是建面片时定死的）。
 *
 * <h2>叶色</h2>
 * 树叶贴图是灰的，原版按群系染。{@link SurfaceLooks} 只知道平原绿（0x91BD59），
 * 面片建好后按 {@link SurfaceMesh#tint} 把<b>确实被涂过 tint 的面</b>（樱花叶这种
 * 天生不带染色的不会误伤）按比例换算成调用方给的群系叶色 —— 和盒子模板按
 * {@code landmark.leaf()} 染是同一套颜色。
 *
 * <h2>线程与分帧</h2>
 * 面片要查客户端烘焙模型和贴图，<b>只能在客户端主线程建</b>（和村庄的教训一致）。
 * {@link #pump(int)} 每帧建几份；建好之前渲染画地图色盒子，绝不阻塞、不白等。
 * 没有原版树结构 NBT（原版的树是 feature 程序生成的，不是结构文件），数据还是
 * {@code data/yardsite/structure/prop/*.nbt} —— 想换树形直接用结构方块导出替换，
 * 代码不用动。
 */
final class SitePropMeshes {

    private SitePropMeshes() {
    }

    /**
     * 一个地物实例的面片引用：{@link #mesh()} 在<b>绘制时</b>读（面片是 pump 分帧建的，
     * 收集那会儿多半还没好，存死值会永远画盒子）。null = 还没建好 / 建不成，调用方画盒子兜底。
     * {@code scale}/{@code sizeX}/{@code sizeZ} 是「一格方块 → 模型单位」的缩放和横向尺寸
     * （和盒子模板的 {@code scaleOf} 同一个值，两边画出来一样大）。
     */
    record Ref(Entry entry, float scale, int sizeX, int sizeZ) {
        SurfaceMesh mesh() {
            return entry == null ? null : entry.mesh;
        }
    }

    /** 缓存键：一种地物的一个变体在一种叶色下是一份面片。 */
    private record Key(LandmarkStyle style, int variant, int tint) {
    }

    private static final class Entry {
        final Schematic schematic;
        volatile SurfaceMesh mesh;
        volatile boolean failed;

        Entry(Schematic schematic) {
            this.schematic = schematic;
        }
    }

    private static final Map<Key, Entry> ENTRIES = new ConcurrentHashMap<>();

    /** 树叶贴图被 SurfaceLooks 涂上的那层平原绿；重染时按它换算回本群系叶色。 */
    private static final int PLAINS_TINT = 0x91BD59;

    /**
     * 收一份面片请求（收集阶段调用；已经建好就直接给）。
     *
     * @return null = 这种地物不走 NBT（草花石头那些手画模板），调用方照旧画手画模型
     */
    static Ref request(LandmarkStyle style, int variant, int leaf, int accent) {
        if (!SitePropTemplates.hasNbt(style)) return null;
        int tint = leaf != 0 ? leaf : accent;
        // 珊瑚 / 蘑菇没有树叶：无论叶色是什么都是同一份面片，键里抹掉叶色少建几份
        if (style == LandmarkStyle.CORAL || style == LandmarkStyle.MUSHROOM) tint = 0;
        tint &= 0xFFFFFF;
        Key key = new Key(style, Math.floorMod(variant, 32), tint);
        Entry entry = ENTRIES.computeIfAbsent(key, k -> new Entry(
                SitePropTemplates.schematic(style, k.variant())));
        if (entry.schematic == null) return null;
        float scale = SitePropTemplates.scaleOf(style, key.variant());
        return new Ref(entry, scale, entry.schematic.sizeX, entry.schematic.sizeZ);
    }

    /**
     * 主线程每帧建 {@code budget} 份面片（渲染线程调用，和 {@code pumpMeshes} 同一个节奏）。
     * 一份面片几十到几百个面，构建本身是纯数学，两三帧就把当前视野见过的树全建完；
     * 失败一次就记住（缺模型/缺贴图的状态不会自己变好），永远回退地图色盒子。
     */
    static void pump(int budget) {
        int built = 0;
        for (Map.Entry<Key, Entry> e : ENTRIES.entrySet()) {
            Entry entry = e.getValue();
            if (entry.mesh != null || entry.failed) continue;
            build(e.getKey(), entry);
            if (++built >= budget) return;
        }
    }

    private static void build(Key key, Entry entry) {
        try {
            SurfaceLook[] looks = SurfaceLooks.looksFor(entry.schematic);
            SurfaceMesh mesh = SurfaceMesh.build(entry.schematic, SchematicTransform.NONE,
                    0, 0, 0, looks);
            if (mesh.count == 0) {
                entry.failed = true;
                return;
            }
            retint(mesh, key.tint());
            entry.mesh = mesh;
            YardSiteLog.debug("地物面片：" + key.style() + "#" + key.variant() + " → "
                    + mesh.count + " 个面");
        } catch (Throwable broken) {
            entry.failed = true;
            YardSiteLog.debug("地物面片建不成（" + key.style() + "#" + key.variant()
                    + "，退回地图色盒子）：" + broken);
        }
    }

    /**
     * 把 tint 过的面按比例换算成本群系叶色：面片颜色 = 贴图均色 × 涂上的 tint × 明暗，
     * 乘「叶色 ÷ 涂上的 tint」就把那层绿换成本群系的叶色，明暗和墙角遮蔽原样保留。
     */
    private static void retint(SurfaceMesh mesh, int tint) {
        if (tint == 0) return;
        for (int i = 0; i < mesh.count; i++) {
            int used = mesh.tint[i];
            if (used == 0xFFFFFF) continue;
            float fr = ((tint >> 16) & 0xFF) / (float) ((used >> 16) & 0xFF);
            float fg = ((tint >> 8) & 0xFF) / (float) ((used >> 8) & 0xFF);
            float fb = (tint & 0xFF) / (float) (used & 0xFF);
            int at = i * 4;
            for (int v = 0; v < 4; v++) {
                mesh.color[at + v] = scale(mesh.color[at + v], fr, fg, fb);
            }
        }
    }

    private static int scale(int rgb, float fr, float fg, float fb) {
        int r = Math.min(255, Math.round(((rgb >> 16) & 0xFF) * fr));
        int g = Math.min(255, Math.round(((rgb >> 8) & 0xFF) * fg));
        int b = Math.min(255, Math.round((rgb & 0xFF) * fb));
        return (r << 16) | (g << 8) | b;
    }

    /** 这个变体建好了没有（编辑面板/调试用）。 */
    static boolean ready(LandmarkStyle style, int variant, int tint) {
        Entry entry = ENTRIES.get(new Key(style, Math.floorMod(variant, 32), tint & 0xFFFFFF));
        return entry != null && entry.mesh != null;
    }

    /** 已登记的面片份数（日志用）。 */
    static int size() {
        return ENTRIES.size();
    }

    /** 资源包重载后作废：面片颜色全来自贴图，得按新贴图重建。 */
    static void invalidate() {
        ENTRIES.clear();
    }
}
