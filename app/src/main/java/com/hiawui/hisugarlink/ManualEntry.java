package com.hiawui.hisugarlink;

import static com.hiawui.hisugarlink.Views.*;

import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.TimePickerDialog;
import android.text.InputFilter;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import com.hiawui.hisugarlink.data.Person;
import com.hiawui.hisugarlink.data.Reading;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;

final class ManualEntry {
    private final MainActivity activity;
    private final Views ui;
    private LocalDateTime measured = LocalDateTime.now().withSecond(0).withNano(0);
    private long personId;

    ManualEntry(MainActivity activity) { this.activity = activity; ui = activity.ui; }

    void show() {
        String unit = activity.unit();
        LinearLayout fields = ui.column();
        ui.pad(fields, 24, 12);
        Person initial = activity.people().stream().filter(p -> p.isDefault).findFirst().orElse(null);
        if (initial == null) { activity.toast("请先读取用户档案"); return; }
        personId = initial.id;
        fields.addView(ui.text("所属用户", 15, INK, true));
        Button owner = ui.button(activity.getString(R.string.default_person_option, initial.name), MINT, GREEN, null);
        owner.setOnClickListener(v -> PersonPicker.show(activity, "选择所属用户", personId, false, id -> {
            for (Person p : activity.people()) if (p.id == id) {
                personId = id;
                owner.setText(p.isDefault ? activity.getString(R.string.default_person_option, p.name)
                    : activity.getString(R.string.picker_option, p.name));
            }
        }));
        fields.addView(owner);
        ui.gap(fields, 10);
        fields.addView(ui.text("血糖值（" + unit + "）", 15, INK, true));
        EditText glucose = new EditText(activity);
        glucose.setSingleLine();
        glucose.setHint("输入仪表读数");
        glucose.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        fields.addView(glucose);
        ui.gap(fields, 10);
        fields.addView(ui.text("测量时间", 15, INK, true));
        LinearLayout dates = ui.row();
        Button day = ui.button(measured.toLocalDate().toString(), MINT, GREEN, null);
        Button time = ui.button(measured.toLocalTime().toString(), MINT, GREEN, null);
        day.setOnClickListener(v -> {
            DatePickerDialog picker = new DatePickerDialog(activity, (widget,y,m,d) -> {
                measured = LocalDateTime.of(LocalDate.of(y,m+1,d), measured.toLocalTime());
                day.setText(measured.toLocalDate().toString());
            }, measured.getYear(), measured.getMonthValue()-1, measured.getDayOfMonth());
            picker.getDatePicker().setMaxDate(System.currentTimeMillis());
            picker.show();
        });
        time.setOnClickListener(v -> new TimePickerDialog(activity, (widget,h,m) -> {
            measured = LocalDateTime.of(measured.toLocalDate(), LocalTime.of(h,m));
            time.setText(measured.toLocalTime().toString());
        }, measured.getHour(), measured.getMinute(), true).show());
        ui.stretch(dates, day);
        ui.gap(dates, 6);
        dates.addView(time);
        fields.addView(dates);
        ui.gap(fields, 12);
        fields.addView(ui.text("备注（选填）", 15, INK, true));
        EditText note = new EditText(activity);
        note.setHint("如：早餐前");
        note.setMaxLines(3);
        note.setFilters(new InputFilter[]{new InputFilter.LengthFilter(500)});
        fields.addView(note);
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(fields);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("手动记录").setView(scroll)
            .setPositiveButton("保存", null).setNegativeButton("取消", null).create();
        dialog.setOnShowListener(shown -> {
            Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setOnClickListener(v -> {
                double number;
                try { number = Double.parseDouble(glucose.getText().toString().trim().replace(',', '.')); }
                catch (NumberFormatException e) { number = Double.NaN; }
                double mgDl = unit.equals("mg/dL") ? number : number * Reading.MG_DL_PER_MMOL_L;
                if (!Double.isFinite(mgDl) || mgDl <= 0) {
                    glucose.setError("请输入大于零的血糖值");
                    return;
                }
                if (measured.isAfter(LocalDateTime.now())) { activity.toast("测量时间不能晚于当前时间"); return; }
                save.setEnabled(false);
                activity.saveManual(measured, mgDl, note.getText().toString().trim(), personId, dialog::dismiss, () -> {
                    save.setEnabled(true);
                    activity.toast("未能保存到手机，请检查可用空间后重试");
                });
            });
        });
        dialog.show();
    }
}
