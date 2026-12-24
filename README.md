# X 媒体提取（X Media Extractor）

一个只有 33KB 的安卓小工具：粘贴推特（X）链接，一键提取原图、动图和视频。

## 功能

- 📋 **自动识别剪贴板**：复制推特链接后打开 App，链接自动填好，点「提取」即可
- 📤 **分享直达**：在 X 里点「分享」→ 选择「X 媒体提取」，自动提取
- 🖼️ **原图下载**：图片自动换成 `name=orig` 原图尺寸，不是压缩图
- 🎬 **视频最高清**：自动挑码率最高的一档（通常是 720p/1080p）
- 🎞️ **动图转 GIF**：X 的动图本质是 MP4，点「保存GIF」在本机逐帧转成真 .gif（纯 Java 编码器，零依赖）；也可以「存MP4」保留原文件
- 📦 **全部下载**：一条推文多个媒体时一键全下
- 🔗 **复制直链**：拿到 `pbs.twimg.com` / `video.twimg.com` 原始直链
- 引用推文里的媒体也会一并提取

下载的文件保存在手机的 `下载/X提取/` 文件夹。

## 使用方法

1. 在 X 里复制推文链接（或点分享发到本 App）
2. 打开 App，点「提取」
3. 点每个媒体下面的「下载」

> ⚠️ 手机需要能正常访问 X（开着代理/VPN），否则接口和图片都连不上。
> 私密账号、已删除、年龄限制的推文提取不了。

## 原理

不需要登录 X 账号，流程只有三步：

1. 从链接里取出推文 ID（`status/` 后面那串数字）
2. 请求公开接口 `https://api.fxtwitter.com/status/{ID}`，拿到推文的 JSON 数据（主接口失败时自动切备用接口 vxtwitter）
3. 解析 JSON 里的 `media` 数组，图片直链在 `pbs.twimg.com`（换 `?name=orig` 即原图），视频直链在 `video.twimg.com`（挑 `formats` 里码率最高的 MP4），然后用系统 DownloadManager 下载

## 自己打包 APK

不用 Gradle、不用 Android Studio，一条脚本搞定（需要 JDK 17 + Android SDK 的 `platforms;android-34` 和 `build-tools;34.0.0`，以及 Python + Pillow 生成图标）：

```bash
pip install pillow
./build.sh
# 产物: XMediaExtract-v1.1.apk
```

也可以直接看 GitHub Actions：每次 push 到 `main` 分支都会自动打包，APK 在 Actions 的 Artifacts 里下载。

> 签名说明：`build.sh` 会在本地生成一个 `release.keystore` 自签名（已被 .gitignore 排除，不会进仓库）。CI 每次生成的签名不同，CI 包和本地包不能互相覆盖安装，正式发布请固定用同一份 keystore，可通过环境变量 `KEYSTORE_PASS` / `KEY_PASS` 设置密码。

## 项目结构

```
├── AndroidManifest.xml
├── build.sh                  # 一键打包脚本 (aapt2 + javac + d8 + apksigner)
├── tools/generate_icons.py   # 生成应用图标
├── res/mipmap-*/             # 图标（构建时生成，不入库）
└── src/com/jesen/xextract/
    └── MainActivity.java     # 全部代码，一个文件
```

## 免责声明

本工具仅用于个人保存公开推文的媒体文件，请尊重原作者版权，不要用于侵权或违反 X 服务条款的用途。接口为第三方公开服务（FxTwitter / VxTwitter），可用性不保证。

## License

[MIT](LICENSE)
