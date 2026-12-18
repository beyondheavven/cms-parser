package com.vention.cmsparser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RegistryPlacementsTest {

    private static final String E1 = "https://www.rec.gov.by/ru/election-schedule-ru/view/sr5-sozyva-ru";
    private static final String E2 = "https://www.rec.gov.by/ru/election-schedule-ru/view/pp5-sozyva-ru";
    private static final String URL = "https://www.rec.gov.by/uploads/folderForLinks/elections-srns5-soob2.pdf";

    @TempDir
    Path tmp;

    @Test
    void legacyRecordWithoutPlacementsIsMigratedOnLoad() throws Exception {
        String legacy = """
                {
                  "version" : 1,
                  "updatedAt" : "2026-12-17T20:00:00Z",
                  "documents" : [ {
                    "url" : "%s",
                    "sha256" : "abc",
                    "sizeBytes" : 10,
                    "contentType" : "application/pdf",
                    "fileName" : "soob2.pdf",
                    "localPath" : "downloads/x/soob2.pdf",
                    "electionYear" : "2012",
                    "electionDate" : "30 июня",
                    "electionTitle" : "Выборы СР пятого созыва",
                    "electionUrl" : "%s",
                    "sectionTab" : "Общая информация",
                    "itemTitle" : "Сообщения",
                    "linkText" : "Сообщение об итогах",
                    "downloadedAt" : "2026-12-17T19:56:32Z",
                    "cmsStatus" : "UPLOADED",
                    "cmsId" : "cms-42",
                    "aliasUrls" : [ ]
                  } ]
                }
                """.formatted(URL, E1);
        Path file = tmp.resolve("registry.json");
        Files.writeString(file, legacy, StandardCharsets.UTF_8);

        RegistryStore store = new RegistryStore(file);
        store.load();

        DocumentRecord doc = store.getAllDocuments().getFirst();
        assertEquals(1, doc.placements().size());
        Placement p = doc.placements().getFirst();
        assertEquals("Общая информация", p.sectionTab());
        assertEquals(CmsStatus.UPLOADED, p.cmsStatus(), "статус CMS старой записи должен сохраниться");
        assertEquals("cms-42", p.cmsId());
        assertTrue(store.isDirty(), "старый формат должен быть переписан при сохранении");

        store.save();
        RegistryStore reloaded = new RegistryStore(file);
        reloaded.load();
        assertFalse(reloaded.isDirty());
        assertEquals(p.id(), reloaded.getAllDocuments().getFirst().placements().getFirst().id(),
                "ID размещения стабилен между сохранениями");
    }

    @Test
    void sameFileInSecondTabAndSecondElectionAddsPlacements() throws Exception {
        RegistryStore store = new RegistryStore(tmp.resolve("registry.json"));
        Placement first = Placement.of(URL, "2012", "", "СР-5", E1, "Общая информация", "Сообщения", "Итоги");
        store.registerNew(DocumentRecord.newDownloaded(first, "abc", 10, "application/pdf", "soob2.pdf",
                "downloads/x/soob2.pdf", Instant.now()));

        Placement sameTabAgain = Placement.of(URL, "2012", "", "СР-5", E1, "Общая информация", "Сообщения", "Итоги");
        Placement otherTab = Placement.of(URL, "2012", "", "СР-5", E1, "Итоги", "Итоги выборов", "Итоги");
        Placement otherElection = Placement.of(URL, "2012", "", "ПП-5", E2, "Итоги", "", "Итоги");

        assertFalse(store.addPlacementByUrl(URL, sameTabAgain), "то же место не дублируется");
        assertTrue(store.addPlacementByUrl(URL, otherTab));
        assertTrue(store.addPlacementBySha256("abc", otherElection));

        assertEquals(1, store.size());
        assertEquals(3, store.placementCount());
        assertEquals(2, store.getDocumentsByElectionUrl(E1).size());
        assertEquals(1, store.getDocumentsByElectionUrl(E2).size());
        assertEquals(2, store.getElectionSummaries().size());
        assertNotEquals(first.id(), otherTab.id());
    }

    @Test
    void aggregateStatusFollowsPlacements() {
        Placement a = Placement.of(URL, "2012", "", "СР-5", E1, "A", "", "x");
        Placement b = Placement.of(URL, "2012", "", "СР-5", E1, "B", "", "x");
        DocumentRecord doc = DocumentRecord.newDownloaded(a, "abc", 1, "", "f", "p", Instant.now())
                .withAddedPlacement(b);

        assertEquals(CmsStatus.PENDING, doc.cmsStatus());
        doc = doc.withPlacementCmsStatus(a.id(), CmsStatus.UPLOADED, "1");
        assertEquals(CmsStatus.PENDING, doc.cmsStatus(), "заведено только одно из двух мест");
        doc = doc.withPlacementCmsStatus(b.id(), CmsStatus.UPLOADED, "2");
        assertEquals(CmsStatus.UPLOADED, doc.cmsStatus());
        doc = doc.withPlacementCmsStatus(b.id(), CmsStatus.FAILED, "2");
        assertEquals(CmsStatus.FAILED, doc.cmsStatus());
    }

    @Test
    void scraperKeepsFileInEveryTabButSkipsUntitledDuplicateInSameTab() {
        RecGovScraper.ElectionInfo election = new RecGovScraper.ElectionInfo("2012", "", "СР-5", E1);
        Map<String, RecGovScraper.DiscoveredDocument> found = new LinkedHashMap<>();

        RecGovScraper.addDiscovered(found, new RecGovScraper.DiscoveredDocument(URL, election, "Общая информация", "Сообщения", "a"));
        // повторный проход по всему контейнеру вкладки — без заголовка пункта
        RecGovScraper.addDiscovered(found, new RecGovScraper.DiscoveredDocument(URL, election, "Общая информация", "", "a"));
        RecGovScraper.addDiscovered(found, new RecGovScraper.DiscoveredDocument(URL, election, "Итоги", "Итоги выборов", "a"));

        List<String> tabs = found.values().stream().map(RecGovScraper.DiscoveredDocument::sectionTab).toList();
        assertEquals(List.of("Общая информация", "Итоги"), tabs);
    }

    @Test
    void clearEmptiesRegistry() throws Exception {
        RegistryStore store = new RegistryStore(tmp.resolve("registry.json"));
        Placement p = Placement.of(URL, "2012", "", "СР-5", E1, "A", "", "x");
        store.registerNew(DocumentRecord.newDownloaded(p, "abc", 1, "", "f", "p", Instant.now()));
        store.save();

        store.clear();
        store.save();

        RegistryStore reloaded = new RegistryStore(tmp.resolve("registry.json"));
        reloaded.load();
        assertEquals(0, reloaded.size());
        assertFalse(reloaded.containsUrl(URL));
    }
}
