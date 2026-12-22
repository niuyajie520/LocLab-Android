# LocLab-Addons-123 审查结论与接入说明

审查范围：`INTEGRATION.md`、`addons/` 下 14 个源文件、5 个测试，逐项对照 LocLab-Android 2.0.0（feat/v2-unified）。
结论：三个模块的方向都对，但**不能原样接入**，下面的问题都已在接入时修掉（✅ = 已修）。

## 1. 安全隔离

| 项 | 发现 | 处理 |
|---|---|---|
| 存储位置 | `CloudSyncConfig` / `CellDataConfig` 用独立的 `MODE_PRIVATE` 文件，不在 `loclab_prefs`，也不在 Xposed 可读的 `loclab_xposed_bridge` / root JSON 里，方向正确 | 保留独立私有文件 ✅ |
| 两套加密 | `SecretBox` 和 `AiConfig` 各写了一遍 Keystore AES-GCM，`SecretBox` 没 `setKeySize(256)`，密文格式还多一个 IV 长度字节 | 抽成 `util/KeyStoreCipher`（AES-256-GCM，IV12+密文），`AiConfig` 改用它，**格式与旧版逐字节一致**，已存的 AI Key 无需迁移；扩展包用独立别名 `loclab_secret_key` ✅ |
| WebDAV 明文 | App 开了 `usesCleartextTraffic`，`http://` 地址会把 Basic 认证明文发出去 | 只允许 `https://`；`http://` 仅限局域网/本机地址（NAS 场景） ✅ |
| OpenCelliD Key 拼 URL | `key=$apiKey` 未编码，异常信息可能带出完整 URL | 改用 `HttpUrl.Builder` 编码，错误信息不含 URL ✅ |
| Gist 可见性 | “私有 Gist”实为 secret gist，拿到链接的人都能看 | 界面上明确提示“知道链接的人可见，含位置历史” ✅ |

## 2. 备份格式与合并（问题最多）

- ❌ **数据丢失**：`syncWithLocal` 里 `pull()` 只要失败（断网、401、超时）就当“首次同步”直接推本地，**覆盖云端**。
  → 拉取结果改成三态 `Found / Empty / Failed`：只有“文件不存在 / 空文件 / 还没有 Gist”才算首次同步，其余失败一律中止、不推送 ✅
- ❌ **另造一套 JSON 合并**：`BackupMerger` 手写 JSONObject，判重规则和 `BackupJsonCodec.newItemsOnly` 不一致：
  路线不比较途经点（同名同起终点、途经点不同会被当成重复丢掉）、Wi-Fi 只比 BSSID、地点名转小写、快照按 4 位小数取整。
  → 改成类型化合并：两边都用 `BackupJsonCodec.decode` 解码 → `newItemsOnly` 判重 → 写库 → 重新 `encode` 推送，字段与本地导入导出 100% 一致 ✅
- ❌ **删了又回来**：没有墓碑，本机删掉的条目下次同步会被云端副本加回来。
  → 判重时把**回收站里的条目也算“已有”**，推送时只推未删除的，云端副本随之消失 ✅（回收站清空 7 天后，若另一台设备仍有该条，会再同步回来——已在文档说明）
- SAF：
  - Google Drive 等提供方不支持 `"wt"` 模式时直接失败 → 依次尝试 `wt / rwt / w` ✅
  - 单文件为空（新建文件首次同步）原来会走“拉取失败”分支 → 现在识别为 `Empty` ✅
  - 持久权限丢失 → 返回 `NO_PERMISSION`，界面提示“重新选择位置” ✅
  - 文件夹模式找不到 `loclab_latest.json` 时会退而读最新的历史文件 → 保留，但历史文件也没有时返回 `Empty` 而非异常 ✅
- 同步结果文案原来是写死的英文 → 全部改为 en/zh/ar 字符串资源 ✅

## 3. 数据库 v2→v3 软删除

- 扩展包只给了 `ALTER TABLE` 语句，主工程里所有查询都没过滤。接入时逐个改：
  `getAll*`、`get*ById`、搜索、`countHistoryItems`（缓存清理页的计数）、`trimLocations`（历史上限只算未删除的）、`readBackupBundle`（导出/云同步只含未删除）✅
