package com.agdt.cmsparser.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Минимальный набор операций REST API Payload CMS, нужный для переноса кампаний.
 * Выделен в интерфейс, чтобы логику переноса можно было проверить без реальной CMS.
 */
public interface CmsApi {

    /**
     * Ищет документы коллекции. Условия — пары «путь where → значение», например
     * {@code "where[title][equals]" → "…"}.
     *
     * @param draft {@code true} — вернуть последние черновики (для коллекций с версиями)
     */
    List<JsonNode> find(String collection, Map<String, String> where, int limit, int depth, boolean draft) throws IOException;

    /**
     * Возвращает все документы коллекции, проходя по страницам результата.
     */
    List<JsonNode> findAll(String collection, Map<String, String> where, int depth) throws IOException;

    /**
     * Возвращает слаги коллекций, доступных пользователю (Payload: {@code GET /api/access}).
     */
    List<String> collectionSlugs() throws IOException;

    /**
     * Возвращает документ по ID или {@code null}, если его нет.
     */
    JsonNode findById(String collection, long id, int depth, boolean draft) throws IOException;

    /**
     * Создаёт документ и возвращает его (поле {@code doc} ответа).
     */
    JsonNode create(String collection, ObjectNode body) throws IOException;

    /**
     * Обновляет документ и возвращает его.
     */
    JsonNode update(String collection, long id, ObjectNode body) throws IOException;

    /**
     * Загружает файл в upload-коллекцию (медиафайлы) с дополнительными полями и возвращает созданный документ.
     */
    JsonNode upload(String collection, Path file, String fileName, String mimeType, ObjectNode data) throws IOException;
}
