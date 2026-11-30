dependencies {
    api("org.springframework.boot:spring-boot-starter-data-jpa")
    api("org.springframework.boot:spring-boot-starter-jdbc")
    api("org.springframework.boot:spring-boot-starter-json")
    api("org.springframework.boot:spring-boot-starter-restclient")
    api("org.springframework.boot:spring-boot-starter-validation")
    api("io.micrometer:micrometer-tracing")
    api("com.networknt:json-schema-validator:3.0.9")

    runtimeOnly("org.postgresql:postgresql")
}
