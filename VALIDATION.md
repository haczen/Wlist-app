# 1.11.3 朗读闪退真正根因修复

- 日期：2026 年 11 月 26 日
- 版本：1.11.3 / versionCode 16。安装包 `WList-1.11.3.apk`，348,382,957 字节，SHA-256 `5C069E2D486F3CE4F26217FE7C3BEC173B6CEACC1ADAAED7EE4E30B4965BE27F`，apksigner v2 验证通过。
- 背景：1.11.2 用同步锁修了 AudioTrack 并发释放，真机仍崩。拉真机崩溃日志（`adb logcat -b crash -d`）才定位到真正根因。
- 真正根因：`NoSuchMethodError: no non-static method "Lcom/wlist/mobile/AssistantNeuralSpeech$$ExternalSyntheticLambda0;.invoke([F)Ljava/lang/Integer;"`，触发点 `AssistantNeuralSpeech.java:133` 的 `generateWithConfigAndCallback`。sherpa 的 JNI 按 Kotlin `Function1` 的真实签名 `invoke(Ljava/lang/Object;)Ljava/lang/Object;` 查找回调方法；Java lambda 被 D8 desugar 成 `$$ExternalSyntheticLambda0`，只有 `invoke([F)Ljava/lang/Integer;`，**没有 `invoke(Object)` 桥接方法**——native 找不到 → JNI 抛 NoSuchMethodError → 后续 `NewFloatArray called with pending exception` → SIGABRT。每次朗读都必崩，与并发无关。
- 修复：用一个显式实现 `kotlin.jvm.functions.Function1<float[], Integer>` 的命名类 `SentenceCallback` 替代 Java lambda。命名类编译时会生成 `invoke(float[])Integer` 和桥接 `invoke(Object)Object`，JNI 能正确解析。callback 内仍检查 `stopRequested`/`destroyed`/`generation`。
- 本机检查：`build-apk.ps1` 构建通过；App 进程在真机正常启动，无崩溃日志。
- 待真机验证：发一条回复点「朗读」不再闪退；连续多条朗读不再每次重新加载；参考音色只解码一次。

# 1.11.2 朗读闪退修复与重复加载消除

- 日期：2026 年 11 月 26 日
- 版本：1.11.2 / versionCode 15。安装包 `WList-1.11.2.apk`，348,382,957 字节，SHA-256 `D7BB95ED097BF28E657991513F059731CA38BFFEC6C721910EED6570CDBF6BDA`，apksigner v2 验证通过。
- 用户反馈：①点「朗读」后加载半天直接闪退；②每次朗读都很慢，怀疑每次重新加载模型；③用了参考音色估计更慢。
- 闪退根因：`generateWithConfigAndCallback` 的回调在 sherpa native 线程跑，与 UI 线程的 `stop()`/`stopPlayback()` 并发操作同一个 `AudioTrack`。`stopPlayback` 把 `track=null` 后，回调线程仍在 `current.write(...)`，写到已释放的 AudioTrack 导致 native SIGSEGV。修复：`AudioTrack` 由 `trackLock` 同步锁保护；每次 `speak` 带 `generation` 计数，回调先检查 `generation` 和 `stopRequested`/`destroyed`，不匹配或已停则返回 0 不写；`stopPlayback` 先在锁内摘出 track 再在锁外释放，native 回调不会在释放中途阻塞。
- 重复加载根因：`reference()` 每次调都 `WaveReader.readWave` 解码整段参考 WAV，且 `referenceCache` 是实例字段——重开助手页 `new AssistantNeuralSpeech` 后又重新解码。修复：参考音频缓存改为 `static`，按"路径|文本"作 key 进程级共享；引擎本就是 `static` 单例。第一次朗读后，后续每次只做合成，不再解码 WAV、不再加载 180 MB 模型。
- UI：「停读」按钮现在同时停系统语音和神经语音（此前只停系统语音）；朗读状态文字 11sp→12sp；键盘弹出时消息区自动滚到底。
- 本机检查：`tests/check-assistant.ps1` 通过；`:app:lintDebug` 0 错误、40 条非阻断警告；`build-apk.ps1` 构建通过。
- 真机：红米 23049RAD8C（`192.168.1.44:40325`）安装 1.11.2 成功，`versionCode=15 / versionName=1.11.2`。
- 待真机验证：点「朗读」不再闪退；连续多条回复朗读不再每次重新加载；参考音色导入后只解码一次；切后台/返回朗读行为正常。

