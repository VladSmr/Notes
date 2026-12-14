package ru.importer.notes.movie;

import static ru.importer.notes.movie.Processor.ERROR;
import static ru.importer.notes.movie.Processor.ERROR_MESSAGE;
import static ru.importer.notes.movie.Processor.KP_PER_PAGE;
import static ru.importer.notes.movie.Processor.PARSER_API;
import static ru.importer.notes.movie.Processor.PARSER_FULL;
import static ru.importer.notes.movie.Processor.PARSER_SAVED;
import static ru.importer.notes.movie.Processor.PARSER_SELENIUM;
import static ru.importer.notes.movie.Processor.STAGE_PARSING;

import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ui.Model;
import org.springframework.web.client.RestClientResponseException;
import ru.importer.notes.dto.AppResult;
import ru.importer.notes.dto.InputData;
import ru.importer.notes.dto.MovieData;
import ru.importer.notes.dto.ValidateResult;
import ru.importer.notes.imdb.auth.AuthManager;
import ru.importer.notes.kp.KpQuotaExhaustedException;
import ru.importer.notes.kp.KpRatingsProvider;
import ru.importer.notes.log.LogFileService;
import ru.importer.notes.util.ErrorFormatter;
import ru.importer.notes.util.WorkingDir;

/**
 * Этап «Парсинг» (только Кинопоиск -> дамп kp-ratings-{userId}-{метод}.csv): подготовка браузера КП,
 * запуск фонового парсинга выбранным способом и сохранение дампа. Подготовка браузера
 * сериализуется через {@code browserLock} — общий с этапом «Оценка» объект
 * (см. {@link Processor}); слот {@link ProcessCoordinator} занимается перед стартом
 * и освобождается в {@code finally} фонового потока.
 */
@Slf4j
class ParsingStage {

    private final Processor processor;
    private final AuthManager authManager;
    private final LogFileService logFile;
    private final ImportProgress progress;
    private final ProcessCoordinator coordinator;
    private final KpDumpWriter dumpWriter;

    /** Общий с {@link Processor} объект синхронизации подготовки браузера (см. {@link Processor#browserLock}). */
    private final Object browserLock;

    ParsingStage(Processor processor, AuthManager authManager, LogFileService logFile,
                 ImportProgress progress, ProcessCoordinator coordinator,
                 KpDumpWriter dumpWriter, Object browserLock) {
        this.processor = processor;
        this.authManager = authManager;
        this.logFile = logFile;
        this.progress = progress;
        this.coordinator = coordinator;
        this.dumpWriter = dumpWriter;
        this.browserLock = browserLock;
    }

    /** Подготовка парсинга; при существующем дампе kp-ratings-{userId}-{метод}.csv — запрос подтверждения перезаписи. */
    String prepareParsing(InputData inputData, Model model) {
        if (coordinator.isRunning()) {
            model.addAttribute(ERROR_MESSAGE, "Процесс уже идёт (этап: " + coordinator.getStage()
                    + "). Дождитесь его завершения, прежде чем запускать новый.");
            return ERROR;
        }
        String parserType = validateAndSetupParsing(inputData, model);
        if (parserType == null) {
            // Ошибка уже в модели — возвращаем пользователя на форму данных с сохранённым вводом.
            return "method-form";
        }
        if (logFile.existsKpDump()) {
            log.warn("Парсинг: дамп {} уже существует — требуется подтверждение перезаписи",
                     logFile.getKpDumpFileName());
            return "confirm-overwrite";
        }
        return openParsingBrowser(inputData, parserType, model);
    }

    /** Подтверждение перезаписи дампа: открывает браузер КП (если нужен) и страницу входа. */
    String confirmParsingOverwrite(InputData inputData, Model model) {
        if (coordinator.isRunning()) {
            model.addAttribute(ERROR_MESSAGE, "Процесс уже идёт (этап: " + coordinator.getStage()
                    + "). Дождитесь его завершения.");
            return ERROR;
        }
        String parserType = validateAndSetupParsing(inputData, model);
        if (parserType == null) {
            // Ошибка уже в модели — возвращаем пользователя на форму данных с сохранённым вводом.
            return "method-form";
        }
        return openParsingBrowser(inputData, parserType, model);
    }

