package com.hiawui.hisugarlink;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import com.hiawui.hisugarlink.data.GlucoseParser;
import com.hiawui.hisugarlink.data.MealNoteHints;
import com.hiawui.hisugarlink.data.Reading;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowAlertDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class MeterNoteEditorTest {
    private ActivityController<MainActivity> controller;
    private MainActivity activity;

    @Before public void setUp() throws Exception {
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        drainDatabase();
        byte[] packet = {2, 1, 0, (byte) 0xe9, 7, 1, 2, 6, 30, 0, 95, (byte) 0xb0, 0x11};
        assertTrue(activity.store.saveMeter(GlucoseParser.parse(packet, "TEST METER")));
    }

    @After public void tearDown() throws Exception {
        controller.pause().stop().destroy();
        assertTrue(activity.database.awaitTermination(10, TimeUnit.SECONDS));
    }

    private void drainDatabase() throws Exception {
        // Saving posts a UI callback that queues a reload. Drain both passes in order.
        for (int i = 0; i < 2; i++) {
            activity.database.submit(() -> {}).get(10, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    private static View find(View root, Predicate<View> match) {
        if (match.test(root)) return root;
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), match);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static TextView text(View root, String label) {
        return (TextView) find(root, v -> v instanceof TextView && label.contentEquals(((TextView) v).getText()));
    }

    private static EditText draft(AlertDialog dialog) {
        return (EditText) find(dialog.getWindow().getDecorView(), v -> v instanceof EditText);
    }

    private static AlertDialog openChild(AlertDialog details, int button) {
        shadowOf(Looper.getMainLooper()).idle();
        click(details, button);
        AlertDialog child = ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(details, child);
        assertTrue(child.isShowing());
        assertTrue("The original details must stay open behind the child", details.isShowing());
        return child;
    }

    private static String message(AlertDialog details) {
        assertTrue(details.isShowing());
        return ((TextView) details.findViewById(android.R.id.message)).getText().toString();
    }

    private ListView journal() {
        ListView list = (ListView) find(activity.getWindow().getDecorView(), v -> v instanceof ListView);
        assertNotNull(list);
        return list;
    }

    private static void click(AlertDialog dialog, int button) {
        assertTrue(dialog.getButton(button).performClick());
        shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void suggestedCardOpensDetailsAndEditorOnlyWritesOnSave() throws Exception {
        List<Reading> readings = activity.store.list();
        Reading original = readings.get(0);
        String hint = MealNoteHints.suggest(original.measuredAt, original.mgDl);
        assertFalse(hint.isEmpty());
        ListView list = (ListView) new Journal(activity).view(readings, true, false, false);
        View header = list.getAdapter().getView(0, null, list);
        TextView preview = text(header, "建议：" + hint);
        assertNotNull(preview);
        assertTrue(((View) preview.getParent()).performClick());
        AlertDialog details = ShadowAlertDialog.getLatestAlertDialog();
        String initialMessage = message(details);
        assertTrue(initialMessage.contains("建议：" + hint));
        assertEquals("编辑备注", details.getButton(AlertDialog.BUTTON_NEUTRAL).getText());
        AlertDialog editor = openChild(details, AlertDialog.BUTTON_NEUTRAL);
        EditText draft = draft(editor);
        assertEquals(hint, draft.getText().toString());
        for (String option : MealNoteHints.OPTIONS) {
            Button button = (Button) find(editor.getWindow().getDecorView(),
                v -> v instanceof Button && option.contentEquals(((Button) v).getText()));
            assertNotNull(button);
            assertTrue(button.performClick());
            assertEquals(option, draft.getText().toString());
        }
        click(editor, AlertDialog.BUTTON_NEUTRAL);
        assertTrue(editor.isShowing());
        assertEquals("", draft.getText().toString());
        draft.setText("不保存的草稿");
        click(editor, AlertDialog.BUTTON_NEGATIVE);
        drainDatabase();
        assertFalse(editor.isShowing());
        assertEquals(initialMessage, message(details));
        assertFalse(activity.store.list().get(0).noteReviewed);
        assertEquals("", activity.store.list().get(0).note);

        editor = openChild(details, AlertDialog.BUTTON_NEUTRAL);
        assertEquals(hint, draft(editor).getText().toString());
        draft(editor).setText("和家人一起吃过早餐");
        click(editor, AlertDialog.BUTTON_POSITIVE);
        drainDatabase();
        Reading saved = activity.store.list().get(0);
        assertTrue(saved.noteReviewed);
        assertEquals("和家人一起吃过早餐", saved.note);
        assertFalse(editor.isShowing());
        assertTrue(message(details).contains("备注：" + saved.note));
        assertFalse(message(details).contains("建议："));
        editor = openChild(details, AlertDialog.BUTTON_NEUTRAL);
        assertEquals(saved.note, draft(editor).getText().toString());
        click(editor, AlertDialog.BUTTON_NEUTRAL);
        click(editor, AlertDialog.BUTTON_POSITIVE);
        drainDatabase();
        Reading cleared = activity.store.list().get(0);
        assertTrue(cleared.noteReviewed);
        assertEquals("", cleared.note);
        assertFalse(editor.isShowing());
        assertTrue(message(details).contains("暂无备注"));
        assertFalse(message(details).contains(saved.note));
        editor = openChild(details, AlertDialog.BUTTON_NEUTRAL);
        assertEquals("", draft(editor).getText().toString());
        click(editor, AlertDialog.BUTTON_NEGATIVE);
        click(details, AlertDialog.BUTTON_POSITIVE);
        assertFalse(details.isShowing());

        list = (ListView) new Journal(activity).view(Arrays.asList(original, saved, cleared), true, false, false);
        View row = list.getAdapter().getView(1, null, list);
        TextView note = text(row, "建议：" + hint);
        assertNotNull(note);
        assertSame(row, list.getAdapter().getView(2, row, list));
        assertEquals("备注：" + saved.note, note.getText().toString());
        assertSame(row, list.getAdapter().getView(3, row, list));
        assertEquals(View.GONE, note.getVisibility());
        assertEquals("", note.getText().toString());
    }

    @Test public void reassignedReadingRemainsEditableAfterLeavingFilteredJournal() throws Exception {
        Reading original = activity.store.list().get(0);
        String newName = "第二位用户";
        long newOwner = activity.store.addPerson(newName, null, "未填写");
        activity.filter(original.personId);
        drainDatabase();
        ListView list = journal();
        int position = list.getHeaderViewsCount();
        assertEquals(original.id, ((Reading) list.getItemAtPosition(position)).id);
        list.performItemClick(list.getAdapter().getView(position, null, list), position, original.id);
        AlertDialog details = ShadowAlertDialog.getLatestAlertDialog();
        String initialMessage = message(details);
        assertTrue(initialMessage.contains("所属用户：" + original.personName));

        AlertDialog picker = openChild(details, AlertDialog.BUTTON_NEGATIVE);
        click(picker, AlertDialog.BUTTON_NEGATIVE);
        assertFalse(picker.isShowing());
        assertEquals(initialMessage, message(details));
        picker = openChild(details, AlertDialog.BUTTON_NEGATIVE);
        ListView owners = picker.getListView();
        int target = -1;
        for (int i = 0; i < owners.getCount(); i++) {
            if (newName.equals(owners.getItemAtPosition(i))) target = i;
        }
        assertTrue("new owner must be selectable", target >= 0);
        owners.performItemClick(owners.getAdapter().getView(target, null, owners), target,
                owners.getItemIdAtPosition(target));
        drainDatabase();
        assertFalse(picker.isShowing());
        assertEquals(newOwner, activity.store.list().get(0).personId);
        assertEquals(original.personId, activity.filterId);
        list = journal();
        assertEquals(0, list.getCount() - list.getHeaderViewsCount() - list.getFooterViewsCount());
        assertTrue(message(details).contains("所属用户：" + newName));

        picker = openChild(details, AlertDialog.BUTTON_NEGATIVE);
        assertEquals(target, picker.getListView().getCheckedItemPosition());
        click(picker, AlertDialog.BUTTON_NEGATIVE);
        AlertDialog editor = openChild(details, AlertDialog.BUTTON_NEUTRAL);
        draft(editor).setText("转移后的备注");
        click(editor, AlertDialog.BUTTON_POSITIVE);
        drainDatabase();
        assertFalse(editor.isShowing());
        assertTrue(message(details).contains("备注：转移后的备注"));
        assertTrue(message(details).contains("所属用户：" + newName));
        Reading saved = activity.store.list().get(0);
        assertEquals(newOwner, saved.personId);
        assertEquals("转移后的备注", saved.note);
        click(details, AlertDialog.BUTTON_POSITIVE);
        assertFalse(details.isShowing());
    }

    @Test public void manualDetailKeepsItsOriginalActionsAndNote() {
        activity.store.addManual(LocalDateTime.of(2025, 1, 3, 6, 30), 104, "手动备注");
        ListView list = (ListView) new Journal(activity).view(activity.store.list(), true, false, false);
        View row = list.getAdapter().getView(1, null, list);
        list.performItemClick(row, 1, list.getAdapter().getItemId(1));
        AlertDialog details = ShadowAlertDialog.getLatestAlertDialog();
        String message = ((TextView) details.findViewById(android.R.id.message)).getText().toString();
        assertTrue(message.contains("手动备注"));
        assertFalse(message.contains("建议："));
        assertEquals("删除记录", details.getButton(AlertDialog.BUTTON_NEUTRAL).getText());
        assertEquals("更改用户", details.getButton(AlertDialog.BUTTON_NEGATIVE).getText());
        click(details, AlertDialog.BUTTON_POSITIVE);
    }
}
