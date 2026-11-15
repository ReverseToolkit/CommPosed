# CommPosed ZIP 模块设计草案

状态：主体实现已落地，设计中的类型名可按职责对应。实际入口、构建和未完成的真机验收见 [实现与验证](zip-modules-implementation.md)。

接口、任务状态、数据库迁移和实现风格的进一步约束见 [ZIP 模块接口与生命周期细化](zip-modules-protocol.md)。持久数据与实施验收以 [模块数据存储](module-storage-design.md) 为准。

已确定的需求：ZIP 包含 DEX、模块元信息和普通文件资源；保留现代 libxposed APK 模块兼容；ZIP 不带独立 Activity。框架整体移除旧版 legacy Xposed 支持，APK 和 ZIP 都只加载现代 libxposed 模块。ZIP 由 CommPosed 安装，不交给 Android PackageInstaller。普通资源由框架统一管理，资源接口不向模块交付 FD，也不要求模块负责 ZIP/JarFile 的生命周期。

## 1. 总体结构

保留现有 Hook API 和注入链，在模块来源处增加 ZIP，最终统一为同一种运行时描述：

```text
已安装 APK → ApkModuleSource ─┐
                           ├→ ModuleDescriptor → DEX SharedMemory → ClassLoader → 模块入口
导入的 ZIP → ZipModuleStore ─┘
                                  ↑
                     ModuleDatabase：启用、作用域、当前版本

ZIP 普通资源 → ResourceStore → 绑定模块与 revision 的资源服务 → ModuleResources
```

图中的来源名称表示职责划分，不要求新增 Source 接口层。实现优先在现有 ConfigCache / FileSystem 边界区分 APK、ZIP：APK 继续通过 PackageManager 取得路径、ApplicationInfo 和安装用户；ZIP 根据自己的安装登记取得代码、元信息和版本路径，不查询同名 Android 应用来判断模块是否存在。

CommPlant、Hook 回调和应用生命周期分发不需要因包格式变化而重写。

## 2. 包格式 v1

```text
example-module.zip
├── module.prop                         # 必需：模块身份和加载策略的唯一元信息来源
├── classes.dex                         # 必需
├── classes2.dex                        # 可选，按连续编号加载
├── META-INF/xposed/
│   ├── java_init.list                  # libxposed 模块必需
│   ├── scope.list                      # 可选：推荐作用域
│   └── native_init.list                # 可选：需要 native_init 的库
├── assets/
│   ├── icon.png                        # 可选：管理器图标
│   ├── rules.json
│   └── images/example.png
└── lib/arm64-v8a/libexample.so          # 可选：沿用现有 JNI 能力
```

示例 `module.prop`：

```properties
formatVersion=1
id=com.example.hook
name=Example Hook
version=1.0.0
versionCode=1
description=示例模块
author=Example
minApiVersion=101
targetApiVersion=102
staticScope=false
autoHotReload=false
exceptionMode=protective
icon=assets/icon.png
```

规则：

- 文件采用 UTF-8 的 Java Properties 语法，通过 Reader 读取。必需字段不能缺失；重复键、非法枚举和无法解析的必需数字应报错。未知的普通扩展字段允许保留。
- `formatVersion` 独立于 Xposed API 版本；未知包格式拒绝安装。
- `id` 是稳定模块标识，不表示已安装应用。v1 使用受限的点分标识符，例如 `com.example.hook`；禁止路径字符和框架保留标识 `lspd`。
- `name`、`version`、`versionCode`、`minApiVersion`、`targetApiVersion` 必需；`versionCode` 为正的 64 位整数。
- 只支持现代 libxposed，移除多 API 家族选择字段；minApiVersion 不大于 targetApiVersion，声明的最低版本不能高于框架能力。API 100 沿用框架现有的不支持结论，不因删除 legacy 额外取消现代 API 101 的支持。
- ZIP 必须有 META-INF/xposed/java_init.list；发现 `api=legacy`、assets/xposed_init 或 assets/native_init 时直接拒绝，不能回退加载，也不把旧入口文件当作普通资源。
- ZIP 根 module.prop 是唯一配置来源，拒绝同时提供冲突的 META-INF/xposed/module.prop。现代 APK 仍读取现有 META-INF/xposed/ 元信息；现代入口无效时也不回退到 legacy。
- 入口列表支持空行和 `#` 注释，Java 入口至少一个。`classes.dex` 必须存在，额外 DEX 连续编号，编号缺口报打包错误。
- `scope.list` 仍用 Android 包名，系统框架沿用现有 `system` 标识；这是目标身份，与模块 `id` 分开。
- `staticScope=true` 时必须提供非空 scope.list。新格式安装时直接拒绝错误声明；APK 保留现有容错行为。
- 不要求、不消费 AndroidManifest.xml、resources.arsc 和 Android res 目录。普通文件可置于 assets 下，或以 Java 资源形式置于包内其他路径。