    /**
     * Общая для шагов парсинга валидация, установка директории логов и атрибутов модели.
     *
     * @return нормализованный способ парсинга или null (ошибка уже в модели)
     */
    private String validateAndSetupParsing(InputData inputData, Model model) {
        // Нормализация ввода: пробелы по краям id не участвуют в URL/имени дампа.
        if (inputData.getKpUserId() != null) {
            inputData.setKpUserId(inputData.getKpUserId().trim());
        }
        String parserType = Processor.normalizeParserType(inputData.getParserType());
        if (parserType == null || PARSER_SAVED.equals(parserType)) {
            fillFormErrorAttrs(model, inputData, parserType, "Invalid parser type");
            return null;
        }
        ValidateResult result = processor.validateInputData(inputData, parserType);
        if (result.isHasError()) {
            fillFormErrorAttrs(model, inputData, parserType, result.getErrorMessage());
            return null;
        }
        try {
            logFile.setLogDir(inputData.getLogDirectory());
            // Имя дампа с id профиля КП и способом: kp-ratings-{userId}-{метод}.csv.
            logFile.setKpDumpName(inputData.getKpUserId(), parserType);
        } catch (Exception e) {
            // Недоступная директория / невозможное имя дампа — понятное сообщение на
            // форме вместо сырого исключения (500) на странице ошибки.
            log.warn("Парсинг: не удалось подготовить директорию или имя дампа: {}", e.getMessage());
            fillFormErrorAttrs(model, inputData, parserType,
                    "Не удалось подготовить директорию для дампа: " + e.getMessage());
            return null;
        }
        fillParsingAttrs(model, inputData, parserType);
        return parserType;
    }

    /**
     * Возврат на форму данных при ошибке валидации/подготовки: сообщение об ошибке
     * плюс введённые значения — пользователь исправляет только неверное поле.
     */
    private void fillFormErrorAttrs(Model model, InputData inputData, String parserType, String message) {
        model.addAttribute(ERROR_MESSAGE, message);
        model.addAttribute("defaultLogDir", WorkingDir.defaultWorkingDir());
        model.addAttribute("parserType", parserType != null ? parserType : inputData.getParserType());
        model.addAttribute("kpUserId", inputData.getKpUserId());
        model.addAttribute("logDirectory", inputData.getLogDirectory());
        model.addAttribute("apiToken", inputData.getApiToken() != null ? inputData.getApiToken() : "");
    }

    private void fillParsingAttrs(Model model, InputData inputData, String parserType) {
        model.addAttribute("kpUserId", inputData.getKpUserId());
        model.addAttribute("logDirectory", inputData.getLogDirectory());
        model.addAttribute("parserType", parserType);
        model.addAttribute("kpDumpFile", logFile.getKpDumpFileName());
        model.addAttribute("apiToken", inputData.getApiToken() != null ? inputData.getApiToken() : "");
    }

    /** Открывает браузер для парсинга (только selenium); IMDB на этом этапе не участвует. */
    private String openParsingBrowser(InputData inputData, String parserType, Model model) {
        KpRatingsProvider provider = processor.resolveProvider(parserType);

        boolean needsBrowser = PARSER_SELENIUM.equals(parserType) || PARSER_FULL.equals(parserType);
        if (PARSER_FULL.equals(parserType)) {
            // Full: нужен и браузер (Selenium-фаза), и токен (API-обогащение).
            // Токен проверяется ДО старта этапа (как для api).
            if (!validateApiToken(provider, inputData, model)) {
                return "method-form";
            }
        } else if (!needsBrowser) {
            // API: до показа страницы входа/старта убеждаемся пробным запросом, что токен
            // действителен. 401/403 — фатальные (не ретраятся): возвращаем на форму данных.
            if (!validateApiToken(provider, inputData, model)) {
                return "method-form";
            }
        }

        Integer realTotalRatings = null;
        boolean totalFetchFailed = false;
        if (needsBrowser) {
            synchronized (browserLock) {
                try {
                    if (authManager.getDriver() == null) {
                        authManager.openBrowserAndWaitLogin();
                    }
                } catch (Exception e) {
                    // Сбой Selenium/браузера — понятное сообщение на форме, а не 500.
                    log.warn("Парсинг: не удалось открыть браузер КП: {}", e.getMessage());
                    fillFormErrorAttrs(model, inputData, parserType,
                            "Не удалось открыть браузер Кинопоиска: " + e.getMessage());
                    return "method-form";
                }
                // Счётчик оценок читаем всегда: N нужен для детерминированной полосы «N + N/20».
                realTotalRatings = fetchTotalRatingsSafely(provider, inputData, parserType, model);
                totalFetchFailed = model.containsAttribute(ERROR_MESSAGE);
            }
        }

        Integer totalRatings;
        if (PARSER_FULL.equals(parserType) || needsBrowser) {
            totalRatings = realTotalRatings;
        } else {
            totalRatings = fetchTotalRatingsSafely(provider, inputData, parserType, model);
            totalFetchFailed = model.containsAttribute(ERROR_MESSAGE);
        }
        if (totalFetchFailed) {
            // Исключение при чтении счётчика — сообщение уже в модели, этап не стартует.
            return "method-form";
        }

        // Ноль оценок — стартовать нечего: страница «нет оценок» без кнопки «Начать парсинг».
        if (totalRatings != null && totalRatings == 0) {
            log.info("Парсинг: у профиля КП {} нет оценок (способ {})", inputData.getKpUserId(), parserType);
            model.addAttribute("kpUserId", inputData.getKpUserId());
            model.addAttribute("parserType", parserType);
            return "no-ratings";
        }

        model.addAttribute("realTotalRatings", realTotalRatings);
        model.addAttribute("totalRatings", totalRatings);
        return "login-kp";
    }

