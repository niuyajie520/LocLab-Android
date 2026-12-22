# 校园跑专属模式：审查结论与测试记录

## 1. 审查结论

### LocLab-Addons-123（模块一、二）
已在 `ADDONS_REVIEW.md` 中审查并接入，本次复核结论不变：
- **安全隔离**：云同步凭据用 KeyStoreCipher 加密，存在私有偏好里，不进 Xposed 可读的桥接文件。
- **备份对齐**：BackupMerger 和导入共用 BackupJsonCodec 的判重规则。本次给备份加了可选的 `extras`（校园跑方案、个人步态模板），老版本导入时忽略。
- **DB v2→v3**：软删除列 + 7 天回收站，迁移有 DatabaseMigrationTest 覆盖。
- **零阻塞热路径**：CellTowerResolver 不在 Hook 线程上做网络 / 磁盘 IO。
- **传感器 / R8**：`xposed.**` 整包 keep；`run.*` 由被 keep 的代码直接引用，R8 改名前后一致，不需要额外规则。

### LocationSpoofer 3.0.1（GPL-3.0，参考实现）
移植了 MotionRealism、GaitTemplate、暂停回走、计步事件推送四部分，改动如下：

| 参考实现的问题 | LocLab 的处理 |
|---|---|
| 加速度计整值替换，屏幕方向被锁死 | 只叠加动态分量，重力方向保持真实 |
| 每个事件 new `java.util.Random` | 按步序号做确定性哈希噪声，零分配 |
| 起步没有加速段，t≈0 时距离可能为负 | 指数起步 + 噪声同步收敛，速度恒 ≥ 0 |
| 静止手机上 on-change 计步传感器不回调 | StepEventPump 在监听器自己的 Handler 上推送合成事件 |
| 折线拐角处侧向偏移会跳变 | 用 ±4 m 弦方向求法线；往返在折返点 4 m 内把偏移收到 0 |

LocLab 已有的能力直接复用：`isFromMockProvider` 清除、卫星数 / usedInFix 改写、有界 AR(1) GPS 漂移。

## 2. 设计要点
- App 按 CampusRunEngine 计算位置，每段运动生成一个 `RunMotionSpec`（段起点时间做种子、基准速度和步频、拟真档位、起步步数），写进桥接。
- 每个被 Hook 的进程在事件时刻用同一个 spec 解析计算 `stepsFloat`：计步器的整数步、加速度波形的冲击峰、里程三者一致，跨进程结果相同。
- 暂停后摇杆接管；继续时以 1.4 m/s 走回暂停点，再从原里程接着跑。

## 3. 测试记录（2026-12-21）
- `./gradlew clean testDebugUnitTest assembleRelease lintRelease --warning-mode all`：BUILD SUCCESSFUL，194 个测试全部通过，编译警告 0，lint 错误 0。
- 新增测试：MotionRealismTest (8)、GaitTemplateTest (5)、CampusRunEngineTest (7)、CampusRunIntegrationTest (8)。
- 模拟器（API 30，NOROOT 模式）：
  - 放置 400 米跑道 → 自动识别为闭环，每圈 399 m；
  - 配速 / m/s 双向换算一致（2.90 m/s ↔ 5'45"）；
  - 300 m 目标：自动到达，缓行 40 m 后停下，333 步，速度归 0；
  - 暂停 → 里程保持 → 继续后平滑加速，步数接续；
  - 步态向导：倒计时、20 秒录制、静止设备给出「没找到稳定的步伐节奏」；
  - 英文 / 中文、浅色 / 深色界面检查；停止模拟后服务退出，FATAL 0，ClassCastException 0。

## 4. 未验证 / 待真机确认
- 小米 9（ROOT + LSPosed，R8 正式签名包）上：Xposed 生效、SELinux Enforcing、GPS + 计步器 + 加速度计 + 气压计同步、停止后 `[mock]: 0`。
- StepEventPump 在各 ROM 上反射构造 SensorEvent 是否成功（失败时自动关闭推送，只保留对真实事件的改写）。
- 进程被杀后校园跑不会自动恢复；暂停期间摇杆走动的步数按距离折算。
