package dev.yard.site.platform.neoforge;

import dev.yard.site.YardSite;
import dev.yard.site.client.ChunkLoadDiagnostics;
import dev.yard.site.view.SiteRevealGuard;
import dev.yard.site.view.SurfaceReload;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;

import java.io.IOException;

/** 客户端事件的三处入口；核心只留 tick / 拦截判断 / 重载监听器。 */
@EventBusSubscriber(modid = YardSite.MODID, value = Dist.CLIENT)
public final class NeoForgeClientEvents {

    private NeoForgeClientEvents() {}

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        ChunkLoadDiagnostics.tick();
    }

    @SubscribeEvent
    public static void onScreenOpening(ScreenEvent.Opening event) {
        if (SiteRevealGuard.shouldCancel(event.getScreen())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onRegisterReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener(SurfaceReload.listener());
    }

    /**
     * 注册 yardsite:terrain 核心着色器：顶点带「出生时刻」，淡入/长高 GPU 算
     * （见 NeoForgeVbo#drawFaded）。注册失败由 NeoForgeVbo 记 fadeBroken，渲染器退回 fallback。
     */
    @SubscribeEvent
    public static void onRegisterShaders(RegisterShadersEvent event) {
        NeoForgeVbo.registerFadeShader(new ShaderRegistration() {
            @Override
            public ResourceProvider resourceProvider() {
                return event.getResourceProvider();
            }

            @Override
            public void register(ShaderSupplier supplier,
                                 java.util.function.Consumer<net.minecraft.client.renderer.ShaderInstance> onLoaded) {
                try {
                    event.registerShader(supplier.get(), onLoaded);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        });
        // 落成「世界坐标直绘」：几何只传一次，每帧只改 uniform
        NeoForgeVbo.registerRevealShader(new ShaderRegistration() {
            @Override
            public ResourceProvider resourceProvider() {
                return event.getResourceProvider();
            }

            @Override
            public void register(ShaderSupplier supplier,
                                 java.util.function.Consumer<net.minecraft.client.renderer.ShaderInstance> onLoaded) {
                try {
                    event.registerShader(supplier.get(), onLoaded);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        });
    }

    /** 把事件接口包一层，NeoForgeVbo 就不用 import NeoForge 事件类。 */
    interface ShaderRegistration {
        ResourceProvider resourceProvider();

        void register(ShaderSupplier supplier,
                      java.util.function.Consumer<net.minecraft.client.renderer.ShaderInstance> onLoaded);
    }

    interface ShaderSupplier {
        net.minecraft.client.renderer.ShaderInstance get() throws IOException;
    }
}