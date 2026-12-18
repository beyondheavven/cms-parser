package com.agdt.cmsparser;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Управляет загрузкой, индексированием в памяти и атомарным сохранением {@code registry.json}.
 * Поддерживает быстрый поиск по URL (включая алиасы), SHA-256 хешу содержимого и ID размещения.
 */
public class RegistryStore {

    static final int FORMAT_VERSION = 2;
    private static final int MOVE_RETRIES = 5;

    private final Path registryPath;
    private final ObjectMapper mapper;
    private final List<DocumentRecord> documents = new ArrayList<>();
    private final Map<String, Integer> indexByUrl = new HashMap<>();
    private final Map<String, Integer> indexBySha256 = new HashMap<>();
    private final Map<String, Integer> indexByPlacementId = new HashMap<>();
    private boolean dirty;

    /**
     * Создаёт хранилище реестра для указанного пути к JSON-файлу.
     */
    public RegistryStore(Path registryPath) {
        this.registryPath = registryPath;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(SerializationFeature.INDENT_OUTPUT);
    }

    /**
     * Загружает существующий {@code registry.json} с диска и строит индексы.
     * Записи старого формата (без {@code placements}) мигрируются автоматически при чтении.
     */
    public void load() throws IOException {
        resetInMemory();
        if (!Files.exists(registryPath) || Files.size(registryPath) == 0) {
            return;
        }

        RegistryFile data = mapper.readValue(registryPath.toFile(), RegistryFile.class);
        if (data.documents() != null) {
            for (DocumentRecord record : data.documents()) {
                indexRecord(record);
            }
        }
        // Старый формат будет переписан в новый при первом сохранении
        dirty = data.version() < FORMAT_VERSION;
    }

    /**
     * Проверяет, встречался ли уже нормализованный URL (как основной или как алиас).
     */
    public boolean containsUrl(String normalizedUrl) {
        return indexByUrl.containsKey(normalizedUrl);
    }

    /**
     * Ищет документ по URL (основному или алиасу).
     */
    public Optional<DocumentRecord> findByUrl(String normalizedUrl) {
        Integer idx = indexByUrl.get(normalizedUrl);
        return idx == null ? Optional.empty() : Optional.of(documents.get(idx));
    }

    /**
     * Ищет уже скачанный документ по SHA-256 хешу его содержимого.
     */
    public Optional<DocumentRecord> findBySha256(String sha256) {
        Integer idx = indexBySha256.get(sha256);
        return idx == null ? Optional.empty() : Optional.of(documents.get(idx));
    }

    /**
     * Ищет документ, которому принадлежит размещение с указанным ID.
     */
    public Optional<DocumentRecord> findByPlacementId(String placementId) {
        Integer idx = indexByPlacementId.get(placementId);
        return idx == null ? Optional.empty() : Optional.of(documents.get(idx));
    }

    /**
     * Регистрирует новый документ в памяти и обновляет индексы поиска.
     */
    public void registerNew(DocumentRecord record) {
        indexRecord(record);
        dirty = true;
    }

    /**
     * Привязывает дополнительный URL к существующему документу с тем же SHA-256 хешем.
     */
    public void addAliasUrl(String sha256, String aliasUrl) {
        Integer idx = indexBySha256.get(sha256);
        if (idx == null) {
            return;
        }
        DocumentRecord current = documents.get(idx);
        DocumentRecord updated = current.withAddedAlias(aliasUrl);
        if (updated != current) {
            documents.set(idx, updated);
            indexByUrl.putIfAbsent(aliasUrl, idx);
            dirty = true;
        }
    }

    /**
     * Добавляет новое место публикации к документу, найденному по URL.
     *
     * @return {@code true}, если размещение новое и было добавлено
     */
    public boolean addPlacementByUrl(String normalizedUrl, Placement placement) {
        Integer idx = indexByUrl.get(normalizedUrl);
        return idx != null && addPlacementAt(idx, placement);
    }

