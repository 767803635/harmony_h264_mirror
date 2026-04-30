# Harmony / OpenHarmony Hypium Mirror Standalone (Java)

这是一个面向 Windows 的 Java standalone 投屏项目，用于通过 `hdc` 连接 Harmony / OpenHarmony 设备，并调用 Hypium 扩展能力打开桌面镜像窗口。

该项目基于 `DevecoTesting-Hypium` 的 PyCharm 插件实现思路做了 standalone 移植与整理，目标是把原本依赖 IDE/PyCharm 插件环境的能力，收敛为可单独编译、单独运行、便于公开发布的 Java 项目。

当前仓库的唯一主项目是 Java 版本：

- 主入口：`standalone/HypiumStandalone.java`
- 编译脚本：`compile_standalone.bat`
- 打包脚本：`build_exe.bat`

仓库内保留 `DevecoTesting-Hypium/lib/` 下的依赖 jar，方便外部用户直接拉取后编译。

---

## 目录说明

```text
standalone/
  HypiumStandalone.java
  com/intellij/...               Java 兼容垫片类

DevecoTesting-Hypium/lib/
  *.jar                          编译和运行所需依赖

compile_standalone.bat          编译 Java standalone
build_exe.bat                   用 jpackage 生成 Windows app-image
inspect_hokit/                  研究/探针代码，不是主程序入口
```

---

## 环境要求

### 1. JDK

需要完整 JDK 17+ 或 21+，并满足以下任一条件：

- 已设置 `JAVA_HOME`
- 或 `javac` / `jar` / `jpackage` 已加入 `PATH`

说明：

- `compile_standalone.bat` 需要 `javac`
- `build_exe.bat` 需要 `javac`、`jar`、`jpackage`
- `jpackage` 需要完整 JDK，JRE 或裁剪版运行时通常不包含它

### 2. 设备工具

运行期需要可用的 `hdc`。你可以：

- 直接把 `hdc.exe` 放在仓库根目录，或
- 将 `hdc` 加入系统 `PATH`

### 3. 设备侧条件

设备需要：

- 开启调试连接
- 能被 `hdc list targets` 识别
- 允许使用 Hypium / uitest 相关能力

---

## 编译

在仓库根目录执行：

```bat
compile_standalone.bat
```

成功后，Java class 会输出到 `standalone/` 对应目录旁。

如果失败，优先检查：

1. `JAVA_HOME` 是否指向完整 JDK
2. `javac` 是否可执行
3. `DevecoTesting-Hypium/lib/` 是否完整保留

---

## 打包 Windows 可执行目录

在仓库根目录执行：

```bat
build_exe.bat
```

该脚本会：

1. 先调用 `compile_standalone.bat`
2. 生成 `build/jpackage-input/hypium-standalone.jar`
3. 复制 `DevecoTesting-Hypium/lib/` 到打包输入目录
4. 使用 `jpackage` 产出 Windows app-image

默认输出位置：

```text
dist/HypiumMirror/
```

最终可执行文件：

```text
dist/HypiumMirror/HypiumMirror.exe
```

---

## 运行说明

这个项目走的是 Java + Hypium 扩展链路，大致流程如下：

```text
Windows Java standalone
  -> hdc 检测设备
  -> 清理旧的 uitest / 转发状态
  -> 推送并确保设备端扩展可用
  -> 启动 Hypium 扩展
  -> 建立本地端口转发
  -> 打开桌面镜像窗口
```

如果你已经具备：

- 正常可用的 `hdc`
- 已连接的 Harmony / OpenHarmony 设备
- 可用的 Hypium 相关依赖环境

那么可以先完成编译，再按你的 Java 启动方式运行 `HypiumStandalone`。

---

## 常见问题

### 1. 找不到 `javac.exe`

说明当前不是完整 JDK 环境。请安装 JDK 17+ / 21+，并设置 `JAVA_HOME` 或配置 `PATH`。

### 2. 找不到 `jpackage.exe`

说明当前 JDK 不完整，或未配置环境变量。`build_exe.bat` 只能在带 `jpackage` 的完整 JDK 上运行。

### 3. 设备不可见

先确认：

```bat
hdc list targets
```

能正常看到设备后，再运行 Java standalone。

---

## 关于 `inspect_hokit/`

`inspect_hokit/` 里的内容是研究/探针代码，用于分析或验证相关能力，不是公开发布版的主入口，也不是构建 `HypiumStandalone` 所必需的核心源码。

---

## 当前仓库目标

当前仓库已调整为：

- 仅保留 Java standalone 主项目
- 保留编译所需 jar 依赖，方便他人直接编译
- 去除与此前 Python 迁移实验相关的主说明路径

如果你要公开发布到 GitHub，建议优先保留：

- `standalone/`
- `DevecoTesting-Hypium/lib/`
- `compile_standalone.bat`
- `build_exe.bat`
- 本 README
