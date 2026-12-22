package com.strgmai.deck.model;

/** Whether something that DECK holds is in use, or disabled: a migration disables it, and nothing is deleted. */
public enum LifecycleState {
    ACTIVE,
    DISABLED
}
