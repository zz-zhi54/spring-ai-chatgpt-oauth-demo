package demo;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class Demo {
    static final class Failure extends RuntimeException {
        Failure(String message) {
            super(message);
        }
    }

    static void check(boolean ok, String reason) {
        if (!ok) throw new Failure(reason);
    }

    public static void main(String[] args) {
        try {
            start();
            System.exit(0);
        } catch (Exception e) {
            // External exceptions may include callback parameters or authorization headers.
            System.err.println("FAIL " + safe(e));
            System.exit(1);
        }
    }

    private static String safe(Exception e) {
        return e instanceof Failure ? e.getMessage() : e.getClass().getSimpleName();
    }

    static void start() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:h2:./target/registration;TRACE_LEVEL_FILE=0");
                var statement = db.createStatement()) {
            statement.execute(
                    "CREATE TABLE IF NOT EXISTS registration(id INT PRIMARY KEY, host VARCHAR, client VARCHAR, subject VARCHAR)");
            statement.executeUpdate("INSERT INTO registration(id, host) SELECT 1, 'urn:uuid:" + UUID.randomUUID()
                    + "' WHERE NOT EXISTS(SELECT 1 FROM registration)");
            String host, client, subject;
            try (var row = statement.executeQuery("SELECT host, client, subject FROM registration WHERE id=1")) {
                row.next();
                host = row.getString(1);
                client = row.getString(2);
                subject = row.getString(3);
            }
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            var oauth = new OAuth(origin + "/auth/callback", client);
            String login = "/start/" + OAuth.random();
            String authorize = oauth.authorizationUrl(host);
            var finished = new CompletableFuture<Boolean>();
            var consumed = new AtomicBoolean();
            server.createContext(login, x -> {
                try (x) {
                    secure(x);
                    if (!login.equals(x.getRequestURI().getPath()) || !"GET".equals(x.getRequestMethod())) {
                        x.sendResponseHeaders(404, -1);
                        return;
                    }
                    x.getResponseHeaders().set("Location", authorize);
                    x.sendResponseHeaders(302, -1);
                }
            });
            server.createContext("/auth/callback", x -> {
                try (x) {
                    secure(x);
                    Map<String, String> params;
                    try {
                        params = OAuth.query(x.getRequestURI().getRawQuery());
                    } catch (IllegalArgumentException e) {
                        x.sendResponseHeaders(400, -1);
                        return;
                    }
                    if (!"GET".equals(x.getRequestMethod())
                            || !"/auth/callback".equals(x.getRequestURI().getPath())
                            || !oauth.matches(params)
                            || !consumed.compareAndSet(false, true)) {
                        x.sendResponseHeaders(400, -1);
                        return;
                    }
                    boolean success = false;
                    String result;
                    try {
                        result = "PASS " + verify(oauth, params, db, subject);
                        success = true;
                    } catch (Exception e) {
                        result = "FAIL " + safe(e);
                    }
                    System.out.println(result);
                    try {
                        byte[] body = result.getBytes(StandardCharsets.UTF_8);
                        x.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                        x.sendResponseHeaders(success ? 200 : 400, body.length);
                        x.getResponseBody().write(body);
                        x.getResponseBody().close();
                    } finally {
                        finished.complete(success);
                    }
                }
            });
            server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            try {
                System.out.println("Continue with ChatGPT. Signing in will use your plan for a single tool round trip.");
                System.out.println(origin + login);
                check(finished.get(15, TimeUnit.MINUTES), "The live check failed.");
            } finally {
                server.stop(1);
            }
        }
    }

    private static void secure(HttpExchange x) {
        x.getResponseHeaders().set("Cache-Control", "no-store");
        x.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        x.getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
    }

    private static String verify(OAuth oauth, Map<String, String> params, Connection db, String subject)
            throws Exception {
        String client = oauth.client(params);
        System.out.println("Callback received. Exchanging the authorization code.");
        try (var http = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(15))
                        .build();
                var memory = DriverManager.getConnection("jdbc:h2:mem:;TRACE_LEVEL_FILE=0")) {
            var tokens = OAuth.send(http, oauth.exchangeRequest(params), "Authorization code exchange");
            String verified = oauth.verify(tokens, client, OAuth.keys());
            check(subject == null || subject.equals(verified), "The account differs from the saved registration.");
            try (var update = db.prepareStatement("UPDATE registration SET client=?, subject=? WHERE id=1")) {
                update.setString(1, client);
                update.setString(2, verified);
                update.executeUpdate();
            }
            System.out.println("Verified the ID token, account, and ChatGPT plan permission.");
            // The in-memory database is discarded on close. The demo does not retain refresh tokens.
            try (var sql = memory.createStatement()) {
                sql.execute("CREATE TABLE credential(access_token VARCHAR NOT NULL)");
                try (var insert = memory.prepareStatement("INSERT INTO credential VALUES (?)")) {
                    insert.setString(1, tokens.get("access_token").asText());
                    insert.executeUpdate();
                }
                try (var row = sql.executeQuery("SELECT access_token FROM credential")) {
                    row.next();
                    String access = row.getString(1);
                    String model = OAuth.model(http, access);
                    System.out.println("Selected model " + model);
                    return "OAuth verified for " + model + " / " + new ToolRound().run(OAuth.API, access, model);
                }
            }
        }
    }
}
