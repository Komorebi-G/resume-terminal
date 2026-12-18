# 续端 · Resume Terminal

用 SSH 接入 Linux 或 WSL 的持久终端。在电脑上开始工作，在手机上继续，或随时切回电脑。使用持久终端时，关闭客户端后任务仍在主机上运行。每个终端一次只允许一台设备使用，确认接管后旧设备断开。

**Windows 0.4.0** · 在 WSL 的项目目录运行 `python3 desktop/install.py`，然后打开桌面「续端 PC」。可以使用本机 WSL，或添加使用密码、私钥登录的 SSH 主机。电脑端使用原生 Windows Terminal 控件，支持中文输入和粘贴文字、截图、文件。

| 常用操作 | 快捷键 |
| --- | --- |
| 查找终端 | `Ctrl+Shift+K` |
| 新建终端 | `Ctrl+Shift+N` |
| 切回上一个终端 | `Alt+0` |
| 切换终端 | `Ctrl+Tab` / `Ctrl+Shift+Tab` / `Alt+1–9` |
| 收起或展开侧栏 | `Ctrl+Shift+B` |
| 管理端口转发 | `Ctrl+Shift+P` |
| 断开并保留任务 | `Ctrl+Shift+D` |

连接陌生主机时，核对指纹后，客户端会先检查系统、Python、目录权限和同名文件。确认后才会向远端安装配套。也可直接选择普通 SSH，只用临时终端和端口转发。

按 `Ctrl+Shift+P` 打开独立的端口窗口。远端填 `3000`，本机填 `13000`，即可访问 `http://127.0.0.1:13000/`。留空本机端口会优先使用同号端口。勾选“下次也转发”可保存规则，新建 SSH 主机默认仅列出服务。

鼠标移到终端行可置顶，拖动侧栏边缘调整宽度。更多菜单中可以复制工作目录、在同一目录新建终端或结束任务。单击底栏字号还原默认值。详见[电脑桌面版](docs/SETUP.md#电脑桌面版windows--wsl)。

**Android 0.4.0** · 安装序号 39。可按主机、分组、目录或标题查找连接和终端。点终端直接输入，或在本地草稿栏暂存文字。首次接入陌生主机时，打开“持久终端”查看环境检查结果，也可保留临时 shell。

点终端顶部的双向箭头管理端口。同一主机的多个终端共用转发，最后一个断开时释放端口。指定本机端口后只用该端口，冲突时会提示并保留原转发。主机设置中可批量填写 `3000, 8080:18080`，即远端 3000 优先使用同号端口，远端 8080 固定映射到本机 18080。

开启服务发现后，每 5 秒检查一次开发服务。自动发现需要 Linux / WSL 和 Python 3。手动转发只需 SSH 服务允许 TCP 转发。手机与电脑共用主机上的 zmx 和单设备锁，也可以在主机 shell 执行 `remote-work` 选择终端，或用 `remote-work 名称` 直接进入。详见[安装与使用](docs/SETUP.md)。

## 开发

可用的改动提交到 `main`，每次交付安装包前提交代码并打对应标签。实验使用独立分支。请将本地凭据、签名文件、连接配置、日志、截图和安装包保留在版本库外。

构建需要 JDK 17 和 Android SDK 35，`local.properties` 配置 `sdk.dir`。日常安装包用 `./gradlew :app:assembleStandardOptimized`，输出位于 `app/build/outputs/apk/standard/optimized/`，包名为 `dev.lbh.remotework.debug`。该版本使用本地调试签名，覆盖安装需签名一致。

公开分发时请使用自己的长期签名，在本机或 CI 私密配置 `MOKE_KEYSTORE`、`MOKE_KEYSTORE_PASSWORD`、`MOKE_KEY_ALIAS`、`MOKE_KEY_PASSWORD`，然后构建 `./gradlew :app:assembleStandardRelease`。发布包使用独立包名 `dev.lbh.remotework`。发布前核对签名、对应版本源码和第三方许可。

界面和输入法体验应以实际运行画面为准，模拟器检查不能代替手机真机验收。

本项目是 [Moke](https://github.com/briqt/moke) 的个人使用习惯特化分支。来源与许可见 [版权](COPYRIGHT.md)、[第三方声明](THIRD_PARTY_NOTICES.md) 和 [上游说明](docs/UPSTREAM.md)。
