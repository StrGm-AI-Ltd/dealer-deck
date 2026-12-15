package com.strgmai.deck.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.strgmai.deck.model.ModelProfile;
import com.strgmai.deck.repository.ModelProfileRepository;
import com.strgmai.types.ModelName;
import com.strgmai.types.ModelProfileId;
import com.strgmai.types.TokenPrices;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** A server that offers nothing at startup warns; one that offers a profile doesn't. */
@ExtendWith(OutputCaptureExtension.class)
class ProfileOfferCheckTest {
    private static final String WARNING = "This DECK server offers no profiles";

    private final ModelProfileRepository modelProfileRepository = mock(
            ModelProfileRepository.class
    );
    private final ProfileOfferCheck profileOfferCheck = new ProfileOfferCheck(
            modelProfileRepository
    );

    @Test
    void aServerThatOffersNothingWarns(final CapturedOutput output) {
        when(modelProfileRepository.profilesOnOffer(any())).thenReturn(List.of());

        profileOfferCheck.run(new DefaultApplicationArguments());

        assertThat(output.getOut()).contains(WARNING);
    }

    @Test
    void aServerThatOffersAProfileDoesnt(final CapturedOutput output) {
        final var small = new ModelProfile(
                new ModelProfileId("small-a"),
                new ModelName("stub/small-a"),
                32768,
                null,
                null,
                new ModelName("stub/small-a"),
                TokenPrices.NONE,
                null
        );
        when(modelProfileRepository.profilesOnOffer(any())).thenReturn(List.of(small));

        profileOfferCheck.run(new DefaultApplicationArguments());

        assertThat(output.getOut()).doesNotContain(WARNING);
    }
}
