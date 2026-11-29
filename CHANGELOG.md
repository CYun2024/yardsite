# 更新记录 / Changelog

> 按版本倒序记录。更早的版本见 GitHub Releases。

## 0.3.0 · 2026-11-29 — 相对 0.2.3

本次更新涉及选区沙盘、地物与村庄、落成动画。0.2.4–0.2.8 为未发布的内部迭代，内容已并入本版本。

### 选区沙盘

- 大沙盘改为可拖动的圆形窗口：右键拖动移动中心，滚轮缩放。采样按需进行，不设范围边界。
- 大沙盘与区块精读共用窗口与采样逻辑；切换时位置和尺度连续，精读拖动时只补采新进入窗口的区域。
- 大沙盘放大后自动进入区块精读，缩回后返回；切换时按屏幕像素匹配缩放与中心，并提前采样精读中心。
- 地形按块增量加载，新区域整块淡入；显形方式支持整块和逐柱两种，默认整块。
- 遮挡改用 GPU 深度测试；旋转和缩放时，柱子、地物、村庄的前后关系保持稳定。
- 柱体与地物使用西北方向主光加相机补光，旋转时侧壁不会变黑；地物模型随地图尺度调整大小。
- 水面和海岸按群系分色，海床按浅滩、暖海、深海区分；水面不再出现闪烁和黑灰纹路。

### 地物与村庄

- 新增地物：树、巨型蘑菇、珊瑚、海草、草花、仙人掌、枯枝、石块、雪堆、冰刺、睡莲、浮冰等。树、蘑菇、珊瑚使用原版结构 NBT 建模，树叶按群系染色。
- 贫瘠群系（沙地、石地、火山等）不生成草花，只保留石块和枯枝。
- 温水海洋的珊瑚位于水面以下，与海草共同构成水下景观；雪原仅生成雪堆、雪杉和冰刺。
- 新增村庄模型：使用原版房型，按平原、沙漠、稀树草原、针叶林、雪原区分。房屋按真实面片绘制，可显示楼梯、栅栏和玻璃边。视野内的村庄全部显示。
- 选区地图只显示村庄，不显示要塞、地牢等其他结构标记。

### 落成动画

- 落成动画的地形颜色、光照、地物和村庄与选区沙盘、区块精读一致；飞行阶段地物随镜头缩放至真实比例。
- 投影在 GPU 中完成：世界坐标几何只上传一次，飞行阶段每帧只更新变换矩阵。大面积结构下帧率更稳定。
- 落成结束后重新计算整块区域的光照，避免角落出现死黑。

配置文件与上一版兼容，可直接沿用。

---

## 0.2.3 · 2026-11-18 — 相对 0.2.2

**修复**

- 1.20.1：装 Terralith 这类数据包地形 mod 时，选区图和沙盘显示它的群系与地形（之前只画原版）。
- 沙盘出图更快。

配置文件与 0.2.2 兼容，可直接沿用。

**Fixed**

- 1.20.1: the site map now shows biomes and terrain from data-pack worldgen mods such as Terralith (vanilla only before).
- Faster site map.

Configuration is compatible with 0.2.2 and can be reused unchanged.

---

## 0.2.2 · 2026-11-18 — 相对 0.2.1

**修复**

- `.litematic` 投影读取：调色板超过 32 种方块时方块数据错位，预览里的方块和实际落成的方块都会放错。
- 落成动画阶段的方块外观：楼梯内外拐角、花草的十字形状现在与方块一致；mod 方块优先按方块自身形状显示，形状不可用时退回烘焙模型。
- 已知限制见 README 的「落成动画」一节。

配置文件与 0.2.1 兼容，可直接沿用。

**Fixed**

- `.litematic` blueprints: with more than 32 palette entries the block data was misaligned, so blocks were placed incorrectly in the preview and in the final structure.
- Block appearance in the reveal animation: stair corners and plant crosses now match the block; modded blocks use their own shape where available and fall back to the baked model otherwise.
- Known limitations are listed under "Reveal animation" in the README.

Configuration is compatible with 0.2.1 and can be reused unchanged.

---

## 0.2.1 · 2026-11-18 — 相对 0.2.0

### 中文

**下载文件名变了**

| 0.2.0 | 0.2.1 |
|---|---|
| `yardsite-0.2.0.jar` | `yardsite-0.2.1+1.21.1-neoforge.jar` |
| `yardsite-0.2.0+1.20.1-forge.jar` | `yardsite-0.2.1+1.20.1-forge.jar` |

两个 jar 现在统一成 `yardsite-<版本>+<MC版本>-<加载器>.jar`。之前 1.21.1 那个叫
`yardsite-0.2.0.jar`，名字里既没写 MC 版本也没写加载器，全靠记；版本一多就一定拿错。

**移除 Sodium 支持**

装与不装实测看不出差别，所以删掉了那组「按区块列过滤真实 section」的 mixin 和它的编译期依赖，
落成动画改走单一路径（区块数据到货 + 网格编译余量）。**不装 Sodium 效果完全一样，装了也不会冲突。**
顺带把落机前的门口门槛改回原版 `LevelRenderer#isSectionCompiled` —— Sodium 在的时候这个接口永远报
未编译，当初就是为了绕开它才另起一套判据。

