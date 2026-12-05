package com.hiawui.hisugarlink;

import android.app.AlertDialog;
import com.hiawui.hisugarlink.data.Person;
import java.time.LocalDate;
import java.util.List;
import java.util.function.LongConsumer;

/** Uses database ids, never names or positions, for persisted ownership. */
final class PersonPicker {
    private PersonPicker() {}

    static void show(MainActivity a, String title, long selected, boolean allowAll, LongConsumer onSelect) {
        List<Person> people = a.people();
        int start = allowAll ? 1 : 0;
        String[] labels = new String[people.size() + start];
        if (allowAll) labels[0] = "全部用户";
        int checked = selected == 0 && allowAll ? 0 : -1;
        LocalDate today = LocalDate.now();
        for (int i = 0; i < people.size(); i++) {
            Person p = people.get(i);
            String label = p.name;
            if (people.stream().anyMatch(other -> other.id != p.id && other.name.equals(p.name))) label += "（编号 " + p.id + "）";
            Integer age = p.ageOn(today);
            if (age != null) label += " · " + age + " 岁";
            if (!p.sex.equals("未填写")) label += " · " + p.sex;
            if (p.isDefault) label += " · 默认";
            labels[i + start] = label;
            if (selected == p.id) checked = i + start;
        }
        new AlertDialog.Builder(a).setTitle(title).setSingleChoiceItems(labels, checked, (dialog, pos) -> {
            dialog.dismiss();
            onSelect.accept(allowAll && pos == 0 ? 0 : people.get(pos - start).id);
        }).setNegativeButton("取消", null).show();
    }
}
