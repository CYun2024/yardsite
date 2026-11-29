package dev.yard.site.platform.forge;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.google.common.collect.ImmutableMap;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.server.packs.resources.ResourceProvider;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import dev.yard.site.YardSiteLog;
import dev.yard.site.platform.SiteVbo;

/**
 * 1.20.1 的显存缓冲实现。
 *
 * <p>{@link VertexBuffer#upload(BufferBuilder)} 会一次性 {@code glBufferData}，之后
 * {@link VertexBuffer#draw()} 只发 draw call —— 静止帧不再重传那几 MB 顶点。
 */
public final class ForgeVbo implements SiteVbo {

    private VertexBuffer buffer;
    private int vertices;

    /**
     * 跨上传复用的构建器（渲染线程专用）：以前每次 upload 都 {@code new BufferBuilder}
     * —— 加载期每帧 12 块 × 0.2-1.5MB 的短命堆分配是 young-gen GC 风暴的直接来源
     * （1.20.1 的 builder 内部是堆上 ByteBuffer）。{@link BufferBuilder#begin} 可在
     * {@code end()} 之后反复调用（原版 Tesselator 同款模式），容量不足自动扩容。
     */
    private BufferBuilder reuse;

    private BufferBuilder builder() {
        if (reuse == null) reuse = new BufferBuilder(1 << 20);
        return reuse;
    }

    /**
     * fade shader（{@code yardsite:terrain}）：顶点带「出生时刻」（UV0.x），淡入/长高 GPU 算。
     * 由 {@link ForgeClientModEvents} 在资源重载时注册；{@code null} = 不可用，走 fallback。
     */
    private static volatile ShaderInstance fadeShader;
    private static volatile boolean fadeBroken;

    /** fade 路径的顶点格式：{@code Position+Color+UV0}，born 借道 UV0.x（24 字节）。 */
    private static volatile VertexFormat fadedFormat;

    static VertexFormat fadedFormat() {
        VertexFormat format = fadedFormat;
        if (format == null) {
            // 懒建：摸 MC 类要在客户端就绪之后（Platform.newVbo 只在渲染线程调用）
            format = new VertexFormat(ImmutableMap.<String, VertexFormatElement>builder()
                    .put("Position", new VertexFormatElement(0,
                            VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.POSITION, 3))
                    .put("Color", new VertexFormatElement(0,
                            VertexFormatElement.Type.UBYTE, VertexFormatElement.Usage.COLOR, 4))
                    .put("UV0", new VertexFormatElement(0,
                            VertexFormatElement.Type.FLOAT, VertexFormatElement.Usage.UV, 2))
                    .build());
            fadedFormat = format;
        }
        return format;
    }

