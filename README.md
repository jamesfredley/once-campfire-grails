# Campfire on Grails 8

Licensed under the Apache License, Version 2.0. See [LICENSE](LICENSE).

A [Grails](https://grails.apache.org/) 8.0.0 group chat shaped like [Basecamp Campfire](https://github.com/basecamp/once-campfire). The numbers below are the comparison. The Grails column is an estimate for the machine used to publish the other ports, not a run on that machine.

## Comparison

Requests per second, 16 clients. Every column except Grails is from the [Campfire results](https://github.com/basecamp/once-campfire-verification/blob/main/docs/performance-review.md), measured on an AMD Ryzen AI MAX+ 395 with 32 GB of RAM and four hardware cores given to the app. The other ports are [Rails](https://github.com/basecamp/once-campfire), [Django](https://github.com/basecamp/once-campfire-django), [Laravel](https://github.com/basecamp/once-campfire-laravel), [Express](https://github.com/basecamp/once-campfire-express), [Elixir](https://github.com/basecamp/once-campfire-elixir), [Go](https://github.com/basecamp/once-campfire-go), [Rust](https://github.com/basecamp/once-campfire-rust), and [C](https://github.com/basecamp/once-campfire-c).

| Route | Grails (est.) | Rails | Django | Laravel | Express | Elixir | Go | Rust | C |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Room page | 8,200–12,700 | 4,101 | 1,507 | 3,872 | 42,636 | 5,350 | 53,060 | 106,494 | 137,524 |
| Messages page | 9,800–11,800 | 4,115 | 1,596 | 3,995 | 74,362 | 5,712 | 54,800 | 102,697 | 144,642 |
| Sidebar | 10,600–11,100 | 4,333 | 1,873 | 4,493 | 94,329 | 5,949 | 59,144 | 120,294 | 152,002 |
| Search | 10,100–12,300 | 4,282 | 1,862 | 4,172 | 84,665 | 5,848 | 60,509 | 121,378 | 149,487 |
| Post a message | 2,000–4,000 | 330 | 262 | 794 | 2,155 | 1,278 | 9,021 | 8,037 | 7,530 |

On that scale Grails sits above Rails, Django, Laravel, and Elixir on reads, and with Elixir and Express on posts. It does not sit with Express, Go, Rust, or C on reads. Those four leave the servlet stack and write the cached bytes themselves.

The Grails column is those laptop samples scaled onto the lab's four cores, then rounded. The laptop is a 12th Gen Intel Core i7-12800H. The server and the Java client shared it. During a room-page run the server used about 4.2–4.6 cores, so four cores is the budget this process already filled. The adjustment is a faster core. Public reviews put Zen 5 roughly 20–30% ahead of these performance cores on integer work, and no paired benchmark of these two chips was pulled. Reads are multiplied by 1.25. A post has one SQLite writer, so posts are multiplied by 1.1 at the low sample and 1.3 at the high sample. The samples were production mode, 16 clients, and a fresh seed. One full run was 6,591 room, 7,803 messages, 8,873 sidebar, 8,080 search, and 1,829 posts. Another was 6,876, 9,442, 8,518, 9,877, and 3,104. A quiet room page reached 10,168, which is the top of the room range. The same machine has also landed nearer 4,000 reads when it was busy. This is a shape comparison, not a measurement on the Ryzen.

## The same read path

The fast ports, and this one, do the same four things on a read. [Express](https://github.com/basecamp/once-campfire-express) is the closest shape: a normal framework in front, and a cache that answers before the framework does.

1. Read the SQLite epoch. `PRAGMA data_version` comes from one connection that does not write, because that counter is per connection. This process also counts its own commits, which do not move `data_version` on the connection that wrote them. Express does the same pair of counters.
2. Load the session, and for a room check membership. Both happen on every request, including a cache hit. [Rust](https://github.com/basecamp/once-campfire-rust) states that rule on the cache: authentication and room access run before every lookup.
3. If the epoch did not move during those reads, return the finished HTML and its gzip bytes.
4. Otherwise render, and store the page only when the epoch and the user row are still the ones captured before the read.

A commit anywhere drops the whole page cache. A message in one room invalidates every room. That is the published Campfire rule. The cache defaults to 64 MiB (`CAMPFIRE_RESPONSE_CACHE_MB=0` turns it off). SQLite runs in WAL mode with `synchronous=NORMAL`, and a background thread runs `PRAGMA wal_checkpoint(PASSIVE)` so the request that committed is not the one truncating the log. The [C port](https://github.com/basecamp/once-campfire-c) uses that same complete-body cache.

A post is one transaction: the message, the rich text, the search row, the unread flags, and the room timestamp. Express writes those same rows. The author name is the one that arrived with the session, so the post does not look the author up again.

The Grails part is the application shell. Spring Boot starts Tomcat, and a servlet filter ordered ahead of the Grails dispatcher serves a cache hit. That request never builds a Grails web request, and it does not go through GORM or GSP. `CAMPFIRE_FILTER=false` sends the same routes through `CampfireController`, which calls the same engine. Room and message reads load the session and the membership in one SQL statement.

Java 21 virtual threads are off. sqlite-jdbc synchronizes on every call, and Java 21 pins a virtual thread while it is inside `synchronized`. On this workload that stall dropped the messages page from thousands of requests per second to a few hundred. Platform Tomcat threads do not pin.

## What is implemented

Sign in, rooms, a transcript of the latest 40 messages, older pages, FTS5 search, and posting. The HTTP routes the Campfire benchmark times are:

| Route | Response |
|---|---|
| `GET /rooms/{id}` | Full HTML transcript |
| `GET /rooms/{id}/messages?before={id}` | Message fragment |
| `GET /users/me/sidebar` | Full HTML room list |
| `GET /searches?q=coffee` | Full HTML search results |
| `POST /rooms/{id}/messages` | Turbo Stream append, or a redirect for a normal form |
| `GET /up` | Health page |

Message markup follows the [Campfire verifier](https://github.com/basecamp/once-campfire-verification): `data-message-id`, a `presentation_message_*` div, a closing `</turbo-frame></div>`, and `messages_room_{id}` as the stream target. Browser writes accept `Sec-Fetch-Site: same-origin` or `same-site`. There is no CSRF token in the form.

A room stays open on `/rooms/{id}/events`. A post is pushed to the other open copies of that room in this process, and the page appends it. If that stream falls behind or the browser drops it, the browser reconnects and reads what it missed. It does not reload the page. Alerts asks the browser for notification permission and fires while that tab is in the background. That is not Web Push: a closed tab is not woken up. A message can carry one file, up to 2 MB, and an image is shown in the transcript. `Authorization: Bearer camp-bot-token` posts as Campbot. Campbot is created with a new database and is a member of the seeded rooms. Removing that membership, or changing the token, stays in place the next time the file is opened.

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

Delete `data/campfire.sqlite` to seed again. The seed is one account, 12 people, 6 rooms, 4,000 Watercooler messages, and the bench session when benchmark mode is on.
