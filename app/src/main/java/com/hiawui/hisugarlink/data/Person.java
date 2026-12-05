package com.hiawui.hisugarlink.data;

import java.time.LocalDate;
import java.time.Period;

/** A local profile. Birth date is null and sex is “未填写” when not specified. */
public final class Person {
    public final long id;
    public final String name;
    public final LocalDate birthDate;
    public final String sex;
    public final boolean isDefault;

    Person(long id, String name, LocalDate birthDate, String sex, boolean isDefault) {
        this.id = id;
        this.name = name;
        this.birthDate = birthDate;
        this.sex = sex;
        this.isDefault = isDefault;
    }

    /** Completed years; a leap-day birthday advances on March 1 in a non-leap year. */
    public Integer ageOn(LocalDate today) {
        if (birthDate == null || today.isBefore(birthDate)) return null;
        return Period.between(birthDate, today).getYears();
    }
}
