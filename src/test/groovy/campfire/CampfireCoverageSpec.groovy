/*
 *  Licensed to the Apache Software Foundation (ASF) under one
 *  or more contributor license agreements.  See the NOTICE file
 *  distributed with this work for additional information
 *  regarding copyright ownership.  The ASF licenses this file
 *  to you under the Apache License, Version 2.0 (the
 *  "License"); you may not use this file except in compliance
 *  with the License.  You may obtain a copy of the License at
 *
 *    https://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing,
 *  software distributed under the License is distributed on an
 *  "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 *  KIND, either express or implied.  See the License for the
 *  specific language governing permissions and limitations
 *  under the License.
 */
package campfire

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import spock.lang.Specification

class CampfireCoverageSpec extends Specification {

    Database database
    CampfireEngine engine
    java.nio.file.Path databasePath

    def setup() {
        databasePath = Files.createTempDirectory('campfire-coverage').resolve('campfire.sqlite')
        database = Database.open(databasePath, 4, true)
        engine = new CampfireEngine(database, new ResponseCache(4))
    }

    def cleanup() {
        CampfireEngine.beforeAdmitForTest = null
        Database.beforePostAuthorizationForTest = null
        Database.failAfterMessageInsertForTest = false
        Database.failRollbackForTest = false
        Database.failSeedForTest = false
        database?.close()
    }

    void 'sign-in, logout, stats, and a rejected browser write all answer'() {
        expect:
        exchange('GET', '/session/new', null).status == 200
        exchange('GET', '/campfire/stats', null).contentAsString.contains('hits=')
        exchange('POST', '/session/logout', 'session_token=bench').getHeader('Location') == '/session/new'

        def forbidden = request('POST', '/rooms/1/messages', 'session_token=bench')
        forbidden.addHeader('Origin', 'http://evil.example')
        forbidden.setParameter('body', 'nope')
        def rejected = new MockHttpServletResponse()
        engine.handle(forbidden, rejected)
        rejected.status == 403

        def secure = request('POST', '/rooms/1/messages', 'session_token=bench')
        secure.setSecure(true)
        secure.removeHeader('Sec-Fetch-Site')
        def plain = new MockHttpServletResponse()
        engine.handle(secure, plain)
        plain.status == 403
    }

    void 'reads cover the miss, the empty page, and a conditional get'() {
        expect:
        exchange('GET', '/', null).getHeader('Location') == '/session/new'
        exchange('GET', '/rooms/99', 'session_token=bench').getHeader('Location') == '/'
        exchange('GET', '/rooms/1?before=nope', 'session_token=bench').status == 404
        exchange('GET', '/rooms/1?before=1', 'session_token=bench').contentAsString.contains('No older messages')
        exchange('GET', '/rooms/1/messages?before=nope', 'session_token=bench').status == 404
        exchange('GET', '/rooms/1/messages?before=1', 'session_token=bench').status == 204
        exchange('GET', '/rooms/abc', 'session_token=bench').status == 404
        exchange('GET', '/rooms/', 'session_token=bench').status == 404
        exchange('GET', '/searches', 'session_token=bench').status == 200
        exchange('GET', '/searches?x=1', 'session_token=bench').status == 200
        exchange('GET', '/users/nobody/avatar', null).status == 404
        exchange('GET', '/rooms/1/messages', 'session_token=bench').status == 200
        exchange('GET', '/rooms/1/messages', 'session_token=bench').status == 200
        exchange('GET', '/users/me/sidebar', 'session_token=bench').status == 200
        exchange('GET', '/users/me/sidebar', 'session_token=bench').status == 200
        exchange('GET', '/searches?q=coffee', 'session_token=bench').status == 200
        exchange('GET', '/searches?q=coffee', 'session_token=bench').status == 200
        exchange('GET', '/rooms/1/messages?before=999999', 'session_token=bench').status == 404
        exchange('GET', '/rooms/1?before=999999', 'session_token=bench').status == 404
        exchange('GET', '/users/me/sidebar', null).getHeader('Location') == '/session/new'
        exchange('GET', '/searches', null).getHeader('Location') == '/session/new'
        exchange('GET', '/rooms/1', 'nope').getHeader('Location') == '/session/new'
        exchange('HEAD', '/up', null).status == 200
        CampfireEngine.fts('') == ''
        CampfireEngine.fts(null) == ''

        def first = exchange('GET', '/rooms/1', 'session_token=bench')
        def again = request('GET', '/rooms/1', 'session_token=bench')
        again.addHeader('If-None-Match', first.getHeader('ETag'))
        def notModified = new MockHttpServletResponse()
        engine.handle(again, notModified)
        notModified.status == 304

        def oddEncoding = request('GET', '/rooms/1', 'session_token=bench')
        oddEncoding.removeHeader('Accept-Encoding')
        oddEncoding.addHeader('Accept-Encoding', 'gzip;q=no,, identity')
        def identity = new MockHttpServletResponse()
        engine.handle(oddEncoding, identity)
        identity.getHeader('Content-Encoding') == null

        def spaced = request('GET', '/rooms/1', null)
        spaced.removeHeader('Cookie')
        spaced.addHeader('Cookie', 'other;  session_token=bench')
        def spacedResponse = new MockHttpServletResponse()
        engine.handle(spaced, spacedResponse)
        spacedResponse.status == 200
    }

