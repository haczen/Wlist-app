<div align="center">
<img src="app/favicon.svg" width="86" align="right" alt="WList Logo：毛茸茸小狗坐在云上听音乐" />
    
<h1>wlist 移动上传</h1></br>

**把手机里的文件直接上传到你的 WList 网盘。**

独立的 Android 配套 App —— 不重新造轮子，直接复用 WList 已有的登录会话、目录权限和上传 API。原生 Java · 全代码布局无 XML · 零云端依赖。

![License](https://img.shields.io/badge/license-MIT-blue)
![PRs Welcome](https://img.shields.io/badge/PRs-welcome-brightgreen)

</div>

---

## ✨ 功能一览

| 模块 | 能做什么 |
| --- | --- |
| 📤 **多来源上传** | 本机文件 / 下载 / 相册 / 视频 / 拍照录像 / 直链 / 微信 QQ 浏览器分享 —— 多选批量，前台服务后台续传 |
| 📁 **文件浏览** | 浏览目录、进子文件夹、图片/文本/PDF/视频/音频在线预览、保存到手机「下载/WList/」 |
| 🐶 **守盘助手** | Live2D 形象（小雫·白猫·黑猫·饭团·日和）· 多模型切换 · 自动朗读 · 知道今天日期和当地天气 |
| 🗣️ **语音输入** | Vosk 离线流式中文识别，说话时实时显示「我听到了：xxx」 |
| 🎙️ **神经音色** | ZipVoice 零样本参考音色朗读，导入一段人声即可克隆音色 |
| 📦 **聚合盘** | 支持 WList 聚合盘浏览/预览/保存，分片分布一目了然 |

> 守盘助手知道「现在是 2026 年 11 月 27 日 15:17（周四）；位置：广东省·深圳市；天气：阴，18°C」——「今天几号」「外面冷不冷」不会再答非所问。

## 📱 截图

> 把截图放到 `docs/screenshots/` 下，文件名如下，README 会自动展示。

<p float="left">
  <img src="docs/6ac42b83c3415c29417e7d3e49cad45b.jpg" width="150" />
  <img src="docs/b6ae791736f79231a2b10adca973e487.jpg" width="150" />
  <img src="docs/2f8d1b673208734cd517b19406b297da.jpg" width="150" />
  <img src="docs/77f1ed34cab4679949f5b865869532b6.jpg" width="150" />
  <img src="docs/b2c54dab70a9004ff926e53db7b79de1.jpg" width="150" />
  <img src="docs/db81f16dc3338dd40c082365b9f49c95.jpg" width="150" />
</p>

## 🔗 与 WList 网站的关系

| | WList 网站 | WList 移动 App（本项目） |
| --- | --- | --- |
| 代码库 | 独立项目，**只读** | 本仓库 |
| 部署 | Cloudflare Workers + D1 | 安装到手机 |
| 关系 | 提供登录会话、目录权限、上传/浏览 API | 调用这些 API，不在手机上重建网盘 |

App 不存储账号密码，会话 Cookie 用 Android Keystore 加密保存。账号密码登录仅接受 HTTPS。

## 🚀 快速开始

### 1. 下载安装

从 [Releases](../../releases) 下载最新 APK，传到手机安装。
最低 Android 7.0（API 24）。

### 2. 连接你的 WList

1. 打开 App，填写你的 WList 部署地址，例如 `https://wlist.example.com`
2. 登录有上传权限的账号；或选择「仅连接公开目录」
3. 选择上传目录，添加文件，点「上传 N 个文件」

### 3. （可选）开启守盘助手

首页右上角「守盘助手」→ 聊天、切模型、开朗读。

## 🛠️ 从源码构建

### 依赖

- Android Studio / Android SDK 37
- JDK 21
- Gradle Wrapper（已包含）

### 获取 sherpa-onnx AAR

sherpa-onnx 不在 Maven Central，需手动放到 `app/libs/`：

```bash
# 从 https://github.com/k2-fsa/sherpa-onnx/releases 下载 v2.0.3 的 Android AAR
# 重命名为 sherpa-onnx.aar 放到 app/libs/
```

详见 [`app/libs/README.md`](app/libs/README.md)。`vosk-android` 和 `jna` 从 Maven Central 自动拉取。

### 构建

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build-apk.ps1
```

或标准 Gradle：

```bash
./gradlew :app:assembleDebug
```

Debug APK 输出在 `app/build/outputs/apk/debug/app-debug.apk`。

### （可选）推送神经语音模型到手机

ZipVoice / Vosk 模型不打进 APK（控制体积），需推到应用私有目录：

```bash
adb push tts/ /data/local/tmp/
adb shell run-as com.wlist.mobile cp -r /data/local/tmp/tts files/models/tts
adb push vosk-model-small-cn-0.22/ /data/local/tmp/vosk
adb shell run-as com.wlist.mobile cp -r /data/local/tmp/vosk files/models/vosk
```

模型来源见下文「模型与版权」。

## 🧪 测试与验证

### 本机检查

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\tests\check-assistant.ps1
python .\tests\check-avatar-assets.py
.\gradlew.bat :app:lintDebug -x :app:compileDebugJavaWithJavac
```

### 文件浏览端到端

用一个模仿 WList 接口的本地假服务器，在模拟器里真实操作 App 并核对请求日志：

```bash
python tests/make-fixtures.py <临时目录>            # 生成测试文件（需 Pillow + ffmpeg）
python tests/mock-wlist-server.py <临时目录> 8787   # 另开一个窗口
python tests/e2e-browser.py                          # 需 ADB 在 PATH
```

### 上传目录选择端到端

```bash
python tests/mock-upload-server.py <临时目录> 8788
python tests/e2e-upload-folders.py --serial emulator-5554
```

截图和日志在 `build/e2e/` 与 `build/e2e-upload-folders/`。

完整验证记录见 [`VALIDATION.md`](VALIDATION.md)。

## 🔒 模型与版权

> ⚠️ **重要：务必阅读**

| 模型 | 用途 | 是否打进 APK | 来源 |
| --- | --- | --- | --- |
| SenseVoice int8 (228 MB) | 识别参考音频文本 | 否，推到私有目录 | [k2-fsa](https://github.com/k2-fsa/sherpa-onnx/releases) |
| ZipVoice int8 (~180 MB) | 零样本神经语音合成 | 否，推到私有目录 | [k2-fsa](https://github.com/k2-fsa/sherpa-onnx/releases) |
| Vosk small-cn | 离线语音输入 | 否，推到私有目录 | [alphacephei](https://alphacephei.com/vosk/models) |

**红线声明**：任何网络收集的参考人声音频（如「热门克隆音色包」）版权属于原作者，仅供学习研究，**绝不打包进 APK、不上传到本仓库、不复制分发**，只能留在用户自己手机的应用私有目录。本仓库不含任何版权人声音频。

## 📖 更多文档

- [`VALIDATION.md`](VALIDATION.md) —— 各版本验证记录
- [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) —— 第三方组件许可
- [`app/libs/README.md`](app/libs/README.md) —— 本地 AAR 依赖说明
- [`docs/ABOUT.md`](docs/ABOUT.md) —— 项目简介与架构

## 🤝 贡献

欢迎提 Issue 和 PR。提交前请跑一遍本机检查和 lint。

## 📄 许可证

MIT License —— 见 [LICENSE](LICENSE)。

---

<div align="center">

## ⭐ Star History

[![Star History Chart](https://api.star-history.com/svg?repos=haczen/Wlist-app&type=Date)](https://star-history.com/#haczen/Wlist-app&Date)

如果这个项目对你有帮助，欢迎点个 Star ⭐

</div>
