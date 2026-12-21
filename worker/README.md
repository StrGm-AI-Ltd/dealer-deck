# The worker: the program on each board

The worker runs on each machine that runs models, such as a BC-250 board. Only its DECK server calls it, with the
worker's own key, to start, list and stop inference servers. Its API is `api/src/main/resources/static/openapi/worker.yaml`.

- **A main instance** is llama.cpp's `llama-server`. It answers requests at `host:port` with the inference key, which
  it reads from a file (`--api-key-file`).
- **A helper** is llama.cpp's `rpc-server`. It lends a board's GPU to a split model's main instance on another board.
  llama.cpp calls it insecure, so it listens only on the link between the boards (`worker.link.address`).
- **A main instance needs its model's file on this board; a helper doesn't,** since it gets its share of the model over
  the link. `GET /models` lists the configured models, each with the state of its files: `present` when every file is
  on the disk (every shard, for a GGUF split into shards, named by its first shard), `missing` otherwise. The worker
  refuses a main instance whose file is missing with a 409, `code` `model_files_missing`, which a copy of the files
  lifts, and warns at its start of each configured model whose files are missing.
- **A helper is the same program whatever the model** (D421), so the worker's configuration lists only the models it
  runs itself, and a helper starts for any model, with llama.cpp's own `helper-args`. So a configured model whose
  files are `missing` is a mistake to fix: a file deleted, or a model configured before its files were put on the disk.
  `GET /status` reports the inference engines the worker runs (`llama_cpp`); DECK uses one only where its deployment
  authorizes it on the worker too.
- **DECK names a model, never a command:** a main instance's from the worker's configuration, and a helper is the same
  program whatever the model. So a leaked key can't run anything else. A model's name is letters, digits, dots,
  underscores and hyphens, at most 128, since it reaches the logs and the state file.
- **A key the worker doesn't bind stops it at startup,** such as a model's `helper-args` from before 0.4.0, or a
  misspelt one, rather than being ignored.
- **The worker never sets how a model's layers are placed** (D398). It refuses a model whose arguments would, however
  they're spelt (`-ngl`, `--tensor-split`, `--n-cpu-moe`, `-sm` and the like), and keeps llama.cpp's `LLAMA_ARG_*`
  variables out of the servers' environment: any of them turns llama.cpp's memory fit off, every layer then goes on
  the GPU, and a board can freeze. DECK's share of a split model is a plan, recorded and reported as DECK sent it.
- **Its instances outlive it.** It keeps them in a file (`worker.state-file`), with each running server's process id,
  and finds them again after it restarts, but only a process whose command line still names the instance's server and
  port: never another process that took the id later. A server that ended meanwhile is a failed instance.

## Configuration

`src/main/resources/application.yml` has every key, with a BC-250's figures as defaults. A board's own values go in a
file of its own, e.g. `/etc/deck-worker/application.yml`, passed with `--spring.config.additional-location`.

