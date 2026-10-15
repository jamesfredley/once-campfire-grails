package campfire;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.GZIPOutputStream;

/**
 * Campfire HTTP surface. Cache hits still authenticate and, for a room, check membership.
 * The completed HTML is reused only when the SQLite epoch is unchanged from before those reads
 * until after the page is rendered.
 */
public final class CampfireEngine {
    private static final String HTML = "text/html;charset=UTF-8";
    private static final String TURBO = "text/vnd.turbo-stream.html;charset=UTF-8";
    private static final byte[] PNG = new byte[] {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00, (byte) 0x90, 0x77, 0x53,
            (byte) 0xDE, 0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54, 0x78, (byte) 0x9C, 0x63, (byte) 0xF8, (byte) 0xFF, (byte) 0xF6, 0x2A,
            0x00, 0x05, (byte) 0xB0, 0x02, (byte) 0xC2, (byte) 0x9E, 0x07, 0x4C, 0x0E, 0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            (byte) 0xAE, 0x42, 0x60, (byte) 0x82
    };
    private static final byte[] HEALTH = """
            <!doctype html><html><body style="background-color: green">ok</body></html>
            """.strip().getBytes(StandardCharsets.UTF_8);
    private static final byte[] CSS = resource("/campfire.css");
    private static final byte[] LOGIN = """
            <!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Sign in · Campfire</title>
            <link rel="stylesheet" href="/assets/campfire.css"></head><body class="gate">
            <form class="login" method="post" action="/session">
            <p class="brand">Campfire</p>
            <h1>Sign in</h1>
            <label>Email<input name="email_address" type="email" autocomplete="username" required></label>
            <label>Password<input name="password" type="password" autocomplete="current-password" required></label>
            <button type="submit">Sign in</button>
            <p class="hint">Seeded account: david@example.com / password</p>
            </form></body></html>
            """.getBytes(StandardCharsets.UTF_8);

    /** Test seam. Runs once inside {@code admit}, after the page is built and before it is sent. */
    static volatile Runnable beforeAdmitForTest;

    private final Database database;
    private final ResponseCache cache;
    private final Object[] stripes = new Object[16];
    private final SecureRandom random = new SecureRandom();

