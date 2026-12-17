package io.hammerhall.cli;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Этот компьютер — для платформы: постоянный номер и имя для метки ключа.
 *
 * <h3>🔑 Зачем (0.3.0, доска 32)</h3>
 *
 * До 0.3.0 каждый {@code login} выпускал новый ключ, а прежний на сервере
 * жил до конца срока. Человек, вошедший в трёх кузнях одного ноутбука,
 * тратил на него три ключа из трёх — и на работе войти уже не мог. Теперь
 * клиент присылает с почтой и паролем номер компьютера, и платформа гасит
 * прежний ключ ЭТОГО компьютера сама: один компьютер — один ключ.
 *
 * <h3>Номер</h3>
 *
 * 32 случайных шестнадцатеричных знака в {@code ~/.hammerhall/machine},
 * права 600 — как у ключа. Заводится при первом входе по паролю и не
 * меняется. Ничего о компьютере в номере нет: ни адреса, ни имени —
 * платформа хранит только его хеш. ⚠️ Скопировал {@code ~/.hammerhall}
 * на другой компьютер — для платформы это тот же компьютер, и вход там
 * погасит ключ первого; цена — один {@code login --again} на первом.
 *
 * <h3>Имя</h3>
 *
 * «mira-laptop · Windows» — имя компьютера и система, не длиннее
 * {@link #NAME_MAX}. Видит его только сам человек — меткой ключа в
 * «Настройки → Ключ», чтобы понимать, какой ключ где (владелец 17.12:
 * «Имя компьютера и система»).
 */
public final class Machine {

    static final String FILE = "machine";

    /** Метка ключа на платформе — не длиннее (V60). */
    public static final int NAME_MAX = 40;

    /** Что платформа принимает номером компьютера. */
    static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{32,64}");

    private static final SecureRandom RANDOM = new SecureRandom();

    private Machine() {
    }

    /** Номер этого компьютера; нет или испорчен — завести новый. */
    public static String id(Path home) {
        Path file = home.resolve(Credentials.DIR).resolve(FILE);
        try {
            if (Files.isRegularFile(file)) {
                String stored = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (ID.matcher(stored).matches()) {
                    return stored;
                }
            }
            byte[] bytes = new byte[16];
            RANDOM.nextBytes(bytes);
            String fresh = HexFormat.of().formatHex(bytes);
            SafeFiles.writeSecret(file, fresh + "\n");
            return fresh;
        } catch (IOException e) {
            throw new CliException(Msg.t("machine.write", file), e);
        }
    }

    /** Имя этого компьютера для метки ключа. */
    public static String name(Map<String, String> env) {
        return name(env, System.getProperty("os.name"), Machine::localHostName);
    }

    /**
     * Имя для метки: «хост · система». Хост — {@code COMPUTERNAME} (Windows),
     * {@code HOSTNAME}, иначе имя из сети; домен отрезается
     * ({@code mira-laptop.local} → {@code mira-laptop}). Не узнали хост —
     * только система.
     */
    static String name(Map<String, String> env, String osName, Supplier<String> network) {
        String os = system(osName);
        String host = clean(firstNonBlank(env.get("COMPUTERNAME"), env.get("HOSTNAME"), network.get()));
        int dot = host.indexOf('.');
        if (dot >= 0) {
            host = host.substring(0, dot).strip();
        }
        if (host.isEmpty()) {
            return cut(os, NAME_MAX);
        }
        String tail = " · " + os;
        if (tail.length() >= NAME_MAX) {
            return cut(os, NAME_MAX);
        }
        return cut(host, NAME_MAX - tail.length()) + tail;
    }

    /** Система — коротко: Windows, macOS, Linux; иначе — как назвала себя JVM. */
    public static String system(String osName) {
        String raw = clean(osName == null ? "" : osName);
        String lower = raw.toLowerCase(Locale.ROOT);
        if (lower.startsWith("windows")) {
            return "Windows";
        }
        if (lower.startsWith("mac") || lower.contains("darwin")) {
            return "macOS";
        }
        if (lower.startsWith("linux")) {
            return "Linux";
        }
        return raw.isEmpty() ? "?" : raw;
    }

    private static String localHostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    /** Управляющие знаки — вон, пробелы по краям — вон. */
    private static String clean(String text) {
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().filter(cp -> !Character.isISOControl(cp)).forEach(out::appendCodePoint);
        return out.toString().strip();
    }

    /** Обрезать по кодовым точкам, не разрывая суррогатную пару. */
    private static String cut(String text, int max) {
        if (text.codePointCount(0, text.length()) <= max) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, max)).strip();
    }
}
