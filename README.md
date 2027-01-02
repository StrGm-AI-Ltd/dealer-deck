# DEALER + DECK

**Infrastructure for agent fleets.** DEALER is one OpenAI-compatible endpoint. It routes agent sessions across a
DECK of LLM servers, on local hardware and in the cloud, by client priority, availability and cost. When a more
important client needs the local capacity, DEALER evicts lower-priority sessions between their requests. If a
client's policy allows it, DEALER moves the evicted sessions to the cloud.

> *ACE tells you which cards win; DEALER deals them from the DECK.*

v0.5 was built at a hackathon. Its local DECK server is a **simulated stub**. Its external DECK server is **real**,
and runs on **Nebius Token Factory**.

## How DEALER + DECK uses Nebius Token Factory

- **Nebius Token Factory is the provider behind the external DECK server** (the `deck-openai` module). That server
  offers `nebius/…` profiles through Nebius's OpenAI-compatible API (`https://api.tokenfactory.nebius.com/v1/`). Here
  the profile is `nebius/Qwen/Qwen3-30B-A3B-Instruct-2507`, with a context window of 262k tokens.
- **Nebius gives extra capacity when the local hardware is full.** In the demo, a priority-80 client needs the local
  hardware, so DEALER evicts two priority-50 agents.
  - Agent A's client allows external routing, so DEALER moves agent A to Nebius. Agent A then continues on
    real tokens.
  - Agent B may run only locally, so agent B waits for the hardware.

  The cloud is used only where the operator's policy allows it.
- **Real usage and cost.** The external DECK server sets `stream_options.include_usage` on every request. It records
  the prompt, cached and completion tokens of each lease, and prices them with the model's prices per million tokens.
  The DEALER UI shows the tokens and the cost of each session.
- **Budgets for expensive models.** Each Nebius profile can have a maximum concurrency (`max_concurrency`): the most
  sessions it serves at once. If the budget is full, DECK refuses the lease, and names the leases that block it. DEALER
  then queues or evicts by client priority, exactly as it does for local hardware.
- **Credentials.** In v0.5, DEALER holds `NEBIUS_API_KEY` and sends it with each request. The external DECK server
  forwards the key and stores nothing. Keeping provider credentials inside DECK is planned for v2.

## Architecture

```
  agents / OpenAI SDKs                             DEALER UI (Vaadin, :8090)
          │  OpenAI-compatible, streaming                │ metrics REST APIs
          ▼                                              ▼
  ┌──────────────────────────── DEALER (:8080) ─────────────────────────────┐
  │ API keys + client priority · sessions (X-Session-Id) · router queue      │
  │ placement (local first) · eviction between requests · tokens + cost      │
  └───────────────┬───────────────────────────────────────┬─────────────────┘
                  │ DECK API (model profiles, leases, chat, metrics; DECK key)
                  ▼                                       ▼
     DECK stub (:8081, local)                 DECK external (:8082)
     3 profiles over 2 simulated workers      nebius/… profiles, lease budgets
     small-a, small-b, large                          │
                                                      ▼
                                           Nebius Token Factory
```

- **DEALER** knows nothing about hardware. It routes and evicts in profile and lease terms only.
- **DECK** is one interface with two implementations:
  - the external server: Nebius in v0.5;
  - the local server: a stub in v0.5, and real BC-250 boards and a Mac in v1.

  The external implementation talks to any OpenAI-compatible provider. So it can also give access to a server on
  your own hardware, such as oMLX, and then it reports the server as `local`. A DECK server publishes model profiles
  that show its capacity, and grants leases on them. Each profile shows:
  - its readiness and its loading time;
  - its limitations and its context window;
  - its prefill and decode speeds by context size;
  - its quantization, its prices and its budgets.
- **The DEALER UI** is a separate app. It reads the metrics REST APIs of both services. The servers have no UI.

## API first

Both APIs are defined in OpenAPI 3.0 before any code. They're all in one place, the `api` module:
- [`dealer.yaml`](api/src/main/resources/static/openapi/dealer.yaml);
- [`deck.yaml`](api/src/main/resources/static/openapi/deck.yaml);
- the shared OpenAI chat schemas, in [`common.yaml`](api/src/main/resources/static/openapi/common.yaml).

