# 参与续端

本项目是 Moke 的个人使用习惯特化分支。问题和建议请提交到[本仓库 Issues](https://github.com/Komorebi-G/resume-terminal/issues)，并附设备、Android 版本、主机环境和复现步骤。

构建使用 JDK 17 与 Android SDK 35；项目根的 `local.properties` 配置 `sdk.dir`。日常开发分支为 `main`，构建与使用说明见 [README](../README.md) 和 [SETUP](../docs/SETUP.md)。

版本统一用 Git 维护。功能修改及时提交，每次交付安装包前提交代码并创建对应标签；实验在独立分支进行，回退前保存实验提交，确保安装包可以追溯到具体提交。

修改终端组件时保留 Apache-2.0 版权与许可，并验证相关输入或渲染行为。Android 产品代码使用 GPL-3.0-or-later。提交采用 Conventional Commits，Kotlin 遵循官方代码风格。

分发新 APK 前递增 `versionCode`，运行改动涉及的检查，并验证最终安装包。当前日常包为 `dev.lbh.remotework.debug`，覆盖安装需要相同签名。界面改动需查看实际画面与受影响操作。

原始 Moke 参与指南与历史记录保存在 Git 历史和本机项目归档中。
