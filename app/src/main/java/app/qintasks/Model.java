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

    /** What the Tasks API cannot store; kept on this phone only. */
    static final class Meta {
        boolean star;
        String time = "";     // HH:mm
        String repeat = "";   // daily, weekly, monthly, yearly
        String deadline = ""; // yyyy-MM-dd

        boolean empty() {
            return !star && time.isEmpty() && repeat.isEmpty() && deadline.isEmpty();
        }

        Meta copy() {
            Meta m = new Meta();
            m.star = star;
            m.time = time;
            m.repeat = repeat;
            m.deadline = deadline;
            return m;
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("star", star).put("time", time).put("repeat", repeat)
                    .put("deadline", deadline);
        }

        static Meta from(JSONObject o) {
            Meta m = new Meta();
            m.star = o.optBoolean("star");
            m.time = o.optString("time");
            m.repeat = o.optString("repeat");
            m.deadline = o.optString("deadline");
            return m;
        }
    }

    static final class Task {
        String id, title = "", notes = "";
        String due = ""; // yyyy-MM-dd or empty; the API has no due time
        String parent = ""; // empty for a top-level task
        String position = "";
        boolean done;
        String list = ""; // filled in on copies handed to the UI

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
            t.list = list;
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
