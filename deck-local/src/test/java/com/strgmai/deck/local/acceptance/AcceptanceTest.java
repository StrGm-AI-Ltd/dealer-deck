package com.strgmai.deck.local.acceptance;

import static io.cucumber.junit.platform.engine.Constants.GLUE_PROPERTY_NAME;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeEngines;
import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

/** Runs the LOCAL DECK server's stories' scenarios: the feature files beside this package, on Cucumber. */
@Suite
@IncludeEngines("cucumber")
@SelectPackages("com.strgmai.deck.local.acceptance")
@ConfigurationParameter(key = GLUE_PROPERTY_NAME, value = "com.strgmai.deck.local.acceptance")
class AcceptanceTest {}
