package dev.yard.site.view;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 沙盘地标的形态类别；和群系映射分开，模型模板只认这个。
 *
 * <p>新种类<b>只能加在末尾</b>：编辑模式的地物参数按 {@code ordinal()} 存，插在中间会把
 * 玩家调过的密度/大小对到另一种地物上（存盘那边有余地，名字也存了一份，但下标是主键）。
 */
enum LandmarkStyle {
    OAK, BIRCH, DARK_FOREST, CHERRY, JUNGLE, SPRUCE, SNOWY_SPRUCE,
    ACACIA, SWAMP, BAMBOO, CACTUS, MUSHROOM, FLOWERS, SUNFLOWERS,
    GRASS, DEAD_BUSH, CORAL, LILY, ICE_FLOE, ICE_SPIKE, ROCK, HOODOO,
    SNOW_MOUND, SEA_GRASS
}

/**
 * 群系地标/村庄的小方块模板。
 *
 * <p>所有坐标都以「一个方块 = 1」为单位，渲染时再乘当前视图的 {@code blockUnit}：
 * 大沙盘把一棵树放大成图标，精读则接近真实比例。模板只描述方块盒子，不碰屏幕坐标，
 * 也不依赖 Minecraft 类，方便沙盘和以后别的预览复用。
 *
 * <p>树冠用「切角层」搭（十字 + 方形 + 小方形），而不是几个越来越小的方盒叠塔：
 * 这样从斜上方看轮廓是圆的，像原版的橡木/白桦，而不是圣诞树。每个 style 有 3～5 个
 * 稳定变体，调用方按世界坐标哈希取，平移窗口时不会变。
 *
 * <p>村庄不再铺一整块「村落底盘」：一栋放大的经典村屋（石基、原木角柱、门廊、窗、烟囱、门灯）
 * 就代表整个村庄，不同群系换材质和屋顶。以前那套「平底 + 3～4 栋房 + 井 + 土路 + 农田」缩小后
 * 只是一块平地上散着几个小点，既看不出房子又盖住地形。
 */
final class SiteLandmarkModels {

    private SiteLandmarkModels() {
    }

    enum VillageType {
        PLAINS, DESERT, SAVANNA, TAIGA, SNOWY
    }

    /** 局部坐标的一个长方体：x/y 是中心，z 是底面；hx/hy 是半宽，h 是高。单位=方块。 */
    record Part(float x, float y, float z, float hx, float hy, float h, int top, int side) {
    }

    /**
     * 一个模板：parts 是方块列表，heightBlocks 是最高点（给悬浮命中点用）。
     *
     * <p>parts 的**提交顺序**不能按建模板的顺序固定：视角一转，靠后的叶团会被后画的
     * 前叶团盖住，看起来就是「0°/90° 正常、30° 左右地物互相穿插」。这里按当前相机方向
     * 缓存一份「从远到近」的 part 顺序；同一种模型的 part 布局相同，排序只和视角有关，
     * 所以每个模型每帧最多重排一次。
     */
    static final class Model {
        private final Part[] parts;
        private final float heightBlocks;
        /** 脚印（模型半宽/半深，方块）：石基和接触阴影按它取尺寸，懒算一次。 */
        private float footprintX = -1.0F;
        private float footprintY = -1.0F;
        /** 主色（出现最多的顶面色）：LOD 色片/竖片用它，懒算一次。 */
        private int blobColor = -1;
        private int[] depthOrder;
        private float orderR6;
        private float orderR7;
        private float orderR8;
        private boolean orderValid;
        /** 粗模（LOD 用）：块数不多时就是自己。 */
        private Model lod;
        /**
         * 这份模型是不是「原版结构 NBT」来的（树/蘑菇/珊瑚）。
         *
         * <p>结构模型动辄 60～100 个方块，是手画模板的五六倍；而作者这一轮要的是
         * 「精读里全量显示」，所以不能全局打开 LOD。折中：只有结构模型自动走 LOD 分档
         * （屏幕上够大时仍然是完整模型），手画的小地物一个盒子都不少。
         */
        private boolean structure;
        /** 超过这么多块才抽稀（云杉 44 块、草 25 块才值得动手）。 */
        private static final int LOD_PARTS = 8;
        /** 粗模按模型的层切：层距小于总高 1/12 的碎边并掉，最多 12 层。 */
        private static final int LOD_MAX_BANDS = 12;

        Model(Part[] parts, float heightBlocks) {
            this.parts = parts;
            this.heightBlocks = heightBlocks;
        }

        Part[] parts() {
            return parts;
        }

        /** 标记成「结构 NBT 来的模型」（见 {@link #structure}）。 */
        void markStructure() {
            structure = true;
        }

        boolean structure() {
            return structure;
        }

        float heightBlocks() {
            return heightBlocks;
        }

        /** 模型中心到 x 方向最远边缘（方块）。 */
        float footprintX() {
            ensureFootprint();
            return footprintX;
        }

        /** 模型中心到 y 方向最远边缘（方块）。 */
        float footprintY() {
            ensureFootprint();
            return footprintY;
        }

        /**
         * 主色：出现次数最多的顶面色（平了再看总体积）。挑「次数」而不是「最大块」是
         * 有意的——云杉的主色得是针叶绿，按体积算会让树干（一根高的细柱）赢。
         */
        int blobColor() {
            if (blobColor >= 0) return blobColor;
            int bestCount = 0;
            double bestVol = -1.0;
            int best = parts.length > 0 ? parts[0].top() : 0xFFFFFF;
            for (Part part : parts) {
                int count = 0;
                double vol = 0.0;
                for (Part other : parts) {
                    if (other.top() == part.top()) {
                        count++;
                        vol += (double) other.hx() * other.hy() * other.h();
                    }
                }
                if (count > bestCount || (count == bestCount && vol > bestVol)) {
                    bestCount = count;
                    bestVol = vol;
                    best = part.top();
                }
            }
            blobColor = best;
            return best;
        }

        private void ensureFootprint() {
            if (footprintX >= 0.0F) return;
            float fx = 0.0F;
            float fy = 0.0F;
            for (Part part : parts) {
                fx = Math.max(fx, Math.abs(part.x()) + part.hx());
                fy = Math.max(fy, Math.abs(part.y()) + part.hy());
            }
            footprintX = Math.max(0.1F, fx);
            footprintY = Math.max(0.1F, fy);
        }

        /**
         * 预设粗模：结构 NBT 模板的分层近似盒由模板自己算（{@code SitePropTemplates} 知道
         * 每块是不是树叶，能把「树干穿过树冠」的层拆成叶/干两团），挂在这里后
         * {@link #lod()} 直接用它，不再走通用 {@link #decimate}。
         */
        void presetLod(Model proxy) {
            this.lod = proxy;
        }

        /**
         * 屏幕很小（或省面数）的时候用的<b>粗模</b>（{@link #decimate}）：
         * 按 NBT 的层切成「每层一个盒子」，轮廓贴近原版剪影，一棵树十几个四边形。
         * 块数本来就不多的模型直接用自己 —— 一棵手画橡木只有 6 块（18 个四边形），
         * 抽稀反而会丢轮廓。
         */
        Model lod() {
            Model cached = lod;
            if (cached != null) return cached;
            Model built = decimate(parts);
            if (built == null) built = this;
            lod = built;
            return built;
        }

        /** 当前视角下从远到近的 part 下标。插入排序：每个模型只有几十个方块。 */
        int[] depthOrder(float r6, float r7, float r8) {
            if (orderValid && orderR6 == r6 && orderR7 == r7 && orderR8 == r8) {
                return depthOrder;
            }
            orderR6 = r6;
            orderR7 = r7;
            orderR8 = r8;
            int n = parts.length;
            if (depthOrder == null || depthOrder.length != n) {
                depthOrder = new int[n];
            }
            for (int i = 0; i < n; i++) depthOrder[i] = i;
            for (int i = 1; i < n; i++) {
                int idx = depthOrder[i];
                float key = partDepth(parts[idx], r6, r7, r8);
                int j = i - 1;
                while (j >= 0 && partDepth(parts[depthOrder[j]], r6, r7, r8) > key) {
                    depthOrder[j + 1] = depthOrder[j];
                    j--;
                }
                depthOrder[j + 1] = idx;
            }
            orderValid = true;
            return depthOrder;
        }

        private static float partDepth(Part p, float r6, float r7, float r8) {
            // 只用水平深度。把 z 也算进去会让房子的整面墙（中心 z 高）盖住低处的门/窗，
            // 而树的上下层本来就有建模板的先后（树干先、树冠后），不需要 z 参与。
            return r6 * p.x() + r7 * p.y();
        }

        /**
         * 抽稀成「粗模」：<b>按模型的层切</b>（切口取零件的真实层边界），每层把这一层的
         * 零件合成一个盒子（水平尺寸取这一层的外包围，颜色取层里水平占面最大的那块），
         * 上下相邻、外包围和颜色都一样的层并成一根。
         *
         * <p>这条通用路径现在只服务<b>手画模板</b>（草 25 块、竹子…）：结构 NBT 的树/
         * 蘑菇/珊瑚的粗模由 {@code SitePropTemplates.layerProxy} 预设（见
         * {@link #presetLod}）—— 那里知道每块是不是树叶，能把「树干穿过树冠」的层拆成
         * 叶/干两团，不会互相染色。
         *
         * <p>为什么按层切、不是固定三段：轮廓跟着数据的层走（云杉是逐层收窄的锥、
         * 橡木是阶梯冠），三段的「矮胖三个台阶」就是作者说「模型太怪」的那一版。
         * 为什么不是「每层留一块」：云杉的枝轮是一圈细枝，只留一块就剩几片孤立的碎渣；
         * 合成一层的外包围才保得住轮廓。更早以前这一档是两片交叉的竖直色片：
         * 在沙盘上就是一片「X」，玩家认不出是树。
         */
        private static Model decimate(Part[] parts) {
            int n = parts.length;
            if (n <= LOD_PARTS) return null;
            float minZ = Float.MAX_VALUE;
            float maxZ = -Float.MAX_VALUE;
            for (Part p : parts) {
                minZ = Math.min(minZ, p.z());
                maxZ = Math.max(maxZ, p.z() + p.h());
            }
            // 切口取零件的<b>真实层边界</b>（结构 NBT 的每个方块一格，切口正好是层界，
            // 和缩放系数无关）；层距小于总高 1/12 的碎边并掉，最多 12 层
            java.util.TreeSet<Float> edges = new java.util.TreeSet<>();
            for (Part p : parts) {
                edges.add(p.z());
                edges.add(p.z() + p.h());
            }
            float limit = Math.max((maxZ - minZ) / LOD_MAX_BANDS, 1.0e-4F);
            List<Float> cuts = new ArrayList<>(LOD_MAX_BANDS + 1);
            cuts.add(minZ);
            float last = minZ;
            for (float edge : edges) {
                if (edge <= minZ || edge >= maxZ) continue;
                if (edge - last >= limit) {
                    cuts.add(edge);
                    last = edge;
                }
            }
            cuts.add(maxZ);
            List<Band> found = new ArrayList<>(cuts.size());
            for (int band = 0; band < cuts.size() - 1; band++) {
                float z0 = cuts.get(band);
                float z1 = cuts.get(band + 1);
                float x0 = Float.MAX_VALUE;
                float x1 = -Float.MAX_VALUE;
                float y0 = Float.MAX_VALUE;
                float y1 = -Float.MAX_VALUE;
                float lo = Float.MAX_VALUE;
                float hi = -Float.MAX_VALUE;
                float bestVol = -1.0F;
                int color = 0;
                for (Part p : parts) {
                    if (p.z() >= z1 || p.z() + p.h() <= z0) continue;
                    x0 = Math.min(x0, p.x() - p.hx());
                    x1 = Math.max(x1, p.x() + p.hx());
                    y0 = Math.min(y0, p.y() - p.hy());
                    y1 = Math.max(y1, p.y() + p.hy());
                    lo = Math.min(lo, Math.max(p.z(), z0));
                    hi = Math.max(hi, Math.min(p.z() + p.h(), z1));
                    // 颜色按「水平占面」挑，不按体积：树干又细又高，按体积算整棵树都会变棕色
                    float area = p.hx() * p.hy();
                    if (area > bestVol) {
                        bestVol = area;
                        color = p.top();
                    }
                }
                if (bestVol < 0.0F || hi <= lo) continue;
                found.add(new Band(x0, x1, y0, y1, lo, hi, color));
            }
            // 上下相邻、外包围和颜色都一样的层并成一个盒子（树干就是这样并成一根的）
            List<Part> out = new ArrayList<>(found.size());
            Band run = null;
            for (Band band : found) {
                if (run != null
                        && run.x0() == band.x0() && run.x1() == band.x1()
                        && run.y0() == band.y0() && run.y1() == band.y1()
                        && run.color() == band.color()) {
                    run = new Band(run.x0(), run.x1(), run.y0(), run.y1(), run.lo(), band.hi(),
                            run.color());
                    continue;
                }
                if (run != null) emitBand(out, run);
                run = band;
            }
            if (run != null) emitBand(out, run);
            if (out.isEmpty()) return null;
            float top = 0.0F;
            for (Part part : out) top = Math.max(top, part.z() + part.h());
            return new Model(out.toArray(new Part[0]), Math.max(0.05F, top));
        }

