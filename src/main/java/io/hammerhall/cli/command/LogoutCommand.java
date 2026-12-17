package io.hammerhall.cli.command;

import io.hammerhall.cli.ApiClient;
import io.hammerhall.cli.Args;
import io.hammerhall.cli.CliException;
import io.hammerhall.cli.Console;
import io.hammerhall.cli.Context;
import io.hammerhall.cli.Credentials;
import io.hammerhall.cli.Msg;
import io.hammerhall.cli.Platform;

/**
 * Выйти: погасить ключ этого компьютера на платформе и стереть его с диска.
 *
 * <p>До 0.2.0 выйти можно было только руками — удалив файл (ревью CLI №1,
 * СР-14). В 0.2.0 {@code logout} стирал ключ только с диска: на платформе
 * он жил до конца срока и занимал место в пределе ключей.
 *
 * <h3>🔑 0.3.0 (доска 32): сначала погасить, потом стереть</h3>
 *
 * {@code DELETE /auth/token} — с самим ключом: платформа гасит ключ, которым
 * пришли. Стирается ключ с диска в любом случае — человек просил выйти:
 * <ul>
 *   <li>погашен — «отозван и стёрт»;</li>
 *   <li>401 — на платформе он уже не действовал: тоже честно сказать;</li>
 *   <li>нет связи, сбой, платформа старше доски 32 — стереть и сказать,
 *       где отозвать руками.</li>
 * </ul>
 */
public final class LogoutCommand implements Command {

    @Override
    public String name() {
        return "logout";
    }

    @Override
    public int run(Args args, Context context) {
        args.requireCount(0, 0, "hammerhall logout");
        Console console = context.console();
        Platform platform = context.platform();
        Credentials credentials = context.credentials();
        String key = credentials.token(platform);
        if (key == null) {
            console.print(Msg.t("logout.none"));
            return 0;
        }

        boolean dead = false;
        String problem = null;
        try (ApiClient api = context.withToken(key)) {
            api.send("DELETE", null, ApiClient.DEFAULT_TIMEOUT, "auth", "token");
        } catch (CliException e) {
            if (e.status() == 401) {
                dead = true;
            } else {
                problem = firstLine(e.getMessage());
            }
        }

        credentials.remove(platform);
        if (problem != null) {
            console.warn(Msg.t("logout.offline", problem));
        } else if (dead) {
            console.success(Msg.t("logout.dead"));
        } else {
            console.success(Msg.t("logout.done"));
        }
        return 0;
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        int nl = text.indexOf('\n');
        return nl < 0 ? text : text.substring(0, nl);
    }
}
