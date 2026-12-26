package app.qintasks;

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
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Four screens in one activity: tasks, task editor, list menu and setup. Everything works from
 * the D-pad and number keys; Back goes up one level (and saves in the editor). The app only
 * talks to Google while it is open.
 */
public class MainActivity extends Activity {
    private static final int TASKS = 0, EDIT = 1, MENU = 2, SETUP = 3;

    // One sync at a time, and it outlives the activity.
    private static final ExecutorService net = Executors.newSingleThreadExecutor();
    private static Repo repo;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Auth auth;
    private SharedPreferences prefs;
    private int screen = TASKS;
    private String list = "", focused = "";
    private Model.Task draft;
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
                String at = screen == TASKS ? focusedTask() : null;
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
        head.setBackground(Theme.shape(0, Theme.line, 1, 7));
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

        LinearLayout col = Ui.column(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        String hint;
        View focus;
        if (screen == SETUP) {
            big.setText("TASKS");
            small.setText("LINK // GOOGLE");
            focus = buildSetup(col);
            hint = "OK: select";
        } else if (screen == EDIT) {
            big.setText(draft.id.isEmpty() ? (draft.parent.isEmpty() ? "NEW TASK" : "NEW SUBTASK") : "EDIT TASK");
            small.setText("> INPUT");
            focus = buildEdit(col);
            hint = "Up/Down: row    Back: save";
        } else if (screen == MENU) {
            big.setText("LISTS");
            small.setText("MENU // " + listTitle());
            focus = buildMenu(col);
            hint = "OK: select    Back: tasks";
        } else {
            focus = buildTasks(col, big, small);
            hint = "OK:edit #:done 0:new *:menu 2/8:move";
        }

        TextView keys = Ui.text(this, hint, 10, Theme.dim);
        keys.setGravity(Gravity.CENTER);
        keys.setPadding(Theme.dp(2), Theme.dp(4), Theme.dp(2), Theme.dp(4));
        keys.setBackground(Theme.shape(0, Theme.line, 1, 4));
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
        boolean hasId = !auth.clientId().isEmpty();
        View signIn = action(col, "> SIGN IN", Theme.text, () -> {
            if (auth.clientId().isEmpty()) {
                status = "SET A CLIENT ID FIRST";
                showStatus();
                return;
            }
            try {
                startActivity(auth.signInIntent());
            } catch (ActivityNotFoundException e) {
                status = "NO BROWSER";
                showStatus();
            }
        });
        View id = action(col, hasId ? "Client ID: set" : "Client ID: none", Theme.text,
                () -> ask("Client ID", auth.clientId(), 200, s -> {
                    auth.setClientId(s);
                    render();
                }));
        TextView info = Ui.text(this, "Google Cloud needs:\n\npackage\napp.qintasks\n\nSHA-1\n"
                + auth.certificate().replaceAll("((?:..:){5})", "$1\n"), 11, Theme.dim);
        info.setPadding(Theme.dp(4), Theme.dp(10), Theme.dp(4), Theme.dp(10));
        info.setFocusable(true); // so the D-pad can scroll down to it
        col.addView(info);
        return hasId ? signIn : id;
    }

    // ---- tasks -----------------------------------------------------------------------------

    private String listTitle() {
        for (Model.TaskList l : repo.lists()) if (l.id.equals(list)) return l.title;
        return "";
    }

    /** Keeps {@link #list} pointing at a list that exists. */
    private int listIndex(List<Model.TaskList> all) {
        list = repo.id(list);
        for (int i = 0; i < all.size(); i++) if (all.get(i).id.equals(list)) return i;
        if (!all.isEmpty()) list = all.get(0).id;
        return 0;
    }