不支持安装脚本和启动脚本。ZIP 的行为由模块入口代码定义。

## 3. 模块身份与统一模型

建议内部逐步采用如下概念：

```text
ModuleDescriptor
  moduleId
  sourceType: APK | ZIP
  name / description / versionName / versionCode
  artifactPath                 # 守护进程内部的不可变容器路径；ZIP 加载无需向模块交付此路径
  revision                     # ZIP 为原始包的 SHA-256
  apiOptions / entryLists / declaredScope
  installedUsers               # 仅 APK 有此含义
  applicationInfo              # APK 为真实信息；ZIP 只提供兼容描述
```

v1 同一 `moduleId` 只允许一个来源占用，避免现有偏好、作用域、Hook 所有权和热重载逻辑都需要引入复合身份。ZIP 的 id 与已经登记的 APK 模块标识冲突时拒绝普通安装；不静默覆盖、不自动迁移。不同来源的迁移以后作为单独操作设计。

不能仅凭后缀区分来源，也不能借用一个同名已安装应用的 UID。APK 里出现 ZIP 的 id 不会使该 APK 自动获得 ZIP 的管理权限。

ZIP 不分配 Android UID。注入侧描述可将 appId 设为无身份哨兵值，但所有按 UID 匹配模块、投递 ContentProvider Binder 和模块应用认证的路径，必须先检查 `sourceType == APK`。不能只依赖哨兵值碰巧匹配不到。

## 4. 数据库与存储

采用新的数据库文件族，一次性一致性导入现有数据，保留模块主键以及 scope/configs 的外键关系。原因是当前旧框架的 onDowngrade 会清空未知高版本数据库，不能直接升级原文件后再让旧框架打开。具体迁移步骤见细化文档。

- modules 增加显式 `source_type`，迁移时现有行默认为 APK；旧 legacy 模块的配置可保留，但必须禁用并标明不支持，不能进入加载缓存。
- modules 增加 ZIP 当前 revision；现有物理列 `module_pkg_name` 暂作为 moduleId 使用，`apk_path` 暂作为通用 artifactPath 使用，Kotlin 层统一新命名。
- 增加 ZIP 版本登记，保存 revision、归一化元信息、版本文件路径、安装时间及回收所需的生命周期信息。版本元信息在安装时落库，不要求每次打开模块列表重新扫描整个包。
- 作用域仍按 `(module, targetPackage, userId)` 存储；偏好仍按 `(moduleId, userId, group, key)` 存储。

ZIP 原包与普通资源由守护进程私有保存。DEX 通过 SharedMemory 交付，普通资源通过资源服务读取，因此应用进程不需要打开 ZIP 路径。只有必须由链接器映射的 JNI 库需要放到应用可访问的位置，可复用 `ConfigCache` 已维护的 misc 根目录：

```text
/data/adb/lspd/
  config/modules_config.db                 # 旧框架保留的配置快照
  config/modules_config_v2.db              # 新文件族，首次导入后使用
  staging/<install-id>/...                  # 守护进程私有的未完成导入
  module-archives/<moduleId>/<sha256>/
    module.zip                              # 不可变的原始容器
    resources.index                         # 安装时生成，记录逻辑路径、长度和内容摘要
    resources/<blob-id>                      # 普通资源的未压缩、只读数据

/data/misc/<框架持久 misc-id>/
  module-libs/<moduleId>/<sha256>/<abi>/*.so  # 按需提取的本地库

模块可变偏好和远程文件：继续沿用现有的按模块、按用户的数据存储。
```

