# UBox 便捷功能清单

本文档记录项目中已实现的便捷性功能，避免后续重构时丢失。

## OCR 识别相关

### 1. 72 帧完播兜底
- **位置**: `ScreenCaptureService.kt` → `handleFrame()` 帧计数
- **逻辑**: 取满 72 帧（500ms 节拍下约 36 秒，与原 37 帧/1 秒语义一致）仍未检测到视频重播（完播），按完播处理，触发上滑切到下一条
- **常量**: `REPLAY_FRAME_LIMIT = 72`（计数 `replayFrameCount`，每条视频上滑后清零）
- **分类标注**: 兜底触发前跑宽松救援扫描 `VideoEndDetector.rescueScan()`（窗口内距离 ≤55 的同间隔帧对聚类扫描），StateLog 区分「疑似循环（指纹不稳漏判）」与「无循环证据（长视频/内容变化大）」

### 2. 识别到「进入直播间」自动上滑
- **位置**: `ScreenCaptureService.kt` → `swipeUpForLiveRoom()`
- **逻辑**: OCR 识别到「进入直播间」文字时，延迟 12 秒后上滑跳过
- **滑动方式**: `requestSwipeUpBottomUp()`（BOTTOM_UP 模式，幅度小，避免误点按钮）
- **常量**: `OCR_PROMPT_SWIPE_DELAY_MS = 12_000L`

### 3. 识别到「短剧」自动上滑
- **位置**: `ScreenCaptureService.kt` → `swipeUpForShortDrama()`
- **逻辑**: OCR 识别到「短剧」文字时，立即上滑跳过
- **滑动方式**: `requestSwipeUpBottomUp()`（BOTTOM_UP 模式）

### 4. 视频播完自动上滑
- **位置**: `ScreenCaptureService.kt` → `ReplayPipeline`（判定线程 UBoxReplayDetect → 帧线程清窗 → 动作线程 UBoxReplayAction）
- **逻辑**: 检测到视频重播（完播）或 72 帧兜底触发后，清空指纹窗口并立即上滑切到下一条（无延迟）
- **滑动方式**: `requestSwipeUp()`（CENTER_UP 模式）

### 5. OCR 每秒识别：每 2 帧一次 + 专用线程
- **位置**: `ScreenCaptureService.kt` → `handleFrame()` / `OcrWorker.kt`
- **逻辑**: 帧线程每帧只做指纹；OCR 每 2 帧一次（2fps 取帧节拍下约 1 秒，与改造前 1 秒/帧的识别频率一致）把降采样 Bitmap 移交专用 OCR 线程（UBoxOcr）识别「进入直播间」/「短剧」——全屏 OCR 耗时 ~500-700ms，2fps 下每帧都做会让 OCR 线程满载积压丢帧；弹窗通常持续数秒，1 秒频率足够检出
- **常量**: `LIVE_ROOM_OCR_SCALE = 0.4f`

### 6. 取消识别失败修复
- **位置**: `OcrState.kt` / `ScreenCaptureService.kt` / `ScreenCaptureManager.kt`
- **逻辑**: 关闭定时识别时，兜底清掉「识别中」状态，取消在途取帧请求，防止旧帧回调覆盖新状态

## 悬浮窗相关

### 7. 日志面板只显示 1 秒
- **位置**: `FloatingWindowService.kt` → `toggleLogPanel()`
- **逻辑**: 点击「日志」按钮后显示 1 秒自动隐藏
- **常量**: `LOG_PANEL_SHOW_MS = 1_000L`

### 8. 悬浮窗拖动时暂停取帧
- **位置**: `FloatingWindowService.kt` → `suspendCaptureBriefly()`
- **逻辑**: 展开动画/拖动期间短暂暂停后台截屏取帧，把 CPU/图形带宽让给动画

## 权限与启动相关

### 9. 无障碍权限自动恢复
- **位置**: `AccessibilityPermission.kt` → `markEnabled()` / `tryRestoreSilently()` / `ensureEnabledOnStart()`
- **逻辑**: 服务真正连上或检测到已启用时，立即把「曾启用」落盘；进程冷启动（`UBoxApplication.onCreate`）与 MainActivity 启动时，若当前丢失但曾启用过，先静默写回系统设置（需要 WRITE_SECURE_SETTINGS），由系统自动重连无障碍服务；只有静默恢复失败才通知 UI 引导用户手动开启。不改变系统「强杀会摘除无障碍服务」的硬限制，恢复正常只需应用自身重启、无需用户再点开关。

