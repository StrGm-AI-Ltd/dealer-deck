package com.strgmai.deck.service;

import static java.time.Instant.now;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * At startup, a DECK server that offers no profile says so. Either its deployment's migrations insert none, or none has
 * a price in force. Without this warning, a server upgraded from v0.5 without those migrations would offer nothing,
 * silently.
 */
@Component
public class ProfileOfferCheck implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ProfileOfferCheck.class);

    private final ModelProfileRepository modelProfileRepository;

    public ProfileOfferCheck(final ModelProfileRepository modelProfileRepository) {
        this.modelProfileRepository = modelProfileRepository;
    }

    @Override
    public void run(final ApplicationArguments arguments) {
        if (modelProfileRepository.profilesOnOffer(now()).isEmpty()) {
            log.warn(
                    "This DECK server offers no profiles. Insert them, each with a price in force, with a deployment migration; " + "v0.5's deck.upstream.models and the other upstream keys are no longer read"
            );
        }
    }
}