正式版本目录只允许守护进程修改。ZIP 和资源数据不需要开放给应用读取；原始资源路径也不由资源 API 返回。本地库目录可遍历但无需允许应用列出，沿用 comm_data 标签并验证普通应用、隔离进程和 system_server 的映射权限。不能为解决路径访问而开放整个 `/data/adb`。

资源索引和数据必须在版本发布前准备完整，逻辑资源路径不能直接当作目标文件系统路径。原 ZIP 保留用于内容验证和后续导出；运行时不反复打开它读取普通资源，也不把全部资源常驻内存。

资源随代码版本固定；持久偏好不放进版本目录。升级、回滚不覆盖模块数据。

## 5. 安装、更新与卸载

建议导入流程：

1. 管理器通过文档选择器取得 ZIP，打开文件描述符后传给守护进程；不要求守护进程访问管理器的 URI，也不接受任意目标写入路径。
2. 守护进程创建安装任务，复制到私有 staging；同步计算 SHA-256，按实际读取字节执行容量限制。
3. 校验完整包结构、元信息、入口列表、DEX 头和声明大小、重复路径、资源路径及 API 兼容性。安装时不加载模块类、不执行模块代码。
4. 生成普通资源索引，将普通资源解压到不可变资源数据区；为需要的 ABI 准备本地库。在各自最终文件系统内的临时目录写入数据，设置权限与标签，刷盘后重命名为 revision 目录。所有产物完成后才能切换数据库。
5. 用数据库事务登记版本并切换当前 revision。新模块初始禁用、不自动申请或应用推荐作用域；更新保留启用状态、配置和合法作用域。
6. 数据库提交成功后发布模块变更、请求缓存重建。失败回收临时产物，旧版本继续可用。

staging 和正式目录可能不在同一文件系统，因此不能假设两者之间 rename 必定原子。最终发布的 rename 必须发生在正式根目录内；先准备文件再提交数据库，允许崩溃留下可回收的未引用文件，不允许已提交记录指向尚未准备好的文件。

同一模块的安装、卸载和版本切换必须串行。安装操作不能在一个 Binder 线程内持锁等待用户确认或整段大文件上传；采用任务 ID、进度和最终结果，输入 FD 的所有权与关闭责任写进 IPC 契约。

建议版本策略：同 revision 导入为幂等成功；更高 versionCode 作为更新；相同版本号但内容不同必须显式替换；降低版本走明确的回滚操作。商店发起安装时附带 expectedModuleId，由守护进程检查包内 id，避免下载项与实际安装模块不一致。

ZIP v1 的来源可信度由用户选择文件或仓库渠道决定，不沿用不存在的 APK 签名校验。SHA-256 用于内容标识和完整性比对，不是作者身份认证。不在首版发明自定义签名协议，也不提供无独立身份校验的静默在线更新。

卸载先停止后续进程加载，删除作用域和配置登记，触发缓存更新；旧进程已经安装的 Hook 不会因此自动消失。管理器必须说明目标进程重启后完全生效。

## 6. 旧版本与资源生命周期

资源服务必须绑定 `(moduleId, revision)`，不能在每次读取时转查模块的“当前版本”。否则旧代码可能在升级后读到新资源。代码代与资源代在创建 ClassLoader 时一同固定。

旧版本也不能在热重载成功或卸载后立即删除：运行中的模块可能延迟读取资源、加载 JNI 库，且部分进程可能拒绝热重载。

v1 建议保守回收：当前启动周期内被发布或退役的版本保留到下一次完整设备启动。用内核 boot_id 记录退役周期；守护进程重启和软重启不能当作完整设备重启。模块卸载后保留回收标记，不能让数据库级联删除把回收所需信息一起抹掉。

