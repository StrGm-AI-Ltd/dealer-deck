# The worker: the program on each board

The worker runs on each machine that runs models, such as a BC-250 board. Only its DECK server calls it, with the
worker's own key, to start, list and stop inference servers. Its API is `api/src/main/resources/static/openapi/worker.yaml`.

- **A main instance** is llama.cpp's `llama-server`. It answers requests at `host:port` with the inference key, which
  it reads from a file (`--api-key-file`).
- **A helper** is llama.cpp's `rpc-server`. It lends a board's GPU to a split model's main instance on another board.
  llama.cpp calls it insecure, so it listens only on the link between the boards (`worker.link.address`).
- **DECK names a model** from the worker's configuration, never a command, so a leaked key can't run anything else.
- **The worker never sets how a model's layers are placed** (D398). It passes no `--tensor-split` or `-ngl`, and refuses
  a model whose arguments do: either one turns llama.cpp's memory fit off, and a board without it can freeze. DECK's
  share of a split model is a plan, recorded and reported as DECK sent it.
- **Its instances outlive it.** It keeps them in a file (`worker.state-file`), with each server's process id and start
  time, and finds them again after it restarts. A server that ended meanwhile is a failed instance.

## Configuration

`src/main/resources/application.yml` has every key, with a BC-250's figures as defaults. A board's own values go in a
file of its own, e.g. `/etc/deck-worker/application.yml`, passed with `--spring.config.additional-location`.

| Key | What it is |
|---|---|
| `worker.key-file` | The worker's own key, which only its DECK server has |
| `worker.inference-key-file` | The key its main instances answer to |
| `worker.host` | The address main instances listen on, and report |
| `worker.link.address`, `worker.link.bytes-per-second` | The link between the boards, where helpers listen, and its speed, measured beforehand |
| `worker.gpu.*` | The GPU memory models can use, its bandwidth and performance, and the files that say how much memory is in use (amdgpu's `mem_info_vram_used` and `mem_info_gtt_used`) |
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
    used-memory-files:
      - /sys/class/drm/card0/device/mem_info_vram_used
      - /sys/class/drm/card0/device/mem_info_gtt_used
  llama-cpp:
    launch-prefix: [setsid]   # so the servers outlive a restart of the worker's service
  models:
    qwen4-35b-a3b:
      file: /models/Qwen4-35B-A3B-UD-Q4_K_M.gguf
      main-args: [--jinja]
```

## Installing it on a board

The boards run Alpine Linux with OpenRC. This hasn't been tried on them yet.

1. **A Java 21 runtime built for musl:** Alpine's `openjdk21-jre-headless` package, or a Temurin JRE for Alpine. Which
   one the boards' repositories carry hasn't been checked yet.
2. **The jar:** `./gradlew :worker:bootJar` builds `worker/build/libs/worker.jar`. Copy it to `/opt/deck-worker/`.
3. **The keys:** `/etc/deck-worker/worker.key` and `inference.key`, readable only by the worker's user.
4. **An OpenRC service** that runs it under `supervise-daemon`, as the boards' llama.cpp services do:
   ```sh
   #!/sbin/openrc-run
   supervisor=supervise-daemon
   command=/usr/bin/java
   command_args="-jar /opt/deck-worker/worker.jar --spring.config.additional-location=/etc/deck-worker/"
   depend() { after networking cyan-skillfish-governor-smu; }
   ```
5. **The GPU:** a board's GPU runs one llama.cpp server at a time, so the services that start llama.cpp at boot
   (`rpc-worker`, `rpc-coordinator`) must not run while the worker manages the board.
