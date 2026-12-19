package com.strgmai.worker.model;

import com.strgmai.types.WorkerModelName;

/**
 * A model in the worker's configuration, and whether every file of it is on the worker's disk: each shard of a GGUF
 * split into shards. Without them, a main instance of it can't start here; a helper still can.
 */
public record ConfiguredModelFiles(WorkerModelName modelName, boolean filesPresent) {}