下一次完整启动时，删除不再激活、也不属于保留回滚范围的旧版本及未完成临时产物。后续若增加精确进程引用追踪，可以收紧保留时间；不能先依赖不完整的热重载回执推断资源已经无人使用。

## 7. 运行时与资源访问

DEX 继续由守护进程读取到只读 SharedMemory，复用 `CommPosedModuleClassLoader`、现代 libxposed 入口和 Hook 引擎，删除 legacy 入口与分发链。ZIP 的 ClassLoader 接收资源客户端，不再为普通资源保存一个 JarFile 或通过容器路径创建 JarURLConnection。

### 7.1 模块侧 API

新增独立的 CommPosed 资源扩展 SDK，作为 compileOnly 依赖，不改变上游 libxposed 的方法签名。以下名称和签名为提案：

```java
ModuleResources resources = CommPosedResources.forModule(Entry.class);
byte[] rules = resources.readBytes("assets/rules.json");

try (InputStream in = resources.openStream("assets/images/example.png")) {
    // 流是内存缓冲 + 按需分块读取，不持有模块可见的文件句柄
}
```

`forModule` 按已注册的模块 ClassLoader 绑定资源身份，不提供任意指定 moduleId / revision 的查询入口。每一代的资源客户端在实例化入口前由框架登记；注册表不能通过 value 强引用 ClassLoader，导致旧代无法回收。已返回的流可继续持有自己的旧代客户端。此注册用于正确路由，不构成同进程模块间的安全沙箱。

建议 API 包含 `stat(path)`、`readBytes(path)` 和 `openStream(path)`；首版只允许读取安装时登记的普通资源。代码、入口清单、元信息、本地库不作为普通资源导出。图标也通过同一资源服务取得字节，由管理器按尺寸上限解码。

`readBytes` 用于小资源，建议总量上限为 8 MiB，超出时明确提示使用流；返回调用方独立拥有的数组，不能直接暴露框架缓存中的可变数组。大资源无需一次读入内存。

### 7.2 无资源 FD 的分块协议

```text
ModuleResources（模块进程内的框架对象）
    ↓ 绑定身份的 IModuleResourceService
ResourceStore（守护进程）
    ↓ 本次调用打开资源数据文件
读取指定 offset 的一块数据
    ↓ finally/use 关闭文件，再返回 byte[]
模块得到字节或内存流
```

`LoadedModule` 增加独立资源服务 Binder，服务实例固定 moduleId 与 revision；不复用随更新改变绑定的“当前模块资源服务”。现有 IModuleService 仍负责远程偏好和可变文件。

内部协议可采用 `stat(path)` 与 `readChunk(path, offset, length)`。每块数据最多 64 KiB，由客户端循环读取，避免把大资源直接塞进单次 Binder 事务。范围、整数溢出、资源总长度和短读均需校验；IPC 失败以 IOException 返回，不能用提前 EOF 掩盖损坏或服务断开。

流只保存固定 revision、路径、读取位置和有限的字节缓冲；不创建服务端 open/close 会话，不长期持有 InputStream、ZipFile、FileChannel、ParcelFileDescriptor 或 SharedMemory 句柄。守护进程每次读块都从安装时提取的数据中按偏移读取，不为每一块重新解压 ZIP 前缀。

模块调用 close 时清空缓冲并标记关闭，不需要再发一个“释放服务端 FD”的 IPC。模块忘记 close 不会因此遗留资源 FD；仍可能保留内存，因此框架自己的缓存必须有上限。读取中断、异常和客户端死亡都不能依赖额外 close 消息才能关闭本次文件。

这是资源接口的保证，不是对任意模块代码的沙箱限制：模块自己打开其他文件、操作原生句柄的行为仍由其代码负责。

### 7.3 缓存和兼容入口

守护进程及模块进程的框架客户端只缓存资源元信息和有限大小的字节块，按 `(moduleId, revision, path[, offset])` 命中，采用按总字节数限制的 LRU。不能无限缓存解压数据、打开的文件或每一次读取的 Future/回调。默认只缓存小资源/热点块，避免在每个注入进程预加载整包。

