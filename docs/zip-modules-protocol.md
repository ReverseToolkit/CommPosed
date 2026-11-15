# ZIP 模块接口与生命周期细化

状态：设计提案，不是已实现接口。本文细化 [总体设计](zip-modules-design.md)，实现时以仓库现有代码组织、API 命名和格式化配置为准。

## 1. 与原项目风格保持一致

- 守护进程继续以现有 Kotlin object、不可变状态快照、协程和 Binder 实现为主。ZIP 来源在 ConfigCache 的模块解析处分支处理，不预先引入通用插件系统、依赖注入容器或多层 Source/Repository 接口。
- 新增职责限于 `ZipModuleInstaller`、`ModuleResourceStore` 和 `ModuleResourceService` 等明确组件；数据库写操作仍归 ModuleDatabase，底层文件操作仍与 FileSystem 配合。
- 注入侧实现放入现有 xposed 实现模块，不依赖 manager 或 daemon 的实现类。legacy 子项目及其委托层移除；框架内部调用迁到现有现代 Hook 接口。
- 仅公开给模块的资源 SDK 单独发布，接口风格参考现有 Java Xposed API，运行时实现使用 Kotlin。模块以 compileOnly 引用，框架保证该 API 在公共父加载器上可见；混淆不能破坏公开接口名称。
- 不批量重命名 packageName、apkPath 或 loadApk。先在新增 ZIP 描述和来源分支明确语义，保留 libxposed 公共契约和不受本次删除影响的成员；内部 AIDL 为移除 legacy 允许配对修改，不能以保留旧加载端点冒充完全移除。
- 沿用结构化 AIDL parcelable、接口常量、ParcelableListSlice 和现有 Result/错误展示方式。网络上传输常量，不传 Kotlin enum、Throwable 或内部数据库行。
- Kotlin 格式分别服从现有子项目 ktfmt 配置，不统一改写整个仓库。文档中的伪代码不作为项目格式模板。

## 2. 三类对象与所有权

| 对象 | 归属和生命周期 | 是否持有资源 FD |
| --- | --- | --- |
| ZIP 安装版本 | 守护进程，按 moduleId + revision 保存不可变文件 | 不缓存打开的 ZIP |
| 资源服务 | 绑定一个模块版本和获准接收它的进程，随进程/代码代使用 | 不持有打开的文件；只有读请求执行期间短暂打开 |
| ModuleResources / 资源流 | 注入侧框架对象，绑定同一代码代；流可比代注册存活更久 | 不持有 FD、PFD 或 mmap |

模块标识、包内容版本、进程中的代码代分别处理：

```text
moduleId       com.example.hook                  稳定标识
revision       原始 ZIP 的 SHA-256               不可变内容身份
generation     一个进程中的 ClassLoader/入口实例  运行时对象身份
versionCode    作者声明的整数                    更新排序和显示
```

相同 revision 的多个 ClassLoader 可以共享不可变数据缓存，但不能共享模块实例、Hook 状态或流的读取位置。同 versionCode 不同 revision 必须可以区分。

ClassLoader 到资源客户端的注册用于正确路由，不构成同进程内模块之间的安全沙箱。模块本来就能执行 Java/native 代码；不能把该映射描述成对恶意模块的强隔离。

运行时 parcelable 保留现代调用链仍需的成员，移除 legacy 专用字段，再增加 ZIP 字段：

```text
LoadedModule 追加：sourceType（APK=0、ZIP=1）、nullable revision、nullable resourceService
ModuleCode   追加：nullable nativeLibraryRoot
ModuleCode   删除：legacy
```

APK 分支继续使用原 apkPath、真实 ApplicationInfo 和 system_server 的 nativeLibraryDir。ZIP 分支不使用 apkPath 拼接 JarFile/库路径，DEX 从 SharedMemory 取得，库从 nativeLibraryRoot 下按当前进程 ABI 选择；不能用 64 位 daemon 的位数替代目标进程的位数。nativeLibraryRoot 在安装时准备所有支持 ABI 的目录，无库时为空。

