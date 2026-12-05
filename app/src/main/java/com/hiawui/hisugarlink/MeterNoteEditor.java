package com.hiawui.hisugarlink;

import static com.hiawui.hisugarlink.Views.*;

import android.app.AlertDialog;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.hiawui.hisugarlink.data.MealNoteHints;
import com.hiawui.hisugarlink.data.Reading;
import java.util.function.Consumer;

final class MeterNoteEditor {
    private final MainActivity activity;
    private final Views ui;

    MeterNoteEditor(MainActivity activity) { this.activity = activity; ui = activity.ui; }

    static String unconfirmedSuggestion(Reading r) {
        if (r.manual || r.noteReviewed || !TextUtils.isEmpty(r.note)) return "";
        return MealNoteHints.suggest(r.measuredAt, r.mgDl);
    }

    void show(Reading r, Consumer<Reading> onSaved) {
        LinearLayout fields = ui.column();
        ui.pad(fields, 24, 12);
        fields.setFocusableInTouchMode(true);
        String suggestion = unconfirmedSuggestion(r);
        String explanation = "建议仅根据测量时间和血糖值估计，请以实际进餐或就寝情况为准。";
        if (!suggestion.isEmpty()) explanation += "\n本次建议：" + suggestion + "（尚未保存）";
        fields.addView(ui.text(explanation, 15, MUTED, false));
        ui.gap(fields, 12);
        TextView label = ui.text("备注内容", 16, INK, true);
        fields.addView(label);
        EditText draft = new EditText(activity);
        draft.setId(View.generateViewId());
        label.setLabelFor(draft.getId());
        draft.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        draft.setGravity(Gravity.TOP | Gravity.START);
        draft.setMinLines(2);
        draft.setMaxLines(5);
        draft.setHint("可输入自定义备注，或留空");
        // Load the full original text, including legacy notes exceeding the current save limit.
        draft.setText(TextUtils.isEmpty(r.note) ? suggestion : r.note);
        draft.setSelection(draft.length());
        fields.addView(draft);
        ui.gap(fields, 10);
        fields.addView(ui.text("快捷填写（替换当前文字）", 15, INK, true));
        for (int i = 0; i < MealNoteHints.OPTIONS.size(); i += 2) {
            ui.gap(fields, 6);
            LinearLayout row = ui.row();
            for (int j = i; j < Math.min(i + 2, MealNoteHints.OPTIONS.size()); j++) {
                String option = MealNoteHints.OPTIONS.get(j);
                if (j != i) ui.gap(row, 8);
                ui.stretch(row, ui.button(option, MINT, GREEN, v -> {
                    draft.setText(option);
                    draft.setSelection(draft.length());
                }));
            }
            fields.addView(row);
        }
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(fields);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("编辑备注").setView(scroll)
            .setNeutralButton("清空", null).setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        dialog.setOnShowListener(shown -> {
            Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            Button clear = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
            Button cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            clear.setOnClickListener(v -> draft.setText(""));
            save.setOnClickListener(v -> {
                String note = draft.getText().toString().trim();
                if (note.length() > 500) {
                    draft.setError("备注不能超过 500 个字符，请缩短后再保存");
                    draft.requestFocus();
                    return;
                }
                dialog.setCancelable(false);
                save.setEnabled(false);
                clear.setEnabled(false);
                cancel.setEnabled(false);
                setEnabled(fields, false);
                activity.saveMeterNote(r.id, note, updated -> {
                    onSaved.accept(updated);
                    dialog.dismiss();
                }, () -> {
                    setEnabled(fields, true);
                    save.setEnabled(true);
                    clear.setEnabled(true);
                    cancel.setEnabled(true);
                    dialog.setCancelable(true);
                    activity.toast("未能保存备注，请重试");
                });
            });
        });
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        dialog.show();
    }

    private static void setEnabled(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) setEnabled(group.getChildAt(i), enabled);
        }
    }
}