The build and the servers use these documents:

- The build validates the documents and generates code from them:
  - the Spring server interfaces and models that DEALER and DECK implement;
  - the Spring HTTP-interface clients that DEALER uses to call DECK, and that the DEALER UI uses to read metrics.

  Nothing is hand-written twice.
- DEALER and the DECK servers show their documents in Swagger UI. DEALER's is at
  <http://localhost:8080/swagger-ui.html>, and the DECK servers' are at `:8081` and `:8082`. The worker serves only
  its document, at `/openapi/worker.yaml`, so that it stays light on the boards.
- There's one exception to the generated code: the streaming chat endpoints. The documents describe them fully, but
  the code that streams server-sent events is hand-written, on top of the generated models. The reason is that the
  generated Spring interfaces return a single object.

## Quick start

Requirements: Java 21+, Docker, and a Nebius Token Factory API key.

```bash
export NEBIUS_API_KEY=...       # never commit it
export DEALER_DB_PASSWORD=...   # any password for DEALER's local database; never commit it
export DECK_DB_PASSWORD=...     # any password for the DECK servers' local databases; never commit it
./demo.sh
```

`demo.sh` builds the project, and starts these services:
- the databases of DEALER and of both DECK servers (`compose.yaml`);
- the stub DECK and the Nebius DECK;
- DEALER and the DEALER UI.

