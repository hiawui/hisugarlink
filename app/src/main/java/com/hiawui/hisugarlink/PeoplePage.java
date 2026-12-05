package com.hiawui.hisugarlink;

import static com.hiawui.hisugarlink.Views.*;

import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.DialogInterface;
import android.text.InputFilter;
import android.text.InputType;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import com.hiawui.hisugarlink.data.Person;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

/** Manage the people whose readings are kept on this phone. */
final class PeoplePage {
    private static final String[] SEX_OPTIONS = {"未填写", "男", "女", "其他"};
    private static final int DELETE_COLOR = 0xff903e36;
    private final MainActivity activity;
    private final Views ui;

    PeoplePage(MainActivity activity) {
        this.activity = activity;
        ui = activity.ui;
    }

    View view() {
        List<Person> people = activity.people();
        ScrollView scroll = new ScrollView(activity);
        LinearLayout body = ui.column();
        ui.pad(body, 18, 6);
        scroll.addView(body);
        body.addView(ui.text("用户管理", 30, INK, true));
        ui.gap(body, 6);
        body.addView(ui.text("新记录默认归入默认用户。切换默认用户不会移动已有记录。", 15, MUTED, false));
        ui.gap(body, 14);
        if (people.isEmpty()) {
            body.addView(ui.text("暂未读取到用户资料。", 15, MUTED, false));
            body.addView(ui.button("重新读取", MINT, GREEN, v -> activity.reload()));
            return scroll;
        }
        body.addView(ui.button("新增用户", GREEN, WHITE, v -> edit(null)));
        ui.gap(body, 18);
        LocalDate today = LocalDate.now();
        for (Person person : people) {
            LinearLayout card = ui.column();
            ui.pad(card, 16, 14);
            card.setBackground(ui.shape(WHITE, 16));
            LinearLayout header = ui.row();
            ui.stretch(header, ui.text(person.name, 20, INK, true));
            if (person.isDefault) {
                ui.gap(header, 6);
                TextView badge = ui.text("默认用户", 13, GREEN, true);
                ui.pad(badge, 8, 4);
                badge.setBackground(ui.shape(MINT, 8));
                header.addView(badge);
            }
            card.addView(header);
            ui.gap(card, 6);
            Integer years = person.ageOn(today);
            String age = years != null ? years + " 岁" : person.birthDate == null ? "出生日期未填写" : "请核对系统日期";
            String sex = person.sex == null || person.sex.equals(SEX_OPTIONS[0]) ? "性别未填写" : person.sex;
            card.addView(ui.text(age + "  ·  " + sex, 15, MUTED, false));
            ui.gap(card, 10);
            LinearLayout actions = ui.row();
            Button edit = ui.button("编辑", MINT, GREEN, v -> edit(person));
            edit.setContentDescription("编辑用户：" + person.name);
            ui.stretch(actions, edit);
            if (!person.isDefault) {
                ui.gap(actions, 6);
                Button makeDefault = ui.button("设为默认", MINT, GREEN, v -> confirmDefault(person));
                makeDefault.setContentDescription("设为默认用户：" + person.name);
                ui.stretch(actions, makeDefault);
            }
            card.addView(actions);
            if (!person.isDefault) {
                Button delete = ui.button("删除用户", WHITE, DELETE_COLOR, v -> confirmDelete(person));
                delete.setContentDescription("删除用户：" + person.name);
                card.addView(delete);
            }
            body.addView(card);
            ui.gap(body, 10);
        }
        return scroll;
    }