ZIP 不提供 legacy modulePath 或 XModuleResources 兼容能力。ZIP 的 ApplicationInfo 不承诺可读 sourceDir；模块需使用新资源接口，不能用暴露私有容器路径恢复表面兼容。

ModuleCode 字段和 IFrameworkService 方法删除属于内部运行时协议的破坏性变更，不再声称仅靠“追加字段”兼容。daemon、Zygisk、注入 DEX 和本地桥必须配套构建并完整重启启用，交付入口校验运行时协议代；旧端缺少版本信息时拒绝交付，不把新版 parcelable 喂给旧注入端。ManagerService 按已有规则提升协议版本。这些内部版本不改变上游 libxposed 的公共 API 版本号。

## 3. 模块资源 API

建议单独的 `module-api` Android library，只发布资源相关契约，名称仍可在实现前结合项目命名调整。依赖方向为：module-api 不依赖 daemon/manager/隐藏 API，xposed 提供实现，模块 compileOnly 依赖公开 API。

```java
// 方法签名草案，非现有类。
public interface ModuleResources {
    String getModuleId();
    String getRevision();

    ResourceInfo stat(String path) throws IOException;
    byte[] readBytes(String path) throws IOException;
    InputStream openStream(String path) throws IOException;
}
```

`ResourceInfo` 是无句柄的不可变元信息，至少包含 path、size 和安装时计算的内容 SHA-256。v1 不提供 File、文件 URI、真实容器路径、PFD、Resources 或 AssetManager。

入口通过 `CommPosedResources.forModule(Entry.class)` 取得对象。框架必须在实例化入口类前完成 ClassLoader 注册，兼容入口构造器读取资源。未注册的类明确报错，不猜测调用栈、不退回宿主资源。

注册发生在入口实例化前，失败清理也必须对应：构造器或 attach 失败时撤销未发布注册、关闭尚未消费的 DEX 输入并放弃候选代。代提交后由现有 generations/lifecycle 管理正常引用；资源客户端不能另建一个永久强引用模块实例的全局表。

`readBytes` 返回调用者独占的数组，总量上限为 8 MiB；内部可以聚合多次 64 KiB 读取，绝不是一次 8 MiB Binder 返回。缓存不能将其内部可变数组直接交给模块。调用者持有的返回数组不计入框架 LRU，也不能由框架提前回收。

`openStream` 返回普通阻塞 InputStream。约定如下：

- 打开时查询元信息，只创建客户端状态，不在守护进程打开一个等待 close 的会话。
- read 在需要时读取下一块，维护独立 long 位置；skip 只调整位置，available 返回可估算的剩余字节数并按 int 上限截断。
- 不支持 mark/reset，遵循 InputStream 的默认语义；同一个流无需保证多线程同时使用，多个流互不影响。
- close 幂等，清空当前缓冲并阻止继续读取，无需释放服务端文件；未关闭的流也不会产生遗留 FD。
- EOF 与读取失败严格区分。不存在的资源为 FileNotFoundException，通信/存储失败为 IOException；非法路径、负偏移等调用参数错误为 IllegalArgumentException。
- 同步 API 可能产生 IPC 与磁盘读取，建议在后台预先读取，不在 UI 主线程批量读取大资源。

## 4. 资源 IPC 与错误语义

在 services/daemon-service 增加独立 `IModuleResourceService`；由 LoadedModule 携带可空资源服务引用，APK 首阶段可为空。资源服务对象在守护进程创建时固定 moduleId、revision 及获准调用的进程身份，调用方法不接收可变的模块身份。

ConfigCache 只保存可复用的版本信息，不缓存一个绑定特定进程的资源 Binder 给全部目标共用。FrameworkService 向具体进程交付 LoadedModule 时，创建该进程可用的资源服务；热重载交付也遵循相同规则，并关联现有 heartbeat。管理器通过其专用 ManagerService 接口取得图标所需的版本资源能力，不借用任一目标应用的 Binder。

