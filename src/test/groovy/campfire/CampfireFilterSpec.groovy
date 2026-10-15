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

import jakarta.servlet.FilterChain

import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import spock.lang.Specification

class CampfireFilterSpec extends Specification {

    void 'a request the engine handles never reaches Grails'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-filter').resolve('campfire.sqlite'), 2, true)
        def filter = new CampfireFilter(new CampfireEngine(database, new ResponseCache(1)))
        def chain = Mock(FilterChain)
        def request = new MockHttpServletRequest('GET', '/up')
        def response = new MockHttpServletResponse()

        when:
        filter.doFilter(request, response, chain)

        then:
        response.status == 200
        0 * chain.doFilter(_, _)

        cleanup:
        database?.close()
    }

    void 'an unknown path falls through to the Grails dispatcher'() {
        given:
        def database = Database.open(Files.createTempDirectory('campfire-filter-miss').resolve('campfire.sqlite'), 2, true)
        def filter = new CampfireFilter(new CampfireEngine(database, new ResponseCache(1)))
        def chain = Mock(FilterChain)
        def request = new MockHttpServletRequest('GET', '/not-campfire')
        def response = new MockHttpServletResponse()

        when:
        filter.doFilter(request, response, chain)

        then:
        1 * chain.doFilter(request, response)

        cleanup:
        database?.close()
    }
}