ZIP ClassLoader 的 `getResourceAsStream()` 可作为兼容入口，转到同一个 ModuleResources；`getResource()` / `getResources()` 如需 URL 则使用带专用 URLStreamHandler 的框架资源 URL。创建 URL 不打开文件，openConnection/getInputStream 只创建上述内存流，不走 JarURLConnection、不启用全局 jar 缓存。

明确的 ModuleResources 请求仅查询本模块资源，缺失时不退回目标应用的同名文件。ClassLoader 兼容入口保留原有父加载器资源查找规则，只将 ZIP 的 findResource/findResources 接入框架资源客户端；需要严格指定本模块资源时使用 ModuleResources，不修改 loadClass 顺序。

APK 首阶段保留既有资源兼容路径。资源管理器可逐步支持 APK 来源，且现有 CommPosedURLStreamHandler 的关闭问题应单独修复；不能把支持 ZIP 等同于已经解决所有旧 APK 的资源句柄问题。

包内 assets 是静态文件；`openRemoteFile` 是守护进程管理的可变数据，后者现有的 PFD 契约不属于本次“静态资源不交付 FD”的保证。未来若也需要无 FD 的可变文件 API，应单独定义一致性和读写协议。

JNI 库按 ABI 提取到 revision 对应的本地库目录，ClassLoader 按当前进程位数选择。库由链接器映射管理，不作为普通资源流处理。不要依赖任意 ZIP 的 `.so` 都已满足直接从 ZIP dlopen 所需的未压缩和对齐条件；现有 native_init 声明继续有效。

### 7.4 既有 FD 研究及设计约束

本节依据本机 Codex 在 2026-11-13 至 2026-11-15 的历史会话，以及保存在相邻 reviews 目录的审计材料。本次仅复核记录、原始探针输出和当前源码，没有重新操作设备。

必须区分三个指标：句柄是否随操作持续累积、是否仍由有效资源对象持有、模块文件路径是否在 FD/maps 中可见。稳定保留的句柄不自动构成泄漏；减少句柄也不等于消除模块路径可见性。

| 历史研究 | 已验证的行为 | 对 ZIP 资源方案的影响 |
| --- | --- | --- |
| ResourcesProvider.loadFromApk(PFD)，Android 15 独立实验 | 连续三轮均为 0→打开原 PFD 后 1→加载 provider 后 3→关闭原 PFD 后 2→解除 loader 引用并关闭 provider 后 0 | 只关闭原始 PFD 不能消除资源系统持有的两个 APK FD |
| 独立 Resources / AssetManager，Android 15 路径加载实验 | ApkAssets.loadFromPath 为 0→1→0；PackageManager.getResourcesForApplication 后稳定保留 1 个，反复读取图标及保留多个 Resources 未增加 | 隔离宿主资源命名空间仍会保留 ZIP provider 的 APK FD，不作为本方案的无资源 FD 实现 |
| CommPosedURLStreamHandler 源码 | 构造就打开 JarFile，未命中/只取 URL 等路径依赖回收；连接共享 JarFile，关一个流可能影响其他连接；getJarFile 可额外打开文件 | ZIP 资源链不复用此 Handler；APK 分支另行修复并验证 |
| CommPosedModuleClassLoader 源码 | SharedMemory 解除映射和关闭只放在成功路径末尾 | 资源改造不能代替 DEX 异常清理；仍需 finally 逐项释放已建立的映射和输入句柄 |

历史 QFun 采样与独立实验支持资源系统持有的解释，但没有对目标进程逐个遍历 Java/native owner，也没有证明所有交互和异常路径都无泄漏。短暂额外 FD 的打开栈未捕获，不能直接归因为框架 JarFile。

据此增加实现约束：