方法草案：

```text
ResourceStat  stat(String path)
ResourceChunk readChunk(String path, long offset, int length)

ResourceStat  = { status, size, contentSha256 }
ResourceChunk = { status, data }
```

这些是同步 Binder 读调用，便于沿用进程 uid/pid 校验。不把其改成 oneway 后再依赖 getCallingPid；本项目已有 attachProcessChannel 的相同约束。

建议接口常量：

| status | 语义 | 客户端处理 |
| --- | --- | --- |
| OK | 元信息或数据有效 | 消费结果 |
| NOT_FOUND | 当前版本没有该普通资源 | FileNotFoundException |
| INVALID_PATH / INVALID_RANGE | 请求参数不合法 | IllegalArgumentException |
| IO_ERROR | 文件缺失、短读或存储错误 | IOException，不能伪装 EOF |
| BUSY | 达到资源读取并发上限 | IOException，不在主线程自动无限重试 |
| VERSION_UNAVAILABLE | 固定版本数据已不可用 | IOException，不切换到当前版本 |

Binder 断开、协议不匹配和未获准的调用分别按通信或认证失败处理，不以空资源成功返回。状态码和公开错误消息不得包含守护进程私有的文件路径。

边界契约：

- `length` 范围为 1..65536，offset 为非负 long。
- offset 等于 size 时返回 OK + 空数组；大于 size 为 INVALID_RANGE。
- 目标读取长度按 `min(length, size - offset)` 计算，避免 offset + length 溢出。
- 目标长度范围内循环读取到完整数据；实际文件提前结束则返回 IO_ERROR，不返回半块成功数据。
- 返回 byte[] 前必须关闭文件，正常、异常、取消均走确定性清理。客户端只需要保存尚未消费的字节。
- 每次请求只访问资源索引映射的只读数据，不接受任意文件路径。索引不保存长期打开的 channel。

默认最多同时执行 4 个资源文件读取，取不到许可直接返回 BUSY，不在 Binder 线程中无限排队。由此普通资源读路径的临时文件 FD 数量受并发上限约束，而不是随打开的客户端流数量增长。

这里的上限只计算普通资源读取打开的文件，不包括 DEX SharedMemory、安装输入 FD、本地库、日志和 Binder 自身。

## 5. 资源路径、兼容与缓存

资源路径为相对 ZIP entry 名，使用 UTF-8，大小写敏感；保留 Unicode 原样，不做隐式大小写转换或 Unicode 归一化。

安装和读取使用同一校验规则：拒绝空路径、绝对路径、反斜杠、NUL/控制字符、`.`/`..` 路径段和重复分隔符。目录项单独处理，不作为可读文件。百分号在资源 API 中是普通字符；仅 URL 适配层进行一次正确解码，不反复 URL decode。

普通资源为包内除保留元信息、DEX 和 lib 之外的文件，包含 assets 和 META-INF/services 等 Java 资源。不得把旧 Xposed 入口清单作为普通资源暴露，也不能仅凭 `.dex` 后缀漏掉根目录的多 DEX 编号校验。

显式 ModuleResources 始终只读本模块版本。ClassLoader 兼容入口保留现有 Java 父加载器查找语义，ZIP 的 findResource/findResources 将本模块查询转给资源客户端，不改变 loadClass 顺序。需要严格指定本模块时使用 ModuleResources。

ZIP URL 使用显式绑定资源客户端的 URLStreamHandler，创建 URL 不打开文件；URL 文本不是可在任意进程重新解析的通用授权凭证。不注册一个允许按 moduleId 任意查询资源的全局 URL handler，不通过 JarURLConnection 回落到原 ZIP。

