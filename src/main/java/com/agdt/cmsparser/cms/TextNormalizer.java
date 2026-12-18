package com.agdt.cmsparser.cms;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Приводит названия со старого сайта к виду, в котором их заводят в CMS:
 * «СООБЩЕНИЕ ЦЕНТРАЛЬНОЙ КОМИССИИ ОБ ИТОГАХ…» → «Сообщение Центральной комиссии об итогах…»,
 * «СВЕДЕНИЯ о составе…» → «Сведения о составе…». Текст в обычном регистре не меняется.
 */
public final class TextNormalizer {

    /** Аббревиатуры, которые остаются заглавными. */
    private static final Set<String> ABBREVIATIONS = Set.of("ЦИК", "СМИ", "ОБСЕ", "БДИПЧ", "СНГ", "БРСМ", "РБ", "ВНС", "ПАСЕ", "ООН");

    /** Имена собственные, которые после понижения регистра нужно вернуть с заглавной буквы. */
    private static final List<Pattern> PROPER_NAMES = List.of(
            Pattern.compile("(р)(еспублик[а-я]*\\s+)(б)(еларусь)"),
            Pattern.compile("(ц)(ентральн[а-я]*\\s+комисси)"),
            Pattern.compile("(п)(алат[а-я]*\\s+представителей)"),
            Pattern.compile("(н)(ациональн[а-я]*\\s+собрани)"),
            Pattern.compile("(с)(овет[а-я]*\\s+)(р)(еспублики)"),
            Pattern.compile("(п)(резидент[а-я]*\\s+)(р)(еспублики)"),
            Pattern.compile("(в)(ерховн[а-я]*\\s+)(с)(овет)"),
            Pattern.compile("(в)(себелорусск[а-я]*\\s+народн)"),
            Pattern.compile("(и)(збирательн[а-я]*\\s+кодекс)"),
            Pattern.compile("(?<![а-я])(б)(еларус[ьи])(?![а-я])")
    );

    /** Слово из 4+ заглавных кириллических букв (латиницу не трогаем: «APPLICATION FORM»). */
    private static final Pattern CAPS_WORD = Pattern.compile("(?<![А-ЯЁа-яёA-Za-z])[А-ЯЁ]{4,}(?![А-ЯЁа-яёA-Za-z])");

    private TextNormalizer() {
    }

    private static int firstLetterIndex(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Нормализует регистр названия: полностью заглавные строки переводит в обычный регистр предложения,
     * заглавное первое слово («СВЕДЕНИЯ о …») — в «Сведения о …». Лишние пробелы схлопываются.
     */
    public static String normalizeCaps(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) {
            return text;
        }

        int letters = 0;
        int upper = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            // Считаем только кириллицу: английский текст в названии («APPLICATION FORM») не трогаем
            if (Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC && Character.isLetter(c)) {
                letters++;
                if (Character.isUpperCase(c)) {
                    upper++;
                }
            }
        }

        if (letters >= 12 && upper * 10 >= letters * 6) {
            return sentenceCase(text);
        }

        // Отдельные слова КАПСОМ в обычном тексте: «ЗАЯВЛЕНИЕ на открытие …», «Календарный ПЛАН …»
        Matcher word = CAPS_WORD.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (word.find()) {
            String w = word.group();
            String replacement;
            if (ABBREVIATIONS.contains(w)) {
                replacement = w;
            } else if (word.start() == firstLetterIndex(text)) {
                replacement = w.charAt(0) + w.substring(1).toLowerCase(Locale.ROOT);
            } else {
                replacement = w.toLowerCase(Locale.ROOT);
            }
            word.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        word.appendTail(sb);
        return sb.toString();
    }

    private static String sentenceCase(String text) {
        StringBuilder sb = new StringBuilder();
        for (String token : text.split(" ")) {
            String bare = token.replaceAll("[^А-ЯЁA-Z]", "");
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            boolean cyrillic = token.chars().anyMatch(ch -> Character.UnicodeBlock.of(ch) == Character.UnicodeBlock.CYRILLIC);
            sb.append(ABBREVIATIONS.contains(bare) || !cyrillic ? token : token.toLowerCase(Locale.ROOT));
        }
        String result = sb.toString();
        for (Pattern p : PROPER_NAMES) {
            result = capitalizeGroups(p, result);
        }
        return capitalizeFirstLetter(result);
    }

    /** Делает заглавными однобуквенные группы шаблона (первые буквы слов). */
    private static String capitalizeGroups(Pattern pattern, String input) {
        Matcher m = pattern.matcher(input);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            StringBuilder rep = new StringBuilder();
            for (int g = 1; g <= m.groupCount(); g++) {
                String part = m.group(g);
                rep.append(part.length() == 1 ? part.toUpperCase(Locale.ROOT) : part);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(rep.toString()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String capitalizeFirstLetter(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isLetter(s.charAt(i))) {
                return s.substring(0, i) + Character.toUpperCase(s.charAt(i)) + s.substring(i + 1);
            }
        }
        return s;
    }
}
