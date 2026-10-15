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

import grails.testing.web.controllers.ControllerUnitTest
import spock.lang.Specification

class CampfireControllerSpec extends Specification implements ControllerUnitTest<CampfireController> {

    Database database

    def setup() {
        database = Database.open(Files.createTempDirectory('campfire-controller').resolve('campfire.sqlite'), 2, true)
        controller.campfireEngine = new CampfireEngine(database, new ResponseCache(1))
    }

    def cleanup() {
        database?.close()
    }

    void 'a room the engine serves does not render a GSP'() {
        given:
        request.method = 'GET'
        request.requestURI = '/rooms/1'
        request.addHeader('Host', 'localhost')
        request.addHeader('Cookie', 'session_token=bench')
        request.addHeader('Accept-Encoding', 'identity')

        when:
        controller.page()

        then:
        response.status == 200
        !webRequest.renderView
        response.contentAsString.contains('messages_room_1')
    }

    void 'an unknown path is a plain 404'() {
        given:
        request.method = 'GET'
        request.requestURI = '/not-campfire'

        when:
        controller.page()

        then:
        response.status == 404
        response.text == 'Not found'
    }
}
