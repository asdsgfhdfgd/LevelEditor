package com.shingnow.pvz2editor.shell;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * Lightweight 127.0.0.1 HTTP server on a fixed preferred port (18520..18529)
 * so WebView localStorage persists across launches, serving the user's local
 * PVZ2 Level Editor HTML and providing direct phone storage read/write endpoints.
 */
public final class LocalEditorServer {
    public static final String PREFS_NAME = "pvz2_shell_prefs";
    public static final String PREF_HTML_PATH = "editor_html_path";
    public static final String PREF_EXPORT_DIR = "export_dir";
    public static final String DEFAULT_EXPORT_DIR = "/storage/emulated/0/Download/PVZ2";

    private static final int PREFERRED_PORT_START = 18520;
    private static final int PREFERRED_PORT_END = 18529;
    private static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    private static final Object LOCK = new Object();

    private static ServerSocket serverSocket;
    private static Thread acceptThread;
    private static volatile Context appContext;

    private LocalEditorServer() {}

    public static int ensureStarted(Context context) throws IOException {
        synchronized (LOCK) {
            if (context != null) {
                appContext = context.getApplicationContext();
            }
            if (serverSocket != null && !serverSocket.isClosed()) {
                return serverSocket.getLocalPort();
            }
            ServerSocket ss = bindPreferredSocket();
            serverSocket = ss;
            Thread t = new Thread(() -> acceptLoop(ss), "pvz2-shell-http");
            t.setDaemon(true);
            t.start();
            acceptThread = t;
            return ss.getLocalPort();
        }
    }

