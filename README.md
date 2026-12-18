# 续端 · Resume Terminal

在电脑上开一个终端，离开工位后用手机接着做。续端可以连接 Linux 和 WSL，支持普通 SSH、断线后保留任务的持久终端，以及把远端网页转到本机打开。

## 下载与安装

| 平台 | 安装包 | 使用前准备 |
| --- | --- | --- |
| Windows x64 | [下载 Windows 安装程序](https://github.com/Komorebi-G/resume-terminal/releases/latest/download/ResumeTerminal-Windows-x64-Setup.exe) | 需要已初始化的 WSL 发行版，推荐 WSL 2 + Ubuntu。安装器会检查 Python 3.8+ 和 OpenSSH 客户端。 |
| Android ARM64 | [下载安卓 APK](https://github.com/Komorebi-G/resume-terminal/releases/latest/download/ResumeTerminal-Android.apk) | Android 7.0 及以上。连接自己的主机即可，手机端可独立使用。 |

[首次使用指南](docs/SETUP.md#第一次使用) · [版本说明](https://github.com/Komorebi-G/resume-terminal/releases/latest) · [SHA-256 校验值](https://github.com/Komorebi-G/resume-terminal/releases/latest/download/SHA256SUMS.txt)

Windows 安装程序尚未签名，系统可能提示未知发布者。请从本仓库下载并核对校验值。安卓正式版与早期个人版可以共存，两者的主机和密码分开保存。

## 第一次连接

1. **准备主机。** 要连接远端，请先确认能通过 SSH 登录，准备好地址、端口（通常为 `22`）、用户名和密码或私钥。只用电脑上的本机 WSL 时，可在安装时勾选“同时启用本机 WSL 持久终端”，打开续端 PC 后直接新建终端。
2. **添加主机。** 电脑点左上角的 ＋，手机点“添加主机”。填写登录信息。首次连接请通过可信终端或主机管理员核对指纹，一致后再信任。
3. **选择工作方式。** 普通 SSH 可以立即输入命令、手动转发端口。想断线后继续工作，可查看环境检查结果，确认安装配套程序，再新建持久终端。已有的临时命令不会自动移入新终端。

同一持久终端一次由一台设备操作。切到另一台设备时，请核对终端名称后再确认接管。关闭客户端会离开持久终端，普通 SSH 中的程序可能随连接断开而退出。

## 转发端口

电脑按 `Ctrl+Shift+P`，手机点终端顶部的双向箭头。假设远端网页运行在 `8080`，远端填 `8080`，本机填 `18080`，就能在当前设备访问 `http://127.0.0.1:18080/`。

- 本机留空时优先使用同号端口，冲突时自动换用空闲端口。指定本机端口时只尝试该端口，修改失败会保留原转发。
- 勾选“下次也转发”可记住规则。批量配置示例为 `3000, 8080:18080`，冒号左边填远端，右边填本机。
- 点“停止”释放单个端口，点“暂停全部”一次释放全部转发。远端服务继续运行。
- 新建 SSH 主机默认只列出发现的服务。自动发现需要 Linux 或 WSL 和 Python 3，手动转发只需 SSH 服务端允许 TCP 转发。

## Windows 快捷键

| 常用操作 | 快捷键 |
| --- | --- |
| 查找终端 | `Ctrl+Shift+K` |
| 新建终端 | `Ctrl+Shift+N` |
| 切回上一个终端 | `Alt+0` |
| 切换终端 | `Ctrl+Tab` / `Ctrl+Shift+Tab` / `Alt+1–9` |
| 收起或展开侧栏 | `Ctrl+Shift+B` |
| 管理端口转发 | `Ctrl+Shift+P` |
| 断开并保留任务 | `Ctrl+Shift+D` |

鼠标移到终端行可置顶，拖动侧栏边缘调整宽度。更多菜单可以复制工作目录、在同一目录新建终端或结束任务。详见[电脑端使用](docs/SETUP.md#电脑端使用)和[手机端口转发](docs/SETUP.md#手机端口转发)。

## 开发

可用的改动提交到 `main`，每次交付安装包前提交代码并打对应标签。实验使用独立分支。请将本地凭据、签名文件、连接配置、日志、截图和安装包保留在版本库外。

电脑端可在 WSL 项目目录使用 `python3 desktop/install.py` 从源码安装。生成独立的 Windows 安装包及验证步骤见[电脑端开发](docs/SETUP.md#电脑端开发)。

安卓端构建需要 JDK 17 和 Android SDK 35，`local.properties` 配置 `sdk.dir`。日常安装包用 `./gradlew :app:assembleStandardOptimized`，输出位于 `app/build/outputs/apk/standard/optimized/`，包名为 `dev.lbh.remotework.debug`。该版本使用本地调试签名，覆盖安装需签名一致。

公开分发时请使用自己的长期签名，在本机或 CI 私密配置 `MOKE_KEYSTORE`、`MOKE_KEYSTORE_PASSWORD`、`MOKE_KEY_ALIAS`、`MOKE_KEY_PASSWORD`，然后构建 `./gradlew :app:assembleStandardRelease`。发布包使用独立包名 `dev.lbh.remotework`。发布前核对签名、对应版本源码和第三方许可。

界面和输入法体验应以实际运行画面为准，模拟器检查不能代替手机真机验收。

本项目是 [Moke](https://github.com/briqt/moke) 的个人使用习惯特化分支。来源与许可见 [版权](COPYRIGHT.md)、[第三方声明](THIRD_PARTY_NOTICES.md) 和 [上游说明](docs/UPSTREAM.md)。