默认数据缓存预算：守护进程全局 16 MiB，每个目标进程的框架客户端全局 2 MiB，按字节限制 LRU；优先缓存小文件和热点块。不能按“每个模块 2 MiB”无上限累加。元信息缓存另外同时限制条目数与估算占用；不缓存流、URL 连接、FD 或模块实例。

缓存键至少包含 moduleId、revision、逻辑路径，分块缓存还包含 offset。无论读缓存还是读文件，返回值所有权相同。框架不能强引用模块未关闭的流来等待清理；否则无 FD 仍可能演变成内存泄漏。

## 6. 安装任务与提交边界

管理器先把文档选择器或网络内容复制到自己可用的临时缓存，再以只读、可定位的普通文件 FD 交给守护进程。普通资源读协议无 FD，不意味着安装输入也不能使用 FD。

首版不让守护进程读取不受控的管道或 socket：校验输入为普通文件并限定长度，避免一个永不返回的生产者占住后台安装任务。管理器侧负责内容 URI 的读取取消和网络超时。

ManagerService 新增接口的契约草案：

```text
stageZipModule(requestId, archiveFd, expectedModuleId) → taskId
getZipModuleInstallTask(taskId) → 任务摘要
commitZipModule(taskId, action) → 是否接受提交请求
cancelZipModuleInstall(taskId) → 是否接受取消
getZipModules() → ParcelableListSlice<ZipModuleInfo>
getZipModuleResources(moduleId, revision) → 管理器可用的版本资源服务
uninstallZipModule(moduleId) → 是否完成登记删除
```

接口列表变化时按现有规定提升 IManagerService.PROTOCOL_VERSION，方法名与 final AIDL 注释在实现前核定。APK 安装继续使用原来的 PackageInstaller 路径。

状态转换：

```text
STAGING → VALIDATING → PREPARED → COMMITTING → COMMITTED
    └──────── 任一可取消阶段 → CANCELLED / FAILED
```

PREPARED 表示已完整校验且元信息可展示，还没有修改模块启用、作用域和当前版本。管理器显示包身份、版本与操作种类后发起 commit；阶段之间不占用一个等待用户的 Binder 调用。

action 只包含新装/正常更新、同版本显式替换、显式回滚，不允许 ZIP 借此切换一个已有 APK 行的来源。

`requestId` 由管理器为一次导入生成，允许重复请求查询同一任务；持久化任务 ID、关键状态、expected module 行身份/revision 和最终结果。相同 requestId 不启动重复写入，不重复持有新传来的 FD。进度只需在内存按块限频更新，不将每个块写入 SQLite。

Binder 方法返回前明确取得后台任务拥有的 FD 副本并关闭接收端临时副本；后台任务用完后关闭自己的副本。调用方关闭自己的 FD 不影响已接受任务。拒绝、入队失败和重复请求都必须关闭收到的副本。

最多同时接受 2 个未结束的导入任务，同一 moduleId 的实际提交和卸载串行。不要在全局模块锁中复制、解压或解析大文件。

PREPARED 默认保留 30 分钟，超时取消并清理临时文件，防止离开预览页的任务长期占住名额。结束任务的查询记录按时间和数量限制保留，requestId 的去重保证限于公布的记录保留窗口；最终安装结果仍可从模块登记查询。

stage 时保存该 id 当时的模块行身份和 revision；commit 时在事务内重新比较。若模块已被更新、卸载重装或被其他来源登记，返回 STALE_STATE；不能把过期预览直接覆盖到新的配置上。仅修改作用域不必使包预览失效，提交应保留提交时最新的配置。

进入 COMMITTING 后不再承诺取消；管理器离开页面不撤销已提交安装。所有正式文件刷盘且就位后，在同一数据库事务内登记版本、切换当前 revision 并写入任务 COMMITTED。返回“接受提交”与任务最终成功是两件事。

崩溃恢复时 COMMITTED 可重查，不重复提交；其余未完成任务标记 INTERRUPTED 并清理临时文件，不自动重放用户未确认的 commit。已正式发布但未被事务引用的文件作为孤立产物回收。

