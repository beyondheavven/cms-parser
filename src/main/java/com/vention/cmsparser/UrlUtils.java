package com.vention.cmsparser;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;

/**
 * Утилиты для нормализации URL, определения ссылок на документы и безопасной очистки имён файлов для Windows.
 */
public final class UrlUtils {

    private static final HexFormat UPPER_HEX = HexFormat.of().withUpperCase();

    private UrlUtils() {
    }

    /**
     * Очищает URL от пробельных символов и отбрасывает якорь {@code #fragment}.
     */
    public static String normalizeUrl(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String trimmed = rawUrl.replace('\u00A0', ' ').trim();
        int hashIndex = trimmed.indexOf('#');
        if (hashIndex != -1) {
            trimmed = trimmed.substring(0, hashIndex);
        }
        return trimmed;
    }

    /**
     * Проверяет, оканчивается ли путь ссылки (без query-параметров и якоря) на точку с одним из расширений документов.
     */
    public static boolean isDocumentUrl(String url, Set<String> docExtensions) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String lower = normalizeUrl(url).toLowerCase(Locale.ROOT);
        int qIndex = lower.indexOf('?');
        if (qIndex != -1) {
            lower = lower.substring(0, qIndex);
        }
        for (String ext : docExtensions) {
            if (lower.endsWith("." + ext.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Преобразует строку URL в корректный {@link URI}, кодируя пробелы и кириллицу при необходимости.
     */
    public static URI toSafeUri(String rawUrl) {
        String normalized = normalizeUrl(rawUrl);
        try {
            return URI.create(normalized);
        } catch (IllegalArgumentException ignored) {
            return URI.create(percentEncodeUnsafeChars(normalized));
        }
    }

    /**
     * Кодирует пробелы, управляющие символы и не-ASCII символы в UTF-8 percent-encoding,
     * не затрагивая валидный синтаксис URI и уже существующие последовательности {@code %XX}.
     */
    static String percentEncodeUnsafeChars(String input) {
        StringBuilder out = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); ) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < input.length()
                    && isHex(input.charAt(i + 1))
                    && isHex(input.charAt(i + 2))) {
                out.append(input, i, i + 3);
                i += 3;
                continue;
            }
            if (c > 0x20 && c < 0x7F && "<>\"{}|\\^`".indexOf(c) == -1) {
                out.append(c);
                i++;
            } else {
                int codePoint = input.codePointAt(i);
                int charCount = Character.charCount(codePoint);
                byte[] bytes = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8);
                for (byte b : bytes) {
                    out.append('%');
                    UPPER_HEX.toHexDigits(out, b);
                }
                i += charCount;
            }
        }
        return out.toString();
    }

    private static boolean isHex(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
    }

    /**
     * Извлекает имя файла из последнего сегмента пути URL.
     */
    public static String extractFileNameFromUrl(String url) {
        String clean = normalizeUrl(url);
        int qIndex = clean.indexOf('?');
        if (qIndex != -1) {
            clean = clean.substring(0, qIndex);
        }
        int lastSlash = clean.lastIndexOf('/');
        if (lastSlash != -1 && lastSlash + 1 < clean.length()) {
            return clean.substring(lastSlash + 1);
        }
        return "document";
    }

    /**
     * Очищает сегмент пути от запрещённых в Windows символов и ограничивает длину.
     */
    public static String sanitizePathSegment(String raw, int maxLength) {
        if (raw == null || raw.isBlank()) {
            return "unknown";
        }
        String cleaned = raw.replace('\u00A0', ' ')
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", "_")
                .replaceAll("\\s+", " ")
                .trim()
                .replaceAll("[ .]+$", "");
        if (cleaned.isEmpty()) {
            return "unknown";
        }
        if (cleaned.length() > maxLength) {
            cleaned = cleaned.substring(0, maxLength).replaceAll("[ ._]+$", "");
        }
        return cleaned.isEmpty() ? "unknown" : cleaned;
    }

    /**
     * Очищает имя файла с сохранением расширения и ограничением длины базового имени.
     */
    public static String sanitizeFileName(String rawFileName, int maxStemLength) {
        String name = (rawFileName == null || rawFileName.isBlank()) ? "document" : rawFileName.trim();
        int lastDot = name.lastIndexOf('.');
        if (lastDot > 0 && lastDot < name.length() - 1) {
            String stem = sanitizePathSegment(name.substring(0, lastDot), maxStemLength);
            String ext = sanitizePathSegment(name.substring(lastDot + 1), 16);
            return stem + "." + ext;
        }
        return sanitizePathSegment(name, maxStemLength);
    }
}