| Key | What it is |
|---|---|
| `worker.key-file` | The worker's own key, which only its DECK server has |
| `worker.inference-key-file` | The key its main instances answer to |
| `worker.host` | The IP address main instances listen on, and report: a literal, never a host name |
| `worker.link.address`, `worker.link.bytes-per-second` | The worker's IP address on the link between the boards, where helpers listen (a literal), and the link's speed, measured beforehand |
| `worker.gpu.*` | The GPU memory models can use, its bandwidth and performance, the files that say how much is in use (amdgpu's `mem_info_vram_used` and `mem_info_gtt_used`), and `/proc/meminfo`, whose `MemAvailable` caps the free memory where the CPU shares it |
| `worker.storage-read-bytes-per-second` | How fast the models' drive reads, measured beforehand |
| `worker.llama-cpp.*` | Where `llama-server` and `rpc-server` are, their libraries' directory, a prefix for their commands, and every helper's extra arguments (`helper-args`) |
| `worker.main-ports`, `worker.helper-ports` | The ports each role's instances take, lowest free first |
| `worker.state-file`, `worker.log-directory` | Where the worker keeps its instances, and each instance's output |
| `worker.readiness-interval`, `worker.probe-timeout`, `worker.stop-grace` | How often a starting instance is asked if it's ready, how long the question may take, and how long a stopping one gets before it's killed |
| `worker.models.<name>.file`, `.max-context-window`, `.main-args` | The models it runs itself, by the name DECK uses, with the most context DECK may ask for and their main instances' extra arguments |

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
      main-args: [--jinja, -lm, mmap]
    "[qwen3.8-27b]":            # a name with a dot goes in brackets, or Spring reads the dot as a nested key
      file: /models/Qwen3.8-27B-Q5_K_S.gguf
      max-context-window: 32768
      main-args: [-ctk, q8_0, -ctv, q8_0, -np, "1", -ctxcp, "32"]
```

**rpc-server's cache (`-c`) costs disk without a bound.** With it, a helper writes each weight tensor it receives over
10 MiB to `$LLAMA_CACHE/rpc/`, and nothing ever deletes those files (llama.cpp's `ggml-rpc.cpp`, checked at master
`80d05b1`, not at the boards' build). A board now helps any model in the deployment, so its cache gathers a share of
each. Set `-c` only where the disk holds all of them, with the worker's `LLAMA_CACHE` pointing at a directory of its
own (#465 counts model files, not this cache).

### Upgrading to worker API 0.4.0
1. Move each model's `helper-args` to `worker.llama-cpp.helper-args`, in the same step as the new worker: a 0.4.0
   worker refuses to start with the old key, and an older one ignores the new key.
2. Upgrade the workers, then DECK. A DECK upgraded first starts nothing new on an older worker, which reports no
   engines, until that worker is upgraded; instances already running carry on. Once DECK places by the workers'
   reports (#460), it also stops offering every LOCAL profile, each with a warning, so DEALER sees none until the
   workers are upgraded.
3. Then remove from each worker's configuration the models whose files it doesn't hold: a helper no longer needs
   them. Removing one is undone only by adding it back, since an older worker refuses a helper of a model it doesn't
   list.

## Installing it on a board

**Checked on the boards on 2026-12-11:** Qwen3.8-27B split across both boards, with a helper on one over the SFP+ link
and the main part on the other, loaded in 96 s and answered at the main part's address, with the inference key only
(16 tokens a second). Its layers took 9.9 GiB of one board's GPU memory and 11.0 GiB of the other's, and `/status`
reported what each board had left. Restarting the worker left the server running, and the worker listed it again.

The boards run Alpine Linux with OpenRC. This hasn't been tried on them yet.

1. **A Java 21 runtime built for musl:** Alpine's `openjdk21-jre-headless` package, or a Temurin JRE for Alpine. Which
   one the boards' repositories carry hasn't been checked yet.
2. **A user of its own,** `deck-worker`, in the `video` and `render` groups, which owns `/etc/deck-worker` (the keys
   and the configuration, readable only by it), `/var/lib/deck-worker` (its state) and `/var/log/deck-worker` (its
   own log and the servers').
3. **The jar:** `./gradlew :worker:bootJar` builds `worker/build/libs/worker.jar`. Copy it to `/opt/deck-worker/`. The
   boards have neither `scp` nor an SFTP server, so copy over `ssh`:
   `ssh root@<board> 'cat > /opt/deck-worker/worker.jar' < worker/build/libs/worker.jar`. Then extract it, so the JVM
   can keep an archive of its classes, which a jar inside the jar prevents:
   `cd /opt/deck-worker && java -Djarmode=tools -jar worker.jar extract --destination /opt/deck-worker/app`.
4. **An OpenRC service** that runs it under `supervise-daemon`, as the boards' llama.cpp services do. The JVM's memory
   is kept small, since it comes out of what the models can use (see "Its memory" below): 98 MB on a board.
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
   `supervise-daemon` signals only the worker's own process, so the inference servers outlive a restart of the
   service. The JVM writes its class archive (`worker.jsa`) when the service stops, and uses it from the next start:
   restart the service once after each deployment. A stale archive is rebuilt, and never stops the worker starting. A `launch-prefix` such as `setsid` must replace itself with the server (`exec`), never fork it, or the
   worker would watch a process that has already ended.
5. **The models:** each needs its `max-context-window`, the most tokens of context DECK may ask a main instance of it
   for: the model's own limit, or less to bound the memory it takes. llama.cpp's fit to the board's memory never shrinks
   a context it's given, so the worker refuses a start that asks for more (a 400 naming `contextWindow`), and refuses to
   start itself when a model has none. A split model needs its loading mode in `main-args`, e.g. Qwen4-35B-A3B's
   `-lm mmap`, without which llama.cpp copies its n-gram table into memory and the board runs out.

### Its memory

Measured on a board on 2026-12-11, after a few calls of each kind, with the JVM's native memory tracking:

| Setup | Resident memory |
|---|---|
| `-Xmx96m` alone (the first try) | 191 MB: the whole heap is committed at once, since the JVM's default starting heap is larger than the cap |
| A heap that starts at 8 MiB, grows to 48 MiB at most and gives memory back; C1 only; a 16 MiB code cache; 256 KiB stacks | 137 MB |
| The same, without a bean validator (the worker checks its few request fields itself) | 128 MB: 24 MB of heap, 33 MB of class metadata, 13 MB of symbols, 9 MB of code, and the JVM's shared classes |
| The same, with a readiness probe on `HttpURLConnection` instead of the JDK's `HttpClient`, which loads the whole TLS stack, and without the Log4j API and Tomcat's WebSocket support | 118 MB |
| The same, with a 3 MiB young generation, later JIT compilation (`CompileThresholdScaling=10`), and an archive of its classes in use (from the second start on) | **98 MB**, of which 74 MB anonymous: what competes with the models |

Not used, after an expert's measurements: starting Spring's components lazily (2 MB, and a bad configuration would
show only at the first call), `-Xint` (5 MB, at a slow start and much slower work), excluding Spring
auto-configurations (1 MB, and an upgrade could break the start), JDK 25 or 26 (no better than JDK 21 with the
archive), and another logger or configuration format (1–2 MB). A native image (GraalVM) would bring it to an estimated
40–70 MB, at the cost of a native build (#203).

A board runs as many servers as its memory allows (D298). The services that start llama.cpp at boot (`rpc-worker`,
`rpc-coordinator`) hold the GPUs' memory and port 50052, so they must be stopped while the worker manages a board.
Until the local DECK server (#160) replaces them, v0.5's DECK reaches the boards through them (D385, D396), so a test
of the worker on the boards stops them for its duration only, and starts them again afterwards:
```sh
rc-service rpc-coordinator stop   # on the board that answers
rc-service rpc-worker stop        # on the other
# ... run and test the worker ...
rc-service rpc-worker start
rc-service rpc-coordinator start
```
