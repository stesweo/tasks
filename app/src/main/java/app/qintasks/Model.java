package app.qintasks;

import org.json.JSONException;
import org.json.JSONObject;

/** Plain data for a task list and a task. */
final class Model {
    private Model() {}

    static final class TaskList {
        String id, title;

        TaskList(String id, String title) {
            this.id = id;
            this.title = title;
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("title", title);
        }

        static TaskList from(JSONObject o) {
            return new TaskList(o.optString("id"), o.optString("title"));
        }
    }

    static final class Task {
        String id, title = "", notes = "";
        String due = ""; // yyyy-MM-dd or empty; the API has no due time
        String parent = ""; // empty for a top-level task
        String position = "";
        boolean done;

        Task(String id) {
            this.id = id;
        }

        Task copy() {
            Task t = new Task(id);
            t.title = title;
            t.notes = notes;
            t.due = due;
            t.parent = parent;
            t.position = position;
            t.done = done;
            return t;
        }

        /** The shape used for the local cache. */
        JSONObject json() throws JSONException {
            return new JSONObject().put("id", id).put("title", title).put("notes", notes)
                    .put("due", due).put("parent", parent).put("position", position).put("done", done);
        }

        static Task from(JSONObject o) {
            Task t = new Task(o.optString("id"));
            t.title = o.optString("title");
            t.notes = o.optString("notes");
            t.due = o.optString("due");
            t.parent = o.optString("parent");
            t.position = o.optString("position");
            t.done = o.optBoolean("done");
            return t;
        }

        /** The shape the Tasks API sends. */
        static Task fromApi(JSONObject o) {
            Task t = from(o);
            String due = o.optString("due");
            t.due = due.length() >= 10 ? due.substring(0, 10) : "";
            t.done = "completed".equals(o.optString("status"));
            return t;
        }
    }
}
