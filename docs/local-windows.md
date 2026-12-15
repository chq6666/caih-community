# Windows 一键启动指南

[下载 Windows x64 一键启动包](https://github.com/chq6666/caih-community/releases/download/v2.4/caih-server-local-win-x64-2.0.zip)（约 73 MiB）。这是 CAIH 2.0 服务端便携版，适配 CAIH 社区版 Android 2.4；用浏览器即可播放，不装 App 也能用。建议 Windows 10 或更新版本。

## 三步打开播放器

1. 在资源管理器右键 ZIP，选「全部解压」。解到自己能写入的文件夹，不要直接在 ZIP 里双击。
2. 双击解压目录的 `启动服务.bat`，看到「已启动」后保持窗口打开。Node.js、服务端依赖和 FFmpeg 已随包提供，不用另外安装或运行 npm。
3. 把 MP3、FLAC 或 M4A 放进同目录的 `music`。双击启动后生成的 `连接信息.html`，点「打开网页播放器」。可以把 UTF-8 编码的同名 `.lrc` 与歌曲放在一起。

## 手机怎么连

手机和电脑接入同一个家庭网络。在手机上扫连接页的二维码可以打开**网页播放器**。用 Android App 时，把连接页标为「手机连接」的完整地址填到「播放设置 → 服务后台」，点「测试连接 → 保存并进入」。地址使用页面显示的实际 IP 和端口；不要填 `127.0.0.1`，那在手机上指的是手机自己。

## 停止、换端口或连不上

- 在服务窗口输入 `Q` 后按回车停止。只在本机使用时，先停掉旧进程，再双击 `工具/仅本机启动.bat`。
- 默认端口 `31415` 被占用时可能自动换端口，以窗口和连接页为准。要改首选端口，停服后编辑 `工具/端口.txt`。
- 手机连不上时，先确认电脑自己能打开网页、手机和电脑不在访客隔离网络。如果 Windows 询问防火墙权限，只允许你信任的专用网络。不用做公网端口映射。
- 局域网可连接的用户可以访问公开曲库或上传歌曲，用户名不等于密码认证。**只在可信的局域网使用**。首次启动曲库为空，不会替换正在使用的线上服务。

## 组件与许可

- CAIH 原创部分使用 [MIT 许可证](../LICENSE)。Node.js、二维码库和 npm 依赖的许可证随包保留，见 `runtime/notices` 及组件目录。
- 随包提供的 [Gyan FFmpeg 9.1 Essentials](https://www.gyan.dev/ffmpeg/builds/#release-builds) 使用 GPLv3；[上游 FFmpeg 源码](https://github.com/FFmpeg/FFmpeg/commit/74e4393595)、构建配置信息和上游所列的库可作为核对入口，包内 `runtime/notices/ffmpeg-README.txt` 保留原构建说明。

`caih-server-local-win-x64-2.0.zip` 的 SHA-256：

`ddda150245019b321f91d129b0d93e456a90524f56745a017b7a819c9d34896f`