    private static ServerSocket bindPreferredSocket() throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        for (int port = PREFERRED_PORT_START; port <= PREFERRED_PORT_END; port++) {
            try {
                return new ServerSocket(port, 50, loopback);
            } catch (IOException ignored) {
            }
        }
        return new ServerSocket(0, 50, loopback);
    }

    public static void stop() {
        synchronized (LOCK) {
            if (serverSocket != null) {
                try {
                    serverSocket.close();
                } catch (IOException ignored) {
                }
                serverSocket = null;
            }
            acceptThread = null;
        }
    }

    public static int getPort() {
        synchronized (LOCK) {
            return (serverSocket != null && !serverSocket.isClosed()) ? serverSocket.getLocalPort() : -1;
        }
    }

    public static String getHtmlPath(Context context) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs == null) return "";
        String val = prefs.getString(PREF_HTML_PATH, "");
        return val == null ? "" : val.trim();
    }

    public static void setHtmlPath(Context context, String path) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs != null) {
            prefs.edit().putString(PREF_HTML_PATH, path == null ? "" : path.trim()).apply();
        }
    }

    public static String getExportDir(Context context) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs == null) return DEFAULT_EXPORT_DIR;
        String val = prefs.getString(PREF_EXPORT_DIR, DEFAULT_EXPORT_DIR);
        return (val == null || val.trim().isEmpty()) ? DEFAULT_EXPORT_DIR : val.trim();
    }

    public static void setExportDir(Context context, String dirPath) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs != null) {
            String clean = dirPath == null ? "" : dirPath.trim();
            if (clean.isEmpty()) {
                prefs.edit().remove(PREF_EXPORT_DIR).apply();
            } else {
                prefs.edit().putString(PREF_EXPORT_DIR, clean).apply();
            }
        }
    }

    private static SharedPreferences getPrefs(Context context) {
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return null;
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            try {
                final Socket client = ss.accept();
                Thread worker = new Thread(() -> handleClient(client), "pvz2-shell-req");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (ss.isClosed()) {
                    break;
                }
            }
        }
    }

    private static void handleClient(Socket client) {
        try (Socket sock = client) {
            sock.setSoTimeout(30000);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            HttpRequest req = readHttpRequest(in);
            if (req == null) {
                return;
            }

            if ("OPTIONS".equalsIgnoreCase(req.method)) {
                writeHeaders(out, 204, "No Content", "text/plain; charset=utf-8", 0);
                out.flush();
                return;
            }

            String path = req.path;
            if ("GET".equalsIgnoreCase(req.method) && ("/".equals(path) || "/index.html".equals(path))) {
                serveEditorHtml(out);
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/ping".equals(path)) {
                writeJson(out, 200, "OK",
                        "{\"ok\":true,\"port\":" + getPort() + ",\"app\":\"pvz2-editor-shell\"}");
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/config".equals(path)) {
                writeConfigJson(out);
                return;
            }

            if ("POST".equalsIgnoreCase(req.method) && "/api/config".equals(path)) {
                handleUpdateConfig(req, out);
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/list".equals(path)) {
                handleListFiles(req, out);
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/read".equals(path)) {
                handleReadFile(req, out);
                return;
            }

            if ("POST".equalsIgnoreCase(req.method) && "/api/save".equals(path)) {
                handleSaveFile(req, out);
                return;
            }

            writeJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Not found\"}");
        } catch (IOException ignored) {
        }
    }

    private static void writeConfigJson(OutputStream out) throws IOException {
        String htmlPath = getHtmlPath(appContext);
        String exportDir = getExportDir(appContext);
        String json = "{\"ok\":true,\"htmlPath\":\"" + escapeJson(htmlPath)
                + "\",\"exportDir\":\"" + escapeJson(exportDir)
                + "\",\"defaultExportDir\":\"" + escapeJson(DEFAULT_EXPORT_DIR) + "\"}";
        writeJson(out, 200, "OK", json);
    }

    private static void handleUpdateConfig(HttpRequest req, OutputStream out) throws IOException {
        String resetExport = extractQueryParam(req.query, "resetExportDir");
        if ("1".equals(resetExport) || "true".equalsIgnoreCase(resetExport)) {
            setExportDir(appContext, "");
        } else {
            String exportDir = extractQueryParam(req.query, "exportDir");
            if (exportDir != null && !exportDir.trim().isEmpty()) {
                File dir = new File(exportDir.trim());
                if (!dir.exists() && !dir.mkdirs()) {
                    writeJson(out, 400, "Bad Request",
                            "{\"ok\":false,\"error\":\"Cannot access directory: " + escapeJson(exportDir) + "\"}");
                    return;
                }
                if (!dir.isDirectory()) {
                    writeJson(out, 400, "Bad Request",
                            "{\"ok\":false,\"error\":\"Not a directory: " + escapeJson(exportDir) + "\"}");
                    return;
                }
                setExportDir(appContext, dir.getAbsolutePath());
            }
        }

        String htmlPath = extractQueryParam(req.query, "htmlPath");
        if (htmlPath != null && !htmlPath.trim().isEmpty()) {
            File f = new File(htmlPath.trim());
            if (!f.isFile() || !f.canRead()) {
                writeJson(out, 404, "Not Found",
                        "{\"ok\":false,\"error\":\"HTML file not found: " + escapeJson(htmlPath) + "\"}");
                return;
            }
            setHtmlPath(appContext, f.getAbsolutePath());
        }

        writeConfigJson(out);
    }

    private static void serveEditorHtml(OutputStream out) throws IOException {
        String htmlPath = getHtmlPath(appContext);
        File file = htmlPath.isEmpty() ? null : new File(htmlPath);
        if (file == null || !file.isFile() || !file.canRead()) {
            String pickerHtml = buildSetupHtmlPage(htmlPath);
            byte[] bytes = pickerHtml.getBytes(StandardCharsets.UTF_8);
            writeHeaders(out, 200, "OK", "text/html; charset=utf-8", bytes.length);
            out.write(bytes);
            out.flush();
            return;
        }

        long len = file.length();
        writeHeaders(out, 200, "OK", "text/html; charset=utf-8", len);
        try (InputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        out.flush();
    }

    private static void handleSaveFile(HttpRequest req, OutputStream out) throws IOException {
        String rawName = extractQueryParam(req.query, "name");
        String safeName = sanitizeFilename(rawName);
        String reqDir = extractQueryParam(req.query, "dir");
        String exportDirPath = (reqDir != null && !reqDir.trim().isEmpty())
                ? reqDir.trim()
                : getExportDir(appContext);

        File dir = new File(exportDirPath);
        if (!dir.exists() && !dir.mkdirs()) {
            writeJson(out, 500, "Internal Server Error",
                    "{\"ok\":false,\"error\":\"Cannot create directory: " + escapeJson(exportDirPath) + "\"}");
            return;
        }
        File target = new File(dir, safeName);
        try (FileOutputStream fos = new FileOutputStream(target)) {
            fos.write(req.body);
            fos.flush();
        } catch (IOException e) {
            writeJson(out, 500, "Internal Server Error",
                    "{\"ok\":false,\"error\":\"" + escapeJson(String.valueOf(e.getMessage())) + "\"}");
            return;
        }
        writeJson(out, 200, "OK",
                "{\"ok\":true,\"path\":\"" + escapeJson(target.getAbsolutePath()) + "\"}");
    }

    private static void handleListFiles(HttpRequest req, OutputStream out) throws IOException {
        String exportDirPath = getExportDir(appContext);
        String reqDir = extractQueryParam(req.query, "dir");
        String mode = extractQueryParam(req.query, "mode");
        if (mode == null || mode.trim().isEmpty()) {
            mode = "level";
        } else {
            mode = mode.trim().toLowerCase(Locale.ROOT);
        }

        File dirFile = (reqDir != null && !reqDir.trim().isEmpty()) ? new File(reqDir.trim()) : null;
        if (dirFile == null || !dirFile.isDirectory()) {
            File exp = new File(exportDirPath);
            if (exp.isDirectory()) {
                dirFile = exp;
            } else {
                File dl = new File("/storage/emulated/0/Download");
                dirFile = dl.isDirectory() ? dl : new File("/storage/emulated/0");
            }
        }
        if (!dirFile.isDirectory()) {
            writeJson(out, 404, "Not Found",
                    "{\"ok\":false,\"error\":\"Directory not found: " + escapeJson(dirFile.getAbsolutePath()) + "\"}");
            return;
        }

        File[] rawList = dirFile.listFiles();
        StringBuilder entriesJson = new StringBuilder("[");
        if (rawList != null) {
            Arrays.sort(rawList, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            });
            boolean first = true;
            for (File f : rawList) {
                boolean isDir = f.isDirectory();
                if (!isDir) {
                    if ("dir".equals(mode)) {
                        continue;
                    }
                    String lower = f.getName().toLowerCase(Locale.ROOT);
                    if ("html".equals(mode)) {
                        if (!lower.endsWith(".html") && !lower.endsWith(".htm")) {
                            continue;
                        }
                    } else {
                        if (!lower.endsWith(".json") && !lower.endsWith(".rton")) {
                            continue;
                        }
                    }
                }
                if (!f.canRead()) {
                    continue;
                }
                if (!first) entriesJson.append(',');
                first = false;
                entriesJson.append("{\"name\":\"").append(escapeJson(f.getName()))
                        .append("\",\"path\":\"").append(escapeJson(f.getAbsolutePath()))
                        .append("\",\"isDir\":").append(isDir)
                        .append(",\"size\":").append(isDir ? 0L : f.length())
                        .append('}');
            }
        }
        entriesJson.append(']');

        String parent = dirFile.getParent();
        String json = "{\"ok\":true,\"dir\":\"" + escapeJson(dirFile.getAbsolutePath())
                + "\",\"parent\":\"" + escapeJson(parent == null ? "" : parent)
                + "\",\"exportDir\":\"" + escapeJson(exportDirPath)
                + "\",\"entries\":" + entriesJson + "}";
        writeJson(out, 200, "OK", json);
    }

    private static void handleReadFile(HttpRequest req, OutputStream out) throws IOException {
        String filePath = extractQueryParam(req.query, "path");
        if (filePath == null || filePath.trim().isEmpty()) {
            writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Missing path\"}");
            return;
        }
        File file = new File(filePath.trim());
        if (!file.isFile() || !file.canRead()) {
            writeJson(out, 404, "Not Found",
                    "{\"ok\":false,\"error\":\"File not found: " + escapeJson(file.getAbsolutePath()) + "\"}");
            return;
        }
        long len = file.length();
        if (len > MAX_BODY_BYTES) {
            writeJson(out, 413, "Payload Too Large", "{\"ok\":false,\"error\":\"File exceeds 64MB limit\"}");
            return;
        }
        writeHeaders(out, 200, "OK", "application/octet-stream", len);
        try (InputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        out.flush();
    }

    private static HttpRequest readHttpRequest(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(1024);
        byte[] tmp = new byte[4096];
        int headerEnd = -1;
        byte[] rawSoFar = null;

        while (headerBuf.size() < 65536) {
            int n = in.read(tmp);
            if (n == -1) {
                return null;
            }
            headerBuf.write(tmp, 0, n);
            rawSoFar = headerBuf.toByteArray();
            headerEnd = indexOfHeaderEnd(rawSoFar);
            if (headerEnd != -1) {
                break;
            }
        }
        if (headerEnd == -1 || rawSoFar == null) {
            return null;
        }

        String headerStr = new String(rawSoFar, 0, headerEnd, StandardCharsets.ISO_8859_1);
        String[] lines = headerStr.split("\r\n");
        if (lines.length == 0) {
            return null;
        }
        String[] reqLine = lines[0].split(" ");
        if (reqLine.length < 2) {
            return null;
        }

        String method = reqLine[0].trim();
        String target = reqLine[1].trim();
        String path = target;
        String query = "";
        int qIdx = target.indexOf('?');
        if (qIdx >= 0) {
            path = target.substring(0, qIdx);
            query = target.substring(qIdx + 1);
        }

        int contentLength = 0;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                if ("content-length".equals(k)) {
                    try {
                        contentLength = Integer.parseInt(lines[i].substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }

        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            throw new IOException("Invalid Content-Length: " + contentLength);
        }

        int bodyStart = headerEnd + 4;
        int alreadyRead = rawSoFar.length - bodyStart;
        byte[] body = new byte[contentLength];
        int copied = Math.min(Math.max(alreadyRead, 0), contentLength);
        if (copied > 0) {
            System.arraycopy(rawSoFar, bodyStart, body, 0, copied);
        }
        int offset = copied;
        while (offset < contentLength) {
            int n = in.read(body, offset, contentLength - offset);
            if (n == -1) {
                throw new IOException("Unexpected EOF reading request body");
            }
            offset += n;
        }
        return new HttpRequest(method, path, query, body);
    }

    private static int indexOfHeaderEnd(byte[] buf) {
        for (int i = 0; i <= buf.length - 4; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                if (key.equals(k)) {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null) return "export.bin";
        String s = raw.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        s = s.replace("..", "").replaceAll("[\\x00-\\x1F:*?\"<>|]", "_").trim();
        if (s.isEmpty() || ".".equals(s)) {
            return "export.bin";
        }
        return s;
    }

    private static void writeHeaders(OutputStream out, int code, String reason, String contentType, long len) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(len).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        sb.append("Access-Control-Allow-Headers: Content-Type\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void writeJson(OutputStream out, int code, String reason, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        writeHeaders(out, code, reason, "application/json; charset=utf-8", bytes.length);
        out.write(bytes);
        out.flush();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\r' -> sb.append("\\r");
                case '\n' -> sb.append("\\n");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String buildSetupHtmlPage(String currentHtmlPath) {
        String tip = (currentHtmlPath == null || currentHtmlPath.isEmpty())
                ? "首次使用请选择手机中的 <code>PVZ2关卡编辑器 vX.Y.Z.html</code>，或在 MT 管理器中直接点击该 HTML 并选择本应用打开。"
                : "未找到已保存的 HTML 文件：<code>" + escapeHtml(currentHtmlPath) + "</code>，请重新选择：";
        return "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>绑定 PVZ2 关卡编辑器</title>"
                + "<style>"
                + "*{box-sizing:border-box;}"
                + ":root{--bg:#080d0a;--surf-1:#121c16;--surf-2:#1a2720;--surf-3:#23342b;--surf-hi:#2c4136;--surf-hi2:#354e41;--ink:#ecf5ef;--muted:#8aa393;--primary:#22c55e;--mono:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;}"
                + "html,body{min-height:100%;margin:0;}"
                + "body{padding:16px;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,'Noto Sans SC',sans-serif;background:var(--bg);color:var(--ink);line-height:1.45;display:flex;align-items:center;justify-content:center;}"
                + ".card{width:100%;max-width:460px;background:var(--surf-3);border-radius:16px;padding:16px;box-shadow:0 16px 40px rgba(0,0,0,0.58);}"
                + ".head{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:8px;}"
                + ".title{margin:0;font-size:15.5px;font-weight:700;color:var(--ink);}"
                + ".add-btn{border:none;border-radius:999px;padding:4px 11px;font-size:12px;font-weight:600;background:#194a30;color:#86efac;cursor:pointer;flex-shrink:0;transition:background-color 0.14s ease;}"
                + ".add-btn:hover{background:#215d3d;}"
                + ".tip{margin:0 0 10px;font-size:12px;color:var(--muted);line-height:1.5;}"
                + ".tip code{background:var(--surf-2);color:var(--ink);padding:1px 6px;border-radius:5px;font-family:var(--mono);font-size:11px;word-break:break-all;}"
                + ".path-bar{display:flex;align-items:center;gap:6px;margin-bottom:10px;}"
                + ".path-input{flex:1;min-width:0;border:none;border-bottom:1px solid rgba(236,245,239,0.18);border-radius:0;background:transparent;color:var(--ink);font-family:var(--mono);font-size:11.5px;padding:5px 2px;outline:none;transition:border-color 0.16s ease,box-shadow 0.16s ease;}"
                + ".path-input:focus{border-bottom-color:#4ade80;box-shadow:inset 0 -1px 0 0 #4ade80;}"
                + ".label-sizer{display:inline-grid;align-items:center;flex-shrink:0;max-width:180px;}"
                + ".label-sizer::after{content:attr(data-value);grid-area:1/1;visibility:hidden;white-space:pre;padding:0 10px;font-size:11.5px;font-weight:500;font-family:inherit;pointer-events:none;}"
                + ".label-pill{grid-area:1/1;width:100%;min-width:0;height:28px;padding:0 10px;border-radius:999px;border:none;background:var(--surf-hi);color:var(--ink);font-size:11.5px;font-weight:500;text-align:center;outline:none;transition:background-color 0.16s ease,box-shadow 0.16s ease;}"
                + ".label-pill::placeholder{color:var(--muted);}"
                + ".label-pill:focus{background:var(--surf-hi2);box-shadow:0 0 0 2px rgba(74,222,128,0.26);}"
                + ".parent-slot{margin-bottom:4px;}"
                + ".list{display:flex;flex-direction:column;gap:4px;max-height:48vh;overflow-y:auto;}"
                + ".row{display:flex;align-items:center;justify-content:space-between;gap:8px;width:100%;text-align:left;background:var(--surf-2);color:var(--ink);border:none;border-radius:10px;padding:8px 10px;cursor:pointer;font-size:12.5px;transition:background-color 0.14s ease;}"
                + ".row:hover{background:#203028;}"
                + ".row.is-parent{background:var(--surf-hi);}"
                + ".row.is-parent:hover{background:var(--surf-hi2);}"
                + ".row.is-parent .name{color:var(--muted);font-weight:600;letter-spacing:1px;}"
                + ".row.is-dir:not(.is-parent) .name{color:#86efac;font-weight:600;}"
                + ".row-main{display:inline-flex;align-items:center;gap:8px;min-width:0;flex:1;}"
                + ".ico{display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;color:var(--muted);}"
                + ".ico-dir,.ico-parent{color:#6ee7a8;}"
                + ".ico-html{color:#7dd3fc;}"
                + ".name{min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}"
                + ".meta{display:inline-flex;align-items:center;flex-shrink:0;font-family:var(--mono);font-size:11px;color:var(--muted);}"
                + ".empty{padding:20px 10px;text-align:center;font-size:12px;color:var(--muted);}"
                + ".bookmarks{display:flex;flex-wrap:wrap;gap:6px;margin-top:10px;}"
                + ".bm-chip{background:var(--surf-hi);color:var(--muted);border:none;border-radius:999px;padding:4px 10px;font-size:11.5px;font-weight:500;cursor:pointer;user-select:none;-webkit-user-select:none;transition:background-color 0.14s ease,color 0.14s ease,transform 0.12s ease;}"
                + ".bm-chip:hover{background:var(--surf-hi2);color:var(--ink);}"
                + ".bm-chip.is-active{background:#194a30;color:#86efac;font-weight:600;}"
                + ".bm-chip.is-custom.pressing{transform:scale(0.92);background:rgba(239,68,68,0.22);color:#fca5a5;}"
                + ".bm-chip.is-custom.del-ready:not(.pressing){background:rgba(239,68,68,0.20);color:#fca5a5;}"
                + ".toast{position:fixed;left:50%;bottom:20px;transform:translateX(-50%) translateY(8px);background:#121c16;color:var(--ink);padding:7px 14px;border-radius:999px;font-size:12px;box-shadow:0 8px 24px rgba(0,0,0,0.45);opacity:0;pointer-events:none;transition:opacity 0.18s ease,transform 0.18s ease;z-index:20;white-space:nowrap;}"
                + ".toast.show{opacity:1;transform:translateX(-50%) translateY(0);}"
                + "</style></head><body><div class='card'>"
                + "<div class='head'><h3 class='title'>绑定 PVZ2 关卡编辑器</h3>"
                + "<button type='button' class='add-btn' id='btnAddBm'>添加</button></div>"
                + "<p class='tip'>" + tip + "</p>"
                + "<div class='path-bar'>"
                + "<input type='text' class='path-input' id='curPath' autocomplete='off' spellcheck='false' placeholder='/storage/emulated/0/...' />"
                + "<div class='label-sizer' id='labelSizer' data-value='显示名'>"
                + "<input type='text' size='1' class='label-pill' id='bmLabel' autocomplete='off' placeholder='显示名' />"
                + "</div></div>"
                + "<div class='parent-slot' id='parentSlot' style='display:none;'></div>"
                + "<div class='list' id='list'><div class='empty'>读取中...</div></div>"
                + "<div class='bookmarks' id='bookmarks'></div>"
                + "</div><div class='toast' id='toast'></div><script>"
                + "const BM_KEY='pvz2_mt_fp_bookmarks_v1';"
                + "const DL_DIR='/storage/emulated/0/Download';"
                + "const ROOT_DIR='/storage/emulated/0';"
                + "const SVGS={"
                + "folder:\"<svg width='15' height='15' viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='1.9' stroke-linecap='round' stroke-linejoin='round'><path d='M3.5 7.5a2 2 0 0 1 2-2h4.2l1.8 2h7a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2v-10z' fill='currentColor' fill-opacity='0.14'/></svg>\","
                + "parent:\"<svg width='15' height='15' viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='1.85' stroke-linecap='round' stroke-linejoin='round'><path d='M3.5 7.5a2 2 0 0 1 2-2h4.2l1.8 2h7a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2v-10z' fill='currentColor' fill-opacity='0.1'/><circle cx='8.5' cy='14' r='1.15' fill='currentColor' stroke='none'/><circle cx='12' cy='14' r='1.15' fill='currentColor' stroke='none'/><circle cx='15.5' cy='14' r='1.15' fill='currentColor' stroke='none'/></svg>\","
                + "html:\"<svg width='15' height='15' viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='1.85' stroke-linecap='round' stroke-linejoin='round'><path d='M14 3.5H6.5a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2h11a2 2 0 0 0 2-2V9L14 3.5z' fill='currentColor' fill-opacity='0.1'/><path d='M14 3.5V9h5.5'/><polyline points='9.5 13 7.5 15 9.5 17'/><polyline points='14.5 13 16.5 15 14.5 17'/></svg>\","
                + "chevron:\"<svg width='13' height='13' viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2.2' stroke-linecap='round' stroke-linejoin='round'><polyline points='9 18 15 12 9 6'/></svg>\""
                + "};"
                + "let curDir='/storage/emulated/0/Download',parentDir='',exportDir='',hotDel=false,hotTimer=null,toastTimer=null;"
                + "function showToast(msg){const t=document.getElementById('toast');if(!t)return;t.textContent=msg;t.classList.add('show');clearTimeout(toastTimer);toastTimer=setTimeout(()=>t.classList.remove('show'),2000);}"
                + "function escHtml(s){return String(s||'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/\"/g,'&quot;');}"
                + "function normDir(p){const s=String(p||'').trim().replace(/\\\\/g,'/');if(!s)return '';return s.length>1?s.replace(/\\/+$/,''):s;}"
                + "function baseName(p){const n=normDir(p);if(!n||n==='/')return '/';const parts=n.split('/').filter(Boolean);return parts[parts.length-1]||'/';}"
                + "function fmtSize(b){const n=Number(b)||0;if(n<1024)return n+' B';if(n<1048576)return (n/1024).toFixed(1)+' KB';return (n/1048576).toFixed(2)+' MB';}"
                + "function cmpNatural(a,b){const pa=String(a||'').split(/(\\d+)/),pb=String(b||'').split(/(\\d+)/),len=Math.max(pa.length,pb.length);for(let i=0;i<len;i++){const sa=pa[i]||'',sb=pb[i]||'';if(sa===sb)continue;const na=/^\\d+$/.test(sa),nb=/^\\d+$/.test(sb);if(na&&nb){const d=Number(sa)-Number(sb);if(d!==0)return d;if(sa.length!==sb.length)return sa.length-sb.length;continue;}const la=sa.toLowerCase(),lb=sb.toLowerCase();if(la!==lb)return la<lb?-1:1;return sa<sb?-1:1;}return 0;}"
                + "function sortEntries(arr){return arr.slice().sort((a,b)=>{const da=a&&a.isDir?0:1,db=b&&b.isDir?0:1;if(da!==db)return da-db;return cmpNatural(a&&a.name,b&&b.name);});}"
                + "function loadBms(){try{const raw=localStorage.getItem(BM_KEY);if(!raw)return[];const a=JSON.parse(raw);return Array.isArray(a)?a.filter(x=>x&&typeof x.path==='string'&&normDir(x.path)).map(x=>({path:normDir(x.path),label:String(x.label||'').trim()||baseName(x.path)})):[];}catch(e){return[];}}"
                + "function saveBms(list){try{localStorage.setItem(BM_KEY,JSON.stringify(list));}catch(e){}}"
                + "function clearHotDel(render=true){const had=hotDel;if(hotTimer){clearTimeout(hotTimer);hotTimer=null;}hotDel=false;if(had&&render)renderBms();}"
                + "function armHotDel(){if(hotTimer){clearTimeout(hotTimer);hotTimer=null;}hotDel=true;hotTimer=setTimeout(()=>clearHotDel(true),2500);}"
                + "function renderBms(){const box=document.getElementById('bookmarks');if(!box)return;const curNorm=normDir(curDir),customs=loadBms();if(!customs.length&&hotDel){clearHotDel(false);}const builtins=[];if(exportDir)builtins.push({path:normDir(exportDir),label:'导出目录'});builtins.push({path:DL_DIR,label:'下载目录'});builtins.push({path:ROOT_DIR,label:'手机根目录'});let h='';builtins.forEach(b=>{const act=b.path&&curNorm&&b.path===curNorm;h+=\"<button type='button' class='bm-chip\"+(act?' is-active':'')+\"' data-path='\"+escHtml(b.path)+\"'>\"+escHtml(b.label)+\"</button>\";});customs.forEach((bm,idx)=>{const act=bm.path&&curNorm&&bm.path===curNorm;h+=\"<button type='button' class='bm-chip is-custom\"+(act?' is-active':'')+(hotDel?' del-ready':'')+\"' data-idx='\"+idx+\"' data-path='\"+escHtml(bm.path)+\"'>\"+escHtml(bm.label)+\"</button>\";});box.innerHTML=h;}"
                + "function syncSizer(){const s=document.getElementById('labelSizer'),i=document.getElementById('bmLabel');if(s&&i)s.dataset.value=i.value||i.placeholder||'显示名';}"
                + "async function loadDir(d){const list=document.getElementById('list'),pSlot=document.getElementById('parentSlot'),pInp=document.getElementById('curPath');if(pSlot){pSlot.innerHTML='';pSlot.style.display='none';}list.innerHTML='<div class=\"empty\">读取目录中...</div>';try{const r=await fetch('/api/list?mode=html&dir='+encodeURIComponent(d||''));const data=await r.json();if(!data.ok)throw new Error(data.error||'读取失败');curDir=data.dir||'';parentDir=data.parent||'';exportDir=data.exportDir||'';if(pInp&&document.activeElement!==pInp)pInp.value=curDir||'/';renderBms();if(parentDir&&pSlot){const up=document.createElement('button');up.type='button';up.className='row is-dir is-parent';up.innerHTML=\"<span class='row-main'><span class='ico ico-parent'>\"+SVGS.parent+\"</span><span class='name'>...</span></span><span class='meta'>上一级</span>\";up.onclick=()=>loadDir(parentDir);pSlot.appendChild(up);pSlot.style.display='block';}const entries=sortEntries(Array.isArray(data.entries)?data.entries:[]);if(!entries.length){list.innerHTML='<div class=\"empty\">当前目录没有子文件夹或 .html 文件</div>';return;}list.innerHTML='';for(const item of entries){const b=document.createElement('button');b.type='button';b.className='row'+(item.isDir?' is-dir':'');b.innerHTML=\"<span class='row-main'><span class='ico \"+(item.isDir?'ico-dir':'ico-html')+\"'>\"+(item.isDir?SVGS.folder:SVGS.html)+\"</span><span class='name'>\"+escHtml(item.name)+\"</span></span><span class='meta'>\"+(item.isDir?SVGS.chevron:fmtSize(item.size))+\"</span>\";b.onclick=async()=>{if(item.isDir){loadDir(item.path);return;}const sr=await fetch('/api/config?htmlPath='+encodeURIComponent(item.path),{method:'POST'});const sd=await sr.json();if(sd.ok){location.replace('/'+(location.search||'?mt_bridge=1'));}else{showToast(sd.error||'设置失败');}};list.appendChild(b);}}catch(e){list.innerHTML='<div class=\"empty\">'+escHtml(e.message)+'（若刚授予权限请刷新重试）</div>';renderBms();}}"
                + "const pathInp=document.getElementById('curPath');if(pathInp){pathInp.addEventListener('keydown',e=>{if(e.key==='Enter'){e.preventDefault();pathInp.blur();const v=normDir(pathInp.value);if(v)loadDir(v);}});pathInp.addEventListener('blur',()=>{const v=normDir(pathInp.value);if(v&&v!==normDir(curDir))loadDir(v);});}"
                + "const lblInp=document.getElementById('bmLabel');if(lblInp){lblInp.addEventListener('input',syncSizer);syncSizer();}"
                + "document.getElementById('btnAddBm').onclick=()=>{const target=normDir((pathInp?pathInp.value:'')||curDir);if(!target)return;const label=(lblInp?lblInp.value.trim():'')||baseName(target);const list=loadBms(),idx=list.findIndex(x=>normDir(x.path)===target);if(idx>=0)list[idx]={path:target,label};else list.push({path:target,label});saveBms(list);if(lblInp){lblInp.value='';syncSizer();}renderBms();showToast('已添加目录胶囊：'+label);};"
                + "(function(){const box=document.getElementById('bookmarks');let tm=null,el=null,lg=false;const clr=()=>{if(tm){clearTimeout(tm);tm=null;}if(el){el.classList.remove('pressing');el=null;}};box.addEventListener('pointerdown',e=>{lg=false;const c=e.target.closest('.bm-chip.is-custom[data-idx]');if(!c||hotDel)return;clr();el=c;c.classList.add('pressing');const idx=Number(c.dataset.idx);tm=setTimeout(()=>{lg=true;clr();const l=loadBms();if(idx>=0&&idx<l.length){l.splice(idx,1);saveBms(l);}if(l.length>0)armHotDel();else clearHotDel(false);renderBms();showToast('已移除目录胶囊（点选可连删）');},600);});['pointerup','pointercancel'].forEach(ev=>box.addEventListener(ev,()=>{clr();if(lg)setTimeout(()=>{lg=false;},80);}));box.addEventListener('pointerleave',clr);box.addEventListener('click',e=>{if(lg){lg=false;return;}const cc=e.target.closest('.bm-chip.is-custom[data-idx]');if(cc&&hotDel){const idx=Number(cc.dataset.idx),l=loadBms();if(idx>=0&&idx<l.length){l.splice(idx,1);saveBms(l);}if(l.length>0)armHotDel();else clearHotDel(false);renderBms();return;}const c=e.target.closest('.bm-chip[data-path]');if(c&&c.dataset.path)loadDir(c.dataset.path);});document.addEventListener('pointerdown',e=>{if(hotDel&&!e.target.closest('#bookmarks'))clearHotDel(true);},true);})();"
                + "loadDir(curDir);"
                + "</script></body></html>";
    }

    private static final class HttpRequest {
        final String method;
        final String path;
        final String query;
        final byte[] body;

        HttpRequest(String method, String path, String query, byte[] body) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.body = body;
        }
    }
}