    /**
     * Читает счётчик оценок через провайдера; ЛЮБОЕ исключение (Selenium, сеть, сбой API)
     * превращает в понятное сообщение на форме данных (через модель) и возвращает null.
     * Легитимный null без исключения (провайдер сам не смог определить счётчик) — не ошибка.
     */
    private Integer fetchTotalRatingsSafely(KpRatingsProvider provider, InputData inputData,
                                            String parserType, Model model) {
        try {
            return provider.fetchTotalRatings(inputData.getKpUserId(), inputData.getApiToken());
        } catch (Exception e) {
            log.warn("Парсинг: не удалось получить количество оценок профиля {}: {}",
                     inputData.getKpUserId(), e.getMessage());
            fillFormErrorAttrs(model, inputData, parserType,
                    "Не удалось получить количество оценок профиля КП. Проверьте ID и подключение: "
                            + e.getMessage());
            return null;
        }
    }

    /**
     * Пробный запрос для проверки токена API. При 401/403 кладёт понятное сообщение
     * в модель и возвращает false (пользователь остаётся на форме данных, этап не стартует).
     * Прочие ошибки (сеть и т.п.) старт не блокируют — они обрабатываются при парсинге.
     */
    private boolean validateApiToken(KpRatingsProvider provider, InputData inputData, Model model) {
        try {
            provider.validateToken(inputData.getKpUserId(), inputData.getApiToken());
            return true;
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            log.warn("Парсинг: предварительная проверка токена не прошла: HTTP {}", status);
            model.addAttribute(ERROR_MESSAGE, apiTokenErrorMessage(status));
            model.addAttribute("defaultLogDir", WorkingDir.defaultWorkingDir());
            return false;
        } catch (Exception e) {
            log.warn("Парсинг: не удалось предварительно проверить токен ({}), продолжаю без проверки",
                     e.getMessage());
            return true;
        }
    }

    /** Понятное пользователю сообщение о невалидном/заблокированном токене API. */
    private static String apiTokenErrorMessage(int status) {
        if (status == 401) {
            return "Токен недействителен (401). Проверьте ключ КП";
        }
        if (status == 402 || status == 403) {
            // По документации API 402/403 — исчерпан лимит запросов или ключ заблокирован,
            // а не «невалидный токен» (как 401).
            return "Ключ КП заблокирован или исчерпан лимит запросов (" + status
                    + "). Проверьте тариф и статус ключа на kinopoiskapiunofficial.tech";
        }
        return "Не удалось использовать токен (HTTP " + status + "). Проверьте ключ КП";
    }

