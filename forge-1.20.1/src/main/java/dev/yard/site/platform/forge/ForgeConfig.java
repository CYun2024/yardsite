package dev.yard.site.platform.forge;

import dev.yard.site.YardSiteConfig;
import dev.yard.site.SandboxRevealStyle;
import dev.yard.site.structure.StructureMirror;
import dev.yard.site.structure.StructureRotation;
import net.minecraftforge.common.ForgeConfigSpec;

import java.util.HashMap;
import java.util.Map;

/**
 * Forge 1.20.1 的配置规格：TOML 键、默认值、范围和注释都留在这里，核心只拿 {@link YardSiteConfig} 的键。
 */
public final class ForgeConfig implements YardSiteConfig.Backend {

    private final Map<String, ForgeConfigSpec.ConfigValue<?>> values = new HashMap<>();
    private final ForgeConfigSpec spec;

    public ForgeConfig() {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();

        bool(builder, "site.spawnSiteSelect", true,
                "创建新世界时显示地形选区界面。独立安装时为出生点选择；与庭院系列共同安装时为庭院位置选择。"
                        + "关闭后按原版流程生成出生点。");
        intRange(builder, "site.selectRadius", 2000, 256, 8000,
                "沙盘的显示尺度：一根柱子代表多少格方块。"
                        + "柱子数固定（见 sandboxColumns），这个值越大单格越粗、看得越远；"
                        + "它不是地图边界 —— 地图可以右键拖动到任意位置，采样按需进行。");
        intRange(builder, "site.selectRadiusEpic", 8000, 256, 16000,
                "安装史诗地形（Epic Terrain 或其地形兼容版本）时使用的显示尺度。"
                        + "此类地形的山脉规模较大，常规 ±2000 格往往整体位于同一座山上，因此放宽至 ±8000 格。"
                        + "柱子数固定（见 epicSandboxColumns），这个值越大单格代表的方块越多、图越粗；"
                        + "要更清楚就调大 epicSandboxColumns（采样时间按平方涨），要更省就调小。");
        intRange(builder, "site.sandboxColumns", 128, 128, 512,
                "选区地图每边的柱体数量（固定档位，不随覆盖范围变化）："
                        + "128 为默认粗档，256 更细、512 最细，采样与每帧建模开销分别为 4 倍、16 倍。"
                        + "覆盖范围变大时柱子数保持不变，只让一根柱子代表更多方块，"
                        + "要点选细节请进入「区块精读」。");
        intRange(builder, "site.epicSandboxColumns", 96, 32, 512,
                "安装史诗地形时选区地图每边的柱体数量，也就是柱子有多粗。"
                        + "±8000 格、96 根时一根柱子约盖 167 格方块（约 10 个区块），"
                        + "比 64 根（250 格）细一半，采样时间约 4 秒 → 9 秒。"
                        + "128 根再细一倍，但采样约 16 秒、每帧建模约 30 ms。"
                        + "调大柱子变细、更精细也更慢（采样点数按平方涨）；调小更粗更快。");
        doubleRange(builder, "site.epicRelief", 3.0D, 0.5D, 12.0D,
                "安装史诗地形时沙盘的竖向夸张倍数（唯一的比例旋钮）。"
                        + "1.0 = 一格高 = 一格宽的真实比例，山最平；"
                        + "2.67 = 与不装史诗地形时的沙盘同一个比例；"
                        + "3.0 为默认，比常规略夸张（500 格的山约 50 像素高）；"
                        + "6 以上开始出现尖峰，10.7 就是最早的尖针版。"
                        + "只影响选区地图的观感，不影响采样与落点。");
        intRange(builder, "site.sampleThreads", 0, 0, 64,
                "选区地图后台采样线程数。0 表示自动，取 CPU 逻辑核心数的一半；也可手动指定 1～64。"
                        + "线程数越多采样越快，但会占用渲染线程的 CPU 资源；核心数较少时建议保持 0。");
        intRange(builder, "site.spawnChunkRadius", 3, 0, 8,
                "进入世界后保留的出生点区块半径（原版默认值为 2，即 5×5 区块）。"
                        + "启用 earlyEntry 时，其余区块在进入世界后继续生成；"
                        + "未启用时需等待对应数量的区块生成完成后再进入世界。0 表示使用世界设置。");
        bool(builder, "site.earlyEntry", false,
                "创建世界时仅等待 9 个出生点区块（约 2～3 秒）即进入世界，其余区块在进入后继续生成。"
                        + "默认关闭：等待时间较长，但加载界面中不会播放世界音效。");
        bool(builder, "site.instantReveal", false,
                "选区地图的柱体不播放入场淡入动画，采样完成后直接显示。出图速度不变，仅改变显示方式。"
                        + "此项仅影响选区地图，不影响落成动画。");
        enumValue(builder, "site.sandboxReveal", SandboxRevealStyle.BLOCK,
                "选区地图（大沙盘/精读）新地形的显形方式，两种模式互斥、不混用："
                        + "BLOCK = 块加载（默认）：每个 16×16 的块等数据凑齐后整块一起淡入，"
                        + "单块约 0.25 秒；COLUMN = 逐根柱子淡入：柱子采到一根就显示一根，"
                        + "从地图中心向外依次升上来，单根约 0.18 秒（暂时停用，拖动时边缘内容"
                        + "会排队 0.4~0.7 秒，仅作试用）。"
                        + "仅影响选区地图，不影响落成动画。逐柱淡入依赖 GPU 淡入着色器，"
                        + "着色器加载失败时会在日志里警告并退回块加载。");
        bool(builder, "site.revealAnim", true,
                "进入世界前播放落成动画：镜头飞向庭院，建筑线框或模型随之生成。"
                        + "与庭院系列共同安装时显示旅社，单独安装时仅显示地面与落点。"
                        + "关闭后使用原版加载界面。");
        doubleRange(builder, "site.revealLineWidth", 1.5D, 0.5D, 4.0D,
                "落成动画中金色线框的线宽（界面像素）。1.0～1.6 接近工程图效果，2.5 以上为粗线效果。"
                        + "线宽不随距离变化。");
        bool(builder, "site.revealLineGlow", true,
                "为金色线框叠加淡光晕，以提升暗背景下的可见性。性能不足时可关闭。");
        bool(builder, "site.revealSurface", true,
                "落成动画以「面」而非线框绘制建筑：可显示方块外观、花草、花盆、栏杆等细节。"
                        + "关闭后恢复金色线框。");
        bool(builder, "site.revealSurfaceScan", true,
                "建筑表面自下而上逐层填充，并显示扫描框。关闭后整栋建筑一次性出现。"
                        + "仅在 revealSurface 启用时生效。");
        intRange(builder, "site.revealFadeDelayMs", 1000, 0, 20000,
                "中心位置的真实地形显示后，建筑效果保留多久再开始淡出（毫秒）。"
                        + "0 表示立即开始淡出；淡出过程约 0.7 秒。");

        bool(builder, "structure.enabled", false,
                "以投影/结构文件作为选址目标。启用后，选区地图的占地框、落成动画以及创建世界时落成的建筑"
                        + "均以该文件为准。与庭院系列共同安装时优先使用此文件，不会同时生成两套建筑。");
        string(builder, "structure.file", "",
                "结构文件路径，支持 .litematic、.nbt、.schem 格式，无需安装投影类 mod。"
                        + "相对路径基于游戏目录。留空时自动使用 config/yardsite/structures/ 中第一个可读取的文件。");
        bool(builder, "structure.showInfo", false,
                "在选区地图左上角显示结构信息（名称、占地、高度、朝向，以及 T/M 旋转与镜像操作提示）。"
                        + "默认关闭以保持画面简洁。文件读取失败或未设置文件的提示不受此开关控制，始终显示。");
        enumValue(builder, "structure.rotation", StructureRotation.NONE,
                "落地时对结构执行顺时针旋转（0° / 90° / 180° / 270°）。"
                        + "占地范围、出生点、落成动画与实际方块一同旋转。");
        enumValue(builder, "structure.mirror", StructureMirror.NONE,
                "旋转之前先执行镜像：X 为左右翻转，Z 为前后翻转，XZ 为同时翻转。");
        intRange(builder, "structure.offsetX", 0, -256, 256,
                "将结构整体沿 +X 方向移动对应格数。用于调试对位，选区地图上的落点标记不受影响。");
        intRange(builder, "structure.offsetY", 0, -64, 64,
                "将结构整体沿 Y 轴移动对应格数。默认 0 为贴地；地基较厚的结构可设为 -1。");
        intRange(builder, "structure.offsetZ", 0, -256, 256,
                "将结构整体沿 +Z 方向移动对应格数。用于调试对位。");
        bool(builder, "structure.place", true,
                "创建世界时真实落成建筑。false 时不生成方块，仅播放落成动画。");
        bool(builder, "structure.flatten", true,
                "落成建筑前将占地范围整平：地基以下填充，地基以上清空，使坡地也能平整落成。"
                        + "关闭后严格按原始地形放置，可能部分埋入地下。");
        intRange(builder, "structure.maxVoxels", 4_000_000, 8_000, 100_000_000,
                "可读取结构的最大体积（长×宽×高，单位：格）。"
                        + "超过此值时不读取该文件，退回仅选择出生点的模式。"
                        + "上限 1 亿格；1 亿格约需 1.5 GB 可用堆（体素表 + 盒子索引），"
                        + "内存不够时会拒绝读取并在日志里说明，不会让游戏崩溃。");
        intRange(builder, "structure.maxLines", 12_000, 500, 60_000,
                "落成线框最多保留的线段数量。超过上限时优先保留轮廓、檐口等长线，丢弃栏杆等密集短线。"
                        + "数值越大细节越完整，但每帧绘制的线段也越多。");

        this.spec = builder.build();
    }