# 1.11.1 上传目录逐层选择

- 日期：2026 年 11 月 25 日
- 版本：1.11.1 / versionCode 14。安装包 `WList-1.11.1.apk`，348,382,957 字节，SHA-256 `78A0A03E0AAF967F3726BCDBD99CEA26BCB072C57E3565E0FE78151EB298802F`，apksigner v2 验证通过。
- 用户反馈：上传页「更换目录」把父目录、子目录平铺在一起（如「资源存储」「资源存储 / 逆向」），重复且难选。修正：选择器打开只列顶层目录；点带「进入子目录」的父目录逐层进入，点「使用此目录」可上传到父目录本身；没有子目录的条目直接选中。
- `FolderChoice` 增加 `parentId`、`name`、`canUpload`；`collectFolders` 保留不可上传但通向可上传后代的父目录作为导航入口，完全只读的分支不出现。上传目标与最近浏览目录分开保存（`upload_folder_id` vs `folder_id`），浏览别的目录不会在重启后悄悄改变上传位置；旧版 `folder_id` 在有效时沿用，目录被移除或失去上传资格时改选有效目录。
- 端到端：新增 `tests/mock-upload-server.py`（在 `mock-wlist-server.py` 基础上加一组父子目录：可上传父→不可上传子→可上传深层孙、不可上传父→可上传子、完全只读；PUT 只接受写到可上传路径的 ≤1 MB 测试负载，算 SHA-256 后丢弃）与 `tests/e2e-upload-folders.py`（仅允许模拟器，清模拟器 App 测试数据）。Android 37 无界面模拟器安装 1.11.1，**61 项检查全部通过**（187 秒），退出码 0。覆盖：默认目标保持；选择器只列顶层且不含平铺子目录、完全只读分支不出现；进入父目录看到「使用此目录」+直接子目录、只读子目录不出现；取消不改原目标；父目录本身可选；不可上传父目录不出现「使用此目录」但其下可上传子目录可达；继承的访客权限保持；上一级返回；三层深子目录可选；旋转后 `upload_folder_id` 保持；进程重启后 UI 恢复目标；浏览器访问别的目录不改变持久化上传目标；分享文本→上传按钮可用→PUT 发到精确嵌套路径且内容哈希一致→App 报完成；目录树缩减时旧目标回退到有效目录；无可用目标时上传按钮禁用；全程无崩溃。
- 本机检查：`tests/check-assistant.ps1` 通过；`:app:lintDebug` **0 错误**、40 条非阻断警告（与历史一致）。
- 踩坑：①AlertDialog 的 `setMessage` 会取代列表（1.10.1 起已记录，本次选择器沿用无 message、路径放 title 的写法）；②模拟器旋转后 Activity 重建触发异步重拉目录，测试在目录加载完前找按钮会误判——旋转保持改用直读 `shared_prefs` 里的 `upload_folder_id` 验证，重启保持验 UI；③横屏下 `uiautomator` dump 里目标按钮在屏幕外，测试用按当前屏幕尺寸自适应的滚动查找。
- 待真机验证：真实账号下私有目录的逐层选择与权限边界（假服务器只覆盖访客与一组固定父子权限）；真机上父目录不可上传、子目录可上传时的导航体验。

# 1.11 对话上下文（日期·天气）与神经语音提速

