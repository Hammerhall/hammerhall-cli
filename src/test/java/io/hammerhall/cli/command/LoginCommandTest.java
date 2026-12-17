package io.hammerhall.cli.command;

import io.hammerhall.cli.FakePlatform;
import io.hammerhall.cli.Json;
import io.hammerhall.cli.Machine;
import io.hammerhall.cli.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static io.hammerhall.cli.FakePlatform.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Вход — сквозняком: строка, ввод, настоящий сервер, файл ключей, код возврата.
 * До 0.2.0 вход по паролю был покрыт на 43 %, потому что команду нельзя
 * было запустить целиком (ревью CLI №1, АРХ-2).
 */
@DisplayName("login и logout")
class LoginCommandTest {

    @TempDir
    Path temp;

    private FakePlatform platform;
    private World world;

    @BeforeEach
    void setUp() throws IOException {
        platform = new FakePlatform();
        world = new World(temp).platform(platform);
        world.env.put("COMPUTERNAME", "mira-laptop.corp.example");
    }

    @AfterEach
    void tearDown() {
        platform.close();
    }

    @Test
    @DisplayName("почта и пароль → ключ сохранён в ~/.hammerhall/credentials → проверен")
    void exchangesAndSaves() throws IOException {
        platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"key-a1b2\"}"))
                .on("GET", "/profile", json(200, "[]"));
        world.terminal = true;
        world.lines.add("  ученик@hammerhall.io ");
        world.secrets.add("пароль-с-кириллицей");

        assertThat(world.run("login")).isZero();

        Json.Node body = Json.parse(platform.last("POST", "/auth/token").body());
        assertThat(body.get("email").string()).isEqualTo("ученик@hammerhall.io");
        assertThat(body.get("password").string()).isEqualTo("пароль-с-кириллицей");
        // 🔑 0.3.0: номер и имя компьютера — платформа гасит прежний ключ этого компьютера сама
        String id = body.get("machine").get("id").string();
        assertThat(id).matches("[0-9a-f]{32}");
        assertThat(Files.readString(world.home.resolve(".hammerhall/machine")).strip()).isEqualTo(id);
        assertThat(body.get("machine").get("name").string())
                .isEqualTo("mira-laptop · " + Machine.system(System.getProperty("os.name")));
        assertThat(Files.readString(world.credentials())).contains(platform.url() + "=key-a1b2");
        assertThat(platform.last("GET", "/profile").header("Authorization")).isEqualTo("Bearer key-a1b2");
        assertThat(world.out()).contains("Почта: ").contains("Ключ получен и сохранён").doesNotContain("НЕ скрывается");
        assertThat(world.prompts).containsExactly("Пароль: ");
    }

    @Test
    @DisplayName("🔴 ВЫС-7: не терминал — ввод не скрыт, и человек об этом предупреждён")
    void warnsWhenVisible() {
        platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"key\"}")).on("GET", "/profile", json(200, "[]"));
        world.terminal = false;
        world.lines.add("a@b");
        world.secrets.add("p");
        assertThat(world.run("login")).isZero();
        assertThat(world.out()).contains("НЕ скрывается");
    }

    @Test
    @DisplayName("🔴 ВЫС-8: /profile отказал — ключ всё равно СОХРАНЁН, а не потерян; только предупреждение")
    void savesBeforeVerifying() throws IOException {
        platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"fresh-key\"}"))
                .on("GET", "/profile", json(401, "{}"));
        world.lines.add("a@b");
        world.secrets.add("p");

        assertThat(world.run("login")).isZero();

        assertThat(Files.readString(world.credentials())).contains("fresh-key");
        assertThat(world.out()).contains("Ключ сохранён, но платформа его пока не приняла");
    }

    @Test
    @DisplayName("проверка упала по сети — тоже предупреждение, ключ на месте")
    void verifyNetworkFailure() throws IOException {
        platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"fresh-key\"}"))
                .on("GET", "/profile", json(500, "{\"message\":\"сбой\\nвторая строка\"}"));
        world.lines.add("a@b");
        world.secrets.add("p");
        assertThat(world.run("login")).isZero();
        assertThat(world.out()).contains("Проверить ключ сейчас не удалось").doesNotContain("вторая строка");
        assertThat(Files.readString(world.credentials())).contains("fresh-key");
    }

    @Test
    @DisplayName("401 на входе — «почта или пароль», а не «перевыпустите ключ»; 403 — «подтвердите почту»")
    void refusals() {
        platform.on("POST", "/auth/token", json(401, "{}"), json(403, "{}"), json(500, "{}"));
        for (String expected : new String[]{"Не подошли почта или пароль", "Почта не подтверждена", "500"}) {
            world.clear();
            world.lines.add("a@b");
            world.secrets.add("p");
            assertThat(world.run("login")).isEqualTo(expected.equals("500") ? 3 : 2);
            assertThat(world.err()).contains(expected).doesNotContain("перевыпустите");
        }
        assertThat(world.credentials()).doesNotExist();
    }

    @Test
    @DisplayName("ответ без ключа или с мусором — не тишина в файл, а ошибка")
    void badKeys() {
        assertThatThrownBy(() -> LoginCommand.extractKey(Json.parse("{\"token\":\"x\"}")))
                .hasMessageContaining("ключа в ответе нет");
        assertThatThrownBy(() -> LoginCommand.extractKey(Json.parse("{\"apiToken\":\"ключ\"}")))
                .hasMessageContaining("неожиданном виде");
        assertThat(LoginCommand.extractKey(Json.parse("{\"apiToken\":\" abc \"}"))).isEqualTo("abc");
    }

    @Test
    @DisplayName("пустая почта, пустой пароль — запрос не уходит")
    void emptyInput() {
        world.lines.add(" ");
        assertThat(world.run("login")).isEqualTo(2);
        assertThat(world.err()).contains("Почта не введена");
        world.lines.add("a@b");
        assertThat(world.run("login")).isEqualTo(2);
        assertThat(world.err()).contains("Пароль не введён");
        assertThat(platform.seen()).isEmpty();
    }

    @Test
    @DisplayName("--token — вставить ключ из кабинета; мусор — понятная ошибка")
    void pastedKey() throws IOException {
        platform.on("GET", "/profile", json(200, "[]"));
        world.secrets.add("  pasted-key-9  ");
        assertThat(world.run("login", "--token")).isZero();
        assertThat(Files.readString(world.credentials())).contains("=pasted-key-9");

        world.secrets.add("ключ кириллицей");
        assertThat(world.run("login", "--token")).isEqualTo(2);
        assertThat(world.err()).contains("Ключ выглядит неправильно");
        world.secrets.add("   ");
        assertThat(world.run("login", "--token")).isEqualTo(2);
        assertThat(world.err()).contains("Пустой ключ");
    }

    @Test
    @DisplayName("ключ аргументом — отказ: он остался бы в истории терминала")
    void keyAsArgumentRejected() {
        assertThat(world.run("login", "abc123")).isEqualTo(2);
        assertThat(world.err()).contains("аргументом не принимается");
    }

    @Test
    @DisplayName("🔑 вход работает и вне кузницы: ключ теперь один на машину (АРХ-3)")
    void outsideForge() throws IOException {
        platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"k\"}")).on("GET", "/profile", json(200, "[]"));
        world.workDir = Files.createDirectories(world.home.resolve("anywhere"));
        world.lines.add("a@b");
        world.secrets.add("p");
        assertThat(world.run("login")).isZero();
    }

    // ---------- 0.3.0: один компьютер — один ключ (доска 32) ----------

    private static final String WHOAMI =
            "{\"id\":7,\"label\":\"mira-laptop · Windows\",\"expiresAt\":\"2027-03-17T12:00:00Z\",\"source\":\"client\"}";

    private void typed() {
        world.lines.add("mira@example.com");
        world.secrets.add("p");
    }

    private long count(String method, String path) {
        return platform.seen().stream().filter(x -> x.method().equals(method) && x.path().equals(path)).count();
    }

    @Nested
    @DisplayName("ключ этого компьютера уже есть")
    class Already {

        @Test
        @DisplayName("🔑 ключ работает — «уже вошёл», с меткой и сроком; новый ключ НЕ выпускается, пароль не спрашивается")
        void alreadyIn() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("GET", "/auth/token", json(200, WHOAMI));

            assertThat(world.run("login")).isZero();

            assertThat(world.out()).contains("Этот компьютер уже вошёл").contains("«mira-laptop · Windows»")
                    .contains("17.03.2027").contains("во всех кузнях").contains("hammerhall login --again");
            assertThat(platform.last("GET", "/auth/token").header("Authorization")).isEqualTo("Bearer k1");
            assertThat(count("POST", "/auth/token")).isZero();
            assertThat(world.prompts).isEmpty();
            assertThat(Files.readString(world.credentials())).contains("=k1");
            assertThat(world.home.resolve(".hammerhall/machine")).as("номер заводится только при входе").doesNotExist();
        }

        @Test
        @DisplayName("платформа старше доски 32 (GET /auth/token — 405 или 404) — проверка профилем, как в 0.2.0")
        void olderPlatform() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("GET", "/auth/token", json(405, "{}"), json(404, "{}"))
                    .on("GET", "/profile", json(200, "[]"));
            for (int i = 0; i < 2; i++) {
                world.clear();
                assertThat(world.run("login")).isZero();
                assertThat(world.out()).contains("Этот компьютер уже вошёл").contains("--again");
            }
            assertThat(count("POST", "/auth/token")).isZero();
        }

        @Test
        @DisplayName("старая платформа и ключ мёртв (профиль — 401) — обычный вход")
        void olderPlatformDeadKey() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("GET", "/auth/token", json(405, "{}"))
                    .on("GET", "/profile", json(401, "{}"), json(200, "[]"))
                    .on("POST", "/auth/token", json(200, "{\"apiToken\":\"k2\"}"))
                    .on("DELETE", "/auth/token", json(405, "{}"));
            typed();
            assertThat(world.run("login")).isZero();
            assertThat(Files.readString(world.credentials())).contains("=k2");
            assertThat(world.out()).contains("Прежний ключ этого компьютера отозвать не удалось");
        }

        @Test
        @DisplayName("ключ истёк или отозван (401) — обычный вход; прежний гасить нечего — молча")
        void deadKey() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("GET", "/auth/token", json(401, "{}"))
                    .on("POST", "/auth/token", json(200, "{\"apiToken\":\"k2\",\"replaced\":0}"))
                    .on("DELETE", "/auth/token", json(401, "{}"))
                    .on("GET", "/profile", json(200, "[]"));
            typed();

            assertThat(world.run("login")).isZero();

            assertThat(Files.readString(world.credentials())).contains("=k2").doesNotContain("k1");
            assertThat(platform.last("DELETE", "/auth/token").header("Authorization")).isEqualTo("Bearer k1");
            assertThat(world.all()).doesNotContain("отозван").doesNotContain("не удалось");
        }

        @Test
        @DisplayName("🔴 нет связи или сбой при проверке — свои слова, код 3, ключ не тронут, новый не выпущен")
        void checkFails() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("GET", "/auth/token", json(503, "{}"), json(500, "{}"));
            for (int i = 0; i < 2; i++) {
                world.clear();
                assertThat(world.run("login")).isEqualTo(3);
                assertThat(world.err()).contains("Не проверить ключ этого компьютера").contains("--again");
            }
            assertThat(count("POST", "/auth/token")).isZero();
            assertThat(Files.readString(world.credentials())).contains("=k1");
        }

        @Test
        @DisplayName("платформа недоступна вовсе (соединение отвергнуто) — то же, код 3")
        void unreachable() throws IOException {
            world.loggedIn(platform, "k1");
            platform.close();
            assertThat(world.run("login")).isEqualTo(3);
            assertThat(world.err()).contains("Не проверить ключ этого компьютера");
            assertThat(Files.readString(world.credentials())).contains("=k1");
        }

        @Test
        @DisplayName("отказ платформы (403 — не приняты документы) — её слова, код 2")
        void refusedByPlatform() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("GET", "/auth/token", json(403, "{\"message\":\"Документы платформы обновились\"}"));
            assertThat(world.run("login")).isEqualTo(2);
            assertThat(world.err()).contains("Документы платформы обновились").doesNotContain("Не проверить");
        }

        @Test
        @DisplayName("слова «уже вошёл»: метка и срок, только срок, только метка, ничего")
        void alreadyText() {
            assertThat(LoginCommand.alreadyText(Json.parse(WHOAMI))).contains("«mira-laptop · Windows»").contains("17.03.2027");
            assertThat(LoginCommand.alreadyText(Json.parse("{\"label\":\" \",\"expiresAt\":\"2027-03-17T12:00:00Z\"}")))
                    .contains("ключ действует до 17.03.2027").doesNotContain("«");
            assertThat(LoginCommand.alreadyText(Json.parse("{\"label\":\"домашний\",\"expiresAt\":null}")))
                    .contains("«домашний»").doesNotContain("действует до");
            assertThat(LoginCommand.alreadyText(Json.parse("{\"expiresAt\":\"не дата\"}")))
                    .isEqualTo(LoginCommand.alreadyText(Json.parse("{}"))).contains("работает во всех кузнях");
        }
    }

    @Nested
    @DisplayName("login --again и --token — ключ этого компьютера заменяется")
    class Again {

        @Test
        @DisplayName("🔑 --again: без проверки, с номером компьютера; платформа погасила прежний (replaced) — сказано, DELETE не нужен")
        void againReplacedByPlatform() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"k2\",\"replaced\":1}"))
                    .on("GET", "/profile", json(200, "[]"));
            typed();

            assertThat(world.run("login", "--again")).isZero();

            assertThat(count("GET", "/auth/token")).isZero();
            assertThat(count("DELETE", "/auth/token")).isZero();
            assertThat(Json.parse(platform.last("POST", "/auth/token").body()).get("machine").get("id").string())
                    .matches("[0-9a-f]{32}");
            assertThat(world.out()).contains("Ключ получен и сохранён").contains("Прежний ключ этого компьютера отозван");
            assertThat(Files.readString(world.credentials())).contains("=k2").doesNotContain("k1");
        }

        @Test
        @DisplayName("--again: платформа не гасила (ключ без номера, от 0.2.x) — клиент гасит прежний сам, DELETE с ним")
        void againRevokesItself() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"k2\"}"))
                    .on("DELETE", "/auth/token", new FakePlatform.Reply(204, "", java.util.Map.of()))
                    .on("GET", "/profile", json(200, "[]"));
            typed();

            assertThat(world.run("login", "--again")).isZero();

            assertThat(platform.last("DELETE", "/auth/token").header("Authorization")).isEqualTo("Bearer k1");
            assertThat(world.out()).contains("Прежний ключ этого компьютера отозван");
        }

        @Test
        @DisplayName("--again: погасить прежний не вышло — жёлтое предупреждение, новый ключ сохранён, код 0")
        void againRevokeFails() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"k2\"}"))
                    .on("DELETE", "/auth/token", json(500, "{\"message\":\"упало\"}"))
                    .on("GET", "/profile", json(200, "[]"));
            typed();
            assertThat(world.run("login", "--again")).isZero();
            assertThat(world.out()).contains("отозвать не удалось").contains("hammerhall.io/settings/key");
            assertThat(Files.readString(world.credentials())).contains("=k2");
        }

        @Test
        @DisplayName("🔑 предел (409) — слова платформы как есть, ключ на диске не тронут")
        void limit() throws IOException {
            world.loggedIn(platform, "k1");
            String words = "Ключей 5 из 5 — чтобы войти на этом компьютере, отзови ненужный: hammerhall.io/settings/key";
            platform.on("POST", "/auth/token", json(409, "{\"message\":\"" + words + "\"}"));
            typed();
            assertThat(world.run("login", "--again")).isEqualTo(2);
            assertThat(world.err()).contains(words).doesNotContain("409");
            assertThat(Files.readString(world.credentials())).contains("=k1");
            assertThat(count("DELETE", "/auth/token")).isZero();
        }

        @Test
        @DisplayName("--token: ключ из кабинета ложится, прежний этого компьютера гасится DELETE с ним; тот же ключ — не гасится")
        void tokenReplaces() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("DELETE", "/auth/token", new FakePlatform.Reply(204, "", java.util.Map.of()))
                    .on("GET", "/profile", json(200, "[]"));
            world.secrets.add("k3");
            assertThat(world.run("login", "--token")).isZero();
            assertThat(platform.last("DELETE", "/auth/token").header("Authorization")).isEqualTo("Bearer k1");
            assertThat(world.out()).contains("Прежний ключ этого компьютера отозван");
            assertThat(Files.readString(world.credentials())).contains("=k3");

            world.clear();
            world.secrets.add("k3");
            assertThat(world.run("login", "--token")).isZero();
            assertThat(count("DELETE", "/auth/token")).as("тот же ключ — гасить нечего").isEqualTo(1);
            assertThat(world.out()).doesNotContain("отозван");
        }

        @Test
        @DisplayName("номер компьютера один на все входы; испорченный — заводится заново; права 600")
        void machineIdStable() throws IOException {
            platform.on("POST", "/auth/token", json(200, "{\"apiToken\":\"k\",\"replaced\":0}"))
                    .on("GET", "/profile", json(200, "[]"));
            typed();
            assertThat(world.run("login", "--again")).isZero();
            String first = Json.parse(platform.last("POST", "/auth/token").body()).get("machine").get("id").string();
            typed();
            assertThat(world.run("login", "--again")).isZero();
            assertThat(Json.parse(platform.last("POST", "/auth/token").body()).get("machine").get("id").string())
                    .isEqualTo(first);

            Path file = world.home.resolve(".hammerhall/machine");
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
            }
            Files.writeString(file, "не номер\n");
            typed();
            assertThat(world.run("login", "--again")).isZero();
            String fresh = Json.parse(platform.last("POST", "/auth/token").body()).get("machine").get("id").string();
            assertThat(fresh).matches("[0-9a-f]{32}").isNotEqualTo(first);
            assertThat(Files.readString(file).strip()).isEqualTo(fresh);
        }
    }

    @Nested
    @DisplayName("logout — погасить на платформе, потом стереть")
    class Logout {

        @Test
        @DisplayName("🔑 погашен — «отозван и стёрт»; DELETE с самим ключом")
        void revoked() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("DELETE", "/auth/token", new FakePlatform.Reply(204, "", java.util.Map.of()));
            assertThat(world.run("logout")).isZero();
            assertThat(platform.last("DELETE", "/auth/token").header("Authorization")).isEqualTo("Bearer k1");
            assertThat(world.out()).contains("Ключ отозван и стёрт с этого компьютера");
            assertThat(Files.readString(world.credentials())).doesNotContain("k1");
        }

        @Test
        @DisplayName("ключ уже не действовал (401) — стёрт, и это сказано")
        void alreadyDead() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("DELETE", "/auth/token", json(401, "{}"));
            assertThat(world.run("logout")).isZero();
            assertThat(world.out()).contains("уже не действовал");
            assertThat(Files.readString(world.credentials())).doesNotContain("k1");
        }

        @Test
        @DisplayName("🔴 нет связи, сбой или старая платформа — стереть всё равно и сказать, где отозвать")
        void offline() throws IOException {
            world.loggedIn(platform, "k1");
            platform.on("DELETE", "/auth/token", json(500, "{}"), json(405, "{}"));
            for (int i = 0; i < 2; i++) {
                world.loggedIn(platform, "k1");
                world.clear();
                assertThat(world.run("logout")).isZero();
                assertThat(world.out()).contains("отозвать его на платформе не вышло").contains("hammerhall.io/settings/key");
                assertThat(Files.readString(world.credentials())).doesNotContain("k1");
            }
            world.loggedIn(platform, "k1");
            platform.close();
            world.clear();
            assertThat(world.run("logout")).isZero();
            assertThat(world.out()).contains("не вышло");
            assertThat(Files.readString(world.credentials())).doesNotContain("k1");
        }

        @Test
        @DisplayName("входа не было — так и сказано; лишний аргумент — ошибка вызова")
        void none() {
            assertThat(world.run("logout")).isZero();
            assertThat(world.out()).contains("и так не выполнен");
            assertThat(platform.seen()).isEmpty();
            assertThat(world.run("logout", "лишнее")).isEqualTo(2);
        }
    }
}