        /** 一层的聚合结果（外包围 + 底/顶 + 主色）。 */
        private record Band(float x0, float x1, float y0, float y1, float lo, float hi, int color) {
        }

        /** 一段层带落成一个盒子；逐层亮度抖一点，免得整棵树一块纯色像塑料。 */
        private static void emitBand(List<Part> out, Band band) {
            float jitter = 0.94F + ((Math.round(band.lo() * 1000.0F) * 0x9E3779B9L) >>> 33 & 15)
                    / 15.0F * 0.12F;
            int top = shade(band.color(), jitter);
            out.add(new Part((band.x0() + band.x1()) * 0.5F, (band.y0() + band.y1()) * 0.5F,
                    band.lo(), (band.x1() - band.x0()) * 0.5F, (band.y1() - band.y0()) * 0.5F,
                    band.hi() - band.lo(), top, shade(band.color(), 0.84F * jitter)));
        }
    }

    private record Key(LandmarkStyle style, int variant, int leaf, int accent) {
    }

    private static final Map<Key, Model> CACHE = new HashMap<>();
    private static final Map<Integer, Model> VILLAGE_CACHE = new HashMap<>();

    /**
     * 外部模板源：树 / 蘑菇 / 珊瑚用<b>原版结构 NBT</b>（见 {@code SitePropTemplates}）。
     *
     * <p>做成插槽而不是直接调，是因为这个类要能脱离 Minecraft 单独编译（离线预览脚本直接
     * 调 {@link #model}）；真正的实现依赖原版注册表，由渲染器在类加载时装进来。
     * 返回 null = 这种地物没有结构文件，回退手画模板。
     */
    interface StructureSource {
        Model model(LandmarkStyle style, int variant, int leaf, int accent);
    }

    private static volatile StructureSource structures;

    /** 装/换外部模板源（幂等，多个入口各装一次没关系）。 */
    static void useStructures(StructureSource source) {
        structures = source;
    }

    /** 取一个地物模板（按 style/变体/两种颜色缓存）。 */
    static Model model(LandmarkStyle style, int variant, int leaf, int accent) {
        int v = variant & 31;
        Key key = new Key(style, v, leaf & 0xFFFFFF, accent & 0xFFFFFF);
        Model cached = CACHE.get(key);
        if (cached != null) return cached;
        StructureSource source = structures;
        if (source != null) {
            Model fromStructure = source.model(style, v, leaf & 0xFFFFFF, accent & 0xFFFFFF);
            if (fromStructure != null) {
                CACHE.put(key, fromStructure);
                return fromStructure;
            }
        }
        Builder builder = new Builder();
        build(builder, style, v, leaf & 0xFFFFFF, accent & 0xFFFFFF);
        Model model = builder.build();
        CACHE.put(key, model);
        return model;
    }

    /**
     * 用现成的方块列表直接组装一个模板：原版村庄 NBT 解析（{@link SiteVillageTemplates}）
     * 走这里，不暴露内部构建器。
     */
    static Model ofParts(List<Part> partList) {
        Builder builder = new Builder();
        for (Part part : partList) {
            builder.box(part.x(), part.y(), part.z(), part.hx(), part.hy(), part.h(),
                    part.top(), part.side());
        }
        return builder.build();
    }

    static boolean isWaterStyle(LandmarkStyle style) {
        return style == LandmarkStyle.CORAL || style == LandmarkStyle.LILY
                || style == LandmarkStyle.ICE_FLOE;
    }

    /**
     * 编辑模式面板上的小色块用：这种地物最典型的主色（固定一组叶色/花色，和当前群系无关，
     * 只为了在列表里一眼分辨是哪一种）。懒建一个模板，之后走缓存。
     */
    static int swatchColor(LandmarkStyle style) {
        return model(style, 0, 0x6FAE4A, 0xC85A48).blobColor();
    }

    /** 树/灌木的地面阴影半径（方块）。0 = 不画阴影。 */
    static float shadowRadius(LandmarkStyle style) {
        return switch (style) {
            case JUNGLE, ACACIA -> 3.1F;
            case OAK, BIRCH, CHERRY, DARK_FOREST, SWAMP, MUSHROOM -> 2.6F;
            case SPRUCE, SNOWY_SPRUCE -> 2.4F;
            case BAMBOO, CACTUS, ROCK, SNOW_MOUND, ICE_SPIKE, HOODOO -> 1.2F;
            // 草/枯枝这类小丛的影子收小（0.8 的方片比草本体大好几倍，几撮叠在一起
            // 还会互相闪烁）—— 2026-11-21 作者报「很大的正方形透明阴影」
            case GRASS, DEAD_BUSH -> 0.3F;
            case FLOWERS, SUNFLOWERS -> 0.5F;
            default -> 0.0F;
        };
    }

    // ── 地物模板 ────────────────────────────────────────────────────────

    private static void build(Builder b, LandmarkStyle style, int variant,
                              int leaf, int accent) {
        int leafTop = shade(leaf, 1.12F);
        int leafSide = shade(leaf, 0.72F);
        int accentTop = shade(accent, 1.10F);
        int accentSide = shade(accent, 0.76F);
        switch (style) {
            case OAK -> oak(b, variant, leafTop, leafSide);
            case BIRCH -> birch(b, variant, leafTop, leafSide);
            case DARK_FOREST -> darkForest(b, variant, leafTop, leafSide);
            case CHERRY -> cherry(b, variant, leafTop, leafSide, accentTop, accentSide);
            case JUNGLE -> jungle(b, variant, leafTop, leafSide);
            case SPRUCE -> spruce(b, variant, leafTop, leafSide, false);
            case SNOWY_SPRUCE -> spruce(b, variant, leafTop, leafSide, true);
            case ACACIA -> acacia(b, variant, leafTop, leafSide);
            case SWAMP -> swamp(b, variant, leafTop, leafSide, accent);
            case BAMBOO -> bamboo(b, variant, leafTop, leafSide, accentTop, accentSide);
            case CACTUS -> cactus(b, variant, accentTop);
            case MUSHROOM -> mushroom(b, variant, leaf, accent);
            case FLOWERS -> flower(b, variant, leaf, accent);
            case SUNFLOWERS -> sunflower(b, variant, leaf);
            case GRASS -> grass(b, variant, leaf, accent);
            case DEAD_BUSH -> deadBush(b, variant, leaf, accent);
            case CORAL -> coral(b, variant, leaf, accent);
            case SEA_GRASS -> seaGrass(b, variant, leaf);
            case LILY -> lily(b, variant, leaf, accent);
            case ICE_FLOE -> iceFloe(b, variant);
            case ICE_SPIKE -> iceSpike(b, variant);
            case ROCK -> rock(b, variant);
            case HOODOO -> hoodoo(b, variant);
            case SNOW_MOUND -> snowMound(b, variant);
        }
    }

    private static void trunk(Builder b, float height, int top, int side) {
        b.box(0.0F, 0.0F, 0.0F, 0.5F, 0.5F, height, top, side);
    }

    private static void oak(Builder b, int v, int lt, int ls) {
        int tt = shade(0x6A4A2A, 1.05F);
        int ts = shade(0x6A4A2A, 0.70F);
        // 树冠由几个互相错开的扁「叶团」组成：底层十字横铺，上层往一侧偏，
        // 不要每层都居中缩小 —— 居中缩小的叠法就是金字塔。
        switch (v % 4) {
            case 1 -> {
                trunk(b, 5.4F, tt, ts);
                float z = 2.7F;
                b.box(0.0F, 0.0F, z, 2.8F, 2.0F, 1.0F, lt, ls);
                b.box(0.0F, 0.0F, z, 2.0F, 2.8F, 1.0F, lt, ls);
                b.box(1.2F, 0.2F, z + 0.7F, 1.7F, 1.6F, 0.9F, lt, ls);
                b.box(-1.3F, -0.7F, z + 1.0F, 1.4F, 1.5F, 0.85F, lt, ls);
                b.box(0.3F, 0.2F, z + 1.7F, 1.6F, 1.5F, 0.8F, lt, ls);
            }
            case 2 -> {
                trunk(b, 3.4F, tt, ts);
                b.box(0.0F, 0.0F, 1.9F, 1.9F, 1.5F, 0.95F, lt, ls);
                b.box(0.7F, 0.2F, 2.4F, 1.5F, 1.3F, 0.9F, lt, ls);
                b.box(-0.7F, -0.4F, 2.8F, 1.3F, 1.2F, 0.8F, lt, ls);
            }
            case 3 -> {
                trunk(b, 4.8F, tt, ts);
                float z = 2.7F;
                b.box(0.0F, 0.0F, z, 3.6F, 2.6F, 1.0F, lt, ls);
                b.box(0.0F, 0.0F, z, 2.6F, 3.6F, 1.0F, lt, ls);
                b.box(-0.9F, 0.9F, z + 0.7F, 1.9F, 1.7F, 0.95F, lt, ls);
                b.box(1.1F, -0.8F, z + 1.0F, 1.7F, 1.8F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, z + 1.8F, 1.8F, 1.8F, 0.85F, lt, ls);
            }
            default -> {
                float th = 4.5F;
                trunk(b, th, tt, ts);
                float z = th * 0.52F;
                b.box(0.0F, 0.0F, z, 2.7F, 1.8F, 1.0F, lt, ls);
                b.box(0.0F, 0.0F, z, 1.8F, 2.7F, 1.0F, lt, ls);
                b.box(0.6F, -0.9F, z + 0.75F, 1.8F, 1.7F, 0.9F, lt, ls);
                b.box(-0.7F, 0.6F, z + 1.0F, 1.6F, 1.6F, 0.85F, lt, ls);
                b.box(0.0F, 0.0F, z + 1.8F, 1.5F, 1.5F, 0.8F, lt, ls);
            }
        }
    }

