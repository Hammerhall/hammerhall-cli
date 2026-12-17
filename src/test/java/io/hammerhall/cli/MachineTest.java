package io.hammerhall.cli;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Этот компьютер для платформы (0.3.0, доска 32): номер, который не меняется,
 * и имя для метки ключа — «хост · система», не длиннее 40.
 */
@DisplayName("Machine — номер и имя этого компьютера")
class MachineTest {

    @TempDir
    Path home;

    @Test
    @DisplayName("имя: COMPUTERNAME важнее HOSTNAME, тот — важнее сети; домен отрезается")
    void hostSources() {
        assertThat(Machine.name(Map.of("COMPUTERNAME", "MIRA-PC", "HOSTNAME", "other"), "Windows 11", () -> "net"))
                .isEqualTo("MIRA-PC · Windows");
        assertThat(Machine.name(Map.of("HOSTNAME", "ws-0412.corp.example"), "Linux", () -> "net"))
                .isEqualTo("ws-0412 · Linux");
        assertThat(Machine.name(Map.of("HOSTNAME", "  "), "Mac OS X", () -> "Miras-MacBook.local"))
                .isEqualTo("Miras-MacBook · macOS");
    }

    @Test
    @DisplayName("хост не узнали — только система; система странная — как назвала себя JVM")
    void noHost() {
        assertThat(Machine.name(Map.of(), "Linux", () -> "")).isEqualTo("Linux");
        assertThat(Machine.name(Map.of(), "FreeBSD", () -> ".")).isEqualTo("FreeBSD");
        assertThat(Machine.system(null)).isEqualTo("?");
        assertThat(Machine.system("Darwin")).isEqualTo("macOS");
    }

    @Test
    @DisplayName("🔑 не длиннее 40: длинный хост обрезается, система остаётся; управляющие знаки — вон")
    void limits() {
        String name = Machine.name(Map.of("HOSTNAME", "очень-длинное-имя-рабочей-станции-в-отделе-разработки"), "Windows 10",
                () -> "");
        assertThat(name).endsWith(" · Windows");
        assertThat(name.codePointCount(0, name.length())).isLessThanOrEqualTo(Machine.NAME_MAX);
        assertThat(Machine.name(Map.of("HOSTNAME", "mira\u0007-laptop\n"), "Linux", () -> "")).isEqualTo("mira-laptop · Linux");
        String longOs = "x".repeat(60);
        assertThat(Machine.name(Map.of("HOSTNAME", "h"), longOs, () -> "")).hasSize(Machine.NAME_MAX);
    }

    @Test
    @DisplayName("имя из настоящего окружения — без падений (сеть может и не знать себя)")
    void real() {
        assertThat(Machine.name(Map.of())).isNotBlank();
    }

    @Test
    @DisplayName("номер: 32 шестнадцатеричных, заводится один раз; испорченный — новый")
    void id() throws IOException {
        String first = Machine.id(home);
        assertThat(first).matches("[0-9a-f]{32}");
        assertThat(Machine.id(home)).isEqualTo(first);

        Path file = home.resolve(".hammerhall/machine");
        Files.writeString(file, "  " + "a".repeat(40) + "  \n");
        assertThat(Machine.id(home)).as("чужой, но допустимый номер — принимается").isEqualTo("a".repeat(40));

        Files.writeString(file, "короткий");
        String fresh = Machine.id(home);
        assertThat(fresh).matches("[0-9a-f]{32}").isNotEqualTo(first);
    }

    @Test
    @DisplayName("записать номер нельзя — понятная ошибка, а не стектрейс")
    void unwritable() throws IOException {
        Files.writeString(home.resolve(".hammerhall"), "это файл, а не каталог");
        assertThatThrownBy(() -> Machine.id(home)).isInstanceOf(CliException.class)
                .hasMessageContaining("номер этого компьютера");
    }
}
