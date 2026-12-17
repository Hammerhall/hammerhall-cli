package io.hammerhall.cli.command;

import io.hammerhall.cli.ApiClient;
import io.hammerhall.cli.Args;
import io.hammerhall.cli.CliException;
import io.hammerhall.cli.Console;
import io.hammerhall.cli.Context;
import io.hammerhall.cli.Credentials;
import io.hammerhall.cli.Input;
import io.hammerhall.cli.Json;
import io.hammerhall.cli.Machine;
import io.hammerhall.cli.Msg;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Получить ключ доступа и сохранить его.
 *
 * <h3>🔑 Почему команда спрашивает почту и пароль</h3>
 *
 * Клиент меняет почту и пароль на ключ сам ({@code POST /auth/token}) —
 * человек ключа не видит никогда. Пароль звучит один раз и никуда
 * не сохраняется. ⚠️ Честно про память: пароль читается в {@code char[]}
 * и затирается, но тело запроса неизбежно становится строкой — эта копия
 * живёт до сборки мусора; процесс живёт секунду, размен принят сознательно.
 *
 * <h3>🔴 Один компьютер — один ключ (0.3.0, доска 32)</h3>
 *
 * До 0.3.0 каждый вызов выпускал НОВЫЙ ключ, а прежний на сервере жил до
 * конца срока: вход в трёх кузнях одного ноутбука тратил три ключа из
 * трёх, и на работе войти было уже нельзя (владелец 17.12). Теперь:
 * <ul>
 *   <li>ключ на диске есть и платформа его принимает ({@code GET /auth/token})
 *       — «этот компьютер уже вошёл», новый ключ НЕ выпускается: ключ и так
 *       работает во всех кузнях;</li>
 *   <li>{@code --again} — войти заново (другой аккаунт, ключ украден): в теле
 *       входа едет номер и имя компьютера ({@link Machine}), и платформа гасит
 *       прежний ключ этого компьютера сама;</li>
 *   <li>{@code --token} — ключ из кабинета; прежний ключ этого компьютера
 *       гасится запросом {@code DELETE /auth/token} — с ним самим.</li>
 * </ul>
 * Платформа старше доски 32 ({@code GET /auth/token} — 404 или 405) —
 * проверка идёт по {@code GET /profile}, как в 0.2.0.
 *
 * <h3>🔴 Сначала сохранить, потом проверять (0.2.0)</h3>
 *
 * До 0.2.0 полученный ключ сначала проверялся запросом {@code GET /profile},
 * а сохранялся только после. Ответь {@code /profile} отказом по любой
 * причине — задержка, сбой сервиса профиля, — и свежий рабочий ключ не
 * сохранялся, а человек видел «выполните hammerhall login» — то, что только
 * что выполнил. Три попытки — три мёртвых ключа на сервере и ноль на диске
 * (ревью CLI №1, ВЫС-8). Теперь проверяется ФОРМА ответа — поле есть, ключ
 * печатаемый, — ключ сохраняется, и только потом, необязательным шагом,
 * спрашивается {@code /profile}; неудача там — жёлтое предупреждение,
 * а не потеря ключа.
 *
 * <h3>Ключ аргументом не принимается</h3>
 *
 * Аргумент остаётся в истории терминала и виден в списке процессов.
 * Вставить ключ из кабинета — {@code hammerhall login --token}, ввод скрытый.
 */
public final class LoginCommand implements Command {

    /** Печатаемый ASCII без пробелов — всё, что допустимо в значении заголовка. */
    private static final Pattern PRINTABLE_ASCII = Pattern.compile("[\\x21-\\x7E]+");

    /** Срок ключа — датой, как в «Настройки → Ключ». */
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd.MM.yyyy");

    /** Новый ключ и сколько ключей этого компьютера платформа погасила. */
    record Issued(String key, long replaced) {
    }

    @Override
    public String name() {
        return "login";
    }

    @Override
    public Set<String> flags() {
        return Set.of("--token", "--again");
    }