- 日期：2026 年 11 月 25 日
- 版本：1.11 / versionCode 13。安装包 `WList-1.11.apk`，348,541,113 字节，SHA-256 `C1D550134661A46CF3DB2BA85166CF01EABB2FF48CA7080792222CF8B54CBC27`，apksigner v2 验证通过。
- 用户反馈：①守盘助手识别不到日期和天气，天气应该能用手机定位拿到；②每次回答都要等很久才开始出声，怀疑每次都重新加载/合成神经音色。
- 新增 `AssistantContextText`（纯 JVM，可单元测试）与 `AssistantContext`（Android 侧）：
  - 日期时间永远可用，纯本地 `Calendar` 格式化：`2026年11月25日 15:17（周三）`。
  - 位置与天气需授权 `ACCESS_COARSE_LOCATION`（清单里只申请粗略定位，不做后台定位）：定位 → BigDataCloud 反向地理编码（失败退 Nominatim，再失败退经纬度）→ open-meteo 取当前温度/湿度/风速/今日最低最高。
  - 上下文行例：`现在是2026年11月25日 15:17（周三）；位置：广东省·深圳市；天气：阴，18°C（今日15~19°C），湿度62%，风速11公里/时`。
  - 注入方式：自有模型走系统提示词；站点模型在最后一条用户消息后追加「（系统信息：…）回答日期、时间、天气时请依据这些信息，不要编造。」
  - 权限被拒或网络失败不影响对话，只是没有这一段；设置菜单新增「对话上下文（日期·天气）」，显示当前上下文、状态与 `lastProblem()` 失败原因，并可手动刷新。
- 神经语音提速（不重新加载模型）：`OfflineTts` 改为进程级共享单例，打开对话页即预热；朗读改用 `generateWithConfigAndCallback` 逐句合成、边合成边 `AudioTrack` 流式写入，首句出声不再等整段合成完；内存紧张时（`TRIM_MEMORY_RUNNING_LOW`）释放共享引擎，下次朗读前重新预热；合成失败或一句未播时自动回退系统 TTS。
- 端到端：Android 37 无界面模拟器（1080×2400）安装 1.11，通过 `adb emu geo fix` 注入深圳坐标，打开「守盘助手 → 设置 → 对话上下文（日期·天气）」，对话框显示 `现在是2026年11月25日 15:17（周三）；位置：广东省·深圳市；天气：阴，18°C（今日15~19°C），湿度62%，风速11公里/时`（真机 open-meteo、BigDataCloud 均正常应答）。上一版 1.10.1 的浏览/预览/下载回归在最终包上重跑：**74 项检查全部通过**（600 秒），退出码 0。
- 本机检查：`tests/check-assistant.ps1`（含新增 `checkContextText` 日期/位置/天气文本格式断言）通过；`:app:lintDebug` **0 错误**、40 条非阻断警告。
- 踩坑：①AlertDialog 的 `setMessage` 会取代列表（1.10.1 已记录，本次设置弹窗沿用无 message 写法）；②Java 的 `HttpURLConnection` 只跟随 301/302，BigDataCloud 返回 307 会被当成最终响应，必须手动按 `Location` 跳转；③`adb emu geo fix` 只喂给已注册的监听者，不写 `lastKnownLocation`，所以定位链路必须保留「等待下一次定位回调」的路径，否则模拟器上永远拿不到坐标；④Lint 的 `MissingPermission` 不认 lambda 里的权限判断，需要把 `requestLocationUpdates` 收进显式 `catch (SecurityException)` 的方法。
- 真机侧已做的检查（红米 23049RAD8C，Android 13，Wi-Fi ADB `192.168.1.44:39961`）：1.11 安装成功，`versionCode=13 / versionName=1.11`；应用私有目录里 ZipVoice 模型齐全（`decoder.int8.onnx` 124,657,100 B、`encoder.int8.onnx` 5,570,211 B、`vocos_24khz.onnx` 54,157,409 B、`lexicon.txt`、`tokens.txt`），神经音色在真机上可用；手机网络可直连 open-meteo（返回 `weather_code=3`、`17.5°C`、`65%`、`7.7 km/h`，`timezone=Asia/Shanghai`）与 BigDataCloud（HTTP 200），天气链路在真机网络下通；已用 `pm grant` 预授 `ACCESS_COARSE_LOCATION`（用户可在系统设置里撤回），过程中无崩溃日志。
- 待真机验证：真实手机的定位授权弹窗流程与天气正确性；真机神经音色首句出声延迟（ZipVoice 模型只存在于手机私有目录，模拟器上没有模型，走的是系统 TTS 回退路径）；内存紧张时的释放与再次预热。真机当时锁屏（需数字密码/指纹），交互式验证未能进行，解锁后打开「守盘助手 → 设置 → 对话上下文（日期·天气）」即可确认。

