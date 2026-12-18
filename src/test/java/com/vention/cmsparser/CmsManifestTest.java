package com.vention.cmsparser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CmsManifestTest {

    private static final String E1 = "https://www.rec.gov.by/ru/election-schedule-ru/view/sr5-sozyva-ru";

    @TempDir
    Path tmp;

    @Test
    void csvEscapingRoundTrip() {
        List<String> values = List.of("простой", "с ; разделителем", "с \"кавычками\"", "две\nстроки", "");
        String row = CsvUtils.formatRow(values, ';');
        List<List<String>> parsed = CsvUtils.parse(CsvUtils.UTF8_BOM + row + "\r\n", ';');
        assertEquals(1, parsed.size());
        assertEquals(values, parsed.getFirst());
    }

    @Test
    void detectsDelimiterAfterExcelResave() {
        assertEquals(',', CsvUtils.detectDelimiter("placementId,cmsStatus,cmsId\n1,UPLOADED,5"));
        assertEquals(';', CsvUtils.detectDelimiter(CsvUtils.UTF8_BOM + "placementId;cmsStatus;cmsId\n"));
        assertEquals('\t', CsvUtils.detectDelimiter("placementId\tcmsStatus\tcmsId\n"));
    }

    @Test
    void exportThenImportUpdatesOnlyFilledPlacements() throws Exception {
        RegistryStore store = new RegistryStore(tmp.resolve("registry.json"));
        Placement a = Placement.of("https://x/a.pdf", "2012", "30 июня", "СР-5", E1, "Общая информация", "Сообщения", "Сообщение; итоги");
        Placement b = Placement.of("https://x/a.pdf", "2012", "30 июня", "СР-5", E1, "Итоги", "Итоги выборов", "Итоги \"СР\"");
        store.registerNew(DocumentRecord.newDownloaded(a, "sha-a", 100, "application/pdf", "a.pdf", "downloads/a.pdf", Instant.now()));
        store.addPlacementByUrl("https://x/a.pdf", b);
        store.save();

        CmsManifest manifest = new CmsManifest(store, tmp.resolve("cms-export"));
        Path csv = manifest.exportPlacements(store.getPlacements(null, CmsStatus.PENDING), "pending");

        String content = Files.readString(csv, StandardCharsets.UTF_8);
        assertTrue(content.startsWith(CsvUtils.UTF8_BOM), "BOM нужен для Excel");
        List<List<String>> rows = CsvUtils.parse(content, ';');
        assertEquals(3, rows.size(), "заголовок + 2 размещения");
        assertEquals("Сообщение; итоги", rows.get(1).get(CmsManifest.COLUMNS.indexOf("linkText")));

        // Оператор заполнил только первую строку и пересохранил CSV через запятую
        StringBuilder edited = new StringBuilder("cmsId,placementId,cmsStatus\n");
        edited.append("https://cms/doc/77,").append(a.id()).append(",uploaded\n");
        edited.append(",").append(b.id()).append(",\n");
        edited.append("1,unknown-id,UPLOADED\n");
        Path filled = tmp.resolve("filled.csv");
        Files.writeString(filled, edited.toString(), StandardCharsets.UTF_8);

        CmsManifest.ImportResult result = manifest.importStatuses(filled);
        assertEquals(1, result.updated());
        assertEquals(1, result.unchanged());
        assertEquals(List.of("unknown-id"), result.unknownKeys());

        RegistryStore reloaded = new RegistryStore(tmp.resolve("registry.json"));
        reloaded.load();
        DocumentRecord doc = reloaded.getAllDocuments().getFirst();
        assertEquals(CmsStatus.UPLOADED, doc.placements().get(0).cmsStatus());
        assertEquals("https://cms/doc/77", doc.placements().get(0).cmsId());
        assertEquals(CmsStatus.PENDING, doc.placements().get(1).cmsStatus());
        assertEquals(CmsStatus.PENDING, doc.cmsStatus(), "файл заведён не во всех местах");
        assertEquals(1, reloaded.getPlacements(null, CmsStatus.PENDING).size());
    }

    @Test
    void invalidStatusIsReportedAndNotApplied() throws Exception {
        RegistryStore store = new RegistryStore(tmp.resolve("registry.json"));
        Placement a = Placement.of("https://x/a.pdf", "2012", "", "СР-5", E1, "A", "", "x");
        store.registerNew(DocumentRecord.newDownloaded(a, "sha-a", 1, "", "a.pdf", "downloads/a.pdf", Instant.now()));

        Path filled = tmp.resolve("filled.csv");
        Files.writeString(filled, "placementId;cmsStatus\n" + a.id() + ";ГОТОВО\n", StandardCharsets.UTF_8);

        CmsManifest.ImportResult result = new CmsManifest(store, tmp).importStatuses(filled);
        assertEquals(0, result.updated());
        assertEquals(1, result.invalidRows().size());
        assertNull(CmsManifest.parseStatus("ГОТОВО"));
    }
}