    @Override
    public int run(Args args, Context context) {
        if (!args.rest().isEmpty()) {
            throw new CliException(Msg.t("login.arg.rejected"));
        }
        // Ключи этой машины — до всего: ключ, оставшийся в кузнице от 0.1.x,
        // переезжает сюда и тоже считается ключом этого компьютера.
        Credentials credentials = context.credentials();
        String previous = credentials.token(context.platform());

        if (args.has("--token")) {
            String key = pasted(context);
            save(context, credentials, key);
            revokePrevious(context, previous, key);
            verify(context, key);
            return 0;
        }

        if (previous != null && !args.has("--again") && alreadyIn(context, previous)) {
            return 0;
        }

        Issued issued = exchange(context);
        save(context, credentials, issued.key());
        if (issued.replaced() > 0) {
            context.console().success(Msg.t("login.replaced"));
        } else {
            // Платформа старше доски 32 или прежний ключ выпущен без номера
            // компьютера (клиент 0.2.x) — погасить его самим.
            revokePrevious(context, previous, issued.key());
        }
        verify(context, issued.key());
        return 0;
    }

    private static void save(Context context, Credentials credentials, String key) {
        credentials.save(context.platform(), key);
        context.console().success(Msg.t("login.saved"));
        context.console().dim("  " + credentials.file());
    }

    /**
     * Ключ этого компьютера уже работает — сказать и не выпускать новый.
     *
     * @return {@code false} — ключ не принят (истёк, отозван): нужен обычный вход
     */
    private static boolean alreadyIn(Context context, String key) {
        Console console = context.console();
        try (ApiClient api = context.withToken(key)) {
            console.success(alreadyText(api.get("auth", "token").body()));
            console.dim(Msg.t("login.again.hint"));
            return true;
        } catch (CliException e) {
            if (e.status() == 401) {
                return false;
            }
            if (e.status() == 404 || e.status() == 405) {
                return alreadyInByProfile(context, key);
            }
            throw checkFailed(e);
        }
    }

    /** Платформа без {@code GET /auth/token}: проверить ключ, как 0.2.0, — профилем. */
    private static boolean alreadyInByProfile(Context context, String key) {
        try (ApiClient api = context.withToken(key)) {
            api.get("profile");
            context.console().success(Msg.t("login.already.plain"));
            context.console().dim(Msg.t("login.again.hint"));
            return true;
        } catch (CliException e) {
            if (e.status() == 401) {
                return false;
            }
            throw checkFailed(e);
        }
    }

    /** Связи нет или сбой у платформы — свои слова; отказ платформы (403, 426…) — её слова. */
    private static CliException checkFailed(CliException e) {
        if (e.status() == 0 || e.kind() != CliException.Kind.ERROR) {
            return new CliException(Msg.t("login.check.failed", firstLine(e.getMessage())),
                    e.kind() == CliException.Kind.ERROR ? CliException.Kind.UNAVAILABLE : e.kind(), e);
        }
        return e;
    }

    /** «Уже вошёл» — с меткой и сроком, если платформа их назвала. */
    static String alreadyText(Json.Node key) {
        String label = key.get("label").text();
        String until = day(key.get("expiresAt").text());
        boolean named = label != null && !label.isBlank();
        if (until != null) {
            return named ? Msg.t("login.already.key", label.strip(), until) : Msg.t("login.already.until", until);
        }
        return named ? Msg.t("login.already.label", label.strip()) : Msg.t("login.already.plain");
    }