    /** 注册 yardsite:terrain（资源重载时由 {@link ForgeClientModEvents} 调一次）。 */
    static void registerFadeShader(ForgeClientModEvents.ShaderRegistration registration) {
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

    /**
     * 落成「世界坐标直绘」的 shader（{@code yardsite:reveal}）：顶点是世界坐标，
     * 投影在顶点着色器里算，所以几何只上传一次、之后每帧只改 uniform。
     *
     * <p>注意 json 必须是 1.20.1 的 schema（{@code "vertex"} / {@code "fragment"} / {@code "values"}）——
     * {@code terrain.json} 那份写成别的格式，实机一直报
     * {@code Missing vertex, expected to find a string}，所以沙盘的 GPU 淡入从来没生效过。
     */
    private static volatile ShaderInstance revealShader;
    private static volatile boolean revealBroken;

    static void registerRevealShader(ForgeClientModEvents.ShaderRegistration registration) {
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
        // 自己的复用构建器：不用 Tesselator 的那个，它可能正被 BufferSource 占着
        BufferBuilder builder = builder();
        try {
            builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
            for (int i = 0; i < vertexCount; i++) {
                int p = i * 3;
                // 和 FastVertexForge 同样的理由：按字节偏移直写，别走 vertex()/color() 的元素遍历
                builder.putFloat(0, xyz[p]);
                builder.putFloat(4, xyz[p + 1]);
                builder.putFloat(8, xyz[p + 2]);
                int c = argb[i];
                builder.putByte(12, (byte) (c >> 16));
                builder.putByte(13, (byte) (c >> 8));
                builder.putByte(14, (byte) c);
                builder.putByte(15, (byte) (c >>> 24));
                // 位置指针靠 nextElement 推进（endVertex 只顶点计数），见 FastVertexForge
                builder.nextElement();
                builder.nextElement();
                builder.endVertex();
            }
            BufferBuilder.RenderedBuffer rendered = builder.end();
            if (buffer == null) buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
            buffer.bind();
            buffer.upload(rendered);
            vboName = captureVboName();
            VertexBuffer.unbind();
        } catch (Throwable t) {
            // 构建中途失败会留下未收尾的批：整个弃掉，下次重建（异常继续向上抛，
            // 由调用方决定降级）
            dropBuilderQuietly();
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
        BufferBuilder builder = builder();
        try {
            builder.begin(VertexFormat.Mode.QUADS, fadedFormat());
            for (int i = 0; i < vertexCount; i++) {
                int p = i * 3;
                builder.putFloat(0, xyz[p]);
                builder.putFloat(4, xyz[p + 1]);
                builder.putFloat(8, xyz[p + 2]);
                int c = argb[i];
                builder.putByte(12, (byte) (c >> 16));
                builder.putByte(13, (byte) (c >> 8));
                builder.putByte(14, (byte) c);
                builder.putByte(15, (byte) (c >>> 24));
                // UV0 双通道：x = 出生时刻（秒），y = 0 地形 / >0 地物基座高度
                builder.putFloat(16, uv[i * 2]);
                builder.putFloat(20, uv[i * 2 + 1]);
                builder.nextElement();
                builder.nextElement();
                builder.nextElement();
                builder.endVertex();
            }
            BufferBuilder.RenderedBuffer rendered = builder.end();
            if (buffer == null) buffer = new VertexBuffer(VertexBuffer.Usage.STATIC);
            buffer.bind();
            buffer.upload(rendered);
            vboName = captureVboName();
            VertexBuffer.unbind();
        } catch (Throwable t) {
            dropBuilderQuietly();
            throw wrap(t);
        }
        vertices = vertexCount;
    }

    private static RuntimeException wrap(Throwable t) {
        return t instanceof RuntimeException re ? re : new RuntimeException(t);
    }

    private void dropBuilderQuietly() {
        try {
            if (reuse != null) reuse.clear();
        } catch (Throwable ignored) {
            // 复用不了就下次重建
        }
        reuse = null;
    }

    /** patch 回写用的直接字节缓冲（渲染线程专用，按需扩容）。 */
    private java.nio.ByteBuffer patchScratch;
    /**
     * 这块 VertexBuffer 的 GL buffer 名字（upload 时记下）。
     *
     * <p>{@code VertexBuffer.bind()} 绑的是 <b>VAO</b>，不是 {@code GL_ARRAY_BUFFER}（31 号文档 §3.1），
     * 所以不能再假设「bind 之后 ARRAY_BUFFER 就是本块」。upload 里
     * {@code VertexFormat.setupBufferState()} 会把 VBO 绑进 VAO 的属性槽，读属性 0 的
     * {@code VERTEX_ATTRIB_ARRAY_BUFFER_BINDING} 才是真名字。取不到就保持 -1，
     * 由 {@link #patchVertices} 抛错、调用方退回整块重烘（绝不对着不确定的缓冲乱写）。
     */
    private int vboName = -1;

    /**
     * 读出当前 VAO 属性 0 绑定的 VBO 名字（必须在 {@code buffer.bind()} 之后调用）。
     *
     * <p>以前这里用的是「bind() 后 ARRAY_BUFFER 上就是本块」的假设，实机后果是拖动后
     * 偶尔出现黑色长条：回写落到了上一帧最后 upload 的那个 tile 的 VBO 上。
     */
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
            // 定位不到这块 VBO：交给调用方退回整块重烘（宁可慢，也不能写坏别的 tile）
            throw new IllegalStateException("tile VBO 名字未知，无法原地回写");
        }
        int prev = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            // 只动 ARRAY_BUFFER，不碰 VAO（绑 VAO 反而会干扰原版的属性缓存）
            org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER, name);
            org.lwjgl.opengl.GL15.glBufferSubData(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER,
                    (long) dstVertex * stride, patchScratch);
        } catch (Throwable t) {
            throw wrap(t);
        } finally {
            org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL15.GL_ARRAY_BUFFER, prev);
        }
    }

    // ── 定容直绘：自建 VAO/VBO/EBO ────────────────────────────────────────────
    //
    // 以前这里走 VertexBuffer.upload(BufferBuilder)，为了把「绘制数量」固定下来必须
    // 逐顶点写满整个容量（落成那边 575 万顶点 / 92 MB）：实机一次 645 ms，窗口内 GC
    // 连爆 67 次 / 694 ms；而 indexCount 又被 upload 定死，每帧都得把整个容量画一遍，
    // 于是调用方还得每帧把「上一帧多出来的尾巴」抹零（否则漏出旧机位的几何）。
    //
    // 自己拿 VAO/VBO/EBO 之后三件事一起解决：
    //   · 容量靠 glBufferData(size, null) 直接要，驱动零填充 —— 不用写任何顶点；
    //   · 索引表一次建好（0,1,2,2,3,0 重复），之后不再动；
    //   · 绘制范围 = 本帧 replaceBytes 给的顶点数，尾巴根本不会被画到。

    private int paddedVao = -1;
    private int paddedVbo = -1;
    private int paddedEbo = -1;
    private int paddedCapacity;
    private int paddedDrawn;
    /** 定容自检只打一次；首次真正 draw 之后的 glGetError 也只查一次。 */
    private boolean paddedLogged;
    private boolean paddedDrewOnce;

    /** 每个四边形拆两个三角形的索引模式（和 VertexFormat.Mode.QUADS 的拆法一致）。 */
    private static final int[] QUAD_INDEX = {0, 1, 2, 2, 3, 0};

    @Override
    public void initPadded(int vertexCount) {
        if (vertexCount <= 0) return;
        if (paddedVao > 0 && vertexCount <= paddedCapacity) {
            // 容量够就复用：换源重建不再重付一次几十 MB 的分配与索引生成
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
            // 新分配的存储由 GL 保证全零：顶点全在原点 = 四点重合 = 零面积，画不出片元
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) vertexCount * 16L, GL15.GL_DYNAMIC_DRAW);
            // 属性布点交给原版自己（索引号 = VertexFormat 里的元素顺序，和 upload 时一致）
            DefaultVertexFormat.POSITION_COLOR.setupBufferState();
            GlStateManager._glBindBuffer(GL15.GL_ARRAY_BUFFER, prevArray);
            GlStateManager._glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ebo);
            buildQuadIndices(vertexCount / 4);
            GlStateManager._glBindVertexArray(0);
            // 我们在外面动过 VAO/ARRAY_BUFFER/属性数组：必须让原版「当前属性已布好」的缓存失效，
            // 否则下一帧 GUI 批按旧假设去布点，会撞在 VAO 0 上 —— 实机那条
            // GL_INVALID_OPERATION "Array object is not active." 就是它（2026-11-28 23:01）。
            // VertexBuffer.bind() 里第一句就是这句，同理。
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

    /**
     * 一次性自检：自建 VAO 的属性布点是这条路上唯一没法靠编译确认的环节，
     * 布错了画面就是整片空白/全黑。这里把 GL 实际记住的值读回来打一行，
     * 期望「绑定 = 自己的 VAO，属性 0 是 3×FLOAT/stride 16，属性 1 是 4×UBYTE/stride 16」。
     */
    private void logPaddedSelfCheck() {
        if (paddedLogged) return;
        paddedLogged = true;
        try {
            GlStateManager._glBindVertexArray(paddedVao);
            int bound = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            java.nio.IntBuffer probe = org.lwjgl.BufferUtils.createIntBuffer(1);
            StringBuilder attrs = new StringBuilder();
            for (int i = 0; i < 2; i++) {
                probe.clear();
                GL20.glGetVertexAttribiv(i, GL20.GL_VERTEX_ATTRIB_ARRAY_ENABLED, probe);
                int enabled = probe.get(0);
                probe.clear();
                GL20.glGetVertexAttribiv(i, GL20.GL_VERTEX_ATTRIB_ARRAY_STRIDE, probe);
                int stride = probe.get(0);
                probe.clear();
                GL20.glGetVertexAttribiv(i, GL20.GL_VERTEX_ATTRIB_ARRAY_SIZE, probe);
                int size = probe.get(0);
                if (i > 0) attrs.append("，");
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

    /** 建索引表：每 4 个顶点 6 个索引，全局只做一次（换源扩容时才重建）。 */
    private void buildQuadIndices(int quads) {
        if (quads <= 0) {
            GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, 0L, GL15.GL_STATIC_DRAW);
            return;
        }
        int total = quads * 6;
        java.nio.IntBuffer idx = org.lwjgl.BufferUtils.createIntBuffer(total);
        // 分块写，避免为了 860 万索引再开一个几十 MB 的 int[]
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
            // 调用方的「最坏顶点数」估少了：宁可这一帧不画（不越界写入），也不再永久关掉烘焙
            YardSiteLog.warn("落成定容缓冲容量不足（要 " + byteLen / 16 + " 顶点 / 容量 "
                    + paddedCapacity + "），这一帧跳过上传");
            return;
        }
        int prev = org.lwjgl.opengl.GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        try {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, paddedVbo);
            // 回到 glBufferSubData：glBufferData(带数据) 每帧都要新分配 20~40 MB 存储，
            // 实机样本出现过 38 ms（subData 同尺寸只要 3 ms）。要真去掉这笔上传，
            // 只能把投影搬到 GPU（顶点换世界坐标、只传一次），不是靠换上传函数。
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, packed);
        } finally {
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prev);
        }
        paddedDrawn = byteLen / 16;
        vertices = paddedDrawn;
    }

    @Override
    public boolean paddedReady() {
        // 只判「缓冲立起来了」，**不能**要求 paddedDrawn > 0：那是 replaceBytes 才赋的值，
        // 而 replaceBytes 在 drawBaked 的 !paddedReady() 早退之后才调用 —— 要求它就成了死锁，
        // 22:57 那一版实机整场「上传 0 / 路径 CPU逐柱」就是这条（2026-11-28 23:01 日志）。
        // 首帧画空由 drawPadded 自己的 indices <= 0 早退挡着。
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
        // 必须用 drawWithShader：VertexBuffer.draw() 里只有 drawElements，
        // 既不 apply shader 也不设 ModelViewMat/ProjMat —— 直接调就是用上一次的 shader
        // 去画 POSITION_COLOR 顶点，画出来是黑的（2026-11-26 实机：静止帧整片黑）。
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        // alpha < 1 = 补边块淡入（见 SiteVbo#draw(Matrix4f, float)）
        RenderSystem.setShaderColor(1.0F, 1.0F, 1.0F, alpha);
        // 这些本来由 RenderType.gui() 的 setup 负责，自己画就得自己设
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(515); // GL_LEQUAL，和 RenderType.gui() 一致
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        buffer.bind();
        buffer.drawWithShader(modelView != null ? modelView : RenderSystem.getModelViewMatrix(),
                RenderSystem.getProjectionMatrix(), RenderSystem.getShader());
        VertexBuffer.unbind();
    }

    /**
     * 定容缓冲的绘制：只画 {@link #replaceBytes} 最近给的那一段。
     *
     * <p>{@code VertexBuffer.drawWithShader} 里替我们做的那几件默认 uniform 的事
     * （ModelViewMat / ProjMat / ColorModulator）这里手动补上；雾参数不碰 —— 同一帧里
     * 紧挨着的 {@code g.flush()} 刚用同一个 shader 画过 GUI 批，值就是对的。
     */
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
            com.mojang.blaze3d.shaders.Uniform u = shader.getUniform("ModelViewMat");
            if (u != null) u.set(modelView != null ? modelView : RenderSystem.getModelViewMatrix());
            u = shader.getUniform("ProjMat");
            if (u != null) u.set(RenderSystem.getProjectionMatrix());
            u = shader.getUniform("ColorModulator");
            if (u != null) u.set(RenderSystem.getShaderColor());
            shader.apply();
        }
        GlStateManager._glBindVertexArray(paddedVao);
        GL11.glDrawElements(GL11.GL_TRIANGLES, indices, GL11.GL_UNSIGNED_INT, 0L);
        GlStateManager._glBindVertexArray(0);
        // 绑过自己的 VAO，同样要让原版的属性缓存失效（见 initPadded 的注释）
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
            // 退化：几何照常画（顶点里是满 alpha/满高度），只是没 GPU 动画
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
