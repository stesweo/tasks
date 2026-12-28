package app.qintasks;

import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Drawable;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Four screens in one activity: tasks, task editor, list menu and setup. Everything works from
 * the D-pad and number keys; Back goes up one level (and saves in the editor). The app only
 * talks to Google while it is open.
 */
public class MainActivity extends Activity {
    private static final int TASKS = 0, EDIT = 1, MENU = 2, SETUP = 3;
    // Views that are not a real list, and cursor positions that are not a task.
    private static final String ALL = "*all", STARRED = "*starred";
    private static final String NEW = "", HEAD = "#head", DONE = "#done";
    private static final String[] REPEATS = {"", "daily", "weekly", "monthly", "yearly"};

    // One sync at a time, and it outlives the activity.
    private static final ExecutorService net = Executors.newSingleThreadExecutor();
    private static Repo repo;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Auth auth;
    private SharedPreferences prefs;
    private int screen = TASKS;
    private String list = "", focused = "";
    private Model.Task draft;
    private Model.Meta extra; // the draft's phone-only fields
    private String target = ""; // the list the draft should end up in
    private final Map<String, Model.Task> shown = new HashMap<>(); // tasks on screen, by id
    private final List<String> order = new ArrayList<>(); // their ids, top to bottom
    private int typed, typedCount; // digits typed into the time row
    private boolean touched, armed, syncing;
    private String status = "";
    private TextView statusView;
    private Digits clock;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            LocalTime now = LocalTime.now();
            int h = android.text.format.DateFormat.is24HourFormat(MainActivity.this)
                    ? now.getHour() : (now.getHour() + 11) % 12 + 1;
            clock.setText(String.format(Locale.US, "%02d:%02d:%02d", h, now.getMinute(), now.getSecond()));
            handler.postAtTime(this, (SystemClock.uptimeMillis() / 1000 + 1) * 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        Theme.init(this);
        super.onCreate(b);
        auth = new Auth(this);
        prefs = getSharedPreferences("ui", Context.MODE_PRIVATE);
        if (repo == null) {
            SharedPreferences data = getApplicationContext().getSharedPreferences("data", Context.MODE_PRIVATE);
            repo = new Repo(data.getString("json", ""),
                    json -> data.edit().putString("json", json).apply());
        }
        list = prefs.getString("list", "");
        getWindow().setStatusBarColor(Theme.surface);
        getWindow().setNavigationBarColor(Theme.surface);
        handleRedirect(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleRedirect(intent);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!auth.signedIn()) screen = SETUP;
        else if (screen == SETUP) screen = TASKS;
        if (screen != EDIT) {
            render();
            sync();
        } else {
            tick.run();
        }
    }

    private void handleRedirect(Intent intent) {
        Uri uri = intent.getData();
        if (uri == null || !"app.qintasks".equals(uri.getScheme())) return;
        intent.setData(null);
        status = "SIGNING IN...";
        net.execute(() -> {
            String error = null;
            try {
                auth.finish(uri);
            } catch (Exception e) {
                error = e instanceof Api.HttpError ? "Google refused the sign-in" : reason(e);
            }
            String failed = error;
            handler.post(() -> {
                status = failed == null ? "" : failed;
                if (failed == null) screen = TASKS;
                render();
                if (failed == null) sync();
            });
        });
    }

    private static String reason(Exception e) {
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.SocketException
                || e instanceof java.net.SocketTimeoutException) return "OFFLINE";
        if (e instanceof Api.HttpError) return "Google error " + ((Api.HttpError) e).code;
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private void sync() {
        if (!auth.signedIn() || syncing) return;
        syncing = true;
        status = "SYNCING...";
        showStatus();
        net.execute(() -> {
            String result = "";
            boolean signedOut = false;
            try {
                int refused = repo.sync(new Api(new Net(auth)));
                if (refused > 0) result = refused + " CHANGE(S) REFUSED";
            } catch (Auth.SignedOut e) {
                signedOut = true;
            } catch (Exception e) {
                result = reason(e);
            }
            String text = result;
            boolean out = signedOut;
            handler.post(() -> {
                syncing = false;
                status = out ? "SIGN IN AGAIN" : text;
                if (out) screen = SETUP;
                // Never rebuild under an open editor or a menu that is waiting for a second OK.
                String at = screen == TASKS ? cursor() : null;
                if (at != null) focused = at; // keep the cursor where it is now
                if (screen == TASKS || screen == SETUP) render();
                else showStatus();
                if (status.isEmpty() && repo.pending() > 0) sync(); // edited as it finished
            });
        });
    }

