package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import dev.yard.site.platform.Platform;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 选址图「编辑模式」的持久参数：两根柱子宽度 + 自定义群系颜色 + 每种地物的密度/大小。
 *
 * <p>存在 {@code config/yardsite/site_biome_colors.json}，改完<b>下次建世界还在</b>。
 * 只影响选址图（和进世界前那段动画）画出来的颜色/地物，<b>不动真实地形、不动群系本身</b>。
 *
 * <h2>渲染器怎么知道颜色变了</h2>
 * 每次改动把 {@link #version()} 加一，并在 {@link #lastSingleChange()} 留下「只动了哪个群系」
 * （大面积变化时是 null）。{@link SiteTerrainRenderer} 每帧比一下版本号：单个群系就只重算
 * 那种群系的柱子，其他情况整张图的柱子缓存作废。拖动取色方块时一秒能改几十次，靠这个才不卡。
 *
 * <p>地物密度/大小不用版本号：它们每帧在 {@code collectProps} 里现乘，改完立刻生效。
 */
final class SiteEditorPrefs {

    /** 配置文件（本 mod 自己的配置目录）。延迟解析，避免平台层还没装好时类初始化就先要路径。 */
    static Path file() {
        return Platform.configDir().resolve("yardsite").resolve("site_biome_colors.json");
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final float WIDTH_MIN = 0.5F;
    private static final float WIDTH_MAX = 2.0F;
    /** 地物密度倍数：0 = 不出，1 = 原样，**无上限**（概率最终钳在 1，填多大都不炸）。 */
    static final float DENSITY_MIN = 0.0F;
    /** 地物大小倍数：下限 0.3 防归零，**无上限**（有的地物实在太小，随作者调）。 */
    static final float SIZE_MIN = 0.3F;
    private static final int STYLES = LandmarkStyle.values().length;

    /** 群系 id → 自定义底色 0xRRGGBB（没有就是原版配色）。 */
    private static final Map<ResourceLocation, Integer> COLORS = new ConcurrentHashMap<>();
    /** 改动顺序（面板上「已改 N 种」按这个顺序列出来）。 */
    private static final List<ResourceLocation> ORDER = new ArrayList<>();
    private static final Object ORDER_LOCK = new Object();

    /** 每种地物（{@link LandmarkStyle} 下标）× 大沙盘/精读 × 密度/大小。 */
    private static final float[] SANDBOX_DENSITY = filled();
    private static final float[] DETAIL_DENSITY = filled();
    private static final float[] SANDBOX_SIZE = filled();
    private static final float[] DETAIL_SIZE = filled();

    /** 村庄房型 {@code TYPE/文件名} → 大小倍数（只存不等于 1 的）。 */
    private static final Map<String, Float> VILLAGE_SCALE = new ConcurrentHashMap<>();
    /** 被踢出随机池的房型（默认全在池子里，只存踢掉的，新房子自动参与）。 */
    private static final java.util.Set<String> VILLAGE_OFF = ConcurrentHashMap.newKeySet();
    static final float VILLAGE_MIN = 0.3F;
    static final float VILLAGE_MAX = 2.5F;

    private static float sandboxWidth = 1.0F;
    private static float detailWidth = 1.0F;
    private static int version;
    @Nullable
    private static ResourceLocation lastSingleChange;
    private static boolean loaded;

    private SiteEditorPrefs() {}

    private static float[] filled() {
        float[] values = new float[STYLES];
        java.util.Arrays.fill(values, 1.0F);
        return values;
    }

    /** 第一次打开选区图时读一次；文件不存在/坏了都用默认值，不报错。 */
    static void load() {
        synchronized (ORDER_LOCK) {
            loaded = true;
            COLORS.clear();
            ORDER.clear();
            // 地物参数先回默认 1.0：文件里没写的种类就是原样
            java.util.Arrays.fill(SANDBOX_DENSITY, 1.0F);
            java.util.Arrays.fill(DETAIL_DENSITY, 1.0F);
            java.util.Arrays.fill(SANDBOX_SIZE, 1.0F);
            java.util.Arrays.fill(DETAIL_SIZE, 1.0F);
            VILLAGE_SCALE.clear();
            VILLAGE_OFF.clear();
            Path file = file();
            try {
                if (Files.isRegularFile(file)) {
                    JsonElement root = JsonParser.parseString(
                            Files.readString(file, StandardCharsets.UTF_8));
                    if (root.isJsonObject()) {
                        readFrom(root.getAsJsonObject());
                    }
                }
            } catch (Exception e) {
                YardSiteLog.warn("读取选址配色 " + file + " 失败，用默认配色：" + e);
            }
            bump(null);
        }
    }

    private static void readFrom(JsonObject root) {
        sandboxWidth = clampWidth(root.has("sandboxWidth") ? root.get("sandboxWidth").getAsFloat() : 1.0F);
        detailWidth = clampWidth(root.has("detailWidth") ? root.get("detailWidth").getAsFloat() : 1.0F);
        readProps(root.getAsJsonObject("props"));
        readVillages(root.getAsJsonObject("village"));
        if (!root.has("biomeColors") || !root.get("biomeColors").isJsonObject()) return;
        for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("biomeColors").entrySet()) {
            ResourceLocation id = parse(entry.getKey());
            int rgb = parseRgb(entry.getValue().getAsString());
            if (id == null || rgb < 0) continue;
            COLORS.put(id, rgb);
            ORDER.add(id);
        }
        YardSiteLog.debug("选址自定义群系颜色：载入 " + ORDER.size() + " 种");
    }

    /** 地物密度/大小：{@code {"sandbox":{"OAK":{"d":0.6,"s":1.2}}, "detail":{…}}}（只存改过的）。 */
    private static void readProps(@Nullable JsonObject root) {
        if (root == null) return;
        readPropsView(root.getAsJsonObject("sandbox"), SANDBOX_DENSITY, SANDBOX_SIZE);
        readPropsView(root.getAsJsonObject("detail"), DETAIL_DENSITY, DETAIL_SIZE);
    }

    private static void readPropsView(@Nullable JsonObject node, float[] density, float[] size) {
        if (node == null) return;
        for (Map.Entry<String, JsonElement> entry : node.entrySet()) {
            int index = styleIndex(entry.getKey());
            if (index < 0 || !entry.getValue().isJsonObject()) continue;
            JsonObject row = entry.getValue().getAsJsonObject();
            if (row.has("d")) {
                density[index] = Math.max(DENSITY_MIN, row.get("d").getAsFloat());
            }
            if (row.has("s")) {
                size[index] = Math.max(SIZE_MIN, row.get("s").getAsFloat());
            }
        }
    }

    /** 写盘（拖动滑条/取色方块期间不用每次调，松手再调一次）。 */
    static void save() {
        JsonObject root = new JsonObject();
        root.addProperty("sandboxWidth", sandboxWidth);
        root.addProperty("detailWidth", detailWidth);
        JsonObject colors = new JsonObject();
        for (ResourceLocation id : orderedIds()) {
            Integer rgb = COLORS.get(id);
            if (rgb != null) colors.addProperty(id.toString(), hex(rgb));
        }
        root.add("biomeColors", colors);
        JsonObject props = new JsonObject();
        props.add("sandbox", writePropsView(SANDBOX_DENSITY, SANDBOX_SIZE));
        props.add("detail", writePropsView(DETAIL_DENSITY, DETAIL_SIZE));
        root.add("props", props);
        root.add("village", writeVillages());
        Path file = file();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(root), StandardCharsets.UTF_8);
        } catch (IOException e) {
            YardSiteLog.warn("写选址配色 " + file + " 失败：" + e);
        }
    }

    /** 村庄结构：{@code {"PLAINS/plains_small_house_1":{"s":1.2,"off":true}}}（只存改过的）。 */
    private static JsonObject writeVillages() {
        JsonObject out = new JsonObject();
        for (Map.Entry<String, Float> entry : VILLAGE_SCALE.entrySet()) {
            JsonObject row = new JsonObject();
            row.addProperty("s", entry.getValue());
            out.add(entry.getKey(), row);
        }
        for (String key : VILLAGE_OFF) {
            JsonObject row = out.has(key) ? out.getAsJsonObject(key) : new JsonObject();
            row.addProperty("off", true);
            out.add(key, row);
        }
        return out;
    }

    private static void readVillages(@Nullable JsonObject root) {
        if (root == null) return;
        for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
            if (!entry.getValue().isJsonObject()) continue;
            JsonObject row = entry.getValue().getAsJsonObject();
            if (row.has("s")) {
                float value = clamp(row.get("s").getAsFloat(), VILLAGE_MIN, VILLAGE_MAX);
                if (Math.abs(value - 1.0F) > 1.0e-4F) VILLAGE_SCALE.put(entry.getKey(), value);
            }
            if (row.has("off") && row.get("off").getAsBoolean()) {
                VILLAGE_OFF.add(entry.getKey());
            }
        }
        if (!VILLAGE_SCALE.isEmpty() || !VILLAGE_OFF.isEmpty()) {
            YardSiteLog.debug("村庄结构参数：大小 " + VILLAGE_SCALE.size() + " 项、移出随机池 "
                    + VILLAGE_OFF.size() + " 项");
        }
    }

    /** 只写不等于 1.0 的项，配置文件不会因为 23 种地物全列一遍而变长。 */
    private static JsonObject writePropsView(float[] density, float[] size) {
        JsonObject out = new JsonObject();
        for (LandmarkStyle style : LandmarkStyle.values()) {
            int i = style.ordinal();
            boolean d = density[i] != 1.0F;
            boolean s = size[i] != 1.0F;
            if (!d && !s) continue;
            JsonObject row = new JsonObject();
            if (d) row.addProperty("d", density[i]);
            if (s) row.addProperty("s", size[i]);
            out.add(style.name(), row);
        }
        return out;
    }

    private static void ensureLoaded() {
        if (!loaded) load();
    }

    // ── 群系颜色 ────────────────────────────────────────────────────────

    /** 这个群系有没有自定义底色；没有返回 null（用原版配色）。 */
    @Nullable
    static Integer colorOf(ResourceLocation id) {
        return COLORS.get(id);
    }

    /** 设一个群系的底色；传回原版色就等于取消自定义。 */
    static void setColor(ResourceLocation id, int rgb) {
        ensureLoaded();
        Integer before = COLORS.put(id, rgb & 0xFFFFFF);
        if (before == null) {
            synchronized (ORDER_LOCK) {
                if (!ORDER.contains(id)) ORDER.add(id);
            }
        }
        bump(id);
    }

    /** 恢复某个群系的原版配色。 */
    static void clear(ResourceLocation id) {
        if (COLORS.remove(id) != null) {
            synchronized (ORDER_LOCK) {
                ORDER.remove(id);
            }
            bump(id);
        }
    }

    /** 全部恢复原版配色。 */
    static void clearAll() {
        ensureLoaded();
        if (COLORS.isEmpty()) return;
        COLORS.clear();
        synchronized (ORDER_LOCK) {
            ORDER.clear();
        }
        bump(null);
        save();
    }

    /** 改过色的群系（按改动顺序）。 */
    static List<ResourceLocation> orderedIds() {
        ensureLoaded();
        synchronized (ORDER_LOCK) {
            return List.copyOf(ORDER);
        }
    }

    static int customCount() {
        ensureLoaded();
        return COLORS.size();
    }

    // ── 柱子宽度 ────────────────────────────────────────────────────────

    static float sandboxWidth() {
        ensureLoaded();
        return sandboxWidth;
    }

    static float detailWidth() {
        ensureLoaded();
        return detailWidth;
    }

    static void setSandboxWidth(float value) {
        ensureLoaded();
        sandboxWidth = clampWidth(value);
    }

    static void setDetailWidth(float value) {
        ensureLoaded();
        detailWidth = clampWidth(value);
    }

    private static float clampWidth(float value) {
        return Math.max(WIDTH_MIN, Math.min(WIDTH_MAX, value));
    }

    // ── 地物密度 / 大小 ─────────────────────────────────────────────────

    /** 第 {@code index} 种地物在大沙盘（{@code detail=false}）或精读里的密度倍数。 */
    static float density(int index, boolean detail) {
        ensureLoaded();
        if (index < 0 || index >= STYLES) return 1.0F;
        return detail ? DETAIL_DENSITY[index] : SANDBOX_DENSITY[index];
    }

    /** 第 {@code index} 种地物的大小倍数。 */
    static float size(int index, boolean detail) {
        ensureLoaded();
        if (index < 0 || index >= STYLES) return 1.0F;
        return detail ? DETAIL_SIZE[index] : SANDBOX_SIZE[index];
    }

    static void setDensity(int index, boolean detail, float value) {
        ensureLoaded();
        if (index < 0 || index >= STYLES) return;
        // 无上限：概率最终钳在 1，填多大都不会炸；只保住「0 = 真的不出」
        float clamped = Math.max(DENSITY_MIN, value);
        if (detail) {
            DETAIL_DENSITY[index] = clamped;
        } else {
            SANDBOX_DENSITY[index] = clamped;
        }
    }

    static void setSize(int index, boolean detail, float value) {
        ensureLoaded();
        if (index < 0 || index >= STYLES) return;
        // 无上限：有的地物（竹子这类细杆）就是太小，随作者调
        float clamped = Math.max(SIZE_MIN, value);
        if (detail) {
            DETAIL_SIZE[index] = clamped;
        } else {
            SANDBOX_SIZE[index] = clamped;
        }
    }

    /** 这个视图里调过几种地物（面板上显示「已调 N 项」）。 */
    static int propChangedCount(boolean detail) {
        ensureLoaded();
        float[] density = detail ? DETAIL_DENSITY : SANDBOX_DENSITY;
        float[] size = detail ? DETAIL_SIZE : SANDBOX_SIZE;
        int count = 0;
        for (int i = 0; i < STYLES; i++) {
            if (density[i] != 1.0F || size[i] != 1.0F) count++;
        }
        return count;
    }

    /** 这一个视图全部回到原样。 */
    static void resetProps(boolean detail) {
        ensureLoaded();
        java.util.Arrays.fill(detail ? DETAIL_DENSITY : SANDBOX_DENSITY, 1.0F);
        java.util.Arrays.fill(detail ? DETAIL_SIZE : SANDBOX_SIZE, 1.0F);
    }

    /** 地物类别的持久名字（JSON 键）；认不出来返回 -1。 */
    private static int styleIndex(String name) {
        for (LandmarkStyle style : LandmarkStyle.values()) {
            if (style.name().equals(name)) return style.ordinal();
        }
        return -1;
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : Math.min(value, max);
    }

    // ── 村庄结构（随机池 + 每栋大小）─────────────────────────────────────

    /** "TYPE/文件名"。 */
    private static String villageKey(SiteLandmarkModels.VillageType type, String name) {
        return type.name() + "/" + name;
    }

    /** 这栋房子的大小倍数（{@code name == null} 返回 1，给「没有原版模板」的兜底路径用）。 */
    static float villageScale(SiteLandmarkModels.VillageType type, @Nullable String name) {
        ensureLoaded();
        if (name == null) return 1.0F;
        Float value = VILLAGE_SCALE.get(villageKey(type, name));
        return value == null ? 1.0F : value;
    }

    static void setVillageScale(SiteLandmarkModels.VillageType type, String name, float value) {
        ensureLoaded();
        String key = villageKey(type, name);
        float clamped = clamp(value, VILLAGE_MIN, VILLAGE_MAX);
        if (Math.abs(clamped - 1.0F) < 1.0e-4F) {
            VILLAGE_SCALE.remove(key);
        } else {
            VILLAGE_SCALE.put(key, clamped);
        }
    }

    /** 这栋房子还在不在随机池里。 */
    static boolean villageEnabled(SiteLandmarkModels.VillageType type, String name) {
        ensureLoaded();
        return !VILLAGE_OFF.contains(villageKey(type, name));
    }

    static void setVillageEnabled(SiteLandmarkModels.VillageType type, String name, boolean enabled) {
        ensureLoaded();
        String key = villageKey(type, name);
        if (enabled) {
            VILLAGE_OFF.remove(key);
        } else {
            VILLAGE_OFF.add(key);
        }
    }

    /** 调过大小或被移出池子的房型数量（面板上显示「已调 N 项」）。 */
    static int villageChangedCount() {
        ensureLoaded();
        return VILLAGE_SCALE.size() + VILLAGE_OFF.size();
    }

    /** 村庄结构全部回默认（全在池子里、大小 1）。 */
    static void resetVillages() {
        ensureLoaded();
        VILLAGE_SCALE.clear();
        VILLAGE_OFF.clear();
    }

    // ── 版本号 ──────────────────────────────────────────────────────────

    /** 每次颜色改动加一，渲染器靠它作废柱子缓存。 */
    static int version() {
        return version;
    }

    /** 上一次变化只动了这一个群系（大面积变化 = null）。 */
    @Nullable
    static ResourceLocation lastSingleChange() {
        return lastSingleChange;
    }

    /** null = 大面积变化（清档、载入），整张图的柱子缓存都要重算。 */
    private static void bump(@Nullable ResourceLocation single) {
        version++;
        lastSingleChange = single;
    }

    // ── 小工具 ──────────────────────────────────────────────────────────

    @Nullable
    private static ResourceLocation parse(String text) {
        try {
            return ResourceLocation.parse(text);
        } catch (Exception e) {
            return null;
        }
    }

    /** 支持 {@code 6FAE4A} 和 {@code #6FAE4A}；读不出来返回 -1。 */
    private static int parseRgb(String text) {
        String body = text.startsWith("#") ? text.substring(1) : text;
        try {
            return (int) (Long.parseUnsignedLong(body, 16) & 0xFFFFFFL);
        } catch (Exception e) {
            return -1;
        }
    }

    /** 0xRRGGBB → {@code RRGGBB}（写进配置文件用）。 */
    static String hex(int rgb) {
        return String.format(java.util.Locale.ROOT, "%06X", rgb & 0xFFFFFF);
    }
}
