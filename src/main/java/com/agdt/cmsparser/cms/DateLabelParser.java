package com.agdt.cmsparser.cms;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Разбирает подпись даты со старого сайта («23 сентября», «с 30 июня по 30 сентября»,
 * «первый тур 15 октября второй тур 29 октября», «1-10 апреля», «С декабря 1996 г. по январь 1997 г.»)
 * в даты начала и окончания для CMS.
 *
 * <p>Правила:
 * <ul>
 *     <li>одна дата → {@code date}, {@code dateEnd = null};</li>
 *     <li>несколько дат или диапазон → первая в {@code date}, последняя в {@code dateEnd};</li>
 *     <li>указаны только месяцы → первый день первого месяца и последний день последнего (помечается как приблизительная);</li>
 *     <li>дату разобрать не удалось → сегодняшняя дата (помечается как приблизительная, требует проверки).</li>
 * </ul>
 */
public final class DateLabelParser {

    private static final String MONTH = "(январ\\S*|феврал\\S*|март\\S*|апрел\\S*|ма[йя]\\S*|июн\\S*|июл\\S*|август\\S*|"
            + "сентябр\\S*|октябр\\S*|ноябр\\S*|декабр\\S*)";

    private static final Pattern DAY_RANGE = Pattern.compile("(\\d{1,2})\\s*[-–—]\\s*(\\d{1,2})\\s+" + MONTH);
    private static final Pattern DAY_MONTH = Pattern.compile("(\\d{1,2})\\s+" + MONTH + "(?:\\s+(\\d{4}))?");
    private static final Pattern MONTH_YEAR = Pattern.compile(MONTH + "(?:\\s+(\\d{4}))?");

    private DateLabelParser() {
    }

    /**
     * Результат разбора.
     *
     * @param start       дата начала (день голосования)
     * @param end         дата окончания или {@code null}
     * @param approximate {@code true}, если дата подставлена/округлена и её стоит проверить вручную
     */
    public record DateRange(LocalDate start, LocalDate end, boolean approximate) {
    }

    /**
     * Разбирает подпись даты.
     *
     * @param yearText год кампании со старого сайта (например, «2012»)
     * @param label    подпись даты
     * @param today    сегодняшняя дата (подставляется, если дату разобрать не удалось)
     */
    public static DateRange parse(String yearText, String label, LocalDate today) {
        int year = parseYear(yearText, today.getYear());
        String text = label == null ? "" : label.toLowerCase(Locale.ROOT).replace('\u00A0', ' ');

        Matcher range = DAY_RANGE.matcher(text);
        if (range.find()) {
            int month = monthNumber(range.group(3));
            LocalDate start = safeDate(year, month, Integer.parseInt(range.group(1)));
            LocalDate end = safeDate(year, month, Integer.parseInt(range.group(2)));
            if (start != null && end != null) {
                return new DateRange(start, end.equals(start) ? null : end, false);
            }
        }

        List<LocalDate> days = new ArrayList<>();
        Matcher dm = DAY_MONTH.matcher(text);
        while (dm.find()) {
            int y = dm.group(3) != null ? Integer.parseInt(dm.group(3)) : year;
            LocalDate d = safeDate(y, monthNumber(dm.group(2)), Integer.parseInt(dm.group(1)));
            if (d != null) {
                days.add(d);
            }
        }
        if (!days.isEmpty()) {
            LocalDate start = days.getFirst();
            LocalDate end = days.getLast();
            if (end.isBefore(start)) {
                end = end.plusYears(1); // «с 20 декабря по 10 января»
            }
            return new DateRange(start, end.equals(start) ? null : end, false);
        }

        List<YearMonth> months = new ArrayList<>();
        Matcher my = MONTH_YEAR.matcher(text);
        while (my.find()) {
            int y = my.group(2) != null ? Integer.parseInt(my.group(2)) : year;
            months.add(YearMonth.of(y, monthNumber(my.group(1))));
        }
        if (!months.isEmpty()) {
            LocalDate start = months.getFirst().atDay(1);
            LocalDate end = months.getLast().atEndOfMonth();
            if (end.isBefore(start)) {
                end = end.plusYears(1);
            }
            return new DateRange(start, months.size() > 1 ? end : null, true);
        }

        return new DateRange(today, null, true);
    }

    /**
     * Форматирует дату так, как её хранит Payload в этом проекте: полдень UTC.
     */
    public static String toCmsDate(LocalDate date) {
        return date == null ? null : date + "T12:00:00.000Z";
    }

    static int monthNumber(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        if (w.startsWith("январ")) return 1;
        if (w.startsWith("феврал")) return 2;
        if (w.startsWith("март")) return 3;
        if (w.startsWith("апрел")) return 4;
        if (w.startsWith("ма")) return 5;
        if (w.startsWith("июн")) return 6;
        if (w.startsWith("июл")) return 7;
        if (w.startsWith("август")) return 8;
        if (w.startsWith("сентябр")) return 9;
        if (w.startsWith("октябр")) return 10;
        if (w.startsWith("ноябр")) return 11;
        return 12;
    }

    private static int parseYear(String yearText, int fallback) {
        if (yearText != null) {
            Matcher m = Pattern.compile("(\\d{4})").matcher(yearText);
            if (m.find()) {
                return Integer.parseInt(m.group(1));
            }
        }
        return fallback;
    }

    private static LocalDate safeDate(int year, int month, int day) {
        try {
            return LocalDate.of(year, month, day);
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }
}