    /**
     * Добавляет новое место публикации к документу, найденному по SHA-256.
     *
     * @return {@code true}, если размещение новое и было добавлено
     */
    public boolean addPlacementBySha256(String sha256, Placement placement) {
        Integer idx = indexBySha256.get(sha256);
        return idx != null && addPlacementAt(idx, placement);
    }

    /**
     * Обновляет статус CMS одного размещения.
     *
     * @return {@code true}, если размещение найдено
     */
    public boolean updatePlacementCmsStatus(String placementId, CmsStatus status, String cmsId) {
        Integer idx = indexByPlacementId.get(placementId);
        if (idx == null) {
            return false;
        }
        documents.set(idx, documents.get(idx).withPlacementCmsStatus(placementId, status, cmsId));
        dirty = true;
        return true;
    }

    /**
     * Проставляет статус CMS всем размещениям документа.
     *
     * @return {@code true}, если документ найден
     */
    public boolean updateCmsStatus(String sha256, CmsStatus status, String cmsId) {
        Integer idx = indexBySha256.get(sha256);
        if (idx == null) {
            return false;
        }
        documents.set(idx, documents.get(idx).withCmsStatus(status, cmsId));
        dirty = true;
        return true;
    }

    /**
     * Приводит размещения одной кампании в соответствие с только что просканированной страницей:
     * обновляет заголовки, тексты ссылок и порядок, добавляет новые места и убирает пропавшие со страницы
     * (только ещё не заведённые в CMS — {@code PENDING}). Статусы и ID в CMS у совпавших мест сохраняются.
     *
     * @param electionUrl кампания
     * @param fresh       места публикации в порядке следования на странице (с заполненным {@code order})
     * @return сколько документов изменилось
     */
    public int syncElectionPlacements(String electionUrl, List<Placement> fresh) {
        Map<Integer, List<Placement>> freshByDoc = new LinkedHashMap<>();
        for (Placement p : fresh) {
            Integer idx = indexByUrl.get(p.url());
            if (idx != null) {
                freshByDoc.computeIfAbsent(idx, k -> new ArrayList<>()).add(p);
            }
        }

        int changed = 0;
        for (int idx = 0; idx < documents.size(); idx++) {
            DocumentRecord doc = documents.get(idx);
            List<Placement> freshForDoc = freshByDoc.getOrDefault(idx, List.of());
            boolean hasThisElection = doc.placements().stream().anyMatch(p -> electionUrl.equals(p.electionUrl()));
            if (freshForDoc.isEmpty() && !hasThisElection) {
                continue;
            }

            Map<String, Placement> existingHere = new LinkedHashMap<>();
            List<Placement> result = new ArrayList<>();
            for (Placement p : doc.placements()) {
                if (electionUrl.equals(p.electionUrl())) {
                    existingHere.put(p.id(), p);
                } else {
                    result.add(p);
                }
            }
            for (Placement f : freshForDoc) {
                Placement old = existingHere.remove(f.id());
                result.add(old == null ? f : old.refreshedFrom(f));
            }
            // Пропавшие со страницы места: заведённые в CMS оставляем для истории, остальные убираем
            existingHere.values().stream()
                    .filter(p -> p.cmsStatus() != CmsStatus.PENDING)
                    .forEach(result::add);

            if (result.isEmpty() || result.equals(doc.placements())) {
                continue;
            }
            documents.set(idx, doc.withPlacements(result));
            changed++;
        }
        if (changed > 0) {
            rebuildIndexes();
            dirty = true;
        }
        return changed;
    }

    /**
     * Запоминает ID медиафайла в CMS для файла с указанным SHA-256.
     */
    public void setCmsMediaId(String sha256, Long mediaId) {
        Integer idx = indexBySha256.get(sha256);
        if (idx != null && !java.util.Objects.equals(documents.get(idx).cmsMediaId(), mediaId)) {
            documents.set(idx, documents.get(idx).withCmsMediaId(mediaId));
            dirty = true;
        }
    }

