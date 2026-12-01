# 第三方材料与许可证说明

仓库根目录的 `LICENSE` 只适用于由 DSHA 项目作者拥有、并且有权授权的原创材料。
本仓库是一个包含第三方材料的聚合作品；第三方材料不会因为根目录许可证而被重新授权。

目前已知的第三方材料包括：

- **DeepSeek Harness (`@deepseek-ai/dsh`)**：官方包的 `package.json` 声明为 MIT；其源代码、包和依赖仍按官方及各自随附的许可证使用。
- **Termux `terminal-emulator` / `terminal-view`**：相关说明和 Apache 2.0 文本位于 `tools/termux-jni/`；这些组件仍按 Apache 2.0 使用。
- **`dsh-web-mobile`**：`app/src/main/assets/builtin-plugins/dsh-web-mobile/` 自带自己的 MIT 许可证和作者声明，不受根目录非商业许可改写。
- 其他依赖、插件、字体、资源、运行时和下载的底包，按其各自的 `LICENSE`、`NOTICE`、`package.json` 或发行页面条款使用。

分发或打包时请保留这些第三方许可证和归属声明。无法确认某个文件归属时，不要把它标记为 DSHA 原创或移除原有许可证。