建议首版配额如下，实现时作为集中常量，不分散在管理器和守护进程各自判断：

| 项目 | 默认上限 |
| --- | ---: |
| 输入 ZIP | 64 MiB |
| 实际解压总量 | 256 MiB |
| ZIP 条目数 | 8192 |
| DEX 数量 / 解压总量 | 16 / 128 MiB |
| 单个普通资源 | 64 MiB |
| module.prop / 单份入口或 scope 列表 | 64 KiB |
| 单个逻辑路径 UTF-8 长度 | 1024 字节 |

版本文件另设全局磁盘预算，建议首版默认 1 GiB，包含原包、解压资源、库、待提交及保留的旧代。旧代仍在保留期时不能为腾空间提前删除；空间或预算不足直接拒绝新导入，并提示清理或完整重启后回收。不能用“无限保留到重启”替代容量管理。

同时校验实际读写量和 CRC，不只信任 central directory 的 size。处理重名项、文件/目录冲突、加密项、符号链接和不支持的压缩方法时直接报打包错误；本地库路径限定为 lib/已支持ABI/库文件名。

## 7. 数据库迁移与安装登记

当前 Database.kt 的 DB_VERSION 为 5，且 onDowngrade 对未知的较高版本会 wipeDatabase。若直接把原文件升到 6，旧框架再次打开它可能清空新配置。

因此建议本次采用新的数据库文件族，例如 `modules_config_v2.db`，数据库内部版本从 6 开始；文件名中的 v2 表示数据文件族，不随以后每次 schema 版本增长而改名。旧 modules_config.db 保留给旧框架，不让旧代码接触新库。

首次升级在持有现有 daemon 单实例锁时：

1. 检查新库是否已完成迁移；存在完整新库则直接使用，不反复导入旧数据。
2. 若仅有旧库，按 SQLite 一致性读取导入 modules、scope、auto_include、configs，保留模块 mid 和外键关系；不能裸复制可能仍依赖 WAL 的主文件。
3. 同一新库事务内设置所有旧行为 APK 来源、保留框架 lspd 行并记录迁移完成标记。确认仅支持 legacy 的行置为禁用，保留原配置供导出或作者迁移后使用；API 暂时无法确认的行不能进入加载缓存，待现代元信息校验后再处理。
4. 完成数据库持久化后再允许配置写入和模块加载。中途失败回滚，不以一个空新库宣称迁移成功。

降级旧框架看到的是旧库保留的升级前配置，不支持 ZIP；它在旧库的新修改也不会悄悄合并进已经使用的新库。这是兼容边界，需要在框架更新/降级说明中写明。

建议 modules 仅增加 source_type、active_revision 等确有读者的字段，保留现有物理列和外键。APK 的 UID/安装用户继续动态解析，不为 ZIP 创建伪包数据。

ZIP 版本登记至少记录 moduleId、revision、归一化 manifest、文件位置、createdAt、retiredBootId；安装任务另存关键状态。旧版本/卸载后的回收登记不能通过 ON DELETE CASCADE 连同模块一起丢失。

启用、作用域、偏好继续由现有模块配置表管理。ZIP 缺文件或暂时无法加载只记录故障，不能像“APK 已卸载”那样删除配置。缺失当前包也不能自动回滚到其他版本。

## 8. 配置发布、运行版本与资源版本

区分数据库提交和 ConfigCache 发布：COMMITTED 代表安装事实落库，不代表每个目标已经加载新代码。模块摘要分别显示 desiredRevision、已发布 revision、加载故障以及各运行目标 loadedRevision。

更新、禁用或卸载时应在提交边界把受影响模块标记为待发布，暂缓向新进程交付其旧快照；其他模块继续正常服务。ConfigCache 重建完成后再发出可加载的新描述。不能在已确认卸载后，仍用异步缓存里的旧对象向新进程发放模块。

