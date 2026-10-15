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
package campfire.pages

import geb.Page

class RoomPage extends Page {

    static url = 'rooms/1'

    static at = { $('form.composer').displayed }

    static content = {
        rooms { $('#shared_rooms a') }
        transcript { $('main.transcript') }
        messageBox { $('form.composer textarea') }
        send { $('form.composer button[type=submit]') }
        signOut { $('form[action="/session/logout"] button') }
        older { $('a.older', text: 'Older') }
        latest { $('a.older', text: 'Latest') }
    }
}
