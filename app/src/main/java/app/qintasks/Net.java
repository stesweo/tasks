package app.qintasks;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** HTTPS with the platform's own client; no libraries. */
final class Net implements Api.Http {
    private final Auth auth;

    Net(Auth auth) {
        this.auth = auth;
    }

    @Override
    public JSONObject send(String method, String url, JSONObject body) throws IOException, JSONException {
        byte[] data = body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8);
        try {
            return call(method, url, data, "application/json", auth.token(false));
        } catch (Api.HttpError e) {
            if (e.code != 401) throw e;
            return call(method, url, data, "application/json", auth.token(true));
        }
    }

    static JSONObject form(String url, String form) throws IOException, JSONException {
        return call("POST", url, form.getBytes(StandardCharsets.UTF_8),
                "application/x-www-form-urlencoded", null);
    }

    private static JSONObject call(String method, String url, byte[] body, String type, String token)
            throws IOException, JSONException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestMethod(method);
            if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
            // Google wants a length even on an empty POST (move, clear).
            if (body == null && method.equals("POST")) body = new byte[0];
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", type);
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body);
                }
            }
            int code = c.getResponseCode();
            String text = read(code < 400 ? c.getInputStream() : c.getErrorStream());
            if (code >= 400) throw new Api.HttpError(code, "HTTP " + code + " " + text);
            return text.trim().isEmpty() ? new JSONObject() : new JSONObject(text);
        } finally {
            c.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) return "";
        try (InputStream s = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = s.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
