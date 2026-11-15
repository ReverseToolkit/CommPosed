# ZIP 模块持久数据与交付约束

状态：主体实现已落地，真机验收见 [实现与验证](zip-modules-implementation.md)。本文补充 ZIP 总体设计及接口细化；涉及持久数据的新增约定以本文为准。

## 所有权与身份

ZIP 无模块应用，不能将宿主 Context 的 files、preferences、database 目录作为默认存储。数据由 daemon 保存到 `/data/adb/lspd/module-data/<moduleId>/<user-identity>/<installId>/`，目录 0700、文件 0600，不 chown 给宿主。user identity 包含用户序列信息，防止用户 ID 重用；installId 更新不变、卸载重装改变；清除数据增加 dataEpoch，撤销旧句柄。

普通静态资源跟随 revision 不可变；管理器配置继续使用 PreferenceStore，注入侧仍只读；模块运行数据使用独立的扩展接口，不改变上游 libxposed 的只读远程偏好契约。

共享区按 moduleId/installId/user/dataEpoch 隔离；宿主区再增加 hostId。模块显式使用 sharedData() 或 hostData()。同宿主多个进程共享 host 数据，不同用户互不共享。宿主由框架绑定，不能由模块填写任意包名；无法唯一识别的共享进程返回 AMBIGUOUS_HOST，共享区仍可用。system_server 使用 user 0/system。

## 接口与一致性

module-api 发布 CommPosedStorage.forModule(Entry.class)，返回 ModuleStorage，提供 sharedData() 和 hostData()。ModuleData 提供 stat、分页 list、readBytes、openRead、writeBytes、beginWrite 和 delete。

运行数据为不透明文件，daemon 不反序列化模块类。readBytes/writeBytes 限 8 MiB，流和写入器每块 64 KiB。写入、删除必须携带文件版本 token，ABSENT 仅新建；版本不匹配返回 CONFLICT，不提供无条件覆盖。文件版本 token 每次提交生成新值，防止删除重建产生 ABA。

读取打开固定 blob 的逻辑快照，更新和删除不改变已有快照。租约不持有 FD：每进程 16、全局 256；空闲 5 分钟、最长 1 小时；过期返回 SNAPSHOT_EXPIRED。close/EOF/进程死亡释放租约，未关闭租约按超时回收。

写入分块落入临时 blob，每次请求打开/写入/关闭，顺序 offset 校验。显式 commit 才刷盘并在数据库事务内切换指针，未提交 close 表示放弃。每进程 2、每模块用户 4、全局 16 个写入器；空闲 5 分钟、总时长 30 分钟。失败、超时和进程死亡清理临时内容。响应丢失可能结果未知，调用者重新读取版本和摘要确认。

公开接口不返回目录、File、FD、PFD 或 mmap。首版不兼容直接以路径工作的 SQLite/Room/MMKV，不提供通用数据库代理。

## 配额与生命周期

单文件 64 MiB；每模块每用户的所有 shared/host/临时/快照数据合计 128 MiB；全部运行数据 1 GiB。文件 I/O 同时执行 4 项，忙时明确返回 BUSY；空间不足不自动驱逐持久数据。为约束零字节文件数量，磁盘预算按每 blob 至少 4 KiB、向上取整到 4 KiB 计费。

更新、热重载和代码回滚保留运行数据，不自动回滚数据格式；格式兼容由模块作者负责，不以 root 执行迁移脚本。禁用、移除作用域撤销受影响的数据能力。清除数据增加 dataEpoch，旧句柄和未提交写入失效。卸载默认清除配置及数据；重装使用新 installId。删除宿主保留 host 数据供显式清理；删除 Android 用户清理该用户数据。

daemon 重启使旧 Binder 和逻辑租约失效，未提交写入清理，已提交文件恢复。新接口无自动重连，不将读取失败转换成 EOF。首版为开机可用存储，不宣称 Android CE。

## 补齐的默认值

资源与数据字节缓存共用 daemon 全局 16 MiB、目标进程全局 2 MiB 的预算；缓存不强引用模块/流。管理器图标输入最多 1 MiB、输出最多 512×512，失败回退默认图标。安装任务终态记录最多保留 7 天或最近 1000 条，以先达到者为准。ZIP 安装产物预算与运行数据预算各为 1 GiB。

内部 LoadedModule 增加 nullable dataService。资源/data 能力在向每个进程交付时创建，绑定 UID/PID/heartbeat；不将进程绑定 Binder 放入全局 ConfigCache。资源能力固定 revision，数据能力固定 installId/user/host/dataEpoch，二者生命周期不同。

## 实施与验收

及时按独立阶段提交：设计文档；现代启动解耦；legacy/JNI/协议移除；ZIP 安装与资源；持久数据；管理器与示例；生命周期验收。每次提交记录真实验证结果。

必须验证 shared 跨宿主共享、host 隔离、多用户/用户重用、并发 CAS、读取快照、半途失败、磁盘配额、未关闭租约、清除/卸载/重装后的旧能力撤销。目标、daemon、管理器分别采样 FD，区分资源、数据、DEX、安装输入和 JNI；没有设备验证的行为不得宣称通过。

## 宿主路径交付扩展

全量迁移 QFun 时增加显式 `ModuleData.leaseFile(path, durationMillis)`，返回可关闭的
`ModuleFileLease`（path、expiresAtMillis）。这仅用于 QQ 等只接受真实路径的宿主接口；
原数据、普通资源、脚本加载仍通过字节/流接口访问，不把私有 blob 路径交给模块。

交付是固定版本的只读副本，位于框架 misc 根下的随机目录。父目录禁止应用枚举，
副本 root 所有、认证宿主 UID 所属组只读；不借用宿主 files/cache/external 目录。
数据层认证和 scope/epoch 检查与普通数据请求一致，调用者不能指定目标路径或 UID。
副本计入原模块用户和全局配额；每模块进程最多 16 个、全局 128 个，期限 1 秒至
30 分钟。创建和复制过程只使用有界生命周期的 FD，返回后不持有 FD。

调用者必须在宿主读取完成后 close；异常路径、进程死亡、清理数据、卸载以及超时
也回收副本。维护任务每 10 秒检查期限及授权，禁用/撤销后最迟下一次维护回收。
路径交付不能撤销宿主已打开的 FD，也不能保证到期后 QQ 重试上传仍能读取；异步
操作必须选择足够的期限并在完成回调中关闭。此扩展不承诺任意旧脚本 File 操作透明
兼容，也不将临时路径视为持久存储路径。设备需配套更新 daemon 与注入运行时。
