package com.vention.cmsparser;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Управляет загрузкой, индексированием в памяти и атомарным сохранением {@code registry.json}.
 * Поддерживает быструю проверку дубликатов как по URL (включая алиасы), так и по SHA-256 хешу содержимого.
 */
public class RegistryStore {

    private static final int FORMAT_VERSION = 1;
    private static final int MOVE_RETRIES = 5;

    private final Path registryPath;
    private final ObjectMapper mapper;
    private final List<DocumentRecord> documents = new ArrayList<>();
    private final Map<String, Integer> indexByUrl = new LinkedHashMap<>();
    private final Map<String, Integer> indexBySha256 = new LinkedHashMap<>();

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
     * Загружает существующий {@code registry.json} с диска и строит индексы для поиска дубликатов.
     */
    public void load() throws IOException {
        documents.clear();
        indexByUrl.clear();
        indexBySha256.clear();

        if (!Files.exists(registryPath) || Files.size(registryPath) == 0) {
            return;
        }

        RegistryFile data = mapper.readValue(registryPath.toFile(), RegistryFile.class);
        if (data.documents() != null) {
            for (DocumentRecord record : data.documents()) {
                indexRecord(record);
            }
        }
    }

    /**
     * Проверяет, встречался ли уже нормализованный URL (как основной или как алиас).
     */
    public boolean containsUrl(String normalizedUrl) {
        return indexByUrl.containsKey(normalizedUrl);
    }

    /**
     * Ищет уже скачанный документ по SHA-256 хешу его содержимого.
     */
    public Optional<DocumentRecord> findBySha256(String sha256) {
        Integer idx = indexBySha256.get(sha256);
        return idx == null ? Optional.empty() : Optional.of(documents.get(idx));
    }

    /**
     * Регистрирует новый документ в памяти и обновляет индексы поиска.
     */
    public void registerNew(DocumentRecord record) {
        indexRecord(record);
    }

    /**
     * Привязывает дополнительный URL к существующему документу с тем же SHA-256 хешем.
     */
    public void addAliasUrl(String sha256, String aliasUrl) {
        Integer idx = indexBySha256.get(sha256);
        if (idx == null) {
            return;
        }
        DocumentRecord updated = documents.get(idx).withAddedAlias(aliasUrl);
        documents.set(idx, updated);
        indexByUrl.putIfAbsent(aliasUrl, idx);
    }

    /**
     * Возвращает неизменяемый список всех записей реестра.
     */
    public List<DocumentRecord> getAllDocuments() {
        return List.copyOf(documents);
    }

    /**
     * Возвращает документы со статусом {@link CmsStatus#PENDING}, готовые к отправке в CMS.
     */
    public List<DocumentRecord> getPendingForCms() {
        return documents.stream()
                .filter(d -> d.cmsStatus() == CmsStatus.PENDING)
                .toList();
    }

    /**
     * Возвращает общее количество уникальных документов в реестре.
     */
    public int size() {
        return documents.size();
    }

    /**
     * Возвращает все документы из реестра, относящиеся к указанной избирательной кампании.
     */
    public List<DocumentRecord> getDocumentsByElectionUrl(String electionUrl) {
        if (electionUrl == null || electionUrl.isBlank()) {
            return List.of();
        }
        return documents.stream()
                .filter(d -> electionUrl.equals(d.electionUrl()))
                .toList();
    }

    /**
     * Формирует сводку скачанных документов в разрезе каждой избирательной кампании.
     */
    public List<ElectionSummary> getElectionSummaries() {
        Map<String, ElectionSummaryAccumulator> grouped = new LinkedHashMap<>();
        for (DocumentRecord doc : documents) {
            String key = doc.electionUrl() == null ? "" : doc.electionUrl();
            ElectionSummaryAccumulator acc = grouped.computeIfAbsent(
                    key,
                    k -> new ElectionSummaryAccumulator(
                            doc.electionYear(), doc.electionDate(), doc.electionTitle(), key
                    )
            );
            acc.add(doc);
        }
        return grouped.values().stream()
                .map(ElectionSummaryAccumulator::toSummary)
                .toList();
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

    /**
     * Добавляет запись документа в список и обновляет индексы по URL и SHA-256.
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
    }

    /**
     * Сводная статистика скачанных документов по одной избирательной кампании.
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

        void add(DocumentRecord doc) {
            totalDocs++;
            totalBytes += doc.sizeBytes();
            if (doc.cmsStatus() == CmsStatus.UPLOADED) {
                uploadedCount++;
            } else if (doc.cmsStatus() == CmsStatus.FAILED) {
                failedCount++;
            } else {
                pendingCount++;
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
