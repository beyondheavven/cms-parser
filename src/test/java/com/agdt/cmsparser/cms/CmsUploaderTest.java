package com.agdt.cmsparser.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.agdt.cmsparser.CmsStatus;
import com.agdt.cmsparser.DocumentRecord;
import com.agdt.cmsparser.FileDownloader;
import com.agdt.cmsparser.Placement;
import com.agdt.cmsparser.RegistryStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CmsUploaderTest {

    private static final String E = "https://www.rec.gov.by/ru/election-schedule-ru/view/pp5-sozyva-ru";
    private static final String TITLE = "Выборы депутатов Палаты представителей Национального собрания Республики Беларусь пятого созыва";

    @TempDir
    Path project;

    private RegistryStore registry;
    private FileDownloader files;
    private FakeCms cms;
    private CmsConfig config;

    @BeforeEach
    void setUp() throws Exception {
        registry = new RegistryStore(project.resolve("registry.json"));
        files = new FileDownloader(project.resolve("downloads"), registry);
        cms = new FakeCms();
        config = CmsConfig.load(null);

        // Слаг коллекции типов отличается от настроенного «event-types» — программа должна найти её сама
        cms.insert("election-event-types", "{\"name\":\"Выборы депутатов Палаты представителей Национального собрания Республики Беларусь\"}");
        cms.insert("election-event-types", "{\"name\":\"Выборы Президента Республики Беларусь\"}");

        int order = 0;
        addDoc("soob1.pdf", "Общая информация", "Сообщения", "", "Сообщение о выдвижении", order++);
        addDoc("soob2.pdf", "Общая информация", "Сообщения", "", "СООБЩЕНИЕ ЦЕНТРАЛЬНОЙ КОМИССИИ ОБ ИТОГАХ ВЫБОРОВ", order++);
        addDoc("pres.ppt", "Общая информация", "Презентация", "Презентация \"Выборы депутатов\"", "Презентация", order++);
        addDoc("post9.pdf", "Постановления. Пособия", "Постановления Центральной комиссии", "", "Постановление № 9", order++);
        addDoc("oik1.pdf", "Избирательные комиссии. Участки", "Сведения об окружных комиссиях", "", "СВЕДЕНИЯ о составе", order++);
        // Тот же файл ещё и во вкладке «Итоги»
        registry.addPlacementByUrl("https://x/soob2.pdf", place("https://x/soob2.pdf", "Итоги", "Итоги выборов", "", "Итоги", order));
        registry.save();
    }

    @Test
    void createsMediaPageAndCampaignAndMarksRegistry() throws Exception {
        CmsUploader.Result r = uploader(cms).upload(E, false);

        assertEquals(CmsUploader.Outcome.CREATED, r.outcome(), r.message());
        assertEquals(5, cms.all("media").size(), "файл, опубликованный в двух местах, загружается один раз");
        assertTrue(cms.all("media").stream().allMatch(m -> m.path("folder").asLong() == 16));

        JsonNode page = cms.all("pages").getFirst();
        assertEquals("published", page.path("_status").asText());
        assertEquals(TITLE + "", page.path("title").asText());
        assertEquals(List.of("general-info", "resolutions", "election-commissions", "results"), anchors(page.path("anchorNav")));
        assertEquals("Постановления", page.path("anchorNav").get(1).path("label").asText());

        JsonNode general = page.path("layout").get(0);
        assertEquals("documentList", general.path("blockType").asText());
        assertEquals("groups", general.path("layout").asText());
        assertEquals("Общая информация", general.path("subtitle").asText());
        assertEquals("Сообщения", general.path("groups").get(0).path("title").asText());
        assertEquals("Сообщение Центральной комиссии об итогах выборов",
                general.path("groups").get(0).path("documents").get(1).path("name").asText(), "CAPS приведён к обычному регистру");
        assertEquals("Презентация \"Выборы депутатов\"",
                general.path("groups").get(1).path("documents").get(0).path("name").asText(), "полное имя из вложенного пункта");

        JsonNode campaign = cms.all("election-campaigns").getFirst();
        assertEquals("2012-09-23T12:00:00.000Z", campaign.path("date").asText());
        assertEquals("23 сентября", campaign.path("dateLabel").asText());
        assertEquals(page.path("id").asLong(), campaign.path("page").asLong());
        assertEquals(1, campaign.path("type").asLong(), "тип подобран по началу названия");

        assertEquals(0, registry.getPlacements(E, CmsStatus.PENDING).size());
        assertTrue(registry.getAllDocuments().stream().allMatch(d -> d.cmsMediaId() != null));

        // Повторный запуск ничего не дублирует
        CmsUploader.Result again = uploader(cms).upload(E, false);
        assertEquals(CmsUploader.Outcome.SKIPPED, again.outcome());
        assertEquals(1, cms.all("pages").size());
        assertEquals(5, cms.all("media").size());
    }

    @Test
    void existingPageGetsOnlyMissingBlocksAndExistingMediaIsReused() throws Exception {
        long mediaId = cms.insert("media", "{\"filename\":\"soob1.pdf\",\"filesize\":11,\"folder\":16}");
        long pageId = cms.insert("pages", """
                {"title":"%s","anchorNav":[{"anchor":"general-info","label":"Общая информация"}],
                 "layout":[{"blockType":"documentList","anchor":"general-info","groups":[{"title":"Вручную","documents":[]}]}],
                 "_status":"published"}""".formatted(TITLE));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, pageId));

        CmsUploader.Result r = uploader(cms).upload(E, false);

        assertEquals(CmsUploader.Outcome.UPDATED, r.outcome(), r.message());
        JsonNode page = cms.byId("pages", pageId);
        assertEquals(List.of("general-info", "resolutions", "election-commissions", "results"), anchors(page.path("layout")));
        assertEquals("Вручную", page.path("layout").get(0).path("groups").get(0).path("title").asText(),
                "блок, заполненный вручную, не трогается");
        assertEquals(1, cms.all("election-campaigns").size(), "дубль кампании не создан");
        assertEquals(1, cms.all("pages").size());
        // Недостающие документы дописаны в существующий раздел, уже загруженный soob1 переиспользован
        assertTrue(cms.all("media").stream().noneMatch(m -> m.path("id").asLong() != mediaId
                && m.path("filename").asText().equals("soob1.pdf")), "soob1 не загружен повторно");
        JsonNode general = page.path("layout").get(0);
        assertEquals(List.of("Вручную", "Сообщения", "Презентация"), groupTitles(general));
        assertEquals(mediaId, general.path("groups").get(1).path("documents").get(0).path("file").asLong());
    }

    @Test
    void campaignLinkedToGeneralPageGetsItsOwnPageAndGeneralPageIsUntouched() throws Exception {
        long generalId = cms.insert("pages", """
                {"title":"Общая информация","pageHero":{"variant":"banner","breadcrumbs":[{"label":"О комиссии"}]},
                 "anchorNav":[{"anchor":"cammon-info","label":"Общая информация"}],
                 "layout":[{"blockType":"quote"},{"blockType":"text"},{"blockType":"video"}],
                 "_status":"published"}""");
        String generalBefore = cms.byId("pages", generalId).toString();
        long campaignId = cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, generalId));

        CmsUploader.Result r = uploader(cms).upload(E, false);

        assertEquals(CmsUploader.Outcome.UPDATED, r.outcome(), r.message());
        assertEquals(generalBefore, cms.byId("pages", generalId).toString(), "общая страница не изменена");
        assertEquals(2, cms.all("pages").size());
        JsonNode own = cms.byId("pages", r.pageId());
        assertEquals(TITLE, own.path("title").asText(), "страница названа как выборы");
        assertEquals("none", own.path("pageHero").path("variant").asText(), "без шапки");
        assertEquals(0, own.path("pageHero").path("breadcrumbs").size(), "без хлебных крошек");
        assertTrue(java.util.stream.StreamSupport.stream(own.path("layout").spliterator(), false)
                .allMatch(b -> b.path("blockType").asText().equals("documentList")), "только блоки документов");
        assertEquals(r.pageId(), cms.byId("election-campaigns", campaignId).path("page").asLong(), "кампания перепривязана");
        assertEquals(1, cms.all("election-campaigns").size());
    }

    @Test
    void syncFindsManuallyUploadedDocumentsAndRecalculatesStatuses() throws Exception {
        // Вручную загруженные файлы: soob1 под своим именем, soob2 — дубль с суффиксом «-1», чужой файл того же имени другого размера
        long soob1 = cms.insert("media", "{\"filename\":\"soob1.pdf\",\"filesize\":11}");
        long soob2 = cms.insert("media", "{\"filename\":\"soob2-1.pdf\",\"filesize\":11}");
        cms.insert("media", "{\"filename\":\"post9.pdf\",\"filesize\":999}");
        long pageId = cms.insert("pages", """
                {"title":"%s","layout":[
                  {"blockType":"documentList","anchor":"general-info","groups":[{"title":"Сообщения","documents":[
                     {"name":"Сообщение о выдвижении","file":%d},
                     {"name":"«Сообщение Центральной комиссии об итогах выборов»","file":null}]}]},
                  {"blockType":"documentList","anchor":"results","groups":[{"title":"Итоги","documents":[
                     {"name":"Итоги","file":%d}]}]}]}""".formatted(TITLE, soob1, soob2));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, pageId));
        // В реестре ошибочно отмечен как заведённый документ, которого на странице нет
        String oikPlacement = registry.findByUrl("https://x/oik1.pdf").orElseThrow().placements().getFirst().id();
        registry.updatePlacementCmsStatus(oikPlacement, CmsStatus.UPLOADED, "pages/999#election-commissions");

        CmsUploader u = uploader(cms);
        CmsUploader.MediaSyncResult media = u.syncMedia();
        assertEquals(2, media.matched(), "soob1 и soob2-1 найдены по имени и размеру");
        assertEquals(soob2, registry.findByUrl("https://x/soob2.pdf").orElseThrow().cmsMediaId());
        assertEquals(null, registry.findByUrl("https://x/post9.pdf").orElseThrow().cmsMediaId(), "другой размер — не тот файл");

        CmsUploader.SyncResult r = u.syncElection(E);

        assertEquals(pageId, r.pageId());
        assertEquals(3, r.inCms(), "soob1 (по ID), soob2 в «Общей информации» (по названию) и в «Итогах» (по ID)");
        assertEquals(3, r.pending(), "презентация, постановление и oik1 ещё не заведены");
        assertEquals(CmsStatus.PENDING, registry.findByPlacementId(oikPlacement).orElseThrow().placements().stream()
                .filter(p -> p.id().equals(oikPlacement)).findFirst().orElseThrow().cmsStatus(), "ложный UPLOADED снят");
        assertEquals("pages/" + pageId + "#general-info", registry.findByUrl("https://x/soob1.pdf").orElseThrow()
                .placements().getFirst().cmsId());
    }

    @Test
    void partlyFilledSectionGetsOnlyMissingDocuments() throws Exception {
        long soob1 = cms.insert("media", "{\"filename\":\"soob1.pdf\",\"filesize\":11}");
        long pageId = cms.insert("pages", """
                {"title":"%s","anchorNav":[{"anchor":"general-info","label":"Общая информация"}],
                 "layout":[{"blockType":"documentList","anchor":"general-info","layout":"groups","groups":[
                   {"title":"Сообщения","documents":[{"name":"Сообщение о выдвижении (вручную)","file":%d}]}]}]}"""
                .formatted(TITLE, soob1));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, pageId));

        CmsUploader.Result r = uploader(cms).upload(E, false);

        assertEquals(CmsUploader.Outcome.UPDATED, r.outcome(), r.message());
        JsonNode general = cms.byId("pages", pageId).path("layout").get(0);
        JsonNode messages = general.path("groups").get(0).path("documents");
        assertEquals(2, messages.size(), "в «Сообщения» дописан только soob2, soob1 (уже есть по ID) не продублирован");
        assertEquals("Сообщение о выдвижении (вручную)", messages.get(0).path("name").asText(), "заведённое вручную не изменено");
        assertEquals(List.of("Сообщения", "Презентация"), groupTitles(general));
        assertEquals(1, cms.all("media").stream().filter(m -> m.path("filename").asText().equals("soob1.pdf")).count());
        assertEquals(0, registry.getPlacements(E, CmsStatus.PENDING).size(), "и уже бывшие, и добавленные отмечены");

        CmsUploader.Result again = uploader(cms).upload(E, false);
        assertEquals(CmsUploader.Outcome.SKIPPED, again.outcome(), "второй запуск: всё уже есть");
    }

    @Test
    void pageSharedByOtherCampaignsIsNotUsed() throws Exception {
        long shared = cms.insert("pages", """
                {"title":"%s","layout":[],"_status":"published"}""".formatted(TITLE));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2008-09-28T12:00:00.000Z","page":%d}""".formatted(TITLE, shared));
        long ours = cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, shared));

        CmsUploader.Result r = uploader(cms).upload(E, false);

        assertEquals(CmsUploader.Outcome.UPDATED, r.outcome(), r.message());
        assertTrue(r.message().contains("общая страница"), r.message());
        assertEquals(0, cms.byId("pages", shared).path("layout").size(), "общая страница не изменена");
        assertEquals(r.pageId(), cms.byId("election-campaigns", ours).path("page").asLong());
        assertEquals(shared, cms.all("election-campaigns").getFirst().path("page").asLong(), "другая кампания не тронута");
    }

    @Test
    void existingCampaignIsFoundDespiteCaseAndNonBreakingSpaces() throws Exception {
        String cmsTitle = TITLE.toUpperCase().replace(' ', '\u00A0') + "  ";
        long id = cms.insert("election-campaigns",
                new ObjectMapper().createObjectNode().put("title", cmsTitle).put("date", "2012-09-23T12:00:00.000Z").toString());

        CmsUploader.Result r = uploader(cms).upload(E, false);

        assertEquals(id, r.campaignId(), r.message());
        assertEquals(1, cms.all("election-campaigns").size(), "дубль не создан, тип не понадобился");
    }

    @Test
    void duplicateSectionsAreMergedIntoGeneralInfoAndRemoved() throws Exception {
        long pageId = cms.insert("pages", """
                {"title":"%s",
                 "anchorNav":[{"anchor":"obshchaya-informatsiya","label":"Общая информация"},
                              {"anchor":"general-info","label":"Общая информация"},
                              {"anchor":"resolutions","label":"Постановления"}],
                 "layout":[
                   {"id":"a","blockType":"documentList","anchor":"obshchaya-informatsiya","subtitle":"Общая информация","layout":"groups",
                    "groups":[{"title":"Сообщения","documents":[{"name":"Документ А","file":5},{"name":"Документ Х","file":7}]}]},
                   {"id":"b","blockType":"documentList","anchor":"general-info","subtitle":"Общая информация","layout":"groups",
                    "groups":[{"title":"Сообщения","documents":[{"name":"Документ А","file":5}]}]},
                   {"id":"c","blockType":"documentList","anchor":"resolutions","subtitle":"Постановления","groups":[]},
                   {"id":"d","blockType":"text"}]}""".formatted(TITLE));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, pageId));
        long general = cms.insert("pages", """
                {"title":"Общая информация","anchorNav":[{"anchor":"cammon-info","label":"Общая информация"},
                 {"anchor":"general-info","label":"Общая информация"}],
                 "layout":[{"blockType":"documentList","anchor":"general-info","subtitle":"Общая информация"},
                           {"blockType":"documentList","anchor":"x","subtitle":"Общая информация"}]}""");
        cms.insert("election-campaigns", """
                {"title":"Выборы Президента Республики Беларусь","date":"2029-04-01T12:00:00.000Z","page":%d}""".formatted(general));
        String generalBefore = cms.byId("pages", general).toString();

        List<CmsUploader.DedupResult> preview = uploader(cms).dedupeCampaignPages(false);
        assertTrue(preview.stream().anyMatch(CmsUploader.DedupResult::changed));
        assertEquals("a", cms.byId("pages", pageId).path("layout").get(0).path("id").asText(), "предпросмотр ничего не меняет");

        uploader(cms).dedupeCampaignPages(true);

        JsonNode page = cms.byId("pages", pageId);
        assertEquals(List.of("general-info", "resolutions", ""), anchors(page.path("layout")));
        assertEquals("b", page.path("layout").get(0).path("id").asText(), "оставлен блок с якорем general-info");
        JsonNode docs = page.path("layout").get(0).path("groups").get(0).path("documents");
        assertEquals(2, docs.size(), "документ Х перенесён из дубля, А не продублирован");
        assertEquals("Документ Х", docs.get(1).path("name").asText());
        assertEquals(List.of("general-info", "resolutions"), anchors(page.path("anchorNav")));
        assertEquals(generalBefore, cms.byId("pages", general).toString(), "общая страница не тронута");

        assertTrue(uploader(cms).dedupeCampaignPages(false).stream().noneMatch(CmsUploader.DedupResult::changed),
                "повторная проверка дублей не находит");
    }

    @Test
    void uploadDoesNotCreateSecondGeneralInfoWhenSectionHasOtherAnchor() throws Exception {
        long pageId = cms.insert("pages", """
                {"title":"%s","anchorNav":[{"anchor":"obshchaya","label":"Общая информация"}],
                 "layout":[{"blockType":"documentList","anchor":"obshchaya","subtitle":"Общая информация","layout":"groups",
                            "groups":[]}]}""".formatted(TITLE));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, pageId));

        uploader(cms).upload(E, false);

        JsonNode page = cms.byId("pages", pageId);
        assertEquals(List.of("obshchaya", "resolutions", "election-commissions", "results"), anchors(page.path("layout")),
                "документы дописаны в существующий раздел, второй «Общая информация» не создан");
        assertEquals(List.of("obshchaya", "resolutions", "election-commissions", "results"), anchors(page.path("anchorNav")));
        assertEquals(List.of("Сообщения", "Презентация"), groupTitles(page.path("layout").get(0)));
    }

    @Test
    void pageWithIncompleteDraftRowsIsSavedAsDraftAndRowsAreReported() throws Exception {
        long pageId = cms.insert("pages", """
                {"title":"%s","_status":"draft","anchorNav":[{"anchor":"general-info","label":"Общая информация"}],
                 "layout":[{"blockType":"documentList","anchor":"general-info","subtitle":"Общая информация","layout":"groups",
                   "groups":[{"title":"","documents":[{"name":"","file":null}]},{"title":"Начатая группа","documents":[]}]}]}"""
                .formatted(TITLE));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, pageId));

        CmsUploader.Result r = uploader(cms).upload(E, false);

        assertEquals(CmsUploader.Outcome.UPDATED, r.outcome(), r.message());
        assertTrue(r.message().contains("ЧЕРНОВИКОМ"), r.message());
        assertTrue(r.message().contains("группа 1: нет названия группы"), r.message());
        assertTrue(r.message().contains("«Начатая группа»: нет документов"), r.message());
        JsonNode page = cms.byId("pages", pageId);
        assertEquals("draft", page.path("_status").asText(), "не публикуем страницу с незаполненными строками");
        assertEquals(List.of("", "Начатая группа", "Сообщения", "Презентация"), groupTitles(page.path("layout").get(0)),
                "ручные строки сохранены, наши документы добавлены");
    }

    @Test
    void genericDocumentNamesOnPageAreReplacedWithRealNames() throws Exception {
        // Файл в реестре: на сайте ссылка была «.DOC», после пересканирования название взято из абзаца
        String url = "https://x/appl-reg.doc";
        Path file = project.resolve("downloads/c/appl-reg.doc");
        Files.write(file, "appl-reg!!".getBytes(StandardCharsets.UTF_8));
        Placement p = new Placement(null, url, "2012", "23 сентября", TITLE, E, "Общая информация", "Формы документов", "",
                "ЗАЯВЛЕНИЕ о согласии баллотироваться", 9, CmsStatus.PENDING, null);
        registry.registerNew(DocumentRecord.newDownloaded(p, "sha-appl", 10, "application/msword", "appl-reg.doc",
                "downloads/c/appl-reg.doc", Instant.now()));
        long media = cms.insert("media", "{\"filename\":\"appl-reg.doc\",\"filesize\":10,\"alt\":\".DOC\"}");
        registry.setCmsMediaId("sha-appl", media);
        long pageId = cms.insert("pages", """
                {"title":"%s","_status":"published","anchorNav":[],"layout":[
                  {"blockType":"documentList","anchor":"general-info","subtitle":"Общая информация","layout":"groups",
                   "groups":[{"title":"Формы документов","documents":[{"name":".DOC","file":%d},{"name":".PDF","file":null}]}]}]}"""
                .formatted(TITLE, media));
        cms.insert("election-campaigns", """
                {"title":"%s","date":"2012-09-23T12:00:00.000Z","page":%d}""".formatted(TITLE, pageId));

        CmsUploader.NameFixReport preview = uploader(cms).fixGenericNames(List.of(E), false);
        assertEquals(1, preview.fixes().size());
        assertEquals("Заявление о согласии баллотироваться", preview.fixes().getFirst().newName());
        assertEquals(1, preview.unresolved().size(), "«.PDF» без файла — названия не найти");
        assertEquals(".DOC", cms.byId("pages", pageId).path("layout").get(0).path("groups").get(0)
                .path("documents").get(0).path("name").asText(), "предпросмотр ничего не меняет");

        uploader(cms).fixGenericNames(List.of(E), true);

        JsonNode docs = cms.byId("pages", pageId).path("layout").get(0).path("groups").get(0).path("documents");
        assertEquals("Заявление о согласии баллотироваться", docs.get(0).path("name").asText());
        assertEquals("published", cms.byId("pages", pageId).path("_status").asText());
        assertEquals("Заявление о согласии баллотироваться", cms.byId("media", media).path("alt").asText(), "alt исправлен");
    }

    @Test
    void offlineDryRunWritesPlanAndChangesNothing() throws Exception {
        CmsUploader offline = new CmsUploader(config, null, registry, files, TabMapping.defaults(),
                project.resolve("dry"), new PrintStream(new ByteArrayOutputStream()), LocalDate.of(2026, 12, 18));

        CmsUploader.Result r = offline.upload(E, true);

        assertEquals(CmsUploader.Outcome.DRY_RUN, r.outcome(), r.message());
        try (var list = Files.list(project.resolve("dry"))) {
            Path plan = list.findFirst().orElseThrow();
            JsonNode json = new ObjectMapper().readTree(plan.toFile());
            assertEquals(5, json.path("mediaToUpload").size());
            assertEquals(4, json.path("page").path("layout").size());
        }
        assertEquals(6, registry.getPlacements(E, CmsStatus.PENDING).size(), "реестр не изменён");
    }

    // ------------------------------------------------------------------

    private CmsUploader uploader(CmsApi api) {
        return new CmsUploader(config, api, registry, files, TabMapping.defaults(), project.resolve("dry"),
                new PrintStream(new ByteArrayOutputStream()), LocalDate.of(2026, 12, 18));
    }

    private void addDoc(String name, String tab, String item, String sub, String link, int order) throws IOException {
        String url = "https://x/" + name;
        byte[] content = (name + "!!").getBytes(StandardCharsets.UTF_8);
        Path file = Files.createDirectories(project.resolve("downloads/c")).resolve(name);
        Files.write(file, content);
        registry.registerNew(DocumentRecord.newDownloaded(place(url, tab, item, sub, link, order),
                "sha-" + name, content.length, "application/pdf", name, "downloads/c/" + name, Instant.now()));
    }

    private static Placement place(String url, String tab, String item, String sub, String link, int order) {
        return new Placement(null, url, "2012", "23 сентября", TITLE, E, tab, item, sub, link, order, CmsStatus.PENDING, null);
    }

    private static List<String> groupTitles(JsonNode block) {
        List<String> l = new ArrayList<>();
        block.path("groups").forEach(g -> l.add(g.path("title").asText()));
        return l;
    }

    private static List<String> anchors(JsonNode arr) {
        List<String> l = new ArrayList<>();
        arr.forEach(n -> l.add(n.path("anchor").asText()));
        return l;
    }

    /** Простая in-memory CMS с семантикой where[поле][equals|greater_than_equal|less_than]. */
    static final class FakeCms implements CmsApi {
        private final ObjectMapper mapper = new ObjectMapper();
        private final Map<String, Map<Long, ObjectNode>> data = new LinkedHashMap<>();
        private long seq = 0;

        long insert(String collection, String json) throws IOException {
            ObjectNode n = (ObjectNode) mapper.readTree(json);
            n.put("id", ++seq);
            data.computeIfAbsent(collection, k -> new LinkedHashMap<>()).put(seq, n);
            return seq;
        }

        List<JsonNode> all(String collection) {
            return new ArrayList<>(data.getOrDefault(collection, Map.of()).values());
        }

        JsonNode byId(String collection, long id) {
            return data.get(collection).get(id);
        }

        @Override
        public List<JsonNode> find(String collection, Map<String, String> where, int limit, int depth, boolean draft)
                throws IOException {
            if (!data.containsKey(collection) && !List.of("pages", "media", "election-campaigns").contains(collection)) {
                throw new PayloadClient.CmsHttpException(404, "Route not found /api/" + collection);
            }
            List<JsonNode> res = new ArrayList<>();
            for (JsonNode n : all(collection)) {
                boolean ok = true;
                for (Map.Entry<String, String> e : where.entrySet()) {
                    String[] parts = e.getKey().replace("where[", "").replace("]", "").split("\\[");
                    String v = n.path(parts[0]).asText();
                    ok &= switch (parts[1]) {
                        case "equals" -> v.equals(e.getValue());
                        case "greater_than_equal" -> v.compareTo(e.getValue()) >= 0;
                        case "less_than" -> v.compareTo(e.getValue()) < 0;
                        default -> throw new IllegalArgumentException(parts[1]);
                    };
                }
                if (ok) {
                    res.add(n.deepCopy());
                }
            }
            return res.subList(0, Math.min(limit, res.size()));
        }

        @Override
        public List<JsonNode> findAll(String collection, Map<String, String> where, int depth) throws IOException {
            return find(collection, where, Integer.MAX_VALUE, depth, false);
        }

        @Override
        public List<String> collectionSlugs() {
            return new ArrayList<>(data.keySet());
        }

        @Override
        public JsonNode findById(String collection, long id, int depth, boolean draft) {
            ObjectNode n = data.getOrDefault(collection, Map.of()).get(id);
            return n == null ? null : n.deepCopy();
        }

        @Override
        public JsonNode create(String collection, ObjectNode body) throws IOException {
            long id = insert(collection, mapper.writeValueAsString(body));
            return byId(collection, id);
        }

        @Override
        public JsonNode update(String collection, long id, ObjectNode body) {
            ObjectNode n = data.get(collection).get(id);
            n.setAll(body);
            return n;
        }

        @Override
        public JsonNode upload(String collection, Path file, String fileName, String mimeType, ObjectNode d) throws IOException {
            ObjectNode n = d.deepCopy();
            n.put("filename", fileName);
            n.put("filesize", Files.size(file));
            return create(collection, n);
        }
    }
}
