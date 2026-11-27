# DeepChatAI

> A personal Android client for the DeepSeek API — use your own API key, no registration, no third-party relay.
> 一款用自己的 DeepSeek API Key 聊天的安卓客户端，无需注册，不经过第三方中转。

[![Android](https://img.shields.io/badge/Android-7.0%2B-green.svg)](https://www.android.com)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-blue.svg)](https://kotlinlang.org)

## 截图 / Screenshots

| 会话列表 | 对话 | 设置 |
| --- | --- | --- |
| ![会话列表](screenshots/1-sessions.png) | ![对话](screenshots/2-chat.png) | ![设置](screenshots/3-settings.png) |

> 截图正在补充中（实机拍摄）。Screenshots are being added (taken on a real device).

## 它能做什么

- **多会话**：SQLite 本地存储，侧边栏管理，支持置顶、搜索、改名、批量删除
- **流式输出 + 深度思考**：思考过程可折叠，可调推理强度（low / high / max）
- **图片输入**：拍照或选图发给模型（deepseek-flash 视觉理解）
- **联网搜索**：DeepSeek 官方服务端搜索，回答带可点击的引用来源
- **Markdown 渲染**：标题、粗体、斜体、删除线、行内代码、代码块、列表、引用、链接、图片；表格按真表格排版（等宽对齐列、表头加粗、支持左/右/居中对齐），超宽表格可横向滑动
- **对话转生**：长对话一键压缩成「稳定摘要 + 最近 30 轮滚动上下文」，继续聊不丢记忆
- **长期记忆**：自动提取画像、偏好、项目等事实，下次对话自动带上，可在记忆管理页查看和删除
- **导入官方历史**：支持导入从 DeepSeek 官网导出的历史记录 zip，导入后就是普通会话，可继续对话
- **分支对话**：从任意一条消息另开分支，保留多条思路
- **费用透明**：每条消息显示 token 数和预估费用，设置页可查余额

## 隐私

- API Key 用 Android Keystore（AES/GCM）加密后存本机，不上传任何服务器
- 对话记录、记忆只存本机 SQLite，不含广告与统计
- 所有请求直连 `api.deepseek.com`，不经过第三方中转

## 安装

- Android 7.0 及以上
- 到 [Releases](../../releases) 下载 APK 直接安装，或自己编译（见下）
- 首次打开在设置里填入自己的 DeepSeek API Key（[platform.deepseek.com](https://platform.deepseek.com) 申请）

> 注意：v4.0 起包名改为 `com.kristian.deepchatai`，与旧版 `com.kristian.deepseekchat` 是两个应用，安装前请先卸载旧版。

## 自己编译

### 方式一：Gradle（推荐）

```bash
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

需要 Android SDK 34 与 JDK 17。

### 方式二：手动构建（无 Gradle 环境时）

本项目曾在没有 Gradle 的沙箱里开发，保留了一套手动构建脚本：

```bash
bash build_manual.sh
# 产物：build-manual/app-debug.apk
```

脚本用 `aapt2` / `kotlinc` / `d8` 直接编译，依赖的 AAR 从 Google Maven 拉取（见 `~/workspace/android-build/` 的工具链说明，脚本内有注释）。首次构建会自动生成调试签名 `debug.keystore`（已加入 `.gitignore`，每台机器各用各的）。

## 配置

| 设置 | 说明 |
| --- | --- |
| API Key | 你的 DeepSeek Key，Keystore 加密存储 |
| 模型 | `deepseek-flash`（默认，支持图片）/ `deepseek-v4-pro`，也可从服务端拉取最新列表 |
| 深度思考 | 默认开启；可按会话开关，推理强度 low / high / max |
| 联网搜索 | 默认关闭；开启后模型可联网搜索并给出引用 |
| 长期记忆 | 默认开启；主开关 + 按会话开关 + 字符预算 |

## 项目结构

```
app/src/main/java/com/kristian/deepchatai/
├── MainActivity.kt        主界面：会话、流式聊天、分支、转生入口
├── DeepSeekApi.kt         DeepSeek API：流式、思考、视觉、搜索、余额、模型列表
├── Markdown.kt            轻量 Markdown 渲染（含真表格）
├── ChatAdapter.kt         消息列表：分块渲染，表格横向滑动
├── ChatDb.kt              SQLite：会话、消息、记忆
├── HistoryImport.kt       导入 DeepSeek 官方历史记录 zip
├── Reincarnate.kt         对话转生（压缩）
├── MemoryStore.kt         长期记忆：提取、去重、打分、淘汰
├── SettingsActivity.kt    设置：Key、模型、价格、记忆开关
├── MemoryActivity.kt      记忆管理页
└── Crypto.kt              Keystore 加密 Key
tests/jvm/                 JVM 测试：stub Android 类跑真实 Markdown.kt
```

模型与价格以 DeepSeek 官方文档为准（`api-docs.deepseek.com`），应用内价格可编辑。

## 许可

MIT License，见 [LICENSE](LICENSE)。
