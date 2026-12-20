# BBS Kimodo 1.0.0 正式版

面向 Minecraft 1.20.1、Fabric 和 BBS 2.7 的 Kimodo 动作生成与编辑扩展。仓库包含插件源码、Bridge、Studio 源码和 Kimodo 上游推理源码。项目采用 GPL-3.0-only。

本仓库发布的是源码。它不包含预训练权重、推理虚拟环境、Python/PyTorch/CUDA 安装包、BBS 安装、Star 角色模型网格或贴图。随附的上游代码只保留推理源码和 SOMA77 骨架定义，不含其他角色网格。下载和使用模型时，请遵守各模型上游的许可与访问条件。

## 当前功能

- 在 BBS 回放属性的独立 Kimodo 页面编辑提示词条带、全身关键帧条件和根轨迹条件。
- 本地启动或复用 Kimodo Bridge，生成候选动作，在游戏中预览、选择和写回。
- 从 BBS 回放采样、导入与编辑动作，支持骨架适配、动作冻结和 Studio 工作流。
- 骨架适配器和回放时间轴会标出映射的骨骼。可分别调整当前帧前后的全身关键帧残影数量和颜色。
- 在「推理性能」中选择智能缓存、常驻显存或节省显存，可手动预加载和释放动作模型。
- 在「视口选项」中开启「显示生成约束」，查看全身姿势、根轨迹和冻结区间。
- 右键条带打开「肢体冻结」，填写时间轴范围并勾选要保留的部位。已有动作时默认从已采用的动作捕获，空条带自动读取 BBS 轨道。普通生成处理整条，重生成选区会保留选区外动作。使用手脚扩展映射时请同步更新插件和 Bridge。
- 在「BBS 设置 → Kimodo → 支持作者」查看[爱发电公开赞助名单](https://ifdian.net/a/waitYE?tab=sponsor)。名单可见时，插件每 30 秒在后台向爱发电请求一次公开数据。刷新失败时会提示并保留本次游戏中上次加载的名单。

功能和兼容性以仓库源码及当前发布说明为准。该项目是社区扩展，和 BBS、Fabric、NVIDIA Kimodo 项目没有官方隶属关系。

## 分享自定义骨架适配

在骨架适配器中选择模型、完成映射并点击「校验并保存适配」。对于有本地模型目录的角色，插件将 `kimodo-rig-profile.json` 保存到 `config/bbs/assets/models/<模型目录>/`，与模型的 `config.json` 放在一起。分享模型时可一并附带该文件。

加载时优先读取模型目录中的配置，找不到文件时再读取 `config/bbs-kimodo/rig-profiles/` 中的旧配置。模型骨架结构变化后，请重新校验映射。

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

安装文件为 `plugin/fabric/build/libs/bbs-kimodo-fabric-1.0.0.jar`。Gradle 首次解析尚未缓存的构建依赖时，可移除 `--offline`。

## 准备 Python 推理环境

在仓库根目录运行以下命令，使用 Windows 64 位 Python 3.10–3.13 创建推理环境。安装脚本使用 PyTorch 2.7.1 + CUDA 12.8，面向 RTX 30、40 和 50 系列。环境检查会核对显卡计算能力与 PyTorch 支持的架构。使用本地 NF4 编码器时，在命令末尾加上 `-LocalNF4`。

```powershell
.\tools\setup_inference.ps1 -BasePython "<本地 Python 可执行文件>"
```

启动 Bridge：

```powershell
.\bridge\start_bridge.ps1 -Python "<本地 Python 可执行文件>" -KimodoRoot "<本仓库路径>\kimodo-main" -ModelsDir "<本地模型目录>"
```

在 BBS 设置中将「Kimodo 工程目录」指向仓库根目录，点击「快速检测」核对目录结构。检测项包括 Studio 构建产物，构建方法见下文。点击 Python 路径旁的「自动匹配」可查找工程内的解释器。插件会根据工程目录定位动作结果文件。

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
