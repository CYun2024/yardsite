package dev.yard.site.platform;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.jetbrains.annotations.Nullable;

/**
 * 客户端区块状态的版本门面：{@code ChunkStatus} 的包名、{@code LevelRenderer} 的“方块列编译好”
 * 判断在 1.20.1/1.21.1 不一样，核心只问这两个问题。
 */
public interface ClientPlatform {

    @Nullable
    ChunkAccess chunkAt(ClientLevel level, int chunkX, int chunkZ);

    /** 区块数据到货（不加载新区块）。 */
    default boolean chunkArrived(ClientLevel level, int chunkX, int chunkZ) {
        return chunkAt(level, chunkX, chunkZ) != null;
    }

    /** 这个位置的区块网格是否已经编译并可见。 */
    boolean sectionCompiled(Minecraft mc, BlockPos pos);

    /** “准备创建世界”的兜底界面：1.20.1 叫 GenericDirtMessageScreen，1.21.1 叫 GenericMessageScreen。 */
    Screen messageScreen(Component title);

    /**
     * 沙盘的 GPU 深度遮挡能不能用（默认支持）。
     *
     * <p>这套方案在 1.21.1 上验证过；1.20.1 的深度窗口和 1.21.1 不一样（见
     * {@link #guiDepthNearZ()}），标定好之后同样支持。
     */
    default boolean guiDepthSupported() {
        return true;
    }

    /**
     * GPU 深度带的<b>近端</b>（pose z，模型深度 +1 落在这）：必须比 GUI 平面（文字/按钮所在的
     * z≈0）更近，才不会把界面文字挡住。
     *
     * <p>两个版本的 GUI 投影窗口实测不同（用 SiteTerrainRenderer 的 z 存活梯子量的）：
     * 1.21.1 ≈ [-21000, -1000] 平移 -11000 前后的有效带很宽；1.20.1 + 分层 GUI 库的环境实测
     * 有效窗口只有 ≈ [-1000, +9000]，带宽窄得多，近端要收进 -200 附近。
     */
    default float guiDepthNearZ() {
        return -3650F;
    }

    /** GPU 深度带的<b>远端</b>（pose z，模型深度 -1 落在这）：必须留在远裁剪面之内。 */
    default float guiDepthFarZ() {
        return -4350F;
    }

    /** 蓝图/悬浮框等第二层标注的深度：必须比沙盘带更近（压在最上面）。 */
    default float guiDepthOverlayZ() {
        return -100F;
    }

    /**
     * fade shader（{@code yardsite:terrain}）注册成功了吗。成功时 tile 几何带「出生时刻」
     * 属性，淡入/长高由 GPU 按 uniform 时钟算，CPU 不用为动画重烘任何几何；
     * 失败（资源缺失 / 老 Iris 不认自定义核心着色器 / 出错）时渲染器退回
     * 「逐柱 alpha 烘进顶点 + 动画期重烘 / 整块淡入」的 fallback，观感略粗但一定对。
     */
    default boolean fadeShaderReady() {
        return false;
    }
}