沿用现有 rebuildLock、合并更新请求和不可变 DaemonState；补齐提交与发布的短同步边界。文件读取、DEX 处理和 PackageManager 调用均在该短边界之外完成。发布前检查所读配置是否仍是当前版本，过期结果丢弃并请求下一次重建。

一次交付中的 DEX、入口、ApplicationInfo 兼容描述、资源 Binder 和库目录必须来自同一 revision。不要加载 DEX 后再从“当前模块”查询资源服务。

DEX 生命周期同时补齐既有清理边界：按已校验的实际长度装载，不能依赖通用 InputStream.available 或单次 read 已读完整。守护进程准备多个 DEX 时若中途失败，关闭此前已建立的 SharedMemory；客户端记录全部成功映射，在 finally 中逐个 unmap 并关闭全部输入，一个清理失败不能跳过其余对象。任一 DEX 无法映射时放弃该候选代，不静默删掉一份 DEX 继续加载。

system_server 在 PackageManager 尚未就绪时，从 ZIP 自有登记取得完整元信息、DEX 和资源服务，不解析 Android 包、不 stat 模块应用目录来猜 UID。此时调用资源服务也不应隐式触发依赖 PMS 的 cache rebuild。

## 9. 热重载、卸载和断连

ZIP v1 建议只对恰好一个入口、无本地库的模块提供热重载；携带 lib 目录的版本返回 UNSUPPORTED，重启目标后生效。无本地库依据包内实际文件判断，不能仅看 native_init.list 是否为空。legacy 已不属于可加载模块，不是“重启后支持”的类型。

沿用当前 onHotReloading/onHotReloaded 协商，不发明另一套生命周期。资源客户端随新 ClassLoader 一起准备；旧代流仍绑定旧 revision，不因注册表切换而失效。

当前实现是在新代回调执行前提交 generation；回调失败可能已发生 Hook 替换。结果必须区分“失败且仍在旧代”与“失败但 generationChanged=true”，后者记录实际新 revision。不能声称热重载失败总能原样回滚；模块构造器和回调的任意副作用也不属于数据库事务。

同一目标同一模块只允许一项热重载在途，完成结果必须关联 attempt 与目标 revision。版本 B 的迟到回执不能覆盖已经运行版本 C 的状态。

卸载立即停止新授权、删除当前配置，但已交付给旧进程的资源能力继续读其原版本，直到本启动周期结束；禁用或缩小作用域同理。它们不等于撤回已执行的 Hook。若未来需要强制撤销，必须另外设计失败语义和目标进程处理。

旧代文件保留规则沿用总体设计：退役时记下当前内核 boot_id；只有在后续完整设备启动且版本不再激活、不在回滚保留集合时才能回收。回滚重新激活后再次退役要更新该标记；相同模块当日卸载重装不能丢失旧文件的保留记录。

跨完整启动的回滚保留范围首版限定为当前版本和最近一次被替换的已提交版本，不承诺保留无限版本历史。当前启动内因代码代存活而保留的其他版本仍受上述回收时点约束。

守护进程重启时，资源文件仍在但 Binder 已失效。首版不新增全局自动重连协议：已在客户端缓存中的不可变数据可继续读取，需要 IPC 时明确抛 IOException。不得重试到“最新资源服务”，也不能把读失败变成 EOF。新进程在重新握手后取得新的能力。

## 10. 管理器、打包与落地验证

沿用现有模块列表和作用域编辑器，不将 ZIP 伪装成 PackageInfo 或加入目标应用清单。建议列表将 ZIP 放在“设备模块”分组，APK 保留原有用户分组；ZIP 的作用域编辑器增加目标用户选择，system_server 仍只记录一条全局项。

ZIP 的启用开关是设备级单份状态，作用域和 include-new-apps 按用户配置。卸载文案说明影响整个设备。打开应用、应用信息、为其他用户安装等动作对 ZIP 隐藏，图标由资源服务读取；运行状态、加载失败和安装失败分开显示。

