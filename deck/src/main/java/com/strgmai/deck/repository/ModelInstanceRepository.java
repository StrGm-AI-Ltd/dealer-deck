package com.strgmai.deck.repository;

import com.strgmai.deck.model.ModelInstance;
import com.strgmai.deck.model.ModelInstancePart;
import com.strgmai.deck.model.ModelInstanceState;
import com.strgmai.types.InferenceServerAddress;
import com.strgmai.types.ModelInstanceId;
import com.strgmai.types.ModelProfileId;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The model instances DECK starts on its workers. DECK records each one before it starts it, so it finds them again
 * after a restart, and moves it through its states only as the domain model's state machine allows, and only from the
 * state the caller expects, so two moves can't both succeed.
 */
public interface ModelInstanceRepository {
    /**
     * Records new instance {@code instanceId} of profile {@code profileId} as PLANNED, with its part on each of its
     * workers, and returns it. The caller chooses the id, so it can work with the instance before its record exists. Its
     * parts need exactly one MAIN part, and shares that add up to 1: the database checks both when the transaction
     * commits, once all the parts are in. Inside a caller's transaction, that's the caller's commit, which then fails as a
     * whole, so commit the instance before acting on it, e.g. before asking a worker to start it.
     */
    ModelInstance plan(
            ModelInstanceId instanceId,
            ModelProfileId profileId,
            List<ModelInstancePart> parts,
            Instant at
    );

    /** Instance {@code instanceId}, if DECK has a record of it. */
    Optional<ModelInstance> modelInstance(ModelInstanceId instanceId);

    /** Every instance that hasn't stopped, the oldest first. */
    List<ModelInstance> liveModelInstances();

    /**
     * Forgets instance {@code instanceId} and its parts if it's still PLANNED, as when its lease ends before it starts.
     * False if it isn't PLANNED, or doesn't exist.
     */
    boolean forgetPlannedModelInstance(ModelInstanceId instanceId);

    /**
     * Moves instance {@code instanceId} from {@code from} to {@code to}, if it's still in {@code from}; a STOPPED one
     * records {@code at} as when it stopped. False if it wasn't in {@code from}, e.g. because something else moved it
     * first. Throws if the state machine doesn't allow the move, or for RUNNING, which {@link #markModelInstanceRunning} records.
     */
    boolean changeModelInstanceState(
            ModelInstanceId instanceId,
            ModelInstanceState from,
            ModelInstanceState to,
            Instant at
    );

    /**
     * Records that instance {@code instanceId} is running, with the address its main part answers at, as the worker's
     * program reports it, if it's still STARTING. False if it isn't, e.g. because it's been stopped meanwhile.
     */
    boolean markModelInstanceRunning(
            ModelInstanceId instanceId,
            InferenceServerAddress address
    );

    /** Records that a lease used instance {@code instanceId} at {@code at}. False if it has stopped, or doesn't exist. */
    boolean markModelInstanceUsed(ModelInstanceId instanceId, Instant at);
}
