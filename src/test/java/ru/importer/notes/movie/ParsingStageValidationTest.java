package ru.importer.notes.movie;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.ui.ExtendedModelMap;
import org.springframework.web.client.HttpClientErrorException;
import ru.importer.notes.dto.AppResult;
import ru.importer.notes.dto.InputData;
import ru.importer.notes.dto.MovieData;
import ru.importer.notes.imdb.ImdbNotesExporter;
import ru.importer.notes.imdb.auth.AuthManager;
import ru.importer.notes.kp.KpRatingsProvider;
import ru.importer.notes.log.LogFileService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Предвалидация токена (Ф3а), фатальный финал (Ф3б) и запрет старта при 0 оценках (Ф4)
 * на этапе парсинга. Все зависимости замоканы — сеть/браузер не используются.
 */
class ParsingStageValidationTest {

    private static InputData apiInput(String token) {
        InputData in = new InputData();
        in.setParserType("api");
        in.setKpUserId("7");
        in.setLogDirectory("C:\\tmp");
        in.setApiToken(token);
        return in;
    }

    private static KpRatingsProvider providerWithKey(String key) {
        KpRatingsProvider provider = mock(KpRatingsProvider.class);
        when(provider.getKey()).thenReturn(key);
        return provider;
    }

    private static Processor processor(KpRatingsProvider provider) {
        return new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                             List.of(provider), mock(LogFileService.class),
                             new ImportProgress(), new ProcessCoordinator());
    }

    private static void awaitCompleted(ImportProgress progress, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (progress.getCompletedStage() == null) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("Этап не завершился за отведённое время");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Ожидание этапа прервано", e);
            }
        }
    }

    /**
     * Ждёт освобождения слота координатора (coordinator.finish() вызван в finally
     * фонового потока ПОСЛЕ progress.complete(), поэтому одного awaitCompleted
     * недостаточно для детерминированной проверки).
     */
    private static void awaitCoordinatorReleased(ProcessCoordinator coordinator, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (coordinator.isRunning()) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("Слот координатора не освобождён за отведённое время");
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Ожидание освобождения слота прервано", e);
            }
        }
    }

    /** Ф3а: невалидный токен (401) — остаёмся на форме данных, этап не стартует. */
    @Test
    void apiToken401_prepareParsing_returnsToFormAndDoesNotStart() {
        KpRatingsProvider api = providerWithKey("api");
        doThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED))
                .when(api).validateToken(eq("7"), eq("bad-token"));
        ProcessCoordinator coordinator = new ProcessCoordinator();
        Processor processor = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                            List.of(api), mock(LogFileService.class),
                                            new ImportProgress(), coordinator);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor.prepareParsing(apiInput("bad-token"), model);

        assertEquals("method-form", view);
        assertEquals("Токен недействителен (401). Проверьте ключ КП", model.get("errorMessage"));
        assertEquals("api", model.get("parserType"), "введённые данные должны сохраниться для повторного ввода");
        assertFalse(coordinator.isRunning(), "слот координатора не должен заниматься");
        verify(api, never()).fetchRatings(any(), any(), any(), any());
        verify(api, never()).fetchTotalRatings(any(), any());
    }

    /** Ф3а (позитив): валидный токен — переходим на страницу входа как раньше. */
    @Test
    void apiTokenValid_prepareParsing_showsLoginKp() {
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchTotalRatings("7", "token")).thenReturn(25);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor(api).prepareParsing(apiInput("token"), model);

        assertEquals("login-kp", view);
        verify(api).validateToken("7", "token");
        assertEquals(25, model.get("totalRatings"));
    }

    /** Ф4: 0 оценок — страница «нет оценок», кнопка старта недоступна. */
    @Test
    void apiZeroRatings_prepareParsing_showsNoRatingsPage() {
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchTotalRatings("7", "token")).thenReturn(0);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor(api).prepareParsing(apiInput("token"), model);

        assertEquals("no-ratings", view);
        assertEquals("api", model.get("parserType"));
        assertEquals("7", model.get("kpUserId"));
        verify(api, never()).fetchRatings(any(), any(), any(), any());
    }

    /** Ф3б + Ф5: фатальная ошибка в процессе — финальный статус ошибки и свободный координатор. */
    @Test
    void fatalErrorDuringParsing_completesWithErrorAndFreesCoordinator() {
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchRatings(eq("7"), eq("token"), any(ImportProgress.class), any()))
                .thenThrow(new HttpClientErrorException(HttpStatus.UNAUTHORIZED));
        ImportProgress progress = new ImportProgress();
        ProcessCoordinator coordinator = new ProcessCoordinator();
        Processor processor = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                            List.of(api), mock(LogFileService.class),
                                            progress, coordinator);

        String view = processor.startParsing("7", "C:\\tmp", "api", "token", 25, new ExtendedModelMap());

        assertEquals("importing-parsing", view);
        awaitCompleted(progress, 5000);
        awaitCoordinatorReleased(coordinator, 5000);

        assertEquals("parsing", progress.getCompletedStage());
        AppResult result = progress.getResult();
        assertNotNull(result);
        assertTrue(result.getErrorMessage().contains("Токен недействителен (401). Проверьте ключ КП"),
                   "фактическое сообщение: " + result.getErrorMessage());
        assertFalse(coordinator.isRunning(), "после фатальной ошибки слот координатора должен быть свободен");
    }

    /** Ф3б (позитив): успешный финал сохраняет обычный результат. */
    @Test
    void successDuringParsing_completesWithResult() {
        KpRatingsProvider api = providerWithKey("api");
        MovieData movie = new MovieData();
        movie.setKpId(1L);
        movie.setName("Фильм");
        movie.setKpRating(5);
        when(api.fetchRatings(eq("7"), eq("token"), any(ImportProgress.class), any()))
                .thenReturn(List.of(movie));
        ImportProgress progress = new ImportProgress();
        ProcessCoordinator coordinator = new ProcessCoordinator();
        Processor processor = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                            List.of(api), mock(LogFileService.class),
                                            progress, coordinator);

        processor.startParsing("7", "C:\\tmp", "api", "token", 1, new ExtendedModelMap());
        awaitCompleted(progress, 5000);
        awaitCoordinatorReleased(coordinator, 5000);

        assertEquals("parsing", progress.getCompletedStage());
        assertNull(progress.getResult().getErrorMessage());
        assertFalse(coordinator.isRunning());
    }

    /** Багфикс: буквенный id профиля КП («abc123») проходит валидацию и доходит до провайдера. */
    @Test
    void alphabeticKpUserId_prepareParsing_acceptedAndPassedToProvider() {
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchTotalRatings("abc123", "token")).thenReturn(3);
        InputData in = apiInput("token");
        in.setKpUserId("abc123");
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor(api).prepareParsing(in, model);

        assertEquals("login-kp", view);
        verify(api).validateToken("abc123", "token");
        verify(api).fetchTotalRatings("abc123", "token");
        assertEquals("abc123", model.get("kpUserId"));
    }

    /** Буквенный id доходит и до фонового парсинга (startParsing). */
    @Test
    void alphabeticKpUserId_startParsing_passedToProvider() {
        KpRatingsProvider api = providerWithKey("api");
        MovieData movie = new MovieData();
        movie.setKpId(1L);
        movie.setName("Фильм");
        movie.setKpRating(5);
        when(api.fetchRatings(eq("abc123"), eq("token"), any(ImportProgress.class), any()))
                .thenReturn(List.of(movie));
        ImportProgress progress = new ImportProgress();
        ProcessCoordinator coordinator = new ProcessCoordinator();
        Processor processor = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                            List.of(api), mock(LogFileService.class),
                                            progress, coordinator);

        String view = processor.startParsing("abc123", "C:\\tmp", "api", "token", 1, new ExtendedModelMap());

        assertEquals("importing-parsing", view);
        awaitCompleted(progress, 5000);
        assertEquals("parsing", progress.getCompletedStage());
        assertNull(progress.getResult().getErrorMessage());
    }

    /** Пробельный ввод id считается пустым («empty KP user ID») — возврат на форму. */
    @Test
    void whitespaceOnlyKpUserId_prepareParsing_rejected() {
        InputData in = apiInput("token");
        in.setKpUserId("   ");
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor(providerWithKey("api")).prepareParsing(in, model);

        assertEquals("method-form", view);
        assertEquals("empty KP user ID", model.get("errorMessage"));
    }

    // ---- формат-валидация ID профиля КП ----

    /** Невалидный формат id (слэш, вопрос, кириллица, пробел, >64 симв.) — сообщение валидации, провайдер не вызывается. */
    @Test
    void invalidFormatKpUserId_prepareParsing_rejectedWithoutProviderCall() {
        KpRatingsProvider api = providerWithKey("api");
        List<String> invalidIds = List.of("abc/123", "a?b", "кириллица", "ab cd", "id:1", "u".repeat(65));
        for (String id : invalidIds) {
            InputData in = apiInput("token");
            in.setKpUserId(id);
            ExtendedModelMap model = new ExtendedModelMap();

            String view = processor(api).prepareParsing(in, model);

            assertEquals("method-form", view, "id=" + id);
            Object message = model.get("errorMessage");
            assertNotNull(message, "id=" + id);
            assertTrue(message.toString().contains("Некорректный ID пользователя Кинопоиска"),
                       "id=" + id + ", сообщение: " + message);
        }
        verify(api, never()).validateToken(any(), any());
        verify(api, never()).fetchTotalRatings(any(), any());
        verify(api, never()).fetchRatings(any(), any(), any(), any());
    }

    /** Граничный валидный id ровно 64 символа проходит до провайдера. */
    @Test
    void max64CharsKpUserId_prepareParsing_accepted() {
        String id = "u".repeat(64);
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchTotalRatings(id, "token")).thenReturn(3);
        InputData in = apiInput("token");
        in.setKpUserId(id);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor(api).prepareParsing(in, model);

        assertEquals("login-kp", view);
        verify(api).validateToken(id, "token");
        verify(api).fetchTotalRatings(id, "token");
    }

    /** Невалидный формат id в startParsing (прямой POST мимо формы) — отказ до вызова провайдера. */
    @Test
    void invalidFormatKpUserId_startParsing_rejectedWithoutProviderCall() {
        KpRatingsProvider api = providerWithKey("api");
        ImportProgress progress = new ImportProgress();
        ProcessCoordinator coordinator = new ProcessCoordinator();
        Processor processor = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                            List.of(api), mock(LogFileService.class),
                                            progress, coordinator);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor.startParsing("abc/123", "C:\\tmp", "api", "token", 25, model);

        assertEquals("error", view);
        assertTrue(((String) model.get("errorMessage")).contains("Некорректный ID"));
        verify(api, never()).fetchRatings(any(), any(), any(), any());
        assertFalse(coordinator.isRunning(), "слот координатора не должен заниматься");
    }

    // ---- обработка исключений провайдера/подготовки ----

    /** Исключение провайдера при чтении счётчика — понятное сообщение на форме, а не 500. */
    @Test
    void fetchTotalRatingsFails_prepareParsing_returnsToFormWithClearMessage() {
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchTotalRatings("7", "token")).thenThrow(new IllegalStateException("Selenium упал"));
        ProcessCoordinator coordinator = new ProcessCoordinator();
        Processor processor = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                            List.of(api), mock(LogFileService.class),
                                            new ImportProgress(), coordinator);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor.prepareParsing(apiInput("token"), model);

        assertEquals("method-form", view);
        String message = (String) model.get("errorMessage");
        assertNotNull(message);
        assertTrue(message.contains("Не удалось получить количество оценок"),
                   "фактическое сообщение: " + message);
        assertFalse(coordinator.isRunning());
        verify(api, never()).fetchRatings(any(), any(), any(), any());
    }

    /** Сбой формирования имени дампа (setKpDumpName) — понятное сообщение на форме. */
    @Test
    void dumpNamePreparationFails_prepareParsing_showsClearMessageOnForm() {
        KpRatingsProvider api = providerWithKey("api");
        LogFileService logFile = mock(LogFileService.class);
        doThrow(new IllegalStateException("bad dump name")).when(logFile).setKpDumpName(anyString(), anyString());
        ExtendedModelMap model = new ExtendedModelMap();

        String view = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                    List.of(api), logFile, new ImportProgress(), new ProcessCoordinator())
                .prepareParsing(apiInput("token"), model);

        assertEquals("method-form", view);
        String message = (String) model.get("errorMessage");
        assertNotNull(message);
        assertTrue(message.contains("Не удалось подготовить директорию"), message);
        verify(api, never()).fetchRatings(any(), any(), any(), any());
    }

    /** Сбой открытия браузера КП (Selenium) — понятное сообщение на форме, а не 500. */
    @Test
    void openBrowserFails_prepareParsing_returnsToFormWithClearMessage() {
        KpRatingsProvider selenium = providerWithKey("selenium");
        AuthManager authManager = mock(AuthManager.class);
        doThrow(new IllegalStateException("Chrome не стартовал")).when(authManager).openBrowserAndWaitLogin();
        Processor processor = new Processor(authManager, mock(ImdbNotesExporter.class),
                                            List.of(selenium), mock(LogFileService.class),
                                            new ImportProgress(), new ProcessCoordinator());
        InputData in = apiInput("token");
        in.setParserType("selenium");
        in.setApiToken(null);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor.prepareParsing(in, model);

        assertEquals("method-form", view);
        String message = (String) model.get("errorMessage");
        assertNotNull(message);
        assertTrue(message.contains("Не удалось открыть браузер Кинопоиска"),
                   "фактическое сообщение: " + message);
        verify(selenium, never()).fetchTotalRatings(any(), any());
        verify(selenium, never()).fetchRatings(any(), any(), any(), any());
    }

    /**
     * Легитимный null от fetchTotalRatings (провайдер сам не смог определить счётчик) —
     * НЕ ошибка: этап стартует штатно (страница входа КП) без сообщения об ошибке.
     */
    @Test
    void nullTotalRatings_prepareParsing_showsLoginKpWithoutError() {
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchTotalRatings("7", "token")).thenReturn(null);
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor(api).prepareParsing(apiInput("token"), model);

        assertEquals("login-kp", view);
        assertNull(model.get("errorMessage"), "легитимный null счётчика — не ошибка");
    }

    /** 402 при проверке токена (лимит/блокировка ключа) — отдельное сообщение на форме. */
    @Test
    void apiToken402_prepareParsing_showsLimitOrBlockedMessage() {
        KpRatingsProvider api = providerWithKey("api");
        doThrow(new HttpClientErrorException(HttpStatus.PAYMENT_REQUIRED))
                .when(api).validateToken(eq("7"), eq("bad-token"));
        ExtendedModelMap model = new ExtendedModelMap();

        String view = processor(api).prepareParsing(apiInput("bad-token"), model);

        assertEquals("method-form", view);
        String message = (String) model.get("errorMessage");
        assertNotNull(message);
        assertTrue(message.contains("402"), message);
        assertTrue(message.contains("лимит") || message.contains("заблокирован"), message);
    }

    /** Ф3б: 403 в фоне (лимит/блокировка ключа) — отдельное сообщение о лимите, не «токен недействителен». */
    @Test
    void fatal403DuringParsing_completesWithLimitMessage() {
        KpRatingsProvider api = providerWithKey("api");
        when(api.fetchRatings(eq("7"), eq("token"), any(ImportProgress.class), any()))
                .thenThrow(new HttpClientErrorException(HttpStatus.FORBIDDEN));
        ImportProgress progress = new ImportProgress();
        ProcessCoordinator coordinator = new ProcessCoordinator();
        Processor processor = new Processor(mock(AuthManager.class), mock(ImdbNotesExporter.class),
                                            List.of(api), mock(LogFileService.class),
                                            progress, coordinator);

        String view = processor.startParsing("7", "C:\\tmp", "api", "token", 25, new ExtendedModelMap());

        assertEquals("importing-parsing", view);
        awaitCompleted(progress, 5000);
        awaitCoordinatorReleased(coordinator, 5000);

        assertEquals("parsing", progress.getCompletedStage());
        AppResult result = progress.getResult();
        assertNotNull(result);
        String message = result.getErrorMessage();
        assertTrue(message.contains("403"), "фактическое сообщение: " + message);
        assertTrue(message.contains("лимит") || message.contains("заблокирован"), message);
        assertFalse(message.contains("Токен недействителен"), message);
        assertFalse(coordinator.isRunning());
    }
}