    void 'posts reject an empty body, a huge body, a stranger, and a normal form'() {
        expect:
        exchange('POST', '/rooms/2/messages', null).getHeader('Location') == '/session/new'
        exchange('POST', '/rooms/2/messages', 'session_token=bench', '').status == 422
        exchange('POST', '/rooms/2/messages', 'session_token=bench', 'x' * 20_001).status == 413

        def form = exchange('POST', '/rooms/2/messages', 'session_token=bench', 'a&b<c>d"e', false)
        form.status == 302
        form.getHeader('Location') == '/rooms/2'

        def shown = exchange('GET', '/rooms/2', 'session_token=bench')
        shown.contentAsString.contains('a&amp;b&lt;c&gt;d&quot;e')

        def stranger = java.sql.DriverManager.getConnection('jdbc:sqlite:' + databasePath)
        stranger.createStatement().executeUpdate("""
            INSERT INTO users(name, email_address, password_digest, role, status, created_at, updated_at)
            VALUES ('Stranger','stranger@example.com','x',0,0,'2024-01-01 00:00:00.000','2024-01-01 00:00:00.000')
        """)
        stranger.createStatement().executeUpdate("""
            INSERT INTO sessions(user_id, token, last_active_at, created_at, updated_at)
            VALUES ((SELECT id FROM users WHERE email_address='stranger@example.com'), 'stranger',
                    '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000')
        """)
        stranger.close()
        exchange('POST', '/rooms/2/messages', 'session_token=stranger', 'not a member').status == 404

        def badId = request('POST', '/rooms/2/messages', 'session_token=bench')
        badId.setParameter('body', 'generated id')
        badId.setParameter('message[client_message_id]', 'has a space')
        def generated = new MockHttpServletResponse()
        engine.handle(badId, generated)
        generated.status == 200
    }

    void 'a commit on every attempt asks the caller to retry'() {
        given:
        def bumps = new AtomicInteger()
        def hook
        hook = {
            CampfireEngine.beforeAdmitForTest = hook
            database.post('bench', 2, "bump-${bumps.incrementAndGet()}-${System.nanoTime()}", 'bump')
        } as Runnable
        CampfireEngine.beforeAdmitForTest = hook

        expect:
        exchange('GET', '/users/me/sidebar', 'session_token=bench').status == 503
        exchange('GET', '/searches?q=coffee', 'session_token=bench').status == 503
        bumps.get() >= 3
    }

    void 'the page cache drops an oversized entry and evicts when the budget is spent'() {
        given:
        def disabled = new ResponseCache(0)
        def epoch = new Epoch(1, 0)
        def page = new Page(new byte[8], new byte[8], 'text/html', 'W/"a"')

        when:
        disabled.get('room', epoch)
        disabled.put('room', epoch, page)
        def cache = new ResponseCache(1)
        cache.get('warm', epoch)
        cache.put('x' * 9000, epoch, page)
        cache.put('huge', epoch, new Page(new byte[cacheMax(cache) + 1], new byte[1], 'text/html', 'W/"b"'))
        cache.put('room', epoch, page)
        cache.put('room', epoch, page)
        cache.put('stale', new Epoch(2, 0), page)
        int count = 0
        while (count < 20) {
            cache.put("page-${count}", epoch, new Page(new byte[100_000], new byte[100_000], 'text/html', 'W/"c"'))
            count++
        }

        then:
        !disabled.enabled()
        disabled.stats().contains('misses=1')
        cache.get('missing', epoch) == null
        cache.get('room', epoch) != null
        cache.get('x' * 9000, epoch) == null
        cache.get('huge', epoch) == null
        def stats = cache.stats()
        def held = (stats =~ /bytes=(\d+)/)[0][1] as int
        def limit = (stats =~ /budget=(\d+)/)[0][1] as int
        held > 0
        held <= limit
        stats.contains('entries=')
    }