# 1.10.1 目录选择器修正

- 日期：2026 年 11 月 25 日
- 版本：1.10.1 / versionCode 12。安装包 `WList-1.10.1.apk`，348,382,917 字节，SHA-256 `CA7E718997F8C66E4EE478EA6E05D56AF19A0C08EE872789FB6FF4CADBC2F23E`，apksigner v2 验证通过。
- 用户反馈：「切换目录」里父目录和子目录一起平铺（如「资源存储」「资源存储 / 逆向」），重复。修正：选择器只列顶层目录，子目录进入父目录后点击即可到达；当前在子目录时，选择器自动高亮它所属的顶层目录。
- 端到端：假服务器加了同构场景（相册 → 逆向 → 内部 文件.txt），完整回归 **74 项检查全部通过**（新增两项：选择器只出现顶层目录、经父目录进入子目录并看到内容），611 秒，截图 `build/e2e/`。
- 踩坑：AlertDialog 的 `setMessage` 会取代列表——第一版在选择器里加了一行说明文字，结果目录列表整个不显示（被端到端当场抓住），去掉后恢复。此坑已注释在代码里。

# 1.10 文件浏览 · 预览 · 保存到手机验证记录

- 日期：2026 年 11 月 24 日
- 版本：1.10 / versionCode 11。安装包 `WList-1.10.apk`，348,516,070 字节，SHA-256 `39E3AA78BEEAFE3494FCC03C5B35326FF9D6EAD4F14EB9608CECBEB3608B837C`，apksigner v2 验证通过。
- 新增 `FileBrowserActivity`；`WlistApi` 增加桶目录列表、聚合盘清单、内联流、下载（签名直链优先/代理回退）、`CancelSignal`；MainActivity 增加顶栏“浏览”与目录卡片“浏览此目录的文件”入口、会话失效回登录表单。聚合盘走 `/api/pool?folderId=` 与 `/api/pool/<id>?inline=1|download=1`。
- 端到端：Android 37 无界面模拟器（1080×2400），App 以访客身份连接本机假服务器 `tests/mock-wlist-server.py`（模拟目录树/桶列表/签名直链/聚合盘，支持 Range 与限速，材料由 `tests/make-fixtures.py` 生成），用 `tests/e2e-browser.py` 像真人一样操作 App 并核对假服务器请求日志。**72 项检查全部通过**（562 秒），截图在 `build/e2e/`。覆盖：访客连接与两个浏览入口；聚合盘根与普通目录根的面包屑/汇总；图片预览（含按 EXIF 方向摆正——用截图像素分布核对过旋转、超大图降采样）；文本预览（UTF-8/GBK/UTF-16、未知扩展按内容嗅探、超长只显示开头并在标题注明）；二进制内容拒绝并转保存引导；PDF 前 3/6 页；视频与音频在线播放（签名直链优先；无签名能力桶、直链失效桶均回退成功；直链失效时数秒内切换而不是半分钟）；下载三种线路（可用直链、无签名能力、直链不可达）均与请求日志核对；保存到 `下载/WList/` 的文件 SHA-256 与原件一致；返回键取消大文件下载（约三分之一处中止，无残留文件、缓存无 .part）；聚合盘分片分布展示与下载；横竖屏旋转后列表保持；crash 缓冲与 AndroidRuntime 无异常。
- 端到端过程中修掉的问题：①聚合盘根目录面包屑显示“传输盘 › 传输盘”（路径等于目录根的判断在重写时丢失）；②不支持签名链接的桶播放音视频时空指针（选源表达式未处理 direct 为 null）；③系统播放器对失效直链要重试约 31 秒才报错——交给播放器前先对直链做 1 字节探测，不通立即改走 WList 代理；④测试长文本时发现结尾提示被 12 万字淹没——标题同时注明“仅显示开头部分”。
- Lint：`AssistantNeuralSpeech` 的 `Files.copy(…toPath…)` 需 API 26 而 minSdk 24（旧机型会崩，1.8 引入）改为流复制后，`:app:lintDebug` 通过，**0 错误**、40 条非阻断警告（与历史一致）。
- 本机检查全部通过：`tests/check-assistant.ps1`（朗读分段/清洗）、`tests/check-avatar-assets.py`（五款形象 76 项资源）、`:app:lintDebug`。
- 对真实站点做过的只读核对：访客 `/api/folders` 只见传输盘（pool+公开）；`/api/pool?folderId=4` 返回 `{"files":[]}`（当日传输盘为空，响应形状与解析一致）；路由/字段对照 `Desktop\wlist` 的 `api.files.$storageId.$.ts`、`api.pool.ts`、`api.pool.$fileId.ts`、home.tsx 与 s3-client 源码（下载 URL、列表字段、按 obj.key 导航、signed-url disposition 与网站前端同构）。
- 待真机/真实站点验证：登录后私有目录浏览、真实聚合盘文件、真实手机解码器上的视频/音频播放与拖动、`下载/WList` 中打开/分享、会话过期回登录链路（假服务器为 HTTP，无法覆盖 HTTPS 登录，该路径为代码审读）；红米真机 192.168.1.75:43449 当晚 ADB offline，未能直接安装。

