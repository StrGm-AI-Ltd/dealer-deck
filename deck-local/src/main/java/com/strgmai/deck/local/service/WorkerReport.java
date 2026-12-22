package com.strgmai.deck.local.service;

import com.strgmai.deck.local.model.WorkerModelFiles;
import com.strgmai.deck.local.model.WorkerReading;

/**
 * What a worker's program reported in one reading: its real free memory and the engines it runs ({@code reading}), and
 * its models' files ({@code modelFiles}) (D408, D419, D421). A start checks its part against the report it has just
 * read, not against the server's view, which reconciliation may change meanwhile.
 */
record WorkerReport(WorkerReading reading, WorkerModelFiles modelFiles) {}
