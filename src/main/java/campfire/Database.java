package campfire;

import at.favre.lib.crypto.bcrypt.BCrypt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SQLite in WAL mode. Readers come from a pool of prepared connections.
 * One writer serializes commits. A separate observer connection is the only
 * place {@code PRAGMA data_version} is read, because that counter is per
 * connection and would disagree across the pool.
 */
public final class Database implements AutoCloseable {
    public record Person(long id, String name, int role, int status) {}

    /** One round trip: the session's user, and whether that user is in the room. */
    public record Access(Person person, boolean member) {}

    public record Msg(long id, String clientId, String author, String body, Long fileId, String fileName, String fileType) {
        public Msg(long id, String clientId, String author, String body) {
            this(id, clientId, author, body, null, null, null);
        }
    }

    public record FileBlob(String name, String contentType, byte[] bytes) {}

    public record PostResult(Msg message, int status) {}

    public record RoomName(long id, String name) {}

    private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final int WATERCOOLER_MESSAGES = 4000;

    private final Connection writer;
    private final Connection observer;
    private final PreparedStatement observerVersion;
    private final Connection checkpoint;
    private final ArrayBlockingQueue<Reader> readers;
    private final AtomicLong writes = new AtomicLong();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final ReentrantLock observerLock = new ReentrantLock();
    private volatile boolean writerBroken;
    /** Test seam. The next post throws after the message insert, before the rest of the transaction. */
    static volatile boolean failAfterMessageInsertForTest;
    /** Test seam. The next seed throws after the user inserts, before commit. */
    static volatile boolean failSeedForTest;
    /** Test seam. The next rollback throws, which must quarantine the writer instead of committing. */
    static volatile boolean failRollbackForTest;
    static volatile Runnable beforePostAuthorizationForTest;
    private final PreparedStatement postAccess;
    private final PreparedStatement insertMessage;
    private final PreparedStatement insertRichText;
    private final PreparedStatement insertSearch;
    private final PreparedStatement markUnread;
    private final PreparedStatement touchRoom;
    private final PreparedStatement insertSession;
    private final PreparedStatement deleteSession;
    private final PreparedStatement insertAttachment;
    private final Thread checkpointer;
    private final boolean benchSession;
    private volatile boolean closed;

    private Database(Path path, int readPool, boolean benchSession) throws SQLException, IOException {
        this.benchSession = benchSession;
        Files.createDirectories(path.getParent() == null ? Path.of(".") : path.getParent());
        writer = open(path, false);
        try {
            schemaAndSeed();
        } catch (Exception e) {
            abandonWriter();
            if (e instanceof SQLException sql) {
                throw sql;
            }
            if (e instanceof IOException io) {
                throw io;
            }
            if (e instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new SQLException(e);
        }
        postAccess = writer.prepareStatement(
                "SELECT u.id, u.name, u.role, u.status, " +
                "EXISTS(SELECT 1 FROM memberships m WHERE m.user_id=u.id AND m.room_id=?) " +
                "FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.token=? AND u.status=0");
        insertMessage = writer.prepareStatement(
                "INSERT INTO messages(client_message_id, created_at, creator_id, room_id, updated_at) VALUES (?,?,?,?,?)",
                Statement.RETURN_GENERATED_KEYS);
        insertRichText = writer.prepareStatement(
                "INSERT INTO action_text_rich_texts(body, created_at, name, record_id, record_type, updated_at) VALUES (?,?,'body',?,'Message',?)");
        insertSearch = writer.prepareStatement(
                "INSERT INTO message_search_index(rowid, body) VALUES (?,?)");
        markUnread = writer.prepareStatement(
                "UPDATE memberships SET unread_at=?, updated_at=? WHERE room_id=? AND user_id<>? AND unread_at IS NULL");
        touchRoom = writer.prepareStatement("UPDATE rooms SET updated_at=? WHERE id=?");
        insertSession = writer.prepareStatement(
                "INSERT INTO sessions(user_id, token, user_agent, ip_address, last_active_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?)");
        deleteSession = writer.prepareStatement("DELETE FROM sessions WHERE token=?");
        insertAttachment = writer.prepareStatement(
                "INSERT INTO attachments(message_id, name, content_type, bytes) VALUES (?,?,?,?)");
        observer = open(path, true);
        observerVersion = observer.prepareStatement("PRAGMA data_version");
        checkpoint = open(path, false);
        readers = new ArrayBlockingQueue<>(readPool);
        for (int i = 0; i < readPool; i++) {
            readers.add(new Reader(open(path, true)));
        }
        checkpointer = new Thread(this::checkpointLoop, "campfire-checkpoint");
        checkpointer.setDaemon(true);
        checkpointer.start();
    }

    public static Database open(Path path, int readPool) {
        return open(path, readPool, false);
    }

    /** {@code benchSession} inserts the passwordless {@code session_token=bench} row. The benchmark task opts in. */
    public static Database open(Path path, int readPool, boolean benchSession) {
        int pool = Math.max(1, Math.min(readPool, 64));
        try {
            return new Database(path, pool, benchSession);
        } catch (Exception e) {
            throw new IllegalStateException("Could not open " + path, e);
        }
    }

    public Epoch epoch() {
        observerLock.lock();
        try (ResultSet rs = observerVersion.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalStateException("PRAGMA data_version returned nothing");
            }
            return new Epoch(rs.getLong(1), writes.get());
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            observerLock.unlock();
        }
    }

