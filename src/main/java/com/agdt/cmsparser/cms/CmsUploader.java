package com.agdt.cmsparser.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.agdt.cmsparser.CmsStatus;
import com.agdt.cmsparser.DocumentRecord;
import com.agdt.cmsparser.FileDownloader;
import com.agdt.cmsparser.Placement;
import com.agdt.cmsparser.RegistryStore;
import com.agdt.cmsparser.UrlUtils;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Переносит одну кампанию со старого сайта в Payload CMS по тому же флоу, что и вручную:
 * <ol>
 *     <li>ищет электоральную кампанию (по названию и году) — чтобы не создать дубль;</li>
 *     <li>загружает файлы в «Медиафайлы» (папка «Календарь выборов и референдумов документы»),
 *     переиспользуя уже загруженные;</li>
 *     <li>создаёт страницу кампании: пункты навигации с якорями и блоки «Список документов» по группам
 *     с оригинальными названиями; если страница уже есть — добавляет только отсутствующие блоки,
 *     существующие не трогает;</li>
 *     <li>создаёт кампанию (или привязывает к ней страницу) и публикует;</li>
 *     <li>отмечает перенесённые места в {@code registry.json} как {@code UPLOADED}.</li>
 * </ol>
 * В пробном режиме (dry-run) в CMS ничего не пишется: план сохраняется в JSON для проверки.
 */
public class CmsUploader {

    private static final String BLOCK_TYPE = "documentList";

    private final CmsConfig config;
    private final CmsApi api;
    private final RegistryStore registry;
    private final FileDownloader files;
    private final TabMapping tabs;
    private final Path dryRunDir;
    private final PrintStream out;
    private final LocalDate today;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private List<JsonNode> eventTypesCache;
    private List<JsonNode> campaignsCache;

    /**
     * @param api       клиент CMS; {@code null} — только пробный режим без обращения к CMS
     * @param dryRunDir куда складывать планы пробного режима
     */
    public CmsUploader(CmsConfig config, CmsApi api, RegistryStore registry, FileDownloader files,
                       TabMapping tabs, Path dryRunDir, PrintStream out, LocalDate today) {
        this.config = config;
        this.api = api;
        this.registry = registry;
        this.files = files;
        this.tabs = tabs;
        this.dryRunDir = dryRunDir;
        this.out = out;
        this.today = today;
    }

    // ------------------------------------------------------------------ план страницы

    /** Документ в группе блока. */
    public record PlannedDoc(RegistryStore.PlacedDocument source, String name) {
    }

    /** Группа документов («Сообщения», «Указ Президента…»). */
    public record PlannedGroup(String title, List<PlannedDoc> documents) {
    }

    /** Блок «Список документов» с пунктом навигации. */
    public record PlannedBlock(TabMapping.Tab tab, List<String> oldTabNames, List<PlannedGroup> groups) {
        int documentCount() {
            return groups.stream().mapToInt(g -> g.documents().size()).sum();
        }
    }

    /** Данные кампании для CMS. */
    public record PlannedCampaign(String title, String yearText, String dateLabel, DateLabelParser.DateRange dates,
                                  String electionUrl) {
    }

    /**
     * Строит блоки страницы из размещений кампании (в порядке старого сайта).
     * Вкладки, сведённые к одному якорю, объединяются в один блок.
     */
    public List<PlannedBlock> planBlocks(List<RegistryStore.PlacedDocument> placements) {
        Map<String, TabMapping.Tab> tabByAnchor = new LinkedHashMap<>();
        Map<String, Set<String>> oldNames = new LinkedHashMap<>();
        Map<String, Map<String, List<PlannedDoc>>> groups = new LinkedHashMap<>();
        Map<String, Set<String>> seen = new LinkedHashMap<>();

        for (RegistryStore.PlacedDocument pd : placements) {
            Placement p = pd.placement();
            TabMapping.Tab tab = tabs.resolve(p.sectionTab());
            tabByAnchor.putIfAbsent(tab.anchor(), tab);
            oldNames.computeIfAbsent(tab.anchor(), k -> new LinkedHashSet<>()).add(p.sectionTab());

            String name = documentName(pd);
            String group = groupTitle(p, name);
            // Один и тот же файл в одной группе — один раз
            String dedupKey = group + '\u0001' + pd.document().sha256();
            if (!seen.computeIfAbsent(tab.anchor(), k -> new HashSet<>()).add(dedupKey)) {
                continue;
            }
            groups.computeIfAbsent(tab.anchor(), k -> new LinkedHashMap<>())
                    .computeIfAbsent(group, k -> new ArrayList<>())
                    .add(new PlannedDoc(pd, name));
        }

        List<PlannedBlock> blocks = new ArrayList<>();
        for (Map.Entry<String, TabMapping.Tab> e : tabByAnchor.entrySet()) {
            List<PlannedGroup> g = new ArrayList<>();
            groups.get(e.getKey()).forEach((title, docs) -> g.add(new PlannedGroup(title, docs)));
            blocks.add(new PlannedBlock(e.getValue(), List.copyOf(oldNames.get(e.getKey())), g));
        }
        return blocks;
    }

    /**
     * Данные кампании из первого размещения.
     */
    public PlannedCampaign planCampaign(List<RegistryStore.PlacedDocument> placements) {
        Placement p = placements.getFirst().placement();
        DateLabelParser.DateRange dates = DateLabelParser.parse(p.electionYear(), p.electionDate(), today);
        return new PlannedCampaign(clean(p.electionTitle()), p.electionYear(), clean(p.electionDate()), dates, p.electionUrl());
    }

    private String documentName(RegistryStore.PlacedDocument pd) {
        Placement p = pd.placement();
        String link = clean(p.linkText());
        String sub = clean(p.subItemTitle());
        if (com.agdt.cmsparser.RecGovScraper.isGenericLinkText(link) && !sub.isEmpty()) {
            link = ""; // «.DOC»/«.PDF» — не название; берём заголовок вложенного пункта
        }
        // Ссылка бывает короткой («Презентация»), а полное название — в заголовке вложенного пункта
        boolean preferSub = !sub.isEmpty() && (link.isEmpty()
                || (sub.length() > link.length() && sub.toLowerCase(Locale.ROOT).startsWith(link.toLowerCase(Locale.ROOT))));
        String raw = preferSub ? sub : firstNonBlank(link, sub, p.itemTitle(), pd.document().fileName());
        return config.normalizeCaps() ? TextNormalizer.normalizeCaps(raw) : clean(raw);
    }

    private String groupTitle(Placement p, String docName) {
        String raw = "subItem".equalsIgnoreCase(config.groupLevel())
                ? firstNonBlank(p.subItemTitle(), p.itemTitle())
                : firstNonBlank(p.itemTitle(), p.subItemTitle());
        if (raw.isBlank()) {
            return docName;
        }
        return config.normalizeCaps() ? TextNormalizer.normalizeCaps(raw) : clean(raw);
    }

