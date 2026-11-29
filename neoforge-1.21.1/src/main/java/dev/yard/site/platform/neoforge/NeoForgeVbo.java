package dev.yard.site.platform.neoforge;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import dev.yard.site.YardSiteLog;
import dev.yard.site.platform.SiteVbo;

/**
 * 1.21.1 的显存缓冲实现。
 *
 * <p>1.21 的 {@link BufferBuilder} 用完之后 {@code build()} 出 {@link MeshData}，
 * {@link VertexBuffer#upload(MeshData)} 一次性传进显存，之后 {@code draw()} 只发 draw call。
 */
public final class NeoForgeVbo implements SiteVbo {

    private VertexBuffer buffer;
    private int vertices;

    /**
     * 跨上传复用的原生内存构建缓冲（渲染线程专用）：以前每次 upload 都
     * {@code new ByteBufferBuilder}（try-with-resources 立刻 free）—— 加载期每帧
     * 12 块 × 0.2-1.5MB 的 native malloc/free 是 GC 之外另一笔固定开销。
     * {@link ByteBufferBuilder} 是为复用设计的：Result 关闭后 {@link ByteBufferBuilder#discard()}
     * 把剩余字节搬回头部、纪元代 +1；容量不足自动增长。
     */
    private ByteBufferBuilder reuseBytes;

    private ByteBufferBuilder bytes() {
        if (reuseBytes == null) {
            reuseBytes = new ByteBufferBuilder(1 << 20);
        } else {
            // 正常轮 upload 内部已把 MeshData close（resultCount 归零），discard 是空操作；
            // 异常轮残留的区间在这里回收
            reuseBytes.discard();
        }
        return reuseBytes;
    }

    private void discardBytesQuietly() {
        try {
            if (reuseBytes != null) reuseBytes.discard();
        } catch (Throwable ignored) {
            // 复用不了就下次重建
        }
    }

    private static RuntimeException wrap(Throwable t) {
        return t instanceof RuntimeException re ? re : new RuntimeException(t);
    }

    /**
     * fade shader（{@code yardsite:terrain}）：顶点带「出生时刻」（UV0.x），淡入/长高 GPU 算。
     * 由 {@link NeoForgeClientEvents} 在资源重载时注册；{@code null} = 不可用，走 fallback。
     */
    private static volatile ShaderInstance fadeShader;
    private static volatile boolean fadeBroken;

    /** fade 路径的顶点格式：{@code Position+Color+UV0}，born 借道 UV0.x（24 字节）。 */
    private static volatile VertexFormat fadedFormat;

    static VertexFormat fadedFormat() {
        VertexFormat format = fadedFormat;
        if (format == null) {
            // 懒建：全部复用原版已注册的元素，不碰 1.21 的元素注册表
            format = VertexFormat.builder()
                    .add("Position", VertexFormatElement.POSITION)
                    .add("Color", VertexFormatElement.COLOR)
                    .add("UV0", VertexFormatElement.UV0)
                    .build();
            fadedFormat = format;
        }
        return format;
    }

    /** 注册 yardsite:terrain（资源重载时由 {@link NeoForgeClientEvents} 调一次）。 */
    static void registerFadeShader(NeoForgeClientEvents.ShaderRegistration registration) {
        if ("false".equalsIgnoreCase(System.getProperty("yardsite.fade.gpu", "on"))) {
            YardSiteLog.debug("fade shader 关闭（-Dyardsite.fade.gpu=false），淡入走 fallback");
            return;
        }
        try {
            registration.register(() -> {
                if (fadedFormat == null) fadedFormat();
                return new ShaderInstance(registration.resourceProvider(),
                        "yardsite:terrain", fadedFormat());
            }, shader -> fadeShader = shader);
        } catch (Throwable t) {
            fadeBroken = true;
            YardSiteLog.warn("fade shader 注册失败，淡入退回 CPU 路径：" + t);
        }
    }

    /** fade 路径可用吗（注册成功且没被属性/故障关掉）。 */
    static boolean fadeReady() {
        return fadeShader != null && !fadeBroken;
    }

    /** 落成「世界坐标直绘」的 shader（见 ForgeVbo#registerRevealShader 的注释）。 */
    private static volatile ShaderInstance revealShader;
    private static volatile boolean revealBroken;

