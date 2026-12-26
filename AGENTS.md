# 项目约束（当前有效）

## 当前构成

- **手表端**（`app/`）：原生 Java，只走 `ds-harness-remote` 插件的端到端加密通道。启动时优先连接已保存的 remote 主机；没有可用账号时自动在局域网发现交接助手，首次绑定需电脑确认，之后凭专属绑定密钥自动同步。旧中继配对代码只作为遗留源码保留，界面不可达。
- **电脑端交接助手**（`desktop/`，产物仍名 `DSH中继.exe`）：只读本机已登录的 `ds-harness-remote` 插件账号，并在用户确认后为手表登记专属客户端。**不再启动旧中继服务、不再服务 `/api/sessions` 等旧接口、不再启动 cloudflared**。开机自启项 `HKCU\...\Run\DshRelay` 指向当前助手路径并带 `--background`。
- **遗留源码**：`relay/`（旧命令行中继）、`phone/`（旧手机端，仍按中继设计）、`desktop/src/` 中的 `MainForm.cs` / `RelayServer.cs` / `DshClient.cs` 等旧中继界面与实现，均**不参与当前桌面构建**。不要在新功能中重新启动它们，也不要据此声称旧中继仍可用。

## 构建

- 手表：`scripts/build.ps1 -WorkRoot <项目根> -BuildRoot <项目外目录> -SdkRoot <Android SDK> -JavaHome <JDK>`；期望类清单（`MainActivity`、`WatchUi`、`WatchUi$Page`、`Store`、`Api`、`Discovery`、`Theme`、`CodeView`、`RemoteBridge`、`RemoteHandoff`、`Documents`、`FileLinks`、`SessionFeed`、`Timeline`）必须随新增顶层类更新。`BuildRoot` 必须在工作树外。
- 桌面：`scripts/build-app.ps1 -WorkRoot <项目根> -BuildRoot <项目外目录> -OutputDir <输出目录>`，使用 .NET Framework 4.8 `csc.exe`（C# 5，不支持插值字符串、`?.`、`nameof`）。只编译 `HandoffProgram.cs`、`RemoteHandoff.cs`、`HandoffForm.cs`、`Autostart.cs`、`StartupLog.cs`、`Http.cs`，不需要 WebView2/Node/cloudflared。`data/`（已确认手表绑定）在重建时保留。
- 调用脚本必须显式传 `-WorkRoot`；工作目录含中文或特殊字符时尤其不要依赖 `$PSScriptRoot` 推断。

## 桌面交接助手

- 入口是 `desktop/src/HandoffProgram.cs`，窗体 `HandoffForm`；`MainForm.cs` 里旧的 `Program` 已删除，避免重复入口。
- `RemoteHandoffHost` 固定监听 `0.0.0.0:19390`（TCP）和 UDP `19391`；发现服务 tag 为 `dsh-watch-remote-handoff/1`，查询 `want=remote-account`，回包携带账号名、serverUrl、host deviceId/name/publicKey（**绝不带任何 token 或私钥**）。
- 本机状态 `data/remote-handoff.json`：已确认手表保存 `watchId/name/clientDeviceId/secretHash/trustedAt`；待确认请求 120 秒过期、同 IP 15 秒冷却、最多 3 个 pending。`/handoff/result` 只能一次性取走批准结果。
- `/handoff/request` 一律进入待确认（即使 watchId 曾信任过）；只有带正确 `bindingSecret` 的 `/handoff/resume` 才能免确认同步或重新登记。这样手表清数据/丢密钥后可重新绑定。拒绝/超时/错误要回给手表，手表提供重试与手动登录出口。
- 批准时若插件 host access token 过期，`EnsureFreshAccessToken` 会持插件相同的队列锁 `server-credentials.json.refresh-lock` 调 `/api/v1/auth/refresh`，写回 `server-credentials.json` 并更新 `.ds-harness-remote-migration/authorization/servers/<hash>/<role>/generation.json`。**不要绕过锁自行刷新，也不要把 token/refresh token/私钥写入日志或仓库**。`.NET Framework` 必须显式开启 TLS 1.2。
- 绑定成功后手表用专属 client 凭据直连 remote 插件，助手不转发会话流量。`/resume` 的 `reissue=true` 会用新 X25519 公钥再次 `register-owned-role` 并发放新 client 凭据；`reissue=false` 仅同步主机元数据。
- 助手只保留托盘与确认弹窗；`--background` 启动隐藏，`--no-prompt` 仅用于自动化验证。关闭窗口收进托盘，不是退出。

