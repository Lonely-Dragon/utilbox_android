# UBox 便捷功能清单

本文档记录项目中已实现的便捷性功能，避免后续重构时丢失。

## OCR 识别相关

### 1. 36 秒完播兜底
- **位置**: `ScreenCaptureService.kt` → `replayTimeoutRunnable`
- **逻辑**: 观看满 36 秒仍未检测到视频重播（完播），按完播处理，触发上滑切到下一条
- **常量**: `REPLAY_TIMEOUT_MS = 36_000L`
- **触发**: `scheduleReplayTimeout()` 在每条视频开始时计时，上滑后重新计时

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
- **位置**: `ScreenCaptureService.kt` → `replaySwipeRunnable`
- **逻辑**: 检测到视频重播（完播）或 36 秒兜底触发后，延迟 2 秒上滑切到下一条
- **滑动方式**: `requestSwipeUp()`（CENTER_UP 模式）

### 5. 直播间降频 OCR
- **位置**: `ScreenCaptureService.kt` → `handleFrame()`
- **逻辑**: 快手模式下，每 3 秒才跑一次全屏 OCR 检测「进入直播间」/「短剧」，其余帧只做指纹检测
- **常量**: `LIVE_ROOM_OCR_INTERVAL_MS = 3_000L`, `LIVE_ROOM_OCR_SCALE = 0.4f`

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
- **位置**: `ScreenCaptureManager.kt` → `deliveryTimeout`
- **逻辑**: 静止画面下队列为空时，3 秒超时强制复位 capturing 状态，防止永久卡死
- **常量**: `FRAME_TIMEOUT_MS = 3_000L`

### 12. 取消在途取帧请求
- **位置**: `ScreenCaptureManager.kt` → `cancelPendingRequest()`
- **逻辑**: 关闭定时识别时主动取消在途取帧，防止旧帧回调触发 OCR

## 状态追溯相关

### 13. 持久化状态日志 StateLog
- **位置**: `util/StateLog.kt`，挂钩无障碍/悬浮窗/截屏服务的生命周期、权限跃迁、任务启停、每次自动滑动派发、截屏授权结果
- **逻辑**: 关键状态事件追加写到 `/sdcard/Android/data/com.sakura.ubox/files/logs/ubox-state.log`（512KB 轮转），进程被强杀也不丢；弥补 logcat 缓冲小、现场易失的问题
- **文档**: 权限状态模型、故障模式与查看命令详见 `docs/开发文档.md` §2/§4/§5/§6
