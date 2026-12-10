package com.shingnow.pvz2editor;

import java.io.File;
import java.io.IOException;

import bin.mt.plugin.api.PluginContext;
import bin.mt.plugin.api.preference.PluginPreference;

public class Pvz2EditorPreference implements PluginPreference {

    @Override
    public void onBuild(PluginContext context, Builder builder) {
        builder.title("{plugin_name}")
                .subtitle(LocalEditorServer.isRunning()
                        ? "本地桥接运行中 :" + LocalEditorServer.getPort()
                        : "本地桥接未启动");

        builder.addHeader("启动编辑器");

        builder.addText("打开关卡编辑器（MT 内置浏览器）", "open_builtin")
                .summary("通过本地桥接服务启动，导出与转换文件直接写入下方保存目录")
                .onClick((pluginUI, item) -> openWithBridge(context, true));

        builder.addText("在外部浏览器打开", "open_external")
                .summary("使用手机系统浏览器 / Chrome / Via 打开，同样支持直写保存目录")
                .onClick((pluginUI, item) -> openWithBridge(context, false));

        builder.addText("停止本地桥接服务", "stop_server")
                .summary(LocalEditorServer.isRunning() ? "点击关闭后台 HTTP 服务" : "当前未运行")
                .onClick((pluginUI, item) -> {
                    LocalEditorServer.stop();
                    context.showToast("已停止本地桥接服务");
                    item.getPreferenceScreen().recreate();
                });

        builder.addHeader("路径设置");

        builder.addInput("编辑器 HTML 文件路径", LocalEditorServer.PREF_HTML_PATH)
                .hint("例如：/storage/emulated/0/Download/PVZ2关卡编辑器 v1.6.13.html")
                .defaultValue(LocalEditorServer.DEFAULT_HTML_PATH)
                .valueAsSummary();

        builder.addInput("导出 / 转换保存目录", LocalEditorServer.PREF_EXPORT_DIR)
                .hint("例如：/storage/emulated/0/Download/PVZ2")
                .defaultValue(LocalEditorServer.DEFAULT_EXPORT_DIR)
                .valueAsSummary();
    }

    private void openWithBridge(PluginContext context, boolean builtin) {
        String htmlPath = context.getPreferences()
                .getString(LocalEditorServer.PREF_HTML_PATH, LocalEditorServer.DEFAULT_HTML_PATH);
        if (htmlPath == null || !new File(htmlPath.trim()).isFile()) {
            context.showToast("未找到 HTML 文件，请先检查下方路径设置");
            return;
        }
        try {
            int port = LocalEditorServer.ensureStarted(context);
            String url = "http://127.0.0.1:" + port + "/?mt_bridge=1";
            if (builtin) {
                context.openBuiltinBrowser(url, true);
            } else {
                context.openBrowser(url);
            }
        } catch (IOException e) {
            context.log("Start LocalEditorServer failed", e);
            context.showToast("启动本地桥接服务失败：" + e.getMessage());
        }
    }
}