Each service runs with the demo's settings in `demo/`, which have published keys and three clients (see
[Configuration](#configuration)).

Then it runs the scenario. Open <http://localhost:8090> to watch it. After the scenario, the services keep running
until you press Ctrl-C.

**The scenario** (about 80 seconds, `scripts/scenario.sh`):
1. `agent-a` and `agent-b` send requests in a loop to the virtual model `auto-32k`. Both have priority 50, but only
   `agent-a` may use external servers. DEALER places the two agents on the stub's `small-a` and `small-b`.
2. `vip` (priority 80, local only) asks for `large` by name. Only the stub offers `large`, and `large` needs both
   workers. DEALER evicts both agents between requests, and reserves the capacity for `vip`. So neither agent can take
   the capacity back.
3. DEALER moves `agent-a` to Nebius Token Factory, and `agent-a` continues on real tokens. `agent-b` waits.
4. `vip` stops. When `vip`'s lease has been idle long enough, DEALER releases it, and `agent-b` resumes on the
   stub.

Talk to DEALER yourself:

```bash
curl -N http://localhost:8080/v1/chat/completions \
  -H 'Authorization: Bearer demo-agent-a-key-published-in-this-repository' \
  -H 'X-Session-Id: my-session' -H 'Content-Type: application/json' \
  -d '{"model":"auto-32k","stream":true,"messages":[{"role":"user","content":"Hello"}]}'
```

Any OpenAI SDK works the same way. Set the base URL to `http://localhost:8080/v1` and the API key to a client key,
and send the `X-Session-Id` header. The demo's client keys are in `demo/dealer.yml`, such as
`demo-agent-a-key-published-in-this-repository`.

`X-Session-Id` keeps a conversation in one session, and a session holds one lease at a time. Without the header,
DEALER opens a new session for the request, with an id of its own: `dealer-` and a UUID v7. A session whose id has that
prefix stays inside (D435), even after it has ended and the id comes back. Every answer after DEALER accepts the
request returns the session's id in `X-Session-Id`, so a client can continue that session. DEALER logs each session
that it opens with its own id. An agent set up without the header gets a new session for every request, and the log
shows it.

Each subagent of a coding agent needs a session id of its own. A session holds one lease at a time, and DEALER runs
the session's requests on it. So subagents that share an id share one instance.

**Pi** sends the `X-Session-Id` header when its provider in `~/.pi/agent/models.json` has these settings:
- `"api": "openai-completions"`;
- `"sendSessionAffinityHeaders": true` and `"sessionAffinityFormat": "openrouter"`, in the provider's `compat`.

With these settings and pi-subagents:
- Each subagent sends an id of its own. That holds for a fresh subagent, and for a forked one that starts with the
  parent's messages. A live check on 2027-01-01 showed it, with Pi 0.85.1 and pi-subagents 0.68.0 (#595).
- So each subagent gets a lease of its own, and the lease's instance may have to load the model first (#607).
- Pi's summary requests, for compaction and for branch summaries, carry no header. DEALER serves each one in a new
  session of its own (#606). Until the lease handover (#173), that session needs a lease of its own. If a board has
  room, DECK may start an instance there, which loads the model first (#607). If no board has room, the summary waits
  until the conversation's lease has been idle for `idle-seconds`, then takes its place. The conversation's next request
  waits the same way.

## Build and run each service

```bash
./gradlew build                                   # validates the OpenAPI documents, generates code, builds everything (needs Docker)
docker compose up -d --wait                       # the databases: DEALER's on :5432, the stub's on :5433, Nebius's on :5434
                                                  # (needs DEALER_DB_PASSWORD and DECK_DB_PASSWORD)
# each service with the demo's settings (see Configuration), from the repository's root
java -jar deck-stub/build/libs/deck-stub.jar --spring.config.additional-location=file:demo/deck-stub.yml     # :8081
DECK_DEPLOYMENTMIGRATIONS_LOCATIONS=filesystem:deck-openai/deployment-example java -jar \
  deck-openai/build/libs/deck-openai.jar --spring.config.additional-location=file:demo/deck-openai.yml       # :8082
java -jar dealer/build/libs/dealer.jar --spring.config.additional-location=file:demo/dealer.yml              # :8080
./gradlew :dealer-ui:bootRun --args="--spring.config.additional-location=file:$PWD/demo/dealer-ui.yml"       # :8090
```

| Module | What it is |
|---|---|
| `types` | The microtypes (identifiers, names and bounded values) and small utilities DEALER and DECK share (`com.strgmai.util`) |
| `api` | The OpenAPI documents (the single source of truth) and the code generated from them |
| `deck-client` | DECK's client (`com.strgmai.deck.client`): one `DeckClient` per DECK server, used by DEALER and the DEALER UI |
| `dealer` | The router (Spring Boot 4, Java 21), with its PostgreSQL database: Flyway migrations, and jOOQ in its `repository` package |
| `deck` | What every DECK server shares (`com.strgmai.deck`): the DECK API's web layer, the `DeckServer` interface and the lease store. It also has each server's own PostgreSQL database, with Flyway migrations, and jOOQ in its `repository` package |
| `deck-openai` | The DECK server backed by an OpenAI-compatible provider: Nebius by default, or a local server such as oMLX |
| `deck-stub` | The simulated local DECK server |
| `deck-local` | The LOCAL DECK server, which runs models on the boards through their workers (#160, #171). It starts an instance for each lease, on the board that has room and the fewest instances. If no board has room, it first stops idle instances. It splits a model that no board can hold alone across several boards. A split uses only boards whose link is up. While a board's link is down, the model stays offered. A lease that only a split over that link could hold is refused, so DEALER keeps the request waiting. A split that already runs takes no new lease while one of its boards' link is down, and DECK doesn't stop it (D429). It starts and stops each instance through the boards' worker programs. It reconciles its records with the boards at startup and on a timer. Each chat goes through the instance's inference server |
| `worker` | The program on each board that starts, lists and stops llama.cpp's inference servers when its DECK server asks (`worker.yaml`; see `worker/README.md`) |
| `dealer-ui` | The DEALER UI (Vaadin 25) |
| `functional-tests` | End-to-end tests of DEALER and both DECK servers, run from their boot jars in containers |

## Tests

```bash
./gradlew build             # the unit and integration tests, and each module's coverage gate (needs Docker)
./gradlew pitest            # mutation testing: each module's tests must kill at least 80% of PIT's mutants
./gradlew functionalTest    # end-to-end: DEALER and both DECK servers in containers (needs Docker)
./gradlew concurrencyTest   # only the tests tagged `concurrency` (needs Docker); add --rerun to repeat them
```

`build` fails if a module's tests cover less than 90% of its lines or 80% of its branches (JaCoCo). The check
leaves out generated code and the application classes.

`build` also fails if a secret in a module's configuration has a value or a default: a key, a password, a secret or a
token (`checkSecretDefaults`, run by `check`, #529). The check reads every YAML file and every `application*.properties`
under a module's main resources. The rule's own samples, in `gradle/secret-defaults`, show what it refuses and what it
allows.

`build` also fails if a class breaks the hexagonal architecture's rules (ArchUnit, in `architecture-rules`). Each
module's `ArchitectureTest` runs them against the module's own main classes. Every class must be in a layer, except
these:
- generated code, the application class and `package-info` files;
- the shared types, in `types`;
- a module's helpers, in `util`. A helper uses only the JDK, JSpecify, the shared types and other helpers, and it
  holds no state.

`dealer-ui` runs every rule except the layers, since it's retired in v0.7 (D386). The rules' own samples, in
`architecture-rules`' tests, show what each rule refuses and what it allows.

DECK's LOCAL server tests start each lease's work after a random delay of up to 10 ms. So a test that assumes the
order of two starts fails in about half the runs, not almost never. A failed test logs the delays' seed. To repeat its delays, run
`DECK_TEST_THREAD_SEED=<seed> ./gradlew :deck-local:test --rerun`.

A test class that starts threads, waits for another thread, or races a timer carries the JUnit tag `concurrency`.
`concurrencyTest` runs only JUnit Jupiter's tagged tests, so a Cucumber scenario can't take the tag. On every pull
request, CI runs the tagged tests 20 times, in four jobs of five runs (#581). Each run tests every module at once, as
`build` does, and starts new test JVMs. So a test that fails one run in ten shows before it merges, nearly nine times
in ten. Tag each new test class that starts threads, waits for another thread, or races a timer.
`check` refuses an untagged test class that holds one of the timing markers listed in `build.gradle`
(`checkConcurrencyTags`). A class that uses a helper holding a marker counts too, and a marker in a comment doesn't.
The tag must come before the class's declaration. A class that doesn't depend on timing gives its reason instead, in a
line `// Not a concurrency test: <why>`. The rule's samples are in `gradle/concurrency-tags`.

DEALER's database tests run on a real PostgreSQL in a container (Testcontainers). The container uses the image that
the build pins, with DEALER's own migrations applied, and one container serves the whole test run.
- A repository's tests use `TestDatabase`, without a Spring context.
- A Spring test imports `TestDatabaseConfiguration`.
- `DatabaseAccessRule`, in each module's `ArchitectureTest`, fails the build if a class outside the `repository`
  package uses jOOQ.

PIT keeps each module's results in `build/pitHistory.txt` (PIT's history plugin). If neither a mutant's class nor the
tests that cover it have changed, PIT reuses the mutant's result. So a second run with no changes takes seconds, not
minutes. `./gradlew clean` deletes the history. CI keeps the history between runs.

The functional tests run the boot jars with Testcontainers, on one Docker network. WireMock acts as the provider,
and Toxiproxy breaks connections. The tests check what only the whole system shows:
- events stream as they're produced;
- DEALER keeps a silent stream alive;
- a client that leaves frees its lease;
- usage, leases and evictions;
- the errors before and during a stream.

CI runs the three Gradle tasks above on every pull request, and uploads the coverage to Codecov. Codecov fails a pull
request if the tests cover less than 90% of its new or changed lines.

## Configuration

- **DEALER** (`dealer/src/main/resources/application.yml`):
  - `dealer.clients`: each client's name, API key, priority and `external-routing`. There are none by default.
    - The priority goes from 1 to 100. Only client priority can evict.
    - `external-routing` says whether the client's sessions may run on external servers. It's off by default.
    - Two clients can't share a name, even one that differs only in case: DEALER refuses to start.
  - `dealer.servers`: for each DECK server. There are none by default.
    - its name: 1 to 128 characters from A–Z, a–z, 0–9 and `. _ : / -`, starting with a letter or a digit (D432).
      The name goes into DEALER's placement headers and comment, so DEALER refuses to start with a name in another
      form. Two servers can't share a name, even one that differs only in case: DEALER refuses to start;
    - its URL;
    - its egress class, `local` or `external`, which the operator sets, not the server;
    - its DECK key;
    - for an external server, the environment variable that holds the provider credential.
  - `dealer.timers`:
    - the minimum lease time before a lease can be evicted: the domain model's 10 minutes. The demo's settings use 15
      seconds, so that its vip can evict the agents within the scenario;
    - the idle time after which a lease is released. It's 10 seconds until the lease handover (#173), against the
      domain model's 15 minutes. With the longer time, a new session would wait minutes for an idle lease;
    - `session-idle-seconds`: how long a session can have no request running or waiting before it ends, 24 hours by
      default. It must be longer than the lease idle time. The end logs the session's requests, tokens and cost, and
      `/metrics/state` lists open sessions only (#606);
    - how long a request waits for its lease to be ready, and how often it asks DECK meanwhile;
    - how often idle leases are released and the queue is dispatched;
    - how often DEALER refreshes the DECK servers' model profiles;
    - how long a stream may be silent before DEALER writes a keep-alive comment to the client: while the request
      waits in the queue, or while DECK sends nothing. A write is also how DEALER notices that a client has gone.
      Then DEALER cancels a queued request, or frees the client's lease (D431);
    - after a lease call can't reach a DECK server, how long DEALER waits before it asks that server for a lease
      again: `unreachable-backoff-millis`, 1 s by default. Each further failure doubles the wait, up to
      `unreachable-backoff-max-millis`, 30 s by default. Suppose a refresh of the server failed, and a later refresh
      sees the server answer. That refresh ends the wait, so the server gets leases again within about a second.
      DEALER refuses to start with a first wait of 0, or a maximum below the first wait. Only a lease call that can't
      reach the server starts a wait: it can't connect, or its connection drops before DEALER has read the answer. A
      server that answers with an error can still be reached (D430);
  - `dealer.timeouts`:
    - the connect and read timeouts of DEALER's calls to DECK;
    - for a forwarded chat, how long its answer may send nothing before DEALER stops it, and the most time that the
      whole chat may take. Both are longer than DECK's own timeouts, so that DECK reports a failure behind it first
      (#426);
  - `dealer.eviction-history`: how many eviction events `/metrics/state` keeps;
  - `spring.datasource`: DEALER's PostgreSQL. It reads three environment variables:
    - `DEALER_DB_URL`, by default `jdbc:postgresql://localhost:5432/dealer`;
    - `DEALER_DB_USERNAME`, by default `dealer`;
    - `DEALER_DB_PASSWORD`, which has no default.

    At startup, Flyway applies the migrations in `dealer/src/main/resources/db/migration`. The build generates jOOQ's
    classes from the same migrations, against a PostgreSQL container.
- **DECK** (`application.yml` in `deck-stub`, `deck-openai` and `deck-local`, and the shared `deck-defaults.yml`):
  - the DECK key;
  - the server's own name, `deck.server-name`, in the same form as a name in `dealer.servers`. DECK refuses to start
    with a name in another form;
  - how many recent leases `/metrics/state` reports;
  - for the stub: its time factor, and how long a chat request waits for a lease that's still loading;
  - under `deck.upstream`, the timeouts of a chat request to the provider (#426):
    - to connect;
    - how long the answer may send nothing before DECK stops it;
    - the most time that the whole chat may take;
  - under `deck.local`, for the LOCAL server: the timeouts of its calls to the workers' programs, how often it asks
    about a starting or stopping instance, how long a load and a stop may take, a chat's idle timeout and cap with a
    board's inference server, how often it reconciles its records with the boards, how long a board's last report of its
    engines and models keeps its profiles offered once its readings fail (`report-retention`), the memory a model split
    over several boards needs on top of its own for each board past the first (`split-overhead`), and, for each engine,
    where its inference servers answer chats: a template whose `{address}` becomes the address a worker reports, e.g.
    `http://{address}/v1`, so the scheme and the path are the deployment's.

  A DECK server's profiles and their prices are in its database. The deployment's own migrations fill the database
  (`DECK_DEPLOYMENTMIGRATIONS_LOCATIONS`), in this order:
  1. the server's settings;
  2. its models, a copy of the definitions that the server serves;
  3. its profiles;
  4. the profiles' prices.

  `deck-openai/deployment-example` has the Nebius server's migrations, and the stub ships its own
  (`deck-stub/src/main/resources/db/stub-deployment`). Give every row a fixed id, as the examples do. Then a database
  that's rebuilt from the migrations has the same ids. A profile's id in DECK's API is its name. A profile's name, like
  a server's name, uses only A–Z, a–z, 0–9 and `. _ : / -`, from 1 to 128 characters, and starts with a letter or a
  digit (D432). DECK's database refuses a new profile in another form. A migration runs as the same database role,
  so it could drop that check. DECK would then still refuse the name when it reads the profile.

  A deployment that already holds a name in another form stops DECK's next start. DECK's migration `V5` fails on it,
  and leaves the database as it was. So check the names before an upgrade. To fix a name:
  1. Rename the profile while DECK is still on its old version, with a new deployment migration or by hand. A
     deployment's migrations run after DECK's own, so they can't fix the name in the upgrade that fails. The profile's
     id in DECK's API changes with its name.
  2. Change the name in the migration that inserted the profile too. Otherwise a database rebuilt from the migrations
     fails at that insert, because `V5`'s check exists by then. Then run Flyway's `repair` on each existing database,
     since that migration's checksum has changed.
  3. Upgrade DECK.

  Upgrade every DECK server before DEALER. Until then, a new DEALER refuses an old server's whole profile list if one
  of its names is in another form.

  A profile without a price in force isn't offered. To change a price, add a migration that inserts the new price,
  from the date it starts. A server that offers no profile at startup logs a warning.

  `deck-openai` sends its requests to the provider named in its settings (`upstream_provider` and
  `upstream_base_url`), and reports the server's type from those settings. For example, it can serve a local
  oMLX model instead, until the local DECK server is built (#160). Like every DECK server, it needs a database of its
  own (`DECK_DB_URL`), deployment migrations, and a key of its own (`DECK_NEBIUS_KEY`, the variable that `deck-openai`
  reads). For oMLX, it also needs:
  - a `LOCAL` server's settings, with oMLX as the provider;
  - a profile like the example's. Its `upstream_model_name` is oMLX's name for the model. Its `max_concurrency` is
    the number of requests that oMLX serves at once; v0.5's example used 1.

  If a profile has no `max_concurrency`, DECK grants leases on it without limit.

  ```sql
  INSERT INTO deck.deck_settings (server_type, currency, upstream_provider, upstream_base_url)
  VALUES ('LOCAL', 'USD', 'omlx', 'http://127.0.0.1:9191/v1/');
  ```

  ```bash
  DECK_NEBIUS_KEY=... DECK_DB_URL=jdbc:postgresql://localhost:5435/deck \
    DECK_DEPLOYMENTMIGRATIONS_LOCATIONS=filesystem:/path/to/omlx-migrations \
    java -jar deck-openai/build/libs/deck-openai.jar --server.port=8083 --deck.server-name=local
  ```

- **DEALER UI** (`dealer-ui/src/main/resources/application.yml`): DEALER's and each DECK server's URL and key,
  how often the page refreshes, and the timeouts of its calls. Each DECK server's name has the form of a name in
  `dealer.servers`, and two servers can't share a name, even one that differs only in case: the UI refuses to start.

Every timeout, interval and limit has its default in these files. You can override it like any other key, without a
rebuild: for example, `--dealer.timers.readiness-timeout-seconds=120`.

No key has a default. Each service reads its keys from environment variables:
- each DECK server, its own key: `DECK_STUB_KEY`, `DECK_NEBIUS_KEY` or `DECK_LOCAL_KEY`;
- DEALER: `DEALER_METRICS_KEY`, and the DECK servers' keys that it sends;
- the DEALER UI: `DEALER_METRICS_KEY`, and the DECK servers' keys.

Each key needs at least 32 characters, for example from `openssl rand -hex 32`. That's a length, not a test of
randomness: a long guessable key still starts a service. Without its variable, a key is empty, and a service with an
empty or shorter key doesn't start. Since no key has a default, a deployment that forgets a key never falls back to one
that's published here (#413). A key that's refused is never printed in the report of the failed start. The LOCAL
server's keys for the boards' workers and inference servers are files. For now, the worker checks that its own key
isn't empty (#537). It also checks that the inference key file holds the key alone, on one line. DEALER's
clients and their keys are in `dealer.clients`, which is empty until the deployment sets it. The database passwords
have no default either: set `DEALER_DB_PASSWORD` and `DECK_DB_PASSWORD`.

A key that a service reads from its configuration may hold only visible ASCII characters, from `!` to `~`. So may a
provider credential that DEALER forwards. A space, a tab or a line break in one stops its service at startup, and the
message doesn't show the value (#599). A credential variable that's empty or holds only white space counts as no
credential, so DECK refuses that server's chats.

The LOCAL server checks the boards' file keys the same way, each time it reads one. A call that reads such a key fails
before it reaches the board, and neither its message nor its log line holds the key.

The demo's settings are in `demo/`, one file for each service that the quick start runs. They set the demo's keys,
DEALER's three clients, and the demo's two DECK servers. Their keys are published in this repository, so the files
stay out of the jars: no setting on a real deployment can turn them on. A service loads its file only when it's asked
to, with `--spring.config.additional-location`, as `demo.sh` does. Each file also keeps its service on this computer
(`server.address: 127.0.0.1`).

Without a key, DEALER and each DECK server answer only their health (`/actuator/health`), Swagger UI
(`/swagger-ui.html`) and their API documents (`/openapi/...`, `/v3/api-docs`). A path is matched whole, and one with
`..`, `;`, `%`, a backslash or `//` always needs a key (#530).

**Each DECK server's settings** come from the deployment's own Flyway migrations. They run after DECK's migrations,
with a history table of their own (`deployment_schema_history`). A server without settings doesn't start. Set
`DECK_DEPLOYMENTMIGRATIONS_LOCATIONS` to the migrations' location, for example `filesystem:/etc/deck/migrations`. A
real deployment keeps its migrations in a private repository.

## What the stub simulates

The stub has two workers and three profiles:
- `small-a` and `small-b` each use one worker, with a context window of 32k tokens;
- `large` uses both workers, with a context window of 131k tokens.

Both small leases block a lease on `large`, and a switch between the profiles takes a simulated load time. Prefill
and decode speeds fall as the context grows. A request streams at the speeds that its profile advertises for the
prompt's size. The stub's answers are canned text: the stub shows scheduling, not model quality.

## Prior art, and what's different

Each piece exists somewhere:
- LiteLLM routes across providers, with budgets and fallbacks;
- llm-d schedules inference on Kubernetes;
- Pi's router extensions choose a model for each request;
- NVIDIA NeMo Switchyard routes between models.

DEALER + DECK combines these pieces for **agent fleets**:
- sessions that stay on their leases;
- a priority for each client, which can evict between requests;
- a contract that shows the servers' capacity, between the router and the servers that own hardware;
- a policy for each client, which decides whether the client's work may move to the cloud.

## Status and next steps

- **v0.5 (this release):** everything above.
- **v1:**
  - the real local DECK server, on BC-250 boards and a Mac;
  - OAuth2, and a database of clients;
  - the full rules for leases;
  - load shedding;
  - an `auto` rule that uses ACE's results to choose models by quality.
- **v2:**
  - provider credentials kept inside DECK;
  - moving a session to another server or profile in the middle of the session;
  - evicting a lease in the middle of a stream.

The full design, with its decision record, is on the
[Design wiki page](https://github.com/StrGm-AI-Ltd/dealer-deck/wiki/Design).

## License

DEALER + DECK is source-available under [the Prosperity Public License 3.0.0](LICENSE.md). It isn't open source.

- **Free for noncommercial use,** as the license lists it:
  - personal research, study, hobby projects and amateur pursuits;
  - use by charities, educational institutions, public research organizations and government institutions.
- **A thirty-day trial for commercial use:** one trial per company, for all its personnel.
- **After the trial, commercial use needs a commercial license:** see [strgm-ai.com](https://strgm-ai.com).

The versions published up to and including commit
[`4641f4c`](https://github.com/StrGm-AI-Ltd/dealer-deck/commit/4641f4c) on `main` carry the Apache License 2.0 in a
`LICENSE` file. That license is in every commit from the first one to `4641f4c`, and it still applies to copies of
those versions.

Third-party files keep their own licenses. Gradle's wrapper (`gradlew`, `gradlew.bat` and `gradle/wrapper/`) is
under the Apache License 2.0, and each dependency is under its own license.
