package app.qintasks;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;

/** The parts of Google Tasks API v1 this app uses, over a replaceable transport. */
final class Api {
    static final String BASE = "https://tasks.googleapis.com/tasks/v1";

    interface Http {
        /** Returns the response body, or an empty object for an empty one. */
        JSONObject send(String method, String url, JSONObject body) throws IOException, JSONException;
    }

    /** The server answered with an error status. */
    static final class HttpError extends IOException {
        final int code;

        HttpError(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private final Http http;

    Api(Http http) {
        this.http = http;
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static String tasks(String list) {
        return BASE + "/lists/" + enc(list) + "/tasks";
    }

    JSONObject lists(String page) throws IOException, JSONException {
        return http.send("GET", BASE + "/users/@me/lists?maxResults=100" + token(page), null);
    }

    JSONObject tasks(String list, String page) throws IOException, JSONException {
        return http.send("GET", tasks(list)
                + "?maxResults=100&showCompleted=true&showHidden=true&showAssigned=true" + token(page), null);
    }

    private static String token(String page) {
        return page.isEmpty() ? "" : "&pageToken=" + enc(page);
    }

    String insertList(String title) throws IOException, JSONException {
        return http.send("POST", BASE + "/users/@me/lists", new JSONObject().put("title", title))
                .getString("id");
    }

    void renameList(String id, String title) throws IOException, JSONException {
        http.send("PATCH", BASE + "/users/@me/lists/" + enc(id), new JSONObject().put("title", title));
    }

    void deleteList(String id) throws IOException, JSONException {
        http.send("DELETE", BASE + "/users/@me/lists/" + enc(id), null);
    }

    String insertTask(String list, JSONObject body, String parent, String previous)
            throws IOException, JSONException {
        return http.send("POST", tasks(list) + query(parent, previous), body).getString("id");
    }

    void patchTask(String list, String id, JSONObject body) throws IOException, JSONException {
        http.send("PATCH", tasks(list) + "/" + enc(id), body);
    }

    void deleteTask(String list, String id) throws IOException, JSONException {
        http.send("DELETE", tasks(list) + "/" + enc(id), null);
    }

    void moveTask(String list, String id, String parent, String previous)
            throws IOException, JSONException {
        http.send("POST", tasks(list) + "/" + enc(id) + "/move" + query(parent, previous), null);
    }

    void moveToList(String list, String id, String destination) throws IOException, JSONException {
        http.send("POST", tasks(list) + "/" + enc(id) + "/move?destinationTasklist=" + enc(destination), null);
    }

    void clearCompleted(String list) throws IOException, JSONException {
        http.send("POST", BASE + "/lists/" + enc(list) + "/clear", null);
    }

    private static String query(String parent, String previous) {
        String q = "";
        if (!parent.isEmpty()) q += "&parent=" + enc(parent);
        if (!previous.isEmpty()) q += "&previous=" + enc(previous);
        return q.isEmpty() ? "" : "?" + q.substring(1);
    }
}
