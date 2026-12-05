package com.hiawui.hisugarlink;

import static com.hiawui.hisugarlink.Views.*;

import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import com.hiawui.hisugarlink.data.Reading;
import com.hiawui.hisugarlink.data.Person;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

final class Journal {
    static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy年M月d日  HH:mm", Locale.CHINA);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy年M月d日  EEEE", Locale.CHINA);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private final MainActivity activity;
    private final Views ui;
    private Paging paging;

    Journal(MainActivity activity) { this.activity = activity; ui = activity.ui; }

    View view(List<Reading> records, boolean loaded, boolean failed, boolean hasMore) {
        paging = null;
        Person selected = activity.people().stream().filter(p -> p.id == activity.filterId).findFirst().orElse(null);
        ListView list = new ListView(activity);
        ui.pad(list, 18, 4);
        list.setClipToPadding(false);
        list.setDivider(new ColorDrawable(Color.TRANSPARENT));
        list.setDividerHeight(ui.dp(5));
        LinearLayout header = ui.column();
        LinearLayout heading = ui.row();
        ui.stretch(heading, ui.text("血糖记录", 30, INK, true));
        Button filter = ui.button(activity.getString(R.string.picker_option, selected == null ? "全部用户" : selected.name), WHITE, GREEN, v ->
            PersonPicker.show(activity, "按用户查看", activity.filterId, true, activity::filter));
        filter.setMaxWidth(ui.dp(148));
        filter.setSingleLine(true);
        filter.setEllipsize(android.text.TextUtils.TruncateAt.END);
        filter.setEnabled(loaded && !failed);
        heading.addView(filter);
        header.addView(heading);
        ui.gap(header, 14);
        LinearLayout card = ui.column();
        card.setBackground(ui.shape(GREEN, 22));
        ui.pad(card, 22, 18);
        card.addView(ui.text("最近一次测量", 15, LIME, true));
        LinearLayout values = ui.row();
        values.setGravity(Gravity.BOTTOM);
        Reading latest = records.isEmpty() ? null : records.get(0);
        String latestLabel = latest == null || latest.manual ? "" : meterNoteLabel(latest);
        String value = latest == null ? "—" : activity.value(latest.mgDl);
        values.addView(ui.text(value, 48, WHITE, true));
        ui.gap(values, 8);
        TextView unit = ui.text(activity.unit(), 17, WHITE, false);
        unit.setPadding(0, 0, 0, ui.dp(9));
        values.addView(unit);
        card.addView(values);
        String detail = failed ? "本地记录读取失败" : !loaded ? "正在读取本地记录…" : latest == null ? "尚无血糖记录"
            : latest.personName + "  ·  " + DATE_TIME.format(latest.measuredAt) + "  ·  " + source(latest);
        card.addView(ui.text(detail, 14, WHITE, false));
        if (latest != null && loaded && !failed) {
            if (!latestLabel.isEmpty()) card.addView(notePreview(latestLabel, WHITE));
            card.setOnClickListener(v -> details(latest));
            card.setFocusable(true);
            // Label the click action without replacing the reading and note read by TalkBack.
            card.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_CLICK, "查看测量详情"));
                }
            });
        }
        header.addView(card);
        ui.gap(header, 14);
        LinearLayout actions = ui.row();
        Button manual = ui.button("＋ 手动记录", MINT, GREEN, v -> new ManualEntry(activity).show());
        manual.setEnabled(loaded && !failed);
        ui.stretch(actions, manual);
        ui.gap(actions, 8);
        ui.stretch(actions, ui.button("同步血糖仪", GREEN, WHITE, v -> activity.open(MainActivity.Page.METER)));
        header.addView(actions);
        ui.gap(header, 8);
        Button trend = ui.button("血糖曲线", MINT, GREEN, v -> activity.openTrend(activity.filterId));
        trend.setEnabled(loaded && !failed && !activity.people().isEmpty());
        header.addView(trend);
        ui.gap(header, 24);
        LinearLayout title = ui.row();
        ui.stretch(title, ui.text("历史记录", 20, INK, true));
        TextView count = ui.text(activity.getString(R.string.journal_count, records.size()), 14, MUTED, false);
        if (loaded && !failed) title.addView(count);
        header.addView(title);
        ui.gap(header, 8);
        if (failed) header.addView(ui.button("重新读取记录", WHITE, GREEN, v -> activity.reload()));
        else if (loaded && records.isEmpty()) {
            TextView empty = ui.text(selected == null ? "同步血糖仪或手动记下一次测量，即可在这里按日期查看。" : "该用户还没有血糖记录。可在全部用户的记录详情中更改所属用户。", 15, MUTED, false);
            ui.pad(empty, 16, 20);
            empty.setBackground(ui.shape(WHITE, 14));
            header.addView(empty);
        }
        list.addHeaderView(header, null, false);
        Entries entries = new Entries(records, latestLabel);
        if (loaded && !failed && hasMore) {
            paging = new Paging(entries, count);
            list.addFooterView(paging.footer, null, false);
            paging.update(true, false, false);
        }
        list.setAdapter(entries);
        if (paging != null) list.setOnScrollListener(paging);
        list.setOnItemClickListener((parent, row, pos, id) -> {
            Object entry = parent.getItemAtPosition(pos);
            if (entry instanceof Reading) details((Reading) entry);
        });
        return list;
    }

    void pageChanged(boolean hasMore, boolean loading, boolean failed) {
        if (paging != null) paging.update(hasMore, loading, failed);
    }

    private final class Paging implements AbsListView.OnScrollListener {
        final Entries entries;
        final TextView count, footer = ui.text("", 15, MUTED, false);
        int displayedCount;
        boolean autoLoad;

        Paging(Entries entries, TextView count) {
            this.entries = entries;
            this.count = count;
            displayedCount = entries.getCount();
            footer.setGravity(Gravity.CENTER);
            ui.pad(footer, 12, 16);
        }

        void update(boolean hasMore, boolean loading, boolean failed) {
            autoLoad = hasMore && !loading && !failed;
            int size = entries.getCount();
            count.setText(activity.getString(hasMore ? R.string.journal_loaded_count : R.string.journal_count, size));
            footer.setText(failed ? "加载失败，点此重试" : loading ? "正在加载更早的记录…" : hasMore ? "向上滑动，查看更多记录" : "已显示全部记录");
            footer.setOnClickListener(failed ? v -> {
                if (paging == this && v.isAttachedToWindow()) activity.loadOlder();
            } : null);
            footer.setClickable(failed);
            footer.setFocusable(failed);
            if (size != displayedCount) {
                displayedCount = size;
                entries.notifyDataSetChanged();
            }
        }

        @Override public void onScroll(AbsListView list, int first, int visible, int total) {
            // Android calls onScroll even during listener registration and layout. Only page
            // after leaving the top of the currently attached list, never on a failed request.
            if (paging == this && autoLoad && list.isAttachedToWindow() && first > 0 && visible > 0
                    && first + visible >= total - 3) activity.loadOlder();
        }

        @Override public void onScrollStateChanged(AbsListView list, int state) { }
    }

    private String source(Reading reading) { return reading.manual ? "手动记录" : "血糖仪同步"; }

    private String meterNoteLabel(Reading reading) {
        if (!TextUtils.isEmpty(reading.note)) return "备注：" + reading.note;
        String suggestion = MeterNoteEditor.unconfirmedSuggestion(reading);
        return suggestion.isEmpty() ? "" : "建议：" + suggestion;
    }

    private TextView notePreview(String label, int color) {
        TextView note = ui.text(label, 14, color, false);
        note.setPadding(0, ui.dp(4), 0, 0);
        note.setMaxLines(2);
        note.setEllipsize(TextUtils.TruncateAt.END);
        return note;
    }

    private final class Entries extends BaseAdapter {
        final List<Reading> records;
        final String latestLabel;
        Entries(List<Reading> records, String latestLabel) { this.records = records; this.latestLabel = latestLabel; }
        public int getCount() { return records.size(); }
        public Reading getItem(int pos) { return records.get(pos); }
        public long getItemId(int pos) { return getItem(pos).id; }
        public View getView(int pos, View recycled, ViewGroup parent) {
            Reading record = getItem(pos);
            EntryRow row = recycled == null ? new EntryRow() : (EntryRow) recycled;
            boolean firstOfDay = pos == 0 || !getItem(pos - 1).measuredAt.toLocalDate().equals(record.measuredAt.toLocalDate());
            row.day.setVisibility(firstOfDay ? View.VISIBLE : View.GONE);
            if (firstOfDay) row.day.setText(DAY.format(record.measuredAt));
            row.time.setText(TIME.format(record.measuredAt));
            row.origin.setText(activity.getString(R.string.owner_and_source, record.personName, source(record)));
            row.concentration.setText(activity.value(record.mgDl));
            String label = pos == 0 ? latestLabel : record.manual ? "" : meterNoteLabel(record);
            row.note.setText(label);
            row.note.setVisibility(label.isEmpty() ? View.GONE : View.VISIBLE);
            return row;
        }
    }

    private final class EntryRow extends LinearLayout {
        final TextView day = ui.text("", 13, MUTED, true);
        final TextView time = ui.text("", 18, INK, true);
        final TextView origin = ui.text("", 13, MUTED, false);
        final TextView concentration = ui.text("", 25, GREEN, true);
        final TextView note = notePreview("", INK);

        EntryRow() {
            super(activity);
            setOrientation(VERTICAL);
            ui.pad(day, 3, 7);
            addView(day);
            LinearLayout card = ui.column();
            card.setBackground(ui.shape(WHITE, 14));
            ui.pad(card, 16, 11);
            LinearLayout line = ui.row();
            LinearLayout when = ui.column();
            when.addView(time);
            when.addView(origin);
            ui.stretch(line, when);
            line.addView(concentration);
            ui.gap(line, 6);
            line.addView(ui.text(activity.unit(), 13, MUTED, false));
            card.addView(line);
            card.addView(note);
            addView(card);
        }
    }

    private String detailMessage(Reading r) {
        String message = "所属用户：" + r.personName + "\n" + DATE_TIME.format(r.measuredAt) + "\n" + source(r);
        if (!r.manual) {
            String label = meterNoteLabel(r);
            message += "\n设备  " + r.deviceId + "\n记录序号  " + r.sequenceNumber
                + "\n\n" + (label.isEmpty() ? "暂无备注" : label);
        } else if (!TextUtils.isEmpty(r.note)) message += "\n\n" + r.note;
        return message;
    }

    private void details(Reading r) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity)
            .setTitle(activity.value(r.mgDl) + " " + activity.unit()).setMessage(detailMessage(r))
            .setPositiveButton("完成", null).setNegativeButton("更改用户", null);
        if (r.manual) dialog.setNeutralButton("删除记录", (d, w) -> new AlertDialog.Builder(activity)
            .setTitle("删除这条手动记录？").setMessage(DATE_TIME.format(r.measuredAt) + "   " + activity.value(r.mgDl) + " " + activity.unit())
            .setNegativeButton("保留", null).setPositiveButton("删除", (confirm, ok) -> activity.deleteManual(r.id)).show());
        else dialog.setNeutralButton("编辑备注", null);
        bindDetailActions(dialog.show(), r);
    }

    // Use view click listeners so opening a child dialog doesn't dismiss the details underneath.
    private void bindDetailActions(AlertDialog dialog, Reading r) {
        Button owner = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        Button secondary = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        owner.setOnClickListener(v -> PersonPicker.show(activity, "更改所属用户", r.personId, false, id -> {
            if (r.personId == id) return;
            owner.setEnabled(false);
            secondary.setEnabled(false);
            activity.assignPerson(r.id, id, updated -> {
                refreshDetails(dialog, updated);
                activity.toast("已更改所属用户");
            }, () -> {
                owner.setEnabled(true);
                secondary.setEnabled(true);
                activity.toast("未能更改所属用户，请重试");
            });
        }));
        if (!r.manual) secondary.setOnClickListener(v -> new MeterNoteEditor(activity).show(r,
                updated -> refreshDetails(dialog, updated)));
        owner.setEnabled(true);
        secondary.setEnabled(true);
    }

    private void refreshDetails(AlertDialog dialog, Reading updated) {
        if (!dialog.isShowing()) return;
        dialog.setMessage(detailMessage(updated));
        bindDetailActions(dialog, updated);
    }
}
