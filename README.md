# 题镜 · QuizLens

在 Android 手机上看练习题时，框选题目就能在原页面查看参考答案。遇到拿不准的地方，点「解析」查看简短理由。题镜不会替你点击、填写或提交。

**版本 1.7.0** · Android 10+ · Kotlin · ML Kit 中文 OCR · 自备模型接口

## 三种识别方式

| 场景 | 操作 | 发送给模型的数据 |
| --- | --- | --- |
| 一次看一道题 | 点「题」框选。下次点按复用区域，长按重新框选或切换预设 | 默认只发送本机 OCR 识别出的文字。开启截图直发后发送裁剪图 |
| 核对整张练习单 | 从相册选图，自动统计或手选题数，按题号查看结果 | 所选图片或其分段，同一图片可能随多道题重复发送 |
| 连续翻页 | 开启自动识别，切到题目页点「扫」，翻页后在浮窗看答案。点「停」结束 | 检测到画面变化并稳定后发送整屏截图 |

**自动识别会上传整屏画面。** 请先隐藏敏感通知，离开题目页前点「停」。如果只需要一道题，优先使用默认的框选文字模式。

## 开始使用

1. 在「设置」中填写自己的 API Key、HTTPS 接口地址和模型名。接口需兼容 `/chat/completions`，地址填写到该路径之前。默认地址为 `https://api.deepseek.com`。
2. 点「测试连接」验证文本请求。截图直发、长截图和自动识别还需要模型支持图片输入。
3. 单题和自动识别需要悬浮窗及系统屏幕捕获授权。只处理相册图片时，直接选择长截图即可。
4. 选择题、判断题和填空题都可以查看解析。题目被截断、答案缺失或相邻分段结果冲突时，请对照原图核实。

### 长截图如何选模式

- **精确识别**先提取题号和题干，再逐题作答。选择自动统计时也会走这一步。
- **快速识别**在手选题数后直接按图中顺序作答，适合题目边界清楚的截图。
- 普通图最多处理 20 题。高度超过宽度 4.5 倍时，改用重叠分段，最多 20 段。批量任务最多同时进行 3 个请求，可在处理中取消。

模型输出可能有误，格式检查无法判断答案是否正确。请遵守所在课程和平台的使用规则。

## 从源码构建

需要 JDK 17 或兼容版本、Android SDK Platform 35 和 Build Tools 35。项目附带 Gradle 8.13 Wrapper。使用 Android Studio 打开仓库根目录，或设置 `ANDROID_HOME` 后执行以下命令。

**Windows PowerShell**

```powershell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

**macOS / Linux**

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

构建产物位于 `app/build/outputs/apk/debug/app-debug.apk`。应用包名为 `io.github.acle6263.quizlens`。

## 数据与费用

- 仓库不提供 API Key。应用将配置保存在设备上的应用私有目录，使用时将密钥发给你配置的服务进行认证。请只使用可信的接口。
- OCR 在本机运行，生成答案需要联网。实际计费和数据保留规则由接口服务商决定。取消任务前已发送的请求仍可能计费。
- 反馈问题时请用虚构题目复现。不要附上密钥、带有个人信息的截图、完整日志、签名文件或本地配置。

## 代码导航

| 模块 | 职责 |
| --- | --- |
| [主页面](app/src/main/java/io/github/acle6263/quizlens/MainActivity.kt) | 长图读取、题目定位、并发和结果列表 |
| [前台服务](app/src/main/java/io/github/acle6263/quizlens/AiAnswerService.kt) | 悬浮球、区域选择和自动识别 |
| [屏幕捕获](app/src/main/java/io/github/acle6263/quizlens/capture) | 画面采样、裁剪和方向变化 |
| [AI 接口](app/src/main/java/io/github/acle6263/quizlens/ai) | 模型请求、提示词和响应处理 |
| [单元测试](app/src/test/java/io/github/acle6263/quizlens/RecognitionRulesTest.kt) | 翻页判定、分段去重、结果统计和格式检查 |
