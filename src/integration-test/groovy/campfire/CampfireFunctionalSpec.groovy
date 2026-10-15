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

import grails.plugin.geb.ContainerGebSpec
import grails.testing.mixin.integration.Integration

/**
 * Browser coverage for the same chat a person can sign in to.
 * The container is Grails' ContainerGebSpec, not a local Chrome driver.
 */
@Integration
class CampfireFunctionalSpec extends ContainerGebSpec {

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
}
