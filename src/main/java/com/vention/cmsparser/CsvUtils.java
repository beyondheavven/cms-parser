package com.vention.cmsparser;

import java.util.ArrayList;
import java.util.List;

/**
 * Минимальная реализация чтения/записи CSV (RFC 4180) без внешних зависимостей.
 * Поддерживает кавычки, экранирование {@code ""} и переводы строк внутри полей.
 */
final class CsvUtils {

    /** Разделитель по умолчанию: русская локаль Excel открывает такой CSV без мастера импорта. */
    static final char DEFAULT_DELIMITER = ';';

    /** BOM нужен, чтобы Excel распознал кодировку UTF-8 и не испортил кириллицу. */
    static final String UTF8_BOM = "\uFEFF";

    private CsvUtils() {
    }

    /**
     * Формирует одну строку CSV из значений, при необходимости заключая их в кавычки.
     */
    static String formatRow(List<String> values, char delimiter) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                sb.append(delimiter);
            }
            sb.append(escape(values.get(i), delimiter));
        }
        return sb.toString();
    }

    /**
     * Экранирует значение поля: кавычки удваиваются, поле с разделителем/кавычкой/переводом строки берётся в кавычки.
     */
    static String escape(String value, char delimiter) {
        if (value == null) {
            return "";
        }
        boolean needsQuotes = value.indexOf(delimiter) >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0
                || (!value.isEmpty() && (Character.isWhitespace(value.charAt(0))
                || Character.isWhitespace(value.charAt(value.length() - 1))));
        if (!needsQuotes) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }

    /**
     * Разбирает полный текст CSV в список строк (каждая строка — список полей).
     * Пустые строки пропускаются, ведущий BOM удаляется.
     */
    static List<List<String>> parse(String content, char delimiter) {
        List<List<String>> rows = new ArrayList<>();
        if (content == null || content.isEmpty()) {
            return rows;
        }
        String text = content.startsWith(UTF8_BOM) ? content.substring(1) : content;

        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;
        boolean fieldStarted = false;

        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < text.length() && text.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
                continue;
            }

            if (c == '"' && field.isEmpty()) {
                inQuotes = true;
                fieldStarted = true;
            } else if (c == delimiter) {
                row.add(field.toString());
                field.setLength(0);
                fieldStarted = true;
            } else if (c == '\r' || c == '\n') {
                if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') {
                    i++;
                }
                addRowIfNotEmpty(rows, row, field, fieldStarted);
                row = new ArrayList<>();
                field.setLength(0);
                fieldStarted = false;
            } else {
                field.append(c);
                fieldStarted = true;
            }
        }
        addRowIfNotEmpty(rows, row, field, fieldStarted);
        return rows;
    }

    /**
     * Определяет разделитель по строке заголовка: Excel при пересохранении может заменить {@code ;} на {@code ,} или табуляцию.
     */
    static char detectDelimiter(String content) {
        String text = content.startsWith(UTF8_BOM) ? content.substring(1) : content;
        int lineEnd = text.indexOf('\n');
        String header = lineEnd >= 0 ? text.substring(0, lineEnd) : text;
        int semicolons = count(header, ';');
        int commas = count(header, ',');
        int tabs = count(header, '\t');
        if (tabs > semicolons && tabs > commas) {
            return '\t';
        }
        if (commas > semicolons) {
            return ',';
        }
        return DEFAULT_DELIMITER;
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == c) {
                n++;
            }
        }
        return n;
    }

    private static void addRowIfNotEmpty(List<List<String>> rows, List<String> row, StringBuilder field, boolean fieldStarted) {
        if (fieldStarted || !field.isEmpty() || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
    }
}