    private static void birch(Builder b, int v, int lt, int ls) {
        int tt = shade(0xD8D2C0, 1.04F);
        int ts = shade(0xA8A294, 0.92F);
        float th = 5.0F + (v % 3) * 0.45F;
        b.box(0.0F, 0.0F, 0.0F, 0.42F, 0.42F, th, tt, ts);
        b.box(0.0F, 0.0F, 1.4F, 0.46F, 0.46F, 0.22F, 0x3A3A32, 0x2A2A24);
        b.box(0.0F, 0.0F, 3.1F, 0.46F, 0.46F, 0.20F, 0x3A3A32, 0x2A2A24);
        float z = th * 0.55F;
        b.box(0.0F, 0.0F, z, 2.0F, 1.2F, 0.9F, lt, ls);
        b.box(0.0F, 0.0F, z, 1.2F, 2.0F, 0.9F, lt, ls);
        b.box(0.0F, 0.0F, z + 0.9F, 1.5F, 1.5F, 0.9F, lt, ls);
        b.box(0.0F, 0.0F, z + 1.7F, 0.9F, 0.9F, 0.7F, lt, ls);
    }

    /**
     * 黑森林：深色橡木 + <b>红蘑菇和白（棕）蘑菇</b>。
     *
     * <p>以前这里的巨大蘑菇一律是棕色的（0x9A6A4A），所以黑森林里根本没有红蘑菇。
     * 现在按变体分开：v%5==3 是红伞白点的红蘑菇，v%5==4 是棕蘑菇（伞缘提亮），其余是深色橡木。
     * 三种都占 1/5 上下，一片黑森林里两种大蘑菇都会出现。
     */
    private static void darkForest(Builder b, int v, int lt, int ls) {
        if (v % 5 == 3) {
            giantMushroom(b, 0xC8352E, 1.05F + (v % 2) * 0.12F, true);
            return;
        }
        if (v % 5 == 4) {
            giantMushroom(b, 0x9A6A4A, 0.95F + (v % 3) * 0.10F, false);
            return;
        }
        int tt = shade(0x3A2416, 1.05F);
        int ts = shade(0x3A2416, 0.70F);
        float th = 5.0F + (v % 3) * 0.35F;
        b.box(0.0F, 0.0F, 0.0F, 0.9F, 0.9F, th, tt, ts);
        // 深色橡木是「粗干 + 一顶很宽的平冠」，冠顶不能再一层层收成塔尖：
        // 几块大叶团在相近高度错开，最上面一块横向铺开收边。
        float z = th * 0.52F;
        b.box(0.0F, 0.0F, z, 4.0F, 2.8F, 1.1F, lt, ls);
        b.box(0.0F, 0.0F, z + 0.05F, 2.8F, 4.0F, 1.1F, lt, ls);
        b.box(2.4F, 0.5F, z + 0.8F, 2.0F, 2.2F, 1.0F, lt, ls);
        b.box(-2.2F, -0.9F, z + 0.9F, 1.9F, 2.1F, 1.0F, lt, ls);
        b.box(0.1F, 0.0F, z + 1.6F, 2.9F, 2.9F, 0.95F, lt, ls);
        b.box(0.6F, -0.4F, z + 2.4F, 1.9F, 1.9F, 0.8F, lt, ls);
        // 两根粗侧枝，别让树冠像凭空浮在干上
        b.box(1.4F, 0.0F, z - 0.9F, 1.2F, 0.35F, 0.45F, tt, ts);
        b.box(-1.3F, 0.2F, z - 0.4F, 1.1F, 0.32F, 0.42F, tt, ts);
    }

    private static void cherry(Builder b, int v, int lt, int ls, int at, int as) {
        int tt = shade(0x6A4238, 1.05F);
        int ts = shade(0x6A4238, 0.72F);
        switch (v % 4) {
            case 1 -> {
                b.box(0.0F, 0.0F, 0.0F, 0.42F, 0.42F, 5.4F, tt, ts);
                b.box(0.0F, 0.0F, 3.0F, 2.2F, 1.4F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 3.0F, 1.4F, 2.2F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 3.9F, 1.6F, 1.6F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 4.7F, 1.0F, 1.0F, 0.8F, lt, ls);
                droop4(b, at, as, 3.0F);
            }
            case 2 -> {
                b.box(0.0F, 0.0F, 0.0F, 0.45F, 0.45F, 3.8F, tt, ts);
                b.box(0.0F, 0.0F, 2.1F, 2.3F, 1.5F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 2.1F, 1.5F, 2.3F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 3.0F, 1.5F, 1.5F, 0.9F, lt, ls);
                b.box(2.0F, 0.1F, 0.0F, 0.35F, 0.35F, 2.6F, tt, ts);
                b.box(2.0F, 0.1F, 2.4F, 1.3F, 1.3F, 0.9F, lt, ls);
                b.box(2.0F, 0.1F, 3.2F, 0.8F, 0.8F, 0.7F, lt, ls);
                droop4(b, at, as, 2.1F);
            }
            case 3 -> {
                b.box(0.0F, 0.0F, 0.0F, 0.45F, 0.45F, 4.6F, tt, ts);
                b.box(0.0F, 0.0F, 2.4F, 3.4F, 2.4F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 2.4F, 2.4F, 3.4F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 3.4F, 2.2F, 2.2F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 4.2F, 1.2F, 1.2F, 0.8F, lt, ls);
                droop4(b, at, as, 2.4F);
            }
            default -> {
                b.box(0.0F, 0.0F, 0.0F, 0.45F, 0.45F, 4.4F, tt, ts);
                b.box(0.0F, 0.0F, 2.3F, 2.5F, 1.6F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 2.3F, 1.6F, 2.5F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 3.2F, 2.4F, 2.4F, 0.9F, lt, ls);
                b.box(0.0F, 0.0F, 4.1F, 1.3F, 1.3F, 0.8F, lt, ls);
                droop4(b, at, as, 2.3F);
            }
        }
    }

    private static void droop4(Builder b, int at, int as, float canopyBottom) {
        // 垂在树冠下沿的樱花团：贴着冠底、贴着树干，不要做成四块离体的浅色方砖。
        float z = canopyBottom - 0.55F;
        droop(b, 1.9F, 0.0F, z, at, as);
        droop(b, -1.9F, 0.0F, z, at, as);
        droop(b, 0.0F, 1.9F, z, at, as);
        droop(b, 0.0F, -1.9F, z + 0.1F, at, as);
    }

    private static void droop(Builder b, float x, float y, float z, int at, int as) {
        b.box(x, y, z, 0.34F, 0.34F, 0.72F, at, as);
    }

    private static void jungle(Builder b, int v, int lt, int ls) {
        int tt = shade(0x5A4028, 1.03F);
        int ts = shade(0x5A4028, 0.72F);
        float th = 6.0F + (v % 2) * 0.8F;
        b.box(0.0F, 0.0F, 0.0F, 0.9F, 0.9F, th, tt, ts);
        float z = th * 0.72F;
        b.box(0.0F, 0.0F, z, 3.5F, 3.5F, 1.1F, lt, ls);
        b.box(0.0F, 0.0F, z + 1.1F, 2.5F, 2.5F, 1.0F, lt, ls);
        b.box(0.0F, 0.0F, z + 2.1F, 1.5F, 1.5F, 0.9F, lt, ls);
        b.box(3.0F, 1.5F, z - 2.4F, 0.12F, 0.12F, 2.6F, ls, ls);
        b.box(-2.6F, -1.8F, z - 2.0F, 0.12F, 0.12F, 2.2F, ls, ls);
        b.box(1.4F, -3.0F, z - 2.6F, 0.12F, 0.12F, 2.8F, ls, ls);
    }

    private static void spruce(Builder b, int v, int lt, int ls, boolean snowy) {
        int tt = shade(0x4A3524, 1.03F);
        int ts = shade(0x4A3524, 0.70F);
        // 雪只压在叶团的顶面：顶面刷雪色、侧面仍是针叶绿。不再额外叠白色薄片，
        // 那样一层层白板看起来像白色金字塔。
        int topCol = snowy ? mix(lt, 0xFFFFFF, 0.78F) : lt;
        int sideCol = snowy ? mix(lt, 0xFFFFFF, 0.10F) : lt;
        float th = 5.8F + (v % 3) * 0.4F;
        b.box(0.0F, 0.0F, 0.0F, 0.36F, 0.36F, th, tt, ts);
        // 五层枝轮：每层是「中心方块 + 四个方向的细枝」，x/y 两个方向的枝长逐层交替，
        // 四角再加短枝团 —— 轮廓是锯齿星形，不是同心方框一层层缩小的金字塔。
        float z = 0.8F;
        float[] lens = {3.0F, 2.65F, 2.2F, 1.7F, 1.1F};
        for (int i = 0; i < lens.length; i++) {
            float w = lens[i] * (v % 3 == 2 ? 1.08F : 1.0F);
            float h = 0.56F + (i == 0 ? 0.10F : 0.0F);
            float lx = (i & 1) == 0 ? w : w * 0.58F;
            float ly = (i & 1) == 0 ? w * 0.58F : w;
            b.box(0.0F, 0.0F, z, 0.8F, 0.8F, h, topCol, sideCol);
            b.box(lx * 0.62F, 0.0F, z, lx * 0.38F, 0.32F, h, topCol, sideCol);
            b.box(-lx * 0.62F, 0.0F, z, lx * 0.38F, 0.32F, h, topCol, sideCol);
            b.box(0.0F, ly * 0.62F, z, 0.32F, ly * 0.38F, h, topCol, sideCol);
            b.box(0.0F, -ly * 0.62F, z, 0.32F, ly * 0.38F, h, topCol, sideCol);
            if (i < 4) {
                float d = w * 0.44F;
                b.box(d, d, z - 0.06F, 0.40F, 0.40F, h * 0.85F, topCol, sideCol);
                b.box(-d, -d, z - 0.06F, 0.38F, 0.38F, h * 0.85F, topCol, sideCol);
                b.box(-d, d, z - 0.02F, 0.34F, 0.34F, h * 0.75F, topCol, sideCol);
                b.box(d, -d, z - 0.02F, 0.34F, 0.34F, h * 0.75F, topCol, sideCol);
            }
            z += 0.86F;
        }
        // 树尖：细高一点，盖住露出来的树干
        b.box(0.0F, 0.0F, z - 0.12F, 0.44F, 0.44F, 1.35F, topCol, sideCol);
        b.box(0.0F, 0.0F, z + 1.15F, 0.24F, 0.24F, 0.55F, topCol, sideCol);
        if (snowy) {
            b.box(0.0F, 0.0F, z + 1.62F, 0.18F, 0.18F, 0.18F, 0xFFFFFF, 0xE8F0F4);
        }
    }