- ZIP 普通资源不通过 ResourcesProvider.loadFromApk、AssetManager.addAssetPath、ApkAssets 或 getResourcesForApplication 加载，不向宿主全局 Resources 挂载模块资源。
- 图片取得内存字节后再用 BitmapFactory.decodeByteArray 等内存入口解码；需要交给宿主控件时传 Bitmap/Drawable 对象，不把模块 R.drawable ID 交给宿主 Resources 解析。编译后的布局 XML 和 R.layout 不属于 v1 的兼容范围。
- 不以 memfd、SharedMemory 或“匿名路径”替换 APK 后就宣称无资源 FD；若未来引入此类优化，应单独验证接收方和 Android 资源系统复制、持有句柄的生命周期。
- 框架只管理自己创建和接管的资源；不能全局 Hook loadFromApk 后擅自关闭调用方的 PFD，也不能强行关闭仍在使用的 provider/系统 FD。旧 APK 模块仍可使用原 API，本方案不能透明改变其行为。
- 验收分别统计目标进程、管理器和守护进程中的资源 FD，验证未命中、URL 不读取、流未关闭、读异常、并发读取和跨版本读取，不能只看一次总 FD 数量。

本地证据入口（相邻工作区文件，未复制进本仓库）：

- [原 PFD、provider 与资源表句柄分析](../../reviews/commposed-fd-audit-20261113/qfun-fd-origin.md)
- [ResourcesProvider 设备实验原始输出](../../reviews/commposed-fd-audit-20261113/resource-fd-probe-output.txt)
- [QFun 加载自身图标与布局的调用链](../../reviews/qfun-fd-purpose-20261115/README.md)
- [独立资源隔离后仍保留单个 APK FD 的分析](../../reviews/qfun-isolated-fd-20261115/README.md)
- [路径加载设备实验原始输出](../../reviews/qfun-isolated-fd-20261115/probe-output.txt)

## 8. 作用域与用户

建议 ZIP v1 采用设备级安装、按用户配置目标：同一个 ZIP 可用于用户 0 和工作资料，但只能加载到显式作用域中的目标。APK 保留“模块必须安装在相应用户内”的现有边界。

实现上将来源的可用用户策略分开：APK 从 PackageManager 解析安装用户；ZIP 在实际存在的用户中按 scope 行展开，不伪造 installedUsers。system_server 仍是一份设备级目标，沿用 user 0 的 scope 记录。

ZIP 没有自己的应用进程，不提供打开模块 Activity、应用信息页或为其他用户安装 APK 等动作。移除旧版模块的自动自注入/自作用域逻辑。旧版模块必须由作者迁移到 libxposed 并重新构建，不能只改扩展名、删除 Manifest 或补一个现代入口文件就视为兼容。

所有 Android 包事件都必须按来源分流：删除同名应用不能删除 ZIP 模块或其偏好；安装/更新同名应用不能改写 ZIP 路径。目标应用的包事件仍需触发 scope 重建。

## 9. API 兼容边界和配置

只保留现有 libxposed Hook API，不为 ZIP 再定义一套 Hooker，也不保留 de.robv.android.xposed 兼容类、旧回调适配器或可重新启用 legacy 的开关。保留现代 APK 格式与移除旧 Xposed API 是两项独立决定。

`getModuleApplicationInfo()` 对 APK 返回真实信息；对 ZIP 返回明确的兼容描述，只填 moduleId、显示名等可定义内容，UID 为无应用身份值。sourceDir 不承诺为可打开的 APK/ZIP 路径，静态资源必须通过框架资源接口取得。不捏造已安装状态，不把宿主 UID 或宿主 dataDir 暴露成模块身份。模块用它调用 createPackageContext 等安装包能力时不能保证成功，这必须写进开发文档。

包格式版本、Hook API 版本和 CommPosed 资源扩展 API 分别编号。资源扩展通过独立 SDK 提供，ClassLoader 只做兼容适配，不需要修改上游 libxposed API。XModuleResources、XResources 和 XC_InitPackageResources 随 legacy 一同移除，不将其换名搬到资源扩展 SDK 中。

ZIP 没有模块应用，因此：