首版导入的可变设置继续沿用框架偏好/远程文件体系，只由管理器或 CLI 写入；不将这些文件混进不可变资源目录，也不要求模块自己维护一个 Activity。

开发者打包任务需将程序及运行依赖编译成 DEX，Hook API 和 module-api 都为 compileOnly，将 module.prop、入口列表、普通资源和可选库打入 ZIP。不需要 APK 签名、Manifest 或安装任务；打包检查必须能发现 API 类被错误打入模块 DEX。

实施前的验证矩阵应至少记录以下预期结果：

| 场景 | 必须满足 |
| --- | --- |
| 连续获取/丢弃 URL、重复未命中 | 目标、管理器和 daemon 无累计资源 FD，缓存有界 |
| 创建多个流且故意不 close | 无服务端文件会话；不被框架注册表强引用 |
| 同 URL 多连接，先关闭其中一个 | 其他流继续独立读取 |
| 资源流读半程后更新/卸载/回滚 | 继续原 revision；不混入另一代字节 |
| readBytes 超限、读块非法参数、短读 | 明确错误，非成功 EOF |
| daemon 重启或 Binder 死亡 | 缓存行为可预期，下一次需要 IPC 时明确失败 |
| 发布文件后、事务提交前崩溃 | 旧模块/配置仍有效，孤立文件可清理 |
| 事务提交后、通知前崩溃 | 任务和当前 revision 可恢复查询，不重复提交 |
| 原框架 v5 降级运行 | 不打开/清空新数据库；ZIP 不受旧包事件影响 |
| ZIP 进入 system_server 早期加载 | 无 PMS、模块 UID 和模块应用数据目录依赖 |
| 第二份 DEX 映射失败、ClassLoader/入口构造失败 | 已取得映射、输入句柄和候选注册及时清理，不加载残缺代 |
| 64 位 daemon 向 32 位应用交付带库 ZIP | 使用目标 ABI 库目录，不误用 daemon 的 ABI |
| 热重载回调失败/旧回执迟到 | 上报真实运行 revision，不假报回滚或新鲜状态 |
| 现代 APK 模块回归 | 原有现代模块发现、安装、用户边界、libxposed 服务和 Hook 行为不变 |
| legacy 退出 | APK/ZIP 都无旧加载回退；旧配置不被自动启用；构建产物无旧 API 和旧 JNI 注册 |

本轮只形成接口与行为约束，不运行构建或设备测试；这些场景需要在实现阶段用纯解析测试、IPC 集成测试和真实进程 FD 采样逐项验证。

## 11. 整体移除 legacy 的实施边界

此次取消的是整套旧版 Xposed 模块 API，不仅是 ZIP 的一种打包模式。现代 APK 与 ZIP 都使用 XposedModule 和 libxposed Hooker；不保留 XC_MethodHook、XposedBridge、XposedHelpers 或旧资源 API 的运行时替身。

### 11.1 先解开框架自己的依赖

当前源码存在以下真实耦合，必须在删除 :legacy 之前处理：

- `legacy/.../org/commposed/Startup.java` 同时承担现代初始化和旧初始化。将现代职责移到现有 CommPosedStartup；必要的 JNI/嵌入宿主入口名可在正确模块内保留薄入口，不能继续依赖旧 API 实现。
- `AppAttachHooker` 通过 LegacyFrameworkDelegate.loadModules 加载现代模块，晚期 system_server 也通过同一委托加载。将现代部分提取为 ModuleManager 的明确入口，由这两条路径直接调用，并保留一次加载及生命周期时序。
- `ParasiticManagerHooker`、`GrapheneDclHooker` 仍导入 de.robv API。改用现有 CommPosedHookBuilder / XposedInterface.Hooker 与项目既有反射工具；不为内部方便再保留一个旧 XposedHelpers 副本。
- LoadedApk 与 system_server 的现代生命周期通知继续保留，删除旁路的 XC_LoadPackage、legacyPackageName 和旧资源目录登记。