    // ------------------------------------------------------------------ перенос

    /** Итог переноса кампании. */
    public enum Outcome { CREATED, UPDATED, SKIPPED, DRY_RUN, FAILED }

    /** Результат по одной кампании. */
    public record Result(String title, Outcome outcome, String message, Long campaignId, Long pageId,
                         int blocksAdded, int documentsAdded, int filesUploaded) {
    }

    /**
     * Переносит кампанию; ошибки не пробрасываются, а возвращаются в результате.
     */
    public Result upload(String electionUrl, boolean dryRun) {
        List<RegistryStore.PlacedDocument> placements = registry.getElectionPlacementsOrdered(electionUrl);
        if (placements.isEmpty()) {
            return new Result(electionUrl, Outcome.SKIPPED, "в реестре нет документов кампании", null, null, 0, 0, 0);
        }
        PlannedCampaign campaign = planCampaign(placements);
        try {
            return doUpload(campaign, planBlocks(placements), dryRun);
        } catch (Exception e) {
            return new Result(campaign.title(), Outcome.FAILED, e.getMessage(), null, null, 0, 0, 0);
        }
    }

    private Result doUpload(PlannedCampaign campaign, List<PlannedBlock> blocks, boolean dryRun) throws IOException {
        if (!dryRun && api == null) {
            throw new IllegalStateException("Нет подключения к CMS");
        }
        if (campaign.dates().approximate()) {
            out.printf("  [!] Дата «%s» разобрана приблизительно → %s%s — проверьте в CMS%n", campaign.dateLabel(),
                    campaign.dates().start(), campaign.dates().end() == null ? "" : " … " + campaign.dates().end());
        }

        // 1. Кампания и её собственная страница в CMS
        JsonNode existingCampaign = api == null ? null : findCampaign(campaign);
        Long campaignId = existingCampaign == null ? null : existingCampaign.get("id").asLong();
        String slug = pageSlug(campaign);
        OwnPage own = api == null ? new OwnPage(null, "") : findOwnPage(campaign, existingCampaign, slug);
        JsonNode existingPage = own.page();
        Long pageId = existingPage == null ? null : existingPage.get("id").asLong();

        // 2. Какие документы уже есть на странице (по ID файла или по названию в том же разделе)
        Map<String, Long> mediaBySha = new LinkedHashMap<>();
        for (PlannedBlock b : blocks) {
            for (PlannedGroup g : b.groups()) {
                for (PlannedDoc d : g.documents()) {
                    DocumentRecord doc = d.source().document();
                    if (!mediaBySha.containsKey(doc.sha256())) {
                        Long id = findExistingMedia(doc);
                        if (id != null) {
                            mediaBySha.put(doc.sha256(), id);
                        }
                    }
                }
            }
        }
        Map<String, Set<String>> pageKeys = pageDocKeys(existingPage);
        List<PlannedBlock> missing = new ArrayList<>();
        List<Map.Entry<PlannedDoc, String>> present = new ArrayList<>();
        for (PlannedBlock b : blocks) {
            Set<String> keys = pageKeys.getOrDefault(b.tab().anchor(), Set.of());
            List<PlannedGroup> missingGroups = new ArrayList<>();
            for (PlannedGroup g : b.groups()) {
                List<PlannedDoc> missingDocs = new ArrayList<>();
                for (PlannedDoc d : g.documents()) {
                    if (isOnPage(keys, d, mediaBySha)) {
                        present.add(Map.entry(d, b.tab().anchor()));
                    } else {
                        missingDocs.add(d);
                    }
                }
                if (!missingDocs.isEmpty()) {
                    missingGroups.add(new PlannedGroup(g.title(), missingDocs));
                }
            }
            if (!missingGroups.isEmpty()) {
                missing.add(new PlannedBlock(b.tab(), b.oldTabNames(), missingGroups));
            }
        }
        if (existingPage != null && missing.isEmpty()) {
            if (!dryRun) {
                markUploaded(present, pageId);
            }
            return new Result(campaign.title(), Outcome.SKIPPED,
                    "все документы уже есть на странице (id " + pageId + ")", campaignId, pageId, 0, 0, 0);
        }

        // 3. Медиафайлы — только для недостающих документов
        List<String> toUploadNames = new ArrayList<>();
        int uploaded = 0;
        for (PlannedBlock b : missing) {
            for (PlannedGroup g : b.groups()) {
                for (PlannedDoc d : g.documents()) {
                    DocumentRecord doc = d.source().document();
                    if (mediaBySha.containsKey(doc.sha256())) {
                        continue;
                    }
                    long mediaId;
                    if (dryRun) {
                        toUploadNames.add(uploadFileName(doc));
                        mediaId = -(long) toUploadNames.size(); // заглушка для плана
                    } else {
                        mediaId = uploadMedia(doc, d.name());
                        uploaded++;
                    }
                    mediaBySha.put(doc.sha256(), mediaId);
                }
            }
        }

        // 4. Тело страницы: новая страница или дополнение существующей недостающими документами
        PageMerge merge = buildPageBody(campaign, missing, mediaBySha, existingPage, slug);
        ObjectNode campaignBody = existingCampaign == null ? buildCampaignBody(campaign) : null;
        int docsAdded = missing.stream().mapToInt(PlannedBlock::documentCount).sum();
        String summary = "новых разделов: " + merge.newBlocks() + ", дополнено разделов: " + merge.extendedBlocks()
                + ", документов добавлено: " + docsAdded + ", уже было: " + present.size();

        if (dryRun) {
            Path plan = writeDryRun(campaign, slug, existingCampaign, existingPage, merge.body(), campaignBody, toUploadNames);
            return new Result(campaign.title(), Outcome.DRY_RUN,
                    (existingCampaign == null ? "кампания будет создана" : "кампания найдена (id " + campaignId + ")")
                            + (existingPage == null ? ", страница будет создана" + own.note()
                            : ", страница будет дополнена (id " + pageId + ")")
                            + "; " + summary + ", новых файлов: " + toUploadNames.size()
                            + (findIncompleteRows(merge.body().path("layout")).isEmpty() ? ""
                            : "; ВНИМАНИЕ, на странице есть незаполненные строки, она будет сохранена черновиком: "
                            + String.join("; ", findIncompleteRows(merge.body().path("layout"))))
                            + " → план: " + plan.toAbsolutePath(),
                    campaignId, pageId, merge.newBlocks(), docsAdded, 0);
        }

        // В черновике страницы могут быть незаполненные строки (Payload разрешает их только в черновике).
        // С ними публикация не пройдёт — сохраняем черновиком и сообщаем, что дозаполнить
        List<String> incomplete = findIncompleteRows(merge.body().path("layout"));
        String draftNote = "";
        if (!incomplete.isEmpty() && "published".equals(merge.body().path("_status").asText())) {
            merge.body().put("_status", "draft");
            draftNote = "; страница сохранена ЧЕРНОВИКОМ — дозаполните и опубликуйте вручную: " + String.join("; ", incomplete);
        }
        JsonNode page;
        try {
            page = existingPage == null
                    ? api.create(config.pages(), merge.body())
                    : api.update(config.pages(), pageId, merge.body());
        } catch (PayloadClient.CmsHttpException e) {
            Path dump = dumpFailedRequest(slug, merge.body());
            throw new IOException(e.getMessage() + " (тело запроса: " + dump.toAbsolutePath() + ")", e);
        }
        pageId = page.get("id").asLong();

        if (existingCampaign == null) {
            campaignBody.put("page", pageId);
            JsonNode created = api.create(config.campaigns(), campaignBody);
            campaignId = created.get("id").asLong();
            if (campaignsCache != null) {
                campaignsCache.add(created);
            }
        } else if (!pageId.equals(relationId(existingCampaign.get("page")))) {
            // Кампания без страницы или со ссылкой на общую страницу → привязываем её собственную
            ObjectNode link = mapper.createObjectNode();
            link.put("page", pageId);
            api.update(config.campaigns(), campaignId, link);
        }

        // 5. Отмечаем в реестре и добавленное, и то, что уже было на странице
        List<Map.Entry<PlannedDoc, String>> done = new ArrayList<>(present);
        for (PlannedBlock b : missing) {
            for (PlannedGroup g : b.groups()) {
                g.documents().forEach(d -> done.add(Map.entry(d, b.tab().anchor())));
            }
        }
        markUploaded(done, pageId);

        return new Result(campaign.title(), existingPage == null && existingCampaign == null ? Outcome.CREATED : Outcome.UPDATED,
                summary + ", загружено файлов: " + uploaded
                        + (own.note().isEmpty() ? "" : ", создана своя страница" + own.note()) + draftNote,
                campaignId, pageId, merge.newBlocks(), docsAdded, uploaded);
    }

