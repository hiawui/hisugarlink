package com.hiawui.hisugarlink.data;

import org.junit.Test;

import java.time.LocalDate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public final class PersonTest {
    @Test public void countsOnlyCompletedYears() {
        LocalDate birthday = LocalDate.of(2000, 5, 5);
        Person person = new Person(1, "本人", birthday, "未填写", true);
        assertNull(person.ageOn(birthday.minusDays(1)));
        assertEquals(Integer.valueOf(0), person.ageOn(birthday));
        assertEquals(Integer.valueOf(19), person.ageOn(LocalDate.of(2020, 5, 4)));
        assertEquals(Integer.valueOf(20), person.ageOn(LocalDate.of(2020, 5, 5)));
        assertEquals(Integer.valueOf(20), person.ageOn(LocalDate.of(2020, 5, 6)));
    }

    @Test public void leapDayBirthdayAdvancesOnMarchFirstExceptInLeapYears() {
        Person person = new Person(1, "本人", LocalDate.of(2020, 2, 29), "未填写", true);
        assertEquals(Integer.valueOf(0), person.ageOn(LocalDate.of(2021, 2, 28)));
        assertEquals(Integer.valueOf(1), person.ageOn(LocalDate.of(2021, 3, 1)));
        assertEquals(Integer.valueOf(3), person.ageOn(LocalDate.of(2024, 2, 28)));
        assertEquals(Integer.valueOf(4), person.ageOn(LocalDate.of(2024, 2, 29)));
    }
}