- `delete*` 改为软删除；“清理缓存 → 已保存的历史”仍是**彻底删除**（含回收站），这是用户主动清空 ✅
- SQLite 没有 `ADD COLUMN IF NOT EXISTS`，重复执行会报 duplicate column → 迁移前用 `PRAGMA table_info` 检查列是否已存在 ✅
- 启动时异步清理超过 7 天的回收站条目（IO 线程，不阻塞启动）✅
- 套用中的环境快照被删除后自动取消套用（原逻辑保留）✅

## 4. 网络与热路径

- ❌ `HybridCellResolver.resolve` 是 suspend，里面直接查 SQLite + 发 HTTP；而主工程算基站的地方（`RootHookBridge.syncStateToRootConfig`）是**每次位置 tick 同步调用**的。
  → 新的 `CellTowerResolver`：tick 里只查内存缓存（约 500 m 网格），没命中立即用合成基站，同时在后台协程预取离线库/OpenCelliD，下一次 tick 生效；同一网格同时只发一个请求 ✅
- OpenCelliD `getInArea` 要求 BBOX ≤ 4 km²，原 `radiusDeg=0.012`（约 6 km²）会被 API 拒绝 → 改为 0.008 ✅
- 离线库/在线结果只用 **LTE** 且 CI ≤ 28 位的记录（Hook 端构造的是 `CellInfoLte`，NR 的 36 位 CI 放不进 `Int`）；国内按设置里的运营商过滤 MNC，选不到就回退合成，保证和 SIM 伪装一致 ✅
- “快照优先”这一层主工程已经有（桥接里的 `env_cells` 优先于合成基站），解析器不再重复处理 ✅

## 5. Xposed / R8

- `AccelerometerHooks.installStandalone` 会和现有 `dispatchSensorEvent` Hook 重复挂钩 → 删掉，只保留 `applyToSensorEvent`，由 `GnssAndSensorHooks` 调用 ✅
- 原实现**整个替换**加速度值：手机姿态被锁死成固定角度，转屏、摇一摇、计步算法都会异常。
  → 改为**叠加**：真实重力方向保留，只在移动时（速度 ≥ 0.25 m/s）叠加步态波形；静止时完全不改 ✅
- 关闭时零副作用：`mock_accel` 默认关，Hook 里先判断开关再查传感器类型；每个事件零分配（原地写数组，传感器类型用已有缓存）✅
- R8：`-keep class com.loclab.freelocation.xposed.** { *; }` 已覆盖 `AccelerometerHooks`；步态合成器在同一 dex 内调用，混淆无影响 ✅

## 6. 风格

- 硬编码英文结果文案 → 字符串资源 ✅；`TrashManager` 写死表名 → 用 `LocLabDatabase.TBL_*` ✅
- 用 `SimpleDateFormat(..., Locale.US)` 生成文件名，没问题；`DocumentFile.listFiles()` 在大目录上较慢，只在用户点“同步/历史”时在 IO 线程调用 ✅
- `OfflineCellDatabase` 改用预编译 `SQLiteStatement` 批量插入，支持直接导入 `.csv.gz` ✅

## 7. 设计上的调整

- 云同步只同步数据库里的用户数据（地点/路线/Wi-Fi/目标 App/快照），**不同步任何设置和密钥** ✅
- 本地同步记录（最近 20 次，时间/方式/结果）+ 云端历史版本列表，合并在“同步历史”里查看 ✅

## 8. 接入结果

| 提交 | 内容 |
|---|---|
| `feat(addons/sync)` | 云同步（SAF / WebDAV / Gist）、7 天回收站、DB v3 软删除 |
| `feat(addons/cell)` | `CellTowerResolver`：快照 → 离线库 → OpenCelliD 在线 → 合成；tick 只读内存缓存，后台补查 |
| `feat(addons/accel)` | 加速度计步态：叠加式、只在速度 ≥ 0.25 m/s 时生效，开关默认关，姿态三选一 |

验收：`clean testDebugUnitTest assembleRelease lintRelease` 0 编译警告、166 个单测全过、lint 0 error；
模拟器上 v2→v3 升级数据完整、软删除/恢复、SAF 文件与文件夹同步、WebDAV http 拦截与连不上的报错、
离线基站导入/生效/清空、加速度开关都无崩溃（FATAL 0）。Xposed 侧（加速度、真实基站进 Hook）需要在 root 真机上验证。