# 1.9.1 语音状态显示修正

- 顶部语音状态不再固定使用系统 TTS 的 `speech.status()`。
- 开启神经参考音色后显示：`自动朗读已开启 · 神经参考音色 · 已导入参考音色 · 参考文本已就绪`。
- 未导入参考音频时显示 `默认参考女声`；关闭开关时仍显示系统语音包状态。
- 合成和播放过程中的状态统一加 `神经参考音色` 前缀，避免误以为仍是自然原声。
- 编译与 APK 打包通过，已重新安装到小米真机。

# 1.9 Vosk 语音输入验证记录

- 日期：2026 年 11 月 24 日
- 版本：1.9 / versionCode 10
- 崩溃日志：确认 09:37 三次点“完成识别”均由 `AcceptWaveform called after InputFinished()` 触发，线程为 `assistant-voice-input`。
- 修复方式：`AssistantVoiceInput` 改为 Vosk streaming recognizer；录音期间持续 `acceptWaveForm`，停止后读取 final result。
- 新依赖：`vosk-android 0.3.47`、JNA 5.13.0。
- 新模型：`vosk-model-small-cn-0.22`，已推送到应用私有目录 `files/models/vosk`。
- 编译与打包通过；已安装到小米真机。
- 待人工验证：说话时实时显示识别文字，点“完成”不再退出到登录页。
# 1.8 神经语音验证记录

- 日期：2026 年 11 月 23 日
- 版本：1.8 / versionCode 9
- APK：`WList-1.8.apk`，大小 310,785,567 字节，SHA-256：见交付消息。
- 编译：`:app:compileDebugJavaWithJavac` 通过；`build-apk.ps1` 打包通过。
- 已新增：`AssistantNeuralSpeech.java`、`AssistantApplication.java`；`AssistantActivity` 增加“用参考音色朗读”“识别参考文本”“试听神经音色”。
- 已新增状态：`neural_voice_enabled`、`neural_reference_text`。
- 真机安装：小米 `192.168.1.67:43305` 安装 1.8 成功；随后 Wi-Fi ADB 断开，模型文件已推到 `/data/local/tmp`，但复制进应用私有目录的步骤未完成。
- 待验证：手机重新允许无线调试后执行模型复制，再检查神经语音试听、参考音频导入和长回复朗读。
# 1.7 测试安装包验证记录

验证日期：2026 年 11 月 23 日。

- 版本号 1.7 / versionCode 8。
- 真机崩溃日志确认：`libsherpa-onnx-jni.so` 抛出 `AcceptWaveform called after InputFinished() was called.`，导致点击语音输入约数秒后原生进程 SIGABRT 闪退。
- 修复：录音期间只缓存 PCM；点击“完成”后停止 AudioRecord，再创建 OfflineStream、一次性送入音频并解码，避免同一 OfflineStream 在 input-finished 后继续 AcceptWaveform。
- 最终打包：WList-1.7.apk，大小 310,672,783 字节，SHA-256 71889FD8E4D533414F2A3D4A498954FEBA29C3122B3BD830CB839105FFF31CCA；apksigner v2 验证通过。
- 守盘助手朗读文本检查、五款形象资源检查通过。
- 已安装到 192.168.1.67 小米真机，确认 versionName 1.7 / versionCode 8；RECORD_AUDIO 保持授权。
- 待人工验证：点击“语音输入”说话，几秒后应保持不闪退；点击“完成”后等待本地识别结果。

