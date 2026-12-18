package com.vention.cmsparser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Передаёт документы в CMS через CSV-манифест, пока к API новой CMS нет доступа
 * (CMS открывается только из корпоративной сети).
 *
 * <p>Одна строка CSV — одно размещение: документ в конкретной кампании, вкладке и пункте,
 * то есть одна карточка, которую нужно завести в CMS. Как это работает:
 * <ol>
 *     <li>{@link #exportPlacements} выгружает размещения (обычно {@code PENDING}) в CSV с оригинальными
 *     названиями со старого сайта и путём к файлу.</li>
 *     <li>Оператор заводит документы в CMS и вписывает в CSV
 *     {@code cmsStatus} ({@code UPLOADED}/{@code FAILED}) и {@code cmsId} (ID или ссылку в CMS).</li>
 *     <li>{@link #importStatuses} читает CSV обратно и обновляет {@code registry.json}
 *     по {@code placementId}, чтобы ничего не завести дважды.</li>
 * </ol>
 */
public class CmsManifest {

    static final String COL_PLACEMENT_ID = "placementId";
    static final String COL_SHA256 = "sha256";
    static final String COL_CMS_STATUS = "cmsStatus";
    static final String COL_CMS_ID = "cmsId";

    /** Порядок колонок в экспортируемом CSV. Колонки, которые заполняются вручную, — в начале. */
    static final List<String> COLUMNS = List.of(
            COL_PLACEMENT_ID,
            COL_CMS_STATUS,
            COL_CMS_ID,
            "electionYear",
            "electionDate",
            "electionTitle",
            "sectionTab",
            "itemTitle",
            "linkText",
            "fileName",
            "localPath",
            "sizeBytes",
            "contentType",
            "sourceUrl",
            "electionUrl",
            COL_SHA256,
            "downloadedAt"
    );

    private static final DateTimeFormatter FILE_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private final RegistryStore registry;
    private final Path exportDir;

    /**
     * Создаёт сервис манифестов с папкой для экспортируемых CSV-файлов.
     */
    public CmsManifest(RegistryStore registry, Path exportDir) {
        this.registry = registry;
        this.exportDir = exportDir;
    }

    /**
     * Возвращает папку, куда складываются CSV-файлы экспорта.
     */
    public Path getExportDir() {
        return exportDir;
    }

    /**
     * Выгружает размещения в новый CSV-файл в папке экспорта и возвращает путь к нему.
     * Строки сгруппированы по кампаниям в порядке их появления в реестре.
     *
     * @param placements размещения для выгрузки
     * @param label      короткая метка для имени файла (например, {@code pending} или {@code all})
     */
    public Path exportPlacements(List<RegistryStore.PlacedDocument> placements, String label) throws IOException {
        Files.createDirectories(exportDir);
        String safeLabel = UrlUtils.sanitizePathSegment(label == null || label.isBlank() ? "export" : label, 40);
        Path file = exportDir.resolve("cms_" + safeLabel + "_" + LocalDateTime.now().format(FILE_TS) + ".csv");
        writeCsv(file, groupByElection(placements));
        return file;
    }

    /**
     * Записывает размещения в CSV (UTF-8 с BOM, разделитель {@code ;}) — формат, который корректно открывается в Excel.
     */
    void writeCsv(Path file, List<RegistryStore.PlacedDocument> placements) throws IOException {
        StringBuilder sb = new StringBuilder(CsvUtils.UTF8_BOM);
        sb.append(CsvUtils.formatRow(COLUMNS, CsvUtils.DEFAULT_DELIMITER)).append("\r\n");
        for (RegistryStore.PlacedDocument pd : placements) {
            DocumentRecord d = pd.document();
            Placement p = pd.placement();
            List<String> row = List.of(
                    p.id(),
                    p.cmsStatus().name(),
                    nz(p.cmsId()),
                    nz(p.electionYear()),
                    nz(p.electionDate()),
                    nz(p.electionTitle()),
                    nz(p.sectionTab()),
                    nz(p.itemTitle()),
                    nz(p.linkText()),
                    nz(d.fileName()),
                    nz(d.localPath()),
                    Long.toString(d.sizeBytes()),
                    nz(d.contentType()),
                    nz(p.url()),
                    nz(p.electionUrl()),
                    nz(d.sha256()),
                    d.downloadedAt() == null ? "" : d.downloadedAt().toString()
            );
            sb.append(CsvUtils.formatRow(row, CsvUtils.DEFAULT_DELIMITER)).append("\r\n");
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
    }

    /**
     * Читает заполненный CSV и обновляет статусы CMS в реестре. Колонки ищутся по заголовку,
     * поэтому порядок колонок и лишние колонки не важны. Строка находится по {@code placementId};
     * если такой колонки нет — по {@code sha256} (статус ставится всем размещениям файла).
     * Реестр сохраняется, если были изменения.
     */
    public ImportResult importStatuses(Path csvFile) throws IOException {
        String content = Files.readString(csvFile, StandardCharsets.UTF_8);
        char delimiter = CsvUtils.detectDelimiter(content);
        List<List<String>> rows = CsvUtils.parse(content, delimiter);
        if (rows.isEmpty()) {
            throw new IOException("CSV-файл пуст: " + csvFile);
        }

        Map<String, Integer> header = indexHeader(rows.getFirst());
        Integer placementIdx = header.get(lower(COL_PLACEMENT_ID));
        Integer shaIdx = header.get(lower(COL_SHA256));
        Integer statusIdx = header.get(lower(COL_CMS_STATUS));
        Integer idIdx = header.get(lower(COL_CMS_ID));
        if (statusIdx == null || (placementIdx == null && shaIdx == null)) {
            throw new IOException("В CSV нужны колонки '" + COL_CMS_STATUS + "' и '"
                    + COL_PLACEMENT_ID + "' (или '" + COL_SHA256 + "')");
        }

        int updated = 0;
        int unchanged = 0;
        List<String> unknownKeys = new ArrayList<>();
        List<String> invalidRows = new ArrayList<>();

        for (int r = 1; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            String placementId = placementIdx == null ? "" : cell(row, placementIdx);
            String sha = shaIdx == null ? "" : cell(row, shaIdx);
            String rawStatus = cell(row, statusIdx);
            String cmsId = idIdx == null ? "" : cell(row, idIdx);
            int lineNo = r + 1;

            if (placementId.isEmpty() && sha.isEmpty()) {
                if (!rawStatus.isEmpty() || !cmsId.isEmpty()) {
                    invalidRows.add("строка " + lineNo + ": нет placementId/sha256");
                }
                continue;
            }
            CmsStatus status = parseStatus(rawStatus);
            if (status == null) {
                invalidRows.add("строка " + lineNo + ": неизвестный статус '" + rawStatus + "'");
                continue;
            }

            if (!placementId.isEmpty()) {
                Optional<Placement> existing = registry.findByPlacementId(placementId)
                        .flatMap(d -> d.placements().stream().filter(p -> p.id().equals(placementId)).findFirst());
                if (existing.isEmpty()) {
                    unknownKeys.add(placementId);
                    continue;
                }
                String newCmsId = cmsId.isEmpty() ? existing.get().cmsId() : cmsId;
                if (status == existing.get().cmsStatus() && sameText(newCmsId, existing.get().cmsId())) {
                    unchanged++;
                    continue;
                }
                registry.updatePlacementCmsStatus(placementId, status, newCmsId);
                updated++;
            } else {
                Optional<DocumentRecord> existing = registry.findBySha256(sha);
                if (existing.isEmpty()) {
                    unknownKeys.add(sha);
                    continue;
                }
                String newCmsId = cmsId.isEmpty() ? existing.get().cmsId() : cmsId;
                boolean same = existing.get().placements().stream()
                        .allMatch(p -> p.cmsStatus() == status && sameText(p.cmsId(), newCmsId));
                if (same) {
                    unchanged++;
                    continue;
                }
                registry.updateCmsStatus(sha, status, newCmsId);
                updated++;
            }
        }

        if (updated > 0) {
            registry.save();
        }
        return new ImportResult(updated, unchanged, unknownKeys, invalidRows);
    }

    /**
     * Разбирает статус из CSV без учёта регистра; пустое значение считается {@code PENDING}.
     */
    static CmsStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return CmsStatus.PENDING;
        }
        try {
            return CmsStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<RegistryStore.PlacedDocument> groupByElection(List<RegistryStore.PlacedDocument> placements) {
        Map<String, List<RegistryStore.PlacedDocument>> grouped = new LinkedHashMap<>();
        for (RegistryStore.PlacedDocument pd : placements) {
            grouped.computeIfAbsent(nz(pd.placement().electionUrl()), k -> new ArrayList<>()).add(pd);
        }
        List<RegistryStore.PlacedDocument> result = new ArrayList<>(placements.size());
        grouped.values().forEach(result::addAll);
        return result;
    }

    private static Map<String, Integer> indexHeader(List<String> headerRow) {
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < headerRow.size(); i++) {
            index.putIfAbsent(lower(headerRow.get(i).trim()), i);
        }
        return index;
    }

    private static String cell(List<String> row, int idx) {
        return idx < row.size() && row.get(idx) != null ? row.get(idx).trim() : "";
    }

    private static boolean sameText(String a, String b) {
        return nz(a).equals(nz(b));
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    /**
     * Итог импорта статусов из CSV.
     *
     * @param updated     сколько строк изменили реестр
     * @param unchanged   сколько строк совпали с реестром
     * @param unknownKeys placementId/sha256, которых нет в реестре
     * @param invalidRows описания строк с ошибками
     */
    public record ImportResult(int updated, int unchanged, List<String> unknownKeys, List<String> invalidRows) {
    }
}
