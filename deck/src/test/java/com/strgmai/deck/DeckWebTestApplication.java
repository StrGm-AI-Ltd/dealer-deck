package com.strgmai.deck;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** The DECK web layer on its own, as both DECK servers assemble it; the tests provide the server. */
@SpringBootApplication
@ConfigurationPropertiesScan("com.strgmai.deck")
public class DeckWebTestApplication {}
