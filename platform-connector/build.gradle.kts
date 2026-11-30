dependencies {
    api(project(":platform-core"))

    api("io.github.resilience4j:resilience4j-spring-boot4:2.4.0")
    api("io.github.resilience4j:resilience4j-circuitbreaker:2.4.0")
    api("io.github.resilience4j:resilience4j-retry:2.4.0")
    api("io.github.resilience4j:resilience4j-bulkhead:2.4.0")
}