    private void showStatus() {
        if (statusView == null) return;
        int n = repo.pending();
        statusView.setText(!status.isEmpty() ? status + (n > 0 ? " +" + n : "")
                : n > 0 ? n + " TO SEND" : format(LocalDate.now(), "EEE d MMM"));
    }

    // ---- shared pieces ---------------------------------------------------------------------

    private static String format(LocalDate d, String pattern) {
        return d.format(DateTimeFormatter.ofPattern(pattern, Locale.US)).toUpperCase(Locale.US);
    }

    private static LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void render() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Theme.surface);
        root.setPadding(Theme.dp(8), Theme.dp(6), Theme.dp(8), Theme.dp(4));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        statusView = Ui.text(this, "", 11, Theme.dim);
        Ui.oneLine(statusView);
        top.addView(statusView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        clock = new Digits(this, 16, Theme.text);
        top.addView(clock);
        top.setPadding(0, 0, 0, Theme.dp(4));
        root.addView(top, wide());
        showStatus();

        LinearLayout head = Ui.column(this);
        head.setPadding(Theme.dp(12), Theme.dp(8), Theme.dp(8), Theme.dp(8));
        TextView big = Ui.text(this, "", 21, Theme.text);
        Ui.oneLine(big);
        TextView small = Ui.text(this, "", 10, Theme.dim);
        small.setPadding(0, Theme.dp(5), 0, 0);
        head.addView(big);
        head.addView(small);
        LinearLayout.LayoutParams hp = wide();
        hp.bottomMargin = Theme.dp(5);
        root.addView(head, hp);
        if (screen == TASKS) { // OK on the title opens the menu
            head.setTag(HEAD);
            head.setFocusable(true);
            head.setClickable(true);
            head.setBackground(Theme.rowBg());
            head.setPadding(Theme.dp(12), Theme.dp(8), Theme.dp(8), Theme.dp(8));
            head.setOnClickListener(v -> open(MENU));
        }

        LinearLayout col = Ui.column(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(col);
        scroll.setBackground(Theme.card());
        scroll.setPadding(Theme.dp(3), 0, Theme.dp(3), Theme.dp(3));
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        String hint;
        View focus;
        if (screen == SETUP) {
            big.setText("TASKS");
            small.setText("Google");
            focus = buildSetup(col);
            hint = "OK: select";
        } else if (screen == EDIT) {
            big.setText(draft.id.isEmpty() ? (draft.parent.isEmpty() ? "NEW TASK" : "NEW SUBTASK") : "EDIT TASK");
            small.setText("");
            focus = buildEdit(col);
            hint = "Up/Down: row    Back: save";
        } else if (screen == MENU) {
            big.setText("LISTS");
            small.setText(viewTitle());
            focus = buildMenu(col);
            hint = "OK: select    Back: tasks";
        } else {
            focus = buildTasks(col, big, small);
            hint = "OK: done  *: edit  0: new  1: star";
        }

        TextView keys = Ui.text(this, hint, 10, Theme.dim);
        keys.setGravity(Gravity.CENTER);
        keys.setPadding(Theme.dp(2), Theme.dp(4), Theme.dp(2), Theme.dp(4));
        root.addView(keys, wide());

        setContentView(root);
        if (focus != null) focus.requestFocus();
        handler.removeCallbacks(tick);
        tick.run();
    }

    private LinearLayout action(LinearLayout col, String label, int color, Runnable run) {
        LinearLayout r = Ui.row(this);
        r.addView(Ui.text(this, label, 14, color));
        r.setOnClickListener(v -> run.run());
        col.addView(r, Ui.rowLp());
        return r;
    }

    /** A row that needs OK twice. */
    private LinearLayout confirm(LinearLayout col, String label, Runnable run) {
        LinearLayout r = Ui.row(this);
        TextView t = Ui.text(this, label, 14, Theme.error);
        r.addView(t);
        r.setOnClickListener(v -> {
            if (armed) run.run();
            else {
                armed = true;
                t.setText("Press OK again");
            }
        });
        r.setOnFocusChangeListener((v, has) -> {
            if (!has) {
                armed = false;
                t.setText(label);
            }
        });
        col.addView(r, Ui.rowLp());
        return r;
    }

    // ---- setup -----------------------------------------------------------------------------

    private View buildSetup(LinearLayout col) {
        return action(col, "Sign in", Theme.text, () -> {
            try {
                startActivity(auth.signInIntent());
            } catch (ActivityNotFoundException e) {
                status = "NO BROWSER";
                showStatus();
            }
        });
    }

    // ---- tasks -----------------------------------------------------------------------------

    private boolean isView() {
        return list.equals(ALL) || list.equals(STARRED);
    }

    private String listTitle(String id) {
        for (Model.TaskList l : repo.lists()) if (l.id.equals(repo.id(id))) return l.title;
        return "";
    }

    private String viewTitle() {
        return list.equals(ALL) ? "All tasks" : list.equals(STARRED) ? "Starred" : listTitle(list);
    }

    /** Every place Left/Right can go: each list, then the two views. */
    private List<String> views() {
        List<String> out = new ArrayList<>();
        for (Model.TaskList l : repo.lists()) out.add(l.id);
        if (!out.isEmpty()) {
            out.add(ALL);
            out.add(STARRED);
        }
        return out;
    }

    /** Keeps {@link #list} pointing at something that exists. */
    private int viewIndex(List<String> all) {
        list = repo.id(list);
        int i = all.indexOf(list);
        if (i >= 0) return i;
        if (!all.isEmpty()) list = all.get(0);
        return 0;
    }

    private void show(String view) {
        list = view;
        prefs.edit().putString("list", list).apply();
        focused = NEW;
        open(TASKS);
    }

    private boolean byDate() {
        return !prefs.getString("sort", "date").equals("order");
    }

    private static String relative(LocalDate d) {
        LocalDate today = LocalDate.now();
        if (d.equals(today)) return "TODAY";
        if (d.equals(today.plusDays(1))) return "TOMORROW";
        if (d.equals(today.minusDays(1))) return "YESTERDAY";
        return format(d, d.getYear() == today.getYear() ? "EEE d MMM" : "d MMM yyyy");
    }

    private View buildTasks(LinearLayout col, TextView big, TextView small) {
        List<String> views = views();
        int index = viewIndex(views);
        shown.clear();
        order.clear();
        if (views.isEmpty()) {
            big.setText("TASKS");
            small.setText(syncing ? "LOADING" : "NO LISTS");
            return action(col, Icons.PLUS + "  New list", Theme.text, this::newList);
        }
        List<Model.Task> tasks = isView() ? repo.all() : repo.tasks(list);
        if (list.equals(STARRED)) tasks.removeIf(t -> !repo.meta(t.id).star);

        List<Model.Task> open = new ArrayList<>(), done = new ArrayList<>();
        for (Model.Task t : tasks) (t.done ? done : open).add(t);
        big.setText(viewTitle());
        small.setText(Icons.of(Icons.LEFT + " " + (index + 1) + "/" + views.size() + " " + Icons.RIGHT + "   " + open.size() + " open"));

        View first = null;
        if (!list.equals(STARRED)) {
            first = action(col, Icons.PLUS + "  New task", Theme.text, () -> edit(null, ""));
            first.setTag(NEW);
        }

        // Each top-level task keeps its open subtasks with it.
        Map<String, List<Model.Task>> kids = new HashMap<>();
        for (Model.Task t : open) kids.put(t.id, new ArrayList<>());
        List<Model.Task> tops = new ArrayList<>();
        for (Model.Task t : open) {
            if (kids.containsKey(t.parent)) kids.get(t.parent).add(t);
            else tops.add(t);
        }
        if (byDate()) { // a stable sort, so ties stay in list order; no date goes last
            tops.sort((a, b) -> (a.due.isEmpty() ? "9999" : a.due).compareTo(b.due.isEmpty() ? "9999" : b.due));
        }
        LocalDate today = LocalDate.now();
        String group = null;
        for (Model.Task t : tops) {
            if (byDate()) {
                LocalDate d = t.due.isEmpty() ? null : LocalDate.parse(t.due);
                String g = d == null ? "NO DATE" : d.isBefore(today) ? "OVERDUE" : relative(d);
                if (!g.equals(group)) {
                    group = g;
                    TextView label = Ui.text(this, g, 11, g.equals("OVERDUE") ? Theme.error
                            : g.equals("TODAY") ? Theme.text : Theme.dim);
                    label.setPadding(Theme.dp(4), Theme.dp(9), 0, Theme.dp(1));
                    col.addView(label);
                }
            }
            addRow(col, t, false, byDate());
            for (Model.Task c : kids.get(t.id)) addRow(col, c, true, byDate());
        }
        if (open.isEmpty()) {
            TextView empty = Ui.text(this, done.isEmpty() ? "No tasks" : "All done", 12, Theme.dim);
            empty.setPadding(Theme.dp(4), Theme.dp(10), 0, Theme.dp(6));
            col.addView(empty);
        }
        if (!done.isEmpty()) {
            boolean expanded = prefs.getBoolean("show_done", false);
            View toggle = action(col, (expanded ? Icons.DOWN : Icons.RIGHT) + "  Completed (" + done.size() + ")", Theme.dim, () -> {
                prefs.edit().putBoolean("show_done", !expanded).apply();
                focused = DONE;
                render();
            });
            toggle.setTag(DONE);
            if (expanded) for (Model.Task t : done) addRow(col, t, !t.parent.isEmpty(), false);
        }

        String want = repo.id(focused);
        View focus = col.findViewWithTag(want);
        if (focus == null && first == null) focus = order.isEmpty() ? col.findViewWithTag(DONE)
                : col.findViewWithTag(order.get(0));
        if (HEAD.equals(want) || (focus == null && first == null)) return (View) big.getParent();
        return focus != null ? focus : first;
    }

    private Drawable circle(boolean done) {
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setStroke(Math.max(1, Theme.dp(1.5f)), done ? Theme.text : Theme.dim);
        if (!done) return ring;
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(Theme.text);
        LayerDrawable both = new LayerDrawable(new Drawable[]{ring, dot});
        int in = Theme.dp(4);
        both.setLayerInset(1, in, in, in, in);
        return both;
    }

    private void addRow(LinearLayout col, Model.Task t, boolean sub, boolean grouped) {
        Model.Meta m = repo.meta(t.id);
        LinearLayout r = Ui.row(this);
        r.setTag(t.id);
        View box = new View(this);
        box.setContentDescription(t.done ? "Done" : "Not done");
        box.setBackground(circle(t.done));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(Theme.dp(17), Theme.dp(17));
        bp.leftMargin = sub ? Theme.dp(14) : 0;
        bp.rightMargin = Theme.dp(9);
        r.addView(box, bp);

        LinearLayout words = Ui.column(this);
        TextView title = Ui.text(this, t.title.isEmpty() ? "(no title)" : t.title, 15,
                t.done ? Theme.dim : Theme.text);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (t.done) title.setPaintFlags(title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        words.addView(title);
        if (!t.notes.isEmpty()) small(words, t.notes.split("\n", 2)[0], Theme.dim);

        LocalDate today = LocalDate.now();
        String when = "";
        boolean late = false;
        if (!t.due.isEmpty()) {
            LocalDate due = LocalDate.parse(t.due);
            late = !t.done && due.isBefore(today);
            if (!grouped || due.isBefore(today)) when = relative(due); // else the heading says it
        }
        if (!m.time.isEmpty()) when += " " + m.time;
        if (!m.repeat.isEmpty()) when += " \u00B7 " + m.repeat.toUpperCase(Locale.US);
        if (!when.isEmpty()) small(words, (late ? "! " : "") + when.trim(), late ? Theme.error : Theme.dim);
        if (!m.deadline.isEmpty()) {
            LocalDate d = LocalDate.parse(m.deadline);
            small(words, "DUE " + relative(d), !t.done && !d.isAfter(today) ? Theme.error : Theme.dim);
        }
        if (isView()) small(words, "@ " + listTitle(t.list), Theme.dim);

        r.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (m.star) r.addView(Ui.text(this, Icons.STAR, 16, Theme.text));
        r.setOnClickListener(v -> toggle(t.id));
        col.addView(r, Ui.rowLp());
        shown.put(t.id, t);
        order.add(t.id);
    }

    private void small(LinearLayout words, String s, int color) {
        TextView t = Ui.text(this, s, 11, color);
        Ui.oneLine(t);
        t.setPadding(0, Theme.dp(4), 0, 0);
        words.addView(t);
    }

    /** What the cursor is on: a task id, or one of NEW, HEAD and DONE. */
    private String cursor() {
        View v = getCurrentFocus();
        return v != null && v.getTag() instanceof String ? (String) v.getTag() : null;
    }

    private void switchView(int delta) {
        List<String> all = views();
        if (!all.isEmpty()) show(all.get(Math.floorMod(viewIndex(all) + delta, all.size())));
    }

    private void newList() {
        ask("New list", "", 100, s -> {
            if (s.isEmpty()) return;
            show(repo.addList(s));
            changed();
        });
    }

    /** After a local change: redraw and send it. */
    private void changed() {
        status = "";
        if (screen == TASKS) render();
        sync();
    }

    // ---- list menu -------------------------------------------------------------------------

    private View buildMenu(LinearLayout col) {
        armed = false;
        View first = null;
        for (String view : views()) {
            String name = view.equals(ALL) ? "All tasks" : view.equals(STARRED) ? Icons.STAR + " Starred" : listTitle(view);
            boolean here = view.equals(repo.id(list));
            View row = action(col, (here ? Icons.CHECK + "  " : "") + name, Theme.text, () -> show(view));
            if (here) first = row;
        }
        View sync = action(col, "Sync now", Theme.text, () -> {
            open(TASKS);
            sync();
        });
        action(col, "Sort by: " + (byDate() ? "DATE" : "MY ORDER"), Theme.text, () -> {
            prefs.edit().putString("sort", byDate() ? "order" : "date").apply();
            open(TASKS);
        });
        action(col, Icons.PLUS + "  New list", Theme.text, this::newList);
        if (!isView() && !listTitle(list).isEmpty()) {
            action(col, "Rename list", Theme.text, () -> ask("Rename list", listTitle(list), 100, s -> {
                if (s.isEmpty()) return;
                repo.renameList(list, s);
                open(TASKS);
                changed();
            }));
            confirm(col, "Delete completed tasks", () -> {
                repo.clearCompleted(list);
                open(TASKS);
                changed();
            });
            // Google does not allow deleting the account's first (default) list.
            if (!repo.lists().get(0).id.equals(repo.id(list))) {
                confirm(col, "Delete list", () -> {
                    repo.deleteList(list);
                    list = "";
                    open(TASKS);
                    changed();
                });
            }
        }
        int unsent = repo.pending();
        confirm(col, unsent > 0 ? "Sign out (lose " + unsent + " unsent)" : "Sign out", () -> {
            String token = auth.signOut();
            repo.clear();
            net.execute(() -> Auth.revoke(token));
            status = "";
            open(SETUP);
        });
        return first != null ? first : sync;
    }

    // ---- editor ----------------------------------------------------------------------------

    private void edit(Model.Task t, String parent) {
        List<Model.TaskList> lists = repo.lists();
        if (lists.isEmpty()) return;
        if (t == null) {
            draft = new Model.Task("");
            // A subtask goes where its parent is; in "All tasks" a new one goes to the first list.
            draft.list = !parent.isEmpty() && this.draft != null && !target.isEmpty() ? target
                    : isView() ? lists.get(0).id : repo.id(list);
        }
        if (t != null) draft = t.copy();
        draft.parent = parent;
        target = draft.list;
        extra = repo.meta(draft.id);
        focused = draft.id;
        touched = false;
        armed = false;
        typedCount = 0;
        typed = 0;
        open(EDIT);
    }

    private TextView field(LinearLayout col, String label, String value) {
        LinearLayout r = Ui.row(this);
        r.addView(Ui.text(this, label, 14, Theme.text));
        TextView v = Ui.text(this, value, 14, Theme.text);
        v.setGravity(Gravity.END);
        Ui.oneLine(v);
        v.setPadding(Theme.dp(8), 0, 0, 0);
        r.addView(v, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(r, Ui.rowLp());
        return v;
    }

    private static String dateText(String date) {
        return date.isEmpty() ? "None" : format(LocalDate.parse(date), "d MMM yyyy");
    }

    /** Left/Right step a day, OK opens a picker, 0 or Del clears. */
    private void dateRow(TextView view, Supplier<String> get, Consumer<String> set) {
        View row = (View) view.getParent();
        Consumer<String> apply = d -> {
            set.accept(d);
            touched = true;
            view.setText(dateText(d));
        };
        row.setOnKeyListener((v, k, e) -> {
            if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) {
                LocalDate d = get.get().isEmpty() ? LocalDate.now()
                        : LocalDate.parse(get.get()).plusDays(k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                apply.accept(d.toString());
                return true;
            }
            if (k == KeyEvent.KEYCODE_0 || k == KeyEvent.KEYCODE_DEL) {
                apply.accept("");
                return true;
            }
            return false;
        });
        row.setOnClickListener(v -> {
            LocalDate d = get.get().isEmpty() ? LocalDate.now() : LocalDate.parse(get.get());
            new DatePickerDialog(this, (x, y, m, day) -> apply.accept(LocalDate.of(y, m + 1, day).toString()),
                    d.getYear(), d.getMonthValue() - 1, d.getDayOfMonth()).show();
        });
    }

    private void setTime(TextView view, String time) {
        extra.time = time;
        touched = true;
        view.setText(time.isEmpty() ? "None" : time);
    }

    private static String clockText(int minute) {
        return String.format(Locale.US, "%02d:%02d", minute / 60, minute % 60);
    }

    /** OK sets or clears, Left/Right step 30 minutes, four digits type a 24-hour time. */
    private void timeRow(TextView view) {
        View row = (View) view.getParent();
        row.setOnClickListener(v -> setTime(view, extra.time.isEmpty() ? "09:00" : ""));
        row.setOnKeyListener((v, k, e) -> {
            if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) {
                int step = k == KeyEvent.KEYCODE_DPAD_LEFT ? -30 : 30;
                int from = extra.time.isEmpty() ? 9 * 60 - step
                        : Integer.parseInt(extra.time.substring(0, 2)) * 60 + Integer.parseInt(extra.time.substring(3));
                setTime(view, clockText(Math.floorMod(from + step, 1440)));
                return true;
            }
            if (k == KeyEvent.KEYCODE_DEL) {
                setTime(view, "");
                return true;
            }
            if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) {
                typed = typed * 10 + (k - KeyEvent.KEYCODE_0);
                if (++typedCount < 4) {
                    String s = String.format(Locale.US, "%0" + typedCount + "d", typed);
                    view.setText((s + "____").substring(0, 4));
                } else {
                    int h = typed / 100, m = typed % 100;
                    typed = typedCount = 0;
                    setTime(view, h < 24 && m < 60 ? clockText(h * 60 + m) : extra.time);
                }
                return true;
            }
            return false;
        });
        row.setOnFocusChangeListener((v, has) -> {
            typed = typedCount = 0;
            view.setText(extra.time.isEmpty() ? "None" : extra.time);
        });
    }

    private static String repeatText(String r) {
        return r.isEmpty() ? "Never" : r.substring(0, 1).toUpperCase(Locale.US) + r.substring(1);
    }

    private void stepRepeat(TextView view, int delta) {
        int i = java.util.Arrays.asList(REPEATS).indexOf(extra.repeat);
        extra.repeat = REPEATS[Math.floorMod(i + delta, REPEATS.length)];
        touched = true;
        view.setText(repeatText(extra.repeat));
    }

    private void pickList(TextView view) {
        List<Model.TaskList> lists = repo.lists();
        String[] names = new String[lists.size() + 1];
        for (int i = 0; i < lists.size(); i++) names[i] = lists.get(i).title;
        names[lists.size()] = Icons.PLUS + "  New list";
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Move to").setItems(names, (x, i) -> {
            if (i < lists.size()) {
                target = lists.get(i).id;
                touched = true;
                view.setText(lists.get(i).title);
            } else {
                ask("New list", "", 100, s -> {
                    if (s.isEmpty()) return;
                    target = repo.addList(s);
                    touched = true;
                    view.setText(s);
                });
            }
        }).create();
        d.show();
        Theme.applyFont(d.getWindow().getDecorView());
    }

    private View buildEdit(LinearLayout col) {
        TextView title = field(col, "Title", draft.title.isEmpty() ? "None" : draft.title);
        View titleRow = (View) title.getParent();
        titleRow.setOnClickListener(v -> ask("Title", draft.title, 1024, s -> {
            draft.title = s;
            touched = true;
            title.setText(s.isEmpty() ? "None" : s);
        }));

        TextView notes = field(col, "Details", draft.notes.isEmpty() ? "None" : draft.notes.replace('\n', ' '));
        ((View) notes.getParent()).setOnClickListener(v -> ask("Details", draft.notes, 8192, s -> {
            draft.notes = s;
            touched = true;
            notes.setText(s.isEmpty() ? "None" : s.replace('\n', ' '));
        }));

        TextView date = field(col, "Date", dateText(draft.due));
        dateRow(date, () -> draft.due, d -> draft.due = d);

        LinearLayout quick = new LinearLayout(this);
        String[] labels = {"TODAY", "TOMORROW"};
        for (int i = 0; i < labels.length; i++) {
            int days = i;
            LinearLayout cell = Ui.row(this);
            cell.setGravity(Gravity.CENTER);
            cell.addView(Ui.text(this, labels[i], 13, Theme.text));
            cell.setOnClickListener(v -> {
                draft.due = LocalDate.now().plusDays(days).toString();
                touched = true;
                date.setText(dateText(draft.due));
            });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) p.leftMargin = Theme.dp(4);
            quick.addView(cell, p);
        }
        col.addView(quick, Ui.rowLp());

        timeRow(field(col, "Time", extra.time.isEmpty() ? "None" : extra.time));

        TextView repeat = field(col, "Repeat", repeatText(extra.repeat));
        View repeatRow = (View) repeat.getParent();
        repeatRow.setOnClickListener(v -> stepRepeat(repeat, 1));
        repeatRow.setOnKeyListener((v, k, e) -> {
            if (e.getAction() != KeyEvent.ACTION_DOWN
                    || (k != KeyEvent.KEYCODE_DPAD_LEFT && k != KeyEvent.KEYCODE_DPAD_RIGHT)) return false;
            stepRepeat(repeat, k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
            return true;
        });

        TextView deadline = field(col, "Deadline", dateText(extra.deadline));
        dateRow(deadline, () -> extra.deadline, d -> extra.deadline = d);

        TextView star = field(col, "Starred", extra.star ? "YES" : "NO");
        ((View) star.getParent()).setOnClickListener(v -> {
            extra.star = !extra.star;
            touched = true;
            star.setText(extra.star ? "YES" : "NO");
        });

        TextView done = field(col, "Done", draft.done ? "YES" : "NO");
        ((View) done.getParent()).setOnClickListener(v -> {
            draft.done = !draft.done;
            touched = true;
            done.setText(draft.done ? "YES" : "NO");
        });

        if (draft.parent.isEmpty()) { // subtasks move with their parent
            TextView in = field(col, "List", listTitle(target));
            ((View) in.getParent()).setOnClickListener(v -> pickList(in));
        }

        if (!draft.id.isEmpty()) {
            if (draft.parent.isEmpty()) { // Google allows one level of subtasks
                action(col, Icons.PLUS + "  Add subtask", Theme.text, () -> {
                    String parent = save();
                    edit(null, parent);
                });
            }
            confirm(col, "Delete task", () -> {
                repo.delete(draft.list, draft.id);
                focused = NEW;
                open(TASKS);
                changed();
            });
        }
        return titleRow;
    }

    /** Saves the draft if it has anything to save; returns the task's id. */
    private String save() {
        if (!touched || (draft.id.isEmpty() && draft.title.isEmpty() && draft.notes.isEmpty())) {
            return draft.id;
        }
        // A time or a repeat needs a day to belong to.
        if (draft.due.isEmpty() && (!extra.time.isEmpty() || !extra.repeat.isEmpty())) {
            draft.due = LocalDate.now().toString();
        }
        boolean done = draft.done, was = false;
        for (Model.Task t : repo.tasks(draft.list)) if (t.id.equals(repo.id(draft.id))) was = t.done;
        boolean isNew = draft.id.isEmpty();
        String from = isNew ? target : draft.list;
        Model.Task copy = draft.copy();
        copy.done = was; // completion goes through setDone, so subtasks and repeats follow
        String id = repo.save(from, copy);
        repo.setMeta(id, extra);
        if (done != was) repo.setDone(from, id, done);
        if (!isNew) repo.moveToList(from, id, target);
        draft.id = id;
        draft.list = repo.id(target);
        focused = id;
        touched = false;
        return id;
    }

    /** A one-field dialog. */
    private void ask(String title, String value, int max, Consumer<String> result) {
        boolean multi = title.equals("Details");
        EditText in = new EditText(this);
        in.setSingleLine(!multi);
        if (multi) in.setMaxLines(4);
        in.setInputType(InputType.TYPE_CLASS_TEXT
                | (multi ? InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                : InputType.TYPE_TEXT_FLAG_CAP_SENTENCES));
        in.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        in.setText(value);
        in.setSelection(in.length());

        Runnable save = () -> result.accept(in.getText().toString().trim());
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(in)
                .setPositiveButton("Save", (x, w) -> save.run())
                .setNegativeButton("Cancel", null)
                .create();
        if (!multi) {
            in.setImeOptions(EditorInfo.IME_ACTION_DONE);
            in.setOnEditorActionListener((v, action, e) -> {
                if (action != EditorInfo.IME_ACTION_DONE
                        && (e == null || e.getAction() != KeyEvent.ACTION_DOWN)) return false;
                save.run();
                d.dismiss();
                return true;
            });
        }
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.show();
        Theme.applyFont(d.getWindow().getDecorView());
        in.requestFocus();
    }

    // ---- navigation ------------------------------------------------------------------------

    private void open(int s) {
        screen = s;
        render();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (screen == TASKS && e.getAction() == KeyEvent.ACTION_DOWN) {
            String at = cursor();
            Model.Task task = at == null ? null : shown.get(at);
            boolean once = e.getRepeatCount() == 0;
            switch (k) {
                case KeyEvent.KEYCODE_DPAD_LEFT: switchView(-1); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT: switchView(1); return true;
                case KeyEvent.KEYCODE_STAR: // edit the task under the cursor; elsewhere, the menu
                    if (once) {
                        if (task != null) edit(task, task.parent);
                        else open(MENU);
                    }
                    return true;
                case KeyEvent.KEYCODE_MENU: open(MENU); return true;
                case KeyEvent.KEYCODE_0:
                    if (once && !list.equals(STARRED)) edit(null, "");
                    return true;
                case KeyEvent.KEYCODE_1:
                    if (once && task != null) {
                        Model.Meta m = repo.meta(task.id);
                        m.star = !m.star;
                        repo.setMeta(task.id, m);
                        focused = task.id;
                        render();
                    }
                    return true;
                case KeyEvent.KEYCODE_2:
                case KeyEvent.KEYCODE_8:
                    if (task == null) return true;
                    if (byDate() || isView()) {
                        status = "TO MOVE: SORT BY MY ORDER";
                        showStatus();
                    } else if (repo.move(list, task.id, k == KeyEvent.KEYCODE_2 ? -1 : 1)) {
                        focused = task.id;
                        changed();
                    }
                    return true;
                default: break;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    private void toggle(String id) {
        Model.Task t = shown.get(id);
        if (t == null) return;
        focused = t.id;
        // The row is about to leave for the completed section: move the cursor to a neighbour.
        if (!t.done) {
            int at = order.indexOf(id);
            focused = NEW;
            for (int i = at + 1; i < order.size() && focused.equals(NEW); i++) {
                Model.Task n = shown.get(order.get(i));
                if (!n.done && !n.parent.equals(t.id)) focused = n.id;
            }
            for (int i = at - 1; i >= 0 && focused.equals(NEW); i--) {
                if (!shown.get(order.get(i)).done) focused = order.get(i);
            }
        }
        repo.setDone(t.list, t.id, !t.done);
        changed();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (screen == EDIT) {
            save();
            open(TASKS);
            changed();
        } else if (screen == MENU) {
            open(TASKS);
        } else {
            super.onBackPressed();
        }
    }
}
