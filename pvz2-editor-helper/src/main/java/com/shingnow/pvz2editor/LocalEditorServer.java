package com.shingnow.pvz2editor;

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

import bin.mt.plugin.api.PluginContext;

/**
 * Lightweight 127.0.0.1 HTTP server that serves the user's local PVZ2 Level Editor HTML
 * and persists exported/converted JSON or RTON payloads directly to phone storage.
 */
public final class LocalEditorServer {
    public static final String PREF_HTML_PATH = "editor_html_path";
    public static final String PREF_EXPORT_DIR = "export_dir";
    public static final String DEFAULT_HTML_PATH = "/storage/emulated/0/Download/PVZ2关卡编辑器.html";
    public static final String DEFAULT_EXPORT_DIR = "/storage/emulated/0/Download/PVZ2";

    private static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    private static final Object LOCK = new Object();

    private static ServerSocket serverSocket;
    private static Thread acceptThread;
    private static volatile PluginContext pluginContext;

    private LocalEditorServer() {}

    public static int ensureStarted(PluginContext context) throws IOException {
        synchronized (LOCK) {
            pluginContext = context;
            if (serverSocket != null && !serverSocket.isClosed()) {
                return serverSocket.getLocalPort();
            }
            ServerSocket ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            serverSocket = ss;
            Thread t = new Thread(() -> acceptLoop(ss), "pvz2-editor-http");
            t.setDaemon(true);
            t.start();
            acceptThread = t;
            return ss.getLocalPort();
        }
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

    public static boolean isRunning() {
        synchronized (LOCK) {
            return serverSocket != null && !serverSocket.isClosed();
        }
    }

    public static int getPort() {
        synchronized (LOCK) {
            return (serverSocket != null && !serverSocket.isClosed()) ? serverSocket.getLocalPort() : -1;
        }
    }

    private static void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            try {
                final Socket client = ss.accept();
                Thread worker = new Thread(() -> handleClient(client), "pvz2-editor-req");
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
                writeJson(out, 200, "OK", "{\"ok\":true}");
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

    private static void serveEditorHtml(OutputStream out) throws IOException {
        String htmlPath = getConfiguredHtmlPath();
        File file = new File(htmlPath);
        if (!file.isFile() || !file.canRead()) {
            String missingHtml = buildMissingHtmlPage(htmlPath);
            byte[] bytes = missingHtml.getBytes(StandardCharsets.UTF_8);
            writeHeaders(out, 404, "Not Found", "text/html; charset=utf-8", bytes.length);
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
        String exportDirPath = getConfiguredExportDir();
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
        String exportDirPath = getConfiguredExportDir();
        String reqDir = extractQueryParam(req.query, "dir");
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
                    String lower = f.getName().toLowerCase(Locale.ROOT);
                    if (!lower.endsWith(".json") && !lower.endsWith(".rton")) {
                        continue;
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

    private static String getConfiguredHtmlPath() {
        PluginContext ctx = pluginContext;
        if (ctx == null) return DEFAULT_HTML_PATH;
        SharedPreferences prefs = ctx.getPreferences();
        String val = prefs.getString(PREF_HTML_PATH, DEFAULT_HTML_PATH);
        return (val == null || val.trim().isEmpty()) ? DEFAULT_HTML_PATH : val.trim();
    }

    private static String getConfiguredExportDir() {
        PluginContext ctx = pluginContext;
        if (ctx == null) return DEFAULT_EXPORT_DIR;
        SharedPreferences prefs = ctx.getPreferences();
        String val = prefs.getString(PREF_EXPORT_DIR, DEFAULT_EXPORT_DIR);
        return (val == null || val.trim().isEmpty()) ? DEFAULT_EXPORT_DIR : val.trim();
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

    private static String buildMissingHtmlPage(String htmlPath) {
        return "<!doctype html><html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>未找到编辑器 HTML</title>"
                + "<style>body{font-family:sans-serif;padding:20px;line-height:1.6;background:#111b15;color:#e5efe8;}"
                + "code{background:#1d2d23;padding:3px 6px;border-radius:6px;word-break:break-all;}</style></head><body>"
                + "<h2>未找到 PVZ2 关卡编辑器 HTML 文件</h2>"
                + "<p>当前配置路径：<code>" + escapeHtml(htmlPath) + "</code></p>"
                + "<p>请返回 MT 管理器插件设置，将该路径改为手机中实际的 <code>PVZ2关卡编辑器 vX.Y.Z.html</code> 完整路径后再打开。</p>"
                + "</body></html>";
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
