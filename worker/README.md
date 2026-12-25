# The worker: the program on each board

The worker runs on each machine that runs models, such as a BC-250 board. Only its DECK server calls it, with the
worker's own key. DECK asks it to start, list and stop inference servers. Its API is
`api/src/main/resources/static/openapi/worker.yaml`.

- **A main instance** is llama.cpp's `llama-server`. It answers requests at `host:port` with the inference key, which
  it reads from a file (`--api-key-file`).
- **A helper** is llama.cpp's `rpc-server`. It lends a board's GPU to the main instance of a split model on another
  board. llama.cpp calls the helper insecure, so the helper listens only on the link between the boards
  (`worker.link.address`).
- **A main instance needs its model's file on this board, but a helper doesn't.** A helper gets its share of the model
  over the link.
  - `GET /models` lists the configured models, each with the state of its files. The state is `present` if every file
    is on the disk, and `missing` if not. For a GGUF split into shards, every shard must be there, and the model's
    `file` names its first shard.
  - The worker refuses a main instance whose file is missing, with a 409 whose `code` is `model_files_missing`. After
    the files are copied to the board, the worker accepts the main instance.
  - At startup, the worker warns about each configured model whose files are missing.
- **A helper is the same program whatever the model** (D421). So the worker's configuration lists only the models
  that it runs itself, and a helper starts for any model, with llama.cpp's own `helper-args`. A configured model whose
  files are `missing` is therefore a mistake to fix. Either a file was deleted, or the model was configured before its
  files were on the disk.
- **`GET /status` reports the inference engines that the worker runs** (`llama_cpp`). DECK uses an engine on a worker
  only if DECK's deployment also authorizes the engine there.
- **`GET /status` also reports the worker's configuration revision,** a token for its models and its helpers'
  arguments. When the revision changes, DECK ends the worker's refusals (D426). So a refusal for a model's
  configuration ends once the configuration is fixed and the worker restarted.
- **A split needs the link up on each of its boards** (D429). `GET /status` reports the link's `state`. The state is
  `up` while `worker.link.address` is on a network interface that is up, and `down` otherwise. A loopback address,
  the host's address for itself such as the default `127.0.0.1`, is always `down`, since no other board can reach it.
  - While the link is down, the worker refuses a helper, and a main instance with helpers. The refusal is a 409 whose
    `code` is `link_down`. A main instance without helpers still starts.
  - The worker checks the link at each reading, and logs each change. The boards' setup brings the link up at boot,
    not this program.
- **DECK names a model, never a command.** A main instance's command comes from the worker's configuration, and a
  helper is the same program whatever the model. So a leaked key can't run anything else. A model's name has at most
  128 characters: letters, digits, dots, underscores and hyphens. The worker refuses any other name, because the name
  reaches the logs and the state file.
- **A key that the worker doesn't bind stops the worker at startup,** instead of being ignored. Two examples are a
  model's `helper-args` from before 0.4.0, and a misspelt key.
- **The worker never sets how a model's layers are placed** (D398).
  - It refuses a model whose arguments would set the placement, however they're spelt: `-ngl`, `--tensor-split`,
    `--n-cpu-moe`, `-sm` and similar arguments.
  - It keeps llama.cpp's `LLAMA_ARG_*` variables out of the servers' environment.

  Any of those arguments or variables turns off llama.cpp's fit to the memory. Every layer then goes on the GPU, and
  a board can freeze.
  DECK's share of a split model is a plan, and the worker records and reports it as DECK sent it.
