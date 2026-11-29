package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import dev.yard.site.schematic.Schematic;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.MapColor;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 地物模板：<b>原版结构 NBT</b>（树 / 巨大蘑菇 / 珊瑚），和村庄走同一条路。
 *
 * <p>为什么不再手画：树冠、蘑菇伞、珊瑚枝这些东西本来就该是「一堆方块」。
 * 手画成几个大盒子，等轴下一眼就是几块彩色方砖；原版结构的每个方块是 1×1×1，
 * 叶子之间的缝隙、伞盖的弧度、珊瑚的碎枝都在数据里。作者也可以直接用结构方块
 * 导出同格式的文件替换 {@code data/yardsite/structure/prop/*.nbt}，代码不用动。
 *
 * <p>同一份 NBT 出<b>两套外形</b>，和 {@link SiteVillageTemplates} 的房子一样：
 * <ul>
 *   <li><b>面片</b>（主，{@link SitePropMeshes}）：{@link Schematic} → 客户端烘焙模型面 +
 *       贴图平均色（树皮的棕、叶子的斑驳、蘑菇伞的白点、珊瑚的鲜色都在贴图里），
 *       树叶按群系叶色重染；</li>
 *   <li><b>地图色盒子</b>（兜底）：面片还没建好（或建不出来）时顶上，原来只有这一套。</li>
 * </ul>
 *
 * <h2>颜色（盒子那套）</h2>
 * <ul>
 *   <li>普通方块：取原版地图色，顶面提亮、侧面压暗（每个方块单独算，才有体积感）；</li>
 *   <li>树叶：地图色对树叶没用（所有树叶都是同一个 PLANT 色，真实颜色来自群系）。
 *       这里改成用调用方给的群系叶色，再按方块位置抖一点明暗 —— 原版叶子本身就是
 *       深浅斑驳的，纯色大块会像塑料。</li>
 *   <li>{@code snow}：原版这一格只有 1～8 层雪（默认 1 层 = 0.125 格），画成薄片，
 *       不然一棵雪杉会变成「白方块树」。</li>
 * </ul>
 *
 * <h2>尺寸</h2>
 * 原版树 6～11 格高，比手画模板（5 格）高。这里按类型缩到沙盘上的合适比例：
 * 树 0.90、蘑菇 0.70、珊瑚 0.42（温水海的珊瑚是一小丛，不能比柱子还高）。
 * 方块和间距一起缩，缩完还是严丝合缝的方块堆。面片那边按同一条 {@link #scaleOf}
 * 缩（每格 = unit × scale），两边画出来一样大。
 */
final class SitePropTemplates {

    private SitePropTemplates() {
    }

    private static final String DIR = "data/yardsite/structure/prop/";

    /**
     * 每种地物有几个变体（按 {@code <名字>_<序号>.nbt} 连续读）。
     * 只有这里列出来的走 NBT，别的（草、花、石头、枯枝…）继续用手画模板 ——
     * 它们是「一格以下的小东西」，做成方块反而更丑。
     */
    private static final Map<LandmarkStyle, Integer> VARIANTS = new EnumMap<>(LandmarkStyle.class);

    static {
        VARIANTS.put(LandmarkStyle.OAK, 4);
        VARIANTS.put(LandmarkStyle.BIRCH, 3);
        VARIANTS.put(LandmarkStyle.SPRUCE, 3);
        VARIANTS.put(LandmarkStyle.SNOWY_SPRUCE, 3);
        VARIANTS.put(LandmarkStyle.JUNGLE, 2);
        VARIANTS.put(LandmarkStyle.ACACIA, 3);
        VARIANTS.put(LandmarkStyle.DARK_FOREST, 5);
        VARIANTS.put(LandmarkStyle.CHERRY, 3);
        VARIANTS.put(LandmarkStyle.SWAMP, 2);
        VARIANTS.put(LandmarkStyle.MUSHROOM, 3);
        VARIANTS.put(LandmarkStyle.CORAL, 4);
    }

    private static final Map<LandmarkStyle, List<Template>> CACHE = new EnumMap<>(LandmarkStyle.class);

    /**
     * 取一个 NBT 模板；这个地物没有 NBT（或文件全读不到）返回 null，调用方回退手画。
     *
     * <p>不在这里走 {@link SiteLandmarkModels#model} 的缓存：那边按 (style, variant, leaf, accent)
     * 缓存，同一份 {@link Template} 里再按叶色缓存一层就够了，避免两套缓存互相打架。
     */
    static SiteLandmarkModels.Model model(LandmarkStyle style, int variant, int leaf, int accent) {
        List<Template> list = CACHE.computeIfAbsent(style, SitePropTemplates::load);
        if (list.isEmpty()) return null;
        Template template = list.get(Math.floorMod(variant, list.size()));
        return template.model(leaf != 0 ? leaf : accent);
    }

    /** 这一种地物读到的模板数（编辑面板/调试用）。 */
    static int count(LandmarkStyle style) {
        return CACHE.computeIfAbsent(style, SitePropTemplates::load).size();
    }

    /** 这种地物有没有 NBT（没有的编辑面板/渲染都不用问面片）。 */
    static boolean hasNbt(LandmarkStyle style) {
        return VARIANTS.containsKey(style);
    }

    /**
     * 一个变体的<b>原版结构</b>（体素 + 方块状态），给面片管线用；没有 NBT 返回 null。
     *
     * <p>和盒子模板同一份 NBT，各取所需：盒子模板拿地图色拼 Part，面片拿方块状态
     * 去客户端烘焙模型里取真实面片（叶子染色、原木树皮、蘑菇伞的白点都在贴图里）。
     */
    static Schematic schematic(LandmarkStyle style, int variant) {
        List<Template> list = CACHE.computeIfAbsent(style, SitePropTemplates::load);
        if (list.isEmpty()) return null;
        return list.get(Math.floorMod(variant, list.size())).schematic;
    }

    /** 一个变体的缩放（方块 → 模型单位）：面片和盒子模板必须用同一个值。 */
    static float scaleOf(LandmarkStyle style, int index) {
        return switch (style) {
            case CORAL -> 0.42F;
            case MUSHROOM -> 0.70F;
            // 黑森林这一栏 0～2 是深色橡木、3/4 是巨大蘑菇
            case DARK_FOREST -> index >= 3 ? 0.70F : 0.90F;
            default -> 0.90F;
        };
    }

    // ── 读 ──────────────────────────────────────────────────────────────

    private static List<Template> load(LandmarkStyle style) {
        Integer n = VARIANTS.get(style);
        if (n == null) return List.of();
        String base = DIR + style.name().toLowerCase(java.util.Locale.ROOT) + "_";
        List<Template> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            try {
                CompoundTag tag = read(base + i + ".nbt");
                if (tag == null) {
                    YardSiteLog.debug("地物结构缺失：" + base + i + ".nbt（回退手画模板）");
                    break;
                }
                Template template = parse(tag, scaleOf(style, i));
                if (template != null) out.add(template);
            } catch (Throwable t) {
                YardSiteLog.debug("地物结构读不了：" + base + i + ".nbt：" + t);
                break;
            }
        }
        if (out.isEmpty()) {
            YardSiteLog.warn("地物结构一个都没读到（" + style + "），这一种用回手画模板");
        } else {
            YardSiteLog.debug("地物结构 " + style + "：" + out.size() + " 个变体");
        }
        return List.copyOf(out);
    }

    private static CompoundTag read(String path) {
        try (InputStream in = SitePropTemplates.class.getResourceAsStream("/" + path)) {
            if (in == null) return null;
            return NbtIo.readCompressed(in, NbtAccounter.create(0x100000L));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 一个方块：整数坐标 + 颜色 + 是不是树叶 + 高度（雪是薄片）。 */
    private record Vox(int x, int y, int z, int color, boolean leafy, float h) {
    }

    private static Template parse(CompoundTag tag, float scale) {
        int[] size = ints(tag, "size");
        if (size.length != 3) throw new IllegalStateException("size 字段缺失");
        int sx = size[0];
        int sy = size[1];
        int sz = size[2];
        if (sx <= 0 || sy <= 0 || sz <= 0 || (long) sx * sy * sz > 200_000L) {
            throw new IllegalStateException("尺寸异常 " + sx + "×" + sy + "×" + sz);
        }
        ListTag palette = tag.getList("palette", Tag.TAG_COMPOUND);
        String[] ids = new String[palette.size()];
        int[] colors = new int[palette.size()];
        List<Map<String, String>> props = new ArrayList<>(palette.size());
        for (int i = 0; i < palette.size(); i++) {
            CompoundTag entry = palette.getCompound(i);
            ids[i] = entry.getString("Name");
            colors[i] = blockColor(ids[i]);
            props.add(propsOf(entry));
        }
        List<Vox> voxels = new ArrayList<>();
        // 面片用：体素下标 (y*sz+z)*sx+x，-1 = 空；调色板下标按「id|属性」去重，
        // 和村庄模板那套一致（楼梯朝向、雪层数这类状态面片要认）
        int[] cells = new int[sx * sy * sz];
        java.util.Arrays.fill(cells, -1);
        Map<String, Integer> paletteIndex = new HashMap<>();
        List<String> meshIds = new ArrayList<>();
        List<Map<String, String>> meshProps = new ArrayList<>();
        ListTag blocks = tag.getList("blocks", Tag.TAG_COMPOUND);
        for (int i = 0; i < blocks.size(); i++) {
            CompoundTag block = blocks.getCompound(i);
            int state = block.getInt("state");
            int[] pos = ints(block, "pos");
            if (pos.length != 3 || state < 0 || state >= ids.length) continue;
            String id = ids[state];
            // 叶子走群系色；藤蔓的地图色是灰绿，也一起按叶色染（沼泽树上的垂藤）
            boolean leafy = id.contains("leaves") || id.endsWith("vine");
            // 雪层：1 层约 0.125 格，画成薄片压在叶子/石头上
            float h = id.equals("minecraft:snow") ? 0.18F : 1.0F;
            voxels.add(new Vox(pos[0], pos[1], pos[2], colors[state], leafy, h));
            if (!isAir(id)) {
                String key = props.get(state).isEmpty()
                        ? id : id + "|" + props.get(state);
                Integer index = paletteIndex.get(key);
                if (index == null) {
                    index = meshIds.size();
                    meshIds.add(id);
                    meshProps.add(props.get(state));
                    paletteIndex.put(key, index);
                }
                cells[(pos[1] * sz + pos[2]) * sx + pos[0]] = index;
            }
        }
        if (voxels.isEmpty()) return null;
        float height = 0.0F;
        for (Vox v : voxels) height = Math.max(height, v.y() + v.h());
        String name = ids.length > 0 ? ids[0] : "prop";
        Schematic schematic = Schematic.of(name + "_" + sx + "x" + sy + "x" + sz,
                sx, sy, sz, cells, meshIds, meshProps);
        return new Template(sx, sy, sz, voxels.toArray(new Vox[0]), height * scale, scale,
                schematic);
    }

    /** 空气类方块不进面片体素（画出来是一团看不见的面）。 */
    private static boolean isAir(String id) {
        return id.equals("minecraft:air") || id.equals("minecraft:cave_air")
                || id.equals("minecraft:void_air") || id.equals("minecraft:structure_void");
    }

    /** NBT 调色板条目的属性表（{@code Properties:{facing:"north",…}}）；没有就是空表。 */
    private static Map<String, String> propsOf(CompoundTag entry) {
        if (!entry.contains("Properties", Tag.TAG_COMPOUND)) return Map.of();
        CompoundTag properties = entry.getCompound("Properties");
        Map<String, String> out = new LinkedHashMap<>();
        for (String key : properties.getAllKeys()) {
            out.put(key, properties.getString(key));
        }
        return out;
    }

    /** 原版 NBT 的 int 字段：1.20.5 之后是 int 列表，之前是 int 数组，两种都认。 */
    private static int[] ints(CompoundTag tag, String key) {
        int[] direct = tag.getIntArray(key);
        if (direct.length > 0) return direct;
        ListTag list = tag.getList(key, Tag.TAG_INT);
        if (list.isEmpty()) return direct;
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.getInt(i);
        return out;
    }

    /**
     * 树干/蘑菇/珊瑚的<b>树皮真实均色</b>（原版贴图逐像素平均，2026-11-21）。
     *
     * <p>为什么不用地图色：{@code defaultMapColor()} 给的是原木<b>顶面（内层木质）</b>的颜色 ——
     * 金合欢是橙色、樱花是陶土白（看着和粉叶一家）、云杉是浅棕；树皮的真正颜色在地图上
     * 是另一个 {@code mapColor}（金合欢树皮是 STONE 灰）。这里按 16×16 贴图逐像素平均
     * 直接给树皮色：云杉深棕、樱花深紫棕、金合欢灰棕，和原版剪影一致。
     * 表里没有的方块（mod 原木等）照旧退回地图色。
     */
    private static final Map<String, Integer> BARK_COLORS = Map.ofEntries(
            Map.entry("minecraft:oak_log", 0x6D5532),
            Map.entry("minecraft:spruce_log", 0x3A2510),
            Map.entry("minecraft:birch_log", 0xD8D7D2),
            Map.entry("minecraft:jungle_log", 0x554319),
            Map.entry("minecraft:acacia_log", 0x676056),
            Map.entry("minecraft:dark_oak_log", 0x3C2E1A),
            Map.entry("minecraft:cherry_log", 0x36212C),
            Map.entry("minecraft:mushroom_stem", 0xCBC4B9),
            Map.entry("minecraft:red_mushroom_block", 0xC82E2D),
            Map.entry("minecraft:brown_mushroom_block", 0x956F51),
            Map.entry("minecraft:tube_coral_block", 0x3157CE),
            Map.entry("minecraft:brain_coral_block", 0xCF5B9F),
            Map.entry("minecraft:bubble_coral_block", 0xA51AA2),
            Map.entry("minecraft:fire_coral_block", 0xA3232E),
            Map.entry("minecraft:horn_coral_block", 0xD8C742));

    /**
     * 方块名 → 颜色：先查树皮均色表，没有再退回地图色。
     *
     * <p>不解析 {@code BlockState}：这里只要一个代表色，按名字查表/取 Block 的默认色就够，
     * 而且不用 {@code NbtUtils.readBlockState} 那个两代签名不一样的 API（1.20.1 没有
     * 带 registry 参数的重载）。
     */
    private static int blockColor(String id) {
        Integer bark = BARK_COLORS.get(id);
        if (bark != null) return bark;
        try {
            Block block = BuiltInRegistries.BLOCK.get(ResourceLocation.parse(id));
            MapColor color = block.defaultMapColor();
            if (color == null || color == MapColor.NONE) return 0x8A8A84;
            return contrast(color.col);
        } catch (Throwable t) {
            return 0x8A8A84;
        }
    }

    /** 地图色普遍偏灰偏粉，往明暗两头推一点，等轴小图上才分得清。 */
    private static int contrast(int rgb) {
        int r = push((rgb >> 16) & 0xFF);
        int g = push((rgb >> 8) & 0xFF);
        int b = push(rgb & 0xFF);
        return (r << 16) | (g << 8) | b;
    }

    private static int push(int channel) {
        int v = 128 + Math.round((channel - 128) * 1.22F);
        return Math.max(20, Math.min(255, v));
    }

    // ── 模板 ────────────────────────────────────────────────────────────

    private static final class Template {
        private final int sx;
        private final int sz;
        private final Vox[] voxels;
        private final float height;
        private final float scale;
        /** 同一份 NBT 的原版结构体素（面片管线用）；和盒子模板各取所需。 */
        private final Schematic schematic;
        private final Map<Integer, SiteLandmarkModels.Model> tinted = new HashMap<>(8);

        Template(int sx, int sy, int sz, Vox[] voxels, float height, float scale, Schematic schematic) {
            this.sx = sx;
            this.sz = sz;
            this.voxels = voxels;
            this.height = height;
            this.scale = scale;
            this.schematic = schematic;
        }

        SiteLandmarkModels.Model model(int leaf) {
            SiteLandmarkModels.Model cached = tinted.get(leaf);
            if (cached != null) return cached;
            SiteLandmarkModels.Part[] parts = new SiteLandmarkModels.Part[voxels.length];
            float cx = sx * 0.5F;
            float cz = sz * 0.5F;
            for (int i = 0; i < voxels.length; i++) {
                Vox v = voxels[i];
                int top;
                int side;
                if (v.leafy()) {
                    // 每个叶块抖一点亮度：原版叶子的深浅斑驳，不然一整顶冠是一块纯色
                    float jitter = 0.93F + hash(v) * 0.16F;
                    top = shade(leaf, 1.05F * jitter);
                    side = shade(leaf, 0.76F * jitter);
                } else {
                    top = shade(v.color(), 1.06F);
                    side = shade(v.color(), 0.80F);
                }
                parts[i] = new SiteLandmarkModels.Part(
                        (v.x() + 0.5F - cx) * scale,
                        (v.z() + 0.5F - cz) * scale,
                        v.y() * scale,
                        0.5F * scale, 0.5F * scale, v.h() * scale,
                        top, side);
            }
            SiteLandmarkModels.Model built =
                    new SiteLandmarkModels.Model(parts, Math.max(0.05F, height));
            built.markStructure();
            built.presetLod(layerProxy(leaf));
            tinted.put(leaf, built);
            return built;
        }

        private static float hash(Vox v) {
            int h = v.x() * 73856093 ^ v.y() * 19349663 ^ v.z() * 83492791;
            h ^= h >>> 13;
            return (h & 15) / 15.0F;
        }

        // ── 分层近似盒（粗模，2026-11-21）─────────────────────────────────

        /** 一层里一组同类方块（叶子或树干/其它）的外包围 + 主色；坐标同 Part（z 是高度）。 */
        private record Group(float x0, float x1, float z0, float z1, float lo, float hi, int color) {

            /** 能不能和上一层的同组并成一个盒子：外包围和颜色一样（高度不同没关系）。 */
            boolean stackable(Group g) {
                return g != null && x0 == g.x0 && x1 == g.x1 && z0 == g.z0 && z1 == g.z1
                        && color == g.color;
            }
        }

        /** 一层的聚合结果：叶子团（有树才有）+ 树干/其它团（可能为空）。 */
        private record LayerBand(Group leaf, Group wood) {
        }

        /**
         * 把体素压成分层近似盒：按体素层切，每层「树叶一团 + 树干/其它一团」最多两个盒子，
         * 树干盒子完全被叶子团包住时省掉（反正会被叶子盖住）。上下相同形状的层并成一根。
         *
         * <p>为什么不走通用的 {@code decimate}：那里只知道颜色，一层里「树干穿过树冠」
         * 时只能选一个颜色 —— 樱花的杆被叶色吞掉、金合欢冠底被杆色染灰，都是这么来的。
         * 这里按叶/干分组出盒，两组颜色各是各的。
         */
        private SiteLandmarkModels.Model layerProxy(int leaf) {
            float cx = sx * 0.5F;
            float cz = sz * 0.5F;
            java.util.TreeMap<Integer, List<Vox>> layers = new java.util.TreeMap<>();
            for (Vox v : voxels) {
                layers.computeIfAbsent(v.y(), k -> new ArrayList<>()).add(v);
            }
            List<LayerBand> bands = new ArrayList<>(layers.size());
            for (List<Vox> layer : layers.values()) {
                Group leafG = group(layer, true, cx, cz, leaf);
                Group woodG = group(layer, false, cx, cz, 0);
                // 树干团整个在叶子团里：画了也被叶子盖住，省掉
                if (leafG != null && woodG != null
                        && woodG.x0() >= leafG.x0() && woodG.x1() <= leafG.x1()
                        && woodG.z0() >= leafG.z0() && woodG.z1() <= leafG.z1()
                        && woodG.lo() >= leafG.lo() && woodG.hi() <= leafG.hi()) {
                    woodG = null;
                }
                bands.add(new LayerBand(leafG, woodG));
            }
            // 上下同形的层并成一根（树干、宽冠都是这么省出来的）
            List<SiteLandmarkModels.Part> parts = new ArrayList<>(bands.size() * 2);
            LayerBand run = null;
            for (LayerBand band : bands) {
                if (run != null && sameShape(run, band)) {
                    run = mergeBand(run, band);
                    continue;
                }
                emitBand(parts, run);
                run = band;
            }
            emitBand(parts, run);
            return SiteLandmarkModels.ofParts(parts);
        }

        /** 一层里一类方块的聚合（叶子团颜色用群系叶色，其它团按块数取主色）。 */
        private Group group(List<Vox> layer, boolean leafy, float cx, float cz, int leaf) {
            float x0 = Float.MAX_VALUE;
            float x1 = -Float.MAX_VALUE;
            float z0 = Float.MAX_VALUE;
            float z1 = -Float.MAX_VALUE;
            float lo = Float.MAX_VALUE;
            float hi = -Float.MAX_VALUE;
            Map<Integer, Integer> counts = new HashMap<>();
            int any = 0;
            for (Vox v : layer) {
                if (v.leafy() != leafy) continue;
                float px = (v.x() + 0.5F - cx) * scale;
                float pz = (v.z() + 0.5F - cz) * scale;
                x0 = Math.min(x0, px - 0.5F * scale);
                x1 = Math.max(x1, px + 0.5F * scale);
                z0 = Math.min(z0, pz - 0.5F * scale);
                z1 = Math.max(z1, pz + 0.5F * scale);
                lo = Math.min(lo, v.y() * scale);
                hi = Math.max(hi, (v.y() + v.h()) * scale);
                counts.merge(leafy ? leaf : v.color(), 1, Integer::sum);
                any++;
            }
            if (any == 0) return null;
            int color = 0;
            int best = -1;
            for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
                if (e.getValue() > best) {
                    best = e.getValue();
                    color = e.getKey();
                }
            }
            return new Group(x0, x1, z0, z1, lo, hi, color);
        }

        /** 两层的形状签名一样（每组都在/都不在，且外包围和颜色相同）。 */
        private static boolean sameShape(LayerBand a, LayerBand b) {
            if ((a.leaf() == null) != (b.leaf() == null)) return false;
            if ((a.wood() == null) != (b.wood() == null)) return false;
            return (a.leaf() == null || a.leaf().stackable(b.leaf()))
                    && (a.wood() == null || a.wood().stackable(b.wood()));
        }

        /** 并层：保住低层的底、抬到高层的顶。 */
        private static LayerBand mergeBand(LayerBand a, LayerBand b) {
            Group leaf = a.leaf() == null ? null
                    : new Group(a.leaf().x0(), a.leaf().x1(), a.leaf().z0(), a.leaf().z1(),
                    a.leaf().lo(), b.leaf().hi(), a.leaf().color());
            Group wood = a.wood() == null ? null
                    : new Group(a.wood().x0(), a.wood().x1(), a.wood().z0(), a.wood().z1(),
                    a.wood().lo(), b.wood().hi(), a.wood().color());
            return new LayerBand(leaf, wood);
        }

        /** 一段层带落成盒子：叶子团用叶色、树干团用块色，逐层亮度抖一点。 */
        private static void emitBand(List<SiteLandmarkModels.Part> parts, LayerBand band) {
            if (band == null) return;
            if (band.leaf() != null) {
                float jitter = 0.93F + ((Math.round(band.leaf().lo() * 1000.0F)
                        * 0x9E3779B9L) >>> 33 & 15) / 15.0F * 0.16F;
                emitGroup(parts, band.leaf(), shade(band.leaf().color(), 1.05F * jitter),
                        shade(band.leaf().color(), 0.76F * jitter));
            }
            if (band.wood() != null) {
                float jitter = 0.93F + ((Math.round(band.wood().lo() * 1000.0F)
                        * 0x9E3779B9L) >>> 33 & 15) / 15.0F * 0.16F;
                emitGroup(parts, band.wood(), shade(band.wood().color(), 1.06F * jitter),
                        shade(band.wood().color(), 0.80F * jitter));
            }
        }

        /** 一团落成一个盒子（坐标同完整模型的 Part）。 */
        private static void emitGroup(List<SiteLandmarkModels.Part> parts, Group g,
                                      int top, int side) {
            parts.add(new SiteLandmarkModels.Part(
                    (g.x0() + g.x1()) * 0.5F, (g.z0() + g.z1()) * 0.5F, g.lo(),
                    (g.x1() - g.x0()) * 0.5F, (g.z1() - g.z0()) * 0.5F, g.hi() - g.lo(),
                    top, side));
        }
    }

    private static int shade(int rgb, float factor) {
        int r = Math.min(255, (int) (((rgb >> 16) & 0xFF) * factor));
        int g = Math.min(255, (int) (((rgb >> 8) & 0xFF) * factor));
        int b = Math.min(255, (int) ((rgb & 0xFF) * factor));
        return (r << 16) | (g << 8) | b;
    }
}