# 1.6 测试安装包验证记录

验证日期：2026 年 11 月 23 日。

- 版本号 1.6 / versionCode 7。
- 语音输入改为 App 内麦克风录音 + SenseVoice int8 本地离线识别，不再调用 ACTION_RECOGNIZE_SPEECH，因此不会触发小米已下线的“语音搜索”服务提示。
- 新增 AssistantVoiceInput.java：AudioRecord 16 kHz 单声道采集，SenseVoice 离线转写，识别结果回填输入框。
- 资产新增 app/src/main/assets/asr/model.int8.onnx 与 tokens.txt，约 228 MB。
- 最终打包：WList-1.7.apk，大小 310,672,783 字节，SHA-256 71889FD8E4D533414F2A3D4A498954FEBA29C3122B3BD830CB839105FFF31CCA；apksigner v2 验证通过。
- 守盘助手朗读文本检查、五款形象资源检查通过。
- 已安装到 192.168.1.67 小米真机，确认 versionName 1.7 / versionCode 8；RECORD_AUDIO 保持授权。
- 待人工验证：点击“语音输入”说话，几秒后应保持不闪退；点击“完成”后等待本地识别结果。
- 最终打包：WList-1.6.apk，大小 310,672,783 字节，SHA-256 4D9593EC441C92F6EE771E65B9058B698FA17F0B6CAE1DC43FE5181BB26700C9；apksigner v2 验证通过。
- 守盘助手朗读文本检查、五款形象资源检查通过。
- 已安装到 192.168.1.67 小米真机，确认 versionName 1.6 / versionCode 7；RECORD_AUDIO 已授权。
- 待人工真机验证：解锁手机后点“语音输入”开始录音，说话后点“完成”，确认识别结果回填输入框，并观察加载/转写耗时。

# 1.5 测试安装包验证记录

验证日期：2026 年 11 月 23 日。

- 版本号 1.5 / versionCode 6。
- 语音输入修复：Manifest 增加 RECORD_AUDIO；点击“语音输入”先申请麦克风权限，再启动 ACTION_RECOGNIZE_SPEECH；识别失败/服务缺失时显示具体错误提示。
- 声音设置页新增“高质量神经语音 / 导入参考音频（实验）”入口，参考音频复制到应用私有目录并仅记录本机路径。
- 集成 sherpa-onnx 2.0.3 AAR 作为后续本地神经 TTS/ASR 基础库（仅代码依赖，不内置版权人声音频）。
- 最终打包：WList-1.7.apk，大小 310,672,783 字节，SHA-256 71889FD8E4D533414F2A3D4A498954FEBA29C3122B3BD830CB839105FFF31CCA；apksigner v2 验证通过。
- 守盘助手朗读文本检查、五款形象资源检查通过。
- 已安装到 192.168.1.67 小米真机，确认 versionName 1.7 / versionCode 8；RECORD_AUDIO 保持授权。
- 待人工验证：点击“语音输入”说话，几秒后应保持不闪退；点击“完成”后等待本地识别结果。
- 电脑端试验：SenseVoice int8 对参考音频批量转写成功；82 个参考 WAV 被预处理为 24kHz 单声道副本，未打包进 APK。
- 电脑端试验：Pocket TTS int8 可用零样本参考生成语音，但中文输出经 SenseVoice 转写异常；ZipVoice int8 中文文本解析在 Windows GBK 命令行下异常。两者暂不作为手机端正式播放引擎，避免引入不可用功能。
- 最终打包：WList-1.5.apk，大小 145,150,644 字节，SHA-256 D3F6BC20E8913A81670ECEA87068A9BD0C0CF5042BA818D47892E07988EF8E5E；apksigner v2 验证通过。
- Android Lint 最终检查通过，无阻断错误。
- 已安装到 192.168.1.67 小米真机，确认 versionName 1.5 / versionCode 6；ADB 授权 RECORD_AUDIO 成功。
- 版权与授权检查：用户提供的“800+热门克隆音色包”附带声明，资源来自网络、版权归原作者，仅限学习研究且禁止转发/商业用途。因此不将其内置、复制分发或上传。

