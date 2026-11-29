package dev.yard.site.view;

import dev.yard.site.YardSiteLog;
import dev.yard.site.schematic.Schematic;
import dev.yard.site.schematic.SchematicTransform;
import dev.yard.site.structure.SurfaceLook;
import dev.yard.site.structure.SurfaceLooks;
import dev.yard.site.structure.SurfaceMesh;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * 原版村庄 NBT → 沙盘村庄模型。
 *
 * <p>建世界前没有 {@code ServerLevel}，读不到 {@code StructureTemplateManager}；原版结构文件就在
 * 游戏 jar 的 {@code data/minecraft/structure/village/&lt;类&gt;/houses/} 里，直接按文件读
 * （先走 classpath，再翻游戏 jar 和它同目录的 extra jar）。每种村庄先<b>列目录</b>把可用的房子
 * 摸出来，再挑几栋「典型房」，按村庄坐标的稳定哈希随机一栋、随机转一个朝向来代表整座村庄，
 * 平移窗口不会换房子。
 *
 * <h2>两套外形</h2>
 * <ul>
 *   <li>{@link House#mesh}：<b>真实面片</b> —— 走落成动画 D 段的同一条链
 *       （{@link SurfaceLooks} 取客户端烘焙模型面 + 贴图平均色，{@link SurfaceMesh} 摊平成面表），
 *       楼梯斜坡、栅栏横杆、玻璃边、墙角遮蔽都在，这是沙盘上真正画的那套；</li>
 *   <li>{@link House#boxes}：<b>地图色盒子</b> —— 同色方块合并成长方体，面片还没建好（或者
 *       面片建不出来）时用它先顶上。</li>
 * </ul>
 * 面片在后台线程建：渲染线程只读 {@link House#mesh}（volatile），没有就画盒子，绝不阻塞。
 */
final class SiteVillageTemplates {

    private SiteVillageTemplates() {
    }

    /**
     * 原版村庄目录前缀。1.21 起是单数 {@code structure}，1.20.1 及更早是复数
     * {@code structures}；两个都试，同一套代码能读两代数据。
     */
    private static final String[] ROOTS = {
            "data/minecraft/structure/village/",
            "data/minecraft/structures/village/"
    };

    /** 手边一个 jar 都翻不到时用的兜底清单（文件名都核对过存在，路径由 {@link #housePaths} 拼）。 */
    private static final Map<SiteLandmarkModels.VillageType, List<String>> FALLBACK_HOUSES = Map.of(
            SiteLandmarkModels.VillageType.PLAINS, List.of(
                    "plains_small_house_1", "plains_small_house_3",
                    "plains_medium_house_1", "plains_big_house_1", "plains_library_1"),
            SiteLandmarkModels.VillageType.DESERT, List.of(
                    "desert_small_house_1", "desert_small_house_2",
                    "desert_medium_house_1", "desert_armorer_1"),
            SiteLandmarkModels.VillageType.SAVANNA, List.of(
                    "savanna_small_house_1", "savanna_small_house_2",
                    "savanna_medium_house_1", "savanna_library_1"),
            SiteLandmarkModels.VillageType.TAIGA, List.of(
                    "taiga_small_house_1", "taiga_small_house_2",
                    "taiga_medium_house_2", "taiga_library_1"),
            SiteLandmarkModels.VillageType.SNOWY, List.of(
                    "snowy_small_house_1", "snowy_small_house_2",
                    "snowy_medium_house_1", "snowy_library_1"));

    /** 归一化后的房子跨度（方块）：和手工模板那栋 15 格宽的村屋同一个量级。 */
    static final float TARGET_SIZE = 13.5F;
    /** 一个模板最多多少个盒子，超了说明挑大了，跳过这个模板。 */
    private static final int MAX_PARTS = 900;
    /** 每种类别最多解析几栋：太多了沙盘上一座村庄也只是其中一栋，白白占内存。 */
    private static final int MAX_HOUSES = 6;

    /** 一栋房子：面片（主）+ 地图色盒子（兜底）。面片由后台线程填。 */
    static final class House {
        final String name;
        final SiteLandmarkModels.Model boxes;
        final Schematic schematic;
        /** 面片：null = 还没建好 / 建不出来，渲染时用 {@link #boxes}。 */
        volatile SurfaceMesh mesh;
        /** 面片建过一次失败就别再试（缺模型/缺贴图的状态不会自己变好）。 */
        volatile boolean meshFailed;
        /** 地图色盒子的四个朝向（懒算；面片在画的时候现转，不用四份）。 */
        private final SiteLandmarkModels.Model[] rotatedBoxes = new SiteLandmarkModels.Model[4];

        House(String name, SiteLandmarkModels.Model boxes, Schematic schematic) {
            this.name = name;
            this.boxes = boxes;
            this.schematic = schematic;
        }

        /** 转过 {@code rot} 个 90° 的地图色盒子（0 = 原样）。 */
        SiteLandmarkModels.Model boxes(int rot) {
            int turn = rot & 3;
            SiteLandmarkModels.Model cached = rotatedBoxes[turn];
            if (cached != null) return cached;
            SiteLandmarkModels.Model built = turn == 0 ? boxes : rotate(boxes, turn);
            rotatedBoxes[turn] = built;
            return built;
        }

        int sizeX() {
            return schematic.sizeX;
        }

        int sizeZ() {
            return schematic.sizeZ;
        }

        /** 方块 → 模型单位的归一化系数（和地图色盒子那套一致）。 */
        float scale() {
            return TARGET_SIZE / Math.max(1, Math.max(schematic.sizeX, schematic.sizeZ));
        }
    }

    /** 一座村庄挑中的代表房 + 朝向（0～3 个 90°）。 */
    record Pick(House house, int rot) {
    }

    /** 每种类别已解析的房子。界面一打开就后台预读，渲染线程只查表。 */
    private static final Map<SiteLandmarkModels.VillageType, List<House>> BASE =
            new ConcurrentHashMap<>();

    /** 找到的那个「带原版数据」的 jar（或开发环境的 classes 目录）；只探一次。 */
    private static volatile File dataJar;
    private static volatile boolean dataJarProbed;

    /**
     * 后台把五种类别的典型房全部解析出来（只读 NBT、算好地图色盒子）。
     *
     * <p><b>面片不在这里建</b>：面片要查客户端烘焙模型和贴图平均色（{@code Minecraft.getInstance()}、
     * {@code TextureAtlasSprite}），那些东西只有客户端主线程能动。放在后台会拿到未初始化/占位的
     * 贴图数据，颜色变成一团乱色（而且随视角乱跳）。面片交给 {@link #pumpMeshes} 在主线程分帧建。
     */
    static void prewarm() {
        for (SiteLandmarkModels.VillageType type : SiteLandmarkModels.VillageType.values()) {
            BASE.computeIfAbsent(type, SiteVillageTemplates::load);
        }
    }

    /**
     * 主线程每帧建最多 {@code budget} 栋房子的面片（渲染线程调用）。
     *
     * <p>建好一栋就置 {@link House#mesh}，渲染那边读不到就继续画地图色盒子，不会阻塞。
     * 每种类型最多六栋，五类全建完要二三十帧，界面上就是「先粗后精」，感觉不到卡。
     */
    static void pumpMeshes(int budget) {
        int built = 0;
        for (SiteLandmarkModels.VillageType type : SiteLandmarkModels.VillageType.values()) {
            for (House house : BASE.getOrDefault(type, List.of())) {
                if (house.mesh != null || house.meshFailed) continue;
                SurfaceMesh mesh = buildMesh(house.schematic);
                if (mesh != null) {
                    house.mesh = mesh;
                } else {
                    house.meshFailed = true;
                }
                if (++built >= budget) return;
            }
        }
    }

    /**
     * 给一座村庄挑一栋代表房：{@code seed} 是村庄的稳定哈希。
     *
     * @return null = 这种类别的原版模板一个都没读到，调用方用手工模板兜底
     */
    static Pick pick(SiteLandmarkModels.VillageType type, long seed) {
        List<House> houses = BASE.computeIfAbsent(type, SiteVillageTemplates::load);
        int n = houses.size();
        if (n == 0) return null;
        // 随机池：编辑模式里被移出去的房子不参与（全移出去就退回全体，别让村庄凭空消失）
        int inPool = 0;
        for (House house : houses) {
            if (SiteEditorPrefs.villageEnabled(type, house.name)) inPool++;
        }
        boolean all = inPool == 0;
        if (all) inPool = n;
        int idx = (int) (hash(seed, 331) * inPool) % inPool;
        int rot = (int) (hash(seed, 332) * 4.0F) & 3;
        int seen = 0;
        for (House house : houses) {
            if (!all && !SiteEditorPrefs.villageEnabled(type, house.name)) continue;
            if (seen++ == idx) return new Pick(house, rot);
        }
        return new Pick(houses.get(0), rot);
    }

    /** 这一类解析出来的全部房子（结构面板用；读不到返回空表）。 */
    static List<House> houses(SiteLandmarkModels.VillageType type) {
        return BASE.computeIfAbsent(type, SiteVillageTemplates::load);
    }

    private static List<House> load(SiteLandmarkModels.VillageType type) {
        String typeName = type.name().toLowerCase(Locale.ROOT);
        List<String> paths = housePaths(typeName, type);
        List<House> out = new ArrayList<>();
        Throwable firstFailure = null;
        for (String path : paths) {
            try {
                House house = parse(path, readNbt(path));
                if (house != null) out.add(house);
            } catch (Throwable t) {
                if (firstFailure == null) firstFailure = t;
                YardSiteLog.debug("村庄模板跳过 " + path + "：" + t);
            }
        }
        if (out.isEmpty()) {
            // 一栋都读不到会整个类型退回内置村屋模型：这种环境问题必须留个 WARN，
            // 不然玩家只会看到「村庄怎么还是旧模型」而日志里什么都没有
            if (firstFailure == null) {
                YardSiteLog.warn("原版村庄模板一栋都没读到（" + typeName + "），退回内置村屋模型");
            } else {
                YardSiteLog.warn("原版村庄模板一栋都没读到（" + typeName + "），退回内置村屋模型；试过 "
                        + paths.size() + " 个文件", firstFailure);
            }
        } else {
            YardSiteLog.debug("村庄模板（" + type + "）：解析出 " + out.size() + " 栋原版房子");
        }
        return List.copyOf(out);
    }

    /** 一栋房子的面片。失败返回 null（调用方退回地图色盒子）。 */
    private static SurfaceMesh buildMesh(Schematic schematic) {
        try {
            SurfaceLook[] looks = SurfaceLooks.looksFor(schematic);
            SurfaceMesh mesh = SurfaceMesh.build(schematic, SchematicTransform.NONE, 0, 0, 0, looks);
            if (mesh.count == 0) return null;
            // 色样 + 不同颜色数：下回再报「颜色乱」，一眼能分出是颜色本身就乱（贴图没读到）
            // 还是映射乱（颜色分布正常但画出来不对）
            java.util.HashSet<Integer> distinct = new java.util.HashSet<>();
            for (int i = 0; i < mesh.count; i++) distinct.add(mesh.color[i * 4]);
            YardSiteLog.debug("村庄面片：" + schematic.name + " → " + mesh.count + " 个面，"
                    + schematic.sizeX + "×" + schematic.sizeY + "×" + schematic.sizeZ + "，"
                    + distinct.size() + " 种颜色（样 "
                    + Integer.toHexString(mesh.color[0]) + "/"
                    + Integer.toHexString(mesh.color[mesh.count / 2 * 4]) + "）");
            return mesh;
        } catch (Throwable broken) {
            YardSiteLog.debug("村庄面片建不成（退回地图色盒子）：" + broken);
            return null;
        }
    }

    // ── 找文件 ──────────────────────────────────────────────────────────

    /** 这一类村庄可用的房子文件；列不到目录就用内置清单，路径按两个前缀各试一遍。 */
    private static List<String> housePaths(String typeName, SiteLandmarkModels.VillageType type) {
        List<String> listed = listHouses(typeName);
        if (!listed.isEmpty()) return listed;
        List<String> out = new ArrayList<>();
        for (String name : FALLBACK_HOUSES.getOrDefault(type, List.of())) {
            for (String root : ROOTS) {
                out.add(root + typeName + "/houses/" + name + ".nbt");
            }
        }
        return out;
    }

    /** 扫游戏 jar 里这一类的 houses 目录，按「小/中/大/带 house 字样的/特色建筑」挑几栋。 */
    private static List<String> listHouses(String typeName) {
        File jar = dataJar();
        if (jar == null) return List.of();
        for (String root : ROOTS) {
            String prefix = root + typeName + "/houses/";
            List<String> names = new ArrayList<>();
            for (String entry : entriesUnder(jar, prefix)) {
                if (!entry.endsWith(".nbt")) continue;
                String base = entry.substring(prefix.length(), entry.length() - 4);
                if (base.indexOf('/') >= 0) continue;
                if (isPlainFarm(base)) continue;
                names.add(entry);
            }
            if (names.isEmpty()) continue;
            names.sort(Comparator.comparing(SiteVillageTemplates::rank).thenComparing(name -> name));
            return thin(names);
        }
        return List.of();
    }

    /** 农田/畜栏/会合点这类「不是房子」的结构，当图标代表村庄不像样，直接跳过。 */
    private static boolean isPlainFarm(String base) {
        return base.contains("farm") || base.contains("animal_pen") || base.contains("meeting_point")
                || base.contains("stable") || base.contains("accessory") || base.contains("street")
                || base.contains("well") || base.contains("lamp");
    }

    /** 越小越像「一栋典型民宅」：小屋 → 中屋 → 大屋 → 其它 house → 商店/殿堂。 */
    private static int rank(String path) {
        String base = path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        if (base.contains("small_house")) return 0;
        if (base.contains("medium_house")) return 1;
        if (base.contains("big_house") || base.contains("large_house")) return 2;
        if (base.contains("house") || base.contains("cottage") || base.contains("tannery")) return 3;
        return 4;
    }

    /**
     * 排序之后按「2 栋小屋 + 1 栋中屋 + 1 栋大屋/民宅 + 1～2 栋特色建筑」抽稀：
     * 全取小屋会五座村庄长得一样，全取大房子又会挤在一起。
     */
    private static List<String> thin(List<String> sorted) {
        int[] want = {2, 1, 1, 1, 1};
        int[] taken = new int[want.length];
        List<String> out = new ArrayList<>();
        for (String path : sorted) {
            int r = rank(path);
            if (r >= want.length) r = want.length - 1;
            if (taken[r] >= want[r]) continue;
            taken[r]++;
            out.add(path);
            if (out.size() >= MAX_HOUSES) break;
        }
        return out;
    }

    // ── 读文件 ──────────────────────────────────────────────────────────

    /** 原版结构 NBT：先按 classpath 资源找，再按探测到的数据 jar 读。 */
    private static CompoundTag readNbt(String path) throws Exception {
        try (InputStream in = SiteVillageTemplates.class.getResourceAsStream("/" + path)) {
            if (in != null) {
                return NbtIo.readCompressed(in, NbtAccounter.create(0x200000L));
            }
        }
        File jar = dataJar();
        if (jar != null) {
            CompoundTag tag = readFrom(jar, path);
            if (tag != null) return tag;
        }
        throw new IllegalStateException("原版结构文件不在 classpath：" + path);
    }

    /**
     * 探一次「哪个 jar 里有 {@code data/minecraft/structure/village/}」。
     *
     * <p>生产环境游戏 jar（-srg）只带类不带 data/ 资源，原版数据在它旁边的
     * {@code client-…-extra.jar} 里，也可能直接在启动 classpath 的版本 jar 里
     * （NeoForge 的 {@code -DignoreList} 只是让类加载器跳过它，资源照样在）。
     * 所以三条路都试：锚点类自己的资源 URL（类加载器怎么封装都能拿到真实 jar 路径）、
     * protection domain、以及 {@code java.class.path} 上的每个条目 —— 每个候选都把
     * <b>它同目录的 jar</b> 一起翻一遍。
     */
    private static File dataJar() {
        if (dataJarProbed) return dataJar;
        synchronized (SiteVillageTemplates.class) {
            if (!dataJarProbed) {
                dataJar = probeDataJar();
                dataJarProbed = true;
                if (dataJar == null) {
                    YardSiteLog.warn("没找到带原版结构数据的 jar（村庄模板会退回内置村屋模型）");
                } else {
                    YardSiteLog.debug("原版结构数据来自 " + dataJar);
                }
            }
        }
        return dataJar;
    }

    private static File probeDataJar() {
        // 1) 锚点类（server/client 在同一个 jar 里，用谁都行）自己的资源 URL
        for (String anchor : new String[]{
                "/net/minecraft/server/MinecraftServer.class",
                "/net/minecraft/client/Minecraft.class"}) {
            try {
                URL url = SiteVillageTemplates.class.getResource(anchor);
                if (url != null) {
                    File found = probeCandidate(urlToFile(url));
                    if (found != null) return found;
                }
            } catch (Throwable ignored) {
                // 换下一招
            }
            try {
                Class<?> anchorClass = anchor.contains("client") ? siteAnchor() : MinecraftServer.class;
                java.security.CodeSource source = anchorClass.getProtectionDomain().getCodeSource();
                if (source != null && source.getLocation() != null) {
                    File found = probeCandidate(new File(source.getLocation().toURI()));
                    if (found != null) return found;
                }
            } catch (Throwable ignored) {
                // 换下一招
            }
        }
        // 2) 启动 classpath 上每个条目（版本 jar / extra jar 都在这里）
        Set<File> candidates = new LinkedHashSet<>();
        String[] entries = System.getProperty("java.class.path", "").split(File.pathSeparator);
        for (String entry : entries) {
            if (entry.isBlank()) continue;
            File file = new File(entry);
            candidates.add(file);
            File dir = file.getParentFile();
            File[] siblings = dir == null ? null : dir.listFiles((d, name) -> name.endsWith(".jar"));
            if (siblings != null) {
                for (File sibling : siblings) candidates.add(sibling);
            }
        }
        for (File candidate : candidates) {
            File found = probeCandidate(candidate);
            if (found != null) return found;
        }
        // 3) 游戏目录兜底：版本隔离时 gameDirectory 就是 versions/<版本名>/，版本 jar 就在手边；
        //    库目录可能在它自己、「.minecraft」，也可能在更上一层（启动器的目录布局各不相同）
        try {
            Object mc = Class.forName("net.minecraft.client.Minecraft")
                    .getMethod("getInstance").invoke(null);
            java.lang.reflect.Field field =
                    mc.getClass().getField("gameDirectory");
            Object dir = field.get(mc);
            if (dir instanceof File gameDir) {
                File found = probeAroundGameDir(gameDir);
                if (found != null) return found;
            }
        } catch (Throwable ignored) {
            // 服务端/专用环境没有客户端类，正常
        }
        return null;
    }

    /** 游戏目录自己、它的上层目录里的 jar / 库目录里翻一遍（最多往上三层）。 */
    private static File probeAroundGameDir(File start) {
        File dir = start.getAbsoluteFile();
        for (int depth = 0; depth < 3 && dir != null; depth++, dir = dir.getParentFile()) {
            File[] jars = dir.listFiles((d, name) -> name.endsWith(".jar"));
            if (jars != null) {
                for (File jar : jars) {
                    if (hasVillageData(jar)) return jar;
                }
            }
            // 启动器把各版本的原版 jar 放在 versions/<名字>/ 里（没开版本隔离时它们不在这层）
            File versionsDir = new File(dir, "versions");
            File[] versionDirs = versionsDir.listFiles(File::isDirectory);
            if (versionDirs != null) {
                for (File versionDir : versionDirs) {
                    File[] found = versionDir.listFiles((d, name) -> name.endsWith(".jar"));
                    if (found == null) continue;
                    for (File jar : found) {
                        if (hasVillageData(jar)) return jar;
                    }
                }
            }
            File libs = new File(dir, "libraries/net/minecraft/client");
            File[] versions = libs.listFiles(File::isDirectory);
            if (versions == null) continue;
            for (File version : versions) {
                File[] found = version.listFiles((d, name) -> name.endsWith(".jar"));
                if (found == null) continue;
                for (File jar : found) {
                    if (hasVillageData(jar)) return jar;
                }
            }
        }
        return null;
    }

    /** 一个候选（jar 或解包的 classes 目录）里有没有原版村庄数据；再顺手翻它同目录的 jar。 */
    private static File probeCandidate(File file) {
        if (file == null) return null;
        if (hasVillageData(file)) return file;
        File dir = file.isFile() ? file.getParentFile() : null;
        File[] siblings = dir == null ? null : dir.listFiles((d, name) -> name.endsWith(".jar"));
        if (siblings != null) {
            for (File sibling : siblings) {
                if (sibling.equals(file)) continue;
                if (hasVillageData(sibling)) return sibling;
            }
        }
        return null;
    }

    private static boolean hasVillageData(File file) {
        if (file.isDirectory()) {
            return new File(file, ROOTS[0]).isDirectory();
        }
        if (!file.isFile()) return false;
        try (JarFile jar = new JarFile(file)) {
            for (String root : ROOTS) {
                // 原版 jar 里<b>没有</b>目录条目，只有一个个文件：不能只查 getJarEntry("…/village/")
                if (jar.getJarEntry(root) != null) return true;
                for (JarEntry entry : java.util.Collections.list(jar.entries())) {
                    if (entry.getName().startsWith(root)) return true;
                }
            }
        } catch (Throwable ignored) {
            // 不是 jar / 打不开
        }
        return false;
    }

    /** 一个 jar（或目录）里某个前缀下的所有条目。 */
    private static List<String> entriesUnder(File file, String prefix) {
        List<String> out = new ArrayList<>();
        if (file == null) return out;
        if (file.isDirectory()) {
            File dir = new File(file, prefix);
            File[] files = dir.listFiles();
            if (files == null) return out;
            for (File child : files) {
                if (child.isFile()) out.add(prefix + child.getName());
            }
            return out;
        }
        try (JarFile jar = new JarFile(file)) {
            for (JarEntry entry : java.util.Collections.list(jar.entries())) {
                if (!entry.isDirectory() && entry.getName().startsWith(prefix)) {
                    out.add(entry.getName());
                }
            }
        } catch (Throwable t) {
            YardSiteLog.debug("列不了 " + file + " 里的村庄目录：" + t);
        }
        return out;
    }

    /** 类资源的 URL → 物理文件（jar:file:…!/… 的形式也能解出来）。 */
    private static File urlToFile(URL url) {
        String spec = url.toString();
        int bang = spec.indexOf('!');
        if (spec.startsWith("jar:file:") && bang > 0) {
            spec = spec.substring("jar:file:".length(), bang);
        } else if (spec.startsWith("file:") && bang < 0) {
            spec = spec.substring("file:".length());
        } else {
            return null;
        }
        try {
            return new File(java.net.URLDecoder.decode(spec, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        }
    }

    /** 两个锚点类挑一个能拿到代码源的那个（client/server 在同一 jar 里，用谁都行）。 */
    private static Class<?> siteAnchor() {
        try {
            return Class.forName("net.minecraft.client.Minecraft");
        } catch (Throwable t) {
            return MinecraftServer.class;
        }
    }

    /** 从 jar（或解包目录）里读单个条目；没有这个条目返回 null。 */
    private static CompoundTag readFrom(File file, String path) {
        if (file == null) return null;
        if (file.isDirectory()) {
            File target = new File(file, path);
            if (!target.isFile()) return null;
            try (InputStream in = java.nio.file.Files.newInputStream(target.toPath())) {
                return NbtIo.readCompressed(in, NbtAccounter.create(0x200000L));
            } catch (Throwable t) {
                return null;
            }
        }
        if (!file.isFile()) return null;
        try (JarFile jar = new JarFile(file)) {
            JarEntry entry = jar.getJarEntry(path);
            if (entry == null) return null;
            try (InputStream in = jar.getInputStream(entry)) {
                return NbtIo.readCompressed(in, NbtAccounter.create(0x200000L));
            }
        } catch (Throwable t) {
            return null;
        }
    }

    // ── NBT → 方块盒子 / 结构 ──────────────────────────────────────────

    /**
     * 原版 NBT 里的 int 字段有两种写法：1.20.4 及更早是 <b>int 数组</b>，
     * 1.20.5 之后（含 1.21.1）换成了 <b>int 列表</b>。只认 int 数组的话，
     * 1.21.1 的每一栋房子都会在 {@code size} 这一行抛「size 字段缺失」——
     * 这正是「村庄还是不行」的真正原因：模板找得到、也能读出来，就是解析不了。
     */
    private static int[] ints(CompoundTag tag, String key) {
        int[] direct = tag.getIntArray(key);
        if (direct.length > 0) return direct;
        ListTag list = tag.getList(key, Tag.TAG_INT);
        if (list.isEmpty()) return direct;
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.getInt(i);
        return out;
    }

    /** 同一层里一段同色方块：x0..x1 × z0..z1，第 y 层。 */
    private record Cell(int x0, int x1, int y, int z0, int z1, int rgb) {
    }

    private static House parse(String path, CompoundTag tag) throws Exception {
        int[] size = ints(tag, "size");
        if (size.length != 3) throw new IllegalStateException("size 字段缺失");
        int sx = size[0];
        int sy = size[1];
        int sz = size[2];
        if (sx <= 0 || sy <= 0 || sz <= 0 || (long) sx * sy * sz > 400_000L) {
            throw new IllegalStateException("尺寸异常 " + sx + "×" + sy + "×" + sz);
        }

        // 调色板 → 地图色（0 = 空气/玻璃这类不画的方块）
        ListTag palette = tag.getList("palette", Tag.TAG_COMPOUND);
        int[] colors = new int[palette.size()];
        for (int i = 0; i < palette.size(); i++) {
            colors[i] = blockColor(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(),
                    palette.getCompound(i)));
        }

        // 方块 → 两套数据：颜色栅格（盒子用）+ 结构体素（面片用）
        int[] grid = new int[sx * sy * sz];
        int[] cells = new int[sx * sy * sz];
        Arrays.fill(cells, -1);
        List<String> ids = new ArrayList<>();
        List<Map<String, String>> props = new ArrayList<>();
        Map<String, Integer> paletteIndex = new LinkedHashMap<>();
        int yMin = Integer.MAX_VALUE;
        boolean any = false;
        ListTag blocks = tag.getList("blocks", Tag.TAG_COMPOUND);
        for (int i = 0; i < blocks.size(); i++) {
            CompoundTag block = blocks.getCompound(i);
            int state = block.getInt("state");
            int[] pos = ints(block, "pos");
            if (pos.length != 3) continue;
            int x = pos[0];
            int y = pos[1];
            int z = pos[2];
            if (x < 0 || x >= sx || y < 0 || y >= sy || z < 0 || z >= sz) continue;
            int at = (y * sz + z) * sx + x;
            // 结构体素：空气不占格，别的都留着（玻璃板/栅栏这些盒子会跳过，面片要画）
            if (state >= 0 && state < palette.size()) {
                CompoundTag entry = palette.getCompound(state);
                String id = entry.getString("Name");
                if (!id.isEmpty() && !isAirBlock(id)) {
                    Map<String, String> properties = propsOf(entry);
                    String key = properties.isEmpty() ? id : id + "|" + properties;
                    Integer index = paletteIndex.get(key);
                    if (index == null) {
                        index = ids.size();
                        ids.add(id);
                        props.add(properties);
                        paletteIndex.put(key, index);
                    }
                    cells[at] = index;
                }
            }
            if (state < 0 || state >= colors.length || colors[state] == 0) continue;
            grid[at] = colors[state];
            any = true;
            yMin = Math.min(yMin, y);
        }
        if (!any || yMin == Integer.MAX_VALUE) return null;

        SiteLandmarkModels.Model boxes = boxes(grid, sx, sy, sz, yMin);
        String name = path.substring(path.lastIndexOf('/') + 1).replace(".nbt", "");
        Schematic schematic = Schematic.of(name, sx, sy, sz, cells, ids, props);
        return new House(name, boxes, schematic);
    }

    private static boolean isAirBlock(String id) {
        return id.equals("minecraft:air") || id.equals("minecraft:cave_air")
                || id.equals("minecraft:void_air") || id.equals("minecraft:structure_void");
    }

    /** NBT 调色板条目的属性表（{@code Properties:{facing:"north",…}}）。 */
    private static Map<String, String> propsOf(CompoundTag entry) {
        if (!entry.contains("Properties", Tag.TAG_COMPOUND)) return Map.of();
        CompoundTag properties = entry.getCompound("Properties");
        Map<String, String> out = new LinkedHashMap<>();
        for (String key : properties.getAllKeys()) {
            out.put(key, properties.getString(key));
        }
        return out;
    }

    /** 同色相邻方块逐层合并成矩形，再把 footprint 相同、层号连续的矩形竖着拼成柱盒。 */
    private static SiteLandmarkModels.Model boxes(int[] grid, int sx, int sy, int sz, int yMin) {        List<Cell> cells = new ArrayList<>();
        for (int y = yMin; y < sy; y++) {
            boolean[] used = new boolean[sx * sz];
            for (int z = 0; z < sz; z++) {
                for (int x = 0; x < sx; x++) {
                    int at = (y * sz + z) * sx + x;
                    if (used[z * sx + x] || grid[at] == 0) continue;
                    int rgb = grid[at];
                    int x1 = x;
                    while (x1 + 1 < sx && !used[z * sx + x1 + 1]
                            && grid[(y * sz + z) * sx + x1 + 1] == rgb) {
                        x1++;
                    }
                    int z1 = z;
                    row:
                    while (z1 + 1 < sz) {
                        for (int xx = x; xx <= x1; xx++) {
                            int idx = (y * sz + z1 + 1) * sx + xx;
                            if (used[(z1 + 1) * sx + xx] || grid[idx] != rgb) break row;
                        }
                        z1++;
                    }
                    for (int zz = z; zz <= z1; zz++) {
                        for (int xx = x; xx <= x1; xx++) {
                            used[zz * sx + xx] = true;
                        }
                    }
                    cells.add(new Cell(x, x1, y, z, z1, rgb));
                }
            }
        }
        cells.sort((a, b) -> {
            if (a.x0() != b.x0()) return Integer.compare(a.x0(), b.x0());
            if (a.z0() != b.z0()) return Integer.compare(a.z0(), b.z0());
            if (a.x1() != b.x1()) return Integer.compare(a.x1(), b.x1());
            if (a.z1() != b.z1()) return Integer.compare(a.z1(), b.z1());
            if (a.y() != b.y()) return Integer.compare(a.y(), b.y());
            return Integer.compare(a.rgb(), b.rgb());
        });

        float scale = TARGET_SIZE / Math.max(sx, sz);
        List<SiteLandmarkModels.Part> parts = new ArrayList<>();
        Cell run = null;
        int runTop = 0;
        for (Cell cell : cells) {
            boolean joins = run != null
                    && run.x0() == cell.x0() && run.x1() == cell.x1()
                    && run.z0() == cell.z0() && run.z1() == cell.z1()
                    && run.rgb() == cell.rgb() && runTop + 1 == cell.y();
            if (!joins) {
                emitPart(parts, run, runTop, yMin, sx, sz, scale);
                run = cell;
            }
            runTop = cell.y();
        }
        emitPart(parts, run, runTop, yMin, sx, sz, scale);
        if (parts.isEmpty() || parts.size() > MAX_PARTS) {
            throw new IllegalStateException("合并后 " + parts.size() + " 个盒子，超出预算");
        }
        return SiteLandmarkModels.ofParts(parts);
    }

    /** 一段竖盒落成一个 Part（x/y 居中、z 从底起，缩放后对齐模型中心）。 */
    private static void emitPart(List<SiteLandmarkModels.Part> parts, Cell run, int yTop,
                                 int yMin, int sx, int sz, float scale) {
        if (run == null) return;
        float hx = (run.x1() - run.x0() + 1) * 0.5F * scale;
        float hy = (run.z1() - run.z0() + 1) * 0.5F * scale;
        float cx = ((run.x0() + run.x1() + 1) * 0.5F - sx * 0.5F) * scale;
        float cz = ((run.z0() + run.z1() + 1) * 0.5F - sz * 0.5F) * scale;
        float z = (run.y() - yMin) * scale;
        float h = (yTop - run.y() + 1) * scale;
        parts.add(new SiteLandmarkModels.Part(cx, cz, z, hx, hy, h,
                run.rgb(), shade(run.rgb(), 0.85F)));
    }

    /** 方块的原版地图色；空气/玻璃等透明方块返回 0（不画）。 */
    private static int blockColor(BlockState state) {
        if (state.isAir()) return 0;
        try {
            MapColor color = state.getMapColor(null, null);
            if (color == null) color = state.getBlock().defaultMapColor();
            if (color == MapColor.NONE) return 0;
            return contrast(color.col);
        } catch (Throwable t) {
            // 个别方块按状态取色需要真实的方块访问器；取不到就跳过它
            try {
                MapColor color = state.getBlock().defaultMapColor();
                return color == MapColor.NONE ? 0 : contrast(color.col);
            } catch (Throwable ignored) {
                return 0;
            }
        }
    }

    /** 地图色偏粉偏灰，往明暗两头各推一点，沙盘上才压得住背景。 */
    private static int contrast(int rgb) {
        int r = push((rgb >> 16) & 0xFF);
        int g = push((rgb >> 8) & 0xFF);
        int b = push(rgb & 0xFF);
        return (r << 16) | (g << 8) | b;
    }

    private static int push(int channel) {
        int v = 128 + Math.round((channel - 128) * 1.25F);
        return Math.max(24, Math.min(255, v));
    }

    private static int shade(int rgb, float factor) {
        int r = Math.min(255, (int) (((rgb >> 16) & 0xFF) * factor));
        int g = Math.min(255, (int) (((rgb >> 8) & 0xFF) * factor));
        int b = Math.min(255, (int) ((rgb & 0xFF) * factor));
        return (r << 16) | (g << 8) | b;
    }

    /** 地图色盒子的朝向：转 0～3 个 90°（和面片那条路线的旋转约定必须一致）。 */
    private static SiteLandmarkModels.Model rotate(SiteLandmarkModels.Model model, int quarters) {
        int rot = quarters & 3;
        if (rot == 0) return model;
        List<SiteLandmarkModels.Part> parts = new ArrayList<>();
        for (SiteLandmarkModels.Part part : model.parts()) {
            float x = part.x();
            float y = part.y();
            float nx;
            float ny;
            float nhx;
            float nhy;
            switch (rot) {
                case 1 -> {
                    nx = y;
                    ny = -x;
                    nhx = part.hy();
                    nhy = part.hx();
                }
                case 2 -> {
                    nx = -x;
                    ny = -y;
                    nhx = part.hx();
                    nhy = part.hy();
                }
                default -> {
                    nx = -y;
                    ny = x;
                    nhx = part.hy();
                    nhy = part.hx();
                }
            }
            parts.add(new SiteLandmarkModels.Part(nx, ny, part.z(), nhx, nhy, part.h(),
                    part.top(), part.side()));
        }
        return SiteLandmarkModels.ofParts(parts);
    }

    /** 0..1 的稳定哈希（和渲染器的 hashTint 同一套）。 */
    private static float hash(long seed, int salt) {
        long h = seed + salt * 0x9E3779B97F4A7C15L;
        h ^= h >>> 30;
        h *= 0xBF58476D1CE4E5B9L;
        h ^= h >>> 27;
        h *= 0x94D049BB133111EBL;
        h ^= h >>> 31;
        return (h & 0xFF) / 255.0F;
    }
}