保留现代模块在 ApplicationThread.attach、LoadedApk 类加载器建立前后、早期 system_server 和晚期 system_server 的既有时序。删除委托不能变成“现代模块无人实例化”，也不能把 onPackageLoaded 延后到应用静态初始化之后。

### 11.2 简化 Hook 与 JNI 链

当前 HookBridge 为 modern_callbacks 和 legacy_callbacks 维护两套集合，hookMethod、unhookMethod、replaceCallback 等通过 useModernApi 选路，callbackSnapshot 返回两组数据。

移除后仅保留现代记录及原方法调用：

```text
CommPlant 回调 → CommPosedNativeHooker → CommPosedChain → 原方法
```

同步移除 useModernApi、legacy callback 集合、旧快照维度、LegacyFrameworkDelegate.processLegacyHook、CommPosedLegacyCallback，以及仅被旧 API 使用的 invocation 适配。JNI 声明、C++ 实现、注册签名和全部调用点同次更新；保留现代 Invoker、优先级、异常模式、构造器及 replaceHook 语义。

移除 XResources、XModuleResources、XResForwarder 及 ResourcesHook 对应的 JNI 实现/注册/构建项。保留仍被现代框架和管理器使用的 Android 普通资源能力，保留模块本地库 native_init；两者不等于旧 Xposed 资源 Hook。

framework 产物不再携带旧类后，删除专为“API 102 阻止访问框架内 legacy 类”设置的 blockLegacyApi 分支、legacyApiPrefixes JNI 及相应混淆配置。先确认其他现代调用没有复用这些函数。不要把去掉 legacy 简化成关闭一个运行时开关而继续打包旧类。

### 11.3 发现、加载和配置迁移

APK 只按现代 java_init.list 与 module.prop 判断是否可加载；assets/xposed_init 或 Manifest 的 xposedminversion 仅用于显示明确的不支持原因，不再构成模块加载资格。现代/旧入口共存的 APK 只有现代部分通过检查时才可加载，现代失败不回退。

ZIP 直接拒绝旧入口和 api=legacy。格式不再需要 apiFamily 或可选的 api=libxposed 字段，所有 API 版本都按现代 libxposed 体系解释；API 100 仍拒绝，API 101 不因本次移除而被额外取消。

新库保留旧模块原配置便于导出，但禁用确认属于 legacy 的模块，启用接口返回 UNSUPPORTED_LEGACY。现代模块替换同包名的旧 APK 后，需重新通过现代校验，由用户明确启用，不因安装包变更恢复旧启用状态。

删除旧模块自动加入自身作用域的逻辑、getLegacyModules、ModuleCode.legacy 及管理器正常模块模型中的 isLegacy 分支。界面可保留“不支持的旧版模块”诊断与卸载入口，不显示一个可成功启用的开关。检测到旧格式并报告错误不等于保留其运行时。

不能为删除源码字符串而误删现代 APK 仍使用的约定：例如设置 Activity 的 `de.robv.android.xposed.category.MODULE_SETTINGS` 只是 Intent category 字符串，不要求打包任何旧 API 类，可保留。日志查看器也可继续识别历史日志中的旧类名。

### 11.4 构建清理与验收顺序

先迁移现代启动和框架内部 Hook，再简化 Hook/JNI，之后删除 legacy 子项目、Gradle 依赖、源码包含项、ProGuard 和混淆专用项，最后清理管理器旧格式分支。产物中不得出现 legacy API 的类定义；不能仅用全文搜索字符串作为判据，历史文案和 Intent category 可合法保留。

必须先独立验证现代框架启动、普通 APK 模块、寄生管理器和 system_server 的加载时序，再接入 ZIP 安装器。增加现代 Invoker/异常/优先级/替换 Hook 的回归，以及旧格式拒绝、旧配置禁用和运行时协议混用拒绝的验收。未接入新 ZIP 功能前，也应能构建出完全不依赖 :legacy 的现代框架。
