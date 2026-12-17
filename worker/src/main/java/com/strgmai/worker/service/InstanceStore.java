package com.strgmai.worker.service;

import com.strgmai.worker.model.StoredInstance;
import java.util.List;

/** Where the worker keeps its instances between runs, so it finds the inference servers it started again. */
public interface InstanceStore {
    /** The instances the worker kept, or none the first time it runs. */
    List<StoredInstance> load();

    /** Keeps these instances, in place of the ones kept before. */
    void save(List<StoredInstance> instances);
}
