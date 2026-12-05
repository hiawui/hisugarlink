package com.hiawui.hisugarlink;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.accessibility.AccessibilityNodeInfo;

import com.hiawui.hisugarlink.data.Reading;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.RandomAccess;
import java.util.function.LongConsumer;

/** Local meter time on a linear axis; the visible interval is always [end - span, end). */
@android.annotation.SuppressLint("ViewConstructor")
final class GlucoseChart extends View {
    interface PanListener { void moved(long end, boolean finished); }

    private static final int GRID = 0xffcedbd3;
    private static final long DAY = 86400L;
    private static final DateTimeFormatter MINUTES = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter SECONDS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);
    private enum Gesture { INACTIVE, POSSIBLE_TAP, HORIZONTAL }
    private final MainActivity activity;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF plot = new RectF();
    private final LongConsumer onSelectId;
    private final PanListener listener;
    private final float density, fontSize, pad, line;
    private final int touchSlop;
    private final String unit;
    private final long span, minEnd, maxEnd;
    private List<Reading> rows;
    private long end, selectedId = -1;
    private int first, limit; // Binary-searched bounds; scale depends only on visible rows.
    private boolean scaleDirty = true;
    private double low, high;
    private Gesture gesture = Gesture.INACTIVE;
    private float downX, downY, downWidth;
    private long downEnd;
    private boolean moved;

    GlucoseChart(MainActivity a, List<Reading> buffer, int days, long end, long minEnd, long maxEnd,
                 LongConsumer onSelectId, PanListener listener) {
        super(a);
        activity = a;
        this.onSelectId = onSelectId;
        this.listener = listener;
        span = days * DAY;
        this.minEnd = minEnd;
        this.maxEnd = maxEnd;
        this.end = clamp(end);
        unit = a.unit();
        density = getResources().getDisplayMetrics().density;
        fontSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12, getResources().getDisplayMetrics());
        pen.setTextSize(fontSize);
        pad = 8 * density;
        line = pen.descent() - pen.ascent() + 2 * density;
        touchSlop = ViewConfiguration.get(a).getScaledTouchSlop();
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription("血糖曲线");
        setBuffer(buffer);
    }

    /** Supply a chronological snapshot, without changing the viewport, active gesture, or selection. */
    void setBuffer(List<Reading> rows) {
        this.rows = rows instanceof RandomAccess ? rows : new ArrayList<>(rows);
        updateBounds();
        invalidate();
    }

    void selectId(long id) {
        if (selectedId == id) return;
        selectedId = id;
        invalidate();
    }

    private static long second(Reading r) { return r.measuredAt.toEpochSecond(ZoneOffset.UTC); }

    private int lowerBound(long time) {
        int lo = 0, hi = rows.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (second(rows.get(mid)) < time) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private void updateBounds() {
        first = lowerBound(end - span);
        limit = lowerBound(end);
        scaleDirty = true;
    }

    private void updateScale() {
        if (!scaleDirty || first == limit) return;
        low = high = rows.get(first).mgDl;
        for (int i = first + 1; i < limit; i++) {
            double v = rows.get(i).mgDl;
            low = Math.min(low, v);
            high = Math.max(high, v);
        }
        // Avoid magnifying changes below the displayed precision.
        double step = unit.equals("mg/dL") ? 1 : Reading.MG_DL_PER_MMOL_L / 10;
        if (high - low < 2 * step) {
            double center = low + (high - low) / 2;
            low = Math.max(0, center - step);
            high = center + step;
        }
        scaleDirty = false;
    }

    private String label(double raw) {
        double display = unit.equals("mg/dL") ? raw : raw / Reading.MG_DL_PER_MMOL_L;
        return Math.abs(display) >= 1e6 ? String.format(Locale.ROOT, "%.2e", display) : activity.value(raw);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        setMeasuredDimension(resolveSize(Math.round(320 * density), widthSpec),
                resolveSize(Math.round(172 * density + 4 * fontSize), heightSpec));
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // Fixed gutter: entering an empty window or changing y labels must not shift the time scale.
        float gutter = Math.min(pen.measureText("000.0") + 2 * pad, w / 3f);
        plot.set(gutter, pad + line * 1.55f, w - pad, h - pad - 2 * line);
    }

    private float px(Reading r) {
        double offset = second(r) - (end - span) + r.measuredAt.getNano() / 1e9;
        return plot.left + (float) (plot.width() * offset / span);
    }

    private float py(Reading r) {
        double range = high - low;
        double fraction = low == high ? .5 : Double.isFinite(range) ? (r.mgDl - low) / range
                : (r.mgDl / 2 - low / 2) / (high / 2 - low / 2);
        return plot.bottom - (float) (plot.height() * fraction);
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (plot.isEmpty()) return;
        updateScale();
        pen.setTextAlign(Paint.Align.LEFT);
        pen.setColor(Views.MUTED);
        c.drawText(unit, pad, pad - pen.ascent(), pen);
        pen.setTextAlign(Paint.Align.RIGHT);
        pen.setStrokeWidth(density);
        if (first < limit) {
            if (low == high) yTick(c, plot.centerY(), low);
            else {
                yTick(c, plot.bottom, low);
                yTick(c, plot.centerY(), low / 2 + high / 2);
                yTick(c, plot.top, high);
            }
        }
        pen.setColor(Views.MUTED);
        c.drawLine(plot.left, plot.bottom, plot.right, plot.bottom, pen);
        tick(c, plot.left, false, end - span);
        tick(c, plot.right, true, end);
        if (first == limit) {
            pen.setTextAlign(Paint.Align.CENTER);
            c.drawText("暂无血糖记录", plot.centerX(), plot.centerY(), pen);
            return;
        }
        pen.setColor(Views.GREEN);
        pen.setStrokeWidth(1.5f * density);
        float prevX = 0, prevY = 0;
        Reading selected = null;
        for (int i = first; i < limit; i++) {
            Reading r = rows.get(i);
            float cx = px(r), cy = py(r);
            if (i > first) c.drawLine(prevX, prevY, cx, cy, pen);
            c.drawCircle(cx, cy, 3 * density, pen);
            prevX = cx;
            prevY = cy;
            if (r.id == selectedId) selected = r;
        }
        if (selected != null) {
            float cx = px(selected), cy = py(selected);
            c.drawCircle(cx, cy, 7 * density, pen);
            pen.setColor(Views.WHITE);
            c.drawCircle(cx, cy, 5 * density, pen);
            pen.setColor(Views.GREEN);
            c.drawCircle(cx, cy, 3 * density, pen);
        }
    }

    private void yTick(Canvas c, float h, double value) {
        pen.setColor(GRID);
        c.drawLine(plot.left, h, plot.right, h, pen);
        pen.setColor(Views.MUTED);
        String text = label(value);
        fit(text, plot.left - pad);
        c.drawText(text, plot.left - pad, h - (pen.ascent() + pen.descent()) / 2, pen);
        pen.setTextScaleX(1);
    }

    private void fit(String text, float available) {
        pen.setTextScaleX(Math.min(1f, Math.max(1f, available) / Math.max(1f, pen.measureText(text))));
    }

    private void tick(Canvas c, float cx, boolean right, long time) {
        LocalDateTime at = LocalDateTime.ofEpochSecond(time, 0, ZoneOffset.UTC);
        boolean midnightEnd = right && at.toLocalTime().equals(LocalTime.MIDNIGHT);
        String date = midnightEnd ? at.toLocalDate().minusDays(1).toString() : at.toLocalDate().toString();
        String clock = midnightEnd ? "24:00" : (at.getSecond() == 0 ? MINUTES : SECONDS).format(at);
        c.drawLine(cx, plot.bottom, cx, plot.bottom + 3 * density, pen);
        pen.setTextAlign(right ? Paint.Align.RIGHT : Paint.Align.LEFT);
        float available = (plot.width() - pad) / 2;
        fit(date, available);
        c.drawText(date, cx, plot.bottom + line, pen);
        pen.setTextScaleX(1);
        fit(clock, available);
        c.drawText(clock, cx, plot.bottom + 2 * line, pen);
        pen.setTextScaleX(1);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        float tx = event.getX(), ty = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = tx;
                downY = ty;
                downEnd = end;
                downWidth = plot.width();
                moved = false;
                gesture = Gesture.POSSIBLE_TAP;
                disallowIntercept(true); // Classify first, then release vertical drags to the ScrollView.
                break;
            case MotionEvent.ACTION_MOVE:
                classify(tx, ty);
                if (gesture == Gesture.HORIZONTAL) dragTo(tx);
                break;
            case MotionEvent.ACTION_UP:
                if (gesture == Gesture.POSSIBLE_TAP) {
                    classify(tx, ty); // DOWN→UP with no intermediate sample must not turn a drag into a tap.
                    if (gesture == Gesture.HORIZONTAL) dragTo(tx);
                }
                boolean tap = gesture == Gesture.POSSIBLE_TAP;
                finishGesture();
                if (tap && first < limit && !plot.isEmpty()) {
                    updateScale();
                    int nearest = first;
                    double best = Double.POSITIVE_INFINITY;
                    for (int i = first; i < limit; i++) {
                        Reading r = rows.get(i);
                        double dx = px(r) - tx, dy = py(r) - ty;
                        double d = dx * dx + dy * dy;
                        if (d < best) { nearest = i; best = d; }
                    }
                    performClick();
                    pick(nearest);
                }
                break;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_POINTER_UP:
                finishGesture();
                break;
            default:
                break;
        }
        return true;
    }

    private void classify(float x, float y) {
        float dx = x - downX, dy = y - downY;
        if (gesture != Gesture.POSSIBLE_TAP || Math.hypot(dx, dy) <= touchSlop) return;
        if (Math.abs(dx) > Math.abs(dy)) gesture = Gesture.HORIZONTAL;
        else finishGesture();
    }

    private long clamp(long t) { return Math.max(minEnd, Math.min(maxEnd, t)); }

    private void dragTo(float x) {
        if (downWidth <= 0) return;
        long next = clamp(downEnd - Math.round(((double) x - downX) / downWidth * span));
        if (next == end) return;
        moved = true;
        moveTo(next, false);
    }

    private void moveTo(long next, boolean finished) {
        end = next;
        updateBounds();
        invalidate();
        if (listener != null) listener.moved(end, finished);
    }

    private void finishGesture() {
        boolean commit = gesture == Gesture.HORIZONTAL && moved;
        gesture = Gesture.INACTIVE;
        moved = false;
        disallowIntercept(false);
        if (commit && listener != null) listener.moved(end, true);
    }

    private void disallowIntercept(boolean disallow) {
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(disallow);
    }

    private void pick(int index) {
        long id = rows.get(index).id;
        selectId(id);
        if (onSelectId != null) onSelectId.accept(id);
    }

    private boolean nudge(int direction) {
        long next = clamp(end + direction * DAY);
        if (next == end || gesture != Gesture.INACTIVE) return false;
        moveTo(next, true);
        return true;
    }

    private boolean selectNextPoint() {
        if (first == limit || gesture != Gesture.INACTIVE) return false;
        for (int i = first; i < limit; i++) {
            if (rows.get(i).id == selectedId && i + 1 < limit) { pick(i + 1); return true; }
        }
        pick(first);
        return true;
    }

    @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setScrollable(minEnd < maxEnd);
        if (end > minEnd) info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, "向前查看一天"));
        if (end < maxEnd) info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, "向后查看一天"));
        if (first < limit) info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                AccessibilityNodeInfo.ACTION_SELECT, "选择下一条测量"));
    }

    @Override public boolean performAccessibilityAction(int action, Bundle args) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) return nudge(-1);
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) return nudge(1);
        if (action == AccessibilityNodeInfo.ACTION_SELECT) return selectNextPoint();
        return super.performAccessibilityAction(action, args);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT && nudge(-1)) return true;
        if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && nudge(1)) return true;
        if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) && selectNextPoint()) return true;
        return super.onKeyDown(keyCode, event);
    }

    @Override public boolean performClick() { super.performClick(); return true; }
}