    private static void acacia(Builder b, int v, int lt, int ls) {
        int tt = shade(0x7A5A32, 1.05F);
        int ts = shade(0x7A5A32, 0.70F);
        b.box(0.0F, 0.0F, 0.0F, 0.4F, 0.4F, 3.2F, tt, ts);
        b.box(0.9F, 0.0F, 2.2F, 0.3F, 0.3F, 1.8F, tt, ts);
        b.box(0.9F, 0.0F, 3.8F, 3.2F, 2.2F, 0.7F, lt, ls);
        b.box(0.9F, 0.0F, 4.4F, 2.4F, 1.6F, 0.55F, lt, ls);
        b.box(-2.4F, -0.2F, 3.4F, 1.6F, 1.4F, 0.6F, lt, ls);
        b.box(-2.4F, -0.2F, 3.9F, 1.1F, 0.9F, 0.45F, lt, ls);
        if (v % 2 == 1) {
            b.box(2.6F, 0.6F, 3.0F, 1.4F, 1.2F, 0.6F, lt, ls);
        }
    }

    private static void swamp(Builder b, int v, int lt, int ls, int accent) {
        int tt = shade(0x4A3A24, 1.05F);
        int ts = shade(0x4A3A24, 0.72F);
        b.box(0.0F, 0.0F, 0.0F, 0.5F, 0.5F, 4.2F, tt, ts);
        b.box(0.85F, 0.0F, 0.0F, 0.3F, 0.3F, 0.7F, tt, ts);
        b.box(-0.85F, 0.0F, 0.0F, 0.3F, 0.3F, 0.7F, tt, ts);
        b.box(0.0F, 0.85F, 0.0F, 0.3F, 0.3F, 0.6F, tt, ts);
        b.box(0.0F, 0.0F, 2.7F, 2.5F, 1.6F, 0.9F, lt, ls);
        b.box(0.0F, 0.0F, 2.7F, 1.6F, 2.5F, 0.9F, lt, ls);
        b.box(0.0F, 0.0F, 3.6F, 2.2F, 2.2F, 0.8F, lt, ls);
        b.box(0.0F, 0.0F, 4.3F, 1.2F, 1.2F, 0.7F, lt, ls);
        b.box(2.2F, 0.0F, 2.2F, 0.08F, 0.08F, 2.0F, accent, accent);
    }

    private static void bamboo(Builder b, int v, int lt, int ls, int at, int as) {
        for (int j = 0; j < 4; j++) {
            float x = (j - 1.5F) * 0.55F + ((v >> j) & 1) * 0.1F;
            float y = ((j * 7) & 3) * 0.12F - 0.15F;
            float h = 4.0F + ((v * 3 + j) % 5) * 0.45F;
            b.box(x, y, 0.0F, 0.16F, 0.16F, h, 0x9FCB62, 0x5F8A32);
            b.box(x, y, h * 0.58F, 0.19F, 0.19F, 0.10F, 0x4F7A2A, 0x3A5A1E);
            b.box(x + 0.28F, y, h * 0.80F, 0.55F, 0.16F, 0.14F, lt, ls);
            if ((j & 1) == 0) {
                b.box(x - 0.25F, y, h * 0.90F, 0.45F, 0.14F, 0.12F, at, as);
            }
        }
    }

    /**
     * 仙人掌：主干分段收窄（底部粗、顶上有一点圆弧），侧面压两条深色棱，
     * 手臂是「先横出去一段、再竖起来」的肘形 —— 以前是一条等宽的柱子上插一根短柱。
     */
    private static void cactus(Builder b, int v, int at) {
        int ct = 0x5FA054;
        int cs = 0x2E6A32;
        int rib = 0x447E3A;
        b.box(0.0F, 0.0F, 0.0F, 0.52F, 0.52F, 1.15F, ct, cs);
        b.box(0.0F, 0.0F, 1.10F, 0.49F, 0.49F, 1.40F, ct, cs);
        b.box(0.0F, 0.0F, 2.45F, 0.43F, 0.43F, 0.72F, ct, cs);
        b.box(0.0F, 0.0F, 3.14F, 0.30F, 0.30F, 0.14F, shade(ct, 1.08F), cs);
        // 两条竖棱：让柱面不是一整块平色
        b.box(0.50F, 0.12F, 0.08F, 0.035F, 0.26F, 2.95F, rib, shade(rib, 0.78F));
        b.box(-0.50F, -0.12F, 0.08F, 0.035F, 0.26F, 2.95F, rib, shade(rib, 0.78F));
        int side = (v & 1) == 0 ? 1 : -1;
        // 主手臂：横出 + 竖起 + 圆头
        b.box(side * 0.60F, 0.0F, 1.42F, 0.22F, 0.24F, 0.24F, ct, cs);
        b.box(side * 0.80F, 0.0F, 1.60F, 0.23F, 0.23F, 1.22F, ct, cs);
        b.box(side * 0.80F, 0.0F, 2.79F, 0.16F, 0.16F, 0.12F, shade(ct, 1.06F), cs);
        if (v % 3 == 0) {
            // 另一侧一根更短的手臂
            b.box(-side * 0.56F, 0.10F, 0.95F, 0.20F, 0.22F, 0.22F, ct, cs);
            b.box(-side * 0.74F, 0.10F, 1.12F, 0.19F, 0.19F, 0.86F, ct, cs);
            b.box(-side * 0.74F, 0.10F, 1.94F, 0.13F, 0.13F, 0.10F, shade(ct, 1.06F), cs);
        }
        // 顶上一朵小花
        b.box(0.0F, 0.0F, 3.26F, 0.17F, 0.17F, 0.14F, shade(at, 1.10F), shade(at, 0.74F));
        b.box(0.0F, 0.0F, 3.36F, 0.07F, 0.07F, 0.06F, 0xF2E08A, 0xE0B030);
    }

    /**
     * 蘑菇岛的巨大蘑菇。{@code cap} 是伞盖色，{@code spots} = 红伞白点（红蘑菇才有白斑）。
     */
    private static void giantMushroom(Builder b, int cap, float k, boolean spots) {
        int ct = shade(cap, 1.06F);
        int cs = shade(cap, 0.70F);
        int rimDark = shade(cap, 0.50F);
        int stemTop = shade(0xE8DCC8, 1.02F);
        int stemSide = shade(0xC8B8A0, 0.92F);
        // 菌柄：底部外扩一点（蘑菇是「站」在地上的，不是一根等宽的圆柱）
        b.box(0.0F, 0.0F, 0.0F, 0.36F * k, 0.36F * k, 0.30F * k,
                shade(stemTop, 0.96F), shade(stemSide, 0.94F));
        b.box(0.0F, 0.0F, 0.26F * k, 0.29F * k, 0.29F * k, 2.15F * k, stemTop, stemSide);
        // 伞盖：四层由宽到窄收成圆顶，边缘压一圈暗色（菌褶）
        float[] w = {1.58F, 1.42F, 1.14F, 0.78F, 0.34F};
        float[] h = {0.30F, 0.26F, 0.24F, 0.22F, 0.20F};
        float z = 2.25F * k;
        b.box(0.0F, 0.0F, z - 0.10F * k, 1.20F * k, 1.20F * k, 0.14F * k,
                rimDark, shade(rimDark, 0.86F));
        for (int i = 0; i < w.length; i++) {
            b.box(0.0F, 0.0F, z, w[i] * k, w[i] * k, h[i] * k,
                    shade(ct, 1.0F - i * 0.03F), cs);
            z += h[i] * k * 0.92F;
        }
        if (spots) {
            // 红伞上的白斑：贴在每一层的顶面上，尺寸随层数收
            // 每一块都骑在那一层的顶面上（否则会被伞盖自己盖住，看不出来）
            b.box(-0.98F * k, 0.30F * k, 2.66F * k, 0.20F * k, 0.16F * k, 0.08F * k,
                    0xFFF6E8, 0xD8CCB8);
            b.box(0.82F * k, -0.46F * k, 2.66F * k, 0.17F * k, 0.20F * k, 0.08F * k,
                    0xFFF6E8, 0xD8CCB8);
            b.box(0.10F * k, 0.88F * k, 2.66F * k, 0.20F * k, 0.15F * k, 0.08F * k,
                    0xFFF6E8, 0xD8CCB8);
            b.box(-0.46F * k, -0.76F * k, 2.96F * k, 0.16F * k, 0.15F * k, 0.08F * k,
                    0xFFF6E8, 0xD8CCB8);
            b.box(0.60F * k, 0.42F * k, 2.96F * k, 0.14F * k, 0.13F * k, 0.08F * k,
                    0xFFF6E8, 0xD8CCB8);
            b.box(-0.12F * k, 0.02F * k, 3.24F * k, 0.14F * k, 0.13F * k, 0.08F * k,
                    0xFFF6E8, 0xD8CCB8);
        } else {
            // 棕蘑菇没有白斑，改用一圈浅色伞缘提亮轮廓
            b.box(0.0F, 0.0F, 2.28F * k, 1.62F * k, 1.62F * k, 0.10F * k,
                    mix(ct, 0xFFE8C8, 0.45F), cs);
        }
    }

    /**
     * 蘑菇岛：红蘑菇、棕蘑菇、还有一小丛普通蘑菇 —— 蘑菇岛本来就该两种大蘑菇都有。
     */
    private static void mushroom(Builder b, int v, int leaf, int accent) {
        switch (v % 3) {
            case 1 -> giantMushroom(b, 0x9A6A4A, 1.10F, false);
            case 2 -> {
                // 一小丛普通的红/棕蘑菇（菌盖小、菌柄短，成堆长在菌丝上）
                b.box(0.0F, 0.0F, 0.0F, 0.62F, 0.52F, 0.06F, 0xC8B49A, 0x9A8A70);
                float[][] small = {{-0.30F, -0.12F, 0.95F, 1}, {0.24F, 0.18F, 0.72F, 0},
                        {0.08F, -0.34F, 0.52F, 1}};
                for (float[] s : small) {
                    int cap = s[3] > 0.5F ? 0xC8352E : 0x9A6A4A;
                    float k = s[2];
                    b.box(s[0], s[1], 0.05F, 0.075F * k, 0.075F * k, 0.42F * k,
                            0xE8DCC8, 0xC8B8A0);
                    b.box(s[0], s[1], 0.40F * k, 0.30F * k, 0.30F * k, 0.16F * k,
                            shade(cap, 1.08F), shade(cap, 0.72F));
                    b.box(s[0], s[1], 0.52F * k, 0.17F * k, 0.17F * k, 0.12F * k,
                            shade(cap, 1.14F), shade(cap, 0.76F));
                    if (s[3] > 0.5F) {
                        b.box(s[0] - 0.13F * k, s[1], 0.56F * k, 0.055F * k, 0.045F * k,
                                0.04F * k, 0xFFF6E8, 0xD8CCB8);
                        b.box(s[0] + 0.11F * k, s[1] + 0.10F * k, 0.56F * k,
                                0.045F * k, 0.05F * k, 0.04F * k, 0xFFF6E8, 0xD8CCB8);
                    }
                }
            }
            default -> giantMushroom(b, 0xC8352E, 1.00F, true);
        }
    }

