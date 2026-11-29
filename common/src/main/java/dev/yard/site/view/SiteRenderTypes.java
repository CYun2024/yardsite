package dev.yard.site.view;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;

import dev.yard.site.YardSiteLog;

/**
 * 沙盘专用的渲染类型：<b>测深度、但不写深度</b>的半透明批次。
 *
 * <p>为什么需要它：阴影（地物影子 / 村庄接触阴影）要同时满足三件事 ——
 * <ol>
 *   <li>被前面的地形挡住（所以<b>必须测深度</b>，否则阴影会浮到山前面、<b>也会盖在地物上</b>）；</li>
 *   <li>几层影子之间、以及不同地物的影子之间不能互相遮挡（否则「谁挡住谁」随视角翻转 = 闪）；</li>
 *   <li>和柱顶几乎共面，所以不能靠写深度来分胜负。</li>
 * </ol>
 * 只有「测 + 不写」同时成立才行。Minecraft 内置的 {@code RenderType.gui()} 是「测 + 写」
 * （CompositeState 默认 {@code COLOR_DEPTH_WRITE}，setup 会把 depthMask 拉回 true），
 * {@code RenderType.guiOverlay()} 是「不测 + 不写」（会盖住地物）。
 *
 * <p>内置类型里没有这个组合，所以自己拼一个。这里<b>直接 new 那几个 state shard</b>，
 * 不用反射取 {@code COLOR_WRITE} 之类的静态字段：正式版里字段名是 SRG（{@code f_110115_}），
 * 写 `"COLOR_WRITE"` 在生产环境会 `NoSuchFieldException`（2026-11-26 20:07 的日志就是这个）。
 * 这几个内部类的构造器都是 public，直接用即可。
 */
final class SiteRenderTypes {

    private static RenderType shadow;
    private static boolean failed;

    private SiteRenderTypes() {}

    /** 阴影批次：POSITION_COLOR + 半透明 + LEQUAL 深度测试（默认）+ 只写颜色。 */
    static RenderType shadow() {
        RenderType cached = shadow;
        if (cached != null) return cached;
        if (failed) return RenderType.gui();
        synchronized (SiteRenderTypes.class) {
            if (shadow != null) return shadow;
            if (failed) return RenderType.gui();
            try {
                RenderType.CompositeState state = RenderType.CompositeState.builder()
                        .setShaderState(new RenderStateShard.ShaderStateShard(
                                GameRenderer::getPositionColorShader))
                        .setTransparencyState(new RenderStateShard.TransparencyStateShard(
                                "yardsite_translucent",
                                () -> {
                                    RenderSystem.enableBlend();
                                    RenderSystem.defaultBlendFunc();
                                },
                                () -> RenderSystem.disableBlend()))
                        // (colorWrite, depthWrite) = (true, false)：写颜色、不写深度
                        .setWriteMaskState(new RenderStateShard.WriteMaskStateShard(true, false))
                        .createCompositeState(false);
                shadow = RenderType.create("yardsite_shadow",
                        DefaultVertexFormat.POSITION_COLOR, VertexFormat.Mode.QUADS,
                        32768, false, false, state);
                return shadow;
            } catch (Throwable t) {
                failed = true;
                YardSiteLog.warn("阴影渲染类型建不起来，退回 RenderType.gui()"
                        + "（图层正确，但影子重叠处可能仍会闪）：" + t);
                return RenderType.gui();
            }
        }
    }
}