    /**
     * Ищет в блоках «Список документов» строки, которые не пройдут проверку при публикации:
     * группа без названия или без документов, документ без наименования.
     */
    static List<String> findIncompleteRows(JsonNode layout) {
        List<String> problems = new ArrayList<>();
        int bi = 0;
        for (JsonNode block : layout) {
            bi++;
            if (!BLOCK_TYPE.equals(block.path("blockType").asText())) {
                continue;
            }
            String where = "Блок " + bi + " «" + label(block) + "»";
            checkDocs(block.path("documents"), where, problems);
            int gi = 0;
            for (JsonNode g : block.path("groups")) {
                gi++;
                String gWhere = where + " › группа " + gi;
                if (g.path("title").asText("").isBlank()) {
                    problems.add(gWhere + ": нет названия группы");
                }
                if (!g.path("documents").isArray() || g.path("documents").isEmpty()) {
                    problems.add(gWhere + " «" + g.path("title").asText("") + "»: нет документов");
                }
                checkDocs(g.path("documents"), gWhere, problems);
            }
        }
        return problems;
    }

    private static void checkDocs(JsonNode docs, String where, List<String> problems) {
        int di = 0;
        for (JsonNode d : docs) {
            di++;
            if (d.path("name").asText("").isBlank()) {
                problems.add(where + " › документ " + di + ": нет наименования");
            }
        }
    }

    private Path dumpFailedRequest(String slug, ObjectNode body) {
        try {
            Path dir = dryRunDir.getParent() == null ? dryRunDir : dryRunDir.getParent().resolve("errors");
            Files.createDirectories(dir);
            Path file = dir.resolve(UrlUtils.sanitizePathSegment(slug, 150) + "-" + System.currentTimeMillis() + ".json");
            mapper.writeValue(file.toFile(), body);
            return file;
        } catch (IOException e) {
            return Path.of("(не удалось сохранить: " + e.getMessage() + ")");
        }
    }

    private void markUploaded(List<Map.Entry<PlannedDoc, String>> docs, Long pageId) throws IOException {
        for (Map.Entry<PlannedDoc, String> e : docs) {
            registry.updatePlacementCmsStatus(e.getKey().source().placement().id(), CmsStatus.UPLOADED,
                    "pages/" + pageId + "#" + e.getValue());
        }
        registry.saveIfDirty();
    }

    private static boolean isOnPage(Set<String> blockKeys, PlannedDoc d, Map<String, Long> mediaBySha) {
        Long mediaId = mediaBySha.get(d.source().document().sha256());
        return (mediaId != null && blockKeys.contains("id:" + mediaId)) || blockKeys.contains("name:" + compareName(d.name()));
    }

    /** Ключи документов страницы по якорям разделов: «id:<медиафайл>» и «name:<название>». */
    private Map<String, Set<String>> pageDocKeys(JsonNode page) {
        Map<String, Set<String>> keysByAnchor = new LinkedHashMap<>();
        if (page != null) {
            for (JsonNode block : page.path("layout")) {
                // Раздел определяем и по названию: «Общая информация» с нестандартным якорем — тот же раздел
                Set<String> keys = keysByAnchor.computeIfAbsent(tabs.sectionOf(block), k -> new HashSet<>());
                collectDocKeys(block.path("documents"), keys);
                block.path("groups").forEach(g -> collectDocKeys(g.path("documents"), keys));
            }
        }
        return keysByAnchor;
    }

    private String pageSlug(PlannedCampaign campaign) {
        return Slugify.slugify(campaign.title()) + "-" + campaign.dates().start().getYear();
    }

    /** Найденная собственная страница кампании (или {@code null}) и пояснение, если ссылка вела на общую страницу. */
    private record OwnPage(JsonNode page, String note) {
    }

    /**
     * Находит собственную страницу кампании. Страница не считается своей, если её заголовок — не название выборов
     * (например, «Общая информация» из «О комиссии») или если на неё ссылаются другие кампании (общая страница).
     * В этих случаях для кампании будет создана новая страница.
     */
    private OwnPage findOwnPage(PlannedCampaign campaign, JsonNode existingCampaign, String slug) throws IOException {
        Long campaignId = existingCampaign == null ? null : existingCampaign.get("id").asLong();
        Long linked = existingCampaign == null ? null : relationId(existingCampaign.get("page"));
        String note = "";
        if (linked != null) {
            JsonNode page = api.findById(config.pages(), linked, 0, true);
            String reason = page == null ? "страница не найдена"
                    : !isCampaignPage(page, campaign.title()) ? "страница «" + page.path("title").asText() + "»"
                    : isSharedPage(linked, campaignId) ? "общая страница нескольких кампаний «" + page.path("title").asText() + "»"
                    : null;
            if (reason == null) {
                return new OwnPage(page, "");
            }
            note = " (вместо ссылки на " + reason + ", id " + linked + ")";
        }
        // Страница могла остаться от прошлого (прерванного) запуска — ищем по нашему слагу
        List<JsonNode> bySlug = api.find(config.pages(), Map.of("where[slug][equals]", slug), 1, 0, true);
        if (!bySlug.isEmpty()) {
            long id = bySlug.getFirst().get("id").asLong();
            if (isCampaignPage(bySlug.getFirst(), campaign.title()) && !isSharedPage(id, campaignId)) {
                return new OwnPage(api.findById(config.pages(), id, 0, true), note);
            }
        }
        return new OwnPage(null, note);
    }

