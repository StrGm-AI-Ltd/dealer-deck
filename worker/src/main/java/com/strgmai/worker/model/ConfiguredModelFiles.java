package com.strgmai.worker.model;

import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.ModelFileState;

/**
 * A model in the worker's configuration, and the state of its files on the worker's disk: present when every file is
 * there, each shard of a GGUF split into shards, so a main instance of it can start here; missing otherwise.
 */
public record ConfiguredModelFiles(WorkerModelName modelName, ModelFileState fileState) {}