    void 'a room whose name was cleared sends the member home'() {
        given:
        def connection = java.sql.DriverManager.getConnection('jdbc:sqlite:' + databasePath)
        connection.createStatement().executeUpdate('UPDATE rooms SET name = NULL WHERE id = 6')
        connection.close()

        expect:
        exchange('GET', '/rooms/6', 'session_token=bench').getHeader('Location') == '/'
    }

    void 'two readers can share one freshly rendered page'() {
        when:
        def statuses = pair('/rooms/3')
        def fragments = ['/rooms/1/messages', '/users/me/sidebar', '/searches?q=coffee'].collect { pair(it) }

        then:
        statuses == [200, 200]
        fragments.every { it == [200, 200] }
    }

    private List<Integer> pair(String path) {
        def arrived = new CountDownLatch(2)
        def codes = Collections.synchronizedList([])
        def errors = Collections.synchronizedList([])
        def workers = (0..1).collect {
            Thread.start {
                try {
                    arrived.countDown()
                    arrived.await()
                    codes << exchange('GET', path, 'session_token=bench').status
                } catch (Throwable failure) {
                    errors << failure
                }
            }
        }
        workers.each { worker -> worker.join(5000) }
        assert workers.every { !it.alive }
        if (errors) {
            def failure = new AssertionError(errors.size() + ' concurrent reader(s) failed on ' + path)
            errors.each { failure.addSuppressed(it) }
            throw failure
        }
        assert codes.size() == 2
        codes
    }

    void 'closed readers and a missing login do not write'() {
        expect:
        database.authenticate('missing') == null
        database.authenticate(null) == null
        database.person(99999) == null
        database.roomName(99999) == null
        database.avatar('') == false
        database.avatar('missing') == false
        !database.member(1, 99999)
        database.login(null, null) == null
        database.login('missing@example.com', 'password') == null
        database.login('david@example.com', 'wrong-password') == null
        database.deleteSession(null) == null

        when:
        def quiet = Database.open(Files.createTempDirectory('campfire-two-arg').resolve('campfire.sqlite'), 2)
        def benchOff = !quiet.benchmarkSession()
        quiet.close()

        then:
        benchOff

        when:
        def closed = Database.open(Files.createTempDirectory('campfire-closed').resolve('campfire.sqlite'), 2, true)
        closed.close()
        def failures = 0
        def calls = [
                { closed.epoch() },
                { closed.authenticate('bench') },
                { closed.person(1) },
                { closed.access('bench', 1) },
                { closed.member(1, 1) },
                { closed.roomName(1) },
                { closed.latest(1, 1) },
                { closed.before(1, 1, 1) },
                { closed.search(1, 'coffee', 1) },
                { closed.avatar('jason') },
                { closed.firstRoom(1) },
                { closed.sidebar(1) },
                { closed.login('david@example.com', 'password') },
                { closed.createSession(1, 'again') },
                { closed.deleteSession('bench') },
                { closed.post('bench', 1, 'closed', 'no') },
                { closed.bot('camp-bot-token', 1) },
                { closed.attachment('bench', 1) },
                { closed.after(1, 1, 1) }
        ]
        calls.each {
            try {
                it()
            } catch (IllegalStateException ignored) {
                failures++
            }
        }

        then:
        failures == calls.size()
    }

    void 'the application wires the database, cache, engine, and filter'() {
        given:
        def file = Files.createTempDirectory('campfire-beans').resolve('campfire.sqlite')
        def application = new Application()

        when:
        def wired = application.campfireDatabase(file.toString(), 2, true)
        def cache = application.responseCache(1)
        def campfire = application.campfireEngine(wired, cache, application.roomEvents())
        def registration = application.campfireFilter(campfire)

        then:
        cache.enabled()
        campfire != null
        registration.filter instanceof CampfireFilter
        registration.order == Integer.MIN_VALUE
        registration.urlPatterns.contains('/*')

        cleanup:
        wired?.close()
    }

