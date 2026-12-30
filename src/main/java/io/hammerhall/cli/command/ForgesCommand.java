package io.hammerhall.cli.command;

import io.hammerhall.cli.ApiClient;
import io.hammerhall.cli.Args;
import io.hammerhall.cli.CliException;
import io.hammerhall.cli.Console;
import io.hammerhall.cli.Context;
import io.hammerhall.cli.Json;
import io.hammerhall.cli.Msg;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Мои кузни: что куплено и до какого дня, и где есть бесплатные задачи (0.4.0).
 *
 * <h3>Зачем</h3>
 *
 * Хаб открывается без кузен и спрашивает, какие скачать. Чтобы предложить
 * человеку его кузни, нужен ответ на вопрос «что у меня есть», а знает его
 * только платформа. Команда работает где угодно: кузница рядом не нужна.
 *
 * <p>Без входа — не ошибка: список бесплатного виден гостю и на сайте.
 *
 * <h3>{@code --plain} — для скрипта</h3>
 *
 * Строка на кузню, поля через табуляцию: {@code mine|free}, идентификатор,
 * имя, пояснение словами. Гостю первой приходит строка {@code guest}.
 * Прочие строки (предупреждения клиента) табуляции не содержат — скрипт
 * отличает их по ней. Формат — контракт с хабом: менять только добавляя поля
 * в конец.
 */
public final class ForgesCommand implements Command {

    /**
     * День конца подписки — по Москве. В контейнере пояс — UTC, и подписка
     * «до полуночи» по Москве показывалась бы там на день раньше, чем на сайте.
     */
    private static final DateTimeFormatter DAY =
            DateTimeFormatter.ofPattern("dd.MM.yyyy").withZone(ZoneId.of("Europe/Moscow"));

    /** Кузня продаётся и в ней есть задачи — слово платформы ({@code ForgeShowcase.state}). */
    private static final String OPEN = "open";

    record Forge(String id, String name, String note) {
    }

    /** @param mine {@code null} — вход не выполнен, это гость */
    record Forges(List<Forge> mine, List<Forge> free) {
    }

    @Override
    public String name() {
        return "forges";
    }

    @Override
    public Set<String> flags() {
        return Set.of("--plain");
    }

    @Override
    public int run(Args args, Context context) {
        args.requireCount(0, 0, "hammerhall forges");
        Forges forges = ask(context);
        if (args.has("--plain")) {
            plain(context.console(), forges);
        } else {
            print(context.console(), forges);
        }
        return 0;
    }

    private static Forges ask(Context context) {
        List<Forge> mine = mine(context);
        Set<String> owned = new HashSet<>();
        if (mine != null) {
            mine.forEach(forge -> owned.add(forge.id()));
        }
        List<Forge> free = new ArrayList<>();
        try (ApiClient api = context.anonymous()) {
            for (Json.Node forge : api.get("forges").body().items()) {
                String id = forge.get("id").string();
                long tasks = forge.get("freeTasks").asLong(0);
                if (OPEN.equals(forge.get("state").text()) && tasks > 0 && !owned.contains(id)) {
                    free.add(new Forge(id, name(forge.get("displayName"), id), Msg.t("forges.free.note", tasks)));
                }
            }
        }
        return new Forges(mine, free);
    }

    /** Подписки человека; {@code null} — ключа нет или платформа его не приняла. */
    private static List<Forge> mine(Context context) {
        String key = context.credentials().token(context.platform());
        if (key == null) {
            return null;
        }
        try (ApiClient api = context.withToken(key)) {
            List<Forge> mine = new ArrayList<>();
            for (Json.Node own : api.get("auth", "me").body().get("subscriptions").items()) {
                String id = own.get("forgeId").string();
                mine.add(new Forge(id, name(own.get("forgeName"), id), term(own)));
            }
            return mine;
        } catch (CliException e) {
            if (e.status() == 401) {
                // Ключ устарел: список бесплатного человек всё равно увидит, а войти заново — подскажут слова.
                context.console().warn(e.getMessage());
                return null;
            }
            throw e;
        }
    }

    /**
     * Уровень и срок словами. {@code validUntil} без значения — подписка
     * бессрочная, и это говорится вслух, а не пустым местом. Если следом
     * стоит другой уровень, {@code validUntil} — конец всей цепочки, а день
     * смены — {@code next.from}.
     */
    static String term(Json.Node own) {
        String tier = tier(own.get("tier").text());
        Json.Node next = own.get("next");
        String change = day(next.get("from").text());
        String until = day(next.get("until").text());
        if (change != null && until != null) {
            return Msg.t("forges.term.next", tier, change, tier(next.get("tier").text()), until);
        }
        String end = day(own.get("validUntil").text());
        return end == null ? Msg.t("forges.term.forever", tier) : Msg.t("forges.term.until", tier, end);
    }

    private static String tier(String tier) {
        return "sub_plus".equals(tier) ? Msg.t("forges.tier.plus") : Msg.t("forges.tier.sub");
    }

    private static String day(String instant) {
        if (instant == null || instant.isBlank()) {
            return null;
        }
        try {
            return DAY.format(Instant.parse(instant.trim()));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Имя для показа; нет — идентификатор. Табуляция и перевод строки сломали бы {@code --plain}. */
    private static String name(Json.Node name, String id) {
        String text = name.text();
        return text == null || text.isBlank() ? id : text.strip().replaceAll("\\s+", " ");
    }

    private static void print(Console console, Forges forges) {
        console.print("");
        if (forges.mine() == null) {
            console.dim(Msg.t("forges.guest"));
        } else if (forges.mine().isEmpty()) {
            console.dim(Msg.t("forges.mine.none"));
        } else {
            console.print(Msg.t("forges.mine"));
            forges.mine().forEach(forge -> row(console, forge));
        }
        if (!forges.free().isEmpty()) {
            console.print("");
            console.print(Msg.t("forges.free"));
            forges.free().forEach(forge -> row(console, forge));
        }
        console.print("");
    }

    private static void row(Console console, Forge forge) {
        console.print(Msg.t("forges.row", forge.name(), forge.id(), forge.note()));
    }

    private static void plain(Console console, Forges forges) {
        if (forges.mine() == null) {
            console.print("guest");
        } else {
            forges.mine().forEach(forge -> console.print(line("mine", forge)));
        }
        forges.free().forEach(forge -> console.print(line("free", forge)));
    }

    private static String line(String kind, Forge forge) {
        return String.join("\t", kind, forge.id(), forge.name(), forge.note());
    }
}
