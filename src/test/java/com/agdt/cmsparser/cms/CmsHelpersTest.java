package com.agdt.cmsparser.cms;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CmsHelpersTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 18);

    @Test
    void singleDate() {
        DateLabelParser.DateRange r = DateLabelParser.parse("2012", "23 сентября", TODAY);
        assertEquals(LocalDate.of(2012, 9, 23), r.start());
        assertNull(r.end());
        assertFalse(r.approximate());
        assertEquals("2012-09-23T12:00:00.000Z", DateLabelParser.toCmsDate(r.start()), "формат как в CMS");
    }

    @Test
    void periodAndRounds() {
        DateLabelParser.DateRange period = DateLabelParser.parse("2012", "с 30 июня по 30 сентября", TODAY);
        assertEquals(LocalDate.of(2012, 6, 30), period.start());
        assertEquals(LocalDate.of(2012, 9, 30), period.end());

        DateLabelParser.DateRange rounds = DateLabelParser.parse("2000", "первый тур 15 октября второй тур 29 октября", TODAY);
        assertEquals(LocalDate.of(2000, 10, 15), rounds.start());
        assertEquals(LocalDate.of(2000, 10, 29), rounds.end());

        DateLabelParser.DateRange range = DateLabelParser.parse("2024", "1-10 апреля", TODAY);
        assertEquals(LocalDate.of(2024, 4, 1), range.start());
        assertEquals(LocalDate.of(2024, 4, 10), range.end());

        DateLabelParser.DateRange notLater = DateLabelParser.parse("2030", "не позднее 20 января", TODAY);
        assertEquals(LocalDate.of(2030, 1, 20), notLater.start());
        assertNull(notLater.end());
    }

    @Test
    void monthsOnlyAndUnparsable() {
        DateLabelParser.DateRange months = DateLabelParser.parse("1996", "С декабря 1996 г. по январь 1997 г.", TODAY);
        assertEquals(LocalDate.of(1996, 12, 1), months.start());
        assertEquals(LocalDate.of(1997, 1, 31), months.end());
        assertTrue(months.approximate());

        DateLabelParser.DateRange none = DateLabelParser.parse("1995", "", TODAY);
        assertEquals(TODAY, none.start(), "если даты нет — сегодняшняя");
        assertTrue(none.approximate());
    }

    @Test
    void slugMatchesExistingCmsPage() {
        assertEquals("vybory-deputatov-palaty-predstavitelej-natsionalnogo-sobraniya-respubliki-belarus-pyatogo-sozyva",
                Slugify.slugify("Выборы депутатов Палаты представителей Национального собрания Республики Беларусь пятого созыва"));
    }

    @Test
    void capsNormalization() {
        assertEquals("Сообщение Центральной комиссии об итогах выборов депутатов Палаты представителей "
                        + "Национального собрания Республики Беларусь пятого созыва",
                TextNormalizer.normalizeCaps("СООБЩЕНИЕ ЦЕНТРАЛЬНОЙ КОМИССИИ ОБ ИТОГАХ ВЫБОРОВ ДЕПУТАТОВ ПАЛАТЫ "
                        + "ПРЕДСТАВИТЕЛЕЙ НАЦИОНАЛЬНОГО СОБРАНИЯ РЕСПУБЛИКИ БЕЛАРУСЬ ПЯТОГО СОЗЫВА"));
        assertEquals("Сведения о составе участковых избирательных комиссий",
                TextNormalizer.normalizeCaps("СВЕДЕНИЯ о составе участковых избирательных комиссий"));
        assertEquals("Календарный план организационных мероприятий",
                TextNormalizer.normalizeCaps("Календарный ПЛАН организационных мероприятий"));
        assertEquals("Заявление ОБСЕ/БДИПЧ", TextNormalizer.normalizeCaps("Заявление ОБСЕ/БДИПЧ"));
        assertEquals("Анкета APPLICATION FORM", TextNormalizer.normalizeCaps("Анкета APPLICATION FORM"));
        assertEquals("Сообщения", TextNormalizer.normalizeCaps("  Сообщения "));
    }

    @Test
    void tabMappingNormalizesOldNames() {
        TabMapping m = TabMapping.defaults();
        assertEquals(new TabMapping.Tab("resolutions", "Постановления"), m.resolve("Постановления.Пособия"));
        assertEquals(new TabMapping.Tab("election-commissions", "Избирательные комиссии"), m.resolve("Избирательные комиссии. Участки"));
        assertEquals("nomination-and-registration-of-candidates", m.resolve("Выдвижение, регистрация кандидатов").anchor());
        assertEquals(new TabMapping.Tab("novyj-razdel", "Новый раздел"), m.resolve("Новый раздел"), "неизвестная вкладка");
    }
}