**游戏里显示的版本和文件名现在一致**

两个 `mods.toml` 里原本写死 `0.2.0`，和真正的构建版本是两处独立维护，升级时很容易只改一处。
现在版本号只在 `versions.properties` 一处，构建时注入到 `mods.toml`，注入失败会直接构建失败。

**（对贡献者）仓库结构变了**

`common/` 放加载器与版本无关的共享核心，每个「MC 版本 × 加载器」一个外壳目录
（`neoforge-1.21.1/`、`forge-1.20.1/`），各自是独立构建：`./gradlew -p neoforge-1.21.1 build`。
以后加 Fabric 或 1.21.11 只需新建一个外壳，不用复制核心代码。使用者无感。

**文档**

README 中英各加了「版本与下载」表（哪个 jar 对应哪个 MC / 加载器 / JDK）；
Sodium 从「可选前置」改为「不需要」；新增本文件。

**功能上相对 0.2.0 没有改动**：选区、采样、落成动画、结构模式、配置项都没动，
1.20.1 与 1.21.1 均在干净实例上复测通过。

---

### English

**The download file names changed**

| 0.2.0 | 0.2.1 |
|---|---|
| `yardsite-0.2.0.jar` | `yardsite-0.2.1+1.21.1-neoforge.jar` |
| `yardsite-0.2.0+1.20.1-forge.jar` | `yardsite-0.2.1+1.20.1-forge.jar` |

Both jars now follow `yardsite-<version>+<mc>-<loader>.jar`. The 1.21.1 build used to be plain
`yardsite-0.2.0.jar` — no MC version, no loader in the name, only memory to tell them apart.

**Sodium support removed**

With and without it there was no perceptible difference, so the chunk-column culling mixins and their
compile-time dependency are gone; the reveal animation now uses a single path (chunk data arrived +
mesh compile allowance). **Not installing Sodium behaves exactly the same, and installing it does not
conflict.** The pre-landing gate also went back to vanilla `LevelRenderer#isSectionCompiled` — with
Sodium present that API always reported "not compiled", which is why the workaround existed at all.

**In-game version and file name now agree**

Both `mods.toml` files hardcoded `0.2.0`, maintained separately from the actual build version — easy to
bump only one. The version now lives solely in `versions.properties` and is injected into `mods.toml`
at build time; a failed injection fails the build.

**(For contributors) the repository layout changed**

`common/` holds the loader- and version-agnostic core; each "MC version × loader" pair gets a shell
directory (`neoforge-1.21.1/`, `forge-1.20.1/`), each an independent build:
`./gradlew -p neoforge-1.21.1 build`. Adding Fabric or 1.21.11 means adding a shell, not copying the
core. No user-visible effect.

**Docs**

Both READMEs gained a "Versions and downloads" table (which jar targets which MC / loader / JDK);
Sodium moved from "optional dependency" to "not required"; this file is new.

**No functional changes versus 0.2.0**: site picking, sampling, the reveal animation, structure mode
and all config keys are untouched. Both 1.20.1 and 1.21.1 were re-tested on clean instances.

---

## 0.2.0 · 2026-11-17

**新增**

- **Minecraft 1.20.1 + Forge 47.x 支持**。同一套选区、区块精读、落成动画与结构模式，
  现在覆盖 1.20.1 / 1.21.1 两条线。

**修复**（都在 1.20.1 上暴露，1.21.1 同样受益）

- **选区界面的沙盘整层不画**：1.20.1 的 `Screen` 不会自己调 `renderBackground`（1.20.2+ 才由框架调），
  屏幕里覆盖的那个方法成了死代码。改为在 `render` 里按帧补一次。
- **落成动画不推进、永远停在原地**：动画时钟正好写在 `renderBackground` 里，与上一条同因。
- **小窗口崩溃（`OutOfMemoryError`）**：窗口 854×480 + GUI 缩放 2 时，按宽度折行的一行放不下一个汉字，
  内层循环第一格就退出、起始位置不再前进，每帧往列表里塞空串直到堆爆。现在保证一行至少放一个字符。
- **界面文字显示成 `yardsite.xxx` 原始 key**：1.20.1 缺 `pack.mcmeta`，整个资源包被丢弃。已补上。

**Added**

- **Minecraft 1.20.1 + Forge 47.x support.** The same site picker, chunk-level fine view, reveal
  animation and structure mode now cover both 1.20.1 and 1.21.1.

**Fixed** (all surfaced on 1.20.1; 1.21.1 benefits from the same fixes)

- **The sandbox map was not drawn at all.** On 1.20.1 the vanilla `Screen` never calls
  `renderBackground` itself (framework-driven only from 1.20.2+), so the overridden method was dead
  code. It is now called once per frame from `render`.
- **The reveal animation never advanced.** Its clock lived inside `renderBackground` — same cause.
- **Crash with a small window (`OutOfMemoryError`).** At 854×480 with GUI scale 2 the word-wrap loop
  could not fit a single CJK glyph on a line and stopped advancing, appending an empty string every
  frame until the heap ran out. A line now always holds at least one character.
- **UI text showed raw `yardsite.xxx` keys on 1.20.1.** A missing `pack.mcmeta` made the whole
  resource pack get dropped. Added.
