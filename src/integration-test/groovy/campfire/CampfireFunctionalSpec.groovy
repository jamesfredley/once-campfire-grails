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

import campfire.pages.RoomPage
import campfire.pages.SearchPage
import campfire.pages.SignInPage

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

import grails.plugin.geb.ContainerGebSpec
import grails.testing.mixin.integration.Integration

import org.springframework.beans.factory.annotation.Autowired

/**
 * Browser coverage for the same chat a person can sign in to.
 * The container is Grails' ContainerGebSpec, not a local Chrome driver.
 */
@Integration
class CampfireFunctionalSpec extends ContainerGebSpec {

    @Autowired
    CampfireEngine campfireEngine

    void 'home sends a visitor to the sign-in card'() {
        when:
        go '/'

        then:
        at SignInPage
    }

    void 'a wrong password is rejected'() {
        given:
        to SignInPage

        when:
        email.value('david@example.com')
        passwordField.value('not-the-password')
        submit.click()

        then:
        waitFor { $('body').text().contains('unauthorized') }
    }

    void 'a member can read, post, search, page backward, and sign out'() {
        given:
        def note = "geb note ${System.nanoTime()}"
        to SignInPage

        when:
        email.value('david@example.com')
        passwordField.value('password')
        submit.click()

        then:
        at RoomPage
        rooms.size() >= 2
        transcript.text()

        when:
        messageBox.value(note)
        send.click()

        then:
        at RoomPage
        waitFor { transcript.text().contains(note) }

        when:
        to SearchPage

        then:
        at SearchPage
        results.text().toLowerCase().contains('coffee')

        when:
        to RoomPage
        older.click()

        then:
        at RoomPage
        latest.displayed

        when:
        signOut.click()

        then:
        at SignInPage
    }

    void 'a rejected live stream reconnects without reloading the room'() {
        given:
        def note = "reconnect ${System.nanoTime()}"
        def client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
        campfireEngine.failNextLive()

        when:
        to SignInPage
        email.value('david@example.com')
        passwordField.value('password')
        submit.click()

        then:
        at RoomPage

        when:
        js.exec('window.stay = 1')
        def cookie = driver.manage().getCookieNamed('session_token').value
        def room = (driver.currentUrl =~ /\/rooms\/(\d+)/)[0][1]
        def root = "http://127.0.0.1:${serverPort}"
        client.send(HttpRequest.newBuilder(URI.create(root + "/rooms/${room}/messages"))
                .header('Cookie', "session_token=${cookie}")
                .header('Content-Type', 'application/x-www-form-urlencoded')
                .POST(HttpRequest.BodyPublishers.ofString('body=' + URLEncoder.encode(note, 'UTF-8')))
                .build(), HttpResponse.BodyHandlers.discarding())

        then:
        waitFor(12) { transcript.text().contains(note) }
        js.exec('return window.stay') == 1

        cleanup:
        campfireEngine?.clearLiveFailures()
    }

    void 'clicking Alerts asks for notification permission on every page that shows the button'() {
        given:
        to SignInPage
        email.value('david@example.com')
        passwordField.value('password')
        submit.click()

        expect:
        at RoomPage

        when:
        def roomAsks = askForAlerts()

        then:
        roomAsks == 1

        when:
        to SearchPage
        def searchAsks = askForAlerts()

        then:
        at SearchPage
        searchAsks == 1

        when:
        go '/users/me/sidebar'
        def listAsks = askForAlerts()

        then:
        $('h1').text() == 'Rooms'
        listAsks == 1
    }

    private int askForAlerts() {
        js.exec('window.alertsClicked = 0; window.Notification = window.Notification || function Notification() {}; Notification.requestPermission = function () { window.alertsClicked += 1; return Promise.resolve("granted"); };')
        $('#alerts').click()
        waitFor { js.exec('return window.alertsClicked') == 1 }
        (js.exec('return window.alertsClicked') as Number).intValue()
    }
}
