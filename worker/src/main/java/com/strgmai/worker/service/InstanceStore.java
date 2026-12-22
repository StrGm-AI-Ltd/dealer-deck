package com.strgmai.worker.service;

import com.strgmai.worker.model.StoredInstance;
import java.util.List;

/** Where the worker keeps its instances between runs, so it finds again the inference servers that it started. */
public interface InstanceStore {
    /** The instances that the worker kept, or none the first time that it runs. */
    List<StoredInstance> load();

    /** Keeps these instances, in place of the ones kept before. */
    void save(List<StoredInstance> instances);
}
