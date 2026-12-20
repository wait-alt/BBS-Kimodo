# BBS Kimodo 1.0.0

Fabric 客户端插件，适用于 Minecraft 1.20.1、BBS 2.7 和 Java 17。通过回放属性中的 Kimodo 页面编辑提示词条带、全身关键帧和根轨迹，预览并写回生成的动作。

在本机准备好 BBS 编译输出和 Star 骨架配置后，在本目录运行以下命令。

```powershell
.\gradlew.bat :fabric:build -Pbbs_source="<BBS 2.7 源码目录>"
```

安装时使用 `fabric/build/libs/bbs-kimodo-fabric-1.0.0.jar`。退出游戏后替换 mods 目录中旧版 Kimodo 插件，确保只启用一个版本。工程目录及 Bridge 配置见[项目说明](../README.md)。