    public CampfireEngine(Database database, ResponseCache cache) {
        this.database = database;
        this.cache = cache;
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new Object();
        }
    }

    public String stats() {
        return cache.stats() + " " + database.epoch();
    }

    private String timeDatabase() {
        int samples = 2000;
        long started = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            database.epoch();
        }
        long epochUs = (System.nanoTime() - started) / samples / 1000;
        started = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            database.authenticate("bench");
        }
        long authUs = (System.nanoTime() - started) / samples / 1000;
        started = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            database.member(1, 1);
        }
        long memberUs = (System.nanoTime() - started) / samples / 1000;
        started = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            database.access("bench", 1);
        }
        long accessUs = (System.nanoTime() - started) / samples / 1000;
        return "epochUs=" + epochUs + " authUs=" + authUs + " memberUs=" + memberUs + " accessUs=" + accessUs;
    }

    public boolean handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            return route(request, response);
        } catch (BadRequest e) {
            text(response, 400, "bad request");
            return true;
        }
    }

    private boolean route(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!originAllowed(request)) {
            text(response, 403, "forbidden");
            return true;
        }
        String method = request.getMethod();
        String path = request.getRequestURI();
        boolean read = "GET".equals(method) || "HEAD".equals(method);
        if (read && "/up".equals(path)) {
            writeRaw(request, response, HEALTH, null, HTML, etag(HEALTH));
            return true;
        }
        if (read && "/assets/campfire.css".equals(path)) {
            writeRaw(request, response, CSS, null, "text/css;charset=UTF-8", etag(CSS), "public, max-age=86400");
            return true;
        }
        if (read && "/session/new".equals(path)) {
            writeRaw(request, response, LOGIN, null, HTML, null);
            return true;
        }
        if (read && "/campfire/stats".equals(path)) {
            text(response, 200, stats());
            return true;
        }
        if (read && "/campfire/time".equals(path)) {
            if (!database.benchmarkSession()) {
                text(response, 404, "not found");
                return true;
            }
            text(response, 200, timeDatabase());
            return true;
        }
        if ("POST".equals(method) && "/session".equals(path)) {
            login(request, response);
            return true;
        }
        if ("POST".equals(method) && "/session/logout".equals(path)) {
            database.deleteSession(cookie(request, "session_token"));
            response.setHeader("Set-Cookie", sessionCookie(request, "", 0));
            redirect(response, "/session/new");
            return true;
        }
        if (read && "/users/me/sidebar".equals(path)) {
            sidebar(request, response);
            return true;
        }
        if (read && "/searches".equals(path)) {
            search(request, response);
            return true;
        }
        if (read && path.startsWith("/users/") && path.endsWith("/avatar")) {
            int tokenStart = "/users/".length();
            int tokenEnd = path.length() - "/avatar".length();
            if (tokenEnd <= tokenStart) {
                text(response, 404, "not found");
                return true;
            }
            String token = path.substring(tokenStart, tokenEnd);
            if (!database.avatar(token)) {
                text(response, 404, "not found");
                return true;
            }
            response.setStatus(200);
            response.setContentType("image/png");
            response.setContentLength(PNG.length);
            if (!"HEAD".equals(method)) {
                response.getOutputStream().write(PNG);
            }
            return true;
        }
        if (path.startsWith("/rooms/")) {
            Long roomId = roomId(path);
            if (roomId == null) {
                text(response, 404, "not found");
                return true;
            }
            String rest = path.substring(("/rooms/" + roomId).length());
            if (rest.isEmpty() && read) {
                room(request, response, roomId);
                return true;
            }
            if ("/messages".equals(rest) && read) {
                messages(request, response, roomId);
                return true;
            }
            if ("/messages".equals(rest) && "POST".equals(method)) {
                post(request, response, roomId);
                return true;
            }
        }
        if (read && "/".equals(path)) {
            Database.Person user = database.authenticate(cookie(request, "session_token"));
            if (user == null) {
                redirect(response, "/session/new");
                return true;
            }
            Long home = database.firstRoom(user.id());
            redirect(response, home == null ? "/users/me/sidebar" : "/rooms/" + home);
            return true;
        }
        return false;
    }

    private void room(HttpServletRequest request, HttpServletResponse response, long roomId) throws IOException {
        Epoch start = database.epoch();
        Database.Person user = requireMember(request, response, roomId);
        if (user == null) {
            return;
        }
        String before = query(request.getQueryString(), "before");
        String key = key("/rooms/" + roomId + (before == null || before.isEmpty() ? "" : "?before=" + before), user.id());
        if (serveHit(request, response, key, start)) {
            return;
        }
        synchronized (stripe(key)) {
            if (serveHit(request, response, key, start)) {
                return;
            }
            String name = database.roomName(roomId);
            if (name == null) {
                redirect(response, "/");
                return;
            }
            List<Database.Msg> rows = latestOrBefore(response, roomId, before);
            if (rows == null) {
                return;
            }
            byte[] raw = roomPage(roomId, name, user.name(), database.sidebar(user.id()), rows, before != null && !before.isEmpty());
            admit(request, response, key, start, user, roomId, raw, HTML);
        }
    }

    private void messages(HttpServletRequest request, HttpServletResponse response, long roomId) throws IOException {
        Epoch start = database.epoch();
        Database.Person user = requireMember(request, response, roomId);
        if (user == null) {
            return;
        }
        String before = query(request.getQueryString(), "before");
        String key = key("/rooms/" + roomId + "/messages" + (before == null ? "" : "?before=" + before), user.id());
        if (serveHit(request, response, key, start)) {
            return;
        }
        synchronized (stripe(key)) {
            if (serveHit(request, response, key, start)) {
                return;
            }
            List<Database.Msg> rows;
            if (before == null || before.isEmpty()) {
                rows = database.latest(roomId, 40);
            } else {
                long anchor;
                try {
                    anchor = Long.parseLong(before);
                } catch (NumberFormatException e) {
                    text(response, 404, "not found");
                    return;
                }
                rows = database.before(roomId, anchor, 40);
                if (rows == null) {
                    text(response, 404, "not found");
                    return;
                }
            }
            if (rows.isEmpty()) {
                response.setStatus(204);
                response.setContentLength(0);
                return;
            }
            admit(request, response, key, start, user, roomId, messagesHtml(rows), HTML);
        }
    }

    private void sidebar(HttpServletRequest request, HttpServletResponse response) throws IOException {
        for (int attempt = 0; attempt < 3; attempt++) {
            Epoch start = database.epoch();
            Database.Person user = requireUser(request, response);
            if (user == null) {
                return;
            }
            String key = key("/users/me/sidebar", user.id());
            if (serveHit(request, response, key, start)) {
                return;
            }
            synchronized (stripe(key)) {
                if (serveHit(request, response, key, start)) {
                    return;
                }
                if (admit(request, response, key, start, user, null, sidebarPage(database.sidebar(user.id())), HTML)) {
                    return;
                }
            }
        }
        text(response, 503, "please retry");
    }

    private void search(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String query = query(request.getQueryString(), "q");
        if (query == null) {
            query = "";
        }
        String match = fts(query);
        for (int attempt = 0; attempt < 3; attempt++) {
            Epoch start = database.epoch();
            Database.Person user = requireUser(request, response);
            if (user == null) {
                return;
            }
            String key = key("/searches?q=" + query, user.id());
            if (serveHit(request, response, key, start)) {
                return;
            }
            synchronized (stripe(key)) {
                if (serveHit(request, response, key, start)) {
                    return;
                }
                List<Database.Msg> rows = match.isEmpty() ? List.of() : database.search(user.id(), match, 100);
                if (admit(request, response, key, start, user, null, searchPage(query, user.name(), database.sidebar(user.id()), rows), HTML)) {
                    return;
                }
            }
        }
        text(response, 503, "please retry");
    }

    private void post(HttpServletRequest request, HttpServletResponse response, long roomId) throws IOException {
        String token = cookie(request, "session_token");
        Database.Access access = database.access(token, roomId);
        if (access == null) {
            redirect(response, "/session/new");
            return;
        }
        if (!access.member()) {
            text(response, 404, "not found");
            return;
        }
        if (request.getCharacterEncoding() == null) {
            request.setCharacterEncoding(StandardCharsets.UTF_8.name());
        }
        String body = first(request.getParameter("message[body]"), request.getParameter("body"));
        if (body == null || body.isBlank()) {
            text(response, 422, "empty message");
            return;
        }
        if (body.length() > 20_000) {
            text(response, 413, "message too long");
            return;
        }
        String clientId = first(request.getParameter("message[client_message_id]"), request.getParameter("client_message_id"));
        if (!clientIdOk(clientId)) {
            byte[] bytes = new byte[16];
            random.nextBytes(bytes);
            clientId = "c" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
        Database.PostResult result = database.post(token, roomId, clientId, body);
        if (result.status() == 401) {
            redirect(response, "/session/new");
            return;
        }
        if (result.status() == 404) {
            text(response, 404, "not found");
            return;
        }
        Database.Msg message = result.message();
        String accept = request.getHeader("Accept");
        if (accept == null || !accept.contains("text/vnd.turbo-stream.html")) {
            redirect(response, "/rooms/" + roomId);
            return;
        }
        byte[] raw = turbo(roomId, message).getBytes(StandardCharsets.UTF_8);
        writeRaw(request, response, raw, gzip(raw), TURBO, null);
    }

    private void login(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (request.getCharacterEncoding() == null) {
            request.setCharacterEncoding(StandardCharsets.UTF_8.name());
        }
        Database.Person user = database.login(request.getParameter("email_address"), request.getParameter("password"));
        if (user == null) {
            text(response, 401, "unauthorized");
            return;
        }
        byte[] bytes = new byte[18];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        database.createSession(user.id(), token);
        response.setHeader("Set-Cookie", sessionCookie(request, token, 315360000));
        redirect(response, "/");
    }

    private boolean serveHit(HttpServletRequest request, HttpServletResponse response, String key, Epoch start) throws IOException {
        if (!start.same(database.epoch())) {
            return false;
        }
        Page hit = cache.get(key, start);
        if (hit == null) {
            return false;
        }
        writePage(request, response, hit);
        return true;
    }

    private boolean admit(HttpServletRequest request, HttpServletResponse response, String key, Epoch start, Database.Person user, Long roomId, byte[] raw, String contentType) throws IOException {
        Runnable hook = beforeAdmitForTest;
        beforeAdmitForTest = null;
        if (hook != null) {
            hook.run();
        }
        Epoch end = database.epoch();
        if (!start.same(end)) {
            if (!stillAuthorized(request, user.id(), roomId)) {
                redirect(response, database.authenticate(cookie(request, "session_token")) == null ? "/session/new" : "/");
                return true;
            }
            if (roomId == null) {
                return false;
            }
        }
        Database.Person again = database.person(user.id());
        Page page = new Page(raw, gzip(raw), contentType, etag(raw));
        if (start.same(end) && user.equals(again)) {
            cache.put(key, start, page);
        }
        writePage(request, response, page);
        return true;
    }

    /** Session, and for a room the membership, after a commit landed while the page was being built. */
    private boolean stillAuthorized(HttpServletRequest request, long userId, Long roomId) {
        String token = cookie(request, "session_token");
        if (roomId != null) {
            Database.Access access = database.access(token, roomId);
            return access != null && access.member() && access.person().id() == userId;
        }
        Database.Person person = database.authenticate(token);
        return person != null && person.id() == userId;
    }

    private static String sessionCookie(HttpServletRequest request, String token, int maxAge) {
        StringBuilder cookie = new StringBuilder("session_token=");
        cookie.append(token);
        cookie.append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=").append(maxAge);
        if (request.isSecure()) {
            cookie.append("; Secure");
        }
        return cookie.toString();
    }

    private void writePage(HttpServletRequest request, HttpServletResponse response, Page page) throws IOException {
        writeRaw(request, response, page.raw, page.gzip, page.contentType, page.etag);
    }

    private void writeRaw(HttpServletRequest request, HttpServletResponse response, byte[] raw, byte[] gzip, String contentType, String etag) throws IOException {
        writeRaw(request, response, raw, gzip, contentType, etag, "private");
    }

    private void writeRaw(HttpServletRequest request, HttpServletResponse response, byte[] raw, byte[] gzip, String contentType, String etag, String cacheControl) throws IOException {
        protect(response);
        String inm = etag == null ? null : request.getHeader("If-None-Match");
        if (etag != null && inm != null && (inm.equals(etag) || "*".equals(inm))) {
            response.setStatus(304);
            response.setHeader("ETag", etag);
            response.setContentLength(0);
            return;
        }
        boolean useGzip = gzip != null && acceptsGzip(request);
        byte[] body = useGzip ? gzip : raw;
        response.setStatus(200);
        response.setContentType(contentType);
        response.setHeader("Cache-Control", cacheControl);
        response.setHeader("Vary", "Accept-Encoding");
        if (etag != null) {
            response.setHeader("ETag", etag);
        }
        if (useGzip) {
            response.setHeader("Content-Encoding", "gzip");
        }
        response.setContentLength(body.length);
        if (!"HEAD".equals(request.getMethod())) {
            ServletOutputStream out = response.getOutputStream();
            out.write(body);
        }
        response.flushBuffer();
    }

    private Database.Person requireUser(HttpServletRequest request, HttpServletResponse response) {
        Database.Person user = database.authenticate(cookie(request, "session_token"));
        if (user == null) {
            redirect(response, "/session/new");
        }
        return user;
    }

    /** Session and membership in one query. Redirects to sign-in, or home when the user is not in the room. */
    private Database.Person requireMember(HttpServletRequest request, HttpServletResponse response, long roomId) {
        Database.Access access = database.access(cookie(request, "session_token"), roomId);
        if (access == null) {
            redirect(response, "/session/new");
            return null;
        }
        if (!access.member()) {
            redirect(response, "/");
            return null;
        }
        return access.person();
    }

    private static boolean clientIdOk(String id) {
        if (id == null || id.isEmpty() || id.length() > 80) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private Object stripe(String key) {
        return stripes[(key.hashCode() & Integer.MAX_VALUE) % stripes.length];
    }

    private static String key(String path, long userId) {
        return path + '#' + userId;
    }

    static boolean acceptsGzip(String header) {
        if (header == null || header.isEmpty()) {
            return false;
        }
        if ("gzip".equalsIgnoreCase(header)) {
            return true;
        }
        Double gzip = null;
        Double wildcard = null;
        for (String item : header.split(",")) {
            String[] parts = item.trim().split(";");
            if (parts.length == 0 || parts[0].isBlank()) {
                continue;
            }
            double quality = 1;
            for (int i = 1; i < parts.length; i++) {
                String param = parts[i].trim();
                if (param.length() > 2 && (param.charAt(0) == 'q' || param.charAt(0) == 'Q') && param.charAt(1) == '=') {
                    try {
                        quality = Double.parseDouble(param.substring(2).trim());
                    } catch (NumberFormatException e) {
                        quality = 0;
                    }
                }
            }
            if (parts[0].trim().equalsIgnoreCase("gzip")) {
                gzip = quality;
            } else if ("*".equals(parts[0].trim())) {
                wildcard = quality;
            }
        }
        if (gzip != null) {
            return gzip > 0;
        }
        return wildcard != null && wildcard > 0;
    }

    private static boolean acceptsGzip(HttpServletRequest request) {
        return acceptsGzip(request.getHeader("Accept-Encoding"));
    }

    private static boolean originAllowed(HttpServletRequest request) {
        String method = request.getMethod();
        if ("GET".equals(method) || "HEAD".equals(method)) {
            return true;
        }
        String origin = request.getHeader("Origin");
        if (origin != null) {
            String expected = request.getScheme() + "://" + request.getHeader("Host");
            if (!origin.equals(expected)) {
                return false;
            }
        }
        String site = request.getHeader("Sec-Fetch-Site");
        if ("same-origin".equals(site) || "same-site".equals(site)) {
            return true;
        }
        return site == null && !request.isSecure();
    }

    private static Long roomId(String path) {
        int start = "/rooms/".length();
        int end = path.indexOf('/', start);
        if (end < 0) {
            end = path.length();
        }
        if (end == start) {
            return null;
        }
        long value = 0;
        for (int i = start; i < end; i++) {
            char c = path.charAt(i);
            if (c < '0' || c > '9') {
                return null;
            }
            int digit = c - '0';
            if (value > (Long.MAX_VALUE - digit) / 10) {
                return null;
            }
            value = value * 10 + digit;
        }
        return value;
    }

    static String cookie(HttpServletRequest request, String name) {
        String header = request.getHeader("Cookie");
        if (header == null) {
            return null;
        }
        int cursor = 0;
        while (cursor < header.length()) {
            int semi = header.indexOf(';', cursor);
            if (semi < 0) {
                semi = header.length();
            }
            int eq = header.indexOf('=', cursor);
            if (eq > cursor && eq < semi) {
                int nameStart = cursor;
                while (nameStart < eq && header.charAt(nameStart) == ' ') {
                    nameStart++;
                }
                if (eq - nameStart == name.length() && header.regionMatches(nameStart, name, 0, name.length())) {
                    return decode(header.substring(eq + 1, semi).trim());
                }
            }
            cursor = semi + 1;
        }
        return null;
    }

    static String query(String query, String name) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        int cursor = 0;
        while (cursor < query.length()) {
            int amp = query.indexOf('&', cursor);
            if (amp < 0) {
                amp = query.length();
            }
            int eq = query.indexOf('=', cursor);
            if (eq > cursor && eq < amp && eq - cursor == name.length() && query.regionMatches(cursor, name, 0, name.length())) {
                return decode(query.substring(eq + 1, amp));
            }
            cursor = amp + 1;
        }
        return null;
    }

    static String fts(String query) {
        if (query == null || query.isBlank()) {
            return "";
        }
        String[] parts = query.replaceAll("[^\\p{L}\\p{N}_]+", " ").trim().split("\\s+");
        StringBuilder match = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (!match.isEmpty()) {
                match.append(' ');
            }
            match.append('"').append(part.replace("\"", "\"\"")).append('"');
        }
        return match.toString();
    }

    private static String decode(String value) {
        try {
            return java.net.URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new BadRequest();
        }
    }

    /** A query string or cookie percent-escape that {@code URLDecoder} rejects. */
    private static final class BadRequest extends RuntimeException {
    }

    private static String first(String preferred, String fallback) {
        return preferred != null && !preferred.isEmpty() ? preferred : fallback;
    }

    /** The headers Grails would add in its security filter. Set here so the short-circuit does not drop them. */
    private static void protect(HttpServletResponse response) {
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "SAMEORIGIN");
    }

    private static void redirect(HttpServletResponse response, String location) {
        protect(response);
        response.setStatus(302);
        response.setHeader("Location", location);
        response.setContentLength(0);
    }

    private static void text(HttpServletResponse response, int status, String body) throws IOException {
        protect(response);
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }

    private static byte[] gzip(byte[] raw) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(raw.length / 2 + 32);
        try (GZIPOutputStream zip = new GZIPOutputStream(buffer)) {
            zip.write(raw);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return buffer.toByteArray();
    }

    private static String etag(byte[] raw) {
        CRC32 crc = new CRC32();
        crc.update(raw);
        return "W/\"" + Long.toHexString(crc.getValue()) + "-" + raw.length + "\"";
    }

    private List<Database.Msg> latestOrBefore(HttpServletResponse response, long roomId, String before) throws IOException {
        if (before == null || before.isEmpty()) {
            return database.latest(roomId, 40);
        }
        long anchor;
        try {
            anchor = Long.parseLong(before);
        } catch (NumberFormatException e) {
            text(response, 404, "not found");
            return null;
        }
        List<Database.Msg> rows = database.before(roomId, anchor, 40);
        if (rows == null) {
            text(response, 404, "not found");
            return null;
        }
        return rows;
    }

    private static byte[] roomPage(long roomId, String name, String user, List<Database.RoomName> rooms, List<Database.Msg> messages, boolean older) {
        StringBuilder html = new StringBuilder(messages.size() * 180 + 1400);
        openShell(html, name + " · Campfire", rooms, roomId, user);
        html.append("<header class=\"top\"><div><p class=\"kicker\">Room</p><h1>");
        escape(html, name);
        html.append("</h1></div><a class=\"search-link\" href=\"/searches\">Search</a></header><main class=\"transcript\" id=\"messages_room_");
        html.append(roomId);
        html.append("\">");
        if (older) {
            html.append("<a class=\"older\" href=\"/rooms/").append(roomId).append("\">Latest</a>");
        }
        if (messages.size() == 40) {
            html.append("<a class=\"older\" href=\"/rooms/").append(roomId).append("?before=").append(messages.get(0).id()).append("\">Older</a>");
        }
        if (messages.isEmpty()) {
            html.append("<p class=\"empty\">No older messages.</p>");
        } else {
            messagesHtml(html, messages);
        }
        html.append("</main><form class=\"composer\" method=\"post\" action=\"/rooms/");
        html.append(roomId);
        html.append("/messages\"><textarea name=\"body\" rows=\"2\" required placeholder=\"Message ");
        escape(html, name);
        html.append("\"></textarea><button type=\"submit\">Send</button></form>");
        html.append("<script>var t=document.querySelector('.transcript');if(t)t.scrollTop=t.scrollHeight</script>");
        closeShell(html);
        return html.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] messagesHtml(List<Database.Msg> messages) {
        StringBuilder html = new StringBuilder(messages.size() * 160);
        messagesHtml(html, messages);
        return html.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void messagesHtml(StringBuilder html, List<Database.Msg> messages) {
        for (Database.Msg message : messages) {
            html.append("<div class=\"message\" id=\"message_");
            escape(html, message.clientId());
            html.append("\" data-message-id=\"");
            html.append(message.id());
            html.append("\">");
            String author = message.author() == null ? "" : message.author();
            if (!author.isEmpty()) {
                html.append("<span class=\"avatar\" aria-hidden=\"true\">");
                html.append(Character.toUpperCase(author.charAt(0)));
                html.append("</span>");
            }
            html.append("<h3>");
            escape(html, author);
            html.append("</h3><turbo-frame id=\"edit_message_");
            escape(html, message.clientId());
            html.append("\"><div class=\"body\" id=\"presentation_message_");
            escape(html, message.clientId());
            html.append("\"><p>");
            escape(html, message.body());
            html.append("</p></div></turbo-frame></div>");
        }
    }

    private static byte[] sidebarPage(List<Database.RoomName> rooms) {
        StringBuilder html = new StringBuilder(rooms.size() * 80 + 800);
        openShell(html, "Rooms · Campfire", rooms, 0, "");
        html.append("<header class=\"top\"><div><p class=\"kicker\">Campfire</p><h1>Rooms</h1></div></header><main class=\"transcript\"><p class=\"empty\">Choose a room from the list.</p></main>");
        closeShell(html);
        return html.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] searchPage(String query, String user, List<Database.RoomName> rooms, List<Database.Msg> messages) {
        StringBuilder html = new StringBuilder(messages.size() * 180 + 1200);
        openShell(html, "Search · Campfire", rooms, 0, user);
        html.append("<header class=\"top\"><div><p class=\"kicker\">Search</p><h1>Messages</h1></div><form class=\"searchbar\" method=\"get\" action=\"/searches\"><input name=\"q\" value=\"");
        escape(html, query);
        html.append("\" placeholder=\"Search messages\"><button type=\"submit\">Search</button></form></header><div class=\"transcript results\">");
        if (messages.isEmpty()) {
            html.append("<p class=\"empty\">No messages matched.</p>");
        } else {
            messagesHtml(html, messages);
        }
        html.append("</div>");
        closeShell(html);
        return html.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void openShell(StringBuilder html, String title, List<Database.RoomName> rooms, long currentId, String user) {
        html.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><title>");
        escape(html, title);
        html.append("</title><link rel=\"stylesheet\" href=\"/assets/campfire.css\"></head><body class=\"app\"><aside><a class=\"brand\" href=\"/\">Campfire</a><nav id=\"shared_rooms\">");
        for (Database.RoomName room : rooms) {
            html.append("<a");
            if (room.id() == currentId) {
                html.append(" class=\"current\" aria-current=\"page\"");
            }
            html.append(" href=\"/rooms/").append(room.id()).append("\">");
            escape(html, room.name());
            html.append("</a>");
        }
        html.append("</nav><div class=\"aside-foot\"><span>");
        escape(html, user);
        html.append("</span><form method=\"post\" action=\"/session/logout\"><button class=\"quiet\" type=\"submit\">Sign out</button></form></div></aside><div class=\"column\">");
    }

    private static void closeShell(StringBuilder html) {
        html.append("</div></body></html>");
    }

    private static byte[] resource(String name) {
        try (InputStream in = CampfireEngine.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("Missing " + name);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String turbo(long roomId, Database.Msg message) {
        StringBuilder html = new StringBuilder(256);
        html.append("<turbo-stream action=\"append\" target=\"messages_room_");
        html.append(roomId);
        html.append("\"><template>");
        messagesHtml(html, List.of(message));
        html.append("</template></turbo-stream>");
        return html.toString();
    }

    private static void escape(StringBuilder html, String value) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> html.append("&amp;");
                case '<' -> html.append("&lt;");
                case '>' -> html.append("&gt;");
                case '"' -> html.append("&quot;");
                default -> html.append(c);
            }
        }
    }
}
