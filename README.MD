# PVZ2 关卡编辑器 MT 管理器插件（Plugin V3）

通过 MT 管理器插件在本地 `127.0.0.1` 启动轻量 HTTP 桥接服务，绕开 Android WebView 对 `blob:` / `data:` 下载的限制，将「导出关卡」与「通用格式转换」生成的 `.json` / `.rton` 文件直接写入手机指定目录。

## 功能说明
- **本地托管 HTML**：读取插件设置中配置的 `PVZ2关卡编辑器 vX.Y.Z.html` 路径并在 MT 内置浏览器（或外部浏览器）打开。
- **直写手机目录**：编辑器检测到 `/?mt_bridge=1` 参数时，点击导出/下载会向本地 `POST /api/save?name=...` 发送原始字节流，插件直接通过 `FileOutputStream` 写入设置好的目标目录。

## 编译打包 `.mtp` 插件安装包

### 方式一：GitHub Actions 云端自动打包（推荐，本机零配置）
1. 在 GitHub 新建一个仓库（公开或私有均可），将本 `mt_plugin/` 目录下的全部文件（含 `.github/`）作为仓库根目录上传/推送上去。
2. 打开仓库顶部的 **Actions** 页面，等待 `Build MT Plugin (.mtp)` 运行完成（约 2~3 分钟）。
3. 在运行结果页底部的 **Artifacts** 中下载 `pvz2-editor-helper-mtp`，解压即可得到 `.mtp` 安装包。

### 方式二：本机命令行 / Android Studio 打包
需准备 **JDK 17+** 与 **Android SDK**（或直接使用 Android Studio 打开 `mt_plugin/` 目录）：

```bash
./gradlew :pvz2-editor-helper:packageReleaseMtp
```

打包完成后，安装包位于：
`mt_plugin/pvz2-editor-helper/build/outputs/mt-plugin/`

## 使用步骤（需 MT 管理器 VIP）
1. 在 MT 管理器中点击编译好的 `.mtp` 文件安装插件。
2. 进入 `侧边栏 -> 工具 -> 插件管理 -> PVZ2 关卡编辑器助手 -> 设置`。
3. 填写手机中「编辑器 HTML 文件路径」与「导出 / 转换保存目录」。
4. 点击「打开关卡编辑器（MT 内置浏览器）」，之后所有导出和转换下载都会直接落盘到指定目录。
