# 第三方来源与许可

- `kimodo-main/` 包含 NVIDIA Kimodo 上游推理源码及其 SOMA77 骨架定义，保留其原有 Apache-2.0 `LICENSE`、版权和上游文件。公开副本移除了演示/基准数据和其他骨架网格。该目录不包含预训练权重。
- Fabric 工程原有模板许可证保存在 `licenses/Fabric-template-MIT.txt`。其中声明的 MIT 许可和版权通知继续适用于对应的模板来源部分。
- BBS、Minecraft、Fabric Loader、Fabric API、Architectury、Gradle 插件及 Python/Studio 依赖由本机开发或运行环境另行提供/解析。本仓库不包含 BBS 源码/发行 JAR、模型权重、Python 环境或 Node `node_modules`。
- `bridge/profiles/star_welded_thick.json` 是由用户本机拥有或获准使用的 BBS Star 3.6 模型归档生成的 Rig 配置。它不提交到仓库。请只对你有权使用的归档运行本地配置生成步骤，不要把原始模型、贴图或生成配置提交到公开仓库，除非你确认相关许可允许再分发。
- `bridge/profiles/soma77_fk_reference.json` 按其文件内的来源字段由 `kimodo-main/` 中的 SOMA77 骨架定义生成。Kimodo 上游 Apache-2.0 许可证随源码保留。
- 新增和修改的 BBS Kimodo 项目代码按仓库根目录 GPL-3.0-only 授权。第三方文件仍保留各自许可证要求。

此列表是仓库文件来源提示，不替代各依赖及模型发布方提供的正式许可证文本。