    /**
     * 一丛花：主花 + 一到两朵矮的，花瓣是四片围出来的（不是一块方砖），
     * 中间压一颗黄色花心。高度 0.85~1.25 格，明显高于草（草约 0.3 格）。
     */
    private static void flower(Builder b, int v, int leaf, int accent) {
        int petal = switch (v % 5) {
            case 1 -> 0xE8C84A;
            case 2 -> 0xF2F2F2;
            case 3 -> 0xC85A48;
            case 4 -> 0x9F7AE0;
            default -> accent;
        };
        int stem = shade(0x4C8B4F, 1.0F);
        int stemDark = shade(0x2A5A2A, 0.92F);
        float h = 0.82F + ((v * 7) % 5) * 0.09F;
        float sx = (v % 3 == 0 ? 0.06F : 0.0F);
        float sy = (v % 3 == 1 ? -0.06F : 0.0F);
        blossom(b, sx, sy, h, petal, 1.0F);
        // 叶片：一片横向、一片纵向，茎不空
        b.box(sx + 0.17F, sy, h * 0.28F, 0.15F, 0.035F, 0.05F, stem, shade(stem, 0.78F));
        b.box(sx, sy - 0.17F, h * 0.46F, 0.035F, 0.15F, 0.05F, stem, shade(stem, 0.78F));
        // 第二朵（矮一截，往另一边倒）
        if (v % 4 != 3) {
            float h2 = h * 0.72F;
            blossom(b, -0.30F, 0.22F, h2, shade(petal, 1.04F), 0.8F);
            b.box(-0.30F, 0.22F, 0.0F, 0.04F, 0.04F, h2, stem, stemDark);
        }
    }

    /** 一朵花：茎 + 四片花瓣 + 黄心。 */
    private static void blossom(Builder b, float x, float y, float h, int petal, float k) {
        int stem = shade(0x4C8B4F, 1.0F);
        int stemDark = shade(0x2A5A2A, 0.92F);
        int pt = shade(petal, 1.10F);
        int ps = shade(petal, 0.76F);
        b.box(x, y, 0.0F, 0.045F * k, 0.045F * k, h, stem, stemDark);
        float r = 0.13F * k;
        float w = 0.10F * k;
        b.box(x + r, y, h, w, w, 0.10F * k, pt, ps);
        b.box(x - r, y, h, w, w, 0.10F * k, pt, ps);
        b.box(x, y + r, h, w, w, 0.10F * k, pt, ps);
        b.box(x, y - r, h, w, w, 0.10F * k, pt, ps);
        b.box(x, y, h + 0.02F, 0.075F * k, 0.075F * k, 0.08F * k, 0xF2E08A, 0xE0B030);
    }

                    private static void sunflower(Builder b, int v, int leaf) {
        int stem = 0x4C8B4F;
        int stemDark = 0x2A5A2A;
        float h = 1.9F + ((v * 3) % 4) * 0.18F;
        b.box(0.0F, 0.0F, 0.0F, 0.08F, 0.08F, h, stem, stemDark);
        b.box(-0.25F, 0.0F, h * 0.45F, 0.25F, 0.05F, 0.12F, stem, stemDark);
        b.box(0.25F, 0.0F, h * 0.62F, 0.25F, 0.05F, 0.12F, stem, stemDark);
        b.box(0.0F, 0.0F, h, 0.6F, 0.58F, 0.26F,
                shade(0xE8C84A, 1.08F), shade(0xE8C84A, 0.76F));
        b.box(0.0F, 0.0F, h + 0.18F, 0.28F, 0.26F, 0.18F, 0x8A5A2A, 0x5A3A1A);
    }
        private static void grass(Builder b, int v, int leaf, int accent) {
        int root = shade(leaf, 0.66F);
        int blade = leaf;
        int tip = shade(leaf, 1.24F);
        int n = 15;
        for (int j = 0; j < n; j++) {
            // 叶片朝向只有「沿 x 铺」和「沿 y 铺」两种（模板是轴对齐盒子），
            // 一圈圈的散开靠「离中心的距离 + 往外倒的方向」凑出来。
            boolean alongX = ((j + v) & 1) == 0;
            // 外圈矮、内圈高：整丛像一撮往上收的草，而不是一圈往外趴的蟹爪
            int ring = j % 3;
            float spread = ring == 0 ? 0.05F : (ring == 1 ? 0.125F : 0.20F);
            float dir = ((j & 4) == 0) ? 1.0F : -1.0F;
            float side = ((((j * 5 + v) % 5) - 2.0F)) * 0.048F;
            float h = (ring == 0 ? 0.30F : (ring == 1 ? 0.24F : 0.185F))
                    + ((j * 7 + v * 3) % 4) * 0.020F;
            float wide = 0.028F + ((j & 1) == 0 ? 0.009F : 0.0F);
            float thin = 0.009F;
            // 只倒一点点：倒太多就成了「一圈横着伸出去」的爪子
            float lean = 0.012F + ((j * 3) % 3) * 0.009F;
            float x0 = alongX ? side : dir * spread;
            float y0 = alongX ? dir * spread : side;
            float hx = alongX ? thin : wide;
            float hy = alongX ? wide : thin;
            float dx = alongX ? 0.0F : dir * lean;
            float dy = alongX ? dir * lean : 0.0F;
            // 下段：直立、带着根部的深色
            b.box(x0, y0, 0.0F, hx, hy, h * 0.62F, blade, root);
            // 上段：微微外倾、收窄，顶面提亮（叶尖受光）
            b.box(x0 + dx * 0.6F, y0 + dy * 0.6F, h * 0.58F,
                    hx * 0.84F, hy * 0.84F, h * 0.30F, shade(blade, 1.08F), blade);
            b.box(x0 + dx, y0 + dy, h * 0.84F,
                    hx * 0.5F, hy * 0.5F, h * 0.18F, tip, shade(blade, 0.94F));
        }
        // 根部贴地的短叶：薄薄一圈，草根不是空的（不能太长，否则像「翅膀」）
        for (int j = 0; j < 4; j++) {
            boolean alongX = (j & 1) == 0;
            float off = (j < 2 ? 0.10F : -0.10F);
            b.box(alongX ? 0.0F : off, alongX ? off : 0.0F, 0.0F,
                    alongX ? 0.13F : 0.026F, alongX ? 0.026F : 0.13F, 0.045F,
                    shade(leaf, 0.86F), shade(leaf, 0.58F));
        }
        if (v % 4 == 0) {
            // 偶尔一两朵极小的野花点缀（远看只是一点颜色）
            b.box(0.14F, 0.05F, 0.24F, 0.026F, 0.026F, 0.055F, accent, shade(accent, 0.75F));
        }
    }
            /**
     * 枯枝：<b>一棵只有枝干、没有叶子的小树</b>。
     *
     * <p>以前是「三根一样粗的竖棍 + 几根横枝」，远看像一把筷子插在地上，完全不像树。
     * 现在从一根主干往上分三级叉：每级分两根、越往上越细越短、并往两边斜出去，
     * 末梢只留一点点更细的枝尖 —— 轮廓就是一棵落叶后的小树。
     *
     * <p>模板只有轴对齐盒子，所以「斜枝」是几段很短的小盒子错位叠出来的（每段 0.03～0.05 格），
     * 远看是一条斜线，不会露出台阶。
     */
    private static void deadBush(Builder b, int v, int leaf, int accent) {
        int lit = shade(accent, 1.02F);
        int dark = shade(leaf, 0.62F);
        int fine = shade(leaf, 0.46F);
        float lean = ((v % 3) - 1) * 0.030F;
        // 主干：四段，越往上越细
        float x = 0.0F;
        float y = 0.0F;
        float z = 0.0F;
        float thick = 0.058F;
        for (int i = 0; i < 4; i++) {
            float h = 0.15F + (i == 0 ? 0.04F : 0.0F);
            b.box(x, y, z, thick, thick, h, lit, dark);
            z += h * 0.90F;
            x += lean;
            y += lean * 0.35F;
            thick *= 0.84F;
        }
        // 三级分叉：中下部三根大枝 + 顶端两根
        float dirA = (v & 1) == 0 ? 1.0F : -1.0F;
        twig(b, x * 0.50F, y * 0.50F, 0.26F, dirA, 0.25F, 0.40F, 0.033F, 1, v + 3, lit, dark, fine);
        twig(b, x * 0.70F, y * 0.70F, 0.38F, -dirA, -0.30F, 0.36F, 0.030F, 1, v + 5, lit, dark, fine);
        twig(b, x * 0.25F, y * 0.25F, 0.52F, dirA * 0.90F, -0.15F, 0.32F, 0.027F, 1, v + 7, lit, dark, fine);
        twig(b, x * 0.40F, y * 0.40F, 0.64F, -dirA * 0.75F, 0.45F, 0.28F, 0.024F, 1, v + 11, lit, dark, fine);
        twig(b, x, y, z, dirA * 0.30F, -dirA * 0.30F, 0.22F, 0.020F, 2, v + 17, lit, dark, fine);
        // 根部两段断枝
        b.box(0.24F, 0.16F, 0.0F, 0.09F, 0.014F, 0.014F, dark, fine);
        b.box(-0.20F, -0.14F, 0.0F, 0.014F, 0.08F, 0.014F, dark, fine);
    }

