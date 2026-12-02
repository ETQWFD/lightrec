# 轻录 LightRec

一个**极轻量**的 Android 录屏工具：50KB 安装包、硬件编码、不吃内存、不卡顿、画质高、体积小。

作者：**etc** · 开源协议：MIT

---

## 它解决什么问题

很多录屏软件（包括系统自带）在录游戏时会明显掉帧、发热、占用几百 MB 内存，录出来的文件还又大又糊。原因是它们在软件层面反复抓帧、做格式转换、缓存整段视频。

轻录完全走系统硬件通路：

```
屏幕 → VirtualDisplay → MediaCodec(H.264 硬编 Surface) → MediaMuxer → MP4
                          ↑ 手机里的硬件编码器，零 CPU 拷贝
```

- **不缓存整段视频**，编码一帧写一帧，内存占用稳定在 30MB 左右，录 1 小时和录 1 分钟一样流畅
- **硬件 H.264 编码**，码率可调（2–20 Mbps），1080P30 默认 8 Mbps，画质好且体积小
- **音画同源**：内部声音（AudioPlaybackCapture）+ 麦克风（AudioRecord）在内存里混音成一条 AAC 轨，不会出现两条音轨对不齐

## 功能

| 功能 | 说明 |
| --- | --- |
| 悬浮窗 | 开录后右上角出现胶囊控制条：计时 / 暂停·继续 / 麦克风开关 / 停止，可拖动，位置会记住 |
| 下拉快捷开关 | 通知栏快捷设置里有「轻录屏」，一拉就能开录，不用找 App |
| 暂停 | 暂停期间不计时、不录画面，恢复后时间轴无缝衔接（不是简单的冻结画面） |
| 麦克风 | 随时开关。**无论开关，手机内部声音都会录进去**；关掉只是不录你说话 |
| 画质 | App 内可调：分辨率（原始/1080P/720P/480P）、帧率（24/30/60）、视频码率、音频码率 |
| 权限 | 缺什么给什么：悬浮窗、麦克风、通知、安装未知应用，每一项都有跳转按钮 |
| 自动更新 | 只在你**息屏充电、手机闲置**时后台检查并静默下载，绝不打断使用；下载完发一条通知，点一下即安装 |
| 保存 | 存到「相册 / 影片 / 轻录」，录完即可在相册里看到 |

## 安装

1. 下载 `LightRec-1.0.0.apk`
2. 安装后打开，依次授予：悬浮窗 → 麦克风 → 通知（可选：安装未知应用）
3. 点「开始录屏」或在通知栏快捷开关里点「轻录屏」

需要 Android 8.0（API 26）及以上；内部声音录制需要 Android 10（API 29）及以上（更低版本只能录麦克风）。

## 从源码构建

```bash
export ANDROID_HOME=/path/to/android-sdk   # 需要 platforms;android-34、build-tools;34.0.0
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

签名用仓库内 `signing/lightrec.jks`（口令 `lightrec2026`，别名 `lightrec`）。这是个人项目自用密钥，仅用于保证「覆盖安装」时签名一致，请勿用于其他用途。

## 工程结构

```
app/src/main/java/com/etc/lightrec/
├── RecorderEngine.java      # 核心：MediaProjection + MediaCodec + MediaMuxer + 混音
├── RecordService.java       # 前台服务、通知栏控制、文件落盘
├── FloatingOverlay.java     # 右上角悬浮控制条
├── QsTileService.java       # 下拉快捷开关
├── CaptureRequestActivity.java  # 快捷开关拉起时的透明授权页
├── MainActivity.java        # 主界面：权限 / 画质 / 更新
├── UpdateChecker.java       # GitHub Release 检查与静默下载
├── UpdateJobService.java    # 空闲 + 充电才执行 JobScheduler
├── ApkProvider.java         # 只暴露缓存里的安装包给系统安装器
└── RecState.java / Prefs.java / RecConfig.java / AppInfo.java
```

## 更新机制

- 版本号来自 GitHub Release 的 tag（如 `v1.0.1`）
- `JobScheduler` 周期任务，约束：**设备空闲 + 正在充电 + 电量不低 + 有网络**，即「用户不用手机的时候」
- 检查到新版本后在后台下载到缓存，完成后发通知；点击通知进入系统安装器
- 升级完成后自动清理旧安装包

## 更新记录

### v1.0.1
- **修复视频时间轴错乱**：部分机型（如 Android 10）MediaCodec 输出的时间戳比真实时间小 1000 倍，导致整段视频被压成 0.4 秒、播放只有开头闪一下。现在按「真实时间 / 编码器时间」自适应校正，正常机型不受影响。
- **修复下拉快捷开关**：点磁贴不再把主界面带到前台，只弹系统的录屏授权；授权页改为独立任务栈。
- **优先使用硬件编码器**，并支持分辨率/帧率逐级降级，低端机不再掉到软编。
- **麦克风源自动降级**（MIC → VOICE_RECOGNITION），麦克风不可用时明确提示。
- 通知栏与悬浮窗显示实时音量；录完若全程无声，会提示原因。
- 主界面「停止录屏」按钮的计时改为每秒刷新。

### v1.0.0
- 首个版本。

## 已知边界

- 部分 App 主动声明了「不允许被录制」（`ALLOW_CAPTURE_BY_NONE`），这类 App 的内部声音录不到，这是系统限制
- 录制过程中旋转屏幕，画面比例保持不变（建议锁定方向录制）
- 通话声音属于受保护音频，系统不允许录制

## License

MIT © etc
