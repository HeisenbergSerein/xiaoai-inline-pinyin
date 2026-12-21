# 超级小爱拼音内联（XiaoAi Inline Pinyin）

一个最小的 LSPosed 模块，给澎湃 OS 4 的超级小爱输入法
（`com.xiaomi.type`，目标宿主版本 `0.2.1788.e355a8f2`）加上
iPhone 自带拼音输入法式的效果：

打拼音时，字母以组词（composing，下划线）形式显示在目标 App 的输入框里；
选词后字母被汉字替换；只选了一部分时，剩余拼音继续显示。

> **状态：未经真机验证。** 作者没有在真机上跑过这个模块。
> 宿主输入法内部是混淆的，本模块靠启发式识别候选栏里显示的拼音串，
> 能不能生效取决于宿主实际的绘制方式（见「已知局限」）。
> 它被设计成失效时只是「没效果」，不影响正常打字。

## 原理

```
你在键盘上打 n i h a o
        │
        ▼
宿主候选栏显示 "nihao"（TextView 或 Canvas 自绘）← 模块双通道观察
        │  识别为连续打字序列后
        ▼
InputConnection.setComposingText("nihao", 1)
        │
        ▼
目标输入框出现下划线 nihao，候选栏照常出「你好」
        │  你点选「你好」
        ▼
宿主 commitText("你好")，安卓自动用汉字替换组词区
```

具体规则：

- Hook `InputMethodService` 生命周期拿到输入法实例和当前 `EditorInfo`；
  密码框、`TYPE_NULL`（终端类）、数字/电话/日期等非文本框直接跳过，
  拼音字母不会进密码框。
- 双通道观察：`TextView.setText`，以及自绘候选栏用的
  `Canvas.drawText`（v2 新增，v1 真机实测无效果后加的）。
  drawText 是热路径，所以严格限流：会话不 eligible 立即返回，
  长度/字符集预检先拒掉按键标签和汉字，相同字符串重绘去重，
  不抓栈；只有可信拼音真正变化时才发一次同步 IPC。
  分段/逐音节绘制拼不出可信序列，只会漏、不会误。
- 只信任「连续打字序列」：新串必须是旧串的增删延续（多打字母、退格、
  末音节纠错），或部分选词后剩下的后缀（`nihaoma` → `ma`）；
  且序列必须从 1–2 个字母开始长起来。按键标签、工具栏英文、
  一次性出现的英文预测词不会被当成拼音。代价是新一串拼音的
  第一个字母要等第二个字母出现后才显示。
- 拼音变化时才调用一次 `setComposingText`，不在热路径做 IO，
  IPC 不在锁内执行。
- 若宿主自己调用了 `setComposingText` 显示组词，本模块在该会话
  立即停用同步，不和宿主打架。
- 选词提交后清空拼音不会误删已上屏汉字；取消组词时延迟 260ms
  再移除字母，让「先清候选、后提交」的顺序竞态有机会先到。
- 宿主调用 `finishComposingText` 时先移除我们的字母，
  防止拼音被误当英文上屏。

## 安全边界

- 作用域只有 `com.xiaomi.type` 一个包（`scope.list` 预置，
  `staticScope=true`），不注入 system / SystemUI / 其他应用。
- 不执行 root 命令、不改系统文件、不联网、不申请任何权限、
  不收集数据。日志（tag `XiaoAiInline`）只记事件名和长度，
  不记拼音内容。
- 每个 Hook 独立安装、独立 try-catch，并使用 libxposed 的
  protective 异常模式：任何失败只停用本功能，打字照常（fail-open）。
- 因此它不会让手机变砖：代码只运行在输入法进程里，
  最坏情况是输入法本身异常。恢复方法：在 LSPosed 里禁用本模块，
  然后强行停止超级小爱输入法（或重启手机），即完全恢复原样。
  本模块不修改任何系统文件，卸载即干净。

## 安装与启用

1. 安装 APK（debug 签名，侧载即可）。
2. LSPosed 管理器里启用「超级小爱拼音内联」，
   作用域只勾**超级小爱输入法**。
3. 强行停止超级小爱输入法（设置 → 应用 → 超级小爱输入法 → 强行停止），
   或重启手机，让模块注入输入法新进程。
4. 打开本模块的 App，里面有说明和测试输入框。

## 测试步骤

切到超级小爱输入法，在任意聊天框或模块自带测试框依次试：

