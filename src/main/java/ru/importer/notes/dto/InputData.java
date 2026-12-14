package ru.importer.notes.dto;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class InputData {

    /**
     * Идентификатор пользователя Кинопоиска (из URL профила kinopoisk.ru/user/USER_ID/).
     * Строка, а не число: id профиля КП может содержать буквы.
     */
    private String kpUserId;

    /** Путь к директории для лог-файлов. */
    private String logDirectory;

    /** Способ парсинга КП: selenium или api. */
    private String parserType;

    /** API-токен Кинопоиска (обязателен при parserType=api). */
    private String apiToken;

}