# 1.4 测试安装包验证记录

验证日期：2026 年 11 月 23 日。

- 安装包：WList-1.4.apk，包名 com.wlist.mobile，版本号 1.4 / versionCode 5。
- 大小：12,777,361 字节；SHA-256：05DFAE2742C288AF8C9CCE5552DBE3E4298D106CC4C978911194207C57F7B5CE。
- `build-apk.ps1` 编译与打包通过；APK 使用 apksigner 验证通过，采用 v2 签名方案。
- 守盘助手朗读文本检查、五款 Live2D 资源完整性检查、Android Lint 最终检查均通过。Lint 无阻断错误，仅保留 OldTargetApi、WebView JS 开关、少量未使用模板资源和动态拼接提示等非阻断警告。
- Android 37 模拟器 1080×2400 检查：
  - 守盘助手可正常打开，设置菜单显示“声音和语音包”。
  - 声音设置页显示语音包、语速/音调滑杆、TTS 引擎、系统中文音色、试听、系统语音设置和“更多语音包”入口。
  - 9 个内置语音包全部可见，语音包切换成功。
  - 强制停止 App 后重新打开，语音包选择仍保留。
  - 中文/性别匹配优化后状态显示“自动朗读已开启 · 新闻播报 · cmn-cn-x-ccc-local”，说明优先选择简体中文音色。
  - crash 缓冲未发现 FATAL EXCEPTION。
- 已通过 ADB 安装到 192.168.1.67 小米设备，安装成功；`dumpsys package` 确认 versionName 1.4 / versionCode 5。
- 真机外放音质、不同手机品牌的 TTS 引擎切换、用户手动安装更多系统语音后的效果，以及最新 1.4 UI 在真实 Xiaomi 设备上的人工确认仍待验收。
- 模拟器验证完成后已关闭，以释放 Windows 内存供 Gradle 最终检查使用。

# 1.3 测试安装包验证记录

验证日期：2026 年 11 月 23 日。

- 安装包：WList-1.3.apk，包名 com.wlist.mobile，版本号 1.3 / versionCode 4。
- 大小：12,671,595 字节；SHA-256：11DF770C35240A955475FB6AACD0CA6B70EA581CDFCAC58B3CA418D56EB0CECD。
- `build-apk.ps1` 编译与打包通过；Android Lint、守盘助手朗读检查、五款 Live2D 资源完整性检查通过。
- 安装图标已替换为网页版云上听歌小狗，并打包方形/圆形/自适应图标资源。
- Android 37 模拟器 1080×2400 检查：
  - 顶部工具栏包含小狗图标、WList 名称和右上角“守盘助手”；状态栏/insets 后工具栏从安全区下方开始。
  - 主内容不再被顶部浮动按钮遮挡；上传按钮、目录卡片和任务卡片按纵向排列。
  - “＋ 上传文件”仍能打开来源面板，全部来源项存在。
  - 守盘助手页面可正常打开。
  - crash 缓冲未发现 FATAL EXCEPTION。
- 已安装到连接中的 192.168.1.67 小米设备；安装成功，但设备当时在锁屏界面，无法通过 uiautomator 验证完整真机界面。
- 真机不同分辨率/刘海屏、平板布局和实际下载中心图标显示仍建议人工确认。

# 1.2 测试安装包验证记录

验证日期：2026 年 11 月 23 日。