    /**
     * 一根斜枝：{@code segs} 段小盒子沿 (ux, uy, 向上) 推进，末端按 {@code depth} 再分两根。
     *
     * <p>方向每段归一化一次，否则子枝会越走越斜、最后横躺在地上。
     */
    private static void twig(Builder b, float x, float y, float z,
                             float ux, float uy, float len, float thick, int depth, int seed,
                             int lit, int dark, int fine) {
        int segs = 3;
        float stepH = len / segs * 0.88F;
        float stepL = len / segs * 0.40F;
        for (int s = 0; s < segs; s++) {
            b.box(x, y, z, thick, thick, stepH, lit, dark);
            x += ux * stepL;
            y += uy * stepL;
            z += stepH * 0.92F;
            thick *= 0.86F;
        }
        if (depth <= 0) {
            b.box(x, y, z, thick * 0.55F, thick * 0.55F, 0.045F, fine, fine);
            return;
        }
        // 两个子枝：沿水平法线左右分开，一根长一根短
        float nx = -uy;
        float ny = ux;
        float a = (seed & 1) == 0 ? 1.0F : -1.0F;
        float lenA = len * 0.62F;
        float lenB = len * 0.48F;
        twig(b, x, y, z, ux * 0.50F + nx * a * 0.72F, uy * 0.50F + ny * a * 0.72F,
                lenA, thick, depth - 1, seed + 1, lit, dark, fine);
        twig(b, x, y, z, ux * 0.50F - nx * a * 0.55F, uy * 0.50F - ny * a * 0.55F,
                lenB, thick, depth - 1, seed + 2, lit, dark, fine);
    }
            private static void coral(Builder b, int v, int leaf, int accent) {
        int body = shade(accent, 1.02F);
        int bodyDark = shade(accent, 0.64F);
        int alt = shade(leaf, 0.96F);
        int altDark = shade(leaf, 0.60F);
        int tip = mix(0xFFE0B0, accent, 0.30F);
        int tipSide = shade(tip, 0.74F);
        int rock = mix(shade(leaf, 0.58F), 0x9A8A6E, 0.55F);
        switch (v % 4) {
            case 1 -> {
                // 桌面珊瑚：一根短柄撑起一块宽扁的板，板边挂几块碎边。
                // 小尺寸下轮廓最清楚 —— 一「朵」平顶的珊瑚礁
                b.box(0.0F, 0.0F, 0.0F, 0.26F, 0.22F, 0.10F, rock, shade(rock, 0.66F));
                b.box(0.0F, 0.0F, 0.08F, 0.13F, 0.12F, 0.52F, body, bodyDark);
                b.box(0.0F, 0.0F, 0.56F, 0.74F, 0.62F, 0.12F, mix(body, alt, 0.28F),
                        shade(body, 0.70F));
                b.box(0.04F, 0.02F, 0.66F, 0.46F, 0.38F, 0.10F, mix(body, tip, 0.28F),
                        shade(body, 0.76F));
                // 板边碎口
                b.box(-0.70F, 0.20F, 0.54F, 0.14F, 0.20F, 0.09F, alt, altDark);
                b.box(0.56F, -0.48F, 0.54F, 0.18F, 0.14F, 0.09F, alt, altDark);
                b.box(0.18F, 0.62F, 0.54F, 0.22F, 0.12F, 0.08F, body, bodyDark);
                b.box(-0.08F, 0.0F, 0.76F, 0.09F, 0.08F, 0.10F, tip, tipSide);
            }
            case 2 -> {
                // 脑珊瑚：六层平滑收窄的小圆丘（层高一致、每层只收一点），侧面贴几块瘤状凸起
                float[] w = {0.52F, 0.47F, 0.41F, 0.34F, 0.25F, 0.15F};
                float[] ox = {0.0F, 0.02F, -0.02F, 0.02F, -0.01F, 0.0F};
                float[] oy = {0.0F, -0.02F, 0.02F, -0.01F, 0.02F, 0.0F};
                float z = 0.0F;
                for (int i = 0; i < w.length; i++) {
                    float k = 1.0F + i * 0.012F;
                    b.box(ox[i], oy[i], z, w[i], w[i] * 0.92F, 0.16F,
                            shade(mix(alt, body, 0.22F), k), shade(alt, 0.60F));
                    z += 0.145F;
                }
                b.box(0.0F, 0.0F, z - 0.02F, 0.09F, 0.085F, 0.09F, tip, tipSide);
                // 侧面瘤状凸起（脑纹的感觉）
                b.box(0.50F, 0.14F, 0.10F, 0.09F, 0.12F, 0.14F, mix(alt, body, 0.35F),
                        altDark);
                b.box(-0.48F, -0.12F, 0.24F, 0.08F, 0.12F, 0.13F, mix(alt, body, 0.35F),
                        altDark);
                b.box(0.14F, -0.48F, 0.06F, 0.12F, 0.08F, 0.13F, mix(alt, body, 0.35F),
                        altDark);
                b.box(-0.14F, 0.46F, 0.34F, 0.11F, 0.07F, 0.11F, mix(alt, body, 0.35F),
                        altDark);
            }
            case 3 -> {
                // 管珊瑚：粗细不同的管子，管口压一圈深色、里面一点亮色
                b.box(0.0F, 0.0F, 0.0F, 0.40F, 0.34F, 0.10F, rock, shade(rock, 0.66F));
                float[][] tubes = {{-0.22F, -0.10F, 0.115F, 1.20F}, {0.06F, 0.04F, 0.130F, 1.60F},
                        {0.28F, -0.14F, 0.095F, 0.95F}, {-0.08F, 0.24F, 0.085F, 0.74F},
                        {0.20F, 0.22F, 0.070F, 0.52F}};
                for (int i = 0; i < tubes.length; i++) {
                    float x = tubes[i][0];
                    float y = tubes[i][1];
                    float r = tubes[i][2];
                    float h = tubes[i][3];
                    int c = (i & 1) == 0 ? body : alt;
                    b.box(x, y, 0.08F, r, r, h, c, shade(c, 0.68F));
                    b.box(x, y, 0.08F + h - 0.03F, r * 1.14F, r * 1.14F, 0.06F,
                            shade(c, 0.40F), shade(c, 0.32F));
                    b.box(x, y, 0.08F + h + 0.02F, r * 0.60F, r * 0.60F, 0.04F,
                            shade(c, 1.12F), shade(c, 0.80F));
                }
            }
            default -> {
                // 鹿角珊瑚：一根主干分两杈、杈上再分细枝，枝尖是稍宽的亮色小灯泡。
                // 每一段都接在上一段的顶端（模型只有轴对齐盒子，「分叉」靠错位叠出来）
                b.box(0.0F, 0.0F, 0.0F, 0.26F, 0.22F, 0.09F, rock, shade(rock, 0.66F));
                b.box(0.0F, 0.0F, 0.07F, 0.075F, 0.070F, 0.52F, body, bodyDark);
                b.box(-0.15F, 0.02F, 0.54F, 0.062F, 0.058F, 0.52F, body, bodyDark);
                b.box(0.14F, -0.02F, 0.50F, 0.060F, 0.056F, 0.44F, alt, altDark);
                b.box(-0.23F, 0.03F, 1.00F, 0.046F, 0.043F, 0.40F, alt, altDark);
                b.box(0.21F, -0.03F, 0.90F, 0.043F, 0.040F, 0.34F, body, bodyDark);
                b.box(-0.09F, 0.08F, 0.74F, 0.036F, 0.033F, 0.30F, body, bodyDark);
                // 枝尖
                b.box(-0.23F, 0.03F, 1.38F, 0.056F, 0.052F, 0.10F, tip, tipSide);
                b.box(0.21F, -0.03F, 1.22F, 0.050F, 0.047F, 0.09F, tip, tipSide);
                b.box(-0.09F, 0.08F, 1.02F, 0.044F, 0.041F, 0.08F, tip, tipSide);
            }
        }
    }
        private static void seaGrass(Builder b, int v, int leaf) {
        int deep = mix(leaf, 0x1B4A46, 0.45F);
        int base = shade(leaf, 0.80F);
        int tip = shade(leaf, 1.22F);
        int n = 7;
        for (int j = 0; j < n; j++) {
            float x = (((j * 5 + v * 3) % 7) - 3.0F) * 0.070F;
            float y = (((j * 3 + v * 5) % 7) - 3.0F) * 0.066F;
            float h = 0.85F + ((j * 7 + v) % 5) * 0.22F;
            float w = 0.050F + ((j & 1) == 0 ? 0.014F : 0.0F);
            float sway = (((j + v) % 3) - 1.0F) * 0.085F;
            boolean alongX = ((j + v) & 1) == 0;
            float hx = alongX ? 0.011F : w;
            float hy = alongX ? w : 0.011F;
            float dx = alongX ? 0.0F : sway;
            float dy = alongX ? sway : 0.0F;
            // 四段：下段深（水底光弱）、往上越来越亮，每段左右摆一下（像被水流带着）
            b.box(x, y, 0.0F, hx, hy, h * 0.36F, base, deep);
            b.box(x + dx * 0.5F, y + dy * 0.5F, h * 0.34F, hx, hy, h * 0.32F,
                    shade(leaf, 0.94F), shade(leaf, 0.66F));
            b.box(x + dx, y + dy, h * 0.64F, hx * 0.92F, hy * 0.92F, h * 0.24F, tip,
                    shade(leaf, 0.84F));
            b.box(x + dx * 1.4F, y + dy * 1.4F, h * 0.86F, hx * 0.72F, hy * 0.72F,
                    h * 0.16F, shade(tip, 1.06F), shade(leaf, 0.78F));
        }
    }
    /**
     * 睡莲：两片浮叶（不是两块方砖）+ 一朵立在叶边的花。
     * 叶片做出缺口（两块错开叠一下），水面上的东西才不像「贴了两块绿豆腐」。
     */
    private static void lily(Builder b, int v, int leaf, int accent) {
        int pad = shade(leaf, 1.04F);
        int padDark = shade(leaf, 0.66F);
        // 主叶：两侧各切一刀，中间留缺口
        b.box(-0.18F, 0.0F, 0.0F, 0.66F, 0.74F, 0.06F, pad, padDark);
        b.box(0.30F, 0.30F, 0.0F, 0.42F, 0.30F, 0.06F, pad, padDark);
        b.box(0.30F, -0.30F, 0.0F, 0.42F, 0.30F, 0.06F, pad, padDark);
        b.box(0.02F, 0.0F, 0.0F, 0.10F, 0.16F, 0.03F, padDark, shade(leaf, 0.52F));
        // 旁边一片小一点的叶子
        b.box(1.10F, 0.46F, 0.0F, 0.44F, 0.40F, 0.05F, pad, padDark);
        b.box(1.34F, 0.46F, 0.0F, 0.16F, 0.24F, 0.02F, padDark, shade(leaf, 0.52F));
        // 花：四片花瓣围一圈 + 黄心
        if (v % 2 == 0) {
            float fx = -0.34F;
            float fy = -0.28F;
            b.box(fx, fy, 0.05F, 0.10F, 0.10F, 0.16F, shade(accent, 1.08F),
                    shade(accent, 0.78F));
            b.box(fx - 0.11F, fy, 0.16F, 0.09F, 0.07F, 0.10F, 0xFFE6F0, 0xD8B8C8);
            b.box(fx + 0.11F, fy, 0.16F, 0.09F, 0.07F, 0.10F, 0xFFE6F0, 0xD8B8C8);
            b.box(fx, fy - 0.11F, 0.16F, 0.07F, 0.09F, 0.10F, 0xFFE6F0, 0xD8B8C8);
            b.box(fx, fy + 0.11F, 0.16F, 0.07F, 0.09F, 0.10F, 0xFFE6F0, 0xD8B8C8);
            b.box(fx, fy, 0.24F, 0.05F, 0.05F, 0.04F, 0xFFD24A, 0xE0B030);
        } else {
            // 只有叶子的那种：叶心立一个小骨朵
            b.box(0.0F, 0.0F, 0.05F, 0.07F, 0.07F, 0.18F, shade(accent, 1.05F),
                    shade(accent, 0.72F));
            b.box(0.0F, 0.0F, 0.20F, 0.13F, 0.12F, 0.10F, 0xFFDDEB, 0xD8B8C8);
        }
    }

