package dev.yard.site.platform.forge;

import dev.yard.site.platform.ClientPlatform;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.GenericDirtMessageScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;

/** Forge 1.20.1 的区块状态判断：ChunkStatus 还在老包，编译判据叫 isChunkCompiled。 */
public final class ForgeClientPlatform implements ClientPlatform {

    public static final ForgeClientPlatform INSTANCE = new ForgeClientPlatform();

    private ForgeClientPlatform() {}

    @Override
    public ChunkAccess chunkAt(ClientLevel level, int chunkX, int chunkZ) {
        return level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
    }

    @Override
    public boolean sectionCompiled(Minecraft mc, BlockPos pos) {
        return mc.levelRenderer != null && mc.levelRenderer.isChunkCompiled(pos);
    }

    @Override
    public Screen messageScreen(Component title) {
        return new GenericDirtMessageScreen(title);
    }

    /**
     * 1.20.1 的 GUI 深度窗口实测（z 存活梯子，2026-11-23）：有效 pose z ≈ [-1000, +9000] ——
     * 近平面 1000、远平面 ≈10000、模型视图带 ≈-9000 的平移，和 vanilla 字节码的
     * (1000, 21000) + (-11000) 不一样（这实例装了分层 GUI 类的库，投影被它接管）。
     * 沙盘带按这个窗口标定：整体落在文字层（z≈0，深度 ≈0.9）的远侧、远裁剪面之内。
     */
    @Override
    public float guiDepthNearZ() {
        return -200F;
    }

    @Override
    public float guiDepthFarZ() {
        return -800F;
    }

    @Override
    public float guiDepthOverlayZ() {
        return -100F;
    }

    @Override
    public boolean fadeShaderReady() {
        return ForgeVbo.fadeReady();
    }
}