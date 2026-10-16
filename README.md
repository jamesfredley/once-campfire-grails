# Campfire on Grails 8

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).

A Grails 8.0.0 group chat shaped like [Basecamp Campfire](https://github.com/basecamp/once-campfire). The other language ports are cloned in the parent directory for reference. They are not a different web framework. They are the same product, and the fast ones all do the same thing on a read:

1. Read the SQLite epoch. `PRAGMA data_version` comes from one observer connection, because that counter is per connection. This process also counts its own commits, which do not move `data_version` on the connection that wrote them.
2. Load the session, and for a room check membership. Both happen on every request, including a cache hit.
3. If the epoch did not move during those reads, write the finished HTML and its gzip bytes.
4. Otherwise render, and store the page only when the epoch and the user row are still the ones captured before the read.

A commit anywhere drops the whole page cache. A message in HQ invalidates Watercooler. That is the published Campfire rule, not a shortcut. The cache defaults to 64 MiB (`CAMPFIRE_RESPONSE_CACHE_MB=0` turns it off). SQLite runs in WAL mode with `synchronous=NORMAL`, and a background thread runs `PRAGMA wal_checkpoint(PASSIVE)` so writers are not the ones truncating the log.

The read is answered by a servlet filter ordered ahead of the Grails dispatcher. A hit does not build a Grails web request. `CAMPFIRE_FILTER=false` sends the same routes through `CampfireController`, which calls the same engine.

Java 21 virtual threads are off. sqlite-jdbc synchronizes on every call, and Java 21 pins a virtual thread while it is inside `synchronized`. On this workload that stall was large enough to drop the messages page from thousands of requests per second to a few hundred. Platform Tomcat threads do not pin.

## What is implemented

Sign in, rooms, a transcript of the latest 40 messages, older pages, FTS5 search, and posting. The HTTP benchmark routes are:

| Route | Response |
|---|---|
| `GET /rooms/{id}` | Full HTML transcript |
| `GET /rooms/{id}/messages?before={id}` | Message fragment |
| `GET /users/me/sidebar` | Full HTML room list |
| `GET /searches?q=coffee` | Full HTML search results |
| `POST /rooms/{id}/messages` | Turbo Stream append, or a redirect for a normal form |
| `GET /up` | Health page |

Message markup follows the Campfire verifier: `data-message-id`, a `presentation_message_*` div, a closing `</turbo-frame></div>`, and `messages_room_{id}` as the stream target. Browser writes accept `Sec-Fetch-Site: same-origin` or `same-site`. There is no CSRF token in the form.

A room stays open on `/rooms/{id}/events`. A post is pushed to the other open rooms in this process, and the page appends it. If that stream falls behind or the browser drops it, the browser reconnects and reads what it missed. It does not reload the page. Alerts asks the browser for notification permission and fires while that tab is in the background. That is not Web Push: a closed tab is not woken up. A message can carry one file, and an image is shown in the transcript. `Authorization: Bearer camp-bot-token` posts as Campbot. Campbot is created with a new database and is a member of the seeded rooms. Removing that membership, or changing the token, stays in place the next time the file is opened.

This is not a full Campfire. There is no Web Push to a closed browser, and no link unfurling.

## Run

Java 21. The seeded sign-in is `david@example.com` / `password`. The load client uses the seeded cookie `session_token=bench`.

`bootRun` forces Grails production mode and listens on `127.0.0.1`. Development mode reloads and was several times slower on this workload. Set `SERVER_ADDRESS` to listen on another interface.

The seeded people use the password `password`. That is the local demo account, the same one the other Campfire ports publish. The passwordless cookie `session_token=bench` is not created unless `CAMPFIRE_BENCH_SESSION=true`. `bootRun` sets that because it is the benchmark entry point. A launch without it will not accept the bench cookie. Sign-in over HTTPS marks the session cookie `Secure`.

```
gradlew.bat test
gradlew.bat integrationTest
gradlew.bat jacocoTestCoverageVerification
gradlew.bat bootRun
gradlew.bat bench
```

`test` runs the JUnit engine specs and the Spock specs for the Grails controller, filter, URL mappings, and the branches those engine tests do not hit. `integrationTest` is the Geb suite. It extends `ContainerGebSpec`, so the browser runs in a Testcontainers container and needs a container runtime. The coverage check keeps the application line ratio from dropping below 95 percent. The load generator in `campfire.bench` is outside the gate. A few defensive branches stay uncovered: a SQLException or IOException that the driver does not raise in this suite, the double-checked cache lock, and a null guard in the HTML escaper that no caller reaches.

`bench` expects `http://127.0.0.1:8080`. It uses 16 keep-alive clients, 2 seconds of warmup and 8 seconds of measurement, with gzip. `-Pargs` replaces that: base URL, clients, warmup seconds, measure seconds, and an optional single path.

```
gradlew.bat bench -Pargs="http://127.0.0.1:8080 16 2 8 /rooms/1"
```

Delete `data/campfire.sqlite` to seed again. The seed is one account, 12 people, 6 rooms, 4,000 Watercooler messages, and the bench session.

## A laptop sample

One full run on a 12th Gen Intel Core i7-12800H, Windows, Java 21, production mode, 16 clients, fresh seed:

| Route | requests/sec |
|---|---:|
| Room page | 6,876 |
| Messages page | 9,442 |
| Sidebar | 8,518 |
| Search | 9,877 |
| Post a message | 3,104 |

Room and message reads load the session and the membership in one statement. A post writes the same rows Express writes (message, rich text, search, unread flags, room timestamp) and reuses the author name already loaded with the session. Earlier runs on this laptop moved between about 4k and 17k reads depending on what else the machine was doing. This is one sample, not a ranking against the Campfire lab.

That lab pins four cores on an AMD Ryzen AI MAX+ 395 and drives the apps with a Rust client. Its published reads are about 4,100 req/s for Rails, 5,500 for Elixir, and 43,000–94,000 for Express. Published posts are 330 for Rails, 1,278 for Elixir, and 2,155 for Express. The shapes match: Grails sits with the Rails and Elixir ports on reads, and with Elixir and Express on posts. It does not sit with the Go, Rust, or C ports. Those skip the servlet stack entirely. Getting there would mean leaving Grails's request path, not tuning it.
