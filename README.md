# BBS Kimodo

面向 Minecraft 1.20.1、Fabric 和 BBS 2.7 的 Kimodo 动作生成与编辑扩展。仓库包含插件源码、Bridge、Studio 源码和 Kimodo 上游推理源码。项目采用 GPL-3.0-only。

本仓库发布的是源码。它不包含预训练权重、推理虚拟环境、Python/PyTorch/CUDA 安装包、BBS 安装、Star 角色模型网格或贴图。随附的上游代码只保留推理源码和 SOMA77 骨架定义，不含其他角色网格。下载和使用模型时，请遵守各模型上游的许可与访问条件。

## 当前功能

- 在 BBS 回放属性的独立 Kimodo 页面编辑提示词条带、全身关键帧条件和根轨迹条件。
- 本地启动或复用 Kimodo Bridge，生成候选动作，在游戏中预览、选择和写回。
- 从 BBS 回放采样、导入与编辑动作，并支持动态骨架适配、动作冻结、接触诊断和 Studio 工作流。
- 保留 Java 与 Python 自动化测试。

功能和兼容性以仓库源码及当前发布说明为准。该项目是社区扩展，和 BBS、Fabric、NVIDIA Kimodo 项目没有官方隶属关系。

## 获取 Star 骨架配置

默认 Star Rig 配置由用户本地持有且许可使用的 BBS Star 3.6 模型归档生成。归档、模型网格、贴图和生成出的本机配置不会提交到仓库。

准备本地 Python 环境后，在仓库根目录运行：

```powershell
python bridge/star_bridge.py analyze "<本地 Star 3.6 模型归档.zip>" --output bridge/profiles/archive_report.json
```

检查 `bridge/profiles/star_welded_thick.json` 已生成。这个配置会被 Bridge 用于骨架转换，并由 Fabric 构建复制为插件资源。生成文件已列入忽略规则。

Kimodo 上游源码位于仓库的 `kimodo-main/`，其中不含预训练模型权重。模型需要根据上游说明单独准备，可能需要接受访问许可。Python 环境和依赖也需在本机安装。

## 构建 Fabric 插件

需要 Java 17，并需要可供 Gradle 使用的 BBS 2.7 源码构建目录。该目录不在本仓库中。通过 `bbs_source` 指定本机 BBS 工程：

```powershell
cd plugin
.\gradlew.bat :fabric:build -Pbbs_source="<BBS 2.7 源码目录>" --offline
```

生成的 Fabric JAR 位于 `plugin/fabric/build/libs/`。Gradle 首次解析尚未缓存的构建依赖时，可移除 `--offline`。

## 准备 Python 推理环境

仓库提供 `tools/setup_inference.ps1` 和 `bridge/requirements.txt` 作为环境准备入口。运行时需要兼容的 Python、PyTorch、Kimodo 依赖和经授权获取的模型权重。具体硬件后端取决于本地 Python/PyTorch 与设备驱动配置。

启动 Bridge：

```powershell
.\bridge\start_bridge.ps1 -Python "<本地 Python 可执行文件>" -KimodoRoot "<本仓库路径>\kimodo-main" -ModelsDir "<本地模型目录>"
```

Fabric 插件的 BBS 设置中也需要把 Kimodo 工程目录配置为本仓库路径。插件会使用该目录中的 `bridge/`、`kimodo-main/` 和本地 Python/模型环境。

## 构建 Studio

需要 Node.js/npm：

```powershell
cd studio
npm ci
npm run build
npm test
```

## 自动化检查

Bridge Python 测试使用仓库环境安装 `bridge/requirements.txt` 后运行：

```powershell
python -m unittest discover -s bridge -p "test_*.py"
```

Fabric 回归和构建命令见上方 Gradle 说明。可选 New IK 检查需另外准备匹配版本的 New IK 源码/构建输出。自动化测试不等同于 Minecraft 游戏内视觉验收。

## 许可证

本项目按 GNU GPL v3.0-only 授权，详见 [LICENSE](LICENSE)。第三方源码与依赖的许可证和来源见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) 及各自随附的许可证文件。
