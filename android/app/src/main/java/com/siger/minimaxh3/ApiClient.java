package com.siger.minimaxh3;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

public final class ApiClient {

    private ApiClient() {
    }

    public static JSONObject getJson(String baseUrl, String path, String token, int timeoutMs) throws Exception {
        Exception lastErr = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = open(baseUrl, path, "GET", token, timeoutMs);
                int code = conn.getResponseCode();
                String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (code >= 400) {
                    throw new HttpStatusException(code, extractDetail(body));
                }
                return new JSONObject(body);
            } catch (HttpStatusException he) {
                throw he;
            } catch (Exception e) {
                lastErr = e;
                if (attempt == 0) {
                    try { Thread.sleep(800); } catch (InterruptedException ignored) {}
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw lastErr != null ? lastErr : new Exception("连接失败");
    }

    public static final class HttpStatusException extends Exception {
        public final int code;
        public HttpStatusException(int code, String msg) {
            super("HTTP " + code + ": " + msg);
            this.code = code;
        }
    }

    public static JSONObject postJson(String baseUrl, String path, String token, JSONObject payload, int timeoutMs) throws Exception {
        HttpURLConnection conn = open(baseUrl, path, "POST", token, timeoutMs);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        try {
            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
            int code = conn.getResponseCode();
            String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code >= 400) {
                throw new Exception("HTTP " + code + ": " + extractDetail(body));
            }
            return new JSONObject(body);
        } finally {
            conn.disconnect();
        }
    }

    public static JSONObject deleteJson(String baseUrl, String path, String token, int timeoutMs) throws Exception {
        HttpURLConnection conn = open(baseUrl, path, "DELETE", token, timeoutMs);
        try {
            int code = conn.getResponseCode();
            String body = readStream(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            if (code >= 400) {
                throw new Exception("HTTP " + code + ": " + extractDetail(body));
            }
            return new JSONObject(body);
        } finally {
            conn.disconnect();
        }
    }

    public static void downloadFile(String baseUrl, String path, String token, File destFile) throws Exception {
        HttpURLConnection conn = open(baseUrl, path, "GET", token, 120000);
        File tmp = new File(destFile.getParentFile(), destFile.getName() + ".tmp");
        try {
            int code = conn.getResponseCode();
            if (code >= 400) {
                String body = readStream(conn.getErrorStream());
                throw new Exception("下载失败 HTTP " + code + ": " + extractDetail(body));
            }
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[16384];
                int len;
                while ((len = in.read(buf)) != -1) {
                    out.write(buf, 0, len);
                }
                out.flush();
            }
            if (destFile.exists()) {
                //noinspection ResultOfMethodCallIgnored
                destFile.delete();
            }
            if (!tmp.renameTo(destFile)) {
                throw new Exception("无法保存临时视频文件");
            }
        } catch (Exception e) {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection open(String baseUrl, String path, String method, String token, int timeoutMs) throws Exception {
        String cleanBase = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        if (cleanBase.isEmpty()) {
            throw new Exception("尚未配置 Colab 服务地址");
        }
        URL url = new URL(cleanBase + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("Accept", "application/json");
        if (token != null && !token.trim().isEmpty()) {
            conn.setRequestProperty("X-Access-Token", token.trim());
        }
        return conn;
    }

    private static String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int len;
        while ((len = is.read(buf)) != -1) {
            baos.write(buf, 0, len);
        }
        return baos.toString("UTF-8");
    }

    private static String extractDetail(String body) {
        try {
            JSONObject obj = new JSONObject(body);
            if (obj.has("detail")) {
                return obj.optString("detail", body);
            }
        } catch (Exception ignored) {
        }
        return body == null || body.isEmpty() ? "请求失败" : body;
    }
}
