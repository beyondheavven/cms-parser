package com.vention.cmsparser;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Одно место публикации документа на старом сайте: кампания → вкладка → пункт → текст ссылки.
 * Один и тот же файл может быть опубликован в нескольких вкладках и кампаниях;
 * для CMS каждое такое место — отдельная карточка, поэтому у размещения свой статус и ID в CMS.
 *
 * @param id            стабильный короткий идентификатор размещения (см. {@link #computeId})
 * @param url           ссылка, по которой документ опубликован в этом месте
 * @param electionYear  год кампании
 * @param electionDate  дата кампании (как на сайте)
 * @param electionTitle оригинальное название кампании
 * @param electionUrl   ссылка на страницу кампании
 * @param sectionTab    вкладка (раздел) на странице кампании
 * @param itemTitle     заголовок пункта внутри вкладки
 * @param linkText      оригинальный текст ссылки на документ (название документа на сайте)
 * @param cmsStatus     статус заведения этого размещения в CMS
 * @param cmsId         ID или ссылка на карточку в CMS
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record Placement(
        String id,
        String url,
        String electionYear,
        String electionDate,
        String electionTitle,
        String electionUrl,
        String sectionTab,
        String itemTitle,
        String linkText,
        CmsStatus cmsStatus,
        String cmsId
) {
    /**
     * Заполняет вычисляемый идентификатор и статус по умолчанию.
     */
    public Placement {
        if (cmsStatus == null) {
            cmsStatus = CmsStatus.PENDING;
        }
        if (id == null || id.isBlank()) {
            id = computeId(electionUrl, sectionTab, itemTitle, url);
        }
    }

    /**
     * Создаёт новое размещение со статусом {@link CmsStatus#PENDING}.
     */
    public static Placement of(
            String url,
            String electionYear,
            String electionDate,
            String electionTitle,
            String electionUrl,
            String sectionTab,
            String itemTitle,
            String linkText
    ) {
        return new Placement(null, url, electionYear, electionDate, electionTitle, electionUrl,
                sectionTab, itemTitle, linkText, CmsStatus.PENDING, null);
    }

    /**
     * Создаёт размещение из найденной парсером ссылки.
     */
    public static Placement from(RecGovScraper.DiscoveredDocument doc) {
        RecGovScraper.ElectionInfo e = doc.election();
        return of(doc.url(), e.year(), e.date(), e.title(), e.url(), doc.sectionTab(), doc.itemTitle(), doc.linkText());
    }

    /**
     * Ключ, по которому два размещения считаются одним и тем же местом на сайте.
     */
    @JsonIgnore
    public String key() {
        return id;
    }

    /**
     * Возвращает копию с обновлённым статусом CMS.
     */
    public Placement withCmsStatus(CmsStatus newStatus, String newCmsId) {
        return new Placement(id, url, electionYear, electionDate, electionTitle, electionUrl,
                sectionTab, itemTitle, linkText, newStatus, newCmsId);
    }

    /**
     * Вычисляет стабильный 12-символьный ID: первые 6 байт SHA-256 от «кампания|вкладка|пункт|url».
     * Не зависит от времени скачивания, поэтому одинаков при повторных прогонах.
     */
    static String computeId(String electionUrl, String sectionTab, String itemTitle, String url) {
        String raw = nz(electionUrl) + '|' + nz(sectionTab) + '|' + nz(itemTitle) + '|' + nz(url);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Алгоритм SHA-256 недоступен", e);
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
