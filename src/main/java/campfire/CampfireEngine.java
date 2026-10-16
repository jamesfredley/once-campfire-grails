package campfire;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import jakarta.servlet.AsyncContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.util.Arrays;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

    /** Test seam. Runs once after a post commits and before that post is published, while later posts wait. */
    static volatile Runnable beforePublishForTest;

    /** Test seam. The next N live subscriptions are rejected so a browser can prove it reconnects. */
    static final AtomicInteger failLiveForTest = new AtomicInteger();

    /** Test seam. Runs once on the live thread after the gap is read and before the queue is polled. */
    static volatile Runnable beforeLivePollForTest;

    /** Test seam. Runs on the live thread before each replay page. The test clears it. */
    static volatile Runnable beforeReplayBatchForTest;

    /** Rejects the next live subscription. Called on the running engine so the test and the server agree. */
    public void failNextLive() {
        failLiveForTest.set(1);
    }

    public void clearLiveFailures() {
        failLiveForTest.set(0);
    }

    private final Object publishOrder = new Object();

    private static final int MAX_FILE = 2_000_000;

    private final Database database;
    private final ResponseCache cache;
    private final RoomEvents events;
    private final Semaphore streams = new Semaphore(32);
    private final Object[] stripes = new Object[16];
    private final SecureRandom random = new SecureRandom();

    public CampfireEngine(Database database, ResponseCache cache) {
        this(database, cache, new RoomEvents());
    }

    public CampfireEngine(Database database, ResponseCache cache, RoomEvents events) {
        this.database = database;
        this.cache = cache;
        this.events = events;
        for (int i = 0; i < stripes.length; i++) {
            stripes[i] = new Object();
        }
    }

    public RoomEvents events() {
        return events;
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
        if (bearerToken(request) == null && !originAllowed(request)) {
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
            protect(response);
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
            if ("/events".equals(rest) && read) {
                live(request, response, roomId);
                return true;
            }
        }
        if (read && path.startsWith("/attachments/")) {
            attachment(request, response, path);
            return true;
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
                protect(response);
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
        String bearer = bearerToken(request);
        String token = bearer == null ? cookie(request, "session_token") : bearer;
        Database.Access access = bearer == null ? database.access(token, roomId) : database.bot(token, roomId);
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
        String fileName = null;
        String fileType = null;
        byte[] fileBytes = null;
        String body;
        String clientId;
        if (request.getContentType() != null && request.getContentType().toLowerCase().startsWith("multipart/")) {
            Upload upload = upload(request);
            if (upload == null) {
                text(response, 400, "bad request");
                return;
            }
            if (upload.tooBig) {
                text(response, 413, "file too large");
                return;
            }
            if (upload.fileBytes != null && upload.fileBytes.length > MAX_FILE) {
                text(response, 413, "file too large");
                return;
            }
            body = upload.body;
            fileName = upload.fileName;
            fileType = upload.fileType;
            fileBytes = upload.fileBytes;
            clientId = upload.clientId;
        } else {
            body = first(request.getParameter("message[body]"), request.getParameter("body"));
            clientId = first(request.getParameter("message[client_message_id]"), request.getParameter("client_message_id"));
        }
        if ((body == null || body.isBlank()) && fileBytes == null) {
            text(response, 422, "empty message");
            return;
        }
        if (body == null || body.isBlank()) {
            body = fileName;
        }
        if (body.length() > 20_000) {
            text(response, 413, "message too long");
            return;
        }
        if (!clientIdOk(clientId)) {
            byte[] bytes = new byte[16];
            random.nextBytes(bytes);
            clientId = "c" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
        Database.PostResult result;
        synchronized (publishOrder) {
            result = database.post(token, roomId, clientId, body, fileName, fileType, fileBytes);
            if (result.status() == 200) {
                Runnable hook = beforePublishForTest;
                beforePublishForTest = null;
                if (hook != null) {
                    hook.run();
                }
                events.publish(roomId, messageFragment(result.message()));
            }
        }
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

    private void live(HttpServletRequest request, HttpServletResponse response, long roomId) throws IOException {
        if ("HEAD".equals(request.getMethod())) {
            protect(response);
            response.setStatus(200);
            response.setContentType("text/event-stream;charset=UTF-8");
            response.setContentLength(0);
            return;
        }
        int pending = failLiveForTest.get();
        if (pending > 0 && failLiveForTest.compareAndSet(pending, pending - 1)) {
            text(response, 503, "please retry");
            return;
        }
        if (requireMember(request, response, roomId) == null) {
            return;
        }
        if (!request.isAsyncSupported() || !streams.tryAcquire()) {
            text(response, 503, "please retry");
            return;
        }
        AsyncContext async;
        try {
            async = request.startAsync(request, response);
        } catch (IllegalStateException e) {
            streams.release();
            text(response, 503, "please retry");
            return;
        }
        async.setTimeout(0);
        HttpServletRequest asyncRequest = (HttpServletRequest) async.getRequest();
        HttpServletResponse asyncResponse = (HttpServletResponse) async.getResponse();
        Thread worker = new Thread(() -> {
            try {
                writeLive(asyncRequest, asyncResponse, roomId);
            } catch (IOException ignored) {
                // The browser closed the stream.
            } finally {
                streams.release();
                try {
                    async.complete();
                } catch (IllegalStateException ignored) {
                    // The container already finished this request.
                }
            }
        }, "campfire-events");
        worker.setDaemon(true);
        worker.start();
    }

    private void writeLive(HttpServletRequest request, HttpServletResponse response, long roomId) throws IOException {
        protect(response);
        response.setStatus(200);
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Accel-Buffering", "no");
        long replayAfter = afterId(request);
        // Subscribe first so a post that lands during replay is queued instead of falling between the query and the poll.
        RoomEvents.Subscription subscription = events.subscribe(roomId);
        ServletOutputStream out = response.getOutputStream();
        try {
            out.write(":\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            if (!stillMember(request, roomId)) {
                return;
            }
            while (replayAfter >= 0) {
                Runnable beforeBatch = beforeReplayBatchForTest;
                if (beforeBatch != null) {
                    beforeBatch.run();
                }
                if (!stillMember(request, roomId)) {
                    return;
                }
                List<Database.Msg> missed = database.after(roomId, replayAfter, 40);
                if (missed.isEmpty()) {
                    break;
                }
                for (Database.Msg message : missed) {
                    writeEvent(out, messageFragment(message));
                    replayAfter = message.id();
                }
                out.flush();
                if (missed.size() < 40) {
                    break;
                }
            }
            Runnable hold = beforeLivePollForTest;
            beforeLivePollForTest = null;
            if (hold != null) {
                hold.run();
            }
            while (!Thread.currentThread().isInterrupted()) {
                String html = subscription.poll(15, TimeUnit.SECONDS);
                if (!stillMember(request, roomId)) {
                    return;
                }
                if (html == null) {
                    out.write(":\n\n".getBytes(StandardCharsets.UTF_8));
                } else if (RoomEvents.RESYNC.equals(html)) {
                    return;
                } else {
                    writeEvent(out, html);
                }
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            events.unsubscribe(subscription);
        }
    }

    /**
     * Negative when the caller did not ask for messages posted after the rendered page.
     * A reconnect sends {@code Last-Event-ID}. The newer of that and {@code after} is the cursor.
     */
    private static long afterId(HttpServletRequest request) {
        Long query = cursor(query(request.getQueryString(), "after"));
        Long header = cursor(request.getHeader("Last-Event-ID"));
        if (query == null && header == null) {
            return -1;
        }
        long value = query == null ? -1 : query;
        if (header != null) {
            value = value < 0 ? header : Math.max(value, header);
        }
        return value;
    }

    /** Absent when the field was not sent. {@link Long#MAX_VALUE} when it was sent but is not a number. */
    private static Long cursor(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private boolean stillMember(HttpServletRequest request, long roomId) {
        Database.Person user = database.authenticate(cookie(request, "session_token"));
        return user != null && database.member(user.id(), roomId);
    }

    private static void writeEvent(ServletOutputStream out, String html) throws IOException {
        String normalized = html.replace("\r\n", "\n").replace('\r', '\n');
        long id = eventId(normalized);
        if (id > 0) {
            out.write(("id: " + id + "\n").getBytes(StandardCharsets.UTF_8));
        }
        out.write("data: ".getBytes(StandardCharsets.UTF_8));
        out.write(normalized.replace("\n", "\ndata: ").getBytes(StandardCharsets.UTF_8));
        out.write("\n\n".getBytes(StandardCharsets.UTF_8));
    }

    private static long eventId(String html) {
        String marker = "data-message-id=\"";
        int at = html.indexOf(marker);
        if (at < 0) {
            return -1;
        }
        int start = at + marker.length();
        int end = html.indexOf('"', start);
        if (end < 0) {
            return -1;
        }
        try {
            return Long.parseLong(html.substring(start, end));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void attachment(HttpServletRequest request, HttpServletResponse response, String path) throws IOException {
        String raw = path.substring("/attachments/".length());
        long id;
        try {
            id = Long.parseLong(raw);
        } catch (NumberFormatException e) {
            text(response, 404, "not found");
            return;
        }
        Database.FileBlob file = database.attachment(cookie(request, "session_token"), id);
        if (file == null || file.bytes() == null) {
            text(response, 404, "not found");
            return;
        }
        String imageType = canonicalImageType(file.contentType());
        protect(response);
        response.setHeader("Cache-Control", "private, no-store");
        response.setStatus(200);
        response.setContentType(imageType == null ? "application/octet-stream" : imageType);
        response.setHeader("Content-Disposition", contentDisposition(imageType != null, file.name()));
        response.setContentLength(file.bytes().length);
        if (!"HEAD".equals(request.getMethod())) {
            response.getOutputStream().write(file.bytes());
        }
    }

    private static final class Upload {
        private String body;
        private String fileName;
        private String fileType;
        private byte[] fileBytes;
        private String clientId;
        private boolean tooBig;
    }

    private static boolean previewable(String contentType) {
        return canonicalImageType(contentType) != null;
    }

    /** A browser-previewable image with one canonical type. Parameters and lists are not images. */
    private static String canonicalImageType(String contentType) {
        if (contentType == null) {
            return null;
        }
        String type = contentType.trim().toLowerCase();
        if (type.indexOf(',') >= 0 || type.indexOf(';') >= 0 || type.indexOf(' ') >= 0 || type.indexOf('\t') >= 0) {
            return null;
        }
        return switch (type) {
            case "image/png", "image/gif", "image/webp", "image/jpeg" -> type;
            default -> null;
        };
    }

    /** ASCII `filename` plus RFC 5987 `filename*`, so a non-ASCII name does not drop the header. */
    private static String contentDisposition(boolean inline, String name) {
        String filename = name == null || name.isBlank() ? "download" : name.replaceAll("[\\r\\n\"]", "");
        StringBuilder ascii = new StringBuilder(filename.length());
        for (int i = 0; i < filename.length(); i++) {
            char c = filename.charAt(i);
            ascii.append(c >= 0x20 && c <= 0x7E ? c : '_');
        }
        if (ascii.isEmpty() || ascii.toString().isBlank()) {
            ascii.setLength(0);
            ascii.append("download");
        }
        String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return (inline ? "inline" : "attachment") + "; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    /** Tomcat reports a multipart part over the container limit with this exception, after consuming the body. */
    private static boolean sizeLimited(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String type = current.getClass().getName();
            if (type.endsWith("SizeLimitExceededException") || type.endsWith("FileSizeLimitExceededException")) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase().contains("exceeds its maximum")) {
                return true;
            }
        }
        return false;
    }

    /** One file and the text fields from a browser multipart post. Tomcat has not parsed it yet. */
    private static Upload upload(HttpServletRequest request) throws IOException {
        try {
            java.util.Collection<jakarta.servlet.http.Part> parts = request.getParts();
            if (parts != null && !parts.isEmpty()) {
                return fromParts(parts);
            }
        } catch (IllegalStateException | jakarta.servlet.ServletException e) {
            if (sizeLimited(e)) {
                Upload rejected = new Upload();
                rejected.tooBig = true;
                return rejected;
            }
            // The container has not parsed this body. Read it below.
        }
        String header = request.getContentType();
        int marker = header.toLowerCase().indexOf("boundary=");
        if (marker < 0) {
            return null;
        }
        String boundary = header.substring(marker + "boundary=".length()).trim();
        int semi = boundary.indexOf(';');
        if (semi >= 0) {
            boundary = boundary.substring(0, semi).trim();
        }
        if (boundary.length() >= 2 && boundary.startsWith("\"") && boundary.endsWith("\"")) {
            boundary = boundary.substring(1, boundary.length() - 1);
        }
        byte[] raw = readLimited(request.getInputStream(), MAX_FILE + 64_000);
        if (raw == null) {
            Upload rejected = new Upload();
            rejected.tooBig = true;
            return rejected;
        }
        byte[] dash = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        Upload upload = new Upload();
        boolean closed = false;
        int cursor = indexOfBoundary(raw, dash, 0);
        while (cursor >= 0) {
            cursor += dash.length;
            if (delimiter(raw, cursor) == 2) {
                closed = true;
                break;
            }
            if (delimiter(raw, cursor) != 1) {
                return null;
            }
            if (cursor + 1 < raw.length && raw[cursor] == '\r') {
                cursor += 2;
            } else if (cursor < raw.length && raw[cursor] == '\n') {
                cursor += 1;
            }
            int next = indexOfBoundary(raw, dash, cursor);
            if (next < 0) {
                return null;
            }
            int headerEnd = -1;
            int sep = 0;
            int crlf = indexOf(raw, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), cursor);
            int lf = indexOf(raw, "\n\n".getBytes(StandardCharsets.ISO_8859_1), cursor);
            if (crlf >= 0 && crlf <= next) {
                headerEnd = crlf;
                sep = 4;
            }
            if (lf >= 0 && lf <= next && (headerEnd < 0 || lf < headerEnd)) {
                headerEnd = lf;
                sep = 2;
            }
            if (headerEnd < 0) {
                cursor = next;
                continue;
            }
            String headers = new String(raw, cursor, headerEnd - cursor, StandardCharsets.ISO_8859_1);
            int start = headerEnd + sep;
            int end = next;
            if (end - 2 >= start && raw[end - 2] == '\r' && raw[end - 1] == '\n') {
                end -= 2;
            } else if (end - 1 >= start && raw[end - 1] == '\n') {
                end -= 1;
            }
            byte[] value = Arrays.copyOfRange(raw, start, Math.max(start, end));
            String name = disposition(headers, "name");
            if ("file".equals(name)) {
                String submitted = disposition(headers, "filename");
                if (value.length == 0 && (submitted == null || submitted.isBlank())) {
                    cursor = next;
                    continue;
                }
                upload.fileName = submitted == null || submitted.isBlank() ? "file" : submitted;
                int type = headers.toLowerCase().indexOf("content-type:");
                upload.fileType = type < 0 ? "application/octet-stream" : headers.substring(type + "content-type:".length()).trim();
                int line = upload.fileType.indexOf('\n');
                if (line >= 0) {
                    upload.fileType = upload.fileType.substring(0, line).trim();
                }
                upload.fileBytes = value;
            } else if ("body".equals(name) || "message[body]".equals(name)) {
                upload.body = new String(value, StandardCharsets.UTF_8);
            } else if (clientIdField(name) && (upload.clientId == null || upload.clientId.isBlank())) {
                upload.clientId = new String(value, StandardCharsets.UTF_8).trim();
            }
            cursor = next;
        }
        return closed ? upload : null;
    }

    private static boolean clientIdField(String name) {
        return "client_message_id".equals(name) || "message[client_message_id]".equals(name);
    }

    private static String disposition(String headers, String key) {
        String needle = key + "=\"";
        int at = headers.indexOf(needle);
        if (at < 0) {
            return null;
        }
        int start = at + needle.length();
        int end = headers.indexOf('"', start);
        return end < 0 ? null : headers.substring(start, end);
    }

    private static Upload fromParts(java.util.Collection<jakarta.servlet.http.Part> parts) throws IOException {
        Upload upload = new Upload();
        for (jakarta.servlet.http.Part part : parts) {
            byte[] value = readLimited(part.getInputStream(), MAX_FILE + 64_000);
            if (value == null) {
                upload.tooBig = true;
                return upload;
            }
            if ("file".equals(part.getName())) {
                String submitted = part.getSubmittedFileName();
                if (value.length == 0 && (submitted == null || submitted.isBlank())) {
                    continue;
                }
                upload.fileName = submitted == null || submitted.isBlank() ? "file" : submitted;
                upload.fileType = part.getContentType() == null ? "application/octet-stream" : part.getContentType();
                upload.fileBytes = value;
            } else if ("body".equals(part.getName()) || "message[body]".equals(part.getName())) {
                upload.body = new String(value, StandardCharsets.UTF_8);
            } else if (clientIdField(part.getName()) && (upload.clientId == null || upload.clientId.isBlank())) {
                upload.clientId = new String(value, StandardCharsets.UTF_8).trim();
            }
        }
        return upload;
    }

    private static int indexOfBoundary(byte[] raw, byte[] dash, int from) {
        int at = indexOf(raw, dash, from);
        while (at >= 0) {
            boolean lineStart = at == 0 || raw[at - 1] == '\n';
            if (lineStart && delimiter(raw, at + dash.length) != 0) {
                return at;
            }
            at = indexOf(raw, dash, at + 1);
        }
        return -1;
    }

    /**
     * 2 when the matched boundary is the closing {@code --boundary--} line.
     * 1 when it starts another part. 0 when the bytes only share the boundary's prefix.
     * A line ending is LF or CRLF. A bare carriage return is not enough, so a cut-off
     * {@code --boundary--\r} cannot accept the part. EOF is a line ending only for the close.
     */
    private static int delimiter(byte[] raw, int after) {
        int end = after;
        boolean closing = false;
        if (after + 1 < raw.length && raw[after] == '-' && raw[after + 1] == '-') {
            closing = true;
            end = after + 2;
            while (end < raw.length && (raw[end] == ' ' || raw[end] == '\t')) {
                end++;
            }
        }
        if (end >= raw.length) {
            return closing ? 2 : 0;
        }
        if (raw[end] == '\n' || (raw[end] == '\r' && end + 1 < raw.length && raw[end + 1] == '\n')) {
            return closing ? 2 : 1;
        }
        return 0;
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) >= 0) {
            total += read;
            if (total > max) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static int indexOf(byte[] raw, byte[] needle, int from) {
        if (needle.length == 0 || from < 0) {
            return -1;
        }
        for (int i = from; i + needle.length <= raw.length; i++) {
            boolean match = true;
            for (int j = 0; j < needle.length; j++) {
                if (raw[i + j] != needle[j]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return i;
            }
        }
        return -1;
    }

    private static String bearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = header.substring(7).trim();
        return token.isEmpty() ? null : token;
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
            html.append(older ? "<p class=\"empty\">No older messages.</p>" : "<p class=\"empty\">No messages yet.</p>");
        } else {
            messagesHtml(html, messages);
        }
        html.append("</main><form class=\"composer\" method=\"post\" enctype=\"multipart/form-data\" action=\"/rooms/");
        html.append(roomId);
        html.append("/messages\"><textarea name=\"body\" rows=\"2\" placeholder=\"Message ");
        escape(html, name);
        html.append("\"></textarea><input class=\"file\" type=\"file\" name=\"file\" aria-label=\"Attach a file\"><button type=\"submit\">Send</button></form>");
        html.append("<script>(function(){var t=document.querySelector('.transcript');if(t)t.scrollTop=t.scrollHeight;");
        if (!older) {
            long lastId = messages.isEmpty() ? 0 : messages.get(messages.size() - 1).id();
            html.append("if(window.EventSource){var wait=1000,last=");
            html.append(lastId);
            html.append(";function open(){var es=new EventSource('/rooms/");
            html.append(roomId);
            html.append("/events?after='+last);es.onmessage=function(ev){wait=1000;if(!t)return;var w=document.createElement('div');w.innerHTML=ev.data;var n=w.querySelector('.message');if(!n)return;");
            html.append("var id=n.getAttribute('data-message-id');var seen=ev.lastEventId?parseInt(ev.lastEventId,10):NaN;");
            html.append("if(id&&t.querySelector('[data-message-id=\"'+id+'\"]')){if(!isNaN(seen))last=seen;return;}");
            html.append("t.appendChild(n);t.scrollTop=t.scrollHeight;if(!isNaN(seen))last=seen;");
            html.append("if(document.hidden&&window.Notification&&Notification.permission==='granted'){new Notification('Campfire',{body:(n.innerText||'').slice(0,140)});}");
            html.append("};es.onerror=function(){if(es.readyState!==EventSource.CLOSED)return;var delay=wait;wait=Math.min(wait*2,15000);setTimeout(open,delay);};}open();}");
        }
        html.append("})();</script>");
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
            html.append("</p>");
            if (message.fileId() != null) {
                html.append("<p>");
                if (previewable(message.fileType())) {
                    html.append("<img class=\"preview\" alt=\"");
                    escape(html, message.fileName());
                    html.append("\" src=\"/attachments/").append(message.fileId()).append("\">");
                } else {
                    html.append("<a href=\"/attachments/").append(message.fileId()).append("\">");
                    escape(html, message.fileName() == null ? "Download" : message.fileName());
                    html.append("</a>");
                }
                html.append("</p>");
            }
            html.append("</div></turbo-frame></div>");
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
            html.append("</span><button class=\"quiet\" type=\"button\" id=\"alerts\">Alerts</button><form method=\"post\" action=\"/session/logout\"><button class=\"quiet\" type=\"submit\">Sign out</button></form></div></aside><div class=\"column\">");
    }

    private static void closeShell(StringBuilder html) {
        html.append("<script>var b=document.querySelector('#alerts');if(b)b.addEventListener('click',function(){if(window.Notification)Notification.requestPermission();});</script></div></body></html>");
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

    private static String messageFragment(Database.Msg message) {
        StringBuilder html = new StringBuilder(256);
        messagesHtml(html, List.of(message));
        return html.toString();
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
