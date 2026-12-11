package com.strgmai.deck.exception;

/** The server has no settings: the deployment's own migrations haven't inserted them. */
public class MissingDeckSettingsException extends IllegalStateException {
    public MissingDeckSettingsException() {
        super("This DECK server has no settings. Insert them with a deployment migration, and set "
                + "deck.deployment-migrations.locations (DECK_DEPLOYMENTMIGRATIONS_LOCATIONS) to where it is");
    }
}
