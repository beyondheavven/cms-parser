package com.agdt.cmsparser;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NestedItemsAndSyncTest {

    private static final String E = "https://www.rec.gov.by/ru/election-schedule-ru/view/pp5-sozyva-ru";

    @TempDir
    Path tmp;

    @Test
    void nestedItemsGiveTopLevelGroupAndInnerTitle() {
        String html = """
                <div class="tab-content">
                  <div class="event_item_box"><div class="with_hidden_text">Сообщения</div>
                    <a href="/uploads/soob1.pdf">Сообщение 1</a>
                    <a href="/uploads/soob2.pdf">Сообщение 2</a>
                  </div>
                  <div class="event_item_box"><div class="with_hidden_text">Презентация</div>
                    <div class="event_item_box"><div class="with_hidden_text">Презентация "Выборы депутатов"</div>
                      <a href="/uploads/pres.ppt">Презентация</a>
                    </div>
                  </div>
                </div>""";
        Document fragment = Jsoup.parse(html, "https://www.rec.gov.by/");
        RecGovScraper scraper = new RecGovScraper(Set.of("pdf", "ppt"));
        Map<String, RecGovScraper.DiscoveredDocument> found = new LinkedHashMap<>();
        RecGovScraper.ElectionInfo election = new RecGovScraper.ElectionInfo("2012", "23 сентября", "ПП-5", E);

        scraper.collectFromAjaxFragment(fragment, election, "Общая информация", found, new HashSet<>());

        List<RecGovScraper.DiscoveredDocument> docs = List.copyOf(found.values());
        assertEquals(3, docs.size(), "вложенный пункт не создаёт дубль");
        assertEquals("Сообщения", docs.get(0).itemTitle());
        assertEquals("", docs.get(0).subItemTitle());
        assertEquals("Презентация", docs.get(2).itemTitle());
        assertEquals("Презентация \"Выборы депутатов\"", docs.get(2).subItemTitle());
    }

    @Test
    void syncRebuildsPlacementsKeepingCmsStatus() throws Exception {
        RegistryStore store = new RegistryStore(tmp.resolve("registry.json"));
        String url = "https://x/a.pdf";
        Placement outer = Placement.of(url, "2012", "", "ПП-5", E, "Общая информация", "Презентация", "Презентация");
        Placement innerDuplicate = Placement.of(url, "2012", "", "ПП-5", E, "Общая информация", "Презентация \"Выборы\"", "Презентация");
        store.registerNew(DocumentRecord.newDownloaded(outer, "sha", 1, "", "a.pdf", "downloads/a.pdf", Instant.now()));
        store.addPlacementByUrl(url, innerDuplicate); // лишнее место от вложенного пункта (старая версия парсера)
        store.updatePlacementCmsStatus(outer.id(), CmsStatus.UPLOADED, "pages/1#general-info");

        Placement fresh = new Placement(null, url, "2012", "", "ПП-5", E, "Общая информация", "Презентация",
                "Презентация \"Выборы\"", "Презентация", 7, CmsStatus.PENDING, null);
        int changed = store.syncElectionPlacements(E, List.of(fresh));

        assertEquals(1, changed);
        List<Placement> placements = store.getAllDocuments().getFirst().placements();
        assertEquals(1, placements.size(), "лишнее PENDING-место убрано");
        Placement p = placements.getFirst();
        assertEquals(outer.id(), p.id());
        assertEquals(CmsStatus.UPLOADED, p.cmsStatus(), "статус CMS сохранён");
        assertEquals("Презентация \"Выборы\"", p.subItemTitle(), "данные обновлены со страницы");
        assertEquals(7, p.order());
    }
}