- 注入侧继续通过绑定 moduleId 的 InjectedModuleService 读取远程偏好/文件。
- 不进入按模块应用 UID 认证的 ModuleAppService Binder 投递路径。
- 首版模块专用数据放在包内静态资源中；需要可变配置时，可由管理器/CLI 的受控接口导入配置文件或写入偏好，并沿用现有变化通知机制。
- 不因为缺少模块 Activity 就把注入侧远程文件/偏好接口改成可写。多个宿主进程不应因此获得共享模块配置的写权限。
- 模块专属设置 UI、JSON 表单声明、WebView 设置页等另行设计，不在此次基础包格式中加入任意界面代码加载。

## 10. 热重载与管理器

更新成功不等于所有进程立即运行新代码。缓存发布前暂缓向新进程交付受影响模块，发布后使用新 revision，旧进程保持原版本。ZIP v1 仅对单入口、无本地库的模块开放热重载；符合条件且声明 autoHotReload 的模块复用现有协商流程，允许正在运行的模块拒绝。携带本地库的版本通过重启目标进程更新；legacy 模块不再加载。

热重载内部执行器应从“模块应用认证入口”中抽出，使安装事件也能调用，但不能给 ZIP 伪造应用侧 Binder。运行状态应比较 revision，versionCode 继续用于显示和版本排序，避免同版本号重打包漏报旧进程。

管理器模块列表应合并 APK 检测结果和 ZIP 安装登记，而不是把 ZIP 包装成伪 PackageInfo 塞入“已安装应用列表”。目标应用列表继续只包含真实应用。

ZIP 首版需要提供：选择文件导入、安装进度与失败原因、来源标识、版本显示、启停、按用户编辑作用域、更新和卸载。ZIP 的模块图标从资源管理器读取已登记的 icon；不直接打开 ZIP，不调用 PackageManager 加载不存在的应用图标。

ZIP 是设备级安装，卸载影响所有用户。管理界面必须明确这一点，不能复用 APK 的“只为本用户卸载”文案。模块更新要发出框架自己的 revision/change 通知，不能等待永远不会发生的 Android 包广播。

商店当前只筛选 APK，需单独增加可识别的 ZIP 资产类型与安装路由；不能把仓库中的任意源码 ZIP 都列为模块。首阶段先实现本地导入，商店索引、在线更新及模块文件的备份/导出作为后续完整功能接入。现有作用域备份仍是配置备份，不应让用户误以为其中包含 ZIP 代码。

## 11. 改动位置

| 位置 | 计划改动 |
| --- | --- |
| daemon/data/Database.kt、ModuleDatabase.kt | 来源、ZIP 安装登记、revision 切换；保留现有 scope/config 外键 |
| daemon/data/ConfigCache.kt | 分来源解析模块、ZIP scope 展开、开机前期加载，不再以 PM 缺失删除 ZIP |
| daemon/data/FileSystem.kt | 抽出通用 DEX/入口读取；增加 ZIP 校验、正式存储和版本回收组件 |
| 新增 ResourceStore / ModuleResourceService | 安装时建立资源索引，固定 revision、分块读取、文件及时关闭及有界缓存 |
| daemon/CommPosedService.kt | 包事件只清理 APK 模块身份；保留目标应用事件处理 |
| daemon/ipc/ManagerService.kt | 模块摘要、安装任务、更新/卸载接口 |
| daemon/ipc/ModuleAppService.kt | 应用侧逻辑只处理 APK；抽出可复用热重载执行器 |
| services/manager-service | 新增 ModuleSummary/安装任务结果及 AIDL；更新 PROTOCOL_VERSION |
| services/daemon-service/LoadedModule.aidl、ModuleCode.aidl | 明确来源、revision、资源服务与 ABI 库信息；追加资源服务 AIDL |
| xposed/CommPosedContext.kt、core/CommPosedModuleManager.kt | ZIP 身份兼容描述、固定 revision 的加载信息 |
| 新增资源扩展 SDK / ModuleResources 客户端 | 按模块 ClassLoader 取得框架资源对象，提供字节与无文件句柄流 |
| xposed/utils/CommPosedModuleClassLoader.kt、CommPosedURLStreamHandler.kt | ZIP 资源转发框架管理器；保留 APK 分支并修复其句柄生命周期；ABI 选择 |
| legacy/、settings.gradle.kts、zygisk/build.gradle.kts | 迁出现代加载及内部调用后，删除 legacy 子项目和依赖 |
| xposed/impl/di、hookers、hooks | 删除 LegacyFrameworkDelegate 和旧回调路径，现代加载直接调用 ModuleManager |
| zygisk/core/Main.kt、ParasiticManagerHooker.kt、GrapheneDclHooker.kt | 移除对旧 Startup/旧 Xposed Hook API 的依赖，沿用现代框架内部 Hook 接口 |
| native/src/jni/hook_bridge.cpp、resources_hook.cpp 及注册/构建清单 | 删除 legacy callback 集合、API 选择参数和旧 XResources JNI；保留现代 Hook 与本地库能力 |
| manager 模块列表、作用域、安装器、商店及 CLI | 由框架登记显示 ZIP，分来源安装/卸载，不依赖包广播刷新 |