    private static String day(String instant) {
        if (instant == null || instant.isBlank()) {
            return null;
        }
        try {
            return DAY.format(Instant.parse(instant.trim()).atZone(ZoneId.systemDefault()));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /**
     * Прежний ключ этого компьютера заменён — погасить его на платформе.
     * Он уже не действовал (401) — молча; не вышло — предупредить: новый
     * ключ сохранён и работает, прежний человек отзовёт в настройках.
     */
    private static void revokePrevious(Context context, String previous, String key) {
        if (previous == null || previous.equals(key)) {
            return;
        }
        try (ApiClient api = context.withToken(previous)) {
            api.send("DELETE", null, ApiClient.DEFAULT_TIMEOUT, "auth", "token");
            context.console().success(Msg.t("login.replaced"));
        } catch (CliException e) {
            if (e.status() != 401) {
                context.console().warn(Msg.t("login.revoke.failed", firstLine(e.getMessage())));
            }
        }
    }

    /** Спросить почту и пароль, обменять их на ключ — с номером и именем этого компьютера. */
    private Issued exchange(Context context) {
        Console console = context.console();
        Input input = context.input();
        console.print(Msg.t("login.intro"));
        if (!input.hidden()) {
            console.warn(Msg.t("login.visible"));
        }

        console.prompt(Msg.t("login.email"));
        String email = input.line();
        if (email == null || email.isBlank()) {
            throw new CliException(Msg.t("login.email.empty"));
        }
        char[] password = input.secret(Msg.t("login.password"));
        try {
            if (password.length == 0) {
                throw new CliException(Msg.t("login.password.empty"));
            }
            // ⚠️ Формат почты на клиенте НЕ проверяется: правила живут на
            // платформе, и второй их экземпляр здесь однажды разойдётся с первым.
            Map<String, Object> machine = new LinkedHashMap<>();
            machine.put("id", Machine.id(context.home()));
            machine.put("name", Machine.name(context.env()));
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("email", email.trim());
            request.put("password", new String(password));
            request.put("machine", machine);
            try (ApiClient api = context.anonymous()) {
                Json.Node answer = api.post(Json.write(request), ApiClient.DEFAULT_TIMEOUT, "auth", "token").body();
                return new Issued(extractKey(answer), Math.max(0, answer.get("replaced").asLong(0)));
            } catch (CliException e) {
                throw explain(e);
            }
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    /** Вставить готовый ключ из кабинета — скрытым вводом. */
    private String pasted(Context context) {
        Console console = context.console();
        console.print(Msg.t("login.token.hint"));
        if (!context.input().hidden()) {
            console.warn(Msg.t("login.visible"));
        }
        char[] typed = context.input().secret(Msg.t("login.token.prompt"));
        try {
            return normalize(new String(typed));
        } finally {
            Arrays.fill(typed, '\0');
        }
    }

    /**
     * Достать ключ из ответа. Имя поля — контракт платформы
     * ({@code TokenResponse.apiToken}); нет поля — не тишина, а ошибка.
     */
    static String extractKey(Json.Node response) {
        String token = response.get("apiToken").text();
        if (token == null) {
            throw new CliException(Msg.t("login.nokey"));
        }
        String trimmed = token.trim();
        if (!PRINTABLE_ASCII.matcher(trimmed).matches()) {
            throw new CliException(Msg.t("login.badkey"));
        }
        return trimmed;
    }

    /**
     * Отказ ручки входа — своими словами: здесь {@code 401} значит не
     * «ключ устарел», а «не подошли почта или пароль».
     */
    private static CliException explain(CliException failure) {
        return switch (failure.status()) {
            case 401 -> new CliException(Msg.t("login.401"), 401);
            case 403 -> new CliException(Msg.t("login.403"), 403);
            default -> failure;
        };
    }

    /** Проверить сохранённый ключ. Не вышло — предупредить, ключ не трогать. */
    private static void verify(Context context, String key) {
        try (ApiClient api = context.withToken(key)) {
            api.get("profile");
        } catch (CliException e) {
            context.console().warn(e.status() == 401
                    ? Msg.t("login.verify.rejected")
                    : Msg.t("login.verify.failed", firstLine(e.getMessage())));
        }
    }

    /**
     * Ключ из буфера обмена — к виду, пригодному для заголовка.
     *
     * <p>Пробелы по краям — результат копирования, обрезаются молча.
     * ⚠️ ASCII обязателен: ключ уезжает в заголовок {@code Authorization},
     * а кириллица там даёт {@code IllegalArgumentException} вместо внятного
     * «ключ выглядит неправильно». На ПАРОЛЬ правило не распространяется:
     * он уезжает в теле, в UTF-8, и кириллица там законна.
     */
    static String normalize(String raw) {
        String token = raw == null ? "" : raw.trim();
        if (token.isEmpty()) {
            throw new CliException(Msg.t("login.token.empty"));
        }
        if (!PRINTABLE_ASCII.matcher(token).matches()) {
            throw new CliException(Msg.t("login.token.bad"));
        }
        return token;
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        int nl = text.indexOf('\n');
        return nl < 0 ? text : text.substring(0, nl);
    }
}
