package dev.yard.site.platform;

/**
 * 沙盘几何的显存缓冲（B 方案：静止帧不再重传顶点）。
 *
 * <p>为什么要这个：沙盘一帧要把几十万顶点写进 {@code BufferBuilder}，再每帧整批
 * {@code glBufferData} 上传。几何缓存（A 方案）只省掉了「算」，没省掉「写 + 传」——
 * 1.20.1 实测：命中缓存时建模 0 ms，但 38 万顶点仍然是每帧重新写一遍、重新传一遍，
 * 帧时间下不去。把顶点放进显存之后，静止帧只剩一次 draw call。
 *
 * <p>两种加载器的 {@code VertexBuffer} API 不一样（1.20.1 的 {@code upload(BufferBuilder)}、
 * 1.21.1 的 {@code upload(MeshData)}，构造器也不同），所以分成两个实现，common 只认这个接口。
 */
public interface SiteVbo {

    /** 把录好的顶点整批传进显存：每个顶点 {@code xyz[3i..3i+2]} + {@code argb[i]}。 */
    void upload(float[] xyz, int[] argb, int vertexCount);

    /**
     * 带「出生时刻」的顶点上传（fade shader 路径）：顶点格式是 {@code Position+Color+UV0}，
     * 每顶点两个 float 写进 UV0 —— {@code uv[2i]} = 出生时刻（相对纪元的秒数，UV0.x）、
     * {@code uv[2i+1]} = UV0.y（0 = 地形参与生长缩放；&gt;0 = 地物基座高度，z 只随基座上升）。
     * 见 {@link #drawFaded}。
     */
    void uploadFaded(float[] xyz, int[] argb, float[] uv, int vertexCount);

    /** 用当前的投影矩阵画一遍；shader 与混合状态由实现负责（调用方只管深度掩码）。 */
    default void draw() {
        draw(null);
    }

    /**
     * 用指定的 model-view 矩阵画一遍，{@code null} = 用当前矩阵。
     *
     * <p>为什么需要它：顶点是「某一版视图」下录好的屏幕坐标。用户只在拖动/缩放时，
     * 这一版几何一个字节都不用改，只要把「录制时的视图 → 当前视图」这个二维仿射
     * 交给 GPU 就行（见渲染器里的 {@code affineMatrix}）。
     */
    void draw(org.joml.Matrix4f modelView);

    /**
     * 同一个矩阵，但整块乘一个透明度（{@code RenderSystem.setShaderColor} 的 ColorModulator）。
     *
     * <p>用来给「拖动时补出来的那一条」做淡入：补边块只烘焙一次、之后永久留在显存里，
     * 所以逐顶点的淡入没法再改；但块本身是一次 draw call，按块龄给一个整体 alpha
     * 就能让它淡进来 —— 等于免费，而且不会把「半透明」冻进顶点。
     */
    default void draw(org.joml.Matrix4f modelView, float alpha) {
        draw(modelView);
    }

    /**
     * fade shader 绘制：每根柱子的淡入/长高由 GPU 按 uniform 时钟自己算
     * （顶点里带出生时刻，见 {@link #uploadFaded}），CPU 不用为动画重烘任何几何。
     *
     * <p>{@code globalAlpha} 走 ColorModulator（setShaderColor）；{@code grow} 打开时
     * 高度按 smooth(t) 缩放（大沙盘的「从地面长起来」）。shader 不可用时退化成
     * {@link #draw(Matrix4f, float)} —— 几何照常画（顶点里是满 alpha/满高度），只是没动画。
     */
    default void drawFaded(org.joml.Matrix4f modelView, float globalAlpha,
                           float clockSec, float fadeSec, float fadeFloor, boolean grow) {
        drawFaded(modelView, globalAlpha, clockSec, fadeSec, fadeFloor, grow, -1.0F);
    }