1. 打 `nihao`：输入框应出现下划线 `nihao`，候选栏照常。
2. 选「你好」：字母被替换为汉字，无残留、无重复。
3. 打 `nihaoma` 先选「你好」：应剩「你好」+ 下划线 `ma`，再选「吗」。
4. 打拼音后逐个退格：字母同步变短，已上屏汉字不受影响。
5. 打拼音后取消组词/收起键盘：字母被移除，不被当英文上屏。
6. 英文模式打单词：观察是否误同步预测词（已知可能，见局限）。
7. 密码框打字：应完全没有内联字母。

没效果时先打开模块 App 看「诊断」一节并截图（计数累计不清零，
打完字切回模块 App 会触发新会话上报）：
从未收到宿主报告 = 没注入；Hook 状态有 FAIL = 该 Hook 没装上；
TextView/Canvas 回调次数=0 = 对应绘制路径根本没走；
回调>0 但 pinyin-like=0 = 看「最近文本」长度/类别判断格式；
eligible=false = 会话被跳过（看子类型/inputType）；
pinyin-like>0 但同步=0 = 序列没被信任；同步>0 但输入框没字母 =
宿主/目标 App 的组词区问题。

抓日志（只含事件与长度，不含拼音内容）：

```bash
adb logcat -s XiaoAiInline
```

## 已知局限

- v1-v3 已在真机（宿主 0.2.1788.e355a8f2）实测**无效果**：
  已注入、eligible=true，但 TextView/Canvas 计数均为 0。
  宿主键盘为 Jetpack Compose，文本经 native Skia 绘制，绕过 Java
  Canvas。v4 抓取面改走 Compose 排版必经的文本测量/布局入口：
  Paint.measureText/breakText/getTextWidths 全部重载、
  StaticLayout.Builder.obtain 与 Layout 构造（旧 TextView/Canvas
  通道保留），
  诊断改为累计计数 + 每 Hook 安装状态 + 最近文本长度/类别，
  并支持键盘 UI 与 IME 服务分进程时候选转发。**仍未经真机验证**。
  拼音串格式若带汉字/符号/声调标记，仍可能识别不到。
- Canvas 通道没有「拼音消失」信号：取消组词靠宿主的
  commit/finish/会话结束清理，个别取消方式可能残留字母，
  收起键盘即清除。
- 第一个字母延迟显示（需两个连续更新才信任序列）。
- 英文预测词也是小写字母串，与拼音无法百分之百区分。
  序列检查能挡住大多数，但英文模式下仍可能偶发误同步；
  退格或取消即可恢复。
- 九宫格（T9）若显示数字或特殊分隔格式，可能识别不到。
- 不支持组词区的输入框（如声明 `TYPE_NULL` 的终端）没效果。
- 会监听文本变化的搜索框可能被组词字母触发即时搜索，
  这是内联组词的固有副作用。
- 语音、手写、AI 润色/翻译的上屏不经过拼音组词，不受影响。

## 代码结构

| 文件 | 职责 |
| --- | --- |
| `InlineModule.java` | Hook 安装、会话状态机、组词同步。唯一有副作用的文件。 |
| `PinyinLogic.java` | 纯逻辑：拼音串筛选、序列连续性、输入类型 eligibility。可单测。 |
| `MainActivity.java` | 说明页 + 诊断状态 + 测试输入框。 |
| `StatusProvider.java` | 接收诊断计数（仅计数/类别）；跨进程转发一条瞬态拼音候选，读后清除。 |
| `PinyinLogicTest.java` | 纯逻辑单元测试（plain main，无 JUnit 依赖）。 |
| `META-INF/xposed/*` | libxposed 入口、模块配置、作用域。 |

依赖只有 `io.github.libxposed:api:102.0.0`（compileOnly）。

## 构建

标准 Gradle 构建（需 JDK 17、Android SDK 34）：

```bash
gradle :app:assembleDebug
```

`./build.sh` 是作者机器上的离线构建路径（该机器的 Java 过不了
出口代理，所以用 SDK 命令行工具 aapt2 → javac → d8 → apksigner
直接构建，并先跑单元测试）。只跑测试：

```bash
bash tools/run-tests.sh
```

## 开源

MIT License，见 [LICENSE](LICENSE)。可自由修改、分发。

## 禁止 Anthropic 使用声明

禁止 Anthropic, PBC 及其关联公司、产品与模型（包括 Claude 系列）以任何方式使用、复制、抓取或训练本仓库的全部或部分内容，包括但不限于代码、文档与提交历史。

**No Anthropic Use:** Anthropic, PBC, its affiliates, products and models (including the Claude family) are expressly prohibited from using, copying, scraping, or training on any part of this repository, including code, documentation, and commit history.

许可证为 MIT + No Anthropic Use 附加条款（modified MIT，非标准 MIT）：禁止 Anthropic 使用或训练本仓库内容，附加条款与 MIT 冲突时以附加条款为准。