- 安装包：WList-1.2.apk，包名 com.wlist.mobile，版本号 1.2 / versionCode 3。
- 大小：12,549,898 字节；SHA-256：8D46D35393E557D67814E9357FB6D47CCCD4F42C92187D6C9DD8539392C2C3AD。
- `build-apk.ps1` 编译与打包通过；apksigner 验证通过，使用 v2 签名方案。
- Android Lint 通过；守盘助手朗读文本检查、五款 Live2D 资源完整性检查通过。
- Android 37 无界面模拟器安装后：
  - 首页按“连接 → 第一步选择文件 → 第二步目录并上传 → 上传任务”显示，未连接时上传按钮明确显示“连接后可上传”且禁用。
  - “＋ 上传文件”能打开来源面板，列出文件/下载/网盘/邮件、微信/QQ/其他应用、相册、视频、拍照、录像、直链/文字、微信/QQ跳转入口。
  - “文件 / 下载 / 网盘 / 邮件”打开系统 DocumentsUI；“微信 / QQ / 其他应用”打开 ACTION_GET_CONTENT 选择器，并出现“在其他应用中浏览”入口。
  - 从系统选择器导入 1 个 PNG 后，任务名保持 home-1.2.png，主按钮变为“＋ 继续添加（已选 1）”，摘要变为“已准备 1 个文件 · 223.56 KB”，任务汇总变为“待上传 1”；移除后按钮和摘要立即恢复空状态。
  - 守盘助手仍能打开，朗读开关、模型切换入口、语音输入入口和 Live2D 容器存在。
  - crash 缓冲未发现 FATAL EXCEPTION，应用进程保持运行。
- 本轮仍未验证真实 WList 登录耗时、真实账号目录上传、微信/QQ真机分享、网盘和邮件附件真机路径；这些需要目标手机与真实站点联调。

﻿# 1.1 测试安装包验证记录

验证日期：2026 年 11 月 22 日。

- 项目：WlistApp，独立于原有 wlist 网页项目。
- 安装包：WList-1.1.apk，包名 com.wlist.mobile，版本号 1.1 / versionCode 2。
- 大小：13,550,509 字节。
- SHA-256：C29DECFB1802C35CB98CCB7871F40C6568DF68590A0E3023140EE868C32CF08C。
- 使用项目 build-apk.ps1 完成打包。Windows 的 R.jar 文件系统关闭报错仍需脚本绕行，源码类文件检查通过后完成 APK 打包。
- Android Lint：最终检查通过，无阻断错误；部分模板资源及版本提示仍有警告。
- APK 签名：Android SDK apksigner 验证通过，使用调试签名、v2 签名方案。
- 朗读文本检查：中文与表情分段、长度上限、Markdown 清理、代码及链接转简短提示全部通过。
- Live2D 资源检查：五款形象的 76 项模型、贴图、动作及表情引用全部找到对应打包文件。

## 模拟器运行检查

- 环境：本机临时创建的 1080×2280 无界面模拟器，Android API 37 / x86_64；ADB 授权框通过模拟器截图定位并确认。
- APK 安装成功；上传首页与“守盘助手 · 聊天”页均能打开。
- Android 13+ 通知权限弹窗可选择允许，页面继续正常运行。
- 模型接口表单可填写配置名称、HTTPS 地址、API Key 和模型 ID；测试配置 TestAPI / test-model 保存成功，强制停止进程并重新打开后仍保持选中。
- 模型选择弹窗能显示“网站当前配置”与本机接口，并能看到已保存模型和接口地址。
- 使用故意无效的 example.invalid 接口发送消息后，页面显示“无法连接该域名，请检查地址和网络”，保留失败消息和重试按钮，没有崩溃。
- 朗读开关关闭后立即显示“声音已关闭 · 回复只显示文字”；强制停止并重启后仍为关闭。重新打开后恢复“自动朗读已开启 · 使用系统中文语音”。
- 声音设置能列出系统离线/在线中文音色、语速滑杆、试听和系统语音入口。
- 依次切换小雫、白猫、黑猫、饭团、日和，WebView 均产生不同的可见渲染内容，说明五款形象都能加载。
- 检查 logcat crash 缓冲和应用异常过滤，未发现 FATAL EXCEPTION 或进程异常退出。

仍未通过验证的项目：真实 WList 网站登录与站内助手接口联调、真实 API Key 的实际模型回复、手机外放音质和长时间朗读、Live2D 动作连续播放、语音识别，以及微信/QQ 等跨应用上传回归。上述模拟器为无音频、无窗口环境，不能把“音色枚举和试听按钮可用”等同于实际外放效果已验收。

建议手机验证：登录 WList 后打开助手；至少保存两个接口并切换模型；测试自动朗读、关闭即停、重开记忆、长回复、切换前后台；轮流选择五种形象；最后检查原来的相册、多文件及系统分享上传。