    static void registerRevealShader(NeoForgeClientEvents.ShaderRegistration registration) {
        if ("false".equalsIgnoreCase(System.getProperty("yardsite.reveal.gpu", "on"))) {
            YardSiteLog.debug("世界坐标直绘关闭（-Dyardsite.reveal.gpu=false）");
            return;
        }
        try {
            registration.register(() -> new ShaderInstance(registration.resourceProvider(),
                    "yardsite:reveal", DefaultVertexFormat.POSITION_COLOR), shader -> revealShader = shader);
        } catch (Throwable t) {
            revealBroken = true;
            YardSiteLog.warn("世界坐标直绘 shader 注册失败，退回逐帧打包：" + t);
        }
    }

    /** 世界坐标直绘可用的 shader；{@code null} = 不可用。 */
    public static ShaderInstance revealShader() {
        return revealBroken ? null : revealShader;
    }

    @Override
    public void upload(float[] xyz, int[] argb, int vertexCount) {
        if (vertexCount <= 0) {
            vertices = 0;
            return;
        }
        try {
            BufferBuilder builder = new BufferBuilder(bytes(), VertexFormat.Mode.QUADS,
                    DefaultVertexFormat.POSITION_COLOR);
            for (int i = 0; i < vertexCount; i++) {
                int p = i * 3;
                builder.addVertex(xyz[p], xyz[p + 1], xyz[p + 2]).setColor(argb[i]);
            }
            MeshData mesh = builder.build();
            if (mesh == null) {
                vertices = 0;
                return;
            }
            if (buffer == null) buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
            buffer.bind();
            buffer.upload(mesh);
            vboName = captureVboName();
            VertexBuffer.unbind();
        } catch (Throwable t) {
            discardBytesQuietly();
            throw wrap(t);
        }
        vertices = vertexCount;
    }

    @Override
    public void uploadFaded(float[] xyz, int[] argb, float[] uv, int vertexCount) {
        if (vertexCount <= 0) {
            vertices = 0;
            return;
        }
        try {
            BufferBuilder builder = new BufferBuilder(bytes(), VertexFormat.Mode.QUADS, fadedFormat());
            for (int i = 0; i < vertexCount; i++) {
                int p = i * 3;
                // UV0 双通道：x = 出生时刻（秒），y = 0 地形 / >0 地物基座高度
                builder.addVertex(xyz[p], xyz[p + 1], xyz[p + 2])
                        .setColor(argb[i])
                        .setUv(uv[i * 2], uv[i * 2 + 1]);
            }
            MeshData mesh = builder.build();
            if (mesh == null) {
                vertices = 0;
                return;
            }
            if (buffer == null) buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
            buffer.bind();
            buffer.upload(mesh);
            vboName = captureVboName();
            VertexBuffer.unbind();
        } catch (Throwable t) {
            discardBytesQuietly();
            throw wrap(t);
        }
        vertices = vertexCount;
    }

    /** patch 回写用的直接字节缓冲（渲染线程专用，按需扩容）。 */
    private java.nio.ByteBuffer patchScratch;
    /**
     * 这块 VertexBuffer 的 GL buffer 名字（upload 时记下）。为什么不能假设
     * {@code VertexBuffer.bind()} 绑的是 {@code GL_ARRAY_BUFFER}：它绑的是 VAO
     * （31 号文档 §3.1）。读 VAO 属性 0 的 {@code VERTEX_ATTRIB_ARRAY_BUFFER_BINDING}
     * 才是真名字；取不到返回 -1，由 {@link #patchVertices} 抛错、调用方退回整块重烘。
     */
    private int vboName = -1;