源码路径均相对于项目根目录。实现阶段新增组件应与 FileSystem/ConfigCache 分工，避免把完整安装器继续堆进这两个对象。遵循各子项目现有 Kotlin 格式、AIDL 契约和模块依赖方向，不同时引入大范围重命名或通用框架层。

## 12. 实施顺序和验收

1. 包规范、纯文件解析器、统一身份模型和资源服务协议；先验证 DEX/元信息/框架管理的资源读取。
2. 先独立现代启动/内部 Hook，移除 legacy，再接入守护进程安装登记、事务切换、启动恢复和按来源 scope 展开；同时保证现代 APK 回归通过。
3. 管理器本地导入、显示、作用域与设备级卸载；提供打包示例或 Gradle ZIP 任务模板，Hook API 依赖使用 compileOnly。
4. 完成资源生命周期、JNI、多用户及 system_server 验证后，再接入热重载、商店和回滚。

必须覆盖的验收场景：

- 无安装包、无 Manifest、无 Activity 的最小 libxposed ZIP 能 Hook 指定目标，并重复读取自身资源。
- 多 DEX、压缩资源、带空格/中文的文件名及并发资源读取；客户端和守护进程的 FD 均不随累计读取次数增长。
- 故意不关闭资源流、只创建资源 URL 不打开、资源不存在、读取异常、客户端退出时，不遗留 ZIP/资源 FD；有界缓存不随累计请求数增长。
- 大资源分块、越界偏移、IPC 中断和超过 readBytes 上限均返回明确结果；客户端不能修改框架共享缓存内容。
- 旧代资源服务在更新后仍绑定原 revision；热重载拒绝和守护进程重启后不会读到新代资源。守护进程重启导致的旧 Binder 失效应报 IOException，只有重新取得同一 revision 的服务才可重试。
- 格式版本未知、缺 DEX/入口、重复路径、路径穿越、超限解压及 CRC 错误均不产生有效安装记录。配额按实际输出计数，不仅信任 ZIP 声明大小。
- 安装中断、daemon 崩溃、文件发布后数据库未提交、数据库提交后通知未送达，都可恢复且保留旧配置。
- 更新时旧代码读旧资源、新进程读新资源；热重载失败或拒绝不破坏旧代。
- 现代 libxposed APK 模块仍可发现、启用、按安装用户加载和使用模块应用服务；旧 legacy 模块拒绝启用和加载。
- 完整框架产物不再打包 legacy API/回调；现代模块从 ApplicationThread.attach、早期/晚期 system_server 均能独立加载；寄生管理器正常启动。
- ZIP 在用户 0/工作资料按各自 scope 加载，system_server 可在 PackageManager 就绪前加载。
- 删除/安装同名 Android 应用不删除 ZIP、不改写 ZIP 路径；ZIP 不获得模块应用认证。
- ZIP 卸载不立即删除旧进程需要的资源；daemon 重启不会触发跨启动周期的错误回收。

实现前仍应在测试设备确定文件配额、资源图标解码上限和各 Android 版本 SELinux/链接器的具体适配值；这些是实现参数，不改变上述包格式与身份边界。
