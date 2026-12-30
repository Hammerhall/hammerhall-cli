package io.hammerhall.cli.command;

import io.hammerhall.cli.FakePlatform;
import io.hammerhall.cli.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static io.hammerhall.cli.FakePlatform.json;
import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("forges — что куплено, до какого дня и где есть бесплатные задачи")
class ForgesCommandTest {

    private static final String SHOWCASE = """
            [
              {"id":"stream-forge","displayName":"Stream Forge","state":"open","tasks":638,"freeTasks":30},
              {"id":"spring-web-forge","displayName":"Spring Web Forge","state":"open","tasks":50,"freeTasks":5},
              {"id":"spring-data-forge","displayName":"Spring Data Forge","state":"in-work","tasks":3,"freeTasks":3},
              {"id":"closed-forge","displayName":"Closed Forge","state":"open","tasks":10,"freeTasks":0}
            ]""";

    @TempDir
    Path temp;

    private FakePlatform platform;
    private World world;

    @BeforeEach
    void setUp() throws IOException {
        platform = new FakePlatform();
        platform.on("GET", "/forges", json(200, SHOWCASE));
        world = new World(temp).platform(platform);
        // Команда нужна там, где кузни ещё нет.
        world.workDir = world.home;
    }

    @AfterEach
    void tearDown() {
        platform.close();
    }

    @Test
    @DisplayName("🔑 купленное — со сроком; бесплатное — без купленного, без кузен в работе и без кузен, где бесплатного нет")
    void mineAndFree() throws IOException {
        world.loggedIn(platform, "k");
        platform.on("GET", "/auth/me", json(200, """
                {"subscriptions":[{"forgeId":"stream-forge","forgeName":"Stream Forge","tier":"sub",
                                   "validUntil":"2027-02-14T09:00:00Z","next":null}]}"""));
        assertThat(world.run("forges")).isZero();
        assertThat(world.out())
                .containsSubsequence("Куплено:", "Stream Forge (stream-forge) — Подписка до 14.02.2027",
                        "Есть бесплатные задачи:", "Spring Web Forge (spring-web-forge) — бесплатных задач: 5")
                .containsOnlyOnce("stream-forge")
                .doesNotContain("Data").doesNotContain("Closed");
        assertThat(platform.last("GET", "/auth/me").header("Authorization")).isEqualTo("Bearer k");
        assertThat(platform.last("GET", "/forges").header("Authorization")).as("список открытый — ключ не едет").isNull();
    }

    @Test
    @DisplayName("срок: день — по Москве; бессрочная — словом; уровень следом — с днём смены")
    void terms() throws IOException {
        world.loggedIn(platform, "k");
        platform.on("GET", "/auth/me", json(200, """
                {"subscriptions":[
                  {"forgeId":"a","forgeName":"A","tier":"sub_plus","validUntil":"2027-02-13T21:00:00Z"},
                  {"forgeId":"b","forgeName":"B","tier":"sub","validUntil":null},
                  {"forgeId":"c","forgeName":"C","tier":"sub","validUntil":"2027-04-01T09:00:00Z",
                   "next":{"tier":"sub_plus","from":"2027-03-01T09:00:00Z","until":"2027-04-01T09:00:00Z"}},
                  {"forgeId":"d","tier":"sub","validUntil":"когда-нибудь"}]}"""));
        assertThat(world.run("forges")).isZero();
        assertThat(world.out())
                .contains("A (a) — Плюс до 14.02.2027")
                .contains("B (b) — Подписка, бессрочно")
                .contains("C (c) — Подписка до 01.03.2027, потом Плюс до 01.04.2027")
                .contains("d (d) — Подписка, бессрочно");
    }

    @Test
    @DisplayName("🔑 --plain: строка на кузню через табуляцию; табуляция из имени формат не ломает")
    void plain() throws IOException {
        world.loggedIn(platform, "k");
        platform.on("GET", "/auth/me", json(200, """
                {"subscriptions":[{"forgeId":"stream-forge","forgeName":"Stream\\tForge\\n","tier":"sub","validUntil":null}]}"""));
        assertThat(world.run("forges", "--plain")).isZero();
        assertThat(world.out().lines().filter(line -> line.contains("\t"))).containsExactly(
                "mine\tstream-forge\tStream Forge\tПодписка, бессрочно",
                "free\tspring-web-forge\tSpring Web Forge\tбесплатных задач: 5");
    }

    @Test
    @DisplayName("гость — не ошибка: бесплатное видно, вход предложен; в --plain первой — guest")
    void guest() {
        assertThat(world.run("forges")).isZero();
        assertThat(world.out()).contains("hammerhall login").contains("Stream Forge (stream-forge) — бесплатных задач: 30")
                .doesNotContain("Куплено");
        world.clear();
        assertThat(world.run("forges", "--plain")).isZero();
        assertThat(world.out().lines().filter(line -> !line.contains("переопределён"))).startsWith(
                "guest", "free\tstream-forge\tStream Forge\tбесплатных задач: 30");
        assertThat(platform.seen()).noneMatch(seen -> seen.path().equals("/auth/me"));
    }

    @Test
    @DisplayName("ключ устарел — сказать и показать бесплатное, как гостю")
    void expiredKey() throws IOException {
        world.loggedIn(platform, "old");
        platform.on("GET", "/auth/me", json(401, "{}"));
        assertThat(world.run("forges")).isZero();
        assertThat(world.out()).contains("Ключ не принят").contains("Stream Forge (stream-forge)");
    }

    @Test
    @DisplayName("подписок нет — словами; платформа недоступна — код 3, лишний аргумент — 2")
    void edges() throws IOException {
        world.loggedIn(platform, "k");
        platform.on("GET", "/auth/me", json(200, "{\"subscriptions\":[]}"), json(503, "{}"));
        assertThat(world.run("forges")).isZero();
        assertThat(world.out()).contains("Подписок пока нет");
        assertThat(world.run("forges")).isEqualTo(3);
        assertThat(world.run("forges", "stream-forge")).isEqualTo(2);
    }
}
