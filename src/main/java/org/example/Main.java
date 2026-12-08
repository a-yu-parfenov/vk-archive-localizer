package org.example;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class Main {

    // Настройки вежливого скачивания (Rate Limiting & Retry)
    private static final long MIN_REQUEST_INTERVAL_MS = 250; // Базовая пауза между запросами (4 запроса/сек)
    private static final long MAX_JITTER_MS = 150;           // Случайная добавка 0..150 мс
    private static final int MAX_RETRIES = 3;                // Максимум повторных попыток при 429 / 5xx / сбое сети
    private static final long INITIAL_BACKOFF_MS = 2000;     // Начальная задержка при ретрае (2 сек -> 4 сек -> 8 сек)

    private static final Object RATE_LIMIT_LOCK = new Object();
    private static long lastRequestTimestamp = 0;

    // Регулярные выражения для сортировки файлов messages17700.html -> messages0.html и парсинга дат ВК
    private static final Pattern PAGE_NUMBER_PATTERN = Pattern.compile("(\\d+)");
    // Теперь захватываем также часы (группа 4) и минуты (группа 5)
    private static final Pattern VK_DATE_PATTERN = Pattern.compile(
            "(\\d{1,2})\\s+([а-яА-ЯёЁ]+)\\.?\\s*(?:(\\d{4})\\s*)?в\\s+(\\d{1,2}):(\\d{2})"
    );

    private static final Map<String, Integer> RUSSIAN_MONTHS = Map.ofEntries(
            Map.entry("янв", 1), Map.entry("января", 1),
            Map.entry("фев", 2), Map.entry("февраля", 2),
            Map.entry("мар", 3), Map.entry("марта", 3),
            Map.entry("апр", 4), Map.entry("апреля", 4),
            Map.entry("мая", 5), Map.entry("май", 5),
            Map.entry("июн", 6), Map.entry("июня", 6),
            Map.entry("июл", 7), Map.entry("июля", 7),
            Map.entry("авг", 8), Map.entry("августа", 8),
            Map.entry("сен", 9), Map.entry("сент", 9), Map.entry("сентября", 9),
            Map.entry("окт", 10), Map.entry("октября", 10),
            Map.entry("ноя", 11), Map.entry("ноября", 11),
            Map.entry("дек", 12), Map.entry("декабря", 12)
    );

    private static final DateTimeFormatter YEAR_MONTH_FMT = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DATE_TIME_FILE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmm");

    // Метаданные сообщения: дата/время отправки и флаг "отправлено хозяином архива"
    private record MessageMeta(LocalDateTime dateTime, boolean isByMe) {}

    // Единый HttpClient с таймаутами и поддержкой редиректов
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    // Карта соответствия MIME-типов расширениям файлов
    private static final Map<String, String> MIME_TO_EXT = Map.ofEntries(
            Map.entry("image/jpeg", ".jpg"),
            Map.entry("image/png", ".png"),
            Map.entry("image/gif", ".gif"),
            Map.entry("image/webp", ".webp"),
            Map.entry("audio/ogg", ".ogg"),
            Map.entry("audio/mpeg", ".mp3"),
            Map.entry("audio/mp4", ".m4a"),
            Map.entry("video/mp4", ".mp4"),
            Map.entry("application/pdf", ".pdf"),
            Map.entry("application/zip", ".zip"),
            Map.entry("text/plain", ".txt")
    );

    public static void main(String[] args) {
        System.setOut(new PrintStream(System.out, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(System.err, true, StandardCharsets.UTF_8));

        // Укажите путь к корневой папке распакованного архива VK
        String archiveRootPath = "./vk_archive";
        // Папка, куда сохранится локализованная версия архива
        String outputRootPath = "./vk_localized_dialogs";

        long startTime = System.currentTimeMillis();

        try {
            System.out.println("🚀 Запуск пакетного локализатора архива VK...");
            localizeVkArchive(archiveRootPath, outputRootPath);

            long endTime = System.currentTimeMillis();
            double duration = (endTime - startTime) / 1000.0;
            System.out.printf("%n⏱️ Общее время обработки архива: %.2f сек.%n", duration);
            System.out.println("✅ Локализация всех диалогов успешно завершена!");
        } catch (IOException e) {
            System.err.println("❌ Критическая ошибка при обработке архива: " + e.getMessage());
        }
    }

    public static void localizeVkArchive(String archiveDirStr, String outputDirStr) throws IOException {
        Path archiveRoot = Paths.get(archiveDirStr).toAbsolutePath().normalize();
        Path messagesSourceDir = archiveRoot.resolve("messages");

        if (!Files.exists(messagesSourceDir) || !Files.isDirectory(messagesSourceDir)) {
            throw new IOException("Папка с сообщениями не найдена по пути: " + messagesSourceDir);
        }

        Path outputRoot = Paths.get(outputDirStr).toAbsolutePath().normalize();
        Path messagesOutputDir = outputRoot.resolve("messages");
        Files.createDirectories(messagesOutputDir);

        // Копируем общий style.css из корня vk_archive в корень vk_localized_dialogs
        Path targetCss = copyRootStylesheet(archiveRoot, outputRoot);

        // Находим все подпапки диалогов внутри vk_archive/messages/
        List<Path> dialogDirs;
        try (Stream<Path> stream = Files.list(messagesSourceDir)) {
            dialogDirs = stream
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }

        int totalDialogs = dialogDirs.size();
        System.out.println("📂 Найдено папок диалогов для обработки: " + totalDialogs);

        Map<String, String> folderRenameMap = new HashMap<>();

        for (int idx = 0; idx < totalDialogs; idx++) {
            Path dialogSourceDir = dialogDirs.get(idx);
            String peerId = dialogSourceDir.getFileName().toString();

            System.out.printf("%n==================================================%n");
            System.out.printf("💬 [%d/%d] Обработка диалога ID: %s%n", idx + 1, totalDialogs, peerId);

            try {
                String createdFolderName = processSingleDialog(dialogSourceDir, messagesOutputDir, targetCss);
                if (createdFolderName != null) {
                    folderRenameMap.put(peerId, createdFolderName);
                }
            } catch (Exception e) {
                System.err.println("⚠️ Ошибка при обработке диалога " + peerId + ": " + e.getMessage());
            }
        }

        localizeIndexMessagesFile(messagesSourceDir, messagesOutputDir, targetCss, folderRenameMap);
    }

    private static String processSingleDialog(Path dialogSourceDir, Path messagesOutputDir, Path targetCss)
            throws IOException {

        String peerId = dialogSourceDir.getFileName().toString();

        // Сортируем HTML-файлы по убыванию номера (messages17700.html -> ... -> messages50.html -> messages0.html),
        // чтобы идти строго в хронологическом порядке от самых старых сообщений к новым!
        List<Path> htmlFiles;
        try (Stream<Path> files = Files.list(dialogSourceDir)) {
            htmlFiles = files
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase().endsWith(".html"))
                    .sorted(Comparator.comparingInt(Main::extractPageNumber).reversed()
                            .thenComparing(p -> p.getFileName().toString()))
                    .toList();
        }

        if (htmlFiles.isEmpty()) {
            System.out.println("⏭️ В папке " + peerId + " нет HTML-файлов, пропускаем.");
            return null;
        }

        Document firstDoc = parseHtmlWithAutoCharset(htmlFiles.get(0));
        String dialogTitle = extractDialogTitle(firstDoc, peerId);

        String folderName = dialogTitle + " (" + peerId + ")";
        Path resultFolder = messagesOutputDir.resolve(folderName);
        Path imagesRootPath = resultFolder.resolve("images");
        Path docsPath = resultFolder.resolve("docs");

        Files.createDirectories(imagesRootPath);
        Files.createDirectories(docsPath);

        System.out.println("📁 Целевая папка: " + folderName + " (страниц: " + htmlFiles.size() + ")");

        Map<String, String> downloadedCache = new HashMap<>();

        for (Path htmlFile : htmlFiles) {
            System.out.println("  📄 Файл: " + htmlFile.getFileName());
            Document doc = htmlFile.equals(htmlFiles.get(0))
                    ? firstDoc
                    : parseHtmlWithAutoCharset(htmlFile);

            localizeDocumentMedia(doc, imagesRootPath, docsPath, downloadedCache);

            doc.charset(StandardCharsets.UTF_8);
            updateStylesheetLink(doc, resultFolder, targetCss);

            Path outputHtmlFile = resultFolder.resolve(htmlFile.getFileName());
            Files.writeString(outputHtmlFile, doc.outerHtml(), StandardCharsets.UTF_8);
        }

        System.out.println("✅ Диалог сохранен: " + resultFolder);
        return folderName;
    }

    /**
     * Извлекает числовой индекс страницы из имени файла (например, "messages17700.html" -> 17700).
     */
    private static int extractPageNumber(Path filePath) {
        Matcher m = PAGE_NUMBER_PATTERN.matcher(filePath.getFileName().toString());
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {}
        }
        return 0;
    }

    private static String extractDialogTitle(Document doc, String fallbackId) {
        Element titleEl = doc.selectFirst(".page_block_header_inner > .ui_crumb:last-child, " +
                "._header_inner > .ui_crumb:last-child");
        if (titleEl != null && !titleEl.text().isBlank()) {
            String cleaned = titleEl.text()
                    .replaceAll("[\\\\/:*?\"<>|]", "_")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (!cleaned.isEmpty()) {
                return cleaned;
            }
        }
        return "dialog_" + fallbackId;
    }

    private static void localizeDocumentMedia(
            Document doc,
            Path imagesRootPath,
            Path docsPath,
            Map<String, String> downloadedCache) {

        // Собираем все медиа-элементы (картинки и ссылки во вложениях) в строгом хронологическом порядке
        List<Element> orderedMedia = collectMediaChronologically(doc);

        int imgDownloaded = 0;
        int docDownloaded = 0;
        int cachedCount = 0;
        int failedCount = 0;
        int totalItems = orderedMedia.size();

        for (int i = 0; i < totalItems; i++) {
            Element el = orderedMedia.get(i);
            String attrName = el.hasAttr("src") ? "src" : "href";
            String mediaUrl = el.attr(attrName).trim();

            if (isExternalHttpUrl(mediaUrl)) {
                if (downloadedCache.containsKey(mediaUrl)) {
                    el.attr(attrName, downloadedCache.get(mediaUrl));
                    cachedCount++;
                } else {
                    try {
                        Optional<MessageMeta> metaOpt = extractMessageMeta(el);
                        boolean isImgTag = el.tagName().equalsIgnoreCase("img");

                        String localRelPath = downloadMediaWithRetry(
                                mediaUrl,
                                imagesRootPath,
                                docsPath,
                                metaOpt,
                                isImgTag
                        );

                        downloadedCache.put(mediaUrl, localRelPath);
                        el.attr(attrName, localRelPath);

                        if (localRelPath.startsWith("images/")) {
                            imgDownloaded++;
                        } else {
                            docDownloaded++;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Exception e) {
                        failedCount++;
                    }
                }
            }
            printProgressBar(i + 1, totalItems, "Медиа");
        }

        if (totalItems > 0) {
            System.out.printf("%n     📊 Итого по странице: картинок %d | документов %d | кэш %d | ошибок %d%n",
                    imgDownloaded, docDownloaded, cachedCount, failedCount);
        }
    }

    private static Optional<MessageMeta> extractMessageMeta(Element mediaElement) {
        Element messageBlock = mediaElement.closest(".message, .item");
        while (messageBlock != null) {
            Element header = messageBlock.selectFirst("> .message__header, .message__header");
            if (header != null) {
                Optional<MessageMeta> parsed = parseVkHeaderMeta(header.text());
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
            Element parent = messageBlock.parent();
            messageBlock = parent != null ? parent.closest(".message, .item") : null;
        }
        return Optional.empty();
    }

    /**
     * Парсит дату, время и отправителя из шапки сообщения:
     * "Иван Петров, 27 мар 2015 в 23:59:10" -> (2015-03-27T23:59, isByMe=false)
     * "Вы, 29 мар 2015 в 4:18:00"          -> (2015-03-29T04:18, isByMe=true)
     */
    private static Optional<MessageMeta> parseVkHeaderMeta(String headerText) {
        if (headerText == null || headerText.isBlank()) {
            return Optional.empty();
        }

        String trimmed = headerText.trim();
        boolean isByMe = trimmed.startsWith("Вы,")
                || trimmed.startsWith("Вы ")
                || trimmed.startsWith("You,")
                || trimmed.startsWith("You ");

        Matcher matcher = VK_DATE_PATTERN.matcher(trimmed);
        if (matcher.find()) {
            try {
                int day = Integer.parseInt(matcher.group(1));
                String monthStr = matcher.group(2).toLowerCase();
                String yearStr = matcher.group(3);
                int hour = Integer.parseInt(matcher.group(4));
                int minute = Integer.parseInt(matcher.group(5));

                Integer month = RUSSIAN_MONTHS.get(monthStr);
                if (month == null && monthStr.length() >= 3) {
                    month = RUSSIAN_MONTHS.get(monthStr.substring(0, 3));
                }
                if (month != null) {
                    int year = (yearStr != null && !yearStr.isBlank())
                            ? Integer.parseInt(yearStr)
                            : Year.now().getValue();
                    LocalDateTime dateTime = LocalDateTime.of(year, month, day, hour, minute);
                    return Optional.of(new MessageMeta(dateTime, isByMe));
                }
            } catch (Exception ignored) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static String buildFilePrefix(Optional<MessageMeta> metaOpt, boolean fallbackToUnknown) {
        if (metaOpt.isPresent()) {
            MessageMeta meta = metaOpt.get();
            String base = "sent_" + meta.dateTime().format(DATE_TIME_FILE_FMT);
            return meta.isByMe() ? base + "_by_me_" : base + "_";
        }
        return fallbackToUnknown ? "sent_unknown_" : "";
    }

    /**
     * Собирает все медиа-элементы в строгом хронологическом порядке (от старых сообщений к новым).
     * В HTML архива ВК сообщения идут сверху вниз от новых к старым, поэтому достаточно развернуть список.
     */
    private static List<Element> collectMediaChronologically(Document doc) {
        String mediaSelector = "img, .attachment__image, a.attachment__link, a.attachment__link_photo, a.attachment__link_doc, .attachment a";
        List<Element> result = new ArrayList<>(doc.select(mediaSelector));
        Collections.reverse(result);
        return result;
    }

    /**
     * Извлекает дату отправки из ближайшего родительского блока сообщения (.message или .item -> .message__header).
     */
    private static Optional<LocalDate> extractMessageDate(Element mediaElement) {
        // Ищем ближайший контейнер сообщения (.message или .item)
        Element messageBlock = mediaElement.closest(".message, .item");
        while (messageBlock != null) {
            Element header = messageBlock.selectFirst("> .message__header, .message__header");
            if (header != null) {
                Optional<LocalDate> parsed = parseVkHeaderDate(header.text());
                if (parsed.isPresent()) {
                    return parsed;
                }
            }
            Element parent = messageBlock.parent();
            messageBlock = parent != null ? parent.closest(".message, .item") : null;
        }
        return Optional.empty();
    }

    /**
     * Парсит строки формата:
     * "Иван Петров, 24 мая 2016 в 14:32:10"
     * "Вы, 5 ноя 2023 в 09:15:00"
     * "Вы, 12 дек в 18:00:00" (если год не указан, подставляется текущий)
     */
    private static Optional<LocalDate> parseVkHeaderDate(String headerText) {
        if (headerText == null || headerText.isBlank()) {
            return Optional.empty();
        }
        Matcher matcher = VK_DATE_PATTERN.matcher(headerText);
        if (matcher.find()) {
            try {
                int day = Integer.parseInt(matcher.group(1));
                String monthStr = matcher.group(2).toLowerCase();
                String yearStr = matcher.group(3);

                Integer month = RUSSIAN_MONTHS.get(monthStr);
                if (month == null && monthStr.length() >= 3) {
                    month = RUSSIAN_MONTHS.get(monthStr.substring(0, 3));
                }
                if (month != null) {
                    int year = (yearStr != null && !yearStr.isBlank())
                            ? Integer.parseInt(yearStr)
                            : Year.now().getValue();
                    return Optional.of(LocalDate.of(year, month, day));
                }
            } catch (Exception ignored) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /**
     * Скачивает файл, определяет реальный тип (картинка или документ) по Content-Type / расширению
     * и раскладывает либо в images/YYYY-MM/sent-YYYY-MM-DD_uuid.ext, либо в docs/sent-YYYY-MM-DD_uuid.ext.
     */
    private static String downloadMediaWithRetry(
            String urlStr,
            Path imagesRootPath,
            Path docsPath,
            Optional<MessageMeta> metaOpt,
            boolean forceImageByTag) throws IOException, InterruptedException {

        long backoffMs = INITIAL_BACKOFF_MS;

        for (int attempt = 1; attempt <= MAX_RETRIES + 1; attempt++) {
            // Выдерживаем вежливую паузу перед каждым запросом
            acquireRateLimitSlot();

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(urlStr))
                    .timeout(Duration.ofSeconds(30))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
                    .header("Accept", "*/*")
                    .GET()
                    .build();

            // Временный файл создаём в docsPath, затем перемещаем в нужную папку
            Path tempFile = Files.createTempFile(docsPath, "tmp_", ".part");

            try {
                HttpResponse<Path> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofFile(tempFile));
                int status = response.statusCode();

                if (status >= 200 && status < 300) {
                    String contentType = response.headers()
                            .firstValue("Content-Type")
                            .map(ct -> ct.split(";")[0].trim().toLowerCase())
                            .orElse("");

                    String defaultExt = (forceImageByTag || isImageByUrl(urlStr)) ? ".jpg" : ".dat";
                    String ext = resolveExtension(contentType, urlStr, defaultExt);

                    boolean isImage = forceImageByTag || isImageByMimeOrExt(contentType, ext);

                    Path finalTargetDir;
                    String relativeFolderName;
                    String filePrefix;

                    if (isImage) {
                        String monthSubfolder = metaOpt
                                .map(m -> m.dateTime().format(YEAR_MONTH_FMT))
                                .orElse("unknown-date");
                        filePrefix = buildFilePrefix(metaOpt, true);

                        finalTargetDir = imagesRootPath.resolve(monthSubfolder);
                        Files.createDirectories(finalTargetDir);
                        relativeFolderName = "images/" + monthSubfolder;
                    } else {
                        filePrefix = buildFilePrefix(metaOpt, false);
                        finalTargetDir = docsPath;
                        relativeFolderName = "docs";
                    }

                    String localName = filePrefix + UUID.randomUUID() + ext;
                    Path finalTarget = finalTargetDir.resolve(localName);

                    Files.move(tempFile, finalTarget, StandardCopyOption.REPLACE_EXISTING);
                    return relativeFolderName + "/" + localName;
                }

                Files.deleteIfExists(tempFile);
                // Если сервер просит притормозить (429) или временно недоступен (5xx) — делаем ретрай
                if ((status == 429 || status >= 500) && attempt <= MAX_RETRIES) {
                    long retryAfterMs = parseRetryAfterHeader(response).orElse(backoffMs);
                    System.out.printf("%n     ⏸️ HTTP %d (попытка %d/%d). Пауза %.1f сек...%n",
                            status, attempt, MAX_RETRIES, retryAfterMs / 1000.0);
                    Thread.sleep(retryAfterMs);
                    backoffMs *= 2;
                    continue;
                }
                // Для 404, 403 и т.д. ретраи бессмысленны
                throw new IOException("HTTP статус " + status + " для " + urlStr);

            } catch (IOException e) {
                Files.deleteIfExists(tempFile);
                if (attempt <= MAX_RETRIES && isTransientNetworkError(e)) {
                    System.out.printf("%n     🔄 Сетевой сбой (попытка %d/%d). Пауза %.1f сек...%n",
                            attempt, MAX_RETRIES, backoffMs / 1000.0);
                    Thread.sleep(backoffMs);
                    backoffMs *= 2;
                } else {
                    throw e;
                }
            } catch (InterruptedException e) {
                Files.deleteIfExists(tempFile);
                throw e;
            }
        }

        throw new IOException("Превышено число попыток загрузки: " + urlStr);
    }

    private static boolean isImageByUrl(String url) {
        String cleanUrl = (url.contains("?") ? url.substring(0, url.indexOf("?")) : url).toLowerCase();
        return cleanUrl.endsWith(".jpg") || cleanUrl.endsWith(".jpeg")
                || cleanUrl.endsWith(".png") || cleanUrl.endsWith(".gif")
                || cleanUrl.endsWith(".webp") || cleanUrl.endsWith(".bmp");
    }

    private static boolean isImageByMimeOrExt(String contentType, String ext) {
        if (contentType != null && contentType.startsWith("image/")) {
            return true;
        }
        String lowerExt = ext.toLowerCase();
        return lowerExt.equals(".jpg") || lowerExt.equals(".jpeg")
                || lowerExt.equals(".png") || lowerExt.equals(".gif")
                || lowerExt.equals(".webp") || lowerExt.equals(".bmp");
    }

    /**
     * Потокобезопасный ограничитель частоты запросов с добавлением случайного джиттера.
     */
    private static void acquireRateLimitSlot() throws InterruptedException {
        long sleepTime = 0;
        synchronized (RATE_LIMIT_LOCK) {
            long now = System.currentTimeMillis();
            long jitter = ThreadLocalRandom.current().nextLong(0, MAX_JITTER_MS + 1);
            long nextAllowedTime = lastRequestTimestamp + MIN_REQUEST_INTERVAL_MS + jitter;

            if (now < nextAllowedTime) {
                sleepTime = nextAllowedTime - now;
                lastRequestTimestamp = nextAllowedTime;
            } else {
                lastRequestTimestamp = now;
            }
        }

        if (sleepTime > 0) {
            Thread.sleep(sleepTime);
        }
    }

    private static Optional<Long> parseRetryAfterHeader(HttpResponse<?> response) {
        return response.headers()
                .firstValue("Retry-After")
                .flatMap(val -> {
                    try {
                        long seconds = Long.parseLong(val.trim());
                        return Optional.of(Math.max(1000L, seconds * 1000L));
                    } catch (NumberFormatException e) {
                        return Optional.empty();
                    }
                });
    }

    private static boolean isTransientNetworkError(IOException e) {
        String msg = e.getMessage();
        // Если это наша явная ошибка со статусом 404/403, повторять не нужно
        return msg == null || !msg.startsWith("HTTP статус ");
    }

    private static Path copyRootStylesheet(Path archiveRoot, Path outputRoot) throws IOException {
        Path sourceCss = archiveRoot.resolve("style.css");
        if (Files.exists(sourceCss)) {
            Path targetCss = outputRoot.resolve("style.css");
            Files.copy(sourceCss, targetCss, StandardCopyOption.REPLACE_EXISTING);
            System.out.println("🎨 Файл стилей скопирован: " + targetCss);
            return targetCss;
        }
        System.out.println("⚠️ Файл style.css не найден в корне архива: " + sourceCss);
        return null;
    }

    private static void updateStylesheetLink(Document doc, Path htmlParentFolder, Path targetCss) {
        if (targetCss == null) return;
        String relativeCssPath = htmlParentFolder.relativize(targetCss).toString().replace("\\", "/");
        Element cssLink = doc.selectFirst("link[href$='style.css']");
        if (cssLink != null) {
            cssLink.attr("href", relativeCssPath);
        }
    }

    private static void localizeIndexMessagesFile(
            Path messagesSourceDir,
            Path messagesOutputDir,
            Path targetCss,
            Map<String, String> folderRenameMap) throws IOException {

        Path indexSource = messagesSourceDir.resolve("index-messages.html");
        if (!Files.exists(indexSource)) return;

        Document indexDoc = parseHtmlWithAutoCharset(indexSource);
        indexDoc.charset(StandardCharsets.UTF_8);
        updateStylesheetLink(indexDoc, messagesOutputDir, targetCss);

        for (Element link : indexDoc.select("a[href]")) {
            String href = link.attr("href");
            for (Map.Entry<String, String> entry : folderRenameMap.entrySet()) {
                String oldPrefix = entry.getKey() + "/";
                if (href.startsWith(oldPrefix)) {
                    link.attr("href", entry.getValue() + "/" + href.substring(oldPrefix.length()));
                    break;
                }
            }
        }

        Path indexTarget = messagesOutputDir.resolve("index-messages.html");
        Files.writeString(indexTarget, indexDoc.outerHtml(), StandardCharsets.UTF_8);
        System.out.println("\n📑 Общий список диалогов сохранен: " + indexTarget);
    }

    private static boolean isExternalHttpUrl(String url) {
        return url.startsWith("http://") || url.startsWith("https://");
    }

    private static String resolveExtension(String contentType, String url, String defaultExt) {
        if (MIME_TO_EXT.containsKey(contentType)) {
            return MIME_TO_EXT.get(contentType);
        }

        String cleanUrl = url.contains("?") ? url.substring(0, url.indexOf("?")) : url;
        int lastSlash = cleanUrl.lastIndexOf('/');
        int lastDot = cleanUrl.lastIndexOf('.');
        if (lastDot > lastSlash && lastDot != -1) {
            String ext = cleanUrl.substring(lastDot).toLowerCase();
            if (ext.length() >= 2 && ext.length() <= 5) {
                return ext;
            }
        }
        return defaultExt;
    }

    private static void printProgressBar(int current, int total, String label) {
        if (total == 0) return;
        int barLength = 30;
        double percentage = ((double) current / total) * 100;
        int completedLength = (int) ((double) current / total * barLength);
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("\r     ⏳ [%s]: [", label));
        for (int i = 0; i < barLength; i++) {
            if (i < completedLength) sb.append("=");
            else if (i == completedLength) sb.append(">");
            else sb.append(" ");
        }
        sb.append(String.format("] %d/%d (%.1f%%)", current, total, percentage));
        System.out.print(sb);
    }

    private static Document parseHtmlWithAutoCharset(Path file) throws IOException {
        Document doc = Jsoup.parse(file.toFile(), null);
        if (doc.outerHtml().contains("\uFFFD")) {
            doc = Jsoup.parse(file.toFile(), "Windows-1251");
        }
        return doc;
    }
}
