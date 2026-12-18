package com.agdt.cmsparser;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Запись метаданных уникального файла (по SHA-256) в {@code registry.json}.
 *
 * <p>Поля {@code election*}, {@code sectionTab}, {@code itemTitle}, {@code linkText} описывают место,
 * где файл был найден впервые. Полный список мест публикации хранится в {@link #placements()}:
 * один файл может быть опубликован в нескольких вкладках и кампаниях, и в CMS он должен появиться в каждой из них.
 *
 * <p>{@code cmsStatus} верхнего уровня — сводный статус по всем размещениям:
 * {@code UPLOADED}, если заведены все; {@code FAILED}, если хотя бы одно с ошибкой; иначе {@code PENDING}.
 * {@code cmsId} верхнего уровня повторяет ID первого размещения.
 *
 * <p>{@code cmsMediaId} — ID медиафайла в CMS: файл загружается один раз и переиспользуется во всех размещениях.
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
        List<String> aliasUrls,
        List<Placement> placements,
        Long cmsMediaId
) {
    /**
     * Нормализует коллекции и мигрирует старые записи без {@code placements}:
     * для них создаётся одно размещение из полей верхнего уровня с сохранением статуса CMS.
     */
    public DocumentRecord {
        aliasUrls = aliasUrls == null ? List.of() : List.copyOf(aliasUrls);
        if (placements == null || placements.isEmpty()) {
            placements = List.of(new Placement(
                    null, url, electionYear, electionDate, electionTitle, electionUrl,
                    sectionTab, itemTitle, "", linkText, 0,
                    cmsStatus == null ? CmsStatus.PENDING : cmsStatus, cmsId
            ));
        } else {
            placements = List.copyOf(placements);
        }
        cmsStatus = aggregateStatus(placements);
        cmsId = placements.getFirst().cmsId();
    }

    /**
     * Создаёт запись для только что скачанного файла с единственным (первым) размещением.
     */
    public static DocumentRecord newDownloaded(
            Placement first,
            String sha256,
            long sizeBytes,
            String contentType,
            String fileName,
            String localPath,
            Instant downloadedAt
    ) {
        return new DocumentRecord(
                first.url(), sha256, sizeBytes, contentType, fileName, localPath,
                first.electionYear(), first.electionDate(), first.electionTitle(), first.electionUrl(),
                first.sectionTab(), first.itemTitle(), first.linkText(),
                downloadedAt, CmsStatus.PENDING, null, List.of(), List.of(first), null
        );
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
        return copy(updated, placements);
    }

    /**
     * Возвращает копию с новым размещением или {@code this}, если такое место уже известно.
     */
    public DocumentRecord withAddedPlacement(Placement placement) {
        if (placement == null || hasPlacement(placement.id())) {
            return this;
        }
        List<Placement> updated = new ArrayList<>(placements);
        updated.add(placement);
        return copy(aliasUrls, updated);
    }

    /**
     * Проверяет, есть ли у документа размещение с указанным ID.
     */
    public boolean hasPlacement(String placementId) {
        return placements.stream().anyMatch(p -> p.id().equals(placementId));
    }

    /**
     * Возвращает копию с обновлённым статусом CMS у одного размещения.
     */
    public DocumentRecord withPlacementCmsStatus(String placementId, CmsStatus newStatus, String newCmsId) {
        List<Placement> updated = placements.stream()
                .map(p -> p.id().equals(placementId) ? p.withCmsStatus(newStatus, newCmsId) : p)
                .toList();
        return copy(aliasUrls, updated);
    }

    /**
     * Возвращает копию, в которой всем размещениям проставлен один и тот же статус CMS.
     */
    public DocumentRecord withCmsStatus(CmsStatus newStatus, String newCmsId) {
        List<Placement> updated = placements.stream()
                .map(p -> p.withCmsStatus(newStatus, newCmsId))
                .toList();
        return copy(aliasUrls, updated);
    }

    /**
     * Сводный статус: все размещения {@code UPLOADED} → {@code UPLOADED}; есть {@code FAILED} → {@code FAILED};
     * иначе {@code PENDING}.
     */
    static CmsStatus aggregateStatus(List<Placement> placements) {
        boolean allUploaded = !placements.isEmpty();
        for (Placement p : placements) {
            if (p.cmsStatus() == CmsStatus.FAILED) {
                return CmsStatus.FAILED;
            }
            if (p.cmsStatus() != CmsStatus.UPLOADED) {
                allUploaded = false;
            }
        }
        return allUploaded ? CmsStatus.UPLOADED : CmsStatus.PENDING;
    }

    /**
     * Возвращает копию с полностью заменённым списком размещений (не пустым).
     */
    public DocumentRecord withPlacements(List<Placement> newPlacements) {
        return copy(aliasUrls, newPlacements);
    }

    /**
     * Возвращает копию с ID медиафайла в CMS.
     */
    public DocumentRecord withCmsMediaId(Long newMediaId) {
        return new DocumentRecord(
                url, sha256, sizeBytes, contentType, fileName, localPath,
                electionYear, electionDate, electionTitle, electionUrl,
                sectionTab, itemTitle, linkText, downloadedAt,
                cmsStatus, cmsId, aliasUrls, placements, newMediaId
        );
    }

    private DocumentRecord copy(List<String> newAliases, List<Placement> newPlacements) {
        return new DocumentRecord(
                url, sha256, sizeBytes, contentType, fileName, localPath,
                electionYear, electionDate, electionTitle, electionUrl,
                sectionTab, itemTitle, linkText, downloadedAt,
                cmsStatus, cmsId, newAliases, newPlacements, cmsMediaId
        );
    }
}