### 10. 上滑方向配置
- **位置**: `read_vedio.kt` → `SwipeMode`
- **模式**: `CENTER_UP`（中心上滑）、`BOTTOM_UP`（底部上滑，幅度小）、`RIGHT_LEFT`（右滑）
- **用途**: 不同场景使用不同滑动方式，避免误触

## 取帧管理

### 11. 取帧超时兜底
- **位置**: `ScreenCaptureManager.kt` → `captureWaitTimeout`
- **逻辑**: 取帧请求等不到新帧时，3 秒超时放弃请求并上报帧饥饿（节流 Log.w + 每轮首次写 StateLog），防止永久卡死
- **常量**: `FRAME_TIMEOUT_MS = 3_000L`

### 12. 取消在途取帧请求
- **位置**: `ScreenCaptureManager.kt` → `cancelPendingRequest()`
- **逻辑**: 关闭定时识别时主动取消在途取帧，防止旧帧回调触发 OCR

## 状态追溯相关

### 13. 持久化状态日志 StateLog
- **位置**: `util/StateLog.kt`，挂钩无障碍/悬浮窗/截屏服务的生命周期、权限跃迁、任务启停、每次自动滑动派发、截屏授权结果
- **逻辑**: 关键状态事件追加写到 `/sdcard/Android/data/com.sakura.ubox/files/logs/ubox-state.log`（512KB 轮转），进程被强杀也不丢；弥补 logcat 缓冲小、现场易失的问题
- **文档**: 权限状态模型、故障模式与查看命令详见 `docs/开发文档.md` §2/§4/§5/§6

## 识别模式

### 14. 识别模式单一化（2026-12-15）
- **位置**: `ocr/OcrState.kt` / `ocr/OcrModels.kt` / `service/FloatingWindowService.kt`
- **逻辑**: 删除「游戏辅助」「视频结束检测」两种遗留识别模式及规则引擎（OcrRuleEngine/OcrAction/OcrRule）；唯一识别链路 = 快手完播检测。悬浮窗删除单次「OCR」按钮与结果弹框（OcrResultActivity 已删），径向菜单只剩：开始/停止、识别/停识别、日志、设置
- **OCR 频率**: 每 2 帧一次（约 1 秒），见 §5

### 15. 完播判定增强：两档周期扫描 + 2fps 采样（2026-12-15）
- **位置**: `ocr/VideoEndDetector.kt` / `ocr/ScreenCaptureService.kt`
- **数据依据**: 614 条 StateLog 完播事件分析——漏判集中在「指纹漂移」：真循环帧对距离 40-55、超出判定阈值（兜底救援扫出的 9 条聚类证据全为真循环）；同时存在 2s 级松散聚簇伪影（相似场景漂移、对数少距离大），须防误切
- **两档周期扫描**: 基础档（距离 ≤40、≥3 对）结果须过置信度门控 `isTrustedCluster`——距离 ≤25（紧致）、周期 >2.5s、或对数 ≥5 才信任；宽松档（距离 ≤55、≥4 对、周期 ≥3s）直接判循环，捞回漂移漏判
- **2fps 采样**: 取帧节拍 `KUAISHOU_REPLAY_INTERVAL_MS` 1000→500ms——周期扫描确认提前约 1.5 秒、每个循环相位两次采样令漂移命中更稳；`MIN_DETECT_INTERVAL_MS` 600→500（每帧都判定）；静止阈值 `STATIC_DISTANCE` 8→5（500ms 相邻帧运动减半更易相似；真冻结帧距离 0-3 仍能判静止）
- **窗口与兜底**: `HISTORY_WINDOW_MS=64s` 纯时间裁剪不变，500ms 节拍下 ≈128 帧；兜底 `REPLAY_FRAME_LIMIT` 37→72 保 36 秒语义；OCR 改每 2 帧一次（约 1 秒，识别频率不变），见 §5