    private void edit(Person person) {
        ScrollView scroll = new ScrollView(activity);
        LinearLayout form = ui.column();
        ui.pad(form, 22, 12);
        scroll.addView(form);
        EditText name = new EditText(activity);
        name.setSingleLine(true);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PERSON_NAME);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(50)});
        name.setHint("输入姓名或昵称");
        if (person != null) name.setText(person.name);
        field(form, "名称（必填）", name);
        final LocalDate[] birthday = { person == null ? null : person.birthDate };
        Button birthField = ui.button(dateLabel(birthday[0]), MINT, GREEN, null);
        birthField.setOnClickListener(v -> {
            LocalDate today = LocalDate.now();
            LocalDate initial = birthday[0] == null || birthday[0].isAfter(today) ? today : birthday[0];
            DatePickerDialog picker = new DatePickerDialog(activity, (widget, year, month, day) -> {
                birthday[0] = LocalDate.of(year, month + 1, day);
                birthField.setText(dateLabel(birthday[0]));
            }, initial.getYear(), initial.getMonthValue() - 1, initial.getDayOfMonth());
            picker.getDatePicker().setMinDate(today.minusYears(151).atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
            picker.getDatePicker().setMaxDate(System.currentTimeMillis());
            if (birthday[0] != null) picker.setButton(DialogInterface.BUTTON_NEUTRAL, "清除日期", (d, which) -> {
                birthday[0] = null;
                birthField.setText(dateLabel(null));
            });
            picker.show();
        });
        field(form, "出生年月日（选填）", birthField);
        Spinner sex = new Spinner(activity);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, SEX_OPTIONS);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sex.setAdapter(adapter);
        sex.setMinimumHeight(ui.dp(48));
        if (person != null) sex.setSelection(Math.max(0, Arrays.asList(SEX_OPTIONS).indexOf(person.sex)));
        field(form, "性别（选填）", sex);

        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(person == null ? "新增用户" : "编辑用户")
            .setView(scroll).setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        dialog.show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            String text = name.getText().toString().trim();
            if (text.isEmpty()) {
                name.setError("请输入名称");
                name.requestFocus();
                return;
            }
            LocalDate date = birthday[0];
            if (date != null && date.isAfter(LocalDate.now())) {
                activity.toast("出生日期不能晚于今天");
                return;
            }
            String selectedSex = (String) sex.getSelectedItem();
            runWrite(dialog, () -> {
                if (person == null) activity.store.addPerson(text, date, selectedSex);
                else activity.store.updatePerson(person.id, text, date, selectedSex);
            }, "已保存用户资料");
        });
    }

    private static String dateLabel(LocalDate date) {
        return date == null ? "选择出生日期" : date.getYear() + "年" + date.getMonthValue() + "月" + date.getDayOfMonth() + "日";
    }

    private void field(LinearLayout form, String caption, View input) {
        input.setId(View.generateViewId());
        TextView label = ui.text(caption, 15, INK, true);
        label.setLabelFor(input.getId());
        form.addView(label);
        form.addView(input, MATCH, WRAP);
        ui.gap(form, 8);
    }

    private void confirmDefault(Person person) {
        confirm("设为默认用户？", "新记录将默认归入「" + person.name + "」。已有记录的归属不变。", "设为默认",
            () -> activity.store.setDefaultPerson(person.id), "已切换默认用户");
    }

    private void confirmDelete(Person person) {
        Person target = null;
        for (Person other : activity.people()) if (other.isDefault) { target = other; break; }
        if (target == null || target.id == person.id) {
            activity.toast("无法删除默认用户，请先将其他用户设为默认");
            return;
        }
        confirm("删除用户「" + person.name + "」？", "该用户的所有已有血糖记录将转给默认用户「" + target.name
            + "」。记录不会删除，但用户资料将被删除，此操作无法撤销。", "确认删除",
            () -> activity.store.deletePerson(person.id), "已删除用户，原有记录已转给默认用户");
    }

    private void confirm(String title, String message, String action, Runnable work, String success) {
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(title).setMessage(message)
            .setNegativeButton("取消", null).setPositiveButton(action, null).create();
        dialog.show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> runWrite(dialog, work, success));
    }

    /** Serialize writes with sync/import operations. Keep form input on failure. */
    private void runWrite(AlertDialog dialog, Runnable work, String success) {
        setSaving(dialog, true);
        activity.database.execute(() -> {
            boolean saved;
            try { work.run(); saved = true; }
            catch (RuntimeException ex) { saved = false; }
            final boolean ok = saved;
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (ok) {
                    dialog.dismiss();
                    activity.reload();
                    activity.toast(success);
                } else {
                    setSaving(dialog, false);
                    activity.toast("未能更改用户资料，请检查输入和手机可用空间后重试");
                }
            });
        });
    }

    private void setSaving(AlertDialog dialog, boolean saving) {
        dialog.setCancelable(!saving);
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setEnabled(!saving);
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setEnabled(!saving);
    }
}
