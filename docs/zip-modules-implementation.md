# ZIP 模块实现与验证

本文记录实际实现；总体约定见 [设计文档](zip-modules-design.md)、[协议](zip-modules-protocol.md) 和 [数据存储](module-storage-design.md)。

## 实现位置

| 职责 | 代码 |
| --- | --- |
| ZIP 校验、DEX/API 类检查、资源索引和原生库提取 | `daemon/data/ZipModuleArchive.kt` |
| 导入任务、预览、版本发布、恢复、启动间回收 | `daemon/data/ZipModuleInstaller.kt` |
| 独立数据库、旧库只读导入、安装身份和文件 CAS | `daemon/data/Database.kt`、`ModuleDatabase.kt` |
| 固定 revision 的资源分块和有界缓存 | `daemon/data/ModuleResourceStore.kt`、`ipc/ModuleResourceService.kt` |
| shared/host 数据、快照、临时写入、配额和回收 | `daemon/data/ModuleDataStore.kt`、`ipc/ModuleDataService.kt` |
| 进程身份、用户序列、授权和热重载 revision | `daemon/ipc/FrameworkService.kt`、`ModuleAppService.kt` |
| 公开资源与数据 SDK | `module-api/src/main/java/org/commposed/api/` |
| 客户端流、URL 兼容和类加载器绑定 | `xposed/impl/ModuleFiles.kt`、`core/CommPosedModuleManager.kt` |
| ZIP 管理、安装确认、多用户 scope 和数据清理 | `manager/ui/screens/modules/ZipModulesScreen.kt`、`ZipModulesViewModel.kt` |
| 可编译打包的示例 | [示例说明](../examples/zip-module/README.md) |

表中的 Kotlin 路径分别位于对应项目的 `src/main/kotlin/org/commposed/` 下。

## 管理与升级

管理器新增独立的设备级 ZIP 页面，不伪造 `PackageInfo`。SAF 文件先复制到管理器临时文件，再移交只读普通文件 FD。导入任务只校验，不执行模块代码；PREPARED 之后必须确认，才提交新装、同版本替换或降级。更新保留当时最新的启用状态、作用域和数据。

任务以 SavedStateHandle 记录 taskId，配置变化或活动状态恢复后继续查询；完全离开且没有保存活动状态时，可重新导入。daemon 保留任务结果 7 天/最近 1000 条，未确认预览 30 分钟过期。daemon 重启将未完成任务标记 INTERRUPTED，不自动重放。

已安装 revision、缓存发布 revision 和各进程交付/热重载记录分开显示。单入口且新旧代均无原生库的 ZIP 可协商热重载；模块可以拒绝。回调失败但代已切换时仍记录新 revision；带尝试编号的迟到回执只更新对应尝试，不能覆盖较新的运行记录。进程端队列最多等待 4 个热重载任务，拒绝、构造失败和未使用的 DEX 都及时关闭。进程重启会自然载入已发布代码；卸载不会撤回已安装的 Hook。

内部运行协议为 2，管理协议为 4，数据库使用 `modules_config_v2.db`（schema 6）。升级必须配套更新 daemon、manager 和注入运行时，并完整重启设备，不能混用旧 Binder 布局。原 `modules_config.db` 保留不动，不提供新配置反向同步。

旧 legacy 子项目、API、回调和资源 Hook JNI 已移除。管理器可诊断旧 APK，但不能启用。现代 APK 继续使用原有模块应用服务；SDK 的资源/数据扩展绑定仅提供给 ZIP。

## 资源和数据的边界

普通 ZIP 资源由服务返回最多 64 KiB 的字节块；URL、连接、流和逻辑快照均不长期拥有 FD。daemon 每次真实文件读取都在返回前关闭文件。资源索引保存在版本目录，避免大型索引超过 SQLite CursorWindow；元信息缓存同时限制条目数和估算内存，字节缓存限制 daemon 全局 16 MiB、目标进程全局 2 MiB。

