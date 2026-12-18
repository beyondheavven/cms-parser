package com.agdt.cmsparser.cms;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Настройки подключения к Payload CMS. Значения по умолчанию взяты из текущей CMS
 * (dev-стенд, коллекции и ID из API), переопределяются файлом {@code cms.properties} в папке проекта.
 * Логин и пароль здесь не хранятся — см. {@link CmsCredentials}.
 *
 * @param baseUrl          адрес CMS, например {@code https://election-cms.dev.agdt.by}
 * @param apiPath          путь REST API, обычно {@code /api}
 * @param campaigns        коллекция электоральных кампаний
 * @param pages            коллекция страниц
 * @param media            коллекция медиафайлов
 * @param eventTypes       коллекция типов событий
 * @param users            коллекция пользователей (для входа)
 * @param mediaFolderId    ID папки «Календарь выборов и референдумов документы»
 * @param displayModeId    ID режима отображения «Межэлекторальный»
 * @param groupLevel       {@code item} — группа = пункт верхнего уровня, {@code subItem} — вложенный пункт
 * @param normalizeCaps    приводить ли «ЗАГЛАВНЫЕ» названия к обычному регистру
 * @param publish          публиковать страницы сразу ({@code true}) или оставлять черновиком
 */
public record CmsConfig(
        String baseUrl,
        String apiPath,
        String campaigns,
        String pages,
        String media,
        String eventTypes,
        String users,
        long mediaFolderId,
        long displayModeId,
        String groupLevel,
        boolean normalizeCaps,
        boolean publish
) {

    /**
     * Загружает настройки из файла (если он есть) поверх значений по умолчанию.
     */
    public static CmsConfig load(Path file) throws IOException {
        Properties p = new Properties();
        if (file != null && Files.isRegularFile(file)) {
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            }
        }
        return new CmsConfig(
                trimSlash(p.getProperty("cms.baseUrl", "https://election-cms.dev.agdt.by")),
                p.getProperty("cms.apiPath", "/api"),
                p.getProperty("cms.collection.campaigns", "election-campaigns"),
                p.getProperty("cms.collection.pages", "pages"),
                p.getProperty("cms.collection.media", "media"),
                p.getProperty("cms.collection.eventTypes", "event-types"),
                p.getProperty("cms.collection.users", "users"),
                Long.parseLong(p.getProperty("cms.media.folderId", "16")),
                Long.parseLong(p.getProperty("cms.page.displayModeId", "1")),
                p.getProperty("cms.groupLevel", "item"),
                Boolean.parseBoolean(p.getProperty("cms.normalizeCaps", "true")),
                Boolean.parseBoolean(p.getProperty("cms.publish", "true"))
        );
    }

    /**
     * Полный адрес REST API без завершающего слеша.
     */
    public String apiBase() {
        return baseUrl + (apiPath.startsWith("/") ? apiPath : "/" + apiPath);
    }

    private static String trimSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
