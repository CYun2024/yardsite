package dev.yard.site.platform.forge;

import dev.yard.site.YardSite;
import dev.yard.site.view.SurfaceReload;
import net.minecraft.server.packs.resources.ResourceProvider;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.io.IOException;

/** Forge 客户端资源重载监听器；MOD 总线。 */
@Mod.EventBusSubscriber(modid = YardSite.MODID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class ForgeClientModEvents {

    private ForgeClientModEvents() {}

    @SubscribeEvent
    public static void onRegisterReloadListeners(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener(SurfaceReload.listener());
    }

    /**
     * 注册 yardsite:terrain 核心着色器：顶点带「出生时刻」，淡入/长高 GPU 算
     * （见 ForgeVbo#drawFaded）。注册失败由 ForgeVbo 记 fadeBroken，渲染器退回 fallback。
     */
    @SubscribeEvent
    public static void onRegisterShaders(RegisterShadersEvent event) {
        ForgeVbo.registerFadeShader(new ForgeClientModEvents.ShaderRegistration() {
            @Override
            public ResourceProvider resourceProvider() {
                return event.getResourceProvider();
            }

            @Override
            public void register(ShaderSupplier supplier, java.util.function.Consumer<net.minecraft.client.renderer.ShaderInstance> onLoaded) {
                try {
                    event.registerShader(supplier.get(), onLoaded);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        });
        // 落成「世界坐标直绘」：几何只传一次，每帧只改 uniform（见 ForgeVbo#registerRevealShader）
        ForgeVbo.registerRevealShader(new ForgeClientModEvents.ShaderRegistration() {
            @Override
            public ResourceProvider resourceProvider() {
                return event.getResourceProvider();
            }

            @Override
            public void register(ShaderSupplier supplier, java.util.function.Consumer<net.minecraft.client.renderer.ShaderInstance> onLoaded) {
                try {
                    event.registerShader(supplier.get(), onLoaded);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        });
    }

    /** 把事件接口包一层，ForgeVbo 就不用 import Forge 事件类。 */
    interface ShaderRegistration {
        ResourceProvider resourceProvider();

        void register(ShaderSupplier supplier,
                      java.util.function.Consumer<net.minecraft.client.renderer.ShaderInstance> onLoaded);
    }

    interface ShaderSupplier {
        net.minecraft.client.renderer.ShaderInstance get() throws IOException;
    }
}
