package com.vention.cmsparser;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Запись метаданных документа в файле {@code registry.json} для проверки дубликатов
 * и последующей загрузки в CMS.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DocumentRecord(
        String url,
        String sha256,
        long sizeBytes,
        String contentType,
        String fileName,
        String localPath,
        String electionYear,
        String electionDate,
        String electionTitle,
        String electionUrl,
        String sectionTab,
        String itemTitle,
        String linkText,
        Instant downloadedAt,
        CmsStatus cmsStatus,
        String cmsId,
        List<String> aliasUrls
) {
    /**
     * Нормализует список альтернативных ссылок в неизменяемую коллекцию.
     */
    public DocumentRecord {
        aliasUrls = aliasUrls == null ? List.of() : List.copyOf(aliasUrls);
    }

    /**
     * Возвращает копию записи с добавленным альтернативным URL,
     * если такой ссылки ещё нет в основном поле или списке {@code aliasUrls}.
     */
    public DocumentRecord withAddedAlias(String aliasUrl) {
        if (aliasUrl == null || aliasUrl.equals(url) || aliasUrls.contains(aliasUrl)) {
            return this;
        }
        List<String> updated = new ArrayList<>(aliasUrls);
        updated.add(aliasUrl);
        return new DocumentRecord(
                url, sha256, sizeBytes, contentType, fileName, localPath,
                electionYear, electionDate, electionTitle, electionUrl,
                sectionTab, itemTitle, linkText, downloadedAt,
                cmsStatus, cmsId, updated
        );
    }

    /**
     * Возвращает копию записи с обновлённым статусом загрузки в CMS и идентификатором в CMS.
     */
    public DocumentRecord withCmsStatus(CmsStatus newStatus, String newCmsId) {
        return new DocumentRecord(
                url, sha256, sizeBytes, contentType, fileName, localPath,
                electionYear, electionDate, electionTitle, electionUrl,
                sectionTab, itemTitle, linkText, downloadedAt,
                newStatus, newCmsId, aliasUrls
        );
    }
}
