// Allowed: @TestConfiguration isn't a test method, so this class isn't a test class
@TestConfiguration
class AllowedTestConfiguration {
    @Bean
    ExecutorService workers() {
        return Executors.newSingleThreadExecutor();
    }
}