    /** На страницу ссылается какая-то другая кампания. */
    private boolean isSharedPage(long pageId, Long campaignId) throws IOException {
        for (JsonNode c : api.find(config.campaigns(), Map.of("where[page][equals]", String.valueOf(pageId)), 50, 0, false)) {
            if (campaignId == null || c.path("id").asLong() != campaignId) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ сверка реестра с CMS

    /** Итог сверки медиафайлов. */
    public record MediaSyncResult(int totalInCms, int matched, int alreadyKnown, int cleared, int notFound) {
    }

    /** Итог сверки одной кампании. */
    public record SyncResult(String title, Long pageId, int inCms, int pending, int changed, String note) {
    }

    /**
     * Находит в «Медиафайлах» CMS уже загруженные файлы (в том числе загруженные вручную) по имени файла
     * и размеру и записывает их ID в реестр. ID, которых в CMS больше нет, из реестра убираются.
     * В CMS ничего не меняется.
     */
    public MediaSyncResult syncMedia() throws IOException {
        List<JsonNode> all = api.findAll(config.media(), Map.of(), 0);
        Map<String, List<JsonNode>> byName = new LinkedHashMap<>();
        Set<Long> ids = new HashSet<>();
        for (JsonNode m : all) {
            ids.add(m.path("id").asLong());
            byName.computeIfAbsent(baseFileName(m.path("filename").asText("")), k -> new ArrayList<>()).add(m);
        }

        int matched = 0;
        int known = 0;
        int cleared = 0;
        int notFound = 0;
        for (DocumentRecord doc : registry.getAllDocuments()) {
            if (doc.cmsMediaId() != null && ids.contains(doc.cmsMediaId())) {
                known++;
                continue;
            }
            Long found = null;
            for (JsonNode m : byName.getOrDefault(baseFileName(uploadFileName(doc)), List.of())) {
                if (m.path("filesize").asLong(-1) == doc.sizeBytes()) {
                    found = m.path("id").asLong();
                    break;
                }
            }
            if (found != null) {
                registry.setCmsMediaId(doc.sha256(), found);
                matched++;
            } else {
                if (doc.cmsMediaId() != null) {
                    registry.setCmsMediaId(doc.sha256(), null);
                    cleared++;
                }
                notFound++;
            }
        }
        registry.saveIfDirty();
        return new MediaSyncResult(all.size(), matched, known, cleared, notFound);
    }

    /**
     * Пересчитывает статусы мест публикации кампании по фактическому содержимому её страницы в CMS:
     * документ считается заведённым, если на странице есть его файл (по ID медиафайла) или документ
     * с тем же названием. Всё, чего на странице нет, возвращается в {@code PENDING}. В CMS ничего не меняется.
     * Перед вызовом стоит выполнить {@link #syncMedia()}.
     */
    public SyncResult syncElection(String electionUrl) {
        List<RegistryStore.PlacedDocument> placements = registry.getElectionPlacementsOrdered(electionUrl);
        if (placements.isEmpty()) {
            return new SyncResult(electionUrl, null, 0, 0, 0, "в реестре нет документов");
        }
        PlannedCampaign campaign = planCampaign(placements);
        try {
            OwnPage own = findOwnPage(campaign, findCampaign(campaign), pageSlug(campaign));
            JsonNode page = own.page();
            String note = page == null ? "собственная страница кампании в CMS не найдена" + own.note() : "";
            Long pageId = page == null ? null : page.path("id").asLong();

            Map<String, Set<String>> keysByAnchor = pageDocKeys(page);

            int inCms = 0;
            int pending = 0;
            int changed = 0;
            for (RegistryStore.PlacedDocument pd : placements) {
                Placement p = pd.placement();
                String anchor = tabs.resolve(p.sectionTab()).anchor();
                Long mediaId = pd.document().cmsMediaId();
                List<String> keys = new ArrayList<>();
                if (mediaId != null) {
                    keys.add("id:" + mediaId);
                }
                keys.add("name:" + compareName(documentName(pd)));

                String foundAnchor = null;
                if (keysByAnchor.getOrDefault(anchor, Set.of()).stream().anyMatch(keys::contains)) {
                    foundAnchor = anchor;
                } else {
                    for (Map.Entry<String, Set<String>> e : keysByAnchor.entrySet()) {
                        if (e.getValue().stream().anyMatch(keys::contains)) {
                            foundAnchor = e.getKey();
                            break;
                        }
                    }
                }

                CmsStatus status = foundAnchor != null ? CmsStatus.UPLOADED : CmsStatus.PENDING;
                String cmsId = foundAnchor != null ? "pages/" + pageId + "#" + foundAnchor : null;
                if (status == CmsStatus.UPLOADED) {
                    inCms++;
                } else {
                    pending++;
                }
                if (p.cmsStatus() != status || !java.util.Objects.equals(p.cmsId(), cmsId)) {
                    registry.updatePlacementCmsStatus(p.id(), status, cmsId);
                    changed++;
                }
            }
            registry.saveIfDirty();
            return new SyncResult(campaign.title(), pageId, inCms, pending, changed, note);
        } catch (Exception e) {
            return new SyncResult(campaign.title(), null, 0, 0, 0, "ошибка: " + e.getMessage());
        }
    }

    private static void collectDocKeys(JsonNode docs, Set<String> keys) {
        for (JsonNode d : docs) {
            Long id = relationId(d.get("file"));
            if (id != null) {
                keys.add("id:" + id);
            }
            String name = d.path("name").asText("");
            if (!name.isBlank()) {
                keys.add("name:" + compareName(name));
            }
        }
    }

    /** Название для сравнения: без регистра, кавычек, «ё» и лишних пробелов. */
    static String compareName(String s) {
        return clean(s).toLowerCase(Locale.ROOT).replace('ё', 'е')
                .replaceAll("[\"«»“”„'’]", "").replaceAll("\\s+", " ").replaceAll("[.\\s]+$", "").trim();
    }

    /** Имя файла без суффикса, который Payload добавляет к дублям: «doc-1.pdf» → «doc.pdf». */
    static String baseFileName(String fileName) {
        return fileName.toLowerCase(Locale.ROOT).replaceAll("-\\d+(\\.[^.]+)$", "$1");
    }

    // ------------------------------------------------------------------ дубли разделов

    /** Итог проверки одной страницы на дубли разделов. */
    public record DedupResult(long pageId, String pageTitle, List<String> actions) {
        public boolean changed() {
            return !actions.isEmpty();
        }
    }

    /**
     * Проверяет собственные страницы всех кампаний CMS на повторяющиеся разделы (блоки «Список документов»
     * одного раздела, например два «Общая информация») и повторяющиеся пункты навигации.
     * Оставляется блок со стандартным якорем ({@code general-info} и т.п.), документы из дублей, которых в нём нет,
     * переносятся в него, дубли удаляются. Общие страницы (не названные как выборы или с несколькими кампаниями)
     * не трогаются.
     *
     * @param apply {@code false} — только показать, что будет сделано
     */
    public List<DedupResult> dedupeCampaignPages(boolean apply) throws IOException {
        List<JsonNode> campaigns = api.findAll(config.campaigns(), Map.of(), 0);
        Map<Long, List<JsonNode>> byPage = new LinkedHashMap<>();
        for (JsonNode c : campaigns) {
            Long pid = relationId(c.get("page"));
            if (pid != null) {
                byPage.computeIfAbsent(pid, k -> new ArrayList<>()).add(c);
            }
        }
        Set<Long> pageIds = new LinkedHashSet<>();
        for (Map.Entry<Long, List<JsonNode>> e : byPage.entrySet()) {
            if (e.getValue().size() == 1) {
                pageIds.add(e.getKey());
            }
        }
        // Страницы, созданные этой программой, ищем и по слагу (на случай, если кампания ещё не перепривязана)
        for (RegistryStore.ElectionSummary s : registry.getElectionSummaries()) {
            List<RegistryStore.PlacedDocument> pl = registry.getElectionPlacementsOrdered(s.electionUrl());
            if (!pl.isEmpty()) {
                PlannedCampaign pc = planCampaign(pl);
                api.find(config.pages(), Map.of("where[slug][equals]", pageSlug(pc)), 1, 0, true)
                        .forEach(p -> {
                            long id = p.path("id").asLong();
                            if (!byPage.containsKey(id) || byPage.get(id).size() == 1) {
                                pageIds.add(id);
                            }
                        });
            }
        }

        List<DedupResult> results = new ArrayList<>();
        for (Long pageId : pageIds) {
            JsonNode page = api.findById(config.pages(), pageId, 0, true);
            if (page == null) {
                continue;
            }
            List<JsonNode> owners = byPage.getOrDefault(pageId, List.of());
            String ownerTitle = owners.isEmpty() ? page.path("title").asText() : owners.getFirst().path("title").asText();
            if (!isCampaignPage(page, ownerTitle)) {
                continue; // общая страница («Общая информация» из «О комиссии» и т.п.) — не трогаем
            }
            List<String> actions = new ArrayList<>();
            ObjectNode body = dedupePage(page, actions);
            if (!actions.isEmpty() && apply) {
                api.update(config.pages(), pageId, body);
            }
            results.add(new DedupResult(pageId, page.path("title").asText(), actions));
        }
        return results;
    }

    /**
     * Убирает повторяющиеся разделы и пункты навигации на одной странице. Возвращает тело запроса
     * ({@code anchorNav}, {@code layout}, {@code _status}); список действий пополняется описаниями изменений.
     */
    ObjectNode dedupePage(JsonNode page, List<String> actions) {
        ObjectNode body = mapper.createObjectNode();
        ArrayNode layout = body.putArray("layout");
        Map<String, ObjectNode> keeperBySection = new LinkedHashMap<>();
        Map<String, Integer> keeperIndex = new LinkedHashMap<>();
        Map<String, List<Integer>> blocksBySection = new LinkedHashMap<>();
        List<JsonNode> blocks = new ArrayList<>();
        page.path("layout").forEach(blocks::add);

        // 1. Для каждого раздела выбираем блок, который остаётся: со стандартным якорем, иначе первый
        for (int i = 0; i < blocks.size(); i++) {
            if (BLOCK_TYPE.equals(blocks.get(i).path("blockType").asText())) {
                blocksBySection.computeIfAbsent(tabs.sectionOf(blocks.get(i)), k -> new ArrayList<>()).add(i);
            }
        }
        for (Map.Entry<String, List<Integer>> e : blocksBySection.entrySet()) {
            int idx = e.getValue().stream()
                    .filter(i -> e.getKey().equals(blocks.get(i).path("anchor").asText()))
                    .findFirst().orElse(e.getValue().getFirst());
            ObjectNode keeper = (ObjectNode) blocks.get(idx).deepCopy();
            if (e.getValue().size() > 1 && tabs.anchors().contains(e.getKey()) && !e.getKey().equals(keeper.path("anchor").asText())) {
                actions.add("якорь раздела «" + label(keeper) + "» #" + keeper.path("anchor").asText() + " → #" + e.getKey());
                keeper.put("anchor", e.getKey());
            }
            keeperBySection.put(e.getKey(), keeper);
            keeperIndex.put(e.getKey(), idx);
        }

        // 2. Собираем layout: прочие блоки и оставляемые — на местах первого появления раздела, дубли убираем
        Set<String> placed = new HashSet<>();
        for (int i = 0; i < blocks.size(); i++) {
            JsonNode b = blocks.get(i);
            if (!BLOCK_TYPE.equals(b.path("blockType").asText())) {
                layout.add(b.deepCopy());
                continue;
            }
            String section = tabs.sectionOf(b);
            ObjectNode keeper = keeperBySection.get(section);
            if (placed.add(section)) {
                layout.add(keeper);
            }
            if (keeperIndex.get(section) == i) {
                continue;
            }
            int moved = moveMissingDocs(b, keeper);
            actions.add("удалён дубль раздела «" + label(b) + "» #" + b.path("anchor").asText()
                    + (moved > 0 ? ", перенесено документов в основной блок: " + moved : ", все документы уже были в основном блоке"));
        }

        // 3. Навигация: по одному пункту на раздел, якорь — как у оставленного блока
        ArrayNode nav = body.putArray("anchorNav");
        Set<String> navSections = new HashSet<>();
        for (JsonNode n : page.path("anchorNav")) {
            String section = tabs.sectionOfNav(n);
            if (!navSections.add(section)) {
                actions.add("удалён повторный пункт навигации «" + n.path("label").asText() + "» #" + n.path("anchor").asText());
                continue;
            }
            ObjectNode item = (ObjectNode) n.deepCopy();
            ObjectNode keeper = keeperBySection.get(section);
            if (keeper != null && !keeper.path("anchor").asText().equals(item.path("anchor").asText())) {
                actions.add("пункт навигации «" + item.path("label").asText() + "» #" + item.path("anchor").asText()
                        + " → #" + keeper.path("anchor").asText());
                item.put("anchor", keeper.path("anchor").asText());
            }
            nav.add(item);
        }
        body.put("_status", config.publish() ? "published" : "draft");
        return body;
    }

    /** Переносит из дубля в основной блок документы, которых там нет (по ID файла или названию). */
    private int moveMissingDocs(JsonNode dup, ObjectNode keeper) {
        Set<String> keys = new HashSet<>();
        collectDocKeys(keeper.path("documents"), keys);
        keeper.path("groups").forEach(g -> collectDocKeys(g.path("documents"), keys));

        ArrayNode groups = keeper.has("groups") && keeper.get("groups").isArray()
                ? (ArrayNode) keeper.get("groups") : keeper.putArray("groups");
        int moved = 0;
        List<JsonNode[]> pairs = new ArrayList<>(); // [группа-источник, документ]
        dup.path("groups").forEach(g -> g.path("documents").forEach(d -> pairs.add(new JsonNode[]{g, d})));
        dup.path("documents").forEach(d -> pairs.add(new JsonNode[]{null, d}));
        for (JsonNode[] pair : pairs) {
            JsonNode d = pair[1];
            Set<String> docKeys = new HashSet<>();
            collectDocKeys(mapper.createArrayNode().add(d.deepCopy()), docKeys);
            if (docKeys.stream().anyMatch(keys::contains)) {
                continue;
            }
            String groupTitle = pair[0] != null ? pair[0].path("title").asText("") : "";
            if (groupTitle.isBlank()) {
                groupTitle = d.path("name").asText("Документы");
            }
            ObjectNode target = null;
            for (JsonNode g : groups) {
                if (compareName(g.path("title").asText()).equals(compareName(groupTitle))) {
                    target = (ObjectNode) g;
                    break;
                }
            }
            if (target == null) {
                target = groups.addObject();
                target.put("title", groupTitle);
                target.putArray("documents");
            }
            ObjectNode copy = (ObjectNode) d.deepCopy();
            copy.remove("id"); // строке массива Payload выдаст новый ID
            ((ArrayNode) target.get("documents")).add(copy);
            keys.addAll(docKeys);
            moved++;
        }
        return moved;
    }

    private static String label(JsonNode block) {
        for (String f : new String[]{"subtitle", "blockName", "title"}) {
            String v = block.path(f).asText("");
            if (!v.isBlank()) {
                return v;
            }
        }
        return "без названия";
    }

    // ------------------------------------------------------------------ исправление названий «.DOC»/«.PDF»

    /** Одна замена названия документа на странице CMS. */
    public record NameFix(long pageId, String pageTitle, String section, String oldName, String newName, Long mediaId) {
    }

    /** Итог поиска замен: сами замены и документы, для которых настоящее название в реестре не найдено. */
    public record NameFixReport(List<NameFix> fixes, List<String> unresolved) {
    }

    /**
     * Находит на страницах кампаний документы с названиями вида «.DOC», «.PDF» (так ссылки подписаны на старом сайте)
     * и подставляет настоящие названия из реестра (берутся из текста рядом со ссылкой при сканировании).
     * Документ сопоставляется по ID медиафайла. Подпись (alt) таких медиафайлов тоже исправляется.
     *
     * @param electionUrls кампании для проверки
     * @param apply        {@code false} — только показать замены
     */
    public NameFixReport fixGenericNames(List<String> electionUrls, boolean apply) throws IOException {
        List<NameFix> fixes = new ArrayList<>();
        List<String> unresolved = new ArrayList<>();
        Set<Long> seenPages = new HashSet<>();
        for (String url : electionUrls) {
            List<RegistryStore.PlacedDocument> placements = registry.getElectionPlacementsOrdered(url);
            if (placements.isEmpty()) {
                continue;
            }
            PlannedCampaign campaign = planCampaign(placements);
            JsonNode page = findOwnPage(campaign, findCampaign(campaign), pageSlug(campaign)).page();
            if (page == null || !seenPages.add(page.path("id").asLong())) {
                continue;
            }
            long pageId = page.path("id").asLong();

            Map<Long, List<RegistryStore.PlacedDocument>> byMedia = new LinkedHashMap<>();
            for (RegistryStore.PlacedDocument pd : placements) {
                if (pd.document().cmsMediaId() != null) {
                    byMedia.computeIfAbsent(pd.document().cmsMediaId(), k -> new ArrayList<>()).add(pd);
                }
            }

            ObjectNode body = mapper.createObjectNode();
            body.set("anchorNav", page.path("anchorNav").deepCopy());
            ArrayNode layout = body.putArray("layout");
            List<NameFix> pageFixes = new ArrayList<>();
            for (JsonNode b : page.path("layout")) {
                ObjectNode block = (ObjectNode) b.deepCopy();
                layout.add(block);
                if (!BLOCK_TYPE.equals(block.path("blockType").asText())) {
                    continue;
                }
                String section = tabs.sectionOf(block);
                List<JsonNode> docs = new ArrayList<>();
                block.path("documents").forEach(docs::add);
                block.path("groups").forEach(g -> g.path("documents").forEach(docs::add));
                for (JsonNode d : docs) {
                    String name = d.path("name").asText("");
                    if (!com.agdt.cmsparser.RecGovScraper.isGenericLinkText(name)) {
                        continue;
                    }
                    Long mediaId = relationId(d.get("file"));
                    String newName = mediaId == null ? null : resolveName(byMedia.get(mediaId), section);
                    if (newName == null) {
                        unresolved.add("«" + page.path("title").asText() + "» › " + label(block) + ": «" + name
                                + "» (файл " + (mediaId == null ? "нет" : mediaId) + ") — в реестре нет названия");
                        continue;
                    }
                    ((ObjectNode) d).put("name", newName);
                    pageFixes.add(new NameFix(pageId, page.path("title").asText(), label(block), name, newName, mediaId));
                }
            }
            fixes.addAll(pageFixes);

            if (apply && !pageFixes.isEmpty()) {
                boolean publish = config.publish() && findIncompleteRows(layout).isEmpty()
                        && "published".equals(page.path("_status").asText("published"));
                body.put("_status", publish ? "published" : "draft");
                api.update(config.pages(), pageId, body);
                for (NameFix f : pageFixes) {
                    fixMediaAlt(f.mediaId(), f.newName());
                }
            }
        }
        return new NameFixReport(fixes, unresolved);
    }

    /** Название из реестра для файла: предпочтительно из того же раздела; только «настоящее» (не «.DOC»). */
    private String resolveName(List<RegistryStore.PlacedDocument> candidates, String section) {
        if (candidates == null) {
            return null;
        }
        List<RegistryStore.PlacedDocument> ordered = new ArrayList<>(candidates);
        ordered.sort((a, b) -> Boolean.compare(
                !tabs.resolve(a.placement().sectionTab()).anchor().equals(section),
                !tabs.resolve(b.placement().sectionTab()).anchor().equals(section)));
        for (RegistryStore.PlacedDocument pd : ordered) {
            String name = documentName(pd);
            if (!com.agdt.cmsparser.RecGovScraper.isGenericLinkText(name)) {
                return name;
            }
        }
        return null;
    }

    private void fixMediaAlt(Long mediaId, String alt) throws IOException {
        if (mediaId == null || mediaId <= 0) {
            return;
        }
        JsonNode media = api.findById(config.media(), mediaId, 0, false);
        if (media != null && com.agdt.cmsparser.RecGovScraper.isGenericLinkText(media.path("alt").asText(""))) {
            ObjectNode patch = mapper.createObjectNode();
            patch.put("alt", alt);
            api.update(config.media(), mediaId, patch);
        }
    }

    // ------------------------------------------------------------------ тела запросов

    /** Тело запроса страницы и сколько разделов добавлено/дополнено. */
    record PageMerge(ObjectNode body, int newBlocks, int extendedBlocks) {
    }

    /**
     * Строит тело страницы. Для новой страницы — заголовок, навигация и блоки документов (без шапки и прочих блоков).
     * Для существующей — всё, что на ней есть, плюс недостающие документы: в существующий раздел дописываются
     * в группу с тем же названием (или новой группой), отсутствующие разделы добавляются в конец.
     */
    PageMerge buildPageBody(PlannedCampaign campaign, List<PlannedBlock> missing, Map<String, Long> mediaBySha,
                            JsonNode existingPage, String slug) {
        ObjectNode body = mapper.createObjectNode();
        ArrayNode nav = body.putArray("anchorNav");
        ArrayNode layout = body.putArray("layout");

        if (existingPage == null) {
            body.put("title", campaign.title());
            ObjectNode hero = body.putObject("pageHero");
            hero.put("variant", "none");
            hero.putArray("breadcrumbs");
            body.putArray("displayModes").add(config.displayModeId());
            body.put("publishedAt", Instant.now().toString());
            body.put("slug", slug);
            body.put("generateSlug", false);
        } else {
            existingPage.path("anchorNav").forEach(n -> nav.add(n.deepCopy()));
            existingPage.path("layout").forEach(b -> layout.add(b.deepCopy()));
        }

        Set<String> navAnchors = new HashSet<>();
        nav.forEach(n -> navAnchors.add(tabs.sectionOfNav(n)));
        int newBlocks = 0;
        int extended = 0;
        for (PlannedBlock b : missing) {
            if (navAnchors.add(b.tab().anchor())) {
                ObjectNode item = nav.addObject();
                item.put("anchor", b.tab().anchor());
                item.put("label", b.tab().label());
            }
            ObjectNode existingBlock = null;
            for (JsonNode blk : layout) {
                if (BLOCK_TYPE.equals(blk.path("blockType").asText()) && b.tab().anchor().equals(tabs.sectionOf(blk))) {
                    existingBlock = (ObjectNode) blk;
                    break;
                }
            }
            if (existingBlock == null) {
                layout.add(buildBlock(b, mediaBySha));
                newBlocks++;
            } else {
                appendToBlock(existingBlock, b, mediaBySha);
                extended++;
            }
        }
        body.put("_status", config.publish() ? "published" : "draft");
        return new PageMerge(body, newBlocks, extended);
    }

    /** Дописывает недостающие документы в существующий раздел, не меняя того, что уже заведено. */
    private void appendToBlock(ObjectNode block, PlannedBlock b, Map<String, Long> mediaBySha) {
        if (!"groups".equals(block.path("layout").asText("groups"))) {
            // Раздел «Без групп» — документы идут общим списком
            ArrayNode docs = block.has("documents") && block.get("documents").isArray()
                    ? (ArrayNode) block.get("documents") : block.putArray("documents");
            b.groups().forEach(g -> g.documents().forEach(d -> addDoc(docs, d, mediaBySha)));
            return;
        }
        ArrayNode groups = block.has("groups") && block.get("groups").isArray()
                ? (ArrayNode) block.get("groups") : block.putArray("groups");
        for (PlannedGroup g : b.groups()) {
            ObjectNode target = null;
            for (JsonNode existing : groups) {
                if (compareName(existing.path("title").asText()).equals(compareName(g.title()))) {
                    target = (ObjectNode) existing;
                    break;
                }
            }
            if (target == null) {
                target = groups.addObject();
                target.put("title", g.title());
            }
            ArrayNode docs = target.has("documents") && target.get("documents").isArray()
                    ? (ArrayNode) target.get("documents") : target.putArray("documents");
            g.documents().forEach(d -> addDoc(docs, d, mediaBySha));
        }
    }

    private static void addDoc(ArrayNode docs, PlannedDoc d, Map<String, Long> mediaBySha) {
        ObjectNode doc = docs.addObject();
        doc.put("name", d.name());
        doc.put("file", mediaBySha.get(d.source().document().sha256()));
    }

    private ObjectNode buildBlock(PlannedBlock b, Map<String, Long> mediaBySha) {
        ObjectNode block = mapper.createObjectNode();
        block.put("blockType", BLOCK_TYPE);
        block.put("blockName", b.tab().label());
        block.put("anchor", b.tab().anchor());
        block.put("layout", "groups");
        block.putNull("title");
        block.put("subtitle", b.tab().label());
        block.putNull("text");
        block.putArray("documents");
        ArrayNode groups = block.putArray("groups");
        for (PlannedGroup g : b.groups()) {
            ObjectNode group = groups.addObject();
            group.put("title", g.title());
            ArrayNode docs = group.putArray("documents");
            for (PlannedDoc d : g.documents()) {
                ObjectNode doc = docs.addObject();
                doc.put("name", d.name());
                doc.put("file", mediaBySha.get(d.source().document().sha256()));
            }
        }
        return block;
    }

    ObjectNode buildCampaignBody(PlannedCampaign campaign) throws IOException {
        ObjectNode body = mapper.createObjectNode();
        body.put("title", campaign.title());
        body.put("date", DateLabelParser.toCmsDate(campaign.dates().start()));
        if (campaign.dates().end() == null) {
            body.putNull("dateEnd");
        } else {
            body.put("dateEnd", DateLabelParser.toCmsDate(campaign.dates().end()));
        }
        body.put("dateLabel", campaign.dateLabel());
        body.putArray("stages");
        Long typeId = api == null ? null : findEventType(campaign.title());
        if (typeId == null) {
            if (api != null) {
                throw new IOException("Не найден «Тип события» для «" + campaign.title()
                        + "» — создайте его в CMS («Типы событий») и повторите");
            }
            body.putNull("type");
        } else {
            body.put("type", typeId);
        }
        return body;
    }

    // ------------------------------------------------------------------ поиск в CMS

    private JsonNode findCampaign(PlannedCampaign campaign) throws IOException {
        // Кампаний немного — берём все и сравниваем названия сами: фильтр API не прощает
        // неразрывных пробелов, лишних пробелов и разницы в регистре
        if (campaignsCache == null) {
            campaignsCache = new ArrayList<>(api.findAll(config.campaigns(), Map.of(), 0));
        }
        String title = normalizeTitle(campaign.title());
        int year = campaign.dates().start().getYear();
        List<JsonNode> sameTitle = new ArrayList<>();
        List<JsonNode> sameYear = new ArrayList<>();
        for (JsonNode c : campaignsCache) {
            if (!normalizeTitle(c.path("title").asText("")).equals(title)) {
                continue;
            }
            sameTitle.add(c);
            if (c.path("date").asText("").startsWith(year + "-")) {
                sameYear.add(c);
            }
        }
        if (sameYear.size() > 1) {
            throw new IOException("В CMS несколько кампаний «" + campaign.title() + "» за " + year + " — уберите дубль");
        }
        if (sameYear.size() == 1) {
            return sameYear.getFirst();
        }
        // Дата в CMS могла быть заведена иначе — берём по названию, если оно уникально
        return sameTitle.size() == 1 ? sameTitle.getFirst() : null;
    }

    private Long findEventType(String title) throws IOException {
        if (eventTypesCache == null) {
            eventTypesCache = loadEventTypes();
        }
        String t = normalizeTitle(title);
        JsonNode best = null;
        for (JsonNode type : eventTypesCache) {
            String name = normalizeTitle(type.path("name").asText(""));
            if (name.equals(t)) {
                return type.get("id").asLong();
            }
            if (!name.isEmpty() && t.startsWith(name)
                    && (best == null || name.length() > normalizeTitle(best.path("name").asText("")).length())) {
                best = type;
            }
        }
        return best == null ? null : best.get("id").asLong();
    }

    /**
     * Загружает типы событий. Если коллекции с заданным в настройках слагом нет (404),
     * ищет её среди доступных коллекций по слову «type» в слаге.
     */
    private List<JsonNode> loadEventTypes() throws IOException {
        try {
            return api.findAll(config.eventTypes(), Map.of(), 0);
        } catch (PayloadClient.CmsHttpException e) {
            if (e.status() != 404) {
                throw e;
            }
        }
        List<String> candidates = api.collectionSlugs().stream()
                .filter(sl -> sl.toLowerCase(Locale.ROOT).contains("type"))
                .filter(sl -> !sl.startsWith("payload-"))
                .toList();
        for (String slug : candidates) {
            List<JsonNode> docs = api.findAll(slug, Map.of(), 0);
            if (!docs.isEmpty() && docs.getFirst().has("name")) {
                out.printf("  [i] Коллекция «Типы событий» найдена: %s (укажите cms.collection.eventTypes=%s в cms.properties)%n",
                        slug, slug);
                return docs;
            }
        }
        throw new IOException("Не найдена коллекция «Типы событий» (пробовали «" + config.eventTypes() + "» и " + candidates
                + "). Откройте её в админке и укажите слаг из адреса в cms.properties: cms.collection.eventTypes=…");
    }

    private Long findExistingMedia(DocumentRecord doc) throws IOException {
        if (doc.cmsMediaId() != null && doc.cmsMediaId() > 0) {
            return doc.cmsMediaId();
        }
        if (api == null) {
            return null;
        }
        String name = uploadFileName(doc);
        List<JsonNode> found = api.find(config.media(), Map.of("where[filename][equals]", name), 5, 0, false);
        for (JsonNode m : found) {
            if (m.path("filesize").asLong(-1) == doc.sizeBytes()) {
                long id = m.get("id").asLong();
                registry.setCmsMediaId(doc.sha256(), id);
                return id;
            }
        }
        return null;
    }

    private Long uploadMedia(DocumentRecord doc, String alt) throws IOException {
        Path file = files.resolveLocalPath(doc.localPath());
        if (!Files.isRegularFile(file)) {
            throw new IOException("Нет файла на диске: " + doc.localPath() + " (пункт 8 меню восстановит его)");
        }
        ObjectNode data = mapper.createObjectNode();
        data.put("alt", alt);
        data.put("folder", config.mediaFolderId());
        String name = uploadFileName(doc);
        out.printf("    ↑ %s (%d КБ)%n", name, Math.max(1, doc.sizeBytes() / 1024));
        JsonNode media = api.upload(config.media(), file, name, doc.contentType(), data);
        long id = media.get("id").asLong();
        registry.setCmsMediaId(doc.sha256(), id);
        registry.save(); // чтобы при сбое повторный запуск не загрузил файл второй раз
        return id;
    }

    /** Имя файла как на старом сайте (последний сегмент URL), как и при ручном переносе. */
    static String uploadFileName(DocumentRecord doc) {
        String fromUrl = UrlUtils.extractFileNameFromUrl(doc.url());
        try {
            fromUrl = URLDecoder.decode(fromUrl, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
        }
        String name = UrlUtils.sanitizeFileName(fromUrl, 120);
        return name.contains(".") ? name : doc.fileName();
    }

    private Path writeDryRun(PlannedCampaign campaign, String slug, JsonNode existingCampaign, JsonNode existingPage,
                             ObjectNode pageBody, ObjectNode campaignBody, List<String> toUpload) throws IOException {
        Files.createDirectories(dryRunDir);
        ObjectNode plan = mapper.createObjectNode();
        plan.put("oldSiteUrl", campaign.electionUrl());
        plan.put("campaignAction", existingCampaign == null ? "create" : "use existing id " + existingCampaign.get("id").asText());
        plan.put("pageAction", existingPage == null ? "create" : "append blocks to id " + existingPage.get("id").asText());
        ArrayNode up = plan.putArray("mediaToUpload");
        toUpload.forEach(up::add);
        plan.put("note", "Отрицательные file-ID — заглушки файлов, которые будут загружены");
        if (campaignBody != null) {
            plan.set("campaign", campaignBody);
        }
        plan.set("page", pageBody);
        Path file = dryRunDir.resolve(UrlUtils.sanitizePathSegment(slug, 150) + ".json");
        mapper.writeValue(file.toFile(), plan);
        return file;
    }

    // ------------------------------------------------------------------ утилиты

    /**
     * Страница принадлежит кампании, только если её заголовок — название выборов
     * (допускается дополнение после него, например дата: «Выборы Президента Республики Беларусь 26.01.2025»).
     */
    static boolean isCampaignPage(JsonNode page, String campaignTitle) {
        String pageTitle = normalizeTitle(page.path("title").asText(""));
        String title = normalizeTitle(campaignTitle);
        return !title.isEmpty() && (pageTitle.equals(title) || pageTitle.startsWith(title + " "));
    }

    private static String normalizeTitle(String s) {
        return clean(s).toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    private static Long relationId(JsonNode rel) {
        if (rel == null || rel.isNull() || rel.isMissingNode()) {
            return null;
        }
        if (rel.isNumber()) {
            return rel.asLong();
        }
        JsonNode id = rel.get("id");
        return id == null || id.isNull() ? null : id.asLong();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
    }
}