    /**
     * Возвращает размещения кампании в порядке следования на старом сайте.
     */
    public List<PlacedDocument> getElectionPlacementsOrdered(String electionUrl) {
        List<PlacedDocument> list = new ArrayList<>(getPlacements(electionUrl));
        list.sort((a, b) -> Integer.compare(a.placement().order(), b.placement().order()));
        return list;
    }

    /**
     * Возвращает неизменяемый список всех записей реестра.
     */
    public List<DocumentRecord> getAllDocuments() {
        return List.copyOf(documents);
    }

    /**
     * Возвращает документы, у которых сводный статус {@link CmsStatus#PENDING}.
     */
    public List<DocumentRecord> getPendingForCms() {
        return documents.stream()
                .filter(d -> d.cmsStatus() == CmsStatus.PENDING)
                .toList();
    }

    /**
     * Возвращает все размещения (документ + место) с указанными статусами CMS,
     * опционально только для одной кампании.
     *
     * @param electionUrl ссылка на кампанию или {@code null} для всех кампаний
     * @param statuses    допустимые статусы; пустой массив — любые
     */
    public List<PlacedDocument> getPlacements(String electionUrl, CmsStatus... statuses) {
        List<PlacedDocument> result = new ArrayList<>();
        for (DocumentRecord doc : documents) {
            for (Placement p : doc.placements()) {
                if (electionUrl != null && !electionUrl.equals(p.electionUrl())) {
                    continue;
                }
                if (statuses.length > 0 && !contains(statuses, p.cmsStatus())) {
                    continue;
                }
                result.add(new PlacedDocument(doc, p));
            }
        }
        return result;
    }

    /**
     * Возвращает общее количество уникальных файлов в реестре.
     */
    public int size() {
        return documents.size();
    }

    /**
     * Возвращает общее количество размещений (мест публикации) по всем документам.
     */
    public int placementCount() {
        return documents.stream().mapToInt(d -> d.placements().size()).sum();
    }

    /**
     * Возвращает все размещения указанной кампании.
     */
    public List<PlacedDocument> getDocumentsByElectionUrl(String electionUrl) {
        if (electionUrl == null || electionUrl.isBlank()) {
            return List.of();
        }
        return getPlacements(electionUrl);
    }

    /**
     * Формирует сводку по каждой кампании. Документ, опубликованный в нескольких кампаниях,
     * учитывается в каждой из них.
     */
    public List<ElectionSummary> getElectionSummaries() {
        Map<String, ElectionSummaryAccumulator> grouped = new LinkedHashMap<>();
        for (DocumentRecord doc : documents) {
            for (Placement p : doc.placements()) {
                String key = p.electionUrl() == null ? "" : p.electionUrl();
                grouped.computeIfAbsent(key, k -> new ElectionSummaryAccumulator(
                        p.electionYear(), p.electionDate(), p.electionTitle(), key
                )).add(doc, p);
            }
        }
        return grouped.values().stream()
                .map(ElectionSummaryAccumulator::toSummary)
                .toList();
    }

    /**
     * Полностью очищает реестр в памяти. Чтобы изменения попали на диск, нужно вызвать {@link #save()}.
     */
    public void clear() {
        resetInMemory();
        dirty = true;
    }

    /**
     * Есть ли несохранённые изменения.
     */
    public boolean isDirty() {
        return dirty;
    }

    /**
     * Сохраняет реестр, только если в нём есть несохранённые изменения.
     */
    public void saveIfDirty() throws IOException {
        if (dirty) {
            save();
        }
    }

    /**
     * Сохраняет реестр на диск через временный файл с защитой от кратковременной блокировки на Windows.
     */
    public void save() throws IOException {
        Path parent = registryPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        Path tempFile = registryPath.resolveSibling(registryPath.getFileName() + ".tmp");
        RegistryFile payload = new RegistryFile(FORMAT_VERSION, Instant.now(), documents);
        mapper.writeValue(tempFile.toFile(), payload);
        moveWithRetry(tempFile, registryPath);
        dirty = false;
    }

