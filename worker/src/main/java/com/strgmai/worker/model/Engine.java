package com.strgmai.worker.model;

/** An inference engine the worker runs (worker.yaml's {@code Engine}). */
public enum Engine {
    /** llama.cpp: {@code llama-server} for a main instance, {@code rpc-server} for a helper. */
    LLAMA_CPP
}
