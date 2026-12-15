# caih 音乐服务 2.0

服务包包含网页、Node 服务、锁定版本的生产依赖、示例配置及验证工具。内含的 JavaScript 依赖可以离线启动。包中没有歌库、站点地址、面板凭据或 FFmpeg 可执行文件。请使用 Node.js 20.3 及以上版本，建议 24。

**Windows 个人使用：** 不想装运行环境或敲命令，可以用 [Windows x64 一键启动包](local-windows.md)。下面的步骤供从源码部署、配置服务器或升级原项目使用。

## 新建服务

将服务包解压到一个独立目录。若从源码启动，先在项目根目录运行 `npm ci --omit=dev --ignore-scripts`。部署包已带生产依赖，跳过安装步骤。

```sh
node deploy.js check
node server.js
```

默认监听所有网卡的 31415 端口。先在本机访问 [播放器](http://127.0.0.1:31415/) 和 [运行状态](http://127.0.0.1:31415/health)。在同一目录再开一个命令行，运行 `node deploy.js verify 31415`。检查项包括网页资源、音源列表、曲库、敏感文件的访问限制和 WebSocket。只做本机测试时可将环境变量 `HOST` 设为 `127.0.0.1`。

- 默认资料目录是 `server.js` 所在位置。可用 `MUSIC_ROOT` 指向已有数据目录，用 `PORT` 改端口。直接启动会创建缺少的 `music` 目录。
- `music`、`music1` 等是公开曲库。支持 MP3、M4A、FLAC 和同名 LRC。保留现有的 `yh*` 用户歌单、其中的 `playlist.json` 以及 `video`。
- 网页和 App 共用服务根地址。反向代理请保留查询参数、Range、If-Range、HEAD，以及 `/listen` 的 WebSocket 升级。只把请求交给 Node，避免在反向代理中直接开放资料目录。
- 建议公网部署接入 HTTPS。旧版用户名用于区分歌单，可见性依赖客户端提供的名称。它无法证明用户身份。不要在这样的实例上存放机密内容。面向陌生用户开放之前，请在上游加上适合所有客户端的访问控制，留意公开上传、下载任务和磁盘占用。

## 原项目升级与回滚

以下命令用于**从本包的安装工具升级**，适合已有 `server.js` 的项目。把压缩包解压到与现有服务相互独立的目录，在解压目录下执行命令。先做完整业务数据备份并等待云端任务结束。安装工具只备份会被替换的启动入口。

1. 运行 `node deploy.js check`。该命令在临时目录中创建独立测试服务。
2. 停止目标 Node 项目。将以下示例中的路径换成已有音乐服务的绝对路径。
3. 运行安装命令，保留原项目目录与启动命令。检查成功后，重启原项目。
4. 运行验证命令，再检查原有歌单、实际播放、拖动、聊天与添加入口。

```powershell
node deploy.js install D:\KuwoMusic --ffmpeg-zip D:\Packages\ffmpeg-9.1-essentials_build.zip
node deploy.js verify 31415
```

若已有可用的 FFmpeg，可省略 `--ffmpeg-zip`。可选的 `--audio-kbps 800` 表示音频与标签共用 800 kbit/s 的示例预算，应按实际可用上行调整。安装会核对旧入口备份，在 `.caih-releases/<版本号>` 中预检新代码，最后替换根目录的 `server.js`。原网页、依赖和歌库不会被安装命令覆盖。新入口依赖对应的版本目录，请保留它。

若检查失败，停止原项目，然后在解压目录执行下面的命令并重新启动服务。工具会核对当前入口和 `.caih-backups/<版本号>/server.js` 的 SHA-256，拒绝覆盖手工修改过的入口。回滚只还原上一个程序入口，保留新加入的音乐。通过面板手工切换的首个版本请使用该次保存的旧入口恢复。

```powershell
node deploy.js rollback D:\KuwoMusic
```

## 自动压缩及总上传预算

把 `config.example.json` 复制到资料目录并命名为 `.caih-config.json`。保存为 UTF-8 JSON，更改后重启项目。环境变量的优先级最高，其次为该文件，最后是安装参数和程序默认值。

| 设置 | 默认值 | 用途 |
|---|---:|---|
| COMPRESSION_MODE | auto | auto 根据整机 CPU 负载判断，always 始终允许，off 暂停新压缩 |
| CPU_LIMIT_PERCENT | 75 | 达到 75% 暂停接受新压缩，低于 67% 再恢复。已经启动的转码会完成 |
| AUDIO_KBPS | 0 | 0 关闭总限速，自动压缩仍然生效。正整数按 kbit/s 限制音频和标签的合计传输，网页、聊天、协议开销及其它进程另算 |
| AUTO_KBPS | 112 | 自动播放的目标 AAC 码率 |
| LITE_KBPS | 80 | 省流播放的目标 AAC 码率 |
| CACHE_MB | 2048 | 资料目录下 `.caih-audio` 的副本缓存软上限，单位 MiB |
| FFMPEG_PATH | 自动发现 | 可信 FFmpeg 的绝对路径。Windows JSON 字符串可使用正斜杠 |

网页、脚本、歌单等可压缩文本在客户端支持且达到 768 字节时协商 gzip 或 Brotli。音乐按独立 AAC 副本传输，封面按需缩小。原文件始终保留，原文件模式跳过音频转码。播放会话固定选定的副本，保证断点和拖动使用相同字节位置。客户端可用 HEAD 提前准备音频，准备请求不传输歌曲正文。

指定总预算后，服务按同时传输情况给新会话选择合适档位，必要时降至 64 或 48 kbit/s。慢连接按轮次共享带宽，音频优先。若实际带宽仍不足，客户端可能需要缓冲。先确定服务器能分给音乐的**持续上行**，为网页、实时消息和其他业务保留余量。不要把兆字节每秒直接填入 kbit/s 字段。

## FFmpeg 与缓存

[FFmpeg 下载页](https://ffmpeg.org/download.html) 列出可用的 Windows 构建。安装工具支持 [Gyan 9.1 Essentials 原始 ZIP](https://www.gyan.dev/ffmpeg/builds/packages/ffmpeg-9.1-essentials_build.zip) 和相应的[发布校验值](https://www.gyan.dev/ffmpeg/builds/packages/ffmpeg-9.1-essentials_build.zip.sha256)。该 ZIP 的 SHA-256 是 `b9bbbb3acece000cbeec994f856649354e52c773807841e78908374b24d658fd`。可把原包放到 `deploy.js` 同级或通过 `--ffmpeg-zip` 指定。其他系统可在 PATH 中提供 FFmpeg，或指定 `FFMPEG_PATH`。

通过 `/health` 检查 `encoder.aac`、`encoder.jpeg`、`compression.accepting` 和 `audio.budgetKbps`。没有编码器、CPU 忙或首次转换超过等待时间时，服务优先复用已有副本，必要时返回原文件。第一次选一首尚未缓存的长歌可能多等几秒。

需要预先处理整库时，在低峰期检查可用磁盘后执行。直接启动的项目用 `npm run prepare-audio`，通过安装入口的项目在资料目录运行 `node server.js --prepare-audio`。预热会遍历用户歌单和公开歌库，不会改写音频原件。避免同时运行多个批处理。

## 音源和一起听

内置八种可选音源和自动换源。可将 `sources.example.json` 复制成资料目录内的 `sources.local.json`，按需要删减或添加可信曲库。详见 [音源兼容记录](source-compatibility.md) 和 [验证记录](validation.md)。若在部署包根目录阅读，请打开 `docs` 下的同名文件。

一起听使用内存房间，保留最近 50 条聊天供重连补齐。云端添加的任务状态也保存在进程中，已完成文件保留在磁盘。服务重启后需重建房间，未完成的任务需要重新提交。建议使用单个 Node 进程，多个独立进程之间不共享房间、任务或流量预算。