    /**
     * Перемещает временный файл в целевой с несколькими попытками при кратковременной блокировке файла в Windows.
     */
    private static void moveWithRetry(Path source, Path target) throws IOException {
        IOException lastError = null;
        for (int attempt = 1; attempt <= MOVE_RETRIES; attempt++) {
            try {
                try {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                lastError = e;
                // На Windows антивирус или индексатор могут кратковременно блокировать заменяемый файл
                if (attempt < MOVE_RETRIES) {
                    try {
                        Thread.sleep(30L * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw lastError;
    }

    private boolean addPlacementAt(int idx, Placement placement) {
        DocumentRecord current = documents.get(idx);
        DocumentRecord updated = current.withAddedPlacement(placement);
        if (updated == current) {
            return false;
        }
        documents.set(idx, updated);
        indexByPlacementId.putIfAbsent(placement.id(), idx);
        dirty = true;
        return true;
    }

    private void rebuildIndexes() {
        List<DocumentRecord> copy = new ArrayList<>(documents);
        boolean wasDirty = dirty;
        resetInMemory();
        copy.forEach(this::indexRecord);
        dirty = wasDirty;
    }

    private void resetInMemory() {
        documents.clear();
        indexByUrl.clear();
        indexBySha256.clear();
        indexByPlacementId.clear();
        dirty = false;
    }

    /**
     * Добавляет запись документа в список и обновляет индексы по URL, SHA-256 и ID размещений.
     */
    private void indexRecord(DocumentRecord record) {
        int idx = documents.size();
        documents.add(record);
        if (record.url() != null && !record.url().isBlank()) {
            indexByUrl.putIfAbsent(record.url(), idx);
        }
        for (String alias : record.aliasUrls()) {
            if (alias != null && !alias.isBlank()) {
                indexByUrl.putIfAbsent(alias, idx);
            }
        }
        if (record.sha256() != null && !record.sha256().isBlank()) {
            indexBySha256.putIfAbsent(record.sha256(), idx);
        }
        for (Placement p : record.placements()) {
            indexByPlacementId.putIfAbsent(p.id(), idx);
        }
    }

    private static boolean contains(CmsStatus[] statuses, CmsStatus status) {
        for (CmsStatus s : statuses) {
            if (s == status) {
                return true;
            }
        }
        return false;
    }

    /**
     * Документ в конкретном месте публикации — то, что заводится в CMS одной карточкой.
     */
    public record PlacedDocument(DocumentRecord document, Placement placement) {
    }

    /**
     * Сводная статистика по одной избирательной кампании (в размещениях).
     */
    public record ElectionSummary(
            String electionYear,
            String electionDate,
            String electionTitle,
            String electionUrl,
            int totalDocs,
            int pendingCount,
            int uploadedCount,
            int failedCount,
            long totalBytes
    ) {
    }

    /**
     * Вспомогательный накопитель для подсчёта статистики по кампании.
     */
    private static final class ElectionSummaryAccumulator {
        private final String year;
        private final String date;
        private final String title;
        private final String url;
        private int totalDocs;
        private int pendingCount;
        private int uploadedCount;
        private int failedCount;
        private long totalBytes;

        ElectionSummaryAccumulator(String year, String date, String title, String url) {
            this.year = year == null ? "" : year;
            this.date = date == null ? "" : date;
            this.title = title == null ? "" : title;
            this.url = url == null ? "" : url;
        }

        void add(DocumentRecord doc, Placement placement) {
            totalDocs++;
            totalBytes += doc.sizeBytes();
            switch (placement.cmsStatus()) {
                case UPLOADED -> uploadedCount++;
                case FAILED -> failedCount++;
                default -> pendingCount++;
            }
        }

        ElectionSummary toSummary() {
            return new ElectionSummary(
                    year, date, title, url,
                    totalDocs, pendingCount, uploadedCount, failedCount, totalBytes
            );
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record RegistryFile(
            int version,
            Instant updatedAt,
            List<DocumentRecord> documents
    ) {
    }
}