## 电脑文档与启动

- 对话内文件在截断前提取，`present`、`present_files` 与无正文附件在两种会话视图都要可见。相对路径用会话 cwd 解析，阅读返回时复用原页面和滚动位置。只有 HTTP(S) 可交给浏览器。

- 文档阅读组件随桌面构建复制到助手旁的 `documents/`，运行条件见 [README](README.md#电脑文档)。`Documents` 经 `/api/documents` 使用独立的加密终端流，目录和文件名仅作为 JSON 数据传递。不得改变原会话文件白名单。桌面组件仅操作临时副本，退出阅读时关闭专用终端。
- 启动预览按主机和客户端隔离，注销清空。首屏由首个读请求建立连接，首屏复用会话快照附带的状态，缺失时由定时刷新补齐。事件订阅异步进行，恢复普通会话不等待全量列表。计时日志 `DshStartup/first_sync_ms` 从 Activity 创建到首个联网结果提交显示，不包含仅展示缓存的情况。

- 时间线只读 `session/projections.values.timeline`，按子节点的 `timeShare` 加权，排除 retired。上下文页的可见历史与文件仅指手表已加载内容。

## 手表端 remote 流程

- `Store` 中 `remoteAccount` JSON 保存 serverUrl、client deviceId/accessToken/refreshToken/过期时间、账号、X25519 私钥/公钥、bindingSecret/watchId/helperHostId。私钥只留手表本地，不写日志。`RemoteAccount.setTokenListener(this::saveRemoteAccount)` 保证令牌轮换立即写回。
- `onCreate`：当前设备是有效 remote 主机则直接进会话或列表；否则找任意有效 remote 主机（有账号时）切换；再否则 `startRemoteImport(true)` 自动发现。不得回退到旧中继配对页。
- `startRemoteImport` 用 `Discovery` 找交接助手；优选 `remoteHelperHostId` 匹配账号。无绑定密钥→本地生成 X25519 密钥对、`/handoff/request`、轮询 `/handoff/result`（电脑确认）；已有绑定密钥→先尝试 `account.ensureAccessToken()`，有效则 `/handoff/resume reissue=false` 同步 host 元数据，失效或账号不存在则生成新密钥并 `reissue=true`。`resume` 返回“尚未在电脑上确认”时回退到首次绑定流程。
- 首次批准结果保存专属 client 凭据与绑定密钥，并 `store.rememberRemoteHost(...)`。同步/导入完成后必须清理旧的非法页面标记、关闭旧 bridge、重建当前 remote 设备；`showSessionList()` 清 `onRemotePage`，设置/远程页清 `onFilePage/onSubagentPage/onPlanPage/editing`。
- 设置页只展示 remote 入口；`logoutRemoteAccount` 必须清本地账号 JSON、remote 设备、绑定字段、关闭 bridge。手动登录成功要清空旧绑定字段，避免和旧绑定混用。
- 文件页/子任务/计划页/终端等页面标志与列表刷新遵循既有 `onListPage()` 约束：任一子页打开时都要把其它标志和 editing 置好，否则定时刷新会覆盖当前页面。
- 终端输入、输出、重命名等均以同一 `RemoteBridge` 请求入口调用，不要在界面层直接拼 WebSocket。

## 加密与 RemoteBridge 协议

- `common/src/main/java/cn/dsh/remote/` 是手表共用的加密实现；当前只用于手表，但保持独立于 Android API，可在桌面 JVM 测试。
- **Noise 发送必须串行**：`RemoteConnection.sendSecure` 用 `sendLock` 包住加密与发送；Noise 的发送 nonce 必须与实际发送顺序一致，否则并发调用会出现 `invalid tag` 并断开连接。
- `Responses > 4 MiB`（如 `session/events`）必须走 `harness.remote.call` → `RESPONSE_TOO_LARGE` → `harness.remote.transfer.open/chunk/commit/read/close`；不要在 `RemoteBridge` 里自己绕过分块逻辑。实测几百步会话在 JVM 测试里 10+ 秒可正常返回；大响应与终端/事件流并发时由 `sendSecure` 锁保证顺序。
- `session/follow` 首屏请求最近 8 条消息并复用快照中的 projections。`session/events` 翻页与缺序修复使用 40 条，上一页传 `throughSeq`，响应读取 `cursor`。当前电脑端 `session/page` 返回 `gateway/invocation-unavailable`。
- 前台会话的 `SessionFeed` 经 `session/follow` 获取快照和增量，按游标去重，缺序、历史替换及流不可用时用 `session/events` 补齐。大帧的 `transfer` 描述符需在独立线程读取并在交付后关闭，禁止阻塞收包线程。`$events` 的 `emit/api-session/status` 在编辑期间也更新运行状态。
- 会话页按失效版本、会话、翻页游标及最新序号缓存，最多 4 页。`sessionPageLock` 串行分页，写操作以 `invalidateSessionPages()` 递增版本，不等待在途分页。可用地址取自已知会话，普通刷新不依赖全量列表。
- 普通消息走 `session/prompt`，可续聊子任务走 `subagents/prompt`。同一条消息断线重试保留 requestId 和投递方式，明确拒绝时保留输入。模式和权限经桥接归一后均按 id 读取。
- `MainActivity.loadSession` 用 `sessionRequestId` 保证同一会话同一时刻只发一个 `/api/session`；实时更新合并触发刷新，4 秒 ticker 兜底检查 projections，但不会叠加第二个分页传输。沉默刷新失败时不要清空当前画面，非沉默的 `RATE_LIMITED` 显示「电脑端请求太频繁，请稍后重试」。
- `RemoteConnection.harnessCall` 对可重试的 `RATE_LIMITED` 做最多 4 次线性退避（700ms、1400ms…）并整次重做；**分块 `commit` 遇到 `RATE_LIMITED` 后旧 `transferId` 已被消费，不能原样重发 commit，必须重开整次分块请求**。
- `RemoteConnection.connect` 失败必须抛异常；`RemoteBridge.connect()` 在 `lock` 内幂等，先 `account.ensureAccessToken()`，遇到 `AUTH_INVALID` 可刷新一次。`Api.remoteRequest` 首次无连接时也会懒连接。
- 事件流：`harness.remote.stream.open` 的 `payload:{args:{}}`，监听 `RemoteBridge.Callback.onEvent`：
  - `payload.event == "harness.remote.frame"`：按 `streamId` 区分 `$events`、各终端流与临时 `workspace/follow` 流；
  - `$events` 的 value 类型：`ready`（保存 clientId）、`waterfall`（`user-questions/request` / `approval/request`）、`cancel`；
  - 回答/审批必须用同一事件流的 clientId 调 `$events/result`；回答 value 为 `{answers:[{id,selected,custom?}]}`，审批 value 为 `"allowed-once"` 或 `"rejected"`；事件流关闭 1.5 秒后重连。
- 新建会话：`session/create {request:{workspaceId 或 cwd, agentPreset?}}`。remote 插件未放行 `workspace/list`，工作区用 `workspace/follow` 临时流的首帧 `baseline` 取得；没有 `workspaceId` 时可传已知项目路径作 `cwd`。模式列表用 `agentPresets/list`，切换用 `agentPresets/select {agentId, agentPreset}`，Host 在第一轮开始后会锁定模式；权限目录用 `permissionPresets/catalog`，切换走 `commands/execute {agentId, line:"/permission <preset>"}`（插件未放行 `permissionPresets/set`）。创建时选的权限在 `session/create` 后立即按该命令应用。
- 终端：创建 `terminal/create {agentId:sessionId, request:{id,cols,rows}}`；打开 `endpoint:"terminal/follow"` 的流参数 `payload:{args:{agentId,id,attachmentId}}`；snapshot 用 `screen` 整屏重绘，output 用 `data`，state 更新 writable/info；关闭先关流再 `terminal/close`。输出同时提供 `next/nextSeq` 与 `frames[{seq,kind,data}]`。
- DSH 原生参数名不能猜：
  - `workspaceFiles/list`：`{workspaceFileScopeId: sessionId, path: "."}`；返回 value.entries；
  - `workspaceFiles/read`：`{workspaceFileScopeId, path, range:{offset:1,length:255*1024}}`；**offset 从 1 起**，缺 range 或 offset=0 会报错；
  - `session/events` 地址：普通 `{kind:"session",sessionId}`；子代理 `{kind:"subagent",parentSessionId,childSessionId,mode}`；
  - `session/list` 在 RPC 参数顶层传 `archivedFilter: "active"`，args 用 `{_request:{}}`。在标准化前排除 Mnemon 内部任务，普通子任务只用于子任务入口。手表按最近 5 个工作区返回首屏，`/api/sessions?all=1` 复用索引展开全部，结果 item 内 `projections.values` 投影含计划/目标/待办/inbox/usage 等；当前会话投影由 `session/projections {request:{sessionId}}` 取得，包含最新 `asOfSeq`；
  - 文件页安全边界由 remote 插件按会话工作目录（`workspaceFiles`）控制；`/api/files` 作用是列目录，默认 path 用 `"."`；不存在会话工作目录时返回错误，不要假装空列表。
- `RemoteBridge` 保持中继风格接口给上层：`/api/status,sessions,workspaces,session,subagents,models,modes,permissions,send,cancel,create,answer,approvals,approval,session/rename,session/queue,session/mode,session/permission,model,files,file,documents,timeline,terminals,terminal,terminal/output`。所有未支持路径抛 `NOT_SUPPORTED`，不要静默成功。
- `/api/identity` 与 `/api/pair*` 是旧中继路径，remote 设备不走它们；`syncPublicAddress` 必须跳过 `remote://`。

## 已验证事实（JVM 端到端，2026-12-16）

- 发现→请求→批准→`registered` 客户端→直连 remote 插件：真机首次导入成功，能拉取会话列表。
- 创建/重命名/选模型/发送消息（临时会话）成功收到助手回复并产生 usage；终端创建/输出/输入/关闭成功；`/api/files` 与 `/api/file` 修复后能读取工作目录内文件（`RemoteHandoff.cs` 的 range/path 规则）。
- 临时自测会话已归档；测试用交接助手与测试绑定不属于最终状态。

## 界面硬约束（仍适用）

- 圆屏安全区由 `WatchUi.page()` 统一留边，不要在各页自算边距；主题色用静态字段统一切换；按钮用自绘 `TextView`。
- 会话刷新由事件与定时器驱动；编辑/答题时置 `editing=true`；所有列表回调先判断 `onListPage()`；进入新页调 `resetScroll()`；同一页面刷新保留滚动位置。
- 左滑菜单/右滑返回方向不能反；工具步骤分组、思考折叠、模型三级选择、分组方式等规则不要回退。操作菜单状态只以 `menuOverlay` 为准，`dismissMenu` 和 `render` 立即释放，不能依赖退出动画结束回调清状态；会话菜单下的模型、用量、模式、权限等子页都要绑定右滑回会话、左滑开菜单。
- 文件页先用会话响应里的 `files`（路径来自工具步骤），打开时把 `session` 与绝对路径传 `/api/file`；不要把白名单放宽为任意路径。
- Markdown 用 `Markdown`，代码用 `CodeView`，不要混用；查看设备上的真实截图时注意 `adb exec-out` 在 PowerShell 重定向可能损坏 PNG，改用 `adb shell screencap` + `adb pull`。

## 排障与收尾

- 不要打印或提交真实 token、refresh token、私钥；日志中只记录事件和错误消息。
- 如果真机暂停/移除，只做不接触手表的电脑端验证，并在汇报中明确“真机待重新接回后复核”，不得声称全部完成。
- 临时测试文件、构建副本和测试存档在收尾时清理；保留最终 `dist/DSH手表.apk`、`dist/DSH中继/DSH中继.exe`（以及当前需要的绑定数据）与文档。
- 用户在 2026-12-17 要求暂不做真机测试、只安装最新版程序：安装后不要启动应用、截图或做真机交互验收；修改只能靠电脑端 JVM harness 与构建验证。
