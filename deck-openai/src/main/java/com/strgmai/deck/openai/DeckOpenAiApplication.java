package com.strgmai.deck.openai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * The DECK server backed by an OpenAI-compatible provider, on the web layer that the deck module shares with every DECK
 * server.
 */
@SpringBootApplication(scanBasePackages = "com.strgmai.deck")
@ConfigurationPropertiesScan("com.strgmai.deck")
public class DeckOpenAiApplication {
    public static void main(final String[] args) {
        SpringApplication.run(DeckOpenAiApplication.class, args);
    }
}