- **The worker maps every main instance's model file** (D428). It passes `--load-mode mmap`, unless the model's
  `main-args` set a load mode (`-lm` or `--load-mode`, however it's spelt).
  - llama.cpp's default load mode, `auto`, stops mapping when a device lacks mmap support, as a board's integrated GPU
    does. llama.cpp then reads the tensors that stay on the CPU, such as Qwen4's n-gram table, into the server's own
    memory.
  - On a BC-250, the GPU borrows that same memory, so the board runs out of memory (#462).
  - The map costs a slower load. On a board, Qwen3.6-35B-A3B loaded in 115 s with the map, against 73 s without it.
  - The worker needs a llama.cpp build with `--load-mode`: release `b10105` or later.
  - For a model with large tensors on the CPU, use a build from commit `58e38bd` or later. On an older build, a forced
    map turns lazy reading off, so those tensors are read one page at a time (llama.cpp #31957).
- **The worker's instances keep running after the worker stops.** The worker records them in a file
  (`worker.state-file`), with each running server's process id. After a restart, it finds them again, but only a
  process whose command line still names the instance's server and port. So it never takes another process that got
  the same id later. A server that ended while the worker was down is a failed instance.

## Configuration

`src/main/resources/application.yml` has every key, with a BC-250's figures as defaults. A board's own values go in a
file of its own, such as `/etc/deck-worker/application.yml`, which `--spring.config.additional-location` names.

| Key | What it is |
|---|---|
| `worker.key-file` | The worker's own key, which only its DECK server has |
| `worker.inference-key-file` | The key its main instances answer to. The file holds the key alone, on one line, with no comment, carriage return or spaces around it; DECK's copy is the same file. The worker doesn't start with any other file, and a main start fails if the file changed since. Without a key, llama-server would check none |
| `worker.host` | The IP address main instances listen on, and report: a literal, never a host name |
| `worker.link.address`, `worker.link.bytes-per-second` | The worker's IP address on the link between the boards, where helpers listen (a literal), and the link's speed, measured beforehand |
| `worker.gpu.*` | Four things: the GPU memory that models can use; its bandwidth and performance; the files that say how much is in use (amdgpu's `mem_info_vram_used` and `mem_info_gtt_used`); and `/proc/meminfo`, whose `MemAvailable` caps the free memory if the CPU shares it |
| `worker.storage-read-bytes-per-second` | How fast the models' drive reads, measured beforehand |
| `worker.llama-cpp.*` | Where `llama-server` and `rpc-server` are, their libraries' directory, a prefix for their commands, and every helper's extra arguments (`helper-args`) |
| `worker.main-ports`, `worker.helper-ports` | The ports each role's instances take, lowest free first |
| `worker.state-file`, `worker.log-directory` | Where the worker keeps its instances, and each instance's output |
| `worker.readiness-interval`, `worker.probe-timeout`, `worker.stop-grace` | How often the worker asks a starting instance if it's ready, and how long the question may take. And how long a stopping instance gets before the worker kills it |
| `worker.models.<name>.file`, `.max-context-window`, `.main-args` | The models that the worker runs itself, by the names that DECK uses. For each model: the most context DECK may ask for, and the main instances' extra arguments |

```yaml
# /etc/deck-worker/application.yml on a board
worker:
  host: 192.0.2.11            # the board's address on the LAN
  link:
    address: 10.0.0.1         # the board's address on the SFP+ link
  gpu:
    used-memory-files:          # the render node keeps its number, where cardN may not
      - /sys/class/drm/renderD128/device/mem_info_vram_used
      - /sys/class/drm/renderD128/device/mem_info_gtt_used
    mem-info-file: /proc/meminfo   # the CPU shares the memory: cap the free memory at what's available
  llama-cpp:
    llama-server: /usr/local/llama-rpc/bin/llama-server-rpc   # the boards' build, with RPC
    helper-args: []             # every helper's, whatever the model; see below before adding rpc-server's -c
  models:
    qwen4-35b-a3b:
      file: /models/Qwen4-35B-A3B-UD-Q4_K_M-00001-of-00002.gguf  # a GGUF split into shards: its first; all go beside it
      max-context-window: 65536 # the most context DECK may ask for: the model's limit, or less to bound its memory
      main-args: [--jinja]
    "[qwen3.8-27b]":            # a name with a dot goes in brackets, or Spring reads the dot as a nested key
      file: /models/Qwen3.8-27B-Q5_K_S.gguf
      max-context-window: 32768
      main-args: [-ctk, q8_0, -ctv, q8_0, -np, "1", -ctxcp, "32"]
```

**rpc-server's cache (`-c`) can fill the disk.** With `-c`, a helper writes to `$LLAMA_CACHE/rpc/` each weight tensor
over 10 MiB that it receives, and nothing ever deletes those files. That behaviour comes from llama.cpp's
`ggml-rpc.cpp`, checked at master `80d05b1`, not at the boards' build. A board now helps any model in the deployment, so
its cache collects a share of each model. Set `-c` only where the disk holds those shares of every model. Also point the
worker's `LLAMA_CACHE` at a directory of its own. (#465 counts model files, not this cache.)

### Upgrading to worker API 0.6.0
1. Upgrade the workers first, then DECK. A 0.6.0 worker reports its link's state, and an older DECK ignores it.
2. An older DECK doesn't know the code `link_down`. So when a worker refuses a split's part for its link, an older DECK
   fails that start and its lease. It keeps no refusal for the worker.
3. DECK reads a status without a link state, from a worker before 0.6.0, as a link that is up.

### Upgrading to worker API 0.5.0
1. Upgrade the workers first, then DECK. A 0.5.0 worker reports its configuration revision, and an older DECK ignores
   it.
2. The revision is a token for the worker's models and its helpers' arguments. It changes only when the worker
   restarts with a changed configuration. DECK compares two revisions for equality only.
3. Suppose a worker refuses a profile's part for its configuration, such as a context over a model's
   `max-context-window`. Fix the configuration and restart the worker. At its next reading of the worker, DECK sees the
   new revision and gives the worker that profile's parts again (D426). DECK doesn't have to restart.
4. A worker before 0.5.0 reports no revision. DECK keeps its refusals until DECK restarts, or until the worker is
   upgraded: a revision that appears is a change too. So an upgrade and a fix to the configuration can share one
   restart.

### Upgrading to worker API 0.4.0
1. Move each model's `helper-args` to `worker.llama-cpp.helper-args`, in the same step as the new worker. A 0.4.0
   worker refuses to start with the old key, and an older worker ignores the new key.
2. Upgrade the workers first, then DECK.
   - If DECK is upgraded first, it starts nothing new on an older worker until that worker is upgraded. The reason is
     that an older worker reports no engines. Instances that already run continue to run.
   - If DECK is upgraded first and places by the workers' reports (#460), it also stops offering every LOCAL profile,
     with a warning for each. So DEALER sees no LOCAL profile until the workers are upgraded.
3. Then remove from each worker's configuration the models whose files the worker doesn't hold, because a helper no
   longer needs them. Only adding a removed model back undoes the removal. The reason is that an older worker refuses
   a helper for a model that it doesn't list.

## Installing it on a board

**Checked on the boards on 2026-12-11:**
- Qwen3.8-27B was split across both boards: a helper on one board, over the SFP+ link, and the main part on the other.
- The model loaded in 96 s, and answered at the main part's address, with the inference key only (16 tokens a
  second).
- Its layers took 9.9 GiB of one board's GPU memory and 11.0 GiB of the other's. `/status` reported what each board
  had left.
- A restart of the worker left the server running, and the worker listed the server again.

The boards run Alpine Linux with OpenRC. This hasn't been tried on them yet.

1. **A Java 21 runtime built for musl:** Alpine's `openjdk21-jre-headless` package, or a Temurin JRE for Alpine. It
   Nobody has checked yet which of the two the boards' repositories carry.
2. **A user of its own,** `deck-worker`, in the `video` and `render` groups. The user owns three directories:
   - `/etc/deck-worker`: the keys and the configuration, which only this user can read;
   - `/var/lib/deck-worker`: the worker's state;
   - `/var/log/deck-worker`: the worker's own log and the servers' logs.
3. **The jar:** `./gradlew :worker:bootJar` builds `worker/build/libs/worker.jar`. Copy it to `/opt/deck-worker/`. The
   boards have neither `scp` nor an SFTP server, so copy it over `ssh`:
   `ssh root@<board> 'cat > /opt/deck-worker/worker.jar' < worker/build/libs/worker.jar`. Then extract the jar, so
   that the JVM can keep an archive of its classes. A jar inside the jar prevents the archive:
   `cd /opt/deck-worker && java -Djarmode=tools -jar worker.jar extract --destination /opt/deck-worker/app`.
4. **An OpenRC service** that runs the worker under `supervise-daemon`, as the boards' llama.cpp services do. The
   JVM's memory is kept small, because it comes out of what the models can use. On a board, it's 98 MB (see "Its
   memory" below).
   ```sh
   #!/sbin/openrc-run
   supervisor=supervise-daemon
   command=/usr/bin/java
   command_args="-Xms8m -Xmx48m -Xmn3m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 -XX:+UseSerialGC
     -XX:TieredStopAtLevel=1 -XX:CompileThresholdScaling=10 -XX:ReservedCodeCacheSize=16m -Xss256k -XX:MaxMetaspaceSize=96m
     -XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=/var/lib/deck-worker/worker.jsa
     -jar /opt/deck-worker/app/worker.jar --spring.config.additional-location=/etc/deck-worker/"
   command_user="deck-worker:deck-worker"
   output_log=/var/log/deck-worker/worker.log
   error_log=/var/log/deck-worker/worker.log
   respawn_delay=10
   respawn_max=5
   respawn_period=600
   depend() { need net; after chronyd ntpd cyan-skillfish-governor-smu; }
   ```
   `supervise-daemon` signals only the worker's own process, so the inference servers keep running when the service
   restarts.

   The JVM writes its class archive (`worker.jsa`) when the service stops, and uses the archive from the next start.
   So restart the service once after each deployment. If the archive is out of date, the JVM rebuilds it, and the
   worker still starts.

   A `launch-prefix` such as `setsid` must replace itself with the server (`exec`), and never fork it. Otherwise the
   worker would watch a process that has already ended.
5. **The models:** each model needs its `max-context-window`. It's the most tokens of context that DECK may ask a main
   instance of the model for. It's the model's own limit, or less, to limit the memory that the model takes.
   - llama.cpp's fit to the board's memory never shrinks a context that it's given. So the worker refuses a start that
     asks for more than the model's `max-context-window`, with a 400 that names `contextWindow`.
   - The worker refuses to start if a model has no `max-context-window`.
   - A model needs no load mode in `main-args`: the worker maps every main instance's file itself (see above). A model
     may set another load mode there, such as `-lm mmap+mlock`, and the worker then adds none.
   - A load mode without a map (`none`, `mlock`, `dio`, or `auto` on a board) loads faster. Use it only for a model
     whose tensors on the CPU are small: for one with a large table there, such as Qwen4, it brings back #462.

### Its memory

These figures were measured on a board on 2026-12-11, after a few calls of each kind, with the JVM's native memory
tracking:

| Setup | Resident memory |
|---|---|
| `-Xmx96m` alone (the first try) | 191 MB. The JVM's default starting heap is larger than the cap, so the whole heap is committed at once |
| A heap that starts at 8 MiB, grows to 48 MiB at most and gives memory back; C1 only; a 16 MiB code cache; 256 KiB stacks | 137 MB |
| The same, without a bean validator (the worker checks its few request fields itself) | 128 MB: 24 MB of heap, 33 MB of class metadata, 13 MB of symbols, 9 MB of code, and the JVM's shared classes |
| The same, with a readiness probe on `HttpURLConnection` instead of the JDK's `HttpClient`, which loads the whole TLS stack. Also without the Log4j API and Tomcat's WebSocket support | 118 MB |
| The same, with a 3 MiB young generation, later JIT compilation (`CompileThresholdScaling=10`), and an archive of its classes in use (from the second start on) | **98 MB**, of which 74 MB is anonymous. That's the part that competes with the models |

After an expert's measurements, these options weren't used:
- starting Spring's components lazily: it saves 2 MB, but a bad configuration would show only at the first call;
- `-Xint`: it saves 5 MB, but the start is slow and the work much slower;
- excluding Spring auto-configurations: it saves 1 MB, but an upgrade could break the start;
- JDK 25 or 26: no better than JDK 21 with the archive;
- another logger or configuration format: it saves 1–2 MB.

A native image (GraalVM) would bring the memory to an estimated 40–70 MB, but it needs a native build (#203).

A board runs as many servers as its memory allows (D298). The services that start llama.cpp at boot (`rpc-worker` and
`rpc-coordinator`) hold the GPUs' memory and port 50052. So those services must be stopped while the worker manages a
board. Until the local DECK server (#160) replaces those services, v0.5's DECK reaches the boards through them (D385,
D396). So a test of the worker on the boards stops those services only for the test, and starts them again afterwards:
```sh rc-service rpc-coordinator stop   # on the board that answers rc-service rpc-worker stop        # on the other #
... run and test the worker ... rc-service rpc-worker start rc-service rpc-coordinator start ```
