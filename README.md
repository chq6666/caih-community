# CAIH 社区版

CAIH 是一个**播放自己音乐库的播放器**。让电脑或 NAS 保存歌曲并运行 CAIH 服务，手机装 App，或者直接用浏览器，就能听同一份曲库。**只装 APK 不会出现歌曲**：社区版没有内置歌库或默认服务器。

[下载 Android APK](https://github.com/chq6666/caih-community/releases/download/v2.4/caih-community-2.4.apk) · [下载完整源码 ZIP](https://github.com/chq6666/caih-community/releases/download/v2.4/caih-community-source-2.4.zip) · [下载 Windows 一键启动包](https://github.com/chq6666/caih-community/releases/download/v2.4/caih-server-local-win-x64-2.0.zip) · [v2.4 发布说明](https://github.com/chq6666/caih-community/releases/tag/v2.4)

## 已经有 CAIH 服务器？

下载 APK（Android 7.0 及以上）。打开 App，填入服务地址，例如 `http://192.168.1.100:31415`，把示例 IP 换成自己的服务器地址。点 **测试连接 → 保存并进入**。不想装 App，也可以在浏览器打开同一个地址。

## 没有服务器？Windows 可以一键启动

1. [下载 Windows x64 一键包](https://github.com/chq6666/caih-community/releases/download/v2.4/caih-server-local-win-x64-2.0.zip)，在资源管理器里选「全部解压」。不需要安装 Node.js、FFmpeg，也不用运行 npm。
2. 双击 `启动服务.bat`，等窗口显示「已启动」，不要关掉窗口。
3. 把音乐放进 `music`。打开新生成的 `连接信息.html`，点「打开网页播放器」。手机和电脑在同一家庭网络时，可扫二维码听歌，或把页面上的「手机连接」地址填到 Android App。

只想在当前电脑听，用 `工具/仅本机启动.bat`。详细步骤和排查见 [Windows 一键启动指南](docs/local-windows.md)。请只在可信局域网运行，不要映射端口到公网。

## macOS、Linux 或想自己配环境？从源码启动

**1. 下载并解压。** 安装 Node.js（项目要求 20.3 或以上，推荐 24）。下载上面的「完整源码 ZIP」，在解压后的目录打开终端；这个目录里应当看得到 `package.json` 和 `server.js`。

**2. 启动服务。** 依次运行下面三条命令，启动后让终端保持打开。

```sh
npm ci --omit=dev --ignore-scripts
node deploy.js check
node server.js
```

**3. 放入歌曲。** 服务启动会创建 `music` 文件夹。把 MP3、M4A 或 FLAC 放进去，在电脑浏览器打开 `http://127.0.0.1:31415/`，确认能看到歌曲并播放。

**4. 用手机连上。** 手机和电脑先连同一个 Wi-Fi。在手机 App 里填 `http://电脑的局域网IP:31415`，不要填 `127.0.0.1`，它在手机上指的是手机自己。手机连不上时，先在手机浏览器打开同一个地址，再检查是否同网、服务是否还在运行、电脑防火墙是否允许当前家庭网络访问 `31415`。

> 建议先在可信局域网试用。公网部署请先看[部署指南](docs/deployment.md)，加 HTTPS 和访问控制；应用里的用户名不能代替登录认证。

## 能做什么？

- **在手机和网页听同一个曲库**，也可以通过「一起听」加入同一服务器上的房间。
- **缓存歌曲，断网也能听。** 在「播放设置 → 本地缓存」打开开关，再播放想留下的歌曲。看到「已缓存」才表示这首歌已完整缓存；「已缓存片段」只能播放已保存的部分。
- **看歌词。** 2.4 新增「联网找词」，可以按歌名和歌手手动选版本，也会尝试补齐旧缓存里缺的歌词。有时间轴的歌词会随播放高亮，纯文本可以手动滚动。已获取的歌词可随缓存歌曲离线查看。

从同签名的 2.3 社区版升级，可直接覆盖安装，不用清缓存或更新服务端。

## 进一步配置和开发

- [使用手册](docs/usage.md)：歌词来源、离线歌单、缓存设置和 Android 构建。
- [服务端部署指南](docs/deployment.md)：端口、HTTPS、访问控制、升级与回滚。普通原文件播放不要求 FFmpeg，转码和省流功能再按需配置。
- [音源兼容记录](docs/source-compatibility.md) · [音效说明](docs/listening-effects.md) · [验证记录](docs/validation.md)

项目原创代码和文档采用 [MIT 许可证](LICENSE)。第三方依赖保留原许可，项目不提供第三方音乐、歌词、封面或商标的使用授权。
