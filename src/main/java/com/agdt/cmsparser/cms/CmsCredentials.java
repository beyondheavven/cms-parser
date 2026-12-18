package com.agdt.cmsparser.cms;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.PrintStream;
import java.util.Arrays;

/**
 * Авторизация в CMS. Логин/пароль нигде не сохраняются. Порядок:
 * <ol>
 *     <li>переменная окружения {@code CMS_TOKEN} — значение cookie {@code payload-token} из браузера
 *     (если вход в CMS идёт через SSO и пароля нет);</li>
 *     <li>переменные {@code CMS_EMAIL} и {@code CMS_PASSWORD};</li>
 *     <li>вопрос в консоли (пароль вводится скрыто, если консоль это поддерживает).</li>
 * </ol>
 */
public final class CmsCredentials {

    private CmsCredentials() {
    }

    /**
     * Авторизует клиент и возвращает email вошедшего пользователя.
     */
    public static String authenticate(PayloadClient client, BufferedReader in, PrintStream out) throws IOException {
        String token = System.getenv("CMS_TOKEN");
        if (token != null && !token.isBlank()) {
            client.useToken(token);
            return client.whoAmI();
        }

        String email = System.getenv("CMS_EMAIL");
        String password = System.getenv("CMS_PASSWORD");
        if (email != null && !email.isBlank() && password != null && !password.isEmpty()) {
            client.login(email, password.toCharArray());
            return client.whoAmI();
        }

        out.print("Email пользователя CMS (Enter — ввести токен payload-token): ");
        out.flush();
        String inputEmail = in.readLine();
        if (inputEmail == null) {
            throw new IOException("Вход отменён");
        }
        if (inputEmail.isBlank()) {
            char[] t = readSecret(in, out, "Токен (cookie payload-token): ");
            client.useToken(new String(t));
            Arrays.fill(t, ' ');
            return client.whoAmI();
        }
        char[] pass = readSecret(in, out, "Пароль: ");
        try {
            client.login(inputEmail.trim(), pass);
        } finally {
            Arrays.fill(pass, ' ');
        }
        return client.whoAmI();
    }

    private static char[] readSecret(BufferedReader in, PrintStream out, String prompt) throws IOException {
        Console console = System.console();
        if (console != null) {
            char[] secret = console.readPassword(prompt);
            if (secret != null) {
                return secret;
            }
        }
        out.print(prompt + "(ввод будет виден — лучше запускать из терминала или задать переменные окружения) ");
        out.flush();
        String line = in.readLine();
        return line == null ? new char[0] : line.toCharArray();
    }
}
