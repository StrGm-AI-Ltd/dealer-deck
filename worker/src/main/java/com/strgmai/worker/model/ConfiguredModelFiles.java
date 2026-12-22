package com.strgmai.worker.model;

import com.strgmai.types.WorkerModelName;
import com.strgmai.worker.api.model.ModelFileState;

/**
 * A model in the worker's configuration, and the state of its files on the worker's disk. The state is present when
 * every file is there, so a main instance of the model can start here. Otherwise, the state is missing. For a GGUF
 * split into shards, every file means each shard.
 */
public record ConfiguredModelFiles(WorkerModelName modelName, ModelFileState fileState) {}
