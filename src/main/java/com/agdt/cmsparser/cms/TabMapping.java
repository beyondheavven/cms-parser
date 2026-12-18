package com.agdt.cmsparser.cms;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Соответствие вкладок старого сайта пунктам навигации новой страницы (якорь + подпись).
 * На старом сайте одна и та же вкладка называется по-разному («Постановления. Пособия», «Постановления.Пособия»),
 * в CMS используется фиксированный набор якорей.
 *
 * <p>Встроенные значения можно переопределить файлом {@code cms-tabs.txt} в папке проекта, строки вида:
 * <pre>Голосование и итоги = results | Голосование и итоги</pre>
 */
public final class TabMapping {

    /** Пункт навигации страницы. */
    public record Tab(String anchor, String label) {
    }

    private final Map<String, Tab> byKey = new LinkedHashMap<>();

    private TabMapping() {
    }

    /**
     * Встроенное соответствие (по странице pp5 в CMS) с переопределениями из файла, если он есть.
     */
    public static TabMapping load(Path overrideFile) throws IOException {
        TabMapping m = defaults();
        if (overrideFile != null && Files.isRegularFile(overrideFile)) {
            List<String> lines = Files.readAllLines(overrideFile, StandardCharsets.UTF_8);
            for (String line : lines) {
                String l = line.replace("\uFEFF", "").trim();
                if (l.isEmpty() || l.startsWith("#")) {
                    continue;
                }
                int eq = l.indexOf('=');
                int bar = l.indexOf('|', Math.max(eq, 0));
                if (eq <= 0 || bar <= eq) {
                    throw new IOException("Неверная строка в " + overrideFile + ": " + line);
                }
                m.put(l.substring(0, eq).trim(), l.substring(eq + 1, bar).trim(), l.substring(bar + 1).trim());
            }
        }
        return m;
    }

    /**
     * Встроенное соответствие.
     */
    public static TabMapping defaults() {
        TabMapping m = new TabMapping();
        m.put("Общая информация", "general-info", "Общая информация");
        m.put("Основное", "general-info", "Общая информация");
        m.put("Постановления. Пособия", "resolutions", "Постановления");
        m.put("Постановления", "resolutions", "Постановления");
        m.put("Пособия", "resolutions", "Пособия");
        m.put("Избирательные комиссии. Участки", "election-commissions", "Избирательные комиссии");
        m.put("Избирательные комиссии и участки", "election-commissions", "Избирательные комиссии");
        m.put("Избирательные комиссии", "election-commissions", "Избирательные комиссии");
        m.put("Комиссии по референдуму. Участки", "election-commissions", "Комиссии по референдуму");
        m.put("Избирательные фонды", "campaign-funds", "Избирательные фонды");
        m.put("Наблюдение", "observation", "Наблюдение");
        m.put("Выдвижение и регистрация кандидатов", "nomination-and-registration-of-candidates", "Выдвижение и регистрация кандидатов");
        m.put("Выдвижение, регистрация кандидатов", "nomination-and-registration-of-candidates", "Выдвижение и регистрация кандидатов");
        m.put("Выдвижение кандидатов", "nomination-and-registration-of-candidates", "Выдвижение кандидатов");
        m.put("Предвыборная агитация", "election-campaigning", "Предвыборная агитация");
        m.put("Обращения и избирательные споры", "appeals-and-election-disputes", "Обращения и избирательные споры");
        m.put("Итоги", "results", "Итоги");
        m.put("Итоги выборов", "results", "Итоги");
        m.put("Голосование и итоги", "results", "Голосование и итоги");
        m.put("Повторные выборы", "repeat-elections", "Повторные выборы");
        m.put("Материалы", "materials", "Материалы");
        return m;
    }

    /**
     * Находит пункт навигации для вкладки старого сайта.
     */
    public Optional<Tab> find(String oldTabName) {
        return Optional.ofNullable(byKey.get(key(oldTabName)));
    }

    /**
     * Все стандартные якоря разделов.
     */
    public java.util.Set<String> anchors() {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        byKey.values().forEach(t -> set.add(t.anchor()));
        return set;
    }

    /**
     * Определяет раздел блока страницы: по якорю, если он стандартный, иначе по подзаголовку/названию блока.
     */
    public String sectionOf(com.fasterxml.jackson.databind.JsonNode block) {
        String anchor = block.path("anchor").asText("");
        if (anchors().contains(anchor)) {
            return anchor;
        }
        for (String field : new String[]{"subtitle", "blockName", "title"}) {
            Optional<Tab> t = find(block.path(field).asText(""));
            if (t.isPresent()) {
                return t.get().anchor();
            }
        }
        return anchor;
    }

    /**
     * Определяет раздел пункта навигации: по якорю, если он стандартный, иначе по подписи.
     */
    public String sectionOfNav(com.fasterxml.jackson.databind.JsonNode navItem) {
        String anchor = navItem.path("anchor").asText("");
        if (anchors().contains(anchor)) {
            return anchor;
        }
        return find(navItem.path("label").asText("")).map(Tab::anchor).orElse(anchor);
    }

    /**
     * Возвращает пункт навигации; для неизвестной вкладки якорь строится из названия.
     */
    public Tab resolve(String oldTabName) {
        return find(oldTabName).orElseGet(() -> new Tab(Slugify.slugify(oldTabName), oldTabName));
    }

    private void put(String oldName, String anchor, String label) {
        byKey.put(key(oldName), new Tab(anchor, label));
    }

    /** Ключ без учёта регистра, точек, запятых и лишних пробелов. */
    static String key(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[.,]", " ").replaceAll("\\s+", " ").trim();
    }
}