    /**
     * Запускает этап «Парсинг» в фоновом потоке: парсинг КП выбранным способом
     * и сохранение результата в дамп kp-ratings-{userId}-{метод}.csv. Слот координатора
     * занимается только после всех валидаций; освобождается в {@code finally} фонового потока.
     */
    String startParsing(String kpUserId, String logDirectory, String parserType, String apiToken,
                        Integer totalRatings, Model model) {
        String type = Processor.normalizeParserType(parserType);
        if (type == null || PARSER_SAVED.equals(type)) {
            model.addAttribute(ERROR_MESSAGE, "Invalid parser type");
            log.error("startParsing: неверный способ парсинга: {}", parserType);
            return ERROR;
        }
        try {
            logFile.setLogDir(logDirectory);
        } catch (Exception e) {
            model.addAttribute(ERROR_MESSAGE, "Не удалось подготовить директорию для дампа: " + e.getMessage());
            log.error("startParsing: не удалось подготовить директорию {}: {}", logDirectory, e.getMessage());
            return ERROR;
        }
        KpRatingsProvider provider = processor.resolveProvider(type);
        if (provider == null) {
            model.addAttribute(ERROR_MESSAGE, "Не найден провайдер для способа: " + type);
            log.error("startParsing: не найден провайдер для способа: {}", type);
            return ERROR;
        }
        if ((PARSER_API.equals(type) || PARSER_FULL.equals(type)) && (apiToken == null || apiToken.isBlank())) {
            model.addAttribute(ERROR_MESSAGE, "Для способа " + type + " не указан токен");
            log.error("startParsing: для способа {} не указан токен", type);
            return ERROR;
        }
        if (kpUserId == null || kpUserId.isBlank()) {
            // kpUserId — строка: пустым считается и null, и пробельный ввод.
            model.addAttribute(ERROR_MESSAGE, "Не указан ID пользователя КП");
            log.error("startParsing: не указан ID пользователя КП");
            return ERROR;
        }
        String userId = kpUserId.trim();
        if (!userId.matches(Processor.KP_USER_ID_REGEX)) {
            // Защита от прямого POST мимо формы: невалидный id не уходит в URL API и имя дампа.
            model.addAttribute(ERROR_MESSAGE, Processor.KP_USER_ID_INVALID_MESSAGE);
            log.error("startParsing: некорректный формат ID пользователя КП: {}", userId);
            return ERROR;
        }
        try {
            // Имя дампа kp-ratings-{userId}-{метод}.csv — для промежуточных и финальных сохранений.
            logFile.setKpDumpName(userId, type);
        } catch (Exception e) {
            model.addAttribute(ERROR_MESSAGE, "Не удалось сформировать имя файла дампа: " + e.getMessage());
            log.error("startParsing: не удалось сформировать имя файла дампа: {}", e.getMessage());
            return ERROR;
        }
        boolean needsBrowser = PARSER_SELENIUM.equals(type) || PARSER_FULL.equals(type);
        if (needsBrowser && authManager.getDriver() == null) {
            model.addAttribute(ERROR_MESSAGE, "Браузер КП не открыт — вернитесь назад и повторите подготовку");
            log.error("startParsing: браузер КП не открыт");
            return ERROR;
        }

        if (!coordinator.tryBegin(STAGE_PARSING)) {
            model.addAttribute(ERROR_MESSAGE, "Процесс уже идёт (этап: " + coordinator.getStage()
                    + "). Дождитесь его завершения.");
            log.error("startParsing: процесс уже идёт (этап: {})", coordinator.getStage());
            return ERROR;
        }

        // Слот занят: сбрасываем состояние прогресса синхронно, чтобы поздняя подписка
        // страницы не переиграла результат предыдущего этапа.
        progress.begin();
        model.addAttribute("parserType", type);

        log.info("Запускаю парсинг для пользователя КП {}, способ {}, лог-директория: {}",
                userId, provider.getKey(), logDirectory);
        new Thread(() -> runParsingAsync(userId, provider, apiToken, totalRatings), "parsing-thread").start();
        return "importing-parsing";
    }

