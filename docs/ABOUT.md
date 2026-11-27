# About WList 移动上传

**WList 移动上传** 是 [WList](https://github.com/haczen/Wlist) 网盘的 Android 配套应用。

## 它解决什么问题

WList 是一个基于 Cloudflare Workers + D1 的多存储网盘。你在浏览器里用得好好的，但在手机上想上传个文件、看个目录、预览个视频，总得开浏览器、登录、拖文件——体验不好。

这个 App 把这些操作做成原生体验：

- **上传**：从微信、QQ、相册、文件管理器、相机任意来源，分享或选择文件，直接排队上传到你的 WList 目录，后台前台服务续传。
- **浏览**：像文件管理器一样进目录、看文件，图片/PDF/视频/音频直接在线预览，长按保存到手机。
- **守盘助手**：一个带 Live2D 形象的 AI 聊天助手，能切换多个模型，自动朗读回复，还知道今天日期和当地天气——上传等的时候聊两句。

## 设计原则

1. **不重建网盘**：App 只调用 WList 已有的 API，不复制网盘逻辑。WList 升级了，App 自动跟着用新接口。
2. **原生零依赖**：纯 Java + 代码布局（无 XML），不依赖 React Native / Flutter 等框架，包小、启动快、不臃肿。
3. **隐私优先**：账号密码不存储，会话 Cookie 用 Android Keystore 加密；语音/语音输入全在本机离线处理；神经语音模型只存在手机私有目录。

## 技术栈

- 原生 Android（Java，minSdk 24 / targetSdk 35 / compileSdk 37）
- sherpa-onnx（ZipVoice TTS + SenseVoice ASR）
- Vosk（离线语音输入）
- Live2D Cubism（WebView 渲染）
- Gradle Kotlin DSL

## 与 WList 网站的关系

```
┌─────────────────┐         ┌──────────────────────┐
│  WList 移动 App  │ ──API──▶ │  WList 网站 (Workers) │
│  (本仓库)        │         │  Cloudflare D1 + R2   │
└─────────────────┘         └──────────────────────┘
   独立项目                      独立项目（只读）
```

App 和网站是两个独立代码库。App 复用网站的登录会话、目录权限和上传/浏览 API，但各自独立部署、独立升级。

## 作者

**haczen** · [GitHub](https://github.com/haczen)
