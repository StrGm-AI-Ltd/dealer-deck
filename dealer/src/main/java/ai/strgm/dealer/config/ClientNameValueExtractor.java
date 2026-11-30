package ai.strgm.dealer.config;

import ai.strgm.types.ClientName;
import jakarta.validation.valueextraction.ExtractedValue;
import jakarta.validation.valueextraction.UnwrapByDefault;
import jakarta.validation.valueextraction.ValueExtractor;

/**
 * Lets Bean Validation check a {@link ClientName} by its text. The code generated from the DEALER document puts the
 * document's constraints on a client name parameter ({@code @Pattern}, {@code @Size}), which Bean Validation can only
 * apply to text: without this, it fails on the microtype instead (HV000030). ClientName's constructor checks the same
 * rule. Registered in {@code META-INF/services}, where Bean Validation looks for value extractors.
 */
@UnwrapByDefault
public class ClientNameValueExtractor implements ValueExtractor<@ExtractedValue(type = String.class) ClientName> {

    @Override
    public void extractValues(final ClientName originalValue, final ValueReceiver receiver) {
        receiver.value(null, originalValue.value());
    }
}