        private static void iceFloe(Builder b, int v) {
        int top = 0xEAF6FF;
        int side = 0xBFD8E8;
        int edge = 0xFFFFFF;
        // 浮冰：一块不规则的主冰 + 几块碎冰，边上有翘起的一圈白冰（不是一块中间发亮的白板）
        b.box(0.0F, 0.0F, 0.0F, 1.05F, 0.85F, 0.16F, top, side);
        b.box(0.75F, 0.30F, 0.0F, 0.45F, 0.40F, 0.13F, top, side);
        b.box(-0.55F, 0.45F, 0.0F, 0.34F, 0.30F, 0.11F, top, side);
        b.box(-0.25F, -0.60F, 0.0F, 0.50F, 0.26F, 0.10F, top, side);
        b.box(0.0F, -0.82F, 0.14F, 0.70F, 0.09F, 0.07F, edge, 0xD8E8F4);
        b.box(-0.98F, 0.10F, 0.13F, 0.09F, 0.60F, 0.06F, edge, 0xD8E8F4);
        if (v % 2 == 1) {
            b.box(1.32F, -0.42F, 0.0F, 0.26F, 0.24F, 0.10F, top, side);
        }
    }
        /**
     * 冰刺：<b>一路收窄的尖柱</b>（不是等宽的柱子顶个小尖）。
     * 五段从粗到细，每段都往里收一点，最上面只剩一条白尖 —— 远看是一根冰针。
     */
    private static void iceSpike(Builder b, int v) {
        int top = 0xE2F3FF;
        int side = 0x9AC6E6;
        int bright = 0xFFFFFF;
        float[] hx = {0.60F, 0.46F, 0.33F, 0.20F, 0.09F};
        float[] hh = {1.30F, 1.15F, 0.95F, 0.70F, 0.40F};
        float z = 0.0F;
        float drift = (v % 2 == 0 ? 0.03F : -0.03F);
        for (int i = 0; i < hx.length; i++) {
            float c = drift * i;
            b.box(c, -c * 0.6F, z, hx[i], hx[i], hh[i],
                    i >= 3 ? bright : top, i >= 3 ? 0xD2E8F6 : side);
            z += hh[i] * 0.94F;
        }
        // 侧刺（同样一路收窄）
        float sx = 1.02F;
        float sy = 0.22F;
        float[] shx = {0.40F, 0.28F, 0.15F, 0.06F};
        float[] shh = {0.95F, 0.80F, 0.55F, 0.30F};
        z = 0.0F;
        for (int i = 0; i < shx.length; i++) {
            b.box(sx, sy, z, shx[i], shx[i], shh[i], i >= 2 ? bright : top,
                    i >= 2 ? 0xD2E8F6 : side);
            z += shh[i] * 0.94F;
        }
        // 第三根小的
        float tx = (v % 2 == 0) ? -0.88F : -0.76F;
        float ty = (v % 2 == 0) ? -0.40F : 0.56F;
        b.box(tx, ty, 0.0F, 0.26F, 0.26F, 0.95F, top, side);
        b.box(tx, ty, 0.90F, 0.15F, 0.15F, 0.70F, top, side);
        b.box(tx, ty, 1.55F, 0.07F, 0.07F, 0.40F, bright, 0xD2E8F6);
        // 底部碎冰
        b.box(0.52F, -0.52F, 0.0F, 0.20F, 0.18F, 0.26F, top, side);
        b.box(-0.58F, 0.48F, 0.0F, 0.16F, 0.15F, 0.18F, top, side);
    }
                    private static void rock(Builder b, int v) {
        int top = 0xA8A69E;
        int side = 0x7E7C74;
        int dark = 0x5A5852;
        int moss = 0x6E7A56;
        float k = 0.92F + (v % 3) * 0.06F;
        // 主石：三块斜着叠上去（越往上越小、越往一边偏），中间那块最高 ——
        // 三层等高、同心的叠法在等轴下就是一张石头桌子。
        b.box(0.00F, 0.00F, 0.00F, 0.50F * k, 0.42F * k, 0.24F,
                shade(top, 0.95F), side);
        b.box(0.06F * k, -0.04F * k, 0.20F, 0.46F * k, 0.41F * k, 0.40F,
                top, shade(side, 1.05F));
        b.box(-0.09F * k, 0.07F * k, 0.57F, 0.29F * k, 0.25F * k, 0.24F,
                shade(top, 1.07F), shade(side, 1.06F));
        // 旁边另起一块矮一点的侧峰，轮廓不居中
        b.box(0.36F * k, 0.14F * k, 0.16F, 0.20F * k, 0.18F * k, 0.30F,
                shade(top, 0.98F), side);
        // 侧面削一块暗断面
        b.box(-0.40F * k, 0.04F * k, 0.0F, 0.13F * k, 0.26F * k, 0.50F, side, dark);
        // 脚边碎石
        b.box(0.58F * k, 0.28F, 0.0F, 0.19F * k, 0.16F, 0.16F, shade(top, 0.92F), side);
        b.box(-0.58F * k, -0.28F, 0.0F, 0.14F * k, 0.12F, 0.10F, side, dark);
        if (v % 2 == 1) {
            b.box(0.26F, -0.60F * k, 0.0F, 0.12F * k, 0.11F, 0.09F, side, dark);
        }
        // 顶面一点苔
        if (v % 3 == 0) {
            b.box(0.02F, 0.02F, 0.80F, 0.17F * k, 0.13F * k, 0.035F, moss, shade(moss, 0.68F));
            b.box(0.36F, 0.13F, 0.45F, 0.09F * k, 0.08F * k, 0.03F, moss, shade(moss, 0.68F));
        }
    }
    private static void hoodoo(Builder b, int v) {
        int[] bands = {0xC87A4A, 0xB8683A, 0xD89A6A, 0xA85A32, 0xE0B080};
        float[] widths = {0.8F, 0.62F, 0.72F, 0.5F, 0.38F};
        float z = 0.0F;
        for (int i = 0; i < 5; i++) {
            float h = 0.9F + ((v + i) % 3) * 0.25F;
            int c = bands[(v + i) % bands.length];
            b.box(0.0F, 0.0F, z, widths[i], widths[i], h,
                    shade(c, 1.08F), shade(c, 0.72F));
            z += h;
        }
        b.box(0.0F, 0.0F, z, 0.65F, 0.65F, 0.25F,
                shade(0xE0C090, 1.0F), shade(0xC0A070, 0.8F));
    }

                    /**
     * 雪堆：<b>一坨错位的雪 + 一片雪脚</b>。
     *
     * <p>以前是六层「同心、等距缩小」的白盒子，等轴下就是一摞盘子 / 一座白色金字塔。
     * 现在主体只有三块：底下宽、中间鼓、顶上一小块偏在一边；侧面再挑两块「雪檐」
     * （薄薄伸出一点），轮廓才是一坨被风吹出来的雪。
     */
    private static void snowMound(Builder b, int v) {
        int top = 0xFFFFFF;
        int side = 0xCFE1F2;
        int blue = 0xA9C2DE;
        // 雪脚：薄薄一片，比主体宽
        b.box(0.0F, 0.0F, 0.0F, 0.64F, 0.56F, 0.09F, top, blue);
        // 主体三块：越往上越小、并往一边偏
        b.box(0.0F, 0.0F, 0.06F, 0.46F, 0.40F, 0.34F, top, side);
        b.box(-0.09F, 0.05F, 0.37F, 0.34F, 0.30F, 0.28F, top, side);
        b.box(0.07F, -0.06F, 0.62F, 0.21F, 0.19F, 0.19F, top, blue);
        // 雪檐：从侧面伸出的两片薄雪，打散「圆锥」轮廓
        b.box(0.30F, 0.08F, 0.20F, 0.20F, 0.15F, 0.07F, top, blue);
        b.box(-0.26F, -0.20F, 0.34F, 0.17F, 0.14F, 0.06F, top, blue);
        // 脚边碎雪
        b.box(0.56F, 0.26F, 0.0F, 0.18F, 0.15F, 0.07F, top, blue);
        b.box(-0.52F, -0.26F, 0.0F, 0.16F, 0.13F, 0.06F, top, blue);
        if (v % 2 == 0) {
            b.box(-0.10F, 0.50F, 0.0F, 0.15F, 0.12F, 0.05F, top, blue);
        }
    }
    // ── 村庄 ────────────────────────────────────────────────────────────

    private record Palette(int wall, int wallDark, int trim, int trimDark,
                           int base, int baseDark, int roof, int roofDark,
                           int glass, int accent, boolean flatRoof, boolean snow) {
    }

    private static Palette palette(VillageType type) {
        return switch (type) {
            case DESERT -> new Palette(0xD8C29A, 0xB8A070, 0xC0A878, 0xA88A58,
                    0xC8B48A, 0xA89068, 0xB89A68, 0x9A7E50,
                    0x2A2A2E, 0xE08A3A, true, false);
            case SAVANNA -> new Palette(0xC8784A, 0x9A5A32, 0x5A3A1A, 0x3A2410,
                    0x8A7A5A, 0x6A5A40, 0xA8682E, 0x8A4E20,
                    0x9EC8E8, 0xC8742E, true, false);
            case TAIGA -> new Palette(0x8A6A4A, 0x6A4E34, 0x3A2A1A, 0x241A10,
                    0x77726A, 0x5A554E, 0x5A3A2A, 0x40261C,
                    0x9EC8E8, 0xFFD24A, false, false);
            case SNOWY -> new Palette(0x7A5A3E, 0x5A4028, 0x3A2A1A, 0x241A10,
                    0x8A8A86, 0x6A6A66, 0xF2F6FA, 0xD8E4EC,
                    0x9EC8E8, 0xFFD24A, false, true);
            default -> new Palette(0xC8AA7A, 0xA88A5E, 0x5A3A22, 0x3A2414,
                    0x8A8A86, 0x6A6A66, 0x9A6238, 0x7A4628,
                    0x9EC8E8, 0xFFD24A, false, false);
        };
    }

    /**
     * 一个村庄模板 = <b>一栋放大的经典村屋</b>。
     *
     * <p>以前是「平底 + 三四栋房 + 井 + 土路 + 农田」，缩到沙盘上只是一块平底上散着几个小点，
     * 既看不出一栋房子，又抢了地形。现在整座村庄只用一栋够大的房子代表，门廊/烟囱/门灯都保留，
     * 不同群系换材质和屋顶，一眼能认出「这里是村庄」。
     */
    static Model village(VillageType type, int variant) {
        int v = Math.floorMod(variant, 4);
        int key = type.ordinal() * 4 + v;
        Model model = VILLAGE_CACHE.get(key);
        if (model != null) return model;
        Builder builder = new Builder();
        buildVillage(builder, palette(type), v, type);
        model = builder.build();
        VILLAGE_CACHE.put(key, model);
        return model;
    }

