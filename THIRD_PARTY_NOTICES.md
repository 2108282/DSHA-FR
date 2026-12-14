# 第三方材料与许可证说明

仓库根目录的 `LICENSE` 只适用于由 DSHA 项目作者拥有、并且有权授权的原创材料。
本仓库是一个包含第三方材料的聚合作品；第三方材料不会因为根目录许可证而被重新授权。

目前已知的第三方材料包括：

- **DeepSeek Harness (`@deepseek-ai/dsh`)**：官方包的 `package.json` 声明为 MIT；其源代码、包和依赖仍按官方及各自随附的许可证使用。
- **根文件系统、Ubuntu、Node.js、pnpm 及其他系统软件**：按各自发行版、包和底包中的许可证使用。
- **内置插件和 overlay**：每个插件的 `package.json`、`LICENSE` 或来源仓库声明优先；不要用根目录许可证覆盖作者已有的 MIT 或其他许可。
- **Microsoft TypeScript 6.0.3** 随 Full 和 Lite 中的 Mobile Lite 分发。私有运行库归 Microsoft Corporation 版权所有，随附 [Apache-2.0 许可证](rootfs-overlay/root/dsh-mobile-lite/vendor/typescript/LICENSE.txt) 和 [第三方声明](rootfs-overlay/root/dsh-mobile-lite/vendor/typescript/ThirdPartyNoticeText.txt)。

分发或打包时请保留第三方许可证和归属声明。无法确认某个文件归属时，不要把它标记为 DSHA 原创或移除原有许可证。