    private int captureVboName() {
        try {
            int name = org.lwjgl.opengl.GL20.glGetVertexAttribi(0,
                    org.lwjgl.opengl.GL20.GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING);
            return name > 0 ? name : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public void patchVertices(int dstVertex, float[] xyz, int[] argb, float[] uv,
                              int srcVertex, int vertexCount) {
        if (buffer == null || vertexCount <= 0) return;
        int stride = uv != null ? 24 : 16;
        int byteLen = vertexCount * stride;
        if (patchScratch == null || patchScratch.capacity() < byteLen) {
            int cap = Math.max(4096, byteLen);
            patchScratch = java.nio.ByteBuffer.allocateDirect(cap).order(java.nio.ByteOrder.nativeOrder());
        }
        patchScratch.clear();
        for (int i = 0; i < vertexCount; i++) {
            int s = srcVertex + i;
            int p = s * 3;
            patchScratch.putFloat(xyz[p]);
            patchScratch.putFloat(xyz[p + 1]);
            patchScratch.putFloat(xyz[p + 2]);
            int c = argb[s];
            patchScratch.put((byte) (c >> 16));
            patchScratch.put((byte) (c >> 8));
            patchScratch.put((byte) c);
            patchScratch.put((byte) (c >>> 24));
            if (uv != null) {
                patchScratch.putFloat(uv[s * 2]);
                patchScratch.putFloat(uv[s * 2 + 1]);
            }
        }
        patchScratch.flip();
        int name = vboName;
        if (name <= 0) {
            throw new IllegalStateException("tile VBO 名字未知，无法原地回写");
        }
        int prev = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER, name);
            org.lwjgl.opengl.GL15.glBufferSubData(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER,
                    (long) dstVertex * stride, patchScratch);
        } catch (Throwable t) {
            throw wrap(t);
        } finally {
            org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER, prev);
        }
    }

    // ── 定容直绘：自建 VAO/VBO/EBO（和 ForgeVbo 同一套，理由见那边）────────────
    private int paddedVao = -1;
    private int paddedVbo = -1;
    private int paddedEbo = -1;
    private int paddedCapacity;
    private int paddedDrawn;
    private boolean paddedLogged;
    private boolean paddedDrewOnce;

    /** 每个四边形拆两个三角形的索引模式（和 VertexFormat.Mode.QUADS 的拆法一致）。 */
    private static final int[] QUAD_INDEX = {0, 1, 2, 2, 3, 0};

    @Override
    public void initPadded(int vertexCount) {
        if (vertexCount <= 0) return;
        if (paddedVao > 0 && vertexCount <= paddedCapacity) {
            paddedDrawn = 0;
            vertices = 0;
            return;
        }
        releasePadded();
        int vao = 0;
        int vbo = 0;
        int ebo = 0;
        try {
            vao = GlStateManager._glGenVertexArrays();
            vbo = GlStateManager._glGenBuffers();
            ebo = GlStateManager._glGenBuffers();
            if (vao <= 0 || vbo <= 0 || ebo <= 0) {
                throw new IllegalStateException("VAO/VBO/EBO 分配失败（" + vao + "/" + vbo + "/" + ebo + "）");
            }
            GlStateManager._glBindVertexArray(vao);
            int prevArray = org.lwjgl.opengl.GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) vertexCount * 16L, GL15.GL_DYNAMIC_DRAW);
            DefaultVertexFormat.POSITION_COLOR.setupBufferState();
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, prevArray);
            GlStateManager._glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ebo);
            buildQuadIndices(vertexCount / 4);
            GlStateManager._glBindVertexArray(0);
            // 动过 VAO/属性数组，必须让原版的属性状态缓存失效（理由见 ForgeVbo#initPadded）
            BufferUploader.invalidate();
            paddedVao = vao;
            paddedVbo = vbo;
            paddedEbo = ebo;
            paddedCapacity = vertexCount;
            paddedDrawn = 0;
            vertices = 0;
            logPaddedSelfCheck();
        } catch (Throwable t) {
            GlStateManager._glBindVertexArray(0);
            BufferUploader.invalidate();
            if (ebo > 0) GL15.glDeleteBuffers(ebo);
            if (vbo > 0) GL15.glDeleteBuffers(vbo);
            if (vao > 0) GlStateManager._glDeleteVertexArrays(vao);
            throw wrap(t);
        }
    }

    /** 一次性自检：把 GL 实际记住的 VAO 绑定与属性布点读回来（布错就是整片空白）。 */
    private void logPaddedSelfCheck() {
        if (paddedLogged) return;
        paddedLogged = true;
        try {
            GlStateManager._glBindVertexArray(paddedVao);
            int bound = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            java.nio.IntBuffer probe = org.lwjgl.BufferUtils.createIntBuffer(1);
            StringBuilder attrs = new StringBuilder();
            for (int i = 0; i < 2; i++) {
                if (i > 0) attrs.append("，");
                probe.clear();
                GL20.glGetVertexAttribiv(i, GL20.GL_VERTEX_ATTRIB_ARRAY_ENABLED, probe);
                int enabled = probe.get(0);
                probe.clear();
                GL20.glGetVertexAttribiv(i, GL20.GL_VERTEX_ATTRIB_ARRAY_STRIDE, probe);
                int stride = probe.get(0);
                probe.clear();
                GL20.glGetVertexAttribiv(i, GL20.GL_VERTEX_ATTRIB_ARRAY_SIZE, probe);
                int size = probe.get(0);
                attrs.append(i).append(':').append(enabled).append('/').append(stride)
                        .append('/').append(size);
            }
            GlStateManager._glBindVertexArray(0);
            BufferUploader.invalidate();
            YardSiteLog.debug("落成定容自检：vao " + paddedVao + " / vbo " + paddedVbo
                    + " / ebo " + paddedEbo + "，容量 " + paddedCapacity + " 顶点（索引 "
                    + (paddedCapacity / 4) * 6 + "），绑定读回 " + bound
                    + (bound == paddedVao ? " ✓" : " ✗")
                    + "，属性 [enabled/stride/size] " + attrs + "（期望 1/16/3 与 1/16/4）");
        } catch (Throwable t) {
            YardSiteLog.warn("落成定容自检失败（不影响绘制）：" + t);
        }
    }

    private void buildQuadIndices(int quads) {
        if (quads <= 0) {
            GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, 0L, GL15.GL_STATIC_DRAW);
            return;
        }
        int total = quads * 6;
        java.nio.IntBuffer idx = org.lwjgl.BufferUtils.createIntBuffer(total);
        int[] chunk = new int[QUAD_INDEX.length * 2048];
        int done = 0;
        while (done < quads) {
            int n = Math.min((chunk.length / QUAD_INDEX.length), quads - done);
            for (int q = 0; q < n; q++) {
                int base = (done + q) * 4;
                int o = q * QUAD_INDEX.length;
                for (int k = 0; k < QUAD_INDEX.length; k++) chunk[o + k] = base + QUAD_INDEX[k];
            }
            idx.put(chunk, 0, n * QUAD_INDEX.length);
            done += n;
        }
        idx.flip();
        GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, idx, GL15.GL_STATIC_DRAW);
    }

    private void releasePadded() {
        if (paddedEbo > 0) {
            GL15.glDeleteBuffers(paddedEbo);
            paddedEbo = -1;
        }
        if (paddedVbo > 0) {
            GL15.glDeleteBuffers(paddedVbo);
            paddedVbo = -1;
        }
        if (paddedVao > 0) {
            GlStateManager._glDeleteVertexArrays(paddedVao);
            paddedVao = -1;
        }
        paddedCapacity = 0;
        paddedDrawn = 0;
    }

    @Override
    public void replaceBytes(java.nio.ByteBuffer packed, int byteLen) {
        if (paddedVbo <= 0 || byteLen <= 0) return;
        if (byteLen > paddedCapacity * 16) {
            YardSiteLog.warn("落成定容缓冲容量不足（要 " + byteLen / 16 + " 顶点 / 容量 "
                    + paddedCapacity + "），这一帧跳过上传");
            return;
        }
        int prev = org.lwjgl.opengl.GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, paddedVbo);
            // 用 glBufferSubData（glBufferData 带数据每帧要新分配存储，实机反而更慢；
            // 理由见 ForgeVbo#replaceBytes）
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, packed);
        } finally {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prev);
        }
        paddedDrawn = byteLen / 16;
        vertices = paddedDrawn;
    }

    @Override
    public boolean paddedReady() {
        // 只判「缓冲立起来了」：paddedDrawn 是 replaceBytes 才赋的值，要求它会造成死锁
        // （见 ForgeVbo#paddedReady 的注释）。首帧画空由 drawPadded 的 indices <= 0 早退挡着。
        return paddedVao > 0 && paddedVbo > 0 && paddedCapacity > 0;
    }

    @Override
    public void drawPaddedRange() {
        if (paddedVao <= 0 || paddedDrawn <= 0) return;
        int indices = (paddedDrawn / 4) * 6;
        if (indices <= 0) return;
        BufferUploader.invalidate();
        GlStateManager._glBindVertexArray(paddedVao);
        GL11.glDrawElements(GL11.GL_TRIANGLES, indices, GL11.GL_UNSIGNED_INT, 0L);
        GlStateManager._glBindVertexArray(0);
        BufferUploader.invalidate();
    }

    @Override
    public void draw(org.joml.Matrix4f modelView) {
        draw(modelView, 1.0F);
    }

    @Override
    public void draw(org.joml.Matrix4f modelView, float alpha) {
        if (paddedVao > 0) {
            drawPadded(modelView, alpha);
            return;
        }
        if (buffer == null || vertices <= 0) return;
        // 和 1.20.1 同样的理由：draw() 只发 drawElements，shader uniform 得走 drawWithShader
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        // alpha < 1 = 补边块淡入（见 SiteVbo#draw(Matrix4f, float)）
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, alpha);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(515); // GL_LEQUAL
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        buffer.bind();
        buffer.drawWithShader(modelView != null ? modelView : RenderSystem.getModelViewMatrix(),
                RenderSystem.getProjectionMatrix(), RenderSystem.getShader());
        VertexBuffer.unbind();
    }

    /** 定容缓冲的绘制：只画 {@link #replaceBytes} 最近给的那一段（1.21.1 有 setDefaultUniforms）。 */
    private void drawPadded(org.joml.Matrix4f modelView, float alpha) {
        int indices = (paddedDrawn / 4) * 6;
        if (indices <= 0) return;
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, alpha);
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(515);
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        ShaderInstance shader = RenderSystem.getShader();
        if (shader != null) {
            shader.setDefaultUniforms(VertexFormat.Mode.QUADS,
                    modelView != null ? modelView : RenderSystem.getModelViewMatrix(),
                    RenderSystem.getProjectionMatrix(),
                    net.minecraft.client.Minecraft.getInstance().getWindow());
            shader.apply();
        }
        GlStateManager._glBindVertexArray(paddedVao);
        GL11.glDrawElements(GL11.GL_TRIANGLES, indices, GL11.GL_UNSIGNED_INT, 0L);
        GlStateManager._glBindVertexArray(0);
        BufferUploader.invalidate();
        if (shader != null) shader.clear();
        if (!paddedDrewOnce) {
            paddedDrewOnce = true;
            int err = GL11.glGetError();
            YardSiteLog.debug("落成定容首绘：顶点 " + paddedDrawn + "，索引 " + indices
                    + "，glGetError " + err + (err == 0 ? "（无错）" : "（有错，见 GL 调试信息）"));
        }
    }

    @Override
    public void drawFaded(org.joml.Matrix4f modelView, float globalAlpha,
                          float clockSec, float fadeSec, float fadeFloor, boolean grow,
                          float holdAlpha) {
        if (buffer == null || vertices <= 0) return;
        ShaderInstance shader = fadeShader;
        if (shader == null || fadeBroken) {
            draw(modelView, globalAlpha);
            return;
        }
        try {
            RenderSystem.setShader(() -> shader);
            RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, globalAlpha);
            com.mojang.blaze3d.shaders.Uniform u = shader.getUniform("ClockSec");
            if (u != null) u.set(clockSec);
            u = shader.getUniform("FadeSec");
            if (u != null) u.set(fadeSec);
            u = shader.getUniform("FadeFloor");
            if (u != null) u.set(fadeFloor);
            u = shader.getUniform("GrowOn");
            if (u != null) u.set(grow ? 1.0F : 0.0F);
            u = shader.getUniform("HoldAlpha");
            if (u != null) u.set(holdAlpha);
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(515);
            RenderSystem.depthMask(true);
            RenderSystem.disableCull();
            buffer.bind();
            buffer.drawWithShader(modelView != null ? modelView : RenderSystem.getModelViewMatrix(),
                    RenderSystem.getProjectionMatrix(), shader);
            VertexBuffer.unbind();
        } catch (Throwable t) {
            fadeBroken = true;
            YardSiteLog.warn("fade shader 绘制失败，永久退回 CPU 淡入路径：" + t);
            draw(modelView, globalAlpha);
        }
    }

    @Override
    public boolean ready() {
        return buffer != null && vertices > 0;
    }

    @Override
    public void close() {
        releasePadded();
        if (buffer != null) {
            buffer.close();
            buffer = null;
        }
        vboName = -1;
        vertices = 0;
    }
}
