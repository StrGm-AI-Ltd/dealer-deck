package com.strgmai.deck.local;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * DECK's LOCAL server, which runs models on its workers' boards, on the web layer the deck module shares with every
 * DECK server. Scheduling runs its reconciliation with the boards.
 */
@SpringBootApplication(scanBasePackages = "com.strgmai.deck")
@ConfigurationPropertiesScan("com.strgmai.deck")
@EnableScheduling
public class DeckLocalApplication {
    public static void main(final String[] args) {
        SpringApplication.run(DeckLocalApplication.class, args);
    }
}
