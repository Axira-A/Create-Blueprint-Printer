# 机械动力：蓝图打印枪 | Create: Blueprint Printer 1.1.0

在生存模式中预览机械动力蓝图，准备建材，用手持打印枪完成建造。队友可以一起打印。

## 编译

使用 64 位 JDK 21。项目自带 Gradle 9.2.1 Wrapper，首次构建需要联网下载依赖。在解压后的项目根目录运行以下命令。

Windows PowerShell

```powershell
.\gradlew.bat build
```

Linux / macOS

```sh
sh gradlew build
```

生成文件为 `build/libs/create-blueprint-printer-1.21.1-1.1.0.jar`。

编译时 Gradle 会自动获取联动接口。如果已备好 `build.gradle` 中列出的十个联动模组，也可以通过 `-PcompatModsDir=目录路径` 指定本地 JAR 目录。每个模组只保留一个对应版本，Sable 和 Create Aeronautics 使用原始发布包。

## 安装

在 Minecraft 1.21.1、NeoForge 21.1.264 和 Create 6.0.10 环境中，将生成的 JAR 放入 `mods` 文件夹。多人游戏请在客户端和服务端安装相同版本。联动模组按需安装。

Vitalink Studio · All Rights Reserved
