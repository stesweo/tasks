package app.qintasks;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/** The sync queue against a fake Google. */
public class SyncTest {
    static final class Fake implements Api.Http {
        final List<String> log = new ArrayList<>();
        final List<JSONObject> bodies = new ArrayList<>();
        final JSONArray lists = new JSONArray(), tasks = new JSONArray();
        boolean offline;
        int failNext, ids;
        Runnable duringGet;

        public JSONObject send(String method, String url, JSONObject body) throws IOException, JSONException {
            if (offline) throw new UnknownHostException();
            String path = url.substring(Api.BASE.length());
            if (method.equals("GET")) {
                if (duringGet != null) {
                    Runnable r = duringGet;
                    duringGet = null;
                    r.run();
                }
                return new JSONObject().put("items", path.startsWith("/users") ? lists : tasks);
            }
            log.add(method + " " + path);
            bodies.add(body);
            if (failNext != 0) {
                int code = failNext;
                failNext = 0;
                throw new Api.HttpError(code, "x");
            }
            return new JSONObject().put("id", "S" + ++ids);
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        System.out.println("ok  " + what);
    }

    static Model.Task task(String title) {
        Model.Task t = new Model.Task("");
        t.title = title;
        return t;
    }

    public static void main(String[] args) throws Exception {
        String[] disk = {""};
        Fake g = new Fake();
        Api api = new Api(g);
        g.offline = true;
        Repo r = new Repo("", s -> disk[0] = s);
        String list = r.addList("Home");
        String a = r.save(list, task("a"));
        Model.Task sub = task("sub");
        sub.parent = a;
        String s = r.save(list, sub);
        r.setDone(list, s, true);
        check(r.pending() == 3, "edit to an unsent task merges into its creation");
        try {
            r.sync(api);
            check(false, "offline should throw");
        } catch (IOException e) {
            check(r.pending() == 3, "offline keeps the queue");
        }

        r = new Repo(disk[0], x -> disk[0] = x); // app restarted
        check(r.pending() == 3 && r.tasks(list).size() == 2, "state survives a restart");
        g.offline = false;
        g.lists.put(new JSONObject().put("id", "S1").put("title", "Home"));
        g.tasks.put(new JSONObject().put("id", "S3").put("title", "sub").put("parent", "S2")
                .put("status", "completed").put("position", "000"));
        g.tasks.put(new JSONObject().put("id", "S2").put("title", "a").put("position", "001")
                .put("due", "2026-12-31T00:00:00.000Z"));
        check(r.sync(api) == 0 && r.pending() == 0, "queue drains");
        check(g.log.get(1).equals("POST /lists/S1/tasks"), "server list id replaces the local one");
        check(g.log.get(2).equals("POST /lists/S1/tasks?parent=S2"), "server parent id replaces the local one");
        check(g.bodies.get(2).getString("status").equals("completed"), "merged completion is sent");
        check(r.id(a).equals("S2"), "old id still resolves");
        List<Model.Task> t = r.tasks(list);
        check(t.get(0).id.equals("S2") && t.get(1).id.equals("S3"), "subtask listed under its parent");
        check(t.get(0).due.equals("2026-12-31") && t.get(1).done, "API fields parsed");

        Model.Task edit = t.get(0);
        edit.due = "";
        g.log.clear();
        g.bodies.clear();
        r.save("S1", edit);
        r.sync(api);
        check(g.bodies.get(0).isNull("due") && g.bodies.get(0).has("due"), "clearing a date sends null");

        r.delete("S1", "S2");
        g.log.clear();
        g.failNext = 404;
        check(r.sync(api) == 0, "deleting something already gone is not an error");
        check(g.log.get(0).endsWith("/tasks/S3") && g.log.get(1).endsWith("/tasks/S2"), "subtasks deleted first");

        r.save("S1", task("b"));
        g.failNext = 500;
        try {
            r.sync(api);
            check(false, "500 should throw");
        } catch (Api.HttpError e) {
            check(r.pending() == 1, "server error keeps the change");
        }
        g.failNext = 400;
        check(r.sync(api) == 1 && r.pending() == 0, "refused change is dropped and counted");

        final Repo busy = r;
        g.log.clear();
        g.duringGet = () -> busy.save("S1", task("late"));
        busy.sync(api);
        check(busy.pending() == 0 && g.log.size() == 1, "edit made during a reload is sent, not lost");

        String x = busy.save("S1", task("x"));
        busy.save("S1", task("y"));
        check(busy.tasks("S1").get(0).title.equals("y"), "new tasks go on top");
        check(busy.move("S1", x, -1) && busy.tasks("S1").get(0).id.equals(x), "move up");
        busy.sync(api);
        check(g.log.get(g.log.size() - 1).endsWith("/move"), "move to the top has no previous");
        // Phone-only fields survive the id change and a restart; repeats make the next copy.
        String[] saved = {""};
        Fake h = new Fake();
        Repo m = new Repo("", v -> saved[0] = v);
        String one = m.addList("one"), two = m.addList("two");
        Model.Task daily = task("water");
        daily.due = java.time.LocalDate.now().toString();
        String d = m.save(one, daily);
        Model.Meta meta = new Model.Meta();
        meta.star = true;
        meta.repeat = "daily";
        meta.deadline = daily.due;
        m.setMeta(d, meta);
        m.setDone(one, d, true);
        List<Model.Task> after = m.tasks(one);
        String tomorrow = java.time.LocalDate.now().plusDays(1).toString();
        check(after.size() == 2 && !after.get(0).done && after.get(0).due.equals(tomorrow), "repeat makes the next task");
        check(m.meta(after.get(0).id).deadline.equals(tomorrow) && m.meta(d).repeat.isEmpty(), "repeat and deadline move on");
        m.setDone(one, d, false);
        m.setDone(one, d, true);
        check(m.tasks(one).size() == 2, "ticking again makes no duplicate");
        Model.Task child = task("child");
        child.parent = d;
        m.setDone(one, d, false);
        m.save(one, child);
        m.moveToList(one, d, two);
        check(m.tasks(two).size() == 2 && m.tasks(one).size() == 1, "a task moves with its subtask");
        m.sync(new Api(h));
        String log = String.join("\n", h.log);
        check(log.contains("destinationTasklist=S2") && log.contains("/lists/S2/tasks/"), "move uses server ids");
        Repo again = new Repo(saved[0], v -> {});
        check(again.meta(m.id(d)).star, "stars survive sync and restart");
        check(Repo.next(java.time.LocalDate.of(2026, 1, 31), "monthly", java.time.LocalDate.of(2026, 3, 1))
                .toString().equals("2026-03-31"), "monthly keeps the day of the month");
        g.duringGet = busy::clear;
        busy.sync(api);
        check(busy.lists().isEmpty(), "sign-out during a sync stays signed out");
    }
}
