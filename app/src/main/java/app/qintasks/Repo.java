package app.qintasks;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The local copy of the account plus a queue of changes not yet sent. Every change is applied
 * here first, so the app works offline; {@link #sync} replays the queue in order, then reloads
 * everything from Google. No Android types, so it can be tested on a desktop JVM.
 */
final class Repo {
    interface Saver {
        void save(String json);
    }

    private final Saver saver;
    private final List<Model.TaskList> lists = new ArrayList<>();
    private final Map<String, List<Model.Task>> tasks = new LinkedHashMap<>();
    private final List<JSONObject> queue = new ArrayList<>();
    private final Map<String, Model.Meta> meta = new HashMap<>();
    private final Map<String, String> renamed = new HashMap<>(); // local id -> server id
    private int nextId = 1;
    private boolean sending; // the head of the queue is on the wire
    private int generation; // bumped by clear(), so a sync in flight drops its results

    Repo(String saved, Saver saver) {
        this.saver = saver;
        try {
            load(saved);
        } catch (JSONException e) {
            lists.clear();
            tasks.clear();
            queue.clear();
            meta.clear();
        }
    }

    // ---- reading -----------------------------------------------------------------------------

    synchronized List<Model.TaskList> lists() {
        List<Model.TaskList> out = new ArrayList<>();
        for (Model.TaskList l : lists) out.add(new Model.TaskList(l.id, l.title));
        return out;
    }

    /** In display order: each top-level task followed by its subtasks. */
    synchronized List<Model.Task> tasks(String list) {
        List<Model.Task> out = new ArrayList<>();
        for (Model.Task t : ordered(raw(id(list)))) {
            Model.Task copy = t.copy();
            copy.list = id(list);
            out.add(copy);
        }
        return out;
    }

    /** Every list's tasks, in list order. */
    synchronized List<Model.Task> all() {
        List<Model.Task> out = new ArrayList<>();
        for (Model.TaskList l : lists) out.addAll(tasks(l.id));
        return out;
    }

    synchronized Model.Meta meta(String task) {
        Model.Meta m = meta.get(id(task));
        return m == null ? new Model.Meta() : m.copy();
    }

    synchronized void setMeta(String task, Model.Meta m) {
        if (m.empty()) meta.remove(id(task));
        else meta.put(id(task), m.copy());
        persist();
    }

    synchronized int pending() {
        return queue.size();
    }

    /** The current id for one that may have been created offline. */
    synchronized String id(String id) {
        String now = renamed.get(id);
        return now == null ? id : now;
    }

    private List<Model.Task> raw(String list) {
        List<Model.Task> l = tasks.get(list);
        if (l == null) tasks.put(list, l = new ArrayList<>());
        return l;
    }

    private static List<Model.Task> ordered(List<Model.Task> all) {
        List<Model.Task> out = new ArrayList<>();
        for (Model.Task t : all) {
            if (!t.parent.isEmpty() && find(all, t.parent) != null) continue;
            out.add(t);
            for (Model.Task c : all) if (c.parent.equals(t.id)) out.add(c);
        }
        return out;
    }

    private static Model.Task find(List<Model.Task> all, String id) {
        for (Model.Task t : all) if (t.id.equals(id)) return t;
        return null;
    }

    // ---- changes -----------------------------------------------------------------------------

    synchronized String addList(String title) {
        String id = "local-" + nextId++;
        lists.add(new Model.TaskList(id, title));
        push(op("addList", id).put_("title", title));
        return id;
    }

    synchronized void renameList(String list, String title) {
        list = id(list);
        for (Model.TaskList l : lists) if (l.id.equals(list)) l.title = title;
        push(op("renameList", list).put_("title", title));
    }

    synchronized void deleteList(String list) {
        list = id(list);
        final String gone = list;
        lists.removeIf(l -> l.id.equals(gone));
        for (Model.Task t : raw(gone)) meta.remove(t.id);
        tasks.remove(list);
        push(op("deleteList", list));
    }

    /** Creates (empty id) or updates a task. A new one goes to the top of its level. */
    synchronized String save(String list, Model.Task edit) {
        list = id(list);
        List<Model.Task> all = raw(list);
        Model.Task t = edit.copy();
        t.id = id(t.id);
        t.parent = id(t.parent);
        if (t.id.isEmpty()) {
            t.id = "local-" + nextId++;
            all.add(0, t);
            push(op("addTask", t.id).put_("list", list).put_("parent", t.parent).put_("body", body(t)));
            return t.id;
        }
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id.equals(t.id)) {
                t.parent = all.get(i).parent; // position and parent only change through move()
                t.position = all.get(i).position;
                all.set(i, t);
                push(op("patchTask", t.id).put_("list", list).put_("body", body(t)));
                break;
            }
        }
        return t.id;
    }

    /** Completing a task also completes its subtasks, as Google's app does. */
    synchronized void setDone(String list, String task, boolean done) {
        list = id(list);
        task = id(task);
        List<Model.Task> all = raw(list);
        Model.Task target = find(all, task);
        boolean completing = done && target != null && !target.done;
        for (Model.Task t : all) {
            boolean child = done && t.parent.equals(task);
            if ((t.id.equals(task) || child) && t.done != done) {
                t.done = done;
                push(op("patchTask", t.id).put_("list", list).put_("body", status(new Op(), done)));
            }
        }
        if (completing) repeat(list, target);
    }

    /** A repeating task that was just ticked off gets its next copy, which takes over the repeat. */
    private void repeat(String list, Model.Task old) {
        Model.Meta m = meta(old.id);
        if (m.repeat.isEmpty()) return;
        LocalDate today = LocalDate.now();
        LocalDate from = old.due.isEmpty() ? today : LocalDate.parse(old.due);
        LocalDate due = next(from, m.repeat, today);
        Model.Task copy = old.copy();
        copy.id = "";
        copy.done = false;
        copy.due = due.toString();
        String id = save(list, copy);
        Model.Meta later = m.copy();
        if (!m.deadline.isEmpty()) {
            later.deadline = LocalDate.parse(m.deadline).plusDays(ChronoUnit.DAYS.between(from, due)).toString();
        }
        setMeta(id, later);
        m.repeat = "";
        setMeta(old.id, m);
    }

    /** The first date after {@code from} in the series that is not in the past. */
    static LocalDate next(LocalDate from, String repeat, LocalDate today) {
        LocalDate d = from;
        for (int i = 1; i < 5000; i++) {
            d = repeat.equals("daily") ? from.plusDays(i) : repeat.equals("weekly") ? from.plusWeeks(i)
                    : repeat.equals("monthly") ? from.plusMonths(i) : from.plusYears(i);
            if (!d.isBefore(today)) break;
        }
        return d;
    }

    /** Moves a task, with its subtasks, to another list. */
    synchronized void moveToList(String list, String task, String destination) {
        list = id(list);
        task = id(task);
        destination = id(destination);
        List<Model.Task> from = raw(list);
        Model.Task t = find(from, task);
        if (t == null || list.equals(destination)) return;
        List<Model.Task> kids = new ArrayList<>();
        for (Model.Task c : from) if (c.parent.equals(task)) kids.add(c);
        // Subtasks cross first, so none is left behind, then are put back under their parent.
        for (Model.Task c : kids) push(op("moveList", c.id).put_("list", list).put_("dest", destination));
        push(op("moveList", task).put_("list", list).put_("dest", destination));
        from.remove(t);
        from.removeAll(kids);
        t.parent = "";
        List<Model.Task> to = raw(destination);
        to.add(0, t);
        String previous = "";
        int at = 1;
        for (Model.Task c : kids) {
            if (c.done) { // Google cannot nest a completed task
                c.parent = "";
            } else {
                push(op("moveTask", c.id).put_("list", destination).put_("parent", task).put_("previous", previous));
                previous = c.id;
            }
            to.add(at++, c);
        }
        persist();
    }

    synchronized void delete(String list, String task) {
        list = id(list);
        task = id(task);
        final String gone = task;
        List<Model.Task> all = raw(list);
        // Subtasks go first, so none is left behind on the server.
        for (Model.Task t : new ArrayList<>(all)) {
            if (t.parent.equals(gone)) push(op("deleteTask", t.id).put_("list", list));
        }
        push(op("deleteTask", gone).put_("list", list));
        for (Model.Task t : all) if (t.id.equals(gone) || t.parent.equals(gone)) meta.remove(t.id);
        all.removeIf(t -> t.id.equals(gone) || t.parent.equals(gone));
    }

    /** Swaps a task with its previous (-1) or next (+1) neighbour on the same level. */
    synchronized boolean move(String list, String task, int delta) {
        list = id(list);
        task = id(task);
        List<Model.Task> all = raw(list);
        Model.Task t = find(all, task);
        if (t == null) return false;
        List<Model.Task> peers = new ArrayList<>();
        for (Model.Task p : all) if (p.parent.equals(t.parent) && p.done == t.done) peers.add(p);
        int from = peers.indexOf(t), to = from + delta;
        if (to < 0 || to >= peers.size()) return false;
        Model.Task other = peers.get(to);
        int a = all.indexOf(t), b = all.indexOf(other);
        all.set(a, other);
        all.set(b, t);
        String previous = "";
        for (Model.Task p : all) {
            if (p == t) break;
            if (p.parent.equals(t.parent)) previous = p.id;
        }
        push(op("moveTask", task).put_("list", list).put_("parent", t.parent).put_("previous", previous));
        return true;
    }

    synchronized void clearCompleted(String list) {
        list = id(list);
        for (Model.Task t : raw(list)) if (t.done) meta.remove(t.id);
        raw(list).removeIf(t -> t.done);
        push(op("clearCompleted", list));
    }

    synchronized void clear() {
        generation++;
        lists.clear();
        tasks.clear();
        queue.clear();
        meta.clear();
        renamed.clear();
        persist();
    }

    // ---- sync --------------------------------------------------------------------------------

    /**
     * Sends queued changes, then reloads. Call from one background thread at a time. Returns the
     * number of changes Google refused (they are dropped). Network and sign-in failures throw,
     * leaving the rest of the queue for next time.
     */
    int sync(Api api) throws IOException, JSONException {
        int started;
        synchronized (this) {
            started = generation;
        }
        int refused = 0;
        while (true) {
            JSONObject op;
            synchronized (this) {
                if (generation != started) return refused;
                op = queue.isEmpty() ? null : new JSONObject(queue.get(0).toString());
                sending = op != null;
            }
            if (op != null) {
                String created = null;
                try {
                    created = send(api, op);
                } catch (Api.HttpError e) {
                    boolean gone = e.code == 404 || e.code == 410;
                    if (!gone && e.code != 400) {
                        done();
                        throw e;
                    }
                    // Deleting what is already deleted is success.
                    if (!(gone && op.getString("type").startsWith("delete"))) refused++;
                } catch (IOException | JSONException e) {
                    done();
                    throw e;
                }
                synchronized (this) {
                    sending = false;
                    if (generation != started) return refused;
                    queue.remove(0);
                    if (created != null) rename(op.getString("id"), created);
                    persist();
                }
                continue;
            }
            List<Model.TaskList> newLists = new ArrayList<>();
            Map<String, List<Model.Task>> newTasks = new LinkedHashMap<>();
            fetch(api, newLists, newTasks);
            synchronized (this) {
                if (generation != started) return refused;
                if (!queue.isEmpty()) continue; // edited while loading: send that first
                lists.clear();
                lists.addAll(newLists);
                tasks.clear();
                tasks.putAll(newTasks);
                persist();
                return refused;
            }
        }
    }

    private synchronized void done() {
        sending = false;
    }

    private static String send(Api api, JSONObject op) throws IOException, JSONException {
        String id = op.getString("id"), list = op.optString("list");
        switch (op.getString("type")) {
            case "addList":
                return api.insertList(op.getString("title"));
            case "renameList":
                api.renameList(id, op.getString("title"));
                break;
            case "deleteList":
                api.deleteList(id);
                break;
            case "addTask":
                return api.insertTask(list, op.getJSONObject("body"), op.optString("parent"), "");
            case "patchTask":
                api.patchTask(list, id, op.getJSONObject("body"));
                break;
            case "deleteTask":
                api.deleteTask(list, id);
                break;
            case "moveTask":
                api.moveTask(list, id, op.optString("parent"), op.optString("previous"));
                break;
            case "moveList":
                api.moveToList(list, id, op.getString("dest"));
                break;
            case "clearCompleted":
                api.clearCompleted(id);
                break;
            default:
                break;
        }
        return null;
    }

    private static void fetch(Api api, List<Model.TaskList> lists, Map<String, List<Model.Task>> tasks)
            throws IOException, JSONException {
        String page = "";
        do {
            JSONObject r = api.lists(page);
            JSONArray items = r.optJSONArray("items");
            for (int i = 0; items != null && i < items.length(); i++) {
                lists.add(Model.TaskList.from(items.getJSONObject(i)));
            }
            page = r.optString("nextPageToken");
        } while (!page.isEmpty());
        for (Model.TaskList l : lists) {
            List<Model.Task> out = new ArrayList<>();
            do {
                JSONObject r = api.tasks(l.id, page);
                JSONArray items = r.optJSONArray("items");
                for (int i = 0; items != null && i < items.length(); i++) {
                    JSONObject o = items.getJSONObject(i);
                    if (!o.optBoolean("deleted")) out.add(Model.Task.fromApi(o));
                }
                page = r.optString("nextPageToken");
            } while (!page.isEmpty());
            out.sort((a, b) -> a.position.compareTo(b.position));
            tasks.put(l.id, out);
        }
    }

    /** Swaps a local id for the one Google assigned, everywhere it appears. */
    private void rename(String from, String to) throws JSONException {
        renamed.put(from, to);
        Model.Meta m = meta.remove(from);
        if (m != null) meta.put(to, m);
        for (Model.TaskList l : lists) if (l.id.equals(from)) l.id = to;
        List<Model.Task> moved = tasks.remove(from);
        if (moved != null) tasks.put(to, moved);
        for (List<Model.Task> all : tasks.values()) {
            for (Model.Task t : all) {
                if (t.id.equals(from)) t.id = to;
                if (t.parent.equals(from)) t.parent = to;
            }
        }
        for (JSONObject op : queue) {
            for (String key : new String[]{"id", "list", "parent", "previous", "dest"}) {
                if (from.equals(op.optString(key))) op.put(key, to);
            }
        }
    }

    // ---- queue and storage -------------------------------------------------------------------

    /** A JSONObject whose put does not throw a checked exception. */
    private static final class Op extends JSONObject {
        Op put_(String key, Object value) {
            try {
                put(key, value);
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
            return this;
        }
    }

    private static Op op(String type, String id) {
        return new Op().put_("type", type).put_("id", id);
    }

    private static Op body(Model.Task t) {
        Op b = new Op().put_("title", t.title).put_("notes", t.notes)
                .put_("due", t.due.isEmpty() ? JSONObject.NULL : t.due + "T00:00:00.000Z");
        return status(b, t.done);
    }

    private static Op status(Op b, boolean done) {
        b.put_("status", done ? "completed" : "needsAction");
        if (!done) b.put_("completed", JSONObject.NULL);
        return b;
    }

    private void push(JSONObject op) {
        // An edit to a task whose creation is still waiting just updates that creation.
        if ("patchTask".equals(op.optString("type"))) {
            for (int i = sending ? 1 : 0; i < queue.size(); i++) {
                JSONObject q = queue.get(i);
                if ("addTask".equals(q.optString("type")) && q.optString("id").equals(op.optString("id"))) {
                    JSONObject body = q.optJSONObject("body"), patch = op.optJSONObject("body");
                    try {
                        for (Iterator<String> k = patch.keys(); k.hasNext(); ) {
                            String key = k.next();
                            body.put(key, patch.get(key));
                        }
                    } catch (JSONException e) {
                        throw new IllegalStateException(e);
                    }
                    persist();
                    return;
                }
            }
        }
        queue.add(op);
        persist();
    }

    private void persist() {
        try {
            JSONArray l = new JSONArray(), q = new JSONArray();
            JSONObject t = new JSONObject();
            for (Model.TaskList x : lists) l.put(x.json());
            for (Map.Entry<String, List<Model.Task>> e : tasks.entrySet()) {
                JSONArray a = new JSONArray();
                for (Model.Task x : e.getValue()) a.put(x.json());
                t.put(e.getKey(), a);
            }
            for (JSONObject x : queue) q.put(x);
            JSONObject extra = new JSONObject();
            for (Map.Entry<String, Model.Meta> e : meta.entrySet()) extra.put(e.getKey(), e.getValue().json());
            saver.save(new JSONObject().put("lists", l).put("tasks", t).put("queue", q).put("meta", extra)
                    .put("nextId", nextId).toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private void load(String saved) throws JSONException {
        if (saved.isEmpty()) return;
        JSONObject o = new JSONObject(saved);
        JSONArray l = o.getJSONArray("lists"), q = o.getJSONArray("queue");
        for (int i = 0; i < l.length(); i++) lists.add(Model.TaskList.from(l.getJSONObject(i)));
        JSONObject t = o.getJSONObject("tasks");
        for (Iterator<String> k = t.keys(); k.hasNext(); ) {
            String key = k.next();
            JSONArray a = t.getJSONArray(key);
            for (int i = 0; i < a.length(); i++) raw(key).add(Model.Task.from(a.getJSONObject(i)));
        }
        for (int i = 0; i < q.length(); i++) queue.add(q.getJSONObject(i));
        nextId = o.optInt("nextId", 1);
        JSONObject extra = o.optJSONObject("meta");
        if (extra == null) return; // saved by an older version
        for (Iterator<String> k = extra.keys(); k.hasNext(); ) {
            String key = k.next();
            meta.put(key, Model.Meta.from(extra.getJSONObject(key)));
        }
    }
}
