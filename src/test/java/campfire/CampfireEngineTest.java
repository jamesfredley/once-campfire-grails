package campfire;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CampfireEngineTest {
    private static final Pattern IDS = Pattern.compile("<div\\b[^>]*\\sdata-message-id=\"(\\d+)\"[^>]*>");
    private static Path directory;
    private static Database database;
    private static CampfireEngine engine;

    @BeforeAll
    static void start() throws Exception {
        directory = Files.createTempDirectory("campfire");
        database = Database.open(directory.resolve("campfire.sqlite"), 4, true);
        engine = new CampfireEngine(database, new ResponseCache(8));
    }

    @AfterAll
    static void stop() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    void roomPageMatchesTheSeedWindow() throws Exception {
        String html = gunzip(get("/rooms/1", "session_token=bench"));
        assertTrue(html.startsWith("<!doctype html>"));
        assertTrue(html.endsWith("</html>"));
        assertTrue(html.contains("id=\"messages_room_1\""));
        List<Long> ids = messageIds(html);
        assertEquals(40, ids.size());
        assertEquals(3961L, ids.get(0));
        assertEquals(4000L, ids.get(39));
        assertTrue(html.contains("id=\"presentation_message_m4000\""));
        assertTrue(html.contains("</turbo-frame></div>"));
        assertTrue(html.contains("Sign out"));
        assertTrue(html.contains("href=\"/rooms/1?before=3961\""));
        assertEquals("nosniff", exchange("GET", "/rooms/1", "session_token=bench", null).getHeader("X-Content-Type-Options"));
    }

    @Test
    void olderRoomPageStaysInTheShell() throws Exception {
        String html = gunzip(get("/rooms/1?before=2000", "session_token=bench"));
        assertTrue(html.contains("id=\"shared_rooms\""));
        assertTrue(html.contains(">Latest<"));
        List<Long> ids = messageIds(html);
        assertEquals(40, ids.size());
        assertEquals(1960L, ids.get(0));
        assertEquals(1999L, ids.get(39));
    }

    @Test
    void messagesBeforeAnchorAndSearchKeepContractOrder() throws Exception {
        List<Long> older = messageIds(gunzip(get("/rooms/1/messages?before=2000", "session_token=bench")));
        assertEquals(40, older.size());
        assertEquals(1960L, older.get(0));
        assertEquals(1999L, older.get(39));

        String search = gunzip(get("/searches?q=coffee", "session_token=bench"));
        assertTrue(search.startsWith("<!doctype html>"));
        assertTrue(search.contains("id=\"shared_rooms\"") || search.contains("Search"));
        List<Long> found = messageIds(search);
        assertEquals(100, found.size());
        assertEquals(3001L, found.get(0));
        assertEquals(3991L, found.get(99));
        assertTrue(search.contains(">coffee note 3991<"));
    }

    @Test
    void sidebarListsOpenRooms() throws Exception {
        String html = gunzip(get("/users/me/sidebar", "session_token=bench"));
        assertTrue(html.contains("id=\"shared_rooms\""));
        assertTrue(html.contains(">Watercooler<"));
        assertTrue(html.contains("/rooms/1"));
        assertTrue(html.endsWith("</html>"));
    }

    @Test
    void repeatedReadIsACacheHitUntilACommit() throws Exception {
        get("/rooms/1", "session_token=bench");
        long misses = misses();
        get("/rooms/1", "session_token=bench");
        assertEquals(misses, misses());

        MockHttpServletResponse posted = exchange("POST", "/rooms/2/messages", "session_token=bench", "hello from hq");
        assertEquals(200, posted.getStatus());
        assertTrue(posted.getContentType().startsWith("text/vnd.turbo-stream.html"));
        String turbo = gunzip(posted.getContentAsByteArray());
        assertTrue(turbo.startsWith("<turbo-stream"));
        assertTrue(turbo.contains("action=\"append\""));
        assertTrue(turbo.contains("target=\"messages_room_2\""));
        assertTrue(turbo.contains("hello from hq"));
        assertTrue(turbo.endsWith("</turbo-stream>"));

        get("/rooms/1", "session_token=bench");
        assertTrue(misses() > misses);
    }

    @Test
    void anonymousRoomRedirectsToSignIn() throws Exception {
        MockHttpServletResponse response = exchange("GET", "/rooms/1", null, null);
        assertEquals(302, response.getStatus());
        assertEquals("/session/new", response.getHeader("Location"));
    }

    @Test
    void healthAndAvatar() throws Exception {
        MockHttpServletResponse health = exchange("GET", "/up", null, null);
        assertEquals(200, health.getStatus());
        assertTrue(new String(health.getContentAsByteArray(), StandardCharsets.UTF_8).contains("background-color: green"));
        MockHttpServletResponse avatar = exchange("GET", "/users/jason/avatar", null, null);
        assertEquals(200, avatar.getStatus());
        assertEquals("image/png", avatar.getContentType());
        assertNotNull(ImageIO.read(new ByteArrayInputStream(avatar.getContentAsByteArray())));
    }

    @Test
    void sameTimestampDoesNotSkipTheOlderMessage() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO messages(client_message_id, created_at, creator_id, room_id, updated_at)
                    VALUES ('tie-a', '2099-01-01 00:00:00.000', 1, 2, '2099-01-01 00:00:00.000'),
                           ('tie-b', '2099-01-01 00:00:00.000', 1, 2, '2099-01-01 00:00:00.000')
                    """);
        }
        List<Database.Msg> newest = database.latest(2, 2);
        assertEquals("tie-a", newest.get(0).clientId());
        assertEquals("tie-b", newest.get(1).clientId());
        List<Database.Msg> older = database.before(2, newest.get(1).id(), 5);
        assertEquals("tie-a", older.get(older.size() - 1).clientId());
    }

    @Test
    void failedPostRollsBackAndReleasesTheWriter() throws Exception {
        Database.failAfterMessageInsertForTest = true;
        assertThrows(IllegalStateException.class, () -> database.post("bench", 2, "partial", "must-not-persist"));
        assertEquals(0, countMessages("partial"));
        Thread other = new Thread(() -> database.post("bench", 2, "other-thread", "from another thread"));
        other.start();
        other.join(2000);
        assertTrue(!other.isAlive());
        assertEquals(1, countMessages("other-thread"));
    }

    @Test
    void failedRollbackQuarantinesTheWriter() throws Exception {
        Path dir = Files.createTempDirectory("campfire-writer");
        Database isolated = Database.open(dir.resolve("campfire.sqlite"), 2, true);
        try {
            Database.failAfterMessageInsertForTest = true;
            Database.failRollbackForTest = true;
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> isolated.post("bench", 1, "partial", "must-not-persist"));
            assertTrue(failure.getCause() != null && failure.getCause().getSuppressed().length > 0);
            assertEquals(0, countMessages(dir.resolve("campfire.sqlite"), "partial"));
            assertThrows(IllegalStateException.class, () -> isolated.createSession(1, "nope"));
            assertThrows(IllegalStateException.class, () -> isolated.deleteSession("bench"));
            assertThrows(IllegalStateException.class, () -> isolated.post("bench", 1, "later", "no"));
        } finally {
            Database.failAfterMessageInsertForTest = false;
            Database.failRollbackForTest = false;
            isolated.close();
        }
    }

    @Test
    void homeSkipsRoomsTheUserIsNotIn() throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("""
                    INSERT INTO users(name, email_address, password_digest, role, status, created_at, updated_at)
                    VALUES ('Outsider','outsider@example.com','x',0,0,'2024-01-01 00:00:00.000','2024-01-01 00:00:00.000')
                    """);
            statement.executeUpdate("""
                    INSERT INTO memberships(room_id, user_id, involvement, connections, created_at, updated_at)
                    VALUES (2, (SELECT id FROM users WHERE email_address='outsider@example.com'), 'mentions', 0,
                            '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000')
                    """);
            statement.executeUpdate("""
                    INSERT INTO sessions(user_id, token, last_active_at, created_at, updated_at)
                    VALUES ((SELECT id FROM users WHERE email_address='outsider@example.com'), 'outsider',
                            '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000')
                    """);
        }
        MockHttpServletResponse home = exchange("GET", "/", "session_token=outsider", null);
        assertEquals(302, home.getStatus());
        assertEquals("/rooms/2", home.getHeader("Location"));
        MockHttpServletResponse blocked = exchange("GET", "/rooms/1", "session_token=outsider", null);
        assertEquals(302, blocked.getStatus());
        assertEquals("/", blocked.getHeader("Location"));
        MockHttpServletResponse benchHome = exchange("GET", "/", "session_token=bench", null);
        assertEquals(302, benchHome.getStatus());
        assertEquals("/rooms/1", benchHome.getHeader("Location"));
    }

    @Test
    void revokedMembershipIsNotSent() throws Exception {
        database.post("bench", 2, "epoch-bump-" + System.nanoTime(), "bump the epoch");
        CampfireEngine.beforeAdmitForTest = () -> {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM memberships WHERE user_id=1 AND room_id=1");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        try {
            MockHttpServletResponse response = exchange("GET", "/rooms/1", "session_token=bench", null);
            assertEquals(302, response.getStatus());
            assertEquals("/", response.getHeader("Location"));
            assertEquals(0, response.getContentAsByteArray().length);
        } finally {
            CampfireEngine.beforeAdmitForTest = null;
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO memberships(room_id, user_id, involvement, connections, created_at, updated_at)
                        SELECT 1, 1, 'mentions', 0, '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000'
                        WHERE NOT EXISTS (SELECT 1 FROM memberships WHERE room_id=1 AND user_id=1)
                        """);
            }
        }
    }

    @Test
    void revokedSearchMembershipIsNotSent() throws Exception {
        get("/searches?q=coffee", "session_token=bench");
        database.post("bench", 2, "search-epoch-bump-" + System.nanoTime(), "bump the epoch");
        CampfireEngine.beforeAdmitForTest = () -> {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM memberships WHERE user_id=1 AND room_id=1");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        try {
            MockHttpServletResponse response = exchange("GET", "/searches?q=coffee", "session_token=bench", null);
            assertEquals(200, response.getStatus());
            assertEquals("gzip", response.getHeader("Content-Encoding"));
            assertFalse(gunzip(response.getContentAsByteArray()).contains("coffee note"));
            assertNull(CampfireEngine.beforeAdmitForTest);
        } finally {
            CampfireEngine.beforeAdmitForTest = null;
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO memberships(room_id, user_id, involvement, connections, created_at, updated_at)
                        SELECT 1, 1, 'mentions', 0, '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000'
                        WHERE NOT EXISTS (SELECT 1 FROM memberships WHERE room_id=1 AND user_id=1)
                        """);
            }
        }
    }

    @Test
    void postAfterLogoutDoesNotCommit() throws Exception {
        String clientId = "logged-out-" + System.nanoTime();
        String body = "rejected logout body " + clientId;
        long writes = database.epoch().writes();
        Database.beforePostAuthorizationForTest = () -> {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM sessions WHERE token='bench'");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        try {
            MockHttpServletResponse response = exchange("POST", "/rooms/2/messages", "session_token=bench", body, clientId);
            assertEquals(302, response.getStatus());
            assertEquals("/session/new", response.getHeader("Location"));
            assertEquals(0, response.getContentAsByteArray().length);
            assertEquals(0, countMessages(clientId));
            assertEquals(0, countBodyRows("action_text_rich_texts", body));
            assertEquals(0, countBodyRows("message_search_index", body));
            assertEquals(writes, database.epoch().writes());
            assertNull(Database.beforePostAuthorizationForTest);
        } finally {
            Database.beforePostAuthorizationForTest = null;
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO sessions(user_id, token, user_agent, ip_address, last_active_at, created_at, updated_at)
                        SELECT 1, 'bench', 'bench', '127.0.0.1', '2024-01-01 00:00:00.000',
                               '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000'
                        WHERE NOT EXISTS (SELECT 1 FROM sessions WHERE token='bench')
                        """);
            }
        }
    }

    @Test
    void postAfterMembershipRevocationDoesNotCommit() throws Exception {
        String clientId = "membership-revoked-" + System.nanoTime();
        String body = "rejected membership body " + clientId;
        long writes = database.epoch().writes();
        Database.beforePostAuthorizationForTest = () -> {
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM memberships WHERE user_id=1 AND room_id=2");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        try {
            MockHttpServletResponse response = exchange("POST", "/rooms/2/messages", "session_token=bench", body, clientId);
            assertEquals(404, response.getStatus());
            assertEquals("not found", response.getContentAsString());
            assertEquals(0, countMessages(clientId));
            assertEquals(0, countBodyRows("action_text_rich_texts", body));
            assertEquals(0, countBodyRows("message_search_index", body));
            assertEquals(writes, database.epoch().writes());
            assertNull(Database.beforePostAuthorizationForTest);
        } finally {
            Database.beforePostAuthorizationForTest = null;
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("""
                        INSERT INTO memberships(room_id, user_id, involvement, connections, created_at, updated_at)
                        SELECT 2, 1, 'mentions', 0, '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000'
                        WHERE NOT EXISTS (SELECT 1 FROM memberships WHERE room_id=2 AND user_id=1)
                        """);
            }
        }
    }

    @Test
    void httpsSessionCookieIsSecureAndRejectedGzipIsIdentity() throws Exception {
        assertFalse(CampfireEngine.acceptsGzip("gzip;q=0, identity;q=1"));
        assertTrue(CampfireEngine.acceptsGzip("gzip"));
        assertTrue(CampfireEngine.acceptsGzip("identity;q=0, *"));
        assertFalse(CampfireEngine.acceptsGzip("gzip;q=0, *"));

        MockHttpServletRequest secure = new MockHttpServletRequest("POST", "/session");
        secure.setSecure(true);
        secure.addHeader("Sec-Fetch-Site", "same-origin");
        secure.setParameter("email_address", "david@example.com");
        secure.setParameter("password", "password");
        MockHttpServletResponse signedIn = new MockHttpServletResponse();
        assertTrue(engine.handle(secure, signedIn));
        assertTrue(signedIn.getHeader("Set-Cookie").contains("Secure"));

        MockHttpServletRequest plain = new MockHttpServletRequest("POST", "/session");
        plain.addHeader("Sec-Fetch-Site", "same-origin");
        plain.setParameter("email_address", "david@example.com");
        plain.setParameter("password", "password");
        MockHttpServletResponse httpSignIn = new MockHttpServletResponse();
        assertTrue(engine.handle(plain, httpSignIn));
        assertTrue(!httpSignIn.getHeader("Set-Cookie").contains("Secure"));

        MockHttpServletRequest room = new MockHttpServletRequest("GET", "/rooms/1");
        room.addHeader("Host", "localhost:8080");
        room.addHeader("Cookie", "session_token=bench");
        room.addHeader("Accept-Encoding", "gzip;q=0, identity;q=1");
        MockHttpServletResponse identity = new MockHttpServletResponse();
        assertTrue(engine.handle(room, identity));
        assertEquals(200, identity.getStatus());
        assertEquals(null, identity.getHeader("Content-Encoding"));
        assertTrue(identity.getContentAsString().contains("id=\"messages_room_1\""));
    }

    @Test
    void shortAvatarPathIsNotFound() throws Exception {
        MockHttpServletResponse response = exchange("GET", "/users/avatar", null, null);
        assertEquals(404, response.getStatus());
    }

    @Test
    void failedSeedRollbackDoesNotCommitUsers() throws Exception {
        Path dir = Files.createTempDirectory("campfire-seed");
        Path file = dir.resolve("campfire.sqlite");
        Database.failSeedForTest = true;
        Database.failRollbackForTest = true;
        try {
            assertThrows(IllegalStateException.class, () -> Database.open(file, 1));
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
                 Statement statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT COUNT(*) FROM users")) {
                rows.next();
                assertEquals(0, rows.getInt(1));
            }
        } finally {
            Database.failSeedForTest = false;
            Database.failRollbackForTest = false;
        }
    }

    @Test
    void reopeningWithoutBenchSessionRevokesTheBenchmarkToken() throws Exception {
        Path file = Files.createTempDirectory("campfire-bench-disable").resolve("campfire.sqlite");
        long fileId;
        byte[] secret = {9, 8, 7};
        try (Database enabled = Database.open(file, 1, true)) {
            assertNotNull(enabled.authenticate("bench"));
            Database.PostResult posted = enabled.post("bench", 1, "private-" + System.nanoTime(), "secret-file",
                    "secret.bin", "application/octet-stream", secret);
            assertEquals(200, posted.status());
            fileId = posted.message().fileId();
        }
        try (Database disabled = Database.open(file, 1, false)) {
            assertNull(disabled.authenticate("bench"));
            assertNull(disabled.access("bench", 1));
            assertNull(disabled.attachment("bench", fileId));
            try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
                 Statement statement = connection.createStatement();
                 var rows = statement.executeQuery("SELECT COUNT(*) FROM sessions WHERE token='bench'")) {
                rows.next();
                assertEquals(0, rows.getInt(1));
            }
            disabled.createSession(1, "bench");
            assertNull(disabled.authenticate("bench"));
            assertNull(disabled.access("bench", 1));
            assertNull(disabled.attachment("bench", fileId));
            CampfireEngine disabledEngine = new CampfireEngine(disabled, new ResponseCache(4), new RoomEvents());
            MockHttpServletRequest denied = new MockHttpServletRequest("GET", "/attachments/" + fileId);
            denied.addHeader("Cookie", "session_token=bench");
            denied.addHeader("Host", "localhost");
            MockHttpServletResponse deniedResponse = new MockHttpServletResponse();
            disabledEngine.handle(denied, deniedResponse);
            assertEquals(404, deniedResponse.getStatus());
            disabled.createSession(1, "ordinary-session");
            assertNotNull(disabled.authenticate("ordinary-session"));
            assertTrue(disabled.access("ordinary-session", 1).member());
            assertArrayEquals(secret, disabled.attachment("ordinary-session", fileId).bytes());
            MockHttpServletRequest allowed = new MockHttpServletRequest("GET", "/attachments/" + fileId);
            allowed.addHeader("Cookie", "session_token=ordinary-session");
            allowed.addHeader("Host", "localhost");
            MockHttpServletResponse allowedResponse = new MockHttpServletResponse();
            disabledEngine.handle(allowed, allowedResponse);
            assertEquals(200, allowedResponse.getStatus());
            assertArrayEquals(secret, allowedResponse.getContentAsByteArray());
        }
    }

    @Test
    void reopeningWithBenchSessionCreatesTheBenchmarkToken() throws Exception {
        Path file = Files.createTempDirectory("campfire-bench-enable").resolve("campfire.sqlite");
        try (Database disabled = Database.open(file, 1, false)) {
            assertNull(disabled.authenticate("bench"));
        }
        try (Database enabled = Database.open(file, 1, true)) {
            assertNotNull(enabled.authenticate("bench"));
            assertTrue(enabled.access("bench", 1).member());
        }
        try (Database enabledAgain = Database.open(file, 1, true)) {
            assertNotNull(enabledAgain.authenticate("bench"));
            assertTrue(enabledAgain.access("bench", 1).member());
        }
    }

    @Test
    void omittedClientIdsDoNotRepeatAfterANewEngine() throws Exception {
        String first = messageDomId(postWithoutClientId(engine));
        String second = messageDomId(postWithoutClientId(new CampfireEngine(database, new ResponseCache(8))));
        assertNotEquals(first, second);
        assertTrue(first.matches("c[A-Za-z0-9_-]{16,}"));
        assertTrue(second.matches("c[A-Za-z0-9_-]{16,}"));
    }

    @Test
    void malformedRequestIsRejected() throws Exception {
        MockHttpServletResponse search = exchange("GET", "/searches?q=%ZZ", "session_token=bench", null);
        assertEquals(400, search.getStatus());
        assertEquals("bad request", search.getContentAsString());
        MockHttpServletResponse before = exchange("GET", "/rooms/1/messages?before=%ZZ", "session_token=bench", null);
        assertEquals(400, before.getStatus());
        MockHttpServletResponse cookie = exchange("GET", "/rooms/1", "session_token=%ZZ", null);
        assertEquals(400, cookie.getStatus());
        MockHttpServletResponse room = exchange("GET", "/rooms/9223372036854775808", "session_token=bench", null);
        assertEquals(404, room.getStatus());
        assertEquals("not found", room.getContentAsString());
    }

    @Test
    void mobileLayoutKeepsSignOut() throws Exception {
        MockHttpServletResponse css = exchange("GET", "/assets/campfire.css", null, null);
        assertEquals(200, css.getStatus());
        String stylesheet = css.getContentAsString();
        assertTrue(stylesheet.contains(".aside-foot"));
        assertTrue(stylesheet.contains("position: fixed"));
        assertFalse(stylesheet.contains(".aside-foot { display: none"));
        assertFalse(stylesheet.contains("body.app { height: auto"));
        assertEquals("public, max-age=86400", css.getHeader("Cache-Control"));
    }

    @Test
    void overlongPasswordIsUnauthorized() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/session");
        request.addHeader("Host", "localhost:8080");
        request.addHeader("Sec-Fetch-Site", "same-origin");
        request.setParameter("email_address", "david@example.com");
        request.setParameter("password", "p".repeat(73));
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(engine.handle(request, response));
        assertEquals(401, response.getStatus());
        assertEquals("unauthorized", response.getContentAsString());
    }

    @Test
    void timingEndpointRequiresBenchmarkMode() throws Exception {
        MockHttpServletResponse open = exchange("GET", "/campfire/time", null, null);
        assertEquals(200, open.getStatus());
        assertTrue(open.getContentAsString().contains("epochUs="));

        Path file = Files.createTempDirectory("campfire-time").resolve("campfire.sqlite");
        try (Database quiet = Database.open(file, 1, false)) {
            CampfireEngine hidden = new CampfireEngine(quiet, new ResponseCache(1));
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/campfire/time");
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertTrue(hidden.handle(request, response));
            assertEquals(404, response.getStatus());
        }
    }

    @Test
    void searchQueryIsQuotedForFts() {
        assertEquals("\"coffee\"", CampfireEngine.fts("coffee"));
        assertEquals("\"coffee\" \"machine\"", CampfireEngine.fts("coffee, machine!"));
        assertEquals("", CampfireEngine.fts("***"));
    }

    private static MockHttpServletResponse postWithoutClientId(CampfireEngine target) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/rooms/2/messages");
        request.addHeader("Host", "localhost:8080");
        request.addHeader("Cookie", "session_token=bench");
        request.addHeader("Sec-Fetch-Site", "same-origin");
        request.addHeader("Accept", "text/vnd.turbo-stream.html, text/html");
        request.setParameter("body", "composer " + System.nanoTime());
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(target.handle(request, response));
        assertEquals(200, response.getStatus());
        return response;
    }

    private static String messageDomId(MockHttpServletResponse response) throws Exception {
        Matcher matcher = Pattern.compile("id=\"message_([^\"]+)\"").matcher(response.getContentAsString());
        assertTrue(matcher.find());
        return matcher.group(1);
    }

    private static byte[] get(String path, String cookie) throws Exception {
        MockHttpServletResponse response = exchange("GET", path, cookie, null);
        assertEquals(200, response.getStatus(), path);
        assertEquals("gzip", response.getHeader("Content-Encoding"));
        return response.getContentAsByteArray();
    }

    private static MockHttpServletResponse exchange(String method, String path, String cookie, String message) throws Exception {
        return exchange(method, path, cookie, message, "hq" + System.nanoTime());
    }

    private static MockHttpServletResponse exchange(String method, String path, String cookie, String message, String clientId) throws Exception {
        String uri = path;
        String query = null;
        int question = path.indexOf('?');
        if (question >= 0) {
            uri = path.substring(0, question);
            query = path.substring(question + 1);
        }
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setQueryString(query);
        request.addHeader("Accept-Encoding", "gzip");
        request.addHeader("Host", "localhost:8080");
        if (cookie != null) {
            request.addHeader("Cookie", cookie);
        }
        if ("POST".equals(method)) {
            request.addHeader("Sec-Fetch-Site", "same-origin");
            request.addHeader("Accept", "text/vnd.turbo-stream.html, text/html");
            request.setParameter("message[body]", message);
            request.setParameter("message[client_message_id]", clientId);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(engine.handle(request, response));
        return response;
    }

    private static String gunzip(byte[] gzip) throws Exception {
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<Long> messageIds(String html) {
        List<Long> ids = new ArrayList<>();
        Matcher matcher = IDS.matcher(html);
        while (matcher.find()) {
            ids.add(Long.parseLong(matcher.group(1)));
        }
        return ids;
    }

    private static int countMessages(String clientId) throws Exception {
        return countMessages(directory.resolve("campfire.sqlite"), clientId);
    }

    private static int countMessages(Path databaseFile, String clientId) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile);
             var statement = connection.prepareStatement("SELECT COUNT(*) FROM messages WHERE client_message_id=?")) {
            statement.setString(1, clientId);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private static long misses() {
        String stats = engine.stats();
        int start = stats.indexOf("misses=") + "misses=".length();
        int end = stats.indexOf(' ', start);
        return Long.parseLong(stats.substring(start, end));
    }

    private static int countBodyRows(String table, String body) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("campfire.sqlite"));
             var statement = connection.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE body=?")) {
            statement.setString(1, body);
            try (var rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }
}