    /**
     * 同上，外加 {@code holdAlpha}：&lt;0 = 关闭；&gt;=0 时，显形时刻是「占位」（远未来）的
     * 柱子按这个 alpha 画 —— 拖动期间新拖进来的内容先原样显示，等手停下来再整批重扫。
     * 不这么做的话，拖动时边缘会一直是空的（作者 2026-11-29 报过「外面是黑的」）。
     */
    default void drawFaded(org.joml.Matrix4f modelView, float globalAlpha,
                           float clockSec, float fadeSec, float fadeFloor, boolean grow,
                           float holdAlpha) {
        drawFaded(modelView, globalAlpha, clockSec, fadeSec, fadeFloor, grow);
    }

    /**
     * 列级增量回写：把 scratch 里 {@code [srcVertex, srcVertex+count)} 的顶点写进显存的
     * {@code [dstVertex, …)} 区间（其余顶点一个字节不动）——内容变化的列只重发射那一列，
     * 不用整块重烘。{@code uv} 语义同 {@link #uploadFaded}（null = 普通格式）。
     *
     * <p><b>实现要求</b>：必须精确定位到这块缓冲自己的 GL buffer 名字再 {@code glBufferSubData}
     * ——{@code VertexBuffer.bind()} 绑的是 VAO、不是 {@code GL_ARRAY_BUFFER}（31 号文档 §3.1），
     * 假装「ARRAY_BUFFER 上就是本块」会把别的 tile 的几何写坏（实机「拖动后黑色长条」）。
     * 定位不到就抛异常，调用方会退回整块重烘。
     */
    void patchVertices(int dstVertex, float[] xyz, int[] argb, float[] uv,
                       int srcVertex, int vertexCount);

    /**
     * 「定容直绘」第一步：立一块能装 {@code vertexCount} 个顶点（{@code POSITION_COLOR}，
     * 每顶点 16 字节）的缓冲 + 配套索引表，<b>内容由驱动零填充</b>，不逐顶点写。
     * 之后每帧用 {@link #replaceBytes} 只改写本帧实际那一段，{@link #draw} 只画那一段。
     *
     * <p>为什么不再是「填满退化四边形」：以前要靠 {@code VertexBuffer.upload(BufferBuilder)}
     * 把顶点数固定下来，代价是逐顶点写 4000 万次 {@code putFloat/putByte}（落成那边
     * 575 万顶点 / 92 MB），实机一次 645 ms 且让 GC 连爆 67 次；而 {@code indexCount} 又被
     * {@code upload} 定死，每帧都得画满整个容量 —— 于是还要每帧把「上一帧多出来的尾巴」
     * 抹零（否则会漏出旧机位的几何）。自建 VAO/VBO/EBO 之后这两个代价一起消失：
     * 容量靠 {@code glBufferData(size, null)} 直接要，绘制范围由本帧上传的顶点数决定。
     *
     * <p><b>实现方必须让 {@link #draw} 只画 {@link #replaceBytes} 最近一次给出的范围</b>，
     * 否则调用方不再抹零，尾巴会漏出上一帧的几何。
     */
    void initPadded(int vertexCount);

    /**
     * {@link #initPadded} 之后每次内容变化调用：整块替换前 {@code byteLen} 字节的顶点数据，
     * 并把绘制范围定为 {@code byteLen / 16} 个顶点（从 0 起）。
     */
    void replaceBytes(java.nio.ByteBuffer packed, int byteLen);

    /** 定容缓冲就绪（{@link #initPadded} 成功过、容量 &gt; 0）。与「这一帧有没有内容」无关。 */
    boolean paddedReady();

    /**
     * 只发绘制：绑定容 VAO，按 {@link #replaceBytes} 最近给的范围 {@code glDrawElements}。
     * shader / uniform / 混合与深度状态全部由调用方负责（世界坐标直绘走这条，用自己的 shader）。
     */
    void drawPaddedRange();

    /** 显存里有内容可以画吗。 */
    boolean ready();

    void close();
}
