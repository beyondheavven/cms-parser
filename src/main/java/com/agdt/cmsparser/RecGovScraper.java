package com.agdt.cmsparser;

import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Парсер сайта ЦИК РБ: обходит календарь выборов, карточки отдельных кампаний
 * и AJAX-вкладки ({@code getitems(...)}) для сбора всех ссылок на документы.
 */
public class RecGovScraper {

    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int TIMEOUT_MS = 20_000;
    private static final int MAX_RETRIES = 3;
    private static final long REQUEST_DELAY_MS = 250;

    private static final Pattern GET_ITEMS_PATTERN = Pattern.compile(
            "getitems\\s*\\(\\s*'([^']*)'\\s*,\\s*'([^']*)'\\s*,\\s*'([^']*)'\\s*,\\s*'([^']*)'\\s*,\\s*'([^']*)'\\s*\\)"
    );

    private static final Set<String> NON_HTML_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "svg", "webp", "ico",
            "mp4", "avi", "mov", "mkv", "webm", "mp3", "wav",
            "css", "js", "woff", "woff2", "ttf", "eot"
    );

    /** Разделитель частей ключа «url | вкладка | пункт» — символ, который не встречается в тексте страниц. */
    private static final char KEY_SEPARATOR = '\u0001';

    private static final String ITEM_BOX = ".event_item_box";
    private static final String ITEM_TITLE = ".with_hidden_text";

    private final Set<String> docExtensions;

    /**
     * Создаёт парсер с набором поддерживаемых расширений документов.
     */
    public RecGovScraper(Set<String> docExtensions) {
        this.docExtensions = docExtensions;
    }

    /**
     * Загружает страницу календаря выборов и извлекает список всех избирательных кампаний.
     */
    public List<ElectionInfo> fetchElections(String scheduleUrl) throws IOException {
        Document doc = fetchDocument(scheduleUrl);
        Map<String, ElectionInfo> byUrl = new LinkedHashMap<>();

        Elements rows = doc.select("#sort_table tbody tr");
        for (Element row : rows) {
            Element link = row.selectFirst("td:nth-child(3) a[href]");
            if (link == null) {
                link = row.selectFirst("a[href*=/election-schedule-ru/view/]");
            }
            if (link == null) {
                continue;
            }
            String url = UrlUtils.normalizeUrl(link.absUrl("href"));
            if (url.isEmpty()) {
                continue;
            }
            String year = cleanText(row.selectFirst("td:nth-child(1)"));
            String date = cleanText(row.selectFirst("td:nth-child(2)"));
            String title = cleanText(link);
            byUrl.putIfAbsent(url, new ElectionInfo(year, date, title, url));
        }

        // Резервный поиск ссылок, если структура таблицы на странице изменится
        if (byUrl.isEmpty()) {
            for (Element link : doc.select("a[href*=/election-schedule-ru/view/]")) {
                String url = UrlUtils.normalizeUrl(link.absUrl("href"));
                if (!url.isEmpty()) {
                    byUrl.putIfAbsent(url, new ElectionInfo("", "", cleanText(link), url));
                }
            }
        }

        return new ArrayList<>(byUrl.values());
    }

    /**
     * Собирает все ссылки на документы со страницы конкретных выборов,
     * включая все вкладки {@code getitems(...)} и вложенные страницы на 1 уровень вглубь.
     * Если один файл опубликован в нескольких вкладках/пунктах, он возвращается для каждого места.
     */
    public List<DiscoveredDocument> discoverDocumentsForElection(ElectionInfo election) throws IOException {
        Document electionDoc = fetchDocument(election.url());
        Map<String, DiscoveredDocument> discovered = new LinkedHashMap<>();
        Set<String> visitedSubpages = new HashSet<>();
        visitedSubpages.add(election.url());

        // 1. Проверяем прямые ссылки в основном контенте страницы (исключая шапку, подвал и меню)
        Element mainEl = electionDoc.selectFirst("main");
        if (mainEl != null) {
            Element mainClone = mainEl.clone();
            mainClone.select("header, footer, nav, .nav-pills, .taxonomy").remove();
            collectLinksFromContainer(mainClone, null, election, "Основное", "", discovered, visitedSubpages, true);
        }

        // 2. Собираем все AJAX-вызовы из вкладок и встроенных скриптов
        Map<String, AjaxCall> ajaxCalls = extractAjaxCalls(electionDoc);
        int tabIndex = 0;
        for (AjaxCall call : ajaxCalls.values()) {
            tabIndex++;
            System.out.printf("  Сканирую вкладку [%d/%d]: %s%n",
                    tabIndex, ajaxCalls.size(), call.sectionTab());
            String ajaxUrl = call.buildRequestUrl();
            try {
                Document fragment = fetchDocument(ajaxUrl);
                collectFromAjaxFragment(fragment, election, call.sectionTab(), discovered, visitedSubpages);
            } catch (IOException e) {
                System.err.printf("  [WARN] Не удалось загрузить вкладку '%s' (%s): %s%n",
                        call.sectionTab(), ajaxUrl, e.getMessage());
            }
        }

        return new ArrayList<>(discovered.values());
    }

    /**
     * Извлекает уникальные вызовы {@code getitems(...)} из кнопок вкладок и тегов {@code <script>}.
     */
    private Map<String, AjaxCall> extractAjaxCalls(Document electionDoc) {
        Map<String, AjaxCall> calls = new LinkedHashMap<>();

        // Вкладки-пилюли с читаемыми названиями разделов
        for (Element pill : electionDoc.select("ul.nav.nav-pills a[onclick]")) {
            String onclick = pill.attr("onclick");
            Matcher m = GET_ITEMS_PATTERN.matcher(onclick);
            while (m.find()) {
                String tabTitle = cleanText(pill);
                AjaxCall call = new AjaxCall(
                        m.group(1), m.group(2), m.group(3), m.group(4), m.group(5),
                        tabTitle.isEmpty() ? "Раздел" : tabTitle
                );
                calls.putIfAbsent(call.key(), call);
            }
        }

        // Встроенный скрипт внизу страницы (нужен для страниц без вкладок или вкладки по умолчанию)
        for (Element script : electionDoc.select("script")) {
            String body = script.data();
            if (!body.contains("getitems")) {
                continue;
            }
            Matcher m = GET_ITEMS_PATTERN.matcher(body);
            while (m.find()) {
                AjaxCall call = new AjaxCall(
                        m.group(1), m.group(2), m.group(3), m.group(4), m.group(5),
                        "Основное"
                );
                calls.putIfAbsent(call.key(), call);
            }
        }

        return calls;
    }

    /**
     * Извлекает ссылки на документы из HTML-фрагмента, возвращённого AJAX-обработчиком вкладки.
     */
    void collectFromAjaxFragment(
            Document fragment,
            ElectionInfo election,
            String sectionTab,
            Map<String, DiscoveredDocument> discovered,
            Set<String> visitedSubpages
    ) {
        // Пункты бывают вложенными: «Презентация» → «Презентация "Выборы …"» → ссылка.
        // Группой считаем пункт верхнего уровня, заголовок вложенного сохраняем отдельно (subItemTitle).
        for (Element box : fragment.select(ITEM_BOX)) {
            if (closestItemBox(box.parent()) != null) {
                continue; // вложенный пункт — его ссылки соберёт пункт верхнего уровня
            }
            String itemTitle = ownItemTitle(box);
            collectLinksFromContainer(box, box, election, sectionTab, itemTitle, discovered, visitedSubpages, true);
        }

        // Дополнительно проверяем ссылки внутри .tab-content вне блоков .event_item_box
        Element container = fragment.selectFirst(".tab-content");
        if (container == null) {
            container = fragment.body();
        }
        collectLinksFromContainer(container, null, election, sectionTab, "", discovered, visitedSubpages, true);
    }

    private static final java.util.regex.Pattern GENERIC_LINK_TEXT = java.util.regex.Pattern.compile(
            "(?iu)^[\\s.(\\[]*(doc|docx|pdf|xls|xlsx|rtf|odt|ods|ppt|pptx|zip|rar|7z|txt|csv|"
                    + "скачать|загрузить|файл|ссылка|здесь|тут|подробнее|открыть|документ)[\\s.)\\]]*$");

    /**
     * Текст ссылки — это не название документа, а формат файла или служебное слово («.DOC», «.PDF», «скачать»).
     */
    public static boolean isGenericLinkText(String text) {
        return text == null || text.isBlank() || GENERIC_LINK_TEXT.matcher(text.trim()).matches();
    }

    /**
     * Название документа для ссылки. Если у ссылки текст вида «.DOC»/«.PDF», название берётся из текста абзаца
     * (пункта списка), в котором она стоит — «• ЗАЯВЛЕНИЕ о согласии … .DOC .PDF», — или из предыдущего абзаца.
     */
    static String linkTitle(Element link) {
        String text = cleanText(link);
        if (!isGenericLinkText(text)) {
            return text;
        }
        String context = contextTitle(link);
        return context.isEmpty() ? text : context;
    }

    private static String contextTitle(Element link) {
        Element block = null;
        for (Element cur = link.parent(); cur != null; cur = cur.parent()) {
            if (cur.hasClass("event_item_box")) {
                break;
            }
            if (cur.is("p, li, td, dd, dt, h1, h2, h3, h4, h5, h6, div")) {
                block = cur;
                break;
            }
        }
        if (block == null) {
            return "";
        }
        // В большом контейнере со множеством ссылок «свой» текст — это заголовки других документов
        String own = block.select("a[href]").size() > 6 ? "" : stripMarkers(textWithoutLinks(block));
        if (own.length() >= 3) {
            return own;
        }
        // Название может стоять отдельным абзацем перед строкой со ссылками
        Element prev = block.previousElementSibling();
        for (int i = 0; i < 5 && prev != null; i++, prev = prev.previousElementSibling()) {
            String t = stripMarkers(textWithoutLinks(prev));
            if (t.length() >= 3) {
                return t;
            }
            if (!prev.select("a[href]").isEmpty()) {
                break; // предыдущая строка — уже другой документ
            }
        }
        return "";
    }

    private static String textWithoutLinks(Element el) {
        Element copy = el.clone();
        copy.select("a").remove();
        return cleanText(copy);
    }

    /** Убирает маркеры списка, разделители из дефисов и двоеточие в конце. */
    private static String stripMarkers(String s) {
        String t = s.replaceAll("^[\\s•·*\\-–—]+", "").replaceAll("[\\s:;,]+$", "").trim();
        return t.matches("[-–—_=.\\s]*") ? "" : t;
    }

    /**
     * Возвращает ближайший к элементу (включая его самого) блок пункта {@code .event_item_box} или {@code null}.
     */
    static Element closestItemBox(Element el) {
        for (Element cur = el; cur != null; cur = cur.parent()) {
            if (cur.hasClass("event_item_box")) {
                return cur;
            }
        }
        return null;
    }

    /**
     * Возвращает заголовок именно этого пункта, а не первого вложенного в него.
     */
    static String ownItemTitle(Element box) {
        for (Element title : box.select(ITEM_TITLE)) {
            if (closestItemBox(title) == box) {
                return cleanText(title);
            }
        }
        return "";
    }

    /**
     * Собирает ссылки на документы из HTML-контейнера; при необходимости переходит на внутренние подстраницы на 1 уровень.
     */
    private void collectLinksFromContainer(
            Element container,
            Element topItemBox,
            ElectionInfo election,
            String sectionTab,
            String itemTitle,
            Map<String, DiscoveredDocument> discovered,
            Set<String> visitedSubpages,
            boolean allowSubpageFollow
    ) {
        if (container == null) {
            return;
        }
        for (Element link : container.select("a[href]")) {
            String absUrl = UrlUtils.normalizeUrl(link.absUrl("href"));
            if (absUrl.isEmpty() || absUrl.startsWith("mailto:")
                    || absUrl.startsWith("tel:")
                    || absUrl.startsWith("javascript:")) {
                continue;
            }

            if (UrlUtils.isDocumentUrl(absUrl, docExtensions)) {
                Element innerBox = topItemBox == null ? null : closestItemBox(link);
                String subItemTitle = innerBox != null && innerBox != topItemBox ? ownItemTitle(innerBox) : "";
                addDiscovered(discovered, new DiscoveredDocument(
                        absUrl,
                        election,
                        sectionTab,
                        itemTitle,
                        subItemTitle,
                        linkTitle(link)
                ));
            } else if (allowSubpageFollow && isFollowableInternalPage(absUrl)
                    // Подстраница, на которую ссылаются из разных вкладок, обходится для каждой вкладки отдельно
                    && visitedSubpages.add(absUrl + KEY_SEPARATOR + sectionTab)) {
                try {
                    Document subDoc = fetchDocument(absUrl);
                    Element subMain = subDoc.selectFirst("main");
                    Element target = subMain != null ? subMain.clone() : subDoc.body().clone();
                    target.select("header, footer, nav, .taxonomy").remove();
                    String effectiveItemTitle = itemTitle.isEmpty() ? cleanText(link) : itemTitle;
                    collectLinksFromContainer(target, null, election, sectionTab, effectiveItemTitle,
                            discovered, visitedSubpages, false);
                } catch (IOException e) {
                    System.err.printf("  [WARN] Не удалось прочитать вложенную страницу %s: %s%n", absUrl, e.getMessage());
                }
            }
        }
    }

    /**
     * Добавляет найденную ссылку с учётом места публикации: один и тот же файл, опубликованный
     * в разных вкладках или пунктах, сохраняется в каждом из них (для CMS это разные карточки).
     * Повторный проход по контейнеру вкладки без заголовка пункта не создаёт дубль, если ссылка
     * в этой вкладке уже найдена внутри конкретного пункта.
     */
    static void addDiscovered(Map<String, DiscoveredDocument> discovered, DiscoveredDocument doc) {
        String urlSectionPrefix = doc.url() + KEY_SEPARATOR + doc.sectionTab() + KEY_SEPARATOR;
        if (doc.itemTitle() == null || doc.itemTitle().isEmpty()) {
            for (String existingKey : discovered.keySet()) {
                if (existingKey.startsWith(urlSectionPrefix)) {
                    return;
                }
            }
        }
        discovered.putIfAbsent(urlSectionPrefix + (doc.itemTitle() == null ? "" : doc.itemTitle()), doc);
    }

    /**
     * Проверяет, можно ли перейти по внутренней ссылке сайта для поиска документов.
     */
    private boolean isFollowableInternalPage(String url) {
        try {
            URI uri = UrlUtils.toSafeUri(url);
            String host = uri.getHost();
            String path = uri.getPath();
            if (host == null || !host.endsWith("rec.gov.by")) {
                return false;
            }
            if (path == null || path.isEmpty() || "/".equals(path) || "/ru".equals(path) || "/ru/".equals(path)) {
                return false;
            }
            if (UrlUtils.isDocumentUrl(url, NON_HTML_EXTENSIONS)) {
                return false;
            }
            // Не возвращаемся на общий календарь и служебные страницы сайта
            return !path.startsWith("/ru/election-schedule-ru")
                    && !path.startsWith("/special")
                    && !path.contains("sitemap")
                    && !path.contains("rss")
                    && !path.startsWith("/images/");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Загружает HTML-страницу или AJAX-фрагмент с вежливой паузой и повторами при сетевых ошибках.
     */
    private Document fetchDocument(String url) throws IOException {
        IOException lastError = null;
        String safeUrl = UrlUtils.toSafeUri(url).toASCIIString();

        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            sleepPolitely();
            try {
                Connection.Response response = Jsoup.connect(safeUrl)
                        .userAgent(USER_AGENT)
                        .timeout(TIMEOUT_MS)
                        .maxBodySize(10 * 1024 * 1024)
                        .followRedirects(true)
                        .ignoreContentType(true)
                        .execute();
                if (response.statusCode() >= 400) {
                    throw new IOException("HTTP " + response.statusCode() + " for " + safeUrl);
                }
                String contentType = response.contentType();
                if (contentType != null && !contentType.isBlank()
                        && !contentType.contains("html")
                        && !contentType.contains("xml")
                        && !contentType.contains("text")) {
                    return Document.createShell(safeUrl);
                }
                return response.parse();
            } catch (IOException e) {
                lastError = e;
                if (attempt < MAX_RETRIES) {
                    sleepMs(500L * attempt);
                }
            }
        }
        throw lastError;
    }

    static String cleanText(Element el) {
        if (el == null) {
            return "";
        }
        return el.text().replace('\u00A0', ' ').replaceAll("\\s+", " ").trim();
    }

    private static void sleepPolitely() {
        sleepMs(REQUEST_DELAY_MS);
    }

    private static void sleepMs(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Информация об избирательной кампании со страницы расписания выборов.
     */
    public record ElectionInfo(String year, String date, String title, String url) {
        /**
         * Формирует короткое и безопасное для Windows имя подпапки для сохранения файлов кампании.
         */
        public String folderName() {
            String slug = UrlUtils.extractFileNameFromUrl(url);
            String yearPart = (year == null || year.isBlank()) ? "undated" : UrlUtils.sanitizePathSegment(year, 12);
            String titlePart = UrlUtils.sanitizePathSegment(title, 55);
            String slugPart = UrlUtils.sanitizePathSegment(slug, 30);
            return yearPart + "_" + titlePart + "_" + slugPart;
        }
    }

    /**
     * Найденная ссылка на документ вместе с контекстом раздела и кампании для последующей выгрузки в CMS.
     */
    public record DiscoveredDocument(
            String url,
            ElectionInfo election,
            String sectionTab,
            String itemTitle,
            String subItemTitle,
            String linkText
    ) {
        /**
         * Создаёт ссылку без вложенного пункта.
         */
        public DiscoveredDocument(String url, ElectionInfo election, String sectionTab, String itemTitle, String linkText) {
            this(url, election, sectionTab, itemTitle, "", linkText);
        }
    }

    /**
     * Параметры AJAX-запроса {@code getitems(...)} для загрузки содержимого вкладки выборов.
     */
    private record AjaxCall(
            String id,
            String nodeId,
            String host,
            String url,
            String calendarId,
            String sectionTab
    ) {
        String key() {
            return id + "|" + nodeId + "|" + host + "|" + url + "|" + calendarId;
        }

        String buildRequestUrl() {
            String cleanHost = host.endsWith("/") ? host.substring(0, host.length() - 1) : host;
            return cleanHost + "/ajaxview/" + enc(url)
                    + "/?id=" + enc(id)
                    + "&node_id=" + enc(nodeId)
                    + "&calendar_id=" + enc(calendarId);
        }

        private static String enc(String value) {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
        }
    }
}
