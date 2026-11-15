# ZIP 模块真机验证

验证日期：2026-11-15。设备为小米 13（Android 15 / API 35，arm64），使用 KernelSU 和 YukiZygisk。
测试前备份了原 CommPosed 根模块、原配置数据库及 WAL，并在主机生成完整性检查通过的 SQLite 快照。
仅使用独立测试宿主和测试模块改变 scope、清理数据及执行卸载，不改变现有应用的 scope。

## 本次发现和修复

- 数据库迁移使用 Android `ContentValues` 插入时，`group` 列没有 SQL 引号，导致 daemon
  启动失败。迁移改用列名加引号的预编译语句并绑定值。
- Android `ContentValues.valueSet()` 的 EntrySet 不支持 Kotlin `toList()` 使用的转数组操作。
  迁移改为遍历键并立即保存键值，避免依赖 EntrySet 的数组转换及可复用条目。
- ZIP 资源 URL 没有返回内容长度。补齐 `getContentLengthLong` 和 `getContentLength`，元信息
  查询不创建流；超出 int 范围时仅 int 接口返回 -1。
- Release daemon 混淆了 `ParcelableListSlice` 内 ZIP 列表元素的类名，管理器无法反序列化非空
  列表。保留规则放入 manager-service 的 consumer rules，产物检查同时验证 daemon 和 manager
  中该类的稳定名称。
- 模块格式页签没有消费状态栏 inset，实际绘制和触摸落在状态栏区域。
  在页签容器消费状态栏 inset。

Android 数据库迁移回归探针及运行方式见 [设备测试说明](../tools/device-tests/README.md)。
主机资源 URL 回归测试验证元信息查询不读取内容，以及 long/int 长度和缺失资源的处理。

## 已执行的核心验证

核心生命周期验证使用 R8 Release `de8fc7a6`，daemon、注入运行时和管理接口配套升级并完整重启。
管理器使用协议 4，运行协议为 2。管理器 Binder 实测报告 `system=true`、`sepolicy=true`；
本次成功启动后 Android crash buffer 为空。
下表包括此前修复构建上完成的跨宿主、撤销和现代 APK 检查；最后的完整 ZIP 生命周期轮次使用上述 Release。

最终安装 `1f3d47fa` 并完整重启，确认寄生管理器的页签已避开状态栏，可通过真实触摸进入 ZIP
列表和详情，显示 revision、作用域及数据用量。该版本再次验证 ZIP Hook 17→18、资源 URL
长度、1,000 次资源操作 FD 180→180、CAS/快照、重启后数据保留及卸载撤销。
测试 ZIP、APK 模块、两个测试宿主、测试程序、临时安装的独立管理器和设备临时输入已清理；
原有 6 个现代模块保持启用，备份和测试日志留在主机。卸载版本归档由框架按既定保留策略回收。

| 验证项 | 结果 |
| --- | --- |
| 真实旧配置迁移 | 原 845 条 configs、77 条 scope 逐项一致，模块身份和原路径保留；3 个 legacy 模块禁用 |
| SQLite | 临时迁移库完整性和外键检查通过；实际 v2 库 schema 6、完整性正常、无外键错误 |
| 非空 ZIP 列表 | Release daemon 到独立管理器进程正常反序列化 |
| ZIP 生命周期 | 导入、PREPARED 确认、取消、路径穿越 ZIP 拒绝、同号替换、升级、显式降级、卸载和重装通过 |
| 旧代资源 | 发布新 revision 后，旧资源 capability 的字节保持不变；旧进程仍报告旧 revision |
| 入口资源访问 | 静态绑定和入口构造器可读取普通资源；ClassLoader URL/流和 URL 长度检查通过 |
| ZIP Hook | API 102 模块通过 onPackageReady 将独立宿主方法从 17 改为 18 |
| 现代 APK | API 102 APK 模块正常加载并将同一测试方法从 17 改为 24（与 ZIP 分开启用） |
| shared / host | 第二个宿主读取到 shared 数据而 host 初始为空；同宿主第二个进程读取到已有 host 数据 |
| CAS / 快照 | 并发相同版本写入一个成功、一个冲突；旧快照在更新后保持原字节；旧 token 不能覆盖重建文件 |
| 写入与枚举 | 关闭未提交 writer 不发布文件；提交、读取、删除、枚举通过 |
| 数据保留 | 完整重启、同号替换、升级、降级后 shared 和 host 数据保留 |
| 撤销与清理 | 清理从 12 KiB 归零；清理、禁用和卸载使旧客户端返回 REVOKED；重装后 shared / host 均为空 |
| FD | 稳定宿主中 1,000 次资源操作 FD 为 162→162；早期轮次为 181→181、180→180；宿主与 daemon 指向模块归档/数据的常驻 FD 为 0 |

FD 测量在宿主 Activity 初始化完成后进行，避免把图形系统启动时创建的 FD 归入资源读取。
资源操作包含 URL 查找、元信息、完整读取、缺失资源和放弃未读的逻辑流；数据循环执行了
100 次打开/读取/关闭快照。DEX SharedMemory、JNI 和进程通用 FD 不属于普通资源 FD 口径。

## 尚未覆盖

本次不构成所有 Android 版本和故障场景的验收。以下仍需专门设备或场景：secondary user
及用户删除重建、共享 UID 歧义、system_server 中 ZIP 模块代码和数据访问、32 位目标与模块
原生库、热重载回调、实际磁盘满、全部配额边界、写入中断/daemon 异常退出恢复、长时间 FD
压力测试，以及现代 APK 的模块应用 Binder/偏好/远程文件完整回归。

## ZIP 管理界面验证

界面改动 `f3c5e174` 沿用管理器的 PanelHeader、SearchField 和底部面板组件。
列表显示模块图标、版本、描述、启用开关与 API；详情将作用域、运行进程、模块数据
和技术信息分组，完整 revision 默认折叠。作用域列表支持整行勾选并显示应用图标，
安装预览支持滚动，清除数据和卸载保留二次确认。

在同一台小米 13（Android 15）上使用已安装的 QFun ZIP 验证：

- Debug、R8 Release 构建通过；检查浅色、深色列表，模块图标、中文文案和启用状态正常。
- 详情可展开和滚动，显示 QQ 两个进程、当前代码状态、用户数据用量与完整 revision。
- 作用域弹窗显示 QQ 图标和已选状态，取消退出，没有修改作用域。
- 导入 QFun ZIP 到 PREPARED 预览后取消，没有提交替换。
- 最终 Release 更新设备模块目录中的 manager.apk，核对签名证书、文件哈希和 SELinux
  标签；重启管理器进程后从寄生入口成功打开新版列表及详情，无需重启手机。

本轮没有执行清除数据、卸载模块或热重载。ADB 文本注入未能稳定输入搜索条件，
搜索匹配及无结果交互不计入本轮真机通过项；超大字体、多用户选择也未覆盖。
临时独立管理器、UI 测试程序和导入文件已清理，深色模式恢复到测试前设置。
原管理器 APK 备份及截图保存在主机 `device-backups/commposed-zip-ui-20261115`。
