<p align="center">
  <img width="96" height="96" src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="阅读 NG" />
</p>

# 阅读 NG · 章节复制与导出

基于 [阅读 NG](https://github.com/joestar817/legado_NG) 的 Android 阅读器增量分支。适合把小说或专业书的指定章节整理成完整文本，再交给 ChatGPT 或其他工具分析。复制、字数统计和文件导出均在应用内运行，无需 AI 模型、API Key 或 MCP 服务。

**[下载 APK](https://github.com/zoeyzhang233666/legado-ng-chapter-transfer/releases/latest/download/Legado-NG-Chapter-Transfer.apk)** · [发布说明](https://github.com/zoeyzhang233666/legado-ng-chapter-transfer/releases/latest) · [提交问题](https://github.com/zoeyzhang233666/legado-ng-chapter-transfer/issues) · [上游使用帮助](app/src/main/assets/web/help/md/appHelp.md)

## 安装

1. 在 Android 手机上下载 `Legado-NG-Chapter-Transfer.apk`。
2. 打开 APK 并按 Android 提示完成安装。最低支持 Android 5.0（API 21），发布验收使用 Android 15。
3. 通过书架导入本地 TXT、EPUB，或者使用已配置的书源打开有权处理的在线书籍。

Release 提供独立的签名调试包 `io.legado.app.ng.debug`，可与上游正式包 `io.legado.app.ng.release` 并装。两个包各自保存书架、书源和阅读进度。从本仓库的 v0.1.0 Release 可覆盖升级；GitHub Actions 的临时调试包可能使用不同签名。

## 复制和导出章节

1. **一键复制当前章**。轻点正文中央，再点左右悬浮工具栏或底栏的「复制本章」。两个位置均默认显示，也可在「界面 → 浮窗 → 布局与操作 → 侧边工具栏管理」或「更多 → 底部工具栏」里调整位置和显隐。
2. **从阅读目录批量复制**。轻点正文后打开「目录」，长按某章可进入多选，并自动勾选该章。目录顶部的多选按钮也能直接进入。随后可逐章勾选，或用菜单里的连续范围、全选、反选和清除选择。
3. **复制或存为文件**。点「复制所选章节」或「导出章节」，按原书顺序合并章节，保留标题、段落和换行。文件格式为 UTF-8 TXT 或 Markdown。

### 选用提示词

长按任一「复制本章」按钮打开「章节提示词库」。也可以从阅读页右上角菜单或章节目录菜单进入。提示词可新增、编辑和删除。选择一条后，后续单章和批量复制都会把它加在正文最前面；批量复制只添加一次。选择「不添加提示词」可随时恢复纯正文复制。提示词保存在手机上，复制时不会调用 AI 服务。

### 临时阅读和书架

退出未收藏的小说或文字书时直接返回。想收藏时，在阅读页右上角菜单点「放入书架」，也可在书籍详情页手动添加。

目录字数按正文的非空白 Unicode 字符统计，标点计入。未获取正文的在线章节字数保持未知，可用「获取所选章节字数」主动获取。已复制标记按书籍保存，可在目录筛选未复制章节或重置记录。导出文件不计入复制记录。

本地 TXT 和 EPUB 可离线使用。在线章节优先读取已有缓存，缺少正文时使用该书原有的书源配置。遇到章节读取失败时，应用会指出失败章节。超出剪贴板容量时会保留原剪贴板并提供导出入口。极端超长且无换行的 TXT 仍受上游分章限制。

从 v0.2.1 起，启动应用和启动阅读相关服务都不会弹出「请求后台权限」提示。阅读和章节复制可在 Android 的默认电池优化设置下使用。

## 原有阅读能力

沿用阅读 NG 的书源下载和管理、联网搜书、书架、阅读设置、本地书籍解析、正文缓存、AI、Skills 和 MCP。上游使用说明和英文简介可查阅 [阅读 NG 文档](app/src/main/assets/web/help/md/appHelp.md)和[上游英文 README](English.md)。

本分支基于 2026-12-02 的上游提交 [53a8aa6](https://github.com/joestar817/legado_NG/commit/53a8aa68740d5078a812e29f34019584d61b6b49)。阅读 NG 延续了阅读 Sigma 和 Legado 的书源规则与阅读功能。

## 构建与测试

需要 JDK 17、Android SDK API 36 以及可访问构建依赖的网络。建议使用 Git 克隆，Gradle 通过提交数生成 Android 版本号。

```bash
git clone https://github.com/zoeyzhang233666/legado-ng-chapter-transfer.git
cd legado-ng-chapter-transfer
./gradlew :app:assembleAppDebug
```

APK 位于 `app/build/outputs/apk/app/debug/`。Release 页面提供安装包和 SHA-256 校验清单，可执行 `shasum -a 256 -c SHA256SUMS.txt` 核对下载文件。上游的正式签名构建流程使用维护者自己的签名配置。

v0.2.0 的 45 项章节复制专项测试和 36 项书源、书架、Skills、MCP 相关回归通过。Android 15 模拟器通过 7 项设备测试，覆盖本地 TXT、EPUB、在线章节、目录长按与多选、复制记录、导出、工具栏、提示词和手动入架。

首个版本在 Android 15 模拟器验证了本地 TXT、EPUB、在线分页及失败处理、目录多选、复制记录、两种文件导出和大文本回退。目录、章节缓存及文本处理专项共 28 项 JVM 测试通过，书源导入、书架、Skills 和 MCP 回归共 27 项通过。全量 JVM 回归在部分朗读、书架分组和界面用例失败后停止。当前工作流详情见 [GitHub Actions](https://github.com/zoeyzhang233666/legado-ng-chapter-transfer/actions)。

## 使用范围

本项目提供阅读器及文本处理功能。书籍、书源和订阅源由使用者配置或导入。请仅复制、导出和分享你有权处理的内容。反馈时请附应用版本、Android 版本、书籍格式和复现步骤。

## 动态主题与动效素材来源

Legado NG 的“湖畔樱花”“好奇猫咪”动态主题及播放器“雨夜”动效，使用了由 Wallpaper Engine 创意工坊社区作品适配而来的场景素材。本项目免费开源，不单独销售这些素材：

- “湖畔樱花”：取材自 [Workshop 3056182945「樱花」](https://steamcommunity.com/sharedfiles/filedetails/?id=3056182945)
- “好奇猫咪”：取材自 [Workshop 3455074362「4K Curious Cats (PHONE)」](https://steamcommunity.com/sharedfiles/filedetails/?id=3455074362)
- “雨夜”：取材自 [Workshop 3503882817「Convenience Store in the Rain」](https://steamcommunity.com/sharedfiles/filedetails/?id=3503882817)

原作品著作权归各自作者所有。如权利人认为相关使用不当，请通过本仓库的 Issues 联系维护者。

## 致谢

感谢以下项目提供的代码、设计与实现参考：

- [gedoor/legado](https://github.com/gedoor/legado) — Legado 原项目，为规则生态和核心阅读能力奠定了基础。
- [Luoyacheng/legado-E](https://github.com/Luoyacheng/legado-E) — 阅读 Sigma，Legado NG 最初的直接代码基础。
- [Rimchars/legado](https://github.com/Rimchars/legado) — 阅读Archive，AI 多角色分镜与角色化朗读的重要灵感来源，也为部分旧设备兼容性问题的定位和修复提供了参考。
- [LegadoTeam/legado](https://github.com/LegadoTeam/legado) — 阅读 Beta，Legado NG 的单文件 JavaScript 书源支持直接参考了其实现。
- [skybbk1001/legadoT](https://github.com/skybbk1001/legadoT) — 阅读 T；Legado NG 所参考的单文件 JavaScript 书源方案最初由该项目作者实现。
- [HapeLee/legado-with-MD3](https://github.com/HapeLee/legado-with-MD3) — 主题体系相关设计参考。
- [rikkahub/rikkahub](https://github.com/rikkahub/rikkahub) — AI 服务商管理、模型配置和聊天体验的重要参考。
- 感谢本项目使用的所有开源依赖、素材作者、贡献者和测试者。

## 许可证

项目源代码基于 [GNU General Public License v3.0](LICENSE) 开源。第三方素材的权利归各自作者所有，并按上方来源说明使用和处理。
