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

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.mock.web.MockPart
import spock.lang.Specification

class CampfireProductSpec extends Specification {

    void 'a bot post is delivered to an open room and an image can be fetched by a member'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-product').resolve('campfire.sqlite'), 2, true)
        def events = new RoomEvents()
        def engine = new CampfireEngine(database, new ResponseCache(1), events)
        def subscription = events.subscribe(2)

        when:
        def posted = new MockHttpServletResponse()
        def request = new MockHttpServletRequest('POST', '/rooms/2/messages')
        request.addHeader('Authorization', 'Bearer camp-bot-token')
        request.addHeader('Accept', 'text/vnd.turbo-stream.html')
        request.setParameter('body', 'bot says hello')
        engine.handle(request, posted)
        def live = subscription.poll(2, TimeUnit.SECONDS)
        def saved = database.post('bench', 2, 'pic-' + System.nanoTime(), 'a picture', 'dot.png', 'image/png', [1, 2, 3] as byte[])
        def page = new MockHttpServletResponse()
        def room = new MockHttpServletRequest('GET', '/rooms/2')
        room.addHeader('Cookie', 'session_token=bench')
        room.addHeader('Host', 'localhost')
        engine.handle(room, page)
        def file = new MockHttpServletResponse()
        def download = new MockHttpServletRequest('GET', '/attachments/' + saved.message().fileId())
        download.addHeader('Cookie', 'session_token=bench')
        download.addHeader('Host', 'localhost')
        engine.handle(download, file)

        then:
        posted.status == 200
        live.startsWith('<div class="message"')
        !live.contains('<template>')
        live.contains('bot says hello')
        page.contentAsString.contains('/attachments/' + saved.message().fileId())
        file.status == 200
        file.contentType.startsWith('image/png')
        file.getHeader('Content-Disposition').startsWith('inline')
        file.getHeader('Content-Disposition').contains('dot.png')
        file.contentAsByteArray == ([1, 2, 3] as byte[])

        def cookie = new MockHttpServletRequest('GET', '/rooms/2')
        cookie.addHeader('Cookie', 'session_token=camp-bot-token')
        cookie.addHeader('Host', 'localhost')
        def denied = new MockHttpServletResponse()
        engine.handle(cookie, denied)
        denied.status == 302

        def htmlFile = database.post('bench', 2, 'html-' + System.nanoTime(), 'page', 'bad.html', 'text/html', '<script>alert(1)</script>'.bytes)
        def html = new MockHttpServletResponse()
        def htmlRequest = new MockHttpServletRequest('GET', '/attachments/' + htmlFile.message().fileId())
        htmlRequest.addHeader('Cookie', 'session_token=bench')
        htmlRequest.addHeader('Host', 'localhost')
        engine.handle(htmlRequest, html)
        html.contentType.startsWith('application/octet-stream')
        html.getHeader('Content-Disposition').startsWith('attachment')
        html.getHeader('Content-Disposition').contains('bad.html')

        def svg = database.post('bench', 2, 'svg-' + System.nanoTime(), 'drawing', 'pic.svg', 'image/svg+xml', '<svg></svg>'.bytes)
        def svgPage = new MockHttpServletResponse()
        def svgRoom = new MockHttpServletRequest('GET', '/rooms/2')
        svgRoom.addHeader('Cookie', 'session_token=bench')
        svgRoom.addHeader('Host', 'localhost')
        engine.handle(svgRoom, svgPage)
        svgPage.contentAsString.contains('<a href="/attachments/' + svg.message().fileId() + '">')
        !svgPage.contentAsString.contains('src="/attachments/' + svg.message().fileId() + '"')
        def svgFile = new MockHttpServletResponse()
        def svgDownload = new MockHttpServletRequest('GET', '/attachments/' + svg.message().fileId())
        svgDownload.addHeader('Cookie', 'session_token=bench')
        svgDownload.addHeader('Host', 'localhost')
        engine.handle(svgDownload, svgFile)
        svgFile.status == 200
        svgFile.contentType.startsWith('application/octet-stream')
        svgFile.getHeader('Content-Disposition').startsWith('attachment')
        svgFile.getHeader('Content-Disposition').contains('pic.svg')
        svgFile.getHeader('Cache-Control') == 'private, no-store'
        svgFile.contentAsByteArray == '<svg></svg>'.bytes

        def head = new MockHttpServletResponse()
        def headRequest = new MockHttpServletRequest('HEAD', '/rooms/2/events')
        headRequest.addHeader('Cookie', 'session_token=bench')
        headRequest.addHeader('Host', 'localhost')
        engine.handle(headRequest, head)
        head.status == 200
        head.contentType.startsWith('text/event-stream')

        def stream = new MockHttpServletRequest('GET', '/rooms/2/events')
        stream.setAsyncSupported(true)
        stream.addHeader('Cookie', 'session_token=bench')
        stream.addHeader('Host', 'localhost')
        def streamResponse = new MockHttpServletResponse()
        engine.handle(stream, streamResponse)
        events.publish(2, '<div class="message" id="message_stream">from the stream</div>')
        def seen = false
        for (int i = 0; i < 40 && !seen; i++) {
            events.publish(2, '<div class="message" id="message_stream">from the stream</div>')
            Thread.sleep(50)
            seen = streamResponse.contentAsString.contains('from the stream')
        }
        seen
        stream.asyncContext?.complete()