    private View buildTasks(LinearLayout col, TextView big, TextView small) {
        List<Model.TaskList> lists = repo.lists();
        int index = listIndex(lists);
        if (lists.isEmpty()) {
            big.setText("TASKS");
            small.setText(syncing ? "LOADING" : "NO LISTS");
            return action(col, "+ NEW LIST", Theme.text, this::newList);
        }
        List<Model.Task> tasks = repo.tasks(list);
        boolean showDone = prefs.getBoolean("show_done", false);
        int open = 0;
        for (Model.Task t : tasks) if (!t.done) open++;
        big.setText(lists.get(index).title);
        small.setText("< " + (index + 1) + "/" + lists.size() + " > // " + open + " OPEN");

        View add = action(col, "+ NEW TASK", Theme.text, () -> edit(null, ""));
        add.setTag("");
        View focus = add;
        String want = repo.id(focused);
        for (Model.Task t : tasks) {
            if (t.done && !showDone) continue;
            LinearLayout r = Ui.row(this);
            r.setTag(t.id);
            TextView box = Ui.text(this, t.done ? "[x]" : "[ ]", 14, t.done ? Theme.dim : Theme.text);
            box.setPadding(t.parent.isEmpty() ? 0 : Theme.dp(14), 0, Theme.dp(8), 0);
            r.addView(box);
            LinearLayout words = Ui.column(this);
            TextView title = Ui.text(this, t.title.isEmpty() ? "(no title)" : t.title, 15,
                    t.done ? Theme.dim : Theme.text);
            title.setMaxLines(2);
            title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (t.done) title.setPaintFlags(title.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            words.addView(title);
            if (!t.due.isEmpty()) {
                LocalDate due = LocalDate.parse(t.due);
                boolean late = !t.done && due.isBefore(LocalDate.now());
                String when = due.equals(LocalDate.now()) ? "TODAY"
                        : due.equals(LocalDate.now().plusDays(1)) ? "TOMORROW" : format(due, "EEE d MMM");
                TextView sub = Ui.text(this, (late ? "! " : "") + when, 11, late ? Theme.error : Theme.dim);
                sub.setPadding(0, Theme.dp(4), 0, 0);
                words.addView(sub);
            }
            r.addView(words);
            r.setOnClickListener(v -> edit(t, t.parent));
            col.addView(r, Ui.rowLp());
            if (t.id.equals(want)) focus = r;
        }
        return focus;
    }

    /** The task id of the focused row, "" for the "new task" row, null if neither. */
    private String focusedTask() {
        View v = getCurrentFocus();
        return v != null && v.getTag() instanceof String ? (String) v.getTag() : null;
    }

    private void switchList(int delta) {
        List<Model.TaskList> all = repo.lists();
        if (all.isEmpty()) return;
        list = all.get(Math.floorMod(listIndex(all) + delta, all.size())).id;
        prefs.edit().putString("list", list).apply();
        focused = "";
        render();
    }

    private void newList() {
        ask("New list", "", 100, s -> {
            if (s.isEmpty()) return;
            list = repo.addList(s);
            prefs.edit().putString("list", list).apply();
            open(TASKS);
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
        boolean showDone = prefs.getBoolean("show_done", false);
        View first = action(col, "Sync now", Theme.text, () -> {
            open(TASKS);
            sync();
        });
        action(col, "Show done: " + (showDone ? "ON" : "OFF"), Theme.text, () -> {
            prefs.edit().putBoolean("show_done", !showDone).apply();
            open(TASKS);
        });
        action(col, "+ New list", Theme.text, this::newList);
        if (!listTitle().isEmpty()) {
            action(col, "Rename list", Theme.text, () -> ask("Rename list", listTitle(), 100, s -> {
                if (s.isEmpty()) return;
                repo.renameList(list, s);
                open(TASKS);
                changed();
            }));
            confirm(col, "Clear done tasks", () -> {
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
        return first;
    }

    // ---- editor ----------------------------------------------------------------------------

    private void edit(Model.Task t, String parent) {
        draft = t == null ? new Model.Task("") : t.copy();
        draft.parent = parent;
        focused = draft.id;
        touched = false;
        armed = false;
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

    private static String dueText(String due) {
        return due.isEmpty() ? "None" : format(LocalDate.parse(due), "d MMM yyyy");
    }

    private void setDue(TextView view, String due) {
        draft.due = due;
        touched = true;
        view.setText(dueText(due));
    }

    private View buildEdit(LinearLayout col) {
        TextView title = field(col, "Title", draft.title.isEmpty() ? "None" : draft.title);
        View titleRow = (View) title.getParent();
        titleRow.setOnClickListener(v -> ask("Title", draft.title, 1024, s -> {
            draft.title = s;
            touched = true;
            title.setText(s.isEmpty() ? "None" : s);
        }));

        TextView notes = field(col, "Notes", draft.notes.isEmpty() ? "None" : draft.notes.replace('\n', ' '));
        ((View) notes.getParent()).setOnClickListener(v -> ask("Notes", draft.notes, 8192, s -> {
            draft.notes = s;
            touched = true;
            notes.setText(s.isEmpty() ? "None" : s.replace('\n', ' '));
        }));

        // Due: Left/Right step a day; OK opens a picker; 0 or Del clears.
        TextView due = field(col, "Due", dueText(draft.due));
        View dueRow = (View) due.getParent();
        dueRow.setOnKeyListener((v, k, e) -> {
            if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT) {
                LocalDate d = draft.due.isEmpty() ? LocalDate.now()
                        : LocalDate.parse(draft.due).plusDays(k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                setDue(due, d.toString());
                return true;
            }
            if (k == KeyEvent.KEYCODE_0 || k == KeyEvent.KEYCODE_DEL) {
                setDue(due, "");
                return true;
            }
            return false;
        });
        dueRow.setOnClickListener(v -> {
            LocalDate d = draft.due.isEmpty() ? LocalDate.now() : LocalDate.parse(draft.due);
            new DatePickerDialog(this, (x, y, m, day) -> setDue(due, LocalDate.of(y, m + 1, day).toString()),
                    d.getYear(), d.getMonthValue() - 1, d.getDayOfMonth()).show();
        });

        TextView done = field(col, "Done", draft.done ? "YES" : "NO");
        ((View) done.getParent()).setOnClickListener(v -> {
            draft.done = !draft.done;
            touched = true;
            done.setText(draft.done ? "YES" : "NO");
        });

        if (!draft.id.isEmpty()) {
            if (draft.parent.isEmpty()) { // Google allows one level of subtasks
                action(col, "+ Add subtask", Theme.text, () -> {
                    String parent = save();
                    edit(null, parent);
                });
            }
            confirm(col, "Delete task", () -> {
                repo.delete(list, draft.id);
                focused = "";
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
        // Completion goes through setDone, so subtasks follow.
        boolean done = draft.done;
        boolean was = false;
        for (Model.Task t : repo.tasks(list)) if (t.id.equals(repo.id(draft.id))) was = t.done;
        String id = repo.save(list, draft);
        if (done != was) {
            if (draft.id.isEmpty()) {
                if (done) repo.setDone(list, id, true);
            } else {
                repo.setDone(list, id, done);
            }
        }
        focused = id;
        touched = false;
        return id;
    }

    /** A one-field dialog. */
    private void ask(String title, String value, int max, Consumer<String> result) {
        boolean multi = title.equals("Notes");
        EditText in = new EditText(this);
        in.setSingleLine(!multi);
        if (multi) in.setMaxLines(4);
        in.setInputType(InputType.TYPE_CLASS_TEXT
                | (multi ? InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                : title.equals("Client ID") ? InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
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
            String task = focusedTask();
            boolean onTask = task != null && !task.isEmpty();
            switch (k) {
                case KeyEvent.KEYCODE_DPAD_LEFT: switchList(-1); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT: switchList(1); return true;
                case KeyEvent.KEYCODE_STAR:
                case KeyEvent.KEYCODE_MENU: open(MENU); return true;
                case KeyEvent.KEYCODE_0:
                    if (!listTitle().isEmpty() && e.getRepeatCount() == 0) edit(null, "");
                    return true;
                case KeyEvent.KEYCODE_POUND:
                    if (onTask && e.getRepeatCount() == 0) toggle(task);
                    return true;
                case KeyEvent.KEYCODE_2:
                case KeyEvent.KEYCODE_8:
                    if (onTask && repo.move(list, task, k == KeyEvent.KEYCODE_2 ? -1 : 1)) {
                        focused = task;
                        changed();
                    }
                    return true;
                default: break;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    private void toggle(String task) {
        List<Model.Task> all = repo.tasks(list);
        String next = "";
        for (int i = 0; i < all.size(); i++) {
            Model.Task t = all.get(i);
            if (!t.id.equals(repo.id(task))) continue;
            // If the row is about to be hidden, move the cursor to the next open one.
            if (!t.done && !prefs.getBoolean("show_done", false)) {
                for (int j = i + 1; j < all.size(); j++) {
                    Model.Task n = all.get(j);
                    if (!n.done && !n.parent.equals(t.id)) {
                        next = n.id;
                        break;
                    }
                }
            } else {
                next = t.id;
            }
            repo.setDone(list, t.id, !t.done);
        }
        focused = next;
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