    public ForgeConfigSpec spec() {
        return spec;
    }

    @Override
    public Object get(String key) {
        ForgeConfigSpec.ConfigValue<?> value = values.get(key);
        if (value == null) {
            throw new IllegalArgumentException("unknown yardsite config key: " + key);
        }
        return value.get();
    }

    @Override
    public boolean isLoaded() {
        return spec.isLoaded();
    }

    private void bool(ForgeConfigSpec.Builder builder, String key, boolean def, String comment) {
        values.put(key, builder.comment(comment).define(key, def));
    }

    private void intRange(ForgeConfigSpec.Builder builder, String key, int def, int min, int max, String comment) {
        values.put(key, builder.comment(comment).defineInRange(key, def, min, max));
    }

    private void doubleRange(ForgeConfigSpec.Builder builder, String key, double def, double min, double max,
                             String comment) {
        values.put(key, builder.comment(comment).defineInRange(key, def, min, max));
    }

    private void string(ForgeConfigSpec.Builder builder, String key, String def, String comment) {
        values.put(key, builder.comment(comment).define(key, def));
    }

    private <E extends Enum<E>> void enumValue(ForgeConfigSpec.Builder builder, String key, E def, String comment) {
        values.put(key, builder.comment(comment).defineEnum(key, def));
    }
}