        def blocked = new MockHttpServletResponse()
        def blockedRequest = new MockHttpServletRequest('GET', '/rooms/2/events')
        blockedRequest.addHeader('Cookie', 'session_token=bench')
        blockedRequest.addHeader('Host', 'localhost')
        engine.handle(blockedRequest, blocked)
        blocked.status == 503

        def boundary = 'TEST'
        def payload = ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\nhello file\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"note.txt\"\r\nContent-Type: text/plain\r\n\r\nbefore--TESTafter\r\n--" + boundary + "--\r\n").bytes
        def multipart = new MockHttpServletRequest('POST', '/rooms/2/messages')
        multipart.setContentType('multipart/form-data; boundary=' + boundary)
        multipart.setContent(payload)
        multipart.addHeader('Cookie', 'session_token=bench')
        multipart.addHeader('Host', 'localhost')
        multipart.addHeader('Sec-Fetch-Site', 'same-origin')
        multipart.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def multipartResponse = new MockHttpServletResponse()
        engine.handle(multipart, multipartResponse)
        multipartResponse.status == 200
        multipartResponse.contentAsString.contains('hello file')
        def storedFile = (multipartResponse.contentAsString =~ /\/attachments\/(\d+)/)
        storedFile.find()
        def storedDownload = new MockHttpServletResponse()
        def storedRequest = new MockHttpServletRequest('GET', '/attachments/' + storedFile.group(1))
        storedRequest.addHeader('Cookie', 'session_token=bench')
        storedRequest.addHeader('Host', 'localhost')
        engine.handle(storedRequest, storedDownload)
        storedDownload.contentAsString == 'before--TESTafter'

        def huge = new byte[2_100_000]
        def oversized = new MockHttpServletRequest('POST', '/rooms/2/messages')
        oversized.setContentType('multipart/form-data; boundary=HUGE')
        oversized.setContent(huge)
        oversized.addHeader('Cookie', 'session_token=bench')
        oversized.addHeader('Host', 'localhost')
        oversized.addHeader('Sec-Fetch-Site', 'same-origin')
        def oversizedResponse = new MockHttpServletResponse()
        engine.handle(oversized, oversizedResponse)
        oversizedResponse.status == 413

        def bodyPart = new MockPart('body', 'from parts'.bytes)
        def filePart = new MockPart('file', 'parts.txt', 'stored by parts'.bytes) {
            @Override
            String getContentType() {
                'text/plain'
            }
        }
        def parsed = new MockHttpServletRequest('POST', '/rooms/2/messages')
        parsed.setContentType('multipart/form-data; boundary=PARTS')
        parsed.addPart(bodyPart)
        parsed.addPart(filePart)
        parsed.addHeader('Cookie', 'session_token=bench')
        parsed.addHeader('Host', 'localhost')
        parsed.addHeader('Sec-Fetch-Site', 'same-origin')
        parsed.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def parsedResponse = new MockHttpServletResponse()
        engine.handle(parsed, parsedResponse)
        parsedResponse.status == 200
        parsedResponse.contentAsString.contains('from parts')

        cleanup:
        events.unsubscribe(subscription)
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    void 'uploads, downloads, and a dropped membership stay on the safe path'() {
        given:
        def path = Files.createTempDirectory('campfire-edges').resolve('campfire.sqlite')
        def database = Database.open(path, 2, true)
        def events = new RoomEvents()
        def engine = new CampfireEngine(database, new ResponseCache(1), events)

        when:
        def hostile = database.post('bench', 2, 'hostile-' + System.nanoTime(), 'named', 'a"\r\nb.png', 'image/png', [4] as byte[])
        def named = download(engine, '/attachments/' + hostile.message().fileId())
        def missingName = download(engine, '/attachments/nope')
        def missingFile = download(engine, '/attachments/999999')
        def head = download(engine, 'HEAD', '/attachments/' + hostile.message().fileId())
        def anonymous = new MockHttpServletRequest('GET', '/attachments/' + hostile.message().fileId())
        anonymous.addHeader('Host', 'localhost')
        def hidden = new MockHttpServletResponse()
        engine.handle(anonymous, hidden)
        def unbound = postMultipart(engine, 'multipart/form-data', 'no boundary'.bytes)
        def quotedBody = postMultipart(engine, 'multipart/form-data; boundary="QUOTE"', quoted('QUOTE', 'quoted body'))
        def lfBody = postMultipart(engine, 'multipart/form-data; boundary=LF', lfOnly())
        def skipped = postMultipart(engine, 'multipart/form-data; boundary=SKIP', skippedPart())
        def stored = postMultipart(engine, 'multipart/form-data; boundary=FILE', fileOnly())
        def blankName = postMultipart(engine, 'multipart/form-data; boundary=BLANK', blankFile())
        def bracket = new MockPart('message[body]', 'via bracket'.bytes)
        def unnamed = new MockPart('file', '   ', 'abc'.bytes) {
            @Override
            String getContentType() {
                null
            }
        }
        def parsed = new MockHttpServletRequest('POST', '/rooms/2/messages')
        parsed.contentType = 'multipart/form-data; boundary=PARTS'
        parsed.addPart(bracket)
        parsed.addPart(unnamed)
        parsed.addHeader('Cookie', 'session_token=bench')
        parsed.addHeader('Host', 'localhost')
        parsed.addHeader('Sec-Fetch-Site', 'same-origin')
        parsed.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def parsedResponse = new MockHttpServletResponse()
        engine.handle(parsed, parsedResponse)
        def hugePart = new MockPart('file', 'big.bin', new byte[2_100_000])
        def huge = new MockHttpServletRequest('POST', '/rooms/2/messages')
        huge.contentType = 'multipart/form-data; boundary=HUGE'
        huge.addPart(hugePart)
        huge.addHeader('Cookie', 'session_token=bench')
        huge.addHeader('Host', 'localhost')
        huge.addHeader('Sec-Fetch-Site', 'same-origin')
        def hugeResponse = new MockHttpServletResponse()
        engine.handle(huge, hugeResponse)
        def manual = new MockHttpServletRequest('POST', '/rooms/2/messages') {
            @Override
            java.util.Collection<jakarta.servlet.http.Part> getParts() {
                throw new jakarta.servlet.ServletException('unparsed')
            }
        }
        manual.contentType = 'multipart/form-data; boundary=MANUAL'
        manual.content = ("--MANUAL\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\nparsed anyway\r\n--MANUAL--\r\n").bytes
        manual.addHeader('Cookie', 'session_token=bench')
        manual.addHeader('Host', 'localhost')
        manual.addHeader('Sec-Fetch-Site', 'same-origin')
        manual.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def manualResponse = new MockHttpServletResponse()
        engine.handle(manual, manualResponse)
        def emptyRoom = java.sql.DriverManager.getConnection('jdbc:sqlite:' + path)
        emptyRoom.createStatement().executeUpdate("INSERT INTO rooms(name, type, creator_id, created_at, updated_at) VALUES ('Empty','Rooms::Open',1,'2024-01-01 00:00:00.000','2024-01-01 00:00:00.000')")
        emptyRoom.createStatement().executeUpdate("INSERT INTO memberships(room_id, user_id, involvement, connections, created_at, updated_at) SELECT id, 1, 'mentions', 0, '2024-01-01 00:00:00.000', '2024-01-01 00:00:00.000' FROM rooms WHERE name='Empty'")
        def emptyId = emptyRoom.createStatement().executeQuery("SELECT id FROM rooms WHERE name='Empty'")
        emptyId.next()
        def emptyRoomId = emptyId.getLong(1)
        emptyId.close()
        emptyRoom.close()
        def empty = new MockHttpServletResponse()
        def emptyRequest = new MockHttpServletRequest('GET', '/rooms/' + emptyRoomId)
        emptyRequest.addHeader('Cookie', 'session_token=bench')
        emptyRequest.addHeader('Host', 'localhost')
        engine.handle(emptyRequest, empty)
        def stranger = new MockHttpServletRequest('POST', '/rooms/2/messages')
        stranger.addHeader('Authorization', 'Bearer ')
        stranger.addHeader('Host', 'localhost')
        stranger.setParameter('body', 'no token')
        def strangerResponse = new MockHttpServletResponse()
        engine.handle(stranger, strangerResponse)
        def kicked = java.sql.DriverManager.getConnection('jdbc:sqlite:' + path)
        kicked.createStatement().executeUpdate("DELETE FROM memberships WHERE room_id=2 AND user_id=(SELECT id FROM users WHERE bot_token='camp-bot-token')")
        kicked.close()
        def bot = new MockHttpServletRequest('POST', '/rooms/2/messages')
        bot.addHeader('Authorization', 'Bearer camp-bot-token')
        bot.addHeader('Host', 'localhost')
        bot.setParameter('body', 'still here')
        def botResponse = new MockHttpServletResponse()
        engine.handle(bot, botResponse)
        def defaults = database.post('bench', 2, 'defaults-' + System.nanoTime(), 'bytes only', null, null, [7] as byte[])
        def fetched = database.attachment('bench', defaults.message().fileId())

        then:
        named.status == 200
        named.getHeader('Content-Disposition') == 'inline; filename="ab.png"; filename*=UTF-8\'\'ab.png'
        missingName.status == 404
        missingFile.status == 404
        head.status == 200
        head.contentAsByteArray.length == 0
        hidden.status == 404
        unbound.status == 400
        quotedBody.status == 200
        quotedBody.contentAsString.contains('quoted body')
        lfBody.contentAsString.contains('lf body')
        skipped.contentAsString.contains('kept')
        stored.status == 200
        stored.contentAsString.contains('notes.txt')
        blankName.status == 200
        blankName.contentAsString.contains('>file</a>')
        parsedResponse.status == 200
        parsedResponse.contentAsString.contains('via bracket')
        hugeResponse.status == 413
        manualResponse.status == 200
        manualResponse.contentAsString.contains('parsed anyway')
        empty.contentAsString.contains('No messages yet')
        empty.contentAsString.contains('EventSource')
        empty.contentAsString.contains('setTimeout(open,delay)')
        !empty.contentAsString.contains('location.reload')
        strangerResponse.status == 302
        botResponse.status == 404
        fetched.name() == 'file'
        fetched.contentType() == 'application/octet-stream'

        cleanup:
        database?.close()
    }

    private static MockHttpServletResponse download(CampfireEngine engine, String path) {
        download(engine, 'GET', path)
    }

    private static MockHttpServletResponse download(CampfireEngine engine, String method, String path) {
        def request = new MockHttpServletRequest(method, path)
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Host', 'localhost')
        def response = new MockHttpServletResponse()
        engine.handle(request, response)
        response
    }

    private static MockHttpServletResponse postMultipart(CampfireEngine engine, String contentType, byte[] body) {
        def request = new MockHttpServletRequest('POST', '/rooms/2/messages')
        request.contentType = contentType
        request.content = body
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Host', 'localhost')
        request.addHeader('Sec-Fetch-Site', 'same-origin')
        request.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def response = new MockHttpServletResponse()
        engine.handle(request, response)
        response
    }

    private static byte[] quoted(String boundary, String body) {
        ("--" + boundary + "\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\n" + body + "\r\n--" + boundary + "--\r\n").bytes
    }

    private static byte[] lfOnly() {
        "--LF\nContent-Disposition: form-data; name=\"message[body]\"\n\nlf body\n--LF--\n".bytes
    }

    private static byte[] skippedPart() {
        ("--SKIP\r\nnot a header\r\n--SKIP\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\nkept\r\n--SKIP--\r\n").bytes
    }

    private static byte[] fileOnly() {
        ("--FILE\r\nContent-Disposition: form-data; name=\"file\"; filename=\"notes.txt\"\r\nContent-Type: text/plain\r\nX-Extra: 1\r\n\r\nfile-body\r\n--FILE--\r\n").bytes
    }

    private static byte[] blankFile() {
        ("--BLANK\r\nContent-Disposition: form-data; name=\"file\"; filename=\"\"\r\n\r\nabc\r\n--BLANK--\r\n").bytes
    }

    void 'an lf upload keeps a blank line inside the file'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-lf-file').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def payload = 'prefix\r\n\r\nsuffix'.bytes
        def body = new ByteArrayOutputStream()
        body.write('--LF\nContent-Disposition: form-data; name="file"; filename="a.bin"\nContent-Type: application/octet-stream\n\n'.bytes)
        body.write(payload)
        body.write('\n--LF--\n'.bytes)

        when:
        def saved = postMultipart(engine, 'multipart/form-data; boundary=LF', body.toByteArray())
        def ids = (saved.contentAsString =~ /\/attachments\/(\d+)/)
        assert ids.find()
        def fetched = download(engine, '/attachments/' + ids.group(1))

        then:
        saved.status == 200
        fetched.contentAsByteArray == payload

        cleanup:
        database?.close()
    }

    void 'a container size limit, a unicode name, and an empty file stay intact'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-file-edges').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def limited = new MockHttpServletRequest('POST', '/rooms/2/messages') {
            @Override
            java.util.Collection<jakarta.servlet.http.Part> getParts() {
                throw new IllegalStateException('The field file exceeds its maximum permitted size of 1048576 bytes.')
            }
        }
        limited.contentType = 'multipart/form-data; boundary=PART'
        limited.addHeader('Cookie', 'session_token=bench')
        limited.addHeader('Host', 'localhost')
        limited.addHeader('Sec-Fetch-Site', 'same-origin')
        def named = database.post('bench', 2, 'uni-' + System.nanoTime(), 'named', '文件.txt', 'text/plain', 'hi'.bytes)
        def emptyBody = '--PART\r\nContent-Disposition: form-data; name="file"; filename="empty.txt"\r\nContent-Type: text/plain\r\n\r\n\r\n--PART--\r\n'.bytes

        when:
        def limitedResponse = new MockHttpServletResponse()
        engine.handle(limited, limitedResponse)
        def header = download(engine, '/attachments/' + named.message().fileId()).getHeader('Content-Disposition')
        def savedEmpty = postMultipart(engine, 'multipart/form-data; boundary=PART', emptyBody)
        def ids = (savedEmpty.contentAsString =~ /\/attachments\/(\d+)/)
        assert ids.find()
        def fetched = download(engine, '/attachments/' + ids.group(1))

        then:
        limitedResponse.status == 413
        header.contains('filename="__.txt"')
        header.contains('filename*=UTF-8\'\'%E6%96%87%E4%BB%B6.txt')
        header.startsWith('attachment')
        savedEmpty.status == 200
        fetched.contentAsByteArray.length == 0

        cleanup:
        database?.close()
    }

    void 'a disguised image, a cut-off upload, and a late message stay safe'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-safe').resolve('campfire.sqlite'), 2, true)
        def events = new RoomEvents()
        def engine = new CampfireEngine(database, new ResponseCache(1), events)

        when:
        def disguised = database.post('bench', 2, 'mask-' + System.nanoTime(), 'script', 'x.png', 'image/png, text/html', '<script>alert(1)</script>'.bytes)
        def page = new MockHttpServletResponse()
        def room = new MockHttpServletRequest('GET', '/rooms/2')
        room.addHeader('Cookie', 'session_token=bench')
        room.addHeader('Host', 'localhost')
        engine.handle(room, page)
        def ids = (page.contentAsString =~ /data-message-id="(\d+)"/)
        long lastId = 0
        while (ids.find()) {
            lastId = ids.group(1) as long
        }
        def download = new MockHttpServletResponse()
        def file = new MockHttpServletRequest('GET', '/attachments/' + disguised.message().fileId())
        file.addHeader('Cookie', 'session_token=bench')
        file.addHeader('Host', 'localhost')
        engine.handle(file, download)
        def marker = 'unique-partial-' + System.nanoTime()
        def cutOff = ("--PART\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\n" + marker + "\r\n--PART\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\nContent-Type: text/plain\r\n\r\ncut off").bytes
        def rejected = postMultipart(engine, 'multipart/form-data; boundary=PART', cutOff)
        def afterReject = new MockHttpServletResponse()
        engine.handle(room, afterReject)
        def late = 'arrived-late-' + System.nanoTime()
        database.post('bench', 2, late, late)
        def stream = new MockHttpServletRequest('GET', '/rooms/2/events')
        stream.queryString = 'after=' + lastId
        stream.asyncSupported = true
        stream.addHeader('Cookie', 'session_token=bench')
        stream.addHeader('Host', 'localhost')
        def live = new MockHttpServletResponse()
        engine.handle(stream, live)
        def replayed = waitFor(40) { live.contentAsString.contains(late) }

        then:
        page.contentAsString.contains('<a href="/attachments/' + disguised.message().fileId() + '">')
        !page.contentAsString.contains('src="/attachments/' + disguised.message().fileId() + '"')
        page.contentAsString.contains('last=' + lastId)
        page.contentAsString.contains("/events?after='+last")
        page.contentAsString.contains('ev.lastEventId')
        !olderPage(engine, disguised.message().id()).contains('/events?after')
        download.contentType.startsWith('application/octet-stream')
        download.getHeader('Content-Disposition').startsWith('attachment')
        rejected.status == 400
        !afterReject.contentAsString.contains(marker)
        replayed
        !live.contentAsString.contains(marker)

        cleanup:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    void 'a boundary prefix is kept and a false closing line is rejected'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-boundary').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def bytes = 'prefix\r\n--PART-extra\r\nsuffix'.bytes
        def body = new ByteArrayOutputStream()
        body.write('--PART\r\nContent-Disposition: form-data; name="file"; filename="a.bin"\r\nContent-Type: application/octet-stream\r\n\r\n'.bytes)
        body.write(bytes)
        body.write('\r\n--PART--\r\n'.bytes)
        def marker = 'false-close-' + System.nanoTime()
        def fake = ("--PART\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\n" + marker + "\r\n--PART--not-a-delimiter").bytes

        when:
        def saved = postMultipart(engine, 'multipart/form-data; boundary=PART', body.toByteArray())
        def rejected = postMultipart(engine, 'multipart/form-data; boundary=PART', fake)
        def before = database.latest(2, 200).size()
        def cutOff = ("--PART\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\ncut-off-close\r\n--PART--\r").bytes
        def falseClose = ("--PART\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.bin\"\r\nContent-Type: application/octet-stream\r\n\r\nprefix\r\n--PART--\r").bytes
        def rejectedCut = postMultipart(engine, 'multipart/form-data; boundary=PART', cutOff)
        def rejectedFalse = postMultipart(engine, 'multipart/form-data; boundary=PART', falseClose)
        def kept = ('prefix\r\n--PART--\rBROKEN\r\n--PART\rNOT-A-LINE').bytes
        def embedded = new ByteArrayOutputStream()
        embedded.write('--PART\r\nContent-Disposition: form-data; name="file"; filename="a.bin"\r\nContent-Type: application/octet-stream\r\n\r\n'.bytes)
        embedded.write(kept)
        embedded.write('\r\n--PART-- \r\n'.bytes)
        def savedEmbedded = postMultipart(engine, 'multipart/form-data; boundary=PART', embedded.toByteArray())
        def eof = ("--PART\r\nContent-Disposition: form-data; name=\"body\"\r\n\r\neof-close-" + System.nanoTime() + "\r\n--PART--").bytes
        def savedEof = postMultipart(engine, 'multipart/form-data; boundary=PART', eof)
        def page = new MockHttpServletResponse()
        def room = new MockHttpServletRequest('GET', '/rooms/2')
        room.addHeader('Cookie', 'session_token=bench')
        room.addHeader('Host', 'localhost')
        engine.handle(room, page)
        def ids = (page.contentAsString =~ /href="\/attachments\/(\d+)"/)
        assert ids.find()
        def savedFile = download(engine, '/attachments/' + ids.group(1))
        def embeddedIds = (savedEmbedded.contentAsString =~ /\/attachments\/(\d+)/)
        assert embeddedIds.find()
        def embeddedFile = download(engine, '/attachments/' + embeddedIds.group(1))

        then:
        saved.status == 200
        savedFile.contentAsByteArray == bytes
        rejected.status == 400
        !page.contentAsString.contains(marker)
        rejectedCut.status == 400
        rejectedFalse.status == 400
        database.latest(2, 200).size() == before + 2
        savedEmbedded.status == 200
        embeddedFile.contentAsByteArray == kept
        savedEof.status == 200
        savedEof.contentAsString.contains('eof-close-')

        cleanup:
        database?.close()
    }

    void 'two posts reach an open room in commit order'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-order').resolve('campfire.sqlite'), 2, true)
        def events = new RoomEvents()
        def engine = new CampfireEngine(database, new ResponseCache(1), events)
        def subscription = events.subscribe(2)
        def started = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        CampfireEngine.beforePublishForTest = {
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
        }
        def firstBody = 'first-order-' + System.nanoTime()
        def secondBody = 'second-order-' + System.nanoTime()

        when:
        def first = Thread.start { postForm(engine, firstBody) }
        def startedInTime = started.await(2, TimeUnit.SECONDS)
        def second = Thread.start { postForm(engine, secondBody) }
        Thread.sleep(150)
        release.countDown()
        first.join(2000)
        second.join(2000)
        def earlier = subscription.poll(2, TimeUnit.SECONDS)
        def later = subscription.poll(2, TimeUnit.SECONDS)

        then:
        startedInTime
        earlier?.contains(firstBody)
        later?.contains(secondBody)

        cleanup:
        CampfireEngine.beforePublishForTest = null
        release.countDown()
        database?.close()
    }

    private static MockHttpServletResponse postForm(CampfireEngine engine, String body) {
        def request = new MockHttpServletRequest('POST', '/rooms/2/messages')
        request.setParameter('body', body)
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Host', 'localhost')
        request.addHeader('Sec-Fetch-Site', 'same-origin')
        request.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def response = new MockHttpServletResponse()
        engine.handle(request, response)
        response
    }

    void 'a carriage return stays in the live event'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-cr').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def stream = new MockHttpServletRequest('GET', '/rooms/2/events')
        stream.asyncSupported = true
        stream.addHeader('Cookie', 'session_token=bench')
        stream.addHeader('Host', 'localhost')
        def live = new MockHttpServletResponse()
        def marker = 'second-' + System.nanoTime()

        when:
        engine.handle(stream, live)
        postForm(engine, 'first\r' + marker)
        def framed = waitFor(40) {
            def text = live.contentAsString
            text.contains('data: ' + marker) && !text.split('\n').any { line ->
                line.contains(marker) && !line.startsWith('data:') && !line.startsWith(':')
            }
        }

        then:
        framed

        cleanup:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    void 'a long gap replays every missed message from the oldest'() {
        given:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        def database = Database.open(Files.createTempDirectory('campfire-gap').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def first = database.post('bench', 2, 'gap-start-' + System.nanoTime(), 'start')
        def bodies = (1..41).collect { "gap-${it}-" + System.nanoTime() }
        def ids = bodies.collect { database.post('bench', 2, it, it).message().id() }

        when:
        def rows = database.after(2, first.message().id(), 40)
        def rest = database.after(2, rows.last().id(), 40)
        def stream = liveRequest(first.message().id(), null)
        def live = new MockHttpServletResponse()
        engine.handle(stream, live)
        def complete = waitFor(80) { bodies.every { live.contentAsString.contains(it) } }
        def resumed = liveRequest(first.message().id(), String.valueOf(ids[19]))
        def tail = new MockHttpServletResponse()
        engine.handle(resumed, tail)
        def tailReady = waitFor(80) {
            tail.contentAsString.contains(bodies[20]) && tail.contentAsString.contains(bodies[40])
        }

        then:
        rows*.id() == ids.take(40)
        rest*.id() == [ids[40]]
        complete
        live.contentAsString.indexOf(bodies[0]) < live.contentAsString.indexOf(bodies[40])
        live.contentAsString.contains('id: ' + ids[0])
        tailReady
        !tail.contentAsString.contains(bodies[0])
        !tail.contentAsString.contains(bodies[19])

        cleanup:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    void 'a revoked member stops the next replay page'() {
        given:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        def database = Database.open(Files.createTempDirectory('campfire-revoke').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def first = database.post('bench', 2, 'revoke-start-' + System.nanoTime(), 'start')
        def bodies = (1..41).collect { "revoke-${it}-" + System.nanoTime() }
        bodies.each { database.post('bench', 2, it, it) }
        int[] batches = [0]
        CampfireEngine.beforeReplayBatchForTest = {
            batches[0]++
            if (batches[0] == 2) {
                database.deleteSession('bench')
            }
        }

        when:
        def live = new MockHttpServletResponse()
        engine.handle(liveRequest(first.message().id(), null), live)
        def stopped = waitFor(40) {
            def worker = Thread.allStackTraces.keySet().find { it.name == 'campfire-events' && it.alive }
            live.contentAsString.contains(bodies[0]) && live.contentAsString.contains(bodies[39]) && !live.contentAsString.contains(bodies[40]) && worker == null
        }

        then:
        stopped
        batches[0] >= 2

        cleanup:
        CampfireEngine.beforeReplayBatchForTest = null
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    void 'two posts can share a client id and both stay visible'() {
        given:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        def database = Database.open(Files.createTempDirectory('campfire-client-id').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def anchor = database.post('bench', 2, 'anchor-' + System.nanoTime(), 'anchor')
        def clientId = 'sameclient' + System.nanoTime()
        def firstBody = 'first-shared-' + System.nanoTime()
        def secondBody = 'second-shared-' + System.nanoTime()

        when:
        def first = postWithClientId(engine, clientId, firstBody)
        def second = postWithClientId(engine, clientId, secondBody)
        def live = new MockHttpServletResponse()
        engine.handle(liveRequest(anchor.message().id(), null), live)
        def both = waitFor(40) {
            live.contentAsString.contains(firstBody) && live.contentAsString.contains(secondBody)
        }
        def page = new MockHttpServletResponse()
        def room = new MockHttpServletRequest('GET', '/rooms/2')
        room.addHeader('Cookie', 'session_token=bench')
        room.addHeader('Host', 'localhost')
        engine.handle(room, page)
        def script = page.contentAsString

        then:
        first.status == 200
        second.status == 200
        both
        live.contentAsString.count("id=\"message_${clientId}\"") == 2
        script.contains('data-message-id')
        script.contains("t.querySelector('[data-message-id=\"'+id+'\"]')")
        !script.contains('getElementById(n.id)')
        script.contains("querySelector('#alerts')")

        cleanup:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    void 'every client id field combination is kept'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-multipart-id').resolve('campfire.sqlite'), 2, true)
        def engine = new CampfireEngine(database, new ResponseCache(1), new RoomEvents())
        def n = System.nanoTime()

        expect:
        kept(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'client_message_id', "plain${n}", 'body', "plain-body-${n}")), "plain${n}")
        kept(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'message[client_message_id]', "bracket${n}", 'body', "bracket-body-${n}")), "bracket${n}")
        kept(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'client_message_id', "firstplain${n}", 'message[client_message_id]', "secondbracket${n}", 'body', "both-plain-first-${n}")), "firstplain${n}")
        kept(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'message[client_message_id]', "firstbracket${n}", 'client_message_id', "secondplain${n}", 'body', "both-bracket-first-${n}")), "firstbracket${n}")
        kept(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'client_message_id', '', 'message[client_message_id]', "afterblank${n}", 'body', "blank-plain-${n}")), "afterblank${n}")
        kept(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'message[client_message_id]', '', 'client_message_id', "afterblankplain${n}", 'body', "blank-bracket-${n}")), "afterblankplain${n}")
        kept(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'client_message_id', '   ', 'message[client_message_id]', "afterspace${n}", 'body', "space-plain-${n}")), "afterspace${n}")
        generatedId(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'client_message_id', '', 'message[client_message_id]', '', 'body', "both-blank-${n}")))
        generatedId(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'body', "neither-${n}")))
        generatedId(postMultipart(engine, 'multipart/form-data; boundary=PART', rawClientId(
                'client_message_id', 'bad id', 'body', "invalid-${n}")))

        kept(postParts(engine, [part('client_message_id', "partplain${n}"), part('message[client_message_id]', "partbracket${n}"), part('body', "part-plain-first-${n}")]), "partplain${n}")
        kept(postParts(engine, [part('message[client_message_id]', "partfirst${n}"), part('client_message_id', "partsecond${n}"), part('body', "part-bracket-first-${n}")]), "partfirst${n}")
        kept(postParts(engine, [part('client_message_id', ' '), part('message[client_message_id]', "partafter${n}"), part('body', "part-blank-${n}")]), "partafter${n}")
        kept(postParts(engine, [part('message[client_message_id]', "partonly${n}"), part('body', "part-only-bracket-${n}")]), "partonly${n}")
        kept(postParts(engine, [part('client_message_id', "partonlyplain${n}"), part('body', "part-only-plain-${n}")]), "partonlyplain${n}")
        generatedId(postParts(engine, [part('body', "part-neither-${n}")]))

        kept(postFields(engine, "form-plain-${n}", ['client_message_id': "formplain${n}"]), "formplain${n}")
        kept(postFields(engine, "form-bracket-${n}", ['message[client_message_id]': "formbracket${n}"]), "formbracket${n}")
        kept(postFields(engine, "form-both-${n}", ['message[client_message_id]': "formpreferred${n}", 'client_message_id': "formfallback${n}"]), "formpreferred${n}")
        kept(postFields(engine, "form-empty-preferred-${n}", ['message[client_message_id]': '', 'client_message_id': "formempty${n}"]), "formempty${n}")
        generatedId(postFields(engine, "form-both-empty-${n}", ['message[client_message_id]': '', 'client_message_id': '']))
        generatedId(postFields(engine, "form-space-preferred-${n}", ['message[client_message_id]': ' ', 'client_message_id': "formspace${n}"]))
        generatedId(postFields(engine, "form-neither-${n}", [:]))

        cleanup:
        database?.close()
    }

    private static void kept(MockHttpServletResponse posted, String clientId) {
        assert posted.status == 200
        assert posted.contentAsString.contains('id="message_' + clientId + '"')
    }

    private static void generatedId(MockHttpServletResponse posted) {
        assert posted.status == 200
        def matcher = posted.contentAsString =~ /id="message_([^"]+)"/
        assert matcher.find()
        assert matcher.group(1) ==~ /c[A-Za-z0-9_-]+/
    }

    private static byte[] rawClientId(String... nameThenValue) {
        def out = new StringBuilder()
        for (int i = 0; i < nameThenValue.length; i += 2) {
            out.append('--PART\r\nContent-Disposition: form-data; name="')
            out.append(nameThenValue[i])
            out.append('"\r\n\r\n')
            out.append(nameThenValue[i + 1])
            out.append('\r\n')
        }
        out.append('--PART--\r\n')
        out.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)
    }

    private static MockPart part(String name, String value) {
        new MockPart(name, value.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    }

    private static MockHttpServletResponse postParts(CampfireEngine engine, List<MockPart> parts) {
        def request = new MockHttpServletRequest('POST', '/rooms/2/messages')
        request.contentType = 'multipart/form-data; boundary=PARTS'
        parts.each { request.addPart(it) }
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Host', 'localhost')
        request.addHeader('Sec-Fetch-Site', 'same-origin')
        request.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def response = new MockHttpServletResponse()
        engine.handle(request, response)
        response
    }

    private static MockHttpServletResponse postFields(CampfireEngine engine, String body, Map<String, String> fields) {
        def request = new MockHttpServletRequest('POST', '/rooms/2/messages')
        request.setParameter('body', body)
        fields.each { name, value -> request.setParameter(name, value) }
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Host', 'localhost')
        request.addHeader('Sec-Fetch-Site', 'same-origin')
        request.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def response = new MockHttpServletResponse()
        engine.handle(request, response)
        response
    }

    private static MockHttpServletResponse postWithClientId(CampfireEngine engine, String clientId, String body) {
        def request = new MockHttpServletRequest('POST', '/rooms/2/messages')
        request.setParameter('body', body)
        request.setParameter('client_message_id', clientId)
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Host', 'localhost')
        request.addHeader('Sec-Fetch-Site', 'same-origin')
        request.addHeader('Accept', 'text/vnd.turbo-stream.html')
        def response = new MockHttpServletResponse()
        engine.handle(request, response)
        response
    }

    void 'a full live queue reconnects and still delivers every missed message'() {
        given:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        def database = Database.open(Files.createTempDirectory('campfire-overflow').resolve('campfire.sqlite'), 2, true)
        def events = new RoomEvents()
        def engine = new CampfireEngine(database, new ResponseCache(1), events)
        def first = database.post('bench', 2, 'overflow-start-' + System.nanoTime(), 'start')
        def bodies = (1..41).collect { "overflow-${it}-" + System.nanoTime() }
        def started = new CountDownLatch(1)
        def release = new CountDownLatch(1)
        CampfireEngine.beforeLivePollForTest = {
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
        }

        when:
        def live = new MockHttpServletResponse()
        engine.handle(liveRequest(first.message().id(), null), live)
        def held = started.await(2, TimeUnit.SECONDS)
        bodies.each { database.post('bench', 2, it, it) }
        41.times { events.publish(2, '<div class="message" id="message_dropped">dropped</div>') }
        release.countDown()
        def closed = waitFor(40) {
            Thread.allStackTraces.keySet().find { it.name == 'campfire-events' && it.alive } == null
        }
        def recovered = new MockHttpServletResponse()
        engine.handle(liveRequest(first.message().id(), null), recovered)
        def complete = waitFor(80) { bodies.every { recovered.contentAsString.contains(it) } }

        then:
        held
        closed
        !bodies.any { live.contentAsString.contains(it) }
        complete
        recovered.contentAsString.indexOf(bodies[0]) < recovered.contentAsString.indexOf(bodies[40])

        cleanup:
        CampfireEngine.beforeLivePollForTest = null
        release?.countDown()
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    private static MockHttpServletRequest liveRequest(long afterId, String lastEventId) {
        def stream = new MockHttpServletRequest('GET', '/rooms/2/events')
        stream.queryString = 'after=' + afterId
        stream.asyncSupported = true
        stream.addHeader('Cookie', 'session_token=bench')
        stream.addHeader('Host', 'localhost')
        if (lastEventId != null) {
            stream.addHeader('Last-Event-ID', lastEventId)
        }
        stream
    }

    private static String olderPage(CampfireEngine engine, long beforeId) {
        def request = new MockHttpServletRequest('GET', '/rooms/2')
        request.queryString = 'before=' + beforeId
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Host', 'localhost')
        def response = new MockHttpServletResponse()
        engine.handle(request, response)
        response.contentAsString
    }

    void 'a live room stops writing after the member signs out'() {
        given:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        def database = Database.open(Files.createTempDirectory('campfire-live').resolve('campfire.sqlite'), 2, true)
        def events = new RoomEvents()
        def engine = new CampfireEngine(database, new ResponseCache(1), events)
        def stream = new MockHttpServletRequest('GET', '/rooms/2/events')
        stream.asyncSupported = true
        stream.addHeader('Cookie', 'session_token=bench')
        stream.addHeader('Host', 'localhost')
        def response = new MockHttpServletResponse()

        when:
        engine.handle(stream, response)
        def ready = waitFor(40) { response.contentAsString.contains(':') }
        events.publish(2, '<div class="message" id="message_live">\nsecond line</div>')
        def delivered = waitFor(40) { response.contentAsString.contains('data: second line') }
        database.deleteSession('bench')
        events.publish(2, '<div class="message" id="message_gone">after sign-out</div>')
        def worker = Thread.allStackTraces.keySet().find { it.name == 'campfire-events' && it.alive }
        worker?.join(2000)

        then:
        ready
        delivered
        !response.contentAsString.contains('after sign-out')
        worker == null || !worker.alive

        cleanup:
        Thread.allStackTraces.keySet().findAll { it.name == 'campfire-events' }*.interrupt()
        database?.close()
    }

    private static boolean waitFor(int attempts, Closure<Boolean> probe) {
        for (int i = 0; i < attempts; i++) {
            if (probe()) {
                return true
            }
            Thread.sleep(50)
        }
        probe()
    }
}
