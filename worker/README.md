# The worker: the program on each board

The worker runs on each machine that runs models, such as a BC-250 board. Only its DECK server calls it, with the
worker's own key, to start, list and stop inference servers. Its API is `api/src/main/resources/static/openapi/worker.yaml`.

- **A main instance** is llama.cpp's `llama-server`. It answers requests at `host:port` with the inference key, which
  it reads from a file (`--api-key-file`).
- **A helper** is llama.cpp's `rpc-server`. It lends a board's GPU to a split model's main instance on another board.
  llama.cpp calls it insecure, so it listens only on the link between the boards (`worker.link.address`).
- **DECK names a model** from the worker's configuration, never a command, so a leaked key can't run anything else.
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
| `worker.host` | The address main instances listen on, and report |
| `worker.link.address`, `worker.link.bytes-per-second` | The link between the boards, where helpers listen, and its speed, measured beforehand |
| `worker.gpu.*` | The GPU memory models can use, its bandwidth and performance, the files that say how much is in use (amdgpu's `mem_info_vram_used` and `mem_info_gtt_used`), and `/proc/meminfo`, whose `MemAvailable` caps the free memory where the CPU shares it |
| `worker.storage-read-bytes-per-second` | How fast the models' drive reads, measured beforehand |
| `worker.llama-cpp.*` | Where `llama-server` and `rpc-server` are, their libraries' directory, and a prefix for their commands |
| `worker.main-ports`, `worker.helper-ports` | The ports each role's instances take, lowest free first |
| `worker.state-file`, `worker.log-directory` | Where the worker keeps its instances, and each instance's output |
| `worker.readiness-interval`, `worker.probe-timeout`, `worker.stop-grace` | How often a starting instance is asked if it's ready, how long the question may take, and how long a stopping one gets before it's killed |
| `worker.models.<name>.file`, `.main-args`, `.helper-args` | The models it may run, by the name DECK uses, with their extra arguments |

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
  models:
    qwen4-35b-a3b:
      file: /models/Qwen4-35B-A3B-UD-Q4_K_M.gguf
      main-args: [--jinja, -lm, mmap]
    "[qwen3.8-27b]":            # a name with a dot goes in brackets, or Spring reads the dot as a nested key
      file: /models/Qwen3.8-27B-Q5_K_S.gguf
      main-args: [-ctk, q8_0, -ctv, q8_0, -np, "1", -ctxcp, "32"]
      helper-args: [-c]
```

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
   `ssh root@<board> 'cat > /opt/deck-worker/worker.jar' < worker/build/libs/worker.jar`.
4. **An OpenRC service** that runs it under `supervise-daemon`, as the boards' llama.cpp services do. The JVM's memory
   is kept small, since it comes out of what the models can use (see "Its memory" below).
   ```sh
   #!/sbin/openrc-run
   supervisor=supervise-daemon
   command=/usr/bin/java
   command_args="-Xms8m -Xmx48m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 -XX:+UseSerialGC
     -XX:TieredStopAtLevel=1 -XX:ReservedCodeCacheSize=16m -Xss256k -XX:MaxMetaspaceSize=96m
     -jar /opt/deck-worker/worker.jar --spring.config.additional-location=/etc/deck-worker/"
   command_user="deck-worker:deck-worker"
   output_log=/var/log/deck-worker/worker.log
   error_log=/var/log/deck-worker/worker.log
   respawn_delay=10
   respawn_max=5
   respawn_period=600
   depend() { need net; after chronyd ntpd cyan-skillfish-governor-smu; }
   ```
   `supervise-daemon` signals only the worker's own process, so the inference servers outlive a restart of the
   service. A `launch-prefix` such as `setsid` must replace itself with the server (`exec`), never fork it, or the
   worker would watch a process that has already ended.
5. **The models:** a split model needs its loading mode in `main-args`, e.g. Qwen4-35B-A3B's `-lm mmap`, without which
   llama.cpp copies its n-gram table into memory and the board runs out.

### Its memory

Measured on a board on 2026-12-11, after a few calls of each kind, with the JVM's native memory tracking:

| Setup | Resident memory |
|---|---|
| `-Xmx96m` alone (the first try) | 191 MB: the whole heap is committed at once, since the JVM's default starting heap is larger than the cap |
| A heap that starts at 8 MiB, grows to 48 MiB at most and gives memory back; C1 only; a 16 MiB code cache; 256 KiB stacks | 137 MB |
| The same, without a bean validator (the worker checks its few request fields itself) | 128 MB: 24 MB of heap, 33 MB of class metadata, 13 MB of symbols, 9 MB of code, and the JVM's shared classes |

Starting Spring's components lazily saved another 2 MB, within the noise, and would hide a bad configuration until the
first call, so it isn't used. A native image (GraalVM) would bring it to an estimated 40–70 MB, at the cost of a
native build (#203).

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
