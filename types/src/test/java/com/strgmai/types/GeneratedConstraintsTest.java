package com.strgmai.types;

import static org.assertj.core.api.Assertions.assertThatCode;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import jakarta.validation.Validation;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Every constraint that the generated servers put on a parameter has a validator (D432). OpenAPI Generator copies a
 * schema's pattern, lengths and bounds onto a parameter, even when the parameter's type is a microtype. Bean
 * validation then needs a validator for that microtype, or each request fails with {@code HV000030}. So this test
 * validates every operation of the generated server interfaces, with each argument missing.
 */
class GeneratedConstraintsTest {
    static Stream<Named<Method>> operations() {
        return new ClassFileImporter()
                .importPackages(
                        "com.strgmai.deck.api.server",
                        "com.strgmai.dealer.api.server",
                        "com.strgmai.worker.api.server"
                )
                .stream()
                .filter(JavaClass::isInterface)
                .map(JavaClass::reflect)
                .flatMap(api -> Arrays.stream(api.getDeclaredMethods()))
                .map(operation -> Named.of(
                        operation.getDeclaringClass().getName() + "." + operation.getName(),
                        operation
                ));
    }

    @ParameterizedTest
    @MethodSource("operations")
    void eachConstraintOnAnOperationsParametersHasAValidator(final Method operation) {
        final var api = operation.getDeclaringClass();
        final var anImplementation = Proxy.newProxyInstance(
                api.getClassLoader(),
                new Class<?>[] {api},
                (proxy, method, arguments) -> null
        );
        try (final var validatorFactory = Validation.buildDefaultValidatorFactory()) {
            final var validator = validatorFactory.getValidator().forExecutables();
            assertThatCode(() -> validator.validateParameters(
                    anImplementation,
                    operation,
                    new Object[operation.getParameterCount()]
            )).doesNotThrowAnyException();
        }
    }
}