APK 兼容资源 URL 在查找和读取元信息时也及时关闭归档；APK 流及显式请求的 `JarFile` 仍遵守 Java 的 close 契约。原生库由链接器管理，DEX 使用 SharedMemory，这两者不属于普通资源的无 FD 契约。缓存退役关闭 daemon 的 DEX，交付使用独立副本，Binder 写入完成后关闭发送侧副本。

数据位于 daemon 私有目录，按安装身份、Android 用户序列、shared/host 区域隔离。写入必须带版本 token；清理改变 dataEpoch，卸载重装改变 installId。每个数据请求重新验证启用状态、scope、安装身份及 epoch。共享进程不能唯一确定宿主时不开放 host 区域。

数据配额包括临时写入和快照保留的旧 blob。为防止零字节文件绕过磁盘/inode 限制，每个 blob 按至少 4 KiB、向上取整到 4 KiB 计费，管理器用量也采用该口径。数据不提供 CE 解锁保证，不兼容要求真实路径的数据库库。

安装磁盘操作串行检查预算，为复制和解压预留最坏空间；接近 1 GiB 时可能保守拒绝导入，不会提前删除本次启动内可能使用的旧代。数据后端首版串行化文件/元信息提交，最多接纳 4 个并发请求，超额返回 BUSY。它面向配置与规则文件，不以大吞吐写入为目标。

## 验证

主机验证命令：

```sh
./gradlew :daemon:testDebugUnitTest :xposed:testDebugUnitTest :manager:assembleDebug :examples:zip-module:zipModule
./gradlew :zygisk:zipDebug :zygisk:zipRelease
python3 tools/check-modern-runtime.py zygisk/release/<Debug-or-Release>.zip
```

ZIP 解析测试覆盖路径穿越、目录冲突、重复属性、legacy 元信息、DEX 编号、API 版本、符号链接、CRC、UTF-8、原生库条目及误打入框架 API 类。客户端测试覆盖流延迟读取、独立位置、跳过、EOF/关闭释放一次、错误不变成 EOF、缓存数组所有权及预算。APK URL 测试在 Linux `/proc/self/fd` 中针对具体临时归档检查 500 次查找/URL/元信息访问和流关闭。

本次主机验证：12 项 ZIP 解析测试、6 项客户端/URL 测试通过，示例 ZIP 已经实际校验器验证；Debug 和 R8 Release 框架 ZIP 已生成，均包含 arm64-v8a、armeabi-v7a、x86、x86_64，产物类定义检查确认无 legacy API，并保留现代 API 与资源/存储 SDK。后续真机测试及发现的修复见 [真机验证记录](zip-modules-device-validation.md)。

这些是主机测试，不替代 Android 上的 Binder、SQLite、SELinux 或 ART 验证。以下为完整验收场景，已执行与未覆盖项目分别记录在真机验证文档中：

- 用示例导入、更新、同号替换、降级、取消和卸载；验证进程内构造器和入口资源访问，以及旧资源跨版本保留。
- 两个宿主写 shared 数据，同宿主多个进程写 host 数据；并发 CAS 一个成功一个冲突，更新/删除期间旧快照不变。
- 测试 secondary user、用户删除/重建、共享 UID、早期 system_server 和 32/64 位原生库加载。
- 模拟写入中断、daemon 重启、磁盘满、配额耗尽、未关闭租约、数据清理、卸载重装；旧数据能力不能重新获得访问。
- 测量目标、管理器、daemon 的资源 FD、数据 FD、DEX 和 JNI，区分暂时打开与累计增长；覆盖未命中、未读 URL、读异常及长时间运行。
- 回归现代 APK 的启用、scope、模块应用 Binder、偏好、远程文件，以及寄生管理器启动。

实际构建与真机验证结果以提交说明和会话报告为准；未执行的验收不得视为通过。
