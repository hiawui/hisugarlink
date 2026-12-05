package com.hiawui.hisugarlink;

import static com.hiawui.hisugarlink.Views.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;
import com.hiawui.hisugarlink.data.Person;
import com.hiawui.hisugarlink.data.Reading;
import com.hiawui.hisugarlink.data.RecordStore;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends Activity {
    Views ui;
    SharedPreferences prefs;
    RecordStore store;
    final ExecutorService database = Executors.newSingleThreadExecutor();
    private FrameLayout content;
    private Button unitButton, journalTab, meterTab, peopleTab;
    private Journal journal;
    private TrendPage trend;
    private Runnable removeTrendBack;
    private MeterPage meters;
    private PeoplePage profiles;
    private static final int PAGE_SIZE = 50;
    private List<Reading> journalRows = new ArrayList<>();
    private long journalGeneration, trendGeneration;
    private boolean hasOlder, loadingOlder, olderFailed;
    // The initial viewport and its neighboring records; never load an entire person's history.
    private long chartOwner;
    private int chartDays;
    private Long chartRequestedEnd;
    private RecordStore.ChartWindow chartWindow;
    private boolean chartFailed;
    private List<Person> people = Collections.emptyList();
    enum Page { JOURNAL, TREND, METER, PEOPLE }
    private Page page = Page.JOURNAL;
    long filterId; // 0 = all people; this is a view filter, not the default for new records.
    private boolean loaded, loadFailed, useMg;
    private LocalDate visibleDate;
    private final BroadcastReceiver clockChanges = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { checkDate(); }
    };

    private void checkDate() {
        LocalDate today = LocalDate.now();
        if (today.equals(visibleDate)) return;
        visibleDate = today;
        if (page == Page.PEOPLE || page == Page.TREND) open(page);
    }

    @Override protected void onStart() {
        super.onStart();
        IntentFilter changes = new IntentFilter(Intent.ACTION_DATE_CHANGED);
        changes.addAction(Intent.ACTION_TIME_CHANGED);
        changes.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(clockChanges, changes, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(clockChanges, changes);
        checkDate();
    }

    @Override protected void onStop() {
        unregisterReceiver(clockChanges);
        super.onStop();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        ui = new Views(this);
        prefs = getSharedPreferences("preferences", MODE_PRIVATE);
        useMg = prefs.getBoolean("useMg", false);
        store = new RecordStore(getApplicationContext());
        journal = new Journal(this);
        trend = new TrendPage(this, state);
        meters = new MeterPage(this);
        profiles = new PeoplePage(this);
        if (state != null) filterId = state.getLong("filterId");
        LinearLayout root = ui.column();
        root.setBackgroundColor(PAPER);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        LinearLayout header = ui.row();
        ui.pad(header, 20, 10);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_drop);
        header.addView(icon, ui.dp(32), ui.dp(32));
        ui.gap(header, 10);
        ui.stretch(header, ui.text("糖记", 22, INK, true));
        unitButton = ui.button(getString(R.string.picker_option, unit()), WHITE, GREEN, v -> chooseUnit());
        unitButton.setContentDescription("显示单位，当前 " + unit());
        header.addView(unitButton);
        root.addView(header);
        content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(MATCH, 0, 1));
        LinearLayout nav = ui.row();
        nav.setGravity(Gravity.CENTER);
        ui.pad(nav, 18, 8);
        journalTab = ui.button("血糖记录", PAPER, GREEN, v -> open(Page.JOURNAL));
        meterTab = ui.button("血糖仪", PAPER, GREEN, v -> open(Page.METER));
        peopleTab = ui.button("用户管理", PAPER, GREEN, v -> open(Page.PEOPLE));
        ui.stretch(nav, journalTab);
        ui.gap(nav, 8);
        ui.stretch(nav, meterTab);
        ui.gap(nav, 8);
        ui.stretch(nav, peopleTab);
        root.addView(nav);
        setContentView(root);
        String restored = state == null ? "" : state.getString("page", "");
        open(Page.TREND.name().equals(restored) ? Page.TREND : Page.PEOPLE.name().equals(restored) ? Page.PEOPLE
                : Page.METER.name().equals(restored) ? Page.METER : Page.JOURNAL);
        reload();
    }

    String unit() { return useMg ? "mg/dL" : "mmol/L"; }

    String value(double mgDl) {
        return String.format(Locale.ROOT, useMg ? "%.0f" : "%.1f", useMg ? mgDl : mgDl / Reading.MG_DL_PER_MMOL_L);
    }

    private void chooseUnit() {
        new AlertDialog.Builder(this).setTitle("血糖显示单位")
            .setSingleChoiceItems(new String[]{"mmol/L", "mg/dL"}, useMg ? 1 : 0, (dialog, index) -> {
                useMg = index == 1;
                prefs.edit().putBoolean("useMg", useMg).apply();
                unitButton.setText(getString(R.string.picker_option, unit()));
                unitButton.setContentDescription("显示单位，当前 " + unit());
                dialog.dismiss();
                if (page == Page.JOURNAL) showJournal();
                else if (page == Page.TREND) open(page);
            }).show();
    }

    void open(Page target) {
        if (target != Page.TREND && page == Page.TREND) invalidateChart();
        if (target != Page.TREND && removeTrendBack != null) {
            removeTrendBack.run();
            removeTrendBack = null;
        }
        if (target == Page.TREND && removeTrendBack == null && Build.VERSION.SDK_INT >= 33) {
            android.window.OnBackInvokedCallback back = () -> open(Page.JOURNAL);
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
            removeTrendBack = () -> getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        }
        page = target;
        for (Button tab : new Button[]{journalTab, meterTab, peopleTab}) {
            boolean selected = tab == (page == Page.METER ? meterTab : page == Page.PEOPLE ? peopleTab : journalTab);
            tab.setBackground(ui.shape(selected ? MINT : PAPER, 14));
            tab.setSelected(selected);
        }
        content.removeAllViews();
        if (page == Page.METER) content.addView(meters.view());
        else if (page == Page.TREND) showTrend();
        else if (page == Page.PEOPLE && loadFailed) content.addView(ui.button("无法读取用户，点此重试", WHITE, GREEN, v -> reload()));
        else if (page == Page.PEOPLE) content.addView(profiles.view());
        else showJournal();
    }

    List<Person> people() { return people; }

    void filter(long id) {
        if (id != filterId) { filterId = id; reload(); }
    }

    void openTrend(long personId) {
        if (personId <= 0) {
            PersonPicker.show(this, "选择曲线用户", 0, false, this::openTrend);
        } else {
            trend.selectPerson(personId);
            open(Page.TREND);
        }
    }

    @Override public void onBackPressed() {
        if (page == Page.TREND) open(Page.JOURNAL);
        else super.onBackPressed();
    }

    private void showJournal() {
        content.removeAllViews();
        content.addView(journal.view(journalRows, loaded, loadFailed, hasOlder));
        if (loadingOlder || olderFailed) journal.pageChanged(hasOlder, loadingOlder, olderFailed);
    }

    void reload() {
        long generation = ++journalGeneration;
        long requested = filterId;
        journalRows = new ArrayList<>();
        loaded = loadFailed = hasOlder = loadingOlder = olderFailed = false;
        invalidateChart();
        if (page == Page.JOURNAL) showJournal();
        database.execute(() -> {
            try {
                List<Person> persons = store.listPeople();
                long owner = persons.stream().anyMatch(p -> p.id == requested) ? requested : 0;
                List<Reading> result = store.listPage(owner, null, PAGE_SIZE + 1);
                runOnUiThread(() -> {
                    if (isDestroyed() || generation != journalGeneration) return;
                    appendPage(result);
                    people = persons;
                    filterId = owner;
                    loaded = true;
                    loadFailed = false;
                    open(page);
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || generation != journalGeneration) return;
                    loadFailed = true;
                    open(page);
                });
            }
        });
    }

    private void appendPage(List<Reading> result) {
        hasOlder = result.size() > PAGE_SIZE;
        journalRows.addAll(result.subList(0, Math.min(PAGE_SIZE, result.size())));
    }

    void loadOlder() {
        if (isDestroyed() || page != Page.JOURNAL || !loaded || !hasOlder || loadingOlder) return;
        long generation = journalGeneration, owner = filterId;
        Reading before = journalRows.get(journalRows.size() - 1);
        loadingOlder = true;
        olderFailed = false;
        journal.pageChanged(true, true, false);
        database.execute(() -> {
            try {
                List<Reading> result = store.listPage(owner, before, PAGE_SIZE + 1);
                runOnUiThread(() -> {
                    if (isDestroyed() || generation != journalGeneration) return;
                    appendPage(result);
                    loadingOlder = false;
                    if (page == Page.JOURNAL) journal.pageChanged(hasOlder, false, false);
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || generation != journalGeneration) return;
                    loadingOlder = false;
                    olderFailed = true;
                    if (page == Page.JOURNAL) journal.pageChanged(true, false, true);
                });
            }
        });
    }

    private void invalidateChart() {
        trendGeneration++;
        trend.detach();
        chartOwner = 0;
        chartWindow = null;
        chartFailed = false;
    }

    private void showTrend() {
        long owner = trend.personId();
        int days = trend.days();
        Long end = trend.requestedEnd();
        if (loaded && !loadFailed && owner > 0 && (owner != chartOwner || days != chartDays
                || !java.util.Objects.equals(end, chartRequestedEnd))) {
            invalidateChart();
            chartOwner = owner;
            chartDays = days;
            chartRequestedEnd = end;
            long generation = trendGeneration;
            database.execute(() -> {
                try {
                    RecordStore.ChartWindow result = store.chartWindow(owner, days, end);
                    runOnUiThread(() -> {
                        if (isDestroyed() || generation != trendGeneration) return;
                        chartWindow = result;
                        open(Page.TREND);
                    });
                } catch (RuntimeException error) {
                    runOnUiThread(() -> {
                        if (isDestroyed() || generation != trendGeneration) return;
                        chartFailed = true;
                        open(Page.TREND);
                    });
                }
            });
        }
        content.addView(trend.view(chartWindow, loaded && (owner == 0 || chartWindow != null), loadFailed || chartFailed));
    }

    void saveManual(LocalDateTime when, double mgDl, String note, long personId, Runnable saved, Runnable failed) {
        database.execute(() -> {
            try {
                store.addManual(when, mgDl, note, personId);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    saved.run();
                    reload();
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> { if (!isDestroyed()) failed.run(); });
            }
        });
    }

    void saveMeterNote(long readingId, String note, Consumer<Reading> saved, Runnable failed) {
        updateReading(readingId, () -> store.setMeterNote(readingId, note), saved, failed);
    }

    void assignPerson(long readingId, long personId, Consumer<Reading> saved, Runnable failed) {
        updateReading(readingId, () -> store.assignPerson(readingId, personId), saved, failed);
    }

    private void updateReading(long readingId, Runnable write, Consumer<Reading> saved, Runnable failed) {
        database.execute(() -> {
            Reading updated;
            try {
                write.run();
                updated = store.getReading(readingId);
            } catch (RuntimeException error) {
                runOnUiThread(() -> { if (!isDestroyed()) failed.run(); });
                return;
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                saved.accept(updated);
                reload();
            });
        });
    }

    void deleteManual(long id) {
        database.execute(() -> {
            try {
                store.deleteManual(id);
                runOnUiThread(() -> { if (!isDestroyed()) reload(); });
            } catch (RuntimeException error) {
                runOnUiThread(() -> toast("删除失败，请重试"));
            }
        });
    }

    void toast(String message) { if (!isDestroyed()) Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        meters.permissionResult(code);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        meters.activityResult(request, result);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putLong("filterId", filterId);
        trend.save(out);
    }

    @Override protected void onDestroy() {
        if (removeTrendBack != null) removeTrendBack.run();
        meters.close();
        database.execute(store::close);
        database.shutdown();
        super.onDestroy();
    }
}