    private static void buildVillage(Builder b, Palette p, int v, VillageType type) {
        // 体型按群系分开：沙漠/稀树草原是宽扁的平顶房，针叶林/雪原是更陡的坡顶，
        // 平原是最常见的双坡大屋。三种变体 = 小屋 / 长屋 / 两层。
        float w;
        float d;
        float wallH;
        switch (type) {
            case DESERT -> {
                w = 13.0F;
                d = 9.5F;
                wallH = 4.0F;
            }
            case SAVANNA -> {
                w = 14.0F;
                d = 9.5F;
                wallH = 4.0F;
            }
            case TAIGA -> {
                w = 14.0F;
                d = 10.0F;
                wallH = 4.2F;
            }
            case SNOWY -> {
                w = 14.0F;
                d = 10.0F;
                wallH = 4.2F;
            }
            default -> {
                w = 15.0F;
                d = 10.5F;
                wallH = 4.2F;
            }
        }
        if (v == 1) {
            w += 2.0F;
        } else if (v == 3) {
            // 宽屋：进深更大、矮一点，和长屋/两层区分开
            w -= 1.0F;
            d += 2.0F;
        }
        if (v == 2) wallH += 1.3F;
        house(b, 0.0F, 0.0F, w, d, wallH, v == 2 ? 2 : 0, p, type);

        float hy = d * 0.5F;
        // 门廊：两根原木柱 + 小披檐。雪原/针叶林用深色原木，沙漠用砂岩，
        // 稀树草原用金合欢，玩家远远看轮廓和颜色就能分。
        for (float sx : new float[]{-2.7F, 2.7F}) {
            b.box(sx, hy + 1.6F, 0.0F, 0.28F, 0.28F, 3.3F, p.trim, p.trimDark);
        }
        b.box(0.0F, hy + 1.6F, 3.3F, 3.5F, 1.8F, 0.45F, p.roof, p.roofDark);
        b.box(0.0F, hy + 1.6F, 3.05F, 3.0F, 1.5F, 0.18F, p.roofDark,
                shade(p.roofDark, 0.82F));
        for (float sx : new float[]{-1.6F, 1.6F}) {
            b.box(sx, hy + 0.45F, 0.0F, 0.3F, 0.3F, 0.55F, p.base, p.baseDark);
            b.box(sx, hy + 0.45F, 0.5F, 0.36F, 0.36F, 0.35F, p.accent,
                    shade(p.accent, 0.72F));
        }
        switch (type) {
            case DESERT -> {
                // 平顶女儿墙上的小垛口 + 门口的砂岩雨棚：一眼是沙漠村屋
                float eave = 0.5F + wallH;
                b.box(0.0F, 0.0F, eave + 0.35F, 1.6F, 1.2F, 1.0F, p.wall, p.wallDark);
                b.box(0.0F, 0.0F, eave + 1.35F, 1.9F, 1.5F, 0.22F, p.accent,
                        shade(p.accent, 0.72F));
            }
            case SAVANNA -> {
                // 金合欢栅栏 + 陶瓦屋檐边：稀树草原村屋的标志
                for (float sx : new float[]{-4.6F, 4.6F}) {
                    b.box(sx, hy + 1.9F, 0.0F, 0.16F, 0.16F, 1.2F, p.trim, p.trimDark);
                    b.box(sx, hy + 1.9F, 1.15F, 0.22F, 0.20F, 0.16F, p.trim, p.trimDark);
                }
                b.box(0.0F, hy + 2.0F, 1.1F, 4.9F, 0.16F, 0.14F, p.trim, p.trimDark);
                b.box(0.0F, hy + 0.35F, 0.5F + wallH + 0.86F,
                        w * 0.5F + 0.45F, 0.16F, 0.16F, p.accent, shade(p.accent, 0.75F));
            }
            case TAIGA -> {
                // 侧边柴堆：云杉林村屋常见，雪地和沙漠不用
                for (int i = 0; i < 3; i++) {
                    b.box(-w * 0.5F - 1.5F, 1.0F, 0.02F + i * 0.29F,
                            1.3F, 0.26F, 0.28F, 0x5A4028, 0x3A2414);
                }
            }
            case SNOWY -> {
                // 基座边的雪堆 + 屋檐下的冰凌
                for (int i = 0; i < 3; i++) {
                    b.box(-w * 0.5F + 1.5F + i * 3.2F, hy + 0.6F, 0.0F,
                            0.9F, 0.55F, 0.28F, 0xFFFFFF, 0xE0EAF0);
                }
                b.box(w * 0.5F - 0.6F, hy + 0.35F, 4.6F, 0.16F, 0.16F, 0.9F,
                        0xEAF6FF, 0xBFD8E8);
            }
            default -> {
                // 平原：门两侧的低栅栏和小花圃
                for (float sx : new float[]{-5.0F, 5.0F}) {
                    for (int i = 0; i < 3; i++) {
                        b.box(sx + i * 0.9F, hy + 1.5F, 0.0F, 0.10F, 0.10F, 1.0F,
                                p.trim, p.trimDark);
                    }
                    b.box(sx + 0.9F, hy + 1.5F, 0.9F, 1.3F, 0.10F, 0.10F,
                            p.trim, p.trimDark);
                }
            }
        }
    }

    /**
     * 一栋原版村庄风格的房子：石基、墙、四角原木柱、门+石阶、带框的玻璃窗、阶梯屋顶（或平顶）、
     * 烟囱、门灯。门固定朝南（+y），布局上的朝向变化靠摆放位置解决。
     *
     * <p>窗框、坡顶的阶梯轮廓、平顶的女儿墙都按原版村屋的做法来；不同群系只换材质和屋顶形式，
     * 让玩家一眼能分出平原/沙漠/稀树草原/针叶林/雪原。
     */
    private static void house(Builder b, float cx, float cy, float w, float d, float wallH,
                              int variant, Palette p, VillageType type) {
        float hx = w * 0.5F;
        float hy = d * 0.5F;
        b.box(cx, cy, 0.0F, hx + 0.35F, hy + 0.35F, 0.5F, p.base, p.baseDark);
        b.box(cx, cy, 0.5F, hx, hy, wallH, p.wall, p.wallDark);
        for (float sx : new float[]{-1.0F, 1.0F}) {
            for (float sy : new float[]{-1.0F, 1.0F}) {
                b.box(cx + sx * (hx - 0.3F), cy + sy * (hy - 0.3F), 0.5F,
                        0.3F, 0.3F, wallH, p.trim, p.trimDark);
            }
        }
        float doorW = 0.55F;
        float doorH = Math.min(2.0F, wallH - 0.4F);
        b.box(cx, cy + hy, 0.5F, doorW, 0.12F, doorH, 0x3A2212, 0x2A160C);
        b.box(cx - doorW - 0.18F, cy + hy, 0.5F, 0.12F, 0.14F, doorH + 0.15F,
                p.trim, p.trimDark);
        b.box(cx + doorW + 0.18F, cy + hy, 0.5F, 0.12F, 0.14F, doorH + 0.15F,
                p.trim, p.trimDark);
        b.box(cx, cy + hy + 0.35F, 0.0F, 0.8F, 0.35F, 0.22F, p.base, p.baseDark);

        float wz = 0.5F + wallH * 0.45F;
        window(b, cx - hx * 0.55F, cy + hy, wz, true, 0.45F, p);
        if (w > 9.0F) {
            window(b, cx + hx * 0.55F, cy + hy, wz, true, 0.45F, p);
        }
        window(b, cx + hx, cy, wz, false, 0.45F, p);

        if (variant == 2) {
            b.box(cx, cy, 0.5F + wallH * 0.52F, hx + 0.06F, hy + 0.06F, 0.28F,
                    p.trim, p.trimDark);
            window(b, cx - hx * 0.55F, cy + hy, 0.5F + wallH * 0.62F, true, 0.42F, p);
            window(b, cx + hx * 0.55F, cy + hy, 0.5F + wallH * 0.62F, true, 0.42F, p);
        }

        float eave = 0.5F + wallH;
        if (p.flatRoof) {
            b.box(cx, cy, eave, hx + 0.45F, hy + 0.45F, 0.35F, p.roof, p.roofDark);
            b.box(cx, cy + hy + 0.35F, eave + 0.3F, hx + 0.45F, 0.18F, 0.55F,
                    p.roof, p.roofDark);
            b.box(cx, cy - hy - 0.35F, eave + 0.3F, hx + 0.45F, 0.18F, 0.55F,
                    p.roof, p.roofDark);
            b.box(cx + hx + 0.35F, cy, eave + 0.3F, 0.18F, hy + 0.45F, 0.55F,
                    p.roof, p.roofDark);
            b.box(cx - hx - 0.35F, cy, eave + 0.3F, 0.18F, hy + 0.45F, 0.55F,
                    p.roof, p.roofDark);
            b.box(cx, cy + hy + 0.02F, eave + 0.15F, hx * 0.6F, 0.10F, 0.18F,
                    p.accent, shade(p.accent, 0.75F));
            // 平顶上的检修口/小烟囱，沙漠村屋常见
            b.box(cx - hx * 0.4F, cy - hy * 0.3F, eave + 0.35F, 0.55F, 0.55F, 0.75F,
                    p.wallDark, shade(p.wallDark, 0.82F));
        } else {
            // 阶梯双坡：每层在 x 方向收窄，收到屋脊宽度；从侧面看是原版楼梯屋顶的轮廓
            float over = 0.55F;
            int steps = Math.max(4, Math.round(w * 0.62F));
            float rh = 0.55F;
            float full = hx + over;
            float shrink = (full - 0.35F) / Math.max(1, steps - 1);
            for (int i = 0; i < steps; i++) {
                float layerHx = full - i * shrink;
                b.box(cx, cy, eave + i * rh, layerHx, hy + over, rh,
                        p.roof, p.roofDark);
            }
            float topZ = eave + steps * rh;
            b.box(cx, cy, topZ - 0.05F, 0.4F, hy + over, 0.35F,
                    p.roofDark, shade(p.roofDark, 0.85F));
            if (p.snow) {
                // 屋顶本身已经是雪色，只在屋脊上再压一层厚雪
                b.box(cx, cy, topZ + 0.25F, 0.7F, hy + over - 0.15F, 0.18F,
                        0xF6FAFF, 0xDCE8F0);
            }
        }

        if (!p.flatRoof) {
            float roofTop = eave + Math.max(4, Math.round(w * 0.62F)) * 0.55F;
            b.box(cx + hx * 0.55F, cy - hy * 0.5F, roofTop - 0.9F, 0.32F, 0.32F, 1.35F,
                    p.baseDark, shade(p.baseDark, 0.8F));
        }
        b.box(cx + doorW + 0.45F, cy + hy + 0.18F, 1.4F, 0.14F, 0.14F, 0.22F,
                0xFFD24A, 0xE0B030);
    }

    /** 一扇带框的窗：外框用角柱/檐口色，玻璃压在框上；{@code front} = 在 +y 墙上。 */
    private static void window(Builder b, float x, float y, float z, boolean front,
                               float half, Palette p) {
        if (front) {
            b.box(x, y, z, half + 0.10F, 0.06F, 0.72F, p.trim, p.trimDark);
            b.box(x, y, z, half, 0.10F, 0.55F, p.glass, shade(p.glass, 0.75F));
        } else {
            b.box(x, y, z, 0.06F, half + 0.10F, 0.72F, p.trim, p.trimDark);
            b.box(x, y, z, 0.10F, half, 0.55F, p.glass, shade(p.glass, 0.75F));
        }
    }

    // ── 小工具 ──────────────────────────────────────────────────────────

    private static int shade(int rgb, float factor) {
        int r = clamp((int) (((rgb >> 16) & 0xFF) * factor));
        int g = clamp((int) (((rgb >> 8) & 0xFF) * factor));
        int b = clamp((int) ((rgb & 0xFF) * factor));
        return (r << 16) | (g << 8) | b;
    }

    /** 线性混色（模板不依赖 Minecraft 的 Mth，方便单独复用）。 */
    private static int mix(int from, int to, float t) {
        int r = (int) (((from >> 16) & 0xFF) + (int) (((to >> 16) & 0xFF) - ((from >> 16) & 0xFF)) * t);
        int g = (int) (((from >> 8) & 0xFF) + (int) (((to >> 8) & 0xFF) - ((from >> 8) & 0xFF)) * t);
        int b = (int) ((from & 0xFF) + (int) ((to & 0xFF) - (from & 0xFF)) * t);
        return (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : Math.min(value, 255);
    }

    private static final class Builder {
        private final List<Part> parts = new ArrayList<>();
        private float maxZ;

        Builder box(float x, float y, float z, float hx, float hy, float h,
                    int top, int side) {
            if (hx <= 0.0F || hy <= 0.0F || h <= 0.0F) return this;
            parts.add(new Part(x, y, z, hx, hy, h, top & 0xFFFFFF, side & 0xFFFFFF));
            maxZ = Math.max(maxZ, z + h);
            return this;
        }

        Model build() {
            return new Model(parts.toArray(new Part[0]), Math.max(0.05F, maxZ));
        }
    }
}
