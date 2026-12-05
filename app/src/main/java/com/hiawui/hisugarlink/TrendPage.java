package com.hiawui.hisugarlink;

import static com.hiawui.hisugarlink.Views.*;

import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.hiawui.hisugarlink.data.Person;
import com.hiawui.hisugarlink.data.Reading;
import com.hiawui.hisugarlink.data.RecordStore.ChartWindow;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** A read-only view of one profile. Chart selection is independent of the journal filter. */
final class TrendPage {
    private final MainActivity a;
    private final Views ui;
    private long personId, readingId;
    private int days = 7;
    private Long requestedEnd; // Exclusive local wall-clock second; null tracks the latest measurement day.
    private Pane active;
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    TrendPage(MainActivity activity, Bundle state) {
        a = activity;
        ui = a.ui;
        if (state != null) {
            personId = state.getLong("trend.person");
            readingId = state.getLong("trend.reading");
            days = state.getInt("trend.days") == 30 ? 30 : 7;
            if (state.containsKey("trend.endSecond")) requestedEnd = state.getLong("trend.endSecond");
            else if (state.containsKey("trend.end")) requestedEnd = LocalDate.ofEpochDay(state.getLong("trend.end"))
                    .plusDays(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
        }
    }

    void save(Bundle state) {
        state.putLong("trend.person", personId);
        state.putLong("trend.reading", readingId);
        state.putInt("trend.days", days);
        if (requestedEnd != null) state.putLong("trend.endSecond", requestedEnd);
    }

    void selectPerson(long id) {
        if (personId != id) { readingId = 0; requestedEnd = null; }
        personId = id;
    }

    long personId() { return personId; }
    int days() { return days; }
    Long requestedEnd() { return requestedEnd; }
    void detach() { active = null; }

    private void picker() {
        PersonPicker.show(a, "选择曲线用户", personId, false, a::openTrend);
    }

    View view(ChartWindow window, boolean loaded, boolean failed) {
        detach();
        ScrollView scroll = new ScrollView(a);
        LinearLayout body = ui.column();
        ui.pad(body, 18, 6);
        scroll.addView(body);
        LinearLayout heading = ui.row();
        ui.stretch(heading, ui.text("血糖曲线", 29, INK, true));
        heading.addView(ui.button("返回记录", WHITE, GREEN, v -> a.open(MainActivity.Page.JOURNAL)));
        body.addView(heading);
        ui.gap(body, 10);
        if (failed || !loaded) {
            body.addView(ui.text(failed ? "本地记录读取失败" : "正在读取本地记录…", 16, MUTED, false));
            if (failed) body.addView(ui.button("重新读取记录", WHITE, GREEN, v -> a.reload()));
            return scroll;
        }
        Person person = a.people().stream().filter(p -> p.id == personId).findFirst().orElse(null);
        String name = person == null ? "请选择用户" : person.name;
        if (person != null && a.people().stream().anyMatch(p -> p.id != personId && p.name.equals(person.name))) {
            name += "（编号 " + personId + "）";
        }
        Button choose = ui.button(a.getString(R.string.picker_option, name), MINT, GREEN, v -> picker());
        choose.setContentDescription("切换曲线用户");
        body.addView(choose);
        if (person == null || window == null) {
            body.addView(ui.text("请先选择一个用户，再查看其血糖曲线。", 15, MUTED, false));
            return scroll;
        }
        ui.gap(body, 10);
        LinearLayout ranges = ui.row();
        for (int span : new int[]{7, 30}) {
            if (ranges.getChildCount() != 0) ui.gap(ranges, 6);
            String label = span + "天";
            Button option = ui.button(label, span == days ? GREEN : WHITE, span == days ? WHITE : GREEN, v -> {
                if (days != span) { days = span; readingId = 0; a.open(MainActivity.Page.TREND); }
            });
            option.setSelected(span == days);
            ui.stretch(ranges, option);
        }
        body.addView(ranges);
        ui.gap(body, 8);
        if (!window.hasHistory) {
            readingId = 0;
            body.addView(ui.text("该用户暂无血糖记录。", 16, MUTED, false));
            return scroll;
        }
        active = new Pane(body, window);
        return scroll;
    }

    private static int lowerBound(List<Reading> points, long second) {
        int lo = 0, hi = points.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (points.get(mid).measuredAt.toEpochSecond(ZoneOffset.UTC) < second) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    /** Update the attached chart in place: a drag must never replace its own touch target. */
    private final class Pane {
        final long owner = personId;
        final int spanDays = days;
        final long width = spanDays * 86400L;
        final TextView dates = ui.text("", 16, INK, true), count = ui.text("", 16, INK, true);
        final TextView detail = ui.text("", 16, INK, false);
        final LinearLayout selected = ui.column();
        int from, to, current;
        final Button previous = ui.button("上一条", MINT, GREEN, v -> pick(current - 1));
        final Button next = ui.button("下一条", MINT, GREEN, v -> pick(current + 1));
        final Button retry = ui.button("重新读取此时段", WHITE, GREEN, v -> fetch());
        final GlucoseChart chart;
        ChartWindow data;
        long end;
        boolean pending, failed;

        Pane(LinearLayout body, ChartWindow data) {
            this.data = data;
            end = data.end;
            dates.setGravity(android.view.Gravity.CENTER);
            body.addView(dates);
            ui.gap(body, 8);
            LinearLayout card = ui.column();
            ui.pad(card, 12, 12);
            card.setBackground(ui.shape(WHITE, 16));
            body.addView(card);
            card.addView(count);
            chart = new GlucoseChart(a, data.points, spanDays, end, data.minEnd, data.maxEnd, id -> {
                for (int i = from; i < to; i++) if (this.data.points.get(i).id == id) { pick(i); break; }
            }, this::moved);
            card.addView(chart, MATCH, ui.dp(224));
            card.addView(ui.text("按住图表左右拖动时间轴，轻点查看测量。连线不代表期间的实际血糖。", 13, MUTED, false));
            body.addView(retry);
            ui.gap(body, 12);
            body.addView(selected);
            selected.addView(ui.text("选中测量", 16, INK, true));
            selected.addView(detail);
            ui.gap(selected, 8);
            LinearLayout step = ui.row();
            ui.stretch(step, previous);
            ui.gap(step, 8);
            ui.stretch(step, next);
            selected.addView(step);
            current = -1;
            for (int i = 0; i < data.points.size(); i++) if (data.points.get(i).id == readingId) { current = i; break; }
            render(true);
        }

        void moved(long position, boolean finished) {
            if (active != this) return;
            if (end != position) {
                end = position;
                requestedEnd = end == data.maxEnd ? null : Long.valueOf(end);
                render(false);
            }
            if (!failed && nearBufferEdge()) fetch();
        }

        boolean nearBufferEdge() {
            long margin = width / 3;
            return (data.bufferStart > data.minEnd - width && end-width-margin < data.bufferStart)
                    || (data.bufferEnd < data.maxEnd && end+margin > data.bufferEnd);
        }

        void fetch() {
            if (pending || active != this || a.isDestroyed()) return;
            pending = true;
            failed = false;
            long target = end;
            a.database.execute(() -> {
                try {
                    ChartWindow loaded = a.store.chartWindow(owner, spanDays, target);
                    a.runOnUiThread(() -> {
                        if (active != this || a.isDestroyed()) return;
                        pending = false;
                        // A quick reverse drag can move back out of an in-flight prefetch. Do not
                        // replace useful points with a buffer fetched for an abandoned position.
                        if (end != target && !covers(loaded)) {
                            if (nearBufferEdge()) fetch();
                            return;
                        }
                        data = loaded;
                        chart.setBuffer(data.points);
                        current = -1;
                        for (int i = 0; i < data.points.size(); i++) if (data.points.get(i).id == readingId) { current = i; break; }
                        render(true);
                        if (end != target && nearBufferEdge()) fetch();
                    });
                } catch (RuntimeException e) {
                    a.runOnUiThread(() -> {
                        if (active != this || a.isDestroyed()) return;
                        pending = false; failed = true; render(true);
                    });
                }
            });
        }

        boolean covers(ChartWindow window) {
            return end-width >= window.bufferStart && end <= window.bufferEnd;
        }

        void render(boolean force) {
            String range = CLOCK.format(LocalDateTime.ofEpochSecond(end-width, 0, ZoneOffset.UTC)) + " 至 "
                    + CLOCK.format(LocalDateTime.ofEpochSecond(end, 0, ZoneOffset.UTC));
            if (!range.contentEquals(dates.getText())) dates.setText(range);
            int left = lowerBound(data.points, end-width), right = lowerBound(data.points, end);
            boolean covered = covers(data);
            String label = !covered ? (failed ? "此时段读取失败" : "正在读取此时段…")
                    : a.getString(R.string.chart_measurements, right-left, a.unit());
            if (!label.contentEquals(count.getText())) count.setText(label);
            retry.setVisibility(failed ? View.VISIBLE : View.GONE);
            if (!force && left == from && right == to) return;
            from = left; to = right;
            selected.setVisibility(left == right ? View.GONE : View.VISIBLE);
            if (left == right) { readingId = 0; current = -1; chart.selectId(0); }
            else pick(current >= left && current < right ? current : right - 1);
        }

        void pick(int index) {
            if (index < from || index >= to) return;
            current = index;
            Reading r = data.points.get(index);
            chart.selectId(readingId = r.id);
            String text = Journal.DATE_TIME.format(r.measuredAt) + "\n" + a.value(r.mgDl) + " " + a.unit()
                    + "  ·  " + (r.manual ? "手动记录" : "血糖仪同步");
            if (!r.note.isEmpty()) text += "\n备注：" + r.note;
            if (!text.contentEquals(detail.getText())) detail.setText(text);
            previous.setEnabled(index > from);
            next.setEnabled(index + 1 < to);
        }
    }
}