    public Person authenticate(String token) {
        if (token == null || token.isEmpty() || ("bench".equals(token) && !benchSession)) {
            return null;
        }
        Reader reader = checkout();
        try {
            reader.auth.setString(1, token);
            try (ResultSet rs = reader.auth.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Person(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public Person person(long id) {
        Reader reader = checkout();
        try {
            reader.person.setLong(1, id);
            try (ResultSet rs = reader.person.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Person(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public Access access(String token, long roomId) {
        if (token == null || token.isEmpty() || ("bench".equals(token) && !benchSession)) {
            return null;
        }
        Reader reader = checkout();
        try {
            reader.access.setLong(1, roomId);
            reader.access.setString(2, token);
            try (ResultSet rs = reader.access.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Access(new Person(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4)), rs.getInt(5) == 1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public boolean member(long userId, long roomId) {
        Reader reader = checkout();
        try {
            reader.member.setLong(1, userId);
            reader.member.setLong(2, roomId);
            try (ResultSet rs = reader.member.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public String roomName(long roomId) {
        Reader reader = checkout();
        try {
            reader.roomName.setLong(1, roomId);
            try (ResultSet rs = reader.roomName.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public List<Msg> latest(long roomId, int limit) {
        Reader reader = checkout();
        try {
            reader.latest.setLong(1, roomId);
            reader.latest.setInt(2, limit);
            return readMessages(reader.latest);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    /** Messages strictly older than {@code beforeId} in the same room, oldest first. Null when the anchor is not in the room. */
    public List<Msg> before(long roomId, long beforeId, int limit) {
        Reader reader = checkout();
        try {
            reader.anchor.setLong(1, beforeId);
            reader.anchor.setLong(2, roomId);
            String createdAt;
            try (ResultSet rs = reader.anchor.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                createdAt = rs.getString(1);
            }
            reader.before.setLong(1, roomId);
            reader.before.setString(2, createdAt);
            reader.before.setString(3, createdAt);
            reader.before.setLong(4, beforeId);
            reader.before.setInt(5, limit);
            return readMessages(reader.before);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    /**
     * The oldest messages newer than {@code afterId} in this room, at most {@code limit}, in ascending id order.
     * The caller repeats with the last returned id until the page is short, so a long gap is not dropped.
     */
    public List<Msg> after(long roomId, long afterId, int limit) {
        Reader reader = checkout();
        try {
            reader.after.setLong(1, roomId);
            reader.after.setLong(2, afterId);
            reader.after.setInt(3, limit);
            return readMessages(reader.after, true);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public List<Msg> search(long userId, String match, int limit) {
        Reader reader = checkout();
        try {
            reader.search.setLong(1, userId);
            reader.search.setString(2, match);
            reader.search.setInt(3, limit);
            return readMessages(reader.search);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public boolean avatar(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        Reader reader = checkout();
        try {
            reader.avatar.setString(1, token);
            try (ResultSet rs = reader.avatar.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    /** Lowest room id this user can open, or null when they have none. */
    public Long firstRoom(long userId) {
        Reader reader = checkout();
        try {
            reader.firstRoom.setLong(1, userId);
            try (ResultSet rs = reader.firstRoom.executeQuery()) {
                return rs.next() ? rs.getLong(1) : null;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public List<RoomName> sidebar(long userId) {
        Reader reader = checkout();
        try {
            reader.sidebar.setLong(1, userId);
            try (ResultSet rs = reader.sidebar.executeQuery()) {
                List<RoomName> rooms = new ArrayList<>();
                while (rs.next()) {
                    rooms.add(new RoomName(rs.getLong(1), rs.getString(2)));
                }
                return rooms;
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public boolean benchmarkSession() {
        return benchSession;
    }

    public Person login(String email, String password) {
        if (email == null || password == null || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            return null;
        }
        Person person;
        String digest;
        Reader reader = checkout();
        try {
            reader.login.setString(1, email);
            try (ResultSet rs = reader.login.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                digest = rs.getString(5);
                person = new Person(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
        if (digest == null) {
            return null;
        }
        try {
            if (!BCrypt.verifyer().verify(password.toCharArray(), digest.toCharArray()).verified) {
                return null;
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        return person;
    }

    public void createSession(long userId, String token) {
        String now = now();
        writeLock.lock();
        try {
            ensureWriterUsable();
            insertSession.setLong(1, userId);
            insertSession.setString(2, token);
            insertSession.setString(3, "");
            insertSession.setString(4, "");
            insertSession.setString(5, now);
            insertSession.setString(6, now);
            insertSession.setString(7, now);
            insertSession.executeUpdate();
            writes.incrementAndGet();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            writeLock.unlock();
        }
    }

    public void deleteSession(String token) {
        if (token == null) {
            return;
        }
        writeLock.lock();
        try {
            ensureWriterUsable();
            deleteSession.setString(1, token);
            deleteSession.executeUpdate();
            writes.incrementAndGet();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Same write Express keeps in one transaction: message, rich text, search row,
     * unread flags for members who are not already unread, and the room timestamp.
     * Authorization and the author name are read inside the write transaction.
     */
    public PostResult post(String token, long roomId, String clientId, String body) {
        return post(token, roomId, clientId, body, null, null, null);
    }

    public PostResult post(String token, long roomId, String clientId, String body, String fileName, String fileType, byte[] fileBytes) {
        if (writerBroken) {
            throw new IllegalStateException("SQLite writer is unusable");
        }
        String now = now();
        writeLock.lock();
        try {
            ensureWriterUsable();
            Exception failure = null;
            try {
                writer.setAutoCommit(false);
                Runnable hook = beforePostAuthorizationForTest;
                beforePostAuthorizationForTest = null;
                if (hook != null) {
                    hook.run();
                }
                Person user = null;
                int status = 401;
                if (!("bench".equals(token) && !benchSession)) {
                    postAccess.setLong(1, roomId);
                    postAccess.setString(2, token);
                    try (ResultSet rs = postAccess.executeQuery()) {
                        if (rs.next()) {
                            user = new Person(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
                            status = rs.getInt(5) == 1 ? 200 : 404;
                        }
                    }
                    if (user == null) {
                        try (PreparedStatement botPost = writer.prepareStatement(
                                "SELECT u.id, u.name, u.role, u.status, " +
                                "EXISTS(SELECT 1 FROM memberships m WHERE m.user_id=u.id AND m.room_id=?) " +
                                "FROM users u WHERE u.bot_token=? AND u.role=2 AND u.status=0")) {
                            botPost.setLong(1, roomId);
                            botPost.setString(2, token);
                            try (ResultSet rs = botPost.executeQuery()) {
                                if (rs.next()) {
                                    user = new Person(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4));
                                    status = rs.getInt(5) == 1 ? 200 : 404;
                                }
                            }
                        }
                    }
                }
                if (status != 200) {
                    failure = new SQLException("post authorization rejected");
                    rollbackOrQuarantine(failure);
                    return new PostResult(null, status);
                }
                insertMessage.setString(1, clientId);
                insertMessage.setString(2, now);
                insertMessage.setLong(3, user.id());
                insertMessage.setLong(4, roomId);
                insertMessage.setString(5, now);
                insertMessage.executeUpdate();
                long id;
                try (ResultSet keys = insertMessage.getGeneratedKeys()) {
                    if (!keys.next()) {
                        throw new IllegalStateException("message insert did not return an id");
                    }
                    id = keys.getLong(1);
                }
                if (failAfterMessageInsertForTest) {
                    failAfterMessageInsertForTest = false;
                    throw new SQLException("forced failure after message insert");
                }
                insertRichText.setString(1, body);
                insertRichText.setString(2, now);
                insertRichText.setLong(3, id);
                insertRichText.setString(4, now);
                insertRichText.executeUpdate();
                insertSearch.setLong(1, id);
                insertSearch.setString(2, body);
                insertSearch.executeUpdate();
                if (fileBytes != null) {
                    insertAttachment.setLong(1, id);
                    insertAttachment.setString(2, fileName == null ? "file" : fileName);
                    insertAttachment.setString(3, fileType == null ? "application/octet-stream" : fileType);
                    insertAttachment.setBytes(4, fileBytes);
                    insertAttachment.executeUpdate();
                }
                markUnread.setString(1, now);
                markUnread.setString(2, now);
                markUnread.setLong(3, roomId);
                markUnread.setLong(4, user.id());
                markUnread.executeUpdate();
                touchRoom.setString(1, now);
                touchRoom.setLong(2, roomId);
                touchRoom.executeUpdate();
                writer.commit();
                writes.incrementAndGet();
                Long fileId = null;
                if (fileBytes != null) {
                    try (Statement st = writer.createStatement();
                         ResultSet ids = st.executeQuery("SELECT id FROM attachments WHERE message_id=" + id)) {
                        if (ids.next()) {
                            fileId = ids.getLong(1);
                        }
                    }
                }
                return new PostResult(new Msg(id, clientId, user.name(), body, fileId, fileName, fileType), 200);
            } catch (Exception e) {
                failure = e;
                rollbackOrQuarantine(e);
                if (e instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new IllegalStateException(e);
            } finally {
                if (!writerBroken) {
                    try {
                        writer.setAutoCommit(true);
                    } catch (SQLException restore) {
                        writerBroken = true;
                        if (failure != null) {
                            failure.addSuppressed(restore);
                        } else {
                            throw new IllegalStateException("SQLite writer could not leave the transaction", restore);
                        }
                    }
                }
            }
        } finally {
            writeLock.unlock();
        }
    }

    @Override
    public void close() {
        closed = true;
        checkpointer.interrupt();
        try {
            checkpointer.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (Reader reader : readers) {
            reader.close();
        }
        closeQuietly(postAccess, insertMessage, insertRichText, insertSearch, markUnread, touchRoom, insertSession, deleteSession, insertAttachment);
        closeQuietly(observerVersion);
        closeQuietly(writer, observer, checkpoint);
    }

    private Reader checkout() {
        try {
            return readers.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private List<Msg> readMessages(PreparedStatement statement) throws SQLException {
        return readMessages(statement, false);
    }

    private List<Msg> readMessages(PreparedStatement statement, boolean oldestFirst) throws SQLException {
        try (ResultSet rs = statement.executeQuery()) {
            List<Msg> rows = new ArrayList<>();
            while (rs.next()) {
                Long fileId = rs.getObject(5) == null ? null : rs.getLong(5);
                rows.add(new Msg(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4) == null ? "" : rs.getString(4),
                        fileId, rs.getString(6), rs.getString(7)));
            }
            if (!oldestFirst) {
                Collections.reverse(rows);
            }
            return rows;
        }
    }

    private void schemaAndSeed() throws SQLException {
        boolean missing;
        try (Statement st = writer.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE name='users'")) {
            missing = !rs.next();
        }
        if (missing) {
            try (Statement st = writer.createStatement()) {
                for (String sql : SCHEMA) {
                    st.execute(sql);
                }
            }
        }
        boolean seeded;
        try (Statement st = writer.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users")) {
            rs.next();
            seeded = rs.getInt(1) == 0;
        }
        if (seeded) {
            seed();
        }
        reconcileBenchSession();
        ensureSchema();
        if (seeded) {
            seedCampbot();
        }
    }

    /** Tables and columns an older file does not have. This does not grant access. */
    private void ensureSchema() throws SQLException {
        try (Statement st = writer.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS attachments (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, message_id integer NOT NULL UNIQUE, name varchar NOT NULL, content_type varchar NOT NULL, bytes blob NOT NULL)");
            try {
                st.execute("ALTER TABLE users ADD COLUMN bot_token varchar");
            } catch (SQLException ignored) {
                // The column is already there on a database this process created earlier.
            }
        }
    }

    /** Campbot belongs to a newly seeded demo. A later restart does not put that grant back. */
    private void seedCampbot() throws SQLException {
        String now = now();
        try (PreparedStatement botUser = writer.prepareStatement(
                "INSERT INTO users(name, email_address, password_digest, role, status, avatar_token, bot_token, created_at, updated_at) " +
                "SELECT 'Campbot','campbot@example.com','x',2,0,'campbot','camp-bot-token',?,? " +
                "WHERE NOT EXISTS (SELECT 1 FROM users WHERE email_address='campbot@example.com')")) {
            botUser.setString(1, now);
            botUser.setString(2, now);
            botUser.executeUpdate();
        }
        try (PreparedStatement member = writer.prepareStatement(
                "INSERT INTO memberships(room_id, user_id, involvement, connections, created_at, updated_at) " +
                "SELECT r.id, u.id, 'mentions', 0, ?, ? FROM rooms r, users u " +
                "WHERE u.email_address='campbot@example.com' AND NOT EXISTS (SELECT 1 FROM memberships m WHERE m.room_id=r.id AND m.user_id=u.id)")) {
            member.setString(1, now);
            member.setString(2, now);
            member.executeUpdate();
        }
    }

    public Access bot(String token, long roomId) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        Reader reader = checkout();
        try {
            reader.bot.setLong(1, roomId);
            reader.bot.setString(2, token);
            try (ResultSet rs = reader.bot.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new Access(new Person(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getInt(4)), rs.getInt(5) == 1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    public FileBlob attachment(String token, long id) {
        if (token == null || token.isEmpty() || ("bench".equals(token) && !benchSession)) {
            return null;
        }
        Reader reader = checkout();
        try {
            reader.file.setString(1, token);
            reader.file.setLong(2, id);
            try (ResultSet rs = reader.file.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                return new FileBlob(rs.getString(1), rs.getString(2), rs.getBytes(3));
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        } finally {
            readers.offer(reader);
        }
    }

    private void reconcileBenchSession() throws SQLException {
        if (benchSession) {
            String now = now();
            try (PreparedStatement session = writer.prepareStatement(
                    "INSERT INTO sessions(user_id, token, user_agent, ip_address, last_active_at, created_at, updated_at) " +
                    "SELECT 1,'bench','bench','127.0.0.1',?,?,? WHERE NOT EXISTS (SELECT 1 FROM sessions WHERE token='bench')")) {
                session.setString(1, now);
                session.setString(2, now);
                session.setString(3, now);
                session.executeUpdate();
            }
        } else {
            try (Statement st = writer.createStatement()) {
                st.executeUpdate("DELETE FROM sessions WHERE token='bench'");
            }
        }
    }

    private void seed() throws SQLException {
        String digest = BCrypt.withDefaults().hashToString(10, "password".toCharArray());
        String now = now();
        writer.setAutoCommit(false);
        try {
            try (PreparedStatement account = writer.prepareStatement(
                    "INSERT INTO accounts(name, join_code, singleton_guard, created_at, updated_at) VALUES ('Campfire','grails',0,?,?)")) {
                account.setString(1, now);
                account.setString(2, now);
                account.executeUpdate();
            }
            String[] names = {"David", "Jason", "Andrea", "Kevin", "Maya", "Chris", "Priya", "Luis", "Nora", "Owen", "Sam", "Riley"};
            try (PreparedStatement user = writer.prepareStatement(
                    "INSERT INTO users(name, email_address, password_digest, role, status, avatar_token, created_at, updated_at) VALUES (?,?,?,?,0,?,?,?)")) {
                for (int i = 0; i < names.length; i++) {
                    user.setString(1, names[i]);
                    user.setString(2, names[i].toLowerCase() + "@example.com");
                    user.setString(3, digest);
                    user.setInt(4, i == 0 ? 1 : 0);
                    user.setString(5, names[i].toLowerCase());
                    user.setString(6, now);
                    user.setString(7, now);
                    user.executeUpdate();
                }
            }
            String[] rooms = {"Watercooler", "HQ", "Design", "Support", "Random", "Social"};
            try (PreparedStatement room = writer.prepareStatement(
                    "INSERT INTO rooms(name, type, creator_id, created_at, updated_at) VALUES (?,'Rooms::Open',1,?,?)")) {
                for (String name : rooms) {
                    room.setString(1, name);
                    room.setString(2, now);
                    room.setString(3, now);
                    room.executeUpdate();
                }
            }
            try (PreparedStatement membership = writer.prepareStatement(
                    "INSERT INTO memberships(room_id, user_id, involvement, connections, created_at, updated_at) VALUES (?,?,'mentions',0,?,?)")) {
                for (int roomId = 1; roomId <= rooms.length; roomId++) {
                    for (int userId = 1; userId <= names.length; userId++) {
                        membership.setInt(1, roomId);
                        membership.setInt(2, userId);
                        membership.setString(3, now);
                        membership.setString(4, now);
                        membership.executeUpdate();
                    }
                }
            }
            try (PreparedStatement message = writer.prepareStatement(
                    "INSERT INTO messages(client_message_id, created_at, creator_id, room_id, updated_at) VALUES (?,?,?,?,?)");
                 PreparedStatement rich = writer.prepareStatement(
                         "INSERT INTO action_text_rich_texts(body, created_at, name, record_id, record_type, updated_at) VALUES (?,?,'body',?,'Message',?)");
                 PreparedStatement search = writer.prepareStatement(
                         "INSERT INTO message_search_index(rowid, body) VALUES (?,?)")) {
                LocalDateTime clock = LocalDateTime.of(2024, 1, 1, 0, 0);
                int[] counts = {WATERCOOLER_MESSAGES, 80, 40, 40, 40, 40};
                long id = 0;
                for (int roomId = 1; roomId <= counts.length; roomId++) {
                    for (int n = 0; n < counts[roomId - 1]; n++) {
                        id++;
                        String stamp = clock.plusSeconds(id).format(TIMESTAMP);
                        String body = roomId == 1 && n % 10 == 0
                                ? "coffee note " + id
                                : "hello from room " + roomId + " message " + id;
                        message.setString(1, "m" + id);
                        message.setString(2, stamp);
                        message.setLong(3, (n % names.length) + 1);
                        message.setLong(4, roomId);
                        message.setString(5, stamp);
                        message.executeUpdate();
                        rich.setString(1, body);
                        rich.setString(2, stamp);
                        rich.setLong(3, id);
                        rich.setString(4, stamp);
                        rich.executeUpdate();
                        search.setLong(1, id);
                        search.setString(2, body);
                        search.executeUpdate();
                    }
                }
            }
            if (failSeedForTest) {
                failSeedForTest = false;
                throw new SQLException("forced seed failure");
            }
            try (Statement st = writer.createStatement()) {
                st.execute("ANALYZE");
            }
            writer.commit();
        } catch (Exception e) {
            rollbackOrQuarantine(e);
            if (e instanceof SQLException sql) {
                throw sql;
            }
            throw new SQLException(e);
        } finally {
            if (!writerBroken) {
                writer.setAutoCommit(true);
            }
        }
    }

    private void abandonWriter() {
        try {
            if (!writer.isClosed() && !writer.getAutoCommit()) {
                try {
                    writer.rollback();
                } catch (SQLException ignored) {
                    // Closing a broken transaction must not turn into a commit.
                }
            }
        } catch (SQLException ignored) {
            // The connection is already unusable.
        }
        closeQuietly(writer);
    }

    private void checkpointLoop() {
        while (!closed) {
            try {
                Thread.sleep(1000);
                synchronized (checkpoint) {
                    try (Statement st = checkpoint.createStatement();
                         ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(PASSIVE)")) {
                        rs.next();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (SQLException ignored) {
                // A busy checkpoint retries on the next interval.
            }
        }
    }

    private void ensureWriterUsable() {
        if (writerBroken) {
            throw new IllegalStateException("SQLite writer is unusable");
        }
    }

    private void rollbackOrQuarantine(Exception failure) {
        try {
            if (failRollbackForTest) {
                failRollbackForTest = false;
                throw new SQLException("forced rollback failure");
            }
            writer.rollback();
        } catch (SQLException rollback) {
            writerBroken = true;
            failure.addSuppressed(rollback);
        }
    }

    private static Connection open(Path path, boolean readOnly) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
        pragma(connection, "PRAGMA busy_timeout=5000");
        pragma(connection, "PRAGMA journal_mode=WAL");
        pragma(connection, "PRAGMA synchronous=NORMAL");
        pragma(connection, "PRAGMA temp_store=MEMORY");
        pragma(connection, "PRAGMA cache_size=-4000");
        pragma(connection, "PRAGMA foreign_keys=ON");
        pragma(connection, "PRAGMA journal_size_limit=67108864");
        pragma(connection, "PRAGMA wal_autocheckpoint=16384");
        if (readOnly) {
            pragma(connection, "PRAGMA query_only=ON");
        }
        return connection;
    }

    private static void pragma(Connection connection, String sql) throws SQLException {
        try (Statement st = connection.createStatement()) {
            if (st.execute(sql)) {
                try (ResultSet rs = st.getResultSet()) {
                    rs.next();
                }
            }
        }
    }

    private static String now() {
        return LocalDateTime.now(ZoneOffset.UTC).format(TIMESTAMP);
    }

    private static void closeQuietly(AutoCloseable... closeables) {
        for (AutoCloseable closeable : closeables) {
            try {
                if (closeable != null) {
                    closeable.close();
                }
            } catch (Exception ignored) {
                // Shutdown is best-effort.
            }
        }
    }

    private static final class Reader implements AutoCloseable {
        final Connection connection;
        final PreparedStatement auth;
        final PreparedStatement access;
        final PreparedStatement person;
        final PreparedStatement member;
        final PreparedStatement roomName;
        final PreparedStatement latest;
        final PreparedStatement before;
        final PreparedStatement after;
        final PreparedStatement anchor;
        final PreparedStatement search;
        final PreparedStatement sidebar;
        final PreparedStatement firstRoom;
        final PreparedStatement avatar;
        final PreparedStatement login;
        final PreparedStatement bot;
        final PreparedStatement file;

        Reader(Connection connection) throws SQLException {
            this.connection = connection;
            auth = connection.prepareStatement(
                    "SELECT u.id, u.name, u.role, u.status FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.token=? AND u.status=0");
            access = connection.prepareStatement(
                    "SELECT u.id, u.name, u.role, u.status, " +
                    "EXISTS(SELECT 1 FROM memberships m WHERE m.user_id=u.id AND m.room_id=?) " +
                    "FROM sessions s JOIN users u ON u.id=s.user_id WHERE s.token=? AND u.status=0");
            person = connection.prepareStatement("SELECT id, name, role, status FROM users WHERE id=?");
            member = connection.prepareStatement(
                    "SELECT 1 FROM memberships WHERE user_id=? AND room_id=? LIMIT 1");
            roomName = connection.prepareStatement("SELECT name FROM rooms WHERE id=?");
            String messageSql =
                    "SELECT m.id, m.client_message_id, u.name, rt.body, a.id, a.name, a.content_type FROM messages m " +
                    "JOIN users u ON u.id=m.creator_id " +
                    "LEFT JOIN action_text_rich_texts rt ON rt.record_type='Message' AND rt.record_id=m.id AND rt.name='body' " +
                    "LEFT JOIN attachments a ON a.message_id=m.id ";
            latest = connection.prepareStatement(messageSql + "WHERE m.room_id=? ORDER BY m.created_at DESC, m.id DESC LIMIT ?");
            before = connection.prepareStatement(messageSql +
                    "WHERE m.room_id=? AND (m.created_at < ? OR (m.created_at = ? AND m.id < ?)) ORDER BY m.created_at DESC, m.id DESC LIMIT ?");
            after = connection.prepareStatement(
                    "SELECT m.id, m.client_message_id, u.name, rt.body, a.id, a.name, a.content_type FROM (" +
                    "SELECT id FROM messages WHERE room_id=? AND id>? ORDER BY id ASC LIMIT ?) picked " +
                    "JOIN messages m ON m.id=picked.id JOIN users u ON u.id=m.creator_id " +
                    "LEFT JOIN action_text_rich_texts rt ON rt.record_type='Message' AND rt.record_id=m.id AND rt.name='body' " +
                    "LEFT JOIN attachments a ON a.message_id=m.id ORDER BY m.id ASC");
            anchor = connection.prepareStatement("SELECT created_at FROM messages WHERE id=? AND room_id=?");
            search = connection.prepareStatement(
                    "SELECT m.id, m.client_message_id, u.name, idx.body, a.id, a.name, a.content_type FROM message_search_index idx " +
                    "JOIN messages m ON m.id=idx.rowid " +
                    "JOIN memberships mm ON mm.room_id=m.room_id AND mm.user_id=? " +
                    "JOIN users u ON u.id=m.creator_id " +
                    "LEFT JOIN attachments a ON a.message_id=m.id " +
                    "WHERE idx.body MATCH ? ORDER BY m.id DESC LIMIT ?");
            bot = connection.prepareStatement(
                    "SELECT u.id, u.name, u.role, u.status, " +
                    "EXISTS(SELECT 1 FROM memberships m WHERE m.user_id=u.id AND m.room_id=?) " +
                    "FROM users u WHERE u.bot_token=? AND u.role=2 AND u.status=0");
            file = connection.prepareStatement(
                    "SELECT a.name, a.content_type, a.bytes FROM attachments a " +
                    "JOIN messages m ON m.id=a.message_id " +
                    "JOIN sessions s ON s.token=? " +
                    "JOIN users u ON u.id=s.user_id AND u.status=0 " +
                    "JOIN memberships mm ON mm.room_id=m.room_id AND mm.user_id=u.id " +
                    "WHERE a.id=?");
            sidebar = connection.prepareStatement(
                    "SELECT r.id, r.name FROM rooms r JOIN memberships m ON m.room_id=r.id " +
                    "WHERE m.user_id=? AND r.type='Rooms::Open' AND IFNULL(m.involvement,'')<>'invisible' ORDER BY r.name COLLATE NOCASE");
            firstRoom = connection.prepareStatement(
                    "SELECT r.id FROM rooms r JOIN memberships m ON m.room_id=r.id " +
                    "WHERE m.user_id=? AND r.type='Rooms::Open' AND IFNULL(m.involvement,'')<>'invisible' ORDER BY r.id LIMIT 1");
            avatar = connection.prepareStatement("SELECT 1 FROM users WHERE avatar_token=? AND status=0");
            login = connection.prepareStatement(
                    "SELECT id, name, role, status, password_digest FROM users WHERE email_address=? AND status=0");
        }

        @Override
        public void close() {
            closeQuietly(auth, access, person, member, roomName, latest, before, after, anchor, search, bot, file, sidebar, firstRoom, avatar, login, connection);
        }
    }

    private static final String[] SCHEMA = {
            "CREATE TABLE accounts (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, name varchar NOT NULL, join_code varchar NOT NULL, singleton_guard integer DEFAULT 0 NOT NULL, custom_styles text, settings json, created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL)",
            "CREATE UNIQUE INDEX index_accounts_on_singleton_guard ON accounts(singleton_guard)",
            "CREATE TABLE users (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, name varchar NOT NULL, email_address varchar, password_digest varchar, role integer DEFAULT 0 NOT NULL, status integer DEFAULT 0 NOT NULL, avatar_token varchar, bio text, bot_token varchar, created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL)",
            "CREATE UNIQUE INDEX index_users_on_email_address ON users(email_address)",
            "CREATE UNIQUE INDEX index_users_on_avatar_token ON users(avatar_token)",
            "CREATE TABLE rooms (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, name varchar, type varchar NOT NULL, creator_id integer NOT NULL, created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL)",
            "CREATE TABLE memberships (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, room_id integer NOT NULL, user_id integer NOT NULL, involvement varchar DEFAULT 'mentions', connections integer DEFAULT 0 NOT NULL, unread_at datetime(6), connected_at datetime(6), created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL)",
            "CREATE UNIQUE INDEX index_memberships_on_room_id_and_user_id ON memberships(room_id, user_id)",
            "CREATE INDEX index_memberships_on_user_id ON memberships(user_id)",
            "CREATE TABLE messages (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, client_message_id varchar NOT NULL, room_id integer NOT NULL, creator_id integer NOT NULL, created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL)",
            "CREATE INDEX index_messages_on_room_id_and_created_at ON messages(room_id, created_at)",
            "CREATE TABLE action_text_rich_texts (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, record_type varchar NOT NULL, record_id integer NOT NULL, name varchar NOT NULL, body text, created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL)",
            "CREATE UNIQUE INDEX index_action_text_rich_texts_uniqueness ON action_text_rich_texts(record_type, record_id, name)",
            "CREATE TABLE sessions (id integer PRIMARY KEY AUTOINCREMENT NOT NULL, user_id integer NOT NULL, token varchar NOT NULL, user_agent varchar, ip_address varchar, last_active_at datetime(6) NOT NULL, created_at datetime(6) NOT NULL, updated_at datetime(6) NOT NULL)",
            "CREATE UNIQUE INDEX index_sessions_on_token ON sessions(token)",
            "CREATE VIRTUAL TABLE message_search_index USING fts5(body, tokenize='porter')"
    };
}