    private void runParsingAsync(String kpUserId, KpRatingsProvider provider, String apiToken, Integer totalRatings) {
        List<MovieData> movies = null;
        try {
            // Детерминированная полоса: 1 страница (20 фильмов) = 1 единица. Число missing-фильмов
            // фазы 2 известно только после фазы 1 — знаменатель пересчитает провайдер (resetTotal).
            // N неизвестно — totalUnits = 0, фронт показывает индетерминированную полосу.
            int totalUnits = 0;
            if (totalRatings != null && totalRatings > 0) {
                int n = totalRatings;
                // ceil(N/20): число страниц оценок КП (по KP_PER_PAGE фильмов на странице).
                int pagesCeil = (n + KP_PER_PAGE - 1) / KP_PER_PAGE;
                totalUnits = pagesCeil;
            }
            progress.init(totalUnits);
            log.info("=== Парсинг начат ===");
            log.info("Пользователь КП: {}, способ: {}", kpUserId, provider.getKey());

            movies = provider.fetchRatings(kpUserId, apiToken, progress, dumpWriter::saveKpDumpSafelyForParsing);
            log.info("Загружено фильмов: {}", movies.size());

            // Считаем «пусто»/totalMovies по ОТФИЛЬТРОВАННОМУ списку — консистентно с дампом:
            // строки-не-фильмы (без названия/оценки/kp_id) в дамп не пишутся и не считаются.
            List<MovieData> dumpable = dumpWriter.filterDumpableForParsing(movies);

            if (PARSER_API.equals(provider.getKey())) {
                processor.logApiVsReal(dumpable.size());
            }

            if (dumpable.isEmpty()) {
                log.error("Парсинг остановлен: оценок не найдено");
                AppResult errorResult = new AppResult();
                errorResult.setErrorMessage("No ratings found for KP user " + kpUserId);
                progress.complete(STAGE_PARSING, errorResult);
                return;
            }
            if (progress.isAborted()) {
                log.info("Парсинг остановлен пользователем");
                AppResult errorResult = new AppResult();
                errorResult.setErrorMessage("Parsing stopped by user.");
                progress.complete(STAGE_PARSING, errorResult);
                return;
            }

            processor.logKpWarnings(dumpable);
            dumpWriter.saveKpDumpSafely(dumpable);
            log.info("Дамп сохранён: {} фильмов в {}", dumpable.size(), logFile.getKpDumpFileName());

            AppResult appResult = new AppResult();
            appResult.setTotalMovies(dumpable.size());
            appResult.setMovies(dumpable);
            progress.complete(STAGE_PARSING, appResult);
            log.info("=== Парсинг завершён ===");
        } catch (KpQuotaExhaustedException e) {
            // Частичный дамп уже сохранён провайдером (onBatch в enrichPhase).
            log.warn("Парсинг: квота токена исчерпана — сохранён частичный дамп");
            AppResult errorResult = new AppResult();
            errorResult.setErrorMessage(quotaErrorMessage());
            errorResult.setErrorDetails(ErrorFormatter.format(e));
            progress.complete(STAGE_PARSING, errorResult);
        } catch (Exception e) {
            log.error("Парсинг провалился: {}", e.getMessage(), e);
            try {
                if (movies != null && !movies.isEmpty()) {
                    dumpWriter.saveKpDumpSafelyForParsing(movies);
                }
            } catch (Exception ignored) {
            }
            AppResult errorResult = new AppResult();
            errorResult.setErrorMessage(fatalParsingMessage(e));
            errorResult.setErrorDetails(ErrorFormatter.format(e));
            progress.complete(STAGE_PARSING, errorResult);
        } finally {
            // Браузер закрывается в любом исходе, чтобы профиль Chrome не остался заблокированным;
            // сбой закрытия не должен пропустить coordinator.finish() — иначе слот координатора
            // останется занятым навсегда («Процесс уже идёт»).
            try {
                synchronized (browserLock) {
                    authManager.closeDriver();
                }
            } catch (Exception e) {
                log.warn("Парсинг: не удалось закрыть браузер КП: {}", e.getMessage());
            } finally {
                coordinator.finish();
            }
        }
    }

    /**
     * Человекочитаемое сообщение о фатальной ошибке этапа парсинга. Для 401/403/402
     * API Кинопоиска — понятный текст вместо технической строки ответа.
     */
    private static String fatalParsingMessage(Exception e) {
        if (e instanceof RestClientResponseException rce) {
            int status = rce.getStatusCode().value();
            if (status == 401) {
                return "Токен недействителен (401). Проверьте ключ КП";
            }
            if (status == 402) {
                return "Квота API Кинопоиска исчерпана (402). Проверьте тариф ключа.";
            }
            if (status == 403) {
                // 403 — не «невалидный токен», а лимит/блокировка ключа (документация API).
                return "Ключ КП заблокирован или исчерпан лимит запросов (403). "
                        + "Проверьте тариф и статус ключа на kinopoiskapiunofficial.tech";
            }
        }
        return "Parsing failed: " + e.getMessage();
    }

    /**
     * Сообщение при исчерпании квоты API Кинопоиска. Дамп уже сохранён провайдером.
     * Содержит имя файла и рекомендацию использовать «полный» способ для resume.
     */
    private String quotaErrorMessage() {
        return "Квота токена Кинопоиска на сегодня исчерпана. "
                + "Дамп сохранён: " + logFile.getKpDumpFileName() + ". "
                + "Продолжите завтра — способ «полный» допишет новые фильмы и докрутит оставшиеся.";
    }

}