    void 'a reopened database keeps Campbot and a full event queue drops the oldest item'() {
        given:
        def path = Files.createTempDirectory('campfire-reopen').resolve('campfire.sqlite')
        def first = Database.open(path, 2, false)
        first.close()
        def second = Database.open(path, 2, false)
        def events = new RoomEvents()
        events.publish(1, 'nobody home')
        def dropped = events.subscribe(4)
        def rooms = RoomEvents.getDeclaredField('rooms')
        rooms.accessible = true
        rooms.get(events).remove(4L)
        events.unsubscribe(dropped)
        def queue = events.subscribe(3)
        33.times { events.publish(3, "m$it") }

        expect:
        second.bot('camp-bot-token', 1)?.member()
        second.bot(null, 1) == null
        second.attachment(null, 1) == null
        queue.poll(1, java.util.concurrent.TimeUnit.SECONDS) == RoomEvents.RESYNC

        cleanup:
        second?.close()
    }

    void 'a restarted database does not restore a revoked bot'() {
        given:
        def path = Files.createTempDirectory('campfire-revoke').resolve('campfire.sqlite')
        def first = Database.open(path, 2, false)
        def jdbc = java.sql.DriverManager.getConnection('jdbc:sqlite:' + path)
        jdbc.createStatement().executeUpdate("DELETE FROM memberships WHERE user_id=(SELECT id FROM users WHERE email_address='campbot@example.com')")
        jdbc.createStatement().executeUpdate("UPDATE users SET bot_token='rotated' WHERE email_address='campbot@example.com'")
        jdbc.close()
        first.close()

        when:
        def second = Database.open(path, 2, false)
        def rotated = second.bot('rotated', 1)

        then:
        second.bot('camp-bot-token', 1) == null
        rotated != null
        !rotated.member()

        cleanup:
        second?.close()
    }

    void 'an exhausted event budget asks the caller to retry'() {
        given:
        def field = CampfireEngine.getDeclaredField('streams')
        field.accessible = true
        def permits = field.get(engine) as java.util.concurrent.Semaphore
        permits.drainPermits()
        def http = request('GET', '/rooms/1/events', 'session_token=bench')
        http.asyncSupported = true

        when:
        def response = new MockHttpServletResponse()
        engine.handle(http, response)

        then:
        response.status == 503

        when:
        permits.release(1)
        def recovered = new MockHttpServletResponse()
        def retry = request('GET', '/rooms/1/events', 'session_token=bench')
        retry.asyncSupported = true
        engine.handle(retry, recovered)
        def opened = false
        for (int i = 0; i < 40 && !opened; i++) {
            opened = recovered.contentType?.startsWith('text/event-stream')
            if (!opened) {
                Thread.sleep(25)
            }
        }

        then:
        opened
        !recovered.contentAsString.contains('location.reload')

        cleanup:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        permits.release(32)
    }

    private MockHttpServletResponse exchange(String method, String path, String cookie, String body = 'hello', boolean turbo = true) {
        def http = request(method, path, cookie)
        if (method == 'POST') {
            http.setParameter('body', body)
            if (!turbo) {
                http.removeHeader('Accept')
            }
        }
        def response = new MockHttpServletResponse()
        assert engine.handle(http, response)
        response
    }

    private static MockHttpServletRequest request(String method, String path, String cookie) {
        def uri = path
        def query = null
        def question = path.indexOf('?')
        if (question >= 0) {
            uri = path.substring(0, question)
            query = path.substring(question + 1)
        }
        def http = new MockHttpServletRequest(method, uri)
        http.queryString = query
        http.addHeader('Host', 'localhost')
        http.addHeader('Sec-Fetch-Site', 'same-origin')
        if (cookie) {
            http.addHeader('Cookie', cookie)
        }
        if (method == 'POST') {
            http.addHeader('Accept', 'text/vnd.turbo-stream.html, text/html')
        }
        http
    }

    private static int cacheMax(ResponseCache cache) {
        def field = ResponseCache.getDeclaredField('maxEntry')
        field.accessible = true
        field.get(cache) as int
    }
}
