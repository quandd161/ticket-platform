plugins {
	java
	id("org.springframework.boot") version "4.2.1"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "com.ticketing"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		languageVersion = JavaLanguageVersion.of(25)
	}
}

repositories {
	mavenCentral()
}

extra["springModulithVersion"] = "2.2.0"

dependencies {
	implementation("org.springframework.boot:spring-boot-starter-actuator")
	implementation("org.springframework.boot:spring-boot-starter-data-redis")
	implementation("org.springframework.boot:spring-boot-starter-flyway")
	implementation("org.springframework.boot:spring-boot-starter-jdbc")
	implementation("org.springframework.boot:spring-boot-starter-kafka")
	implementation("org.springframework.boot:spring-boot-starter-opentelemetry") {
		exclude(group = "io.micrometer", module = "micrometer-registry-otlp")   // số đo đi qua Prometheus
		exclude(group = "io.opentelemetry", module = "opentelemetry-exporter-sender-okhttp")   // kéo theo cả thư viện Kotlin
	}
	runtimeOnly("io.opentelemetry:opentelemetry-exporter-sender-jdk")
	implementation("net.ttddyy.observation:datasource-micrometer-spring-boot:2.3.1")   // span cho từng câu SQL
	implementation("org.springframework.boot:spring-boot-starter-validation")
	implementation("org.springframework.boot:spring-boot-starter-webmvc")
	implementation("org.flywaydb:flyway-database-postgresql")
	// Chỉ annotation. Phần runtime và đo đạc của Modulith quét mọi class lúc chạy, tốn ~120 MB mỗi JVM; ranh giới module đã có ModularityTests kiểm tra
	implementation("org.springframework.modulith:spring-modulith-api")
	implementation("org.springframework.security:spring-security-crypto")
	implementation("org.springframework.security:spring-security-oauth2-jose")   // chỉ dùng JWT, không bật Spring Security
	implementation("org.apache.kafka:kafka-streams")   // dashboard
	compileOnly("org.rocksdb:rocksdbjni")   // BoundedRocksDb; lúc chạy thì đi theo kafka-streams
	implementation("com.google.zxing:core:3.5.3")   // vẽ mã QR
	runtimeOnly("io.micrometer:micrometer-registry-prometheus")
	runtimeOnly("org.postgresql:postgresql")
	// Cho RedisConnectionConfig; máy khác Linux thì Lettuce tự dùng NIO
	runtimeOnly("io.netty:netty-transport-native-epoll::linux-x86_64")
	runtimeOnly("io.netty:netty-transport-native-epoll::linux-aarch_64")
	testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
	testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
	testImplementation("org.springframework.boot:spring-boot-starter-jdbc-test")
	testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
	testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
	testImplementation("org.apache.kafka:kafka-streams-test-utils")
	testImplementation("org.springframework.boot:spring-boot-testcontainers")
	testImplementation("org.springframework.modulith:spring-modulith-starter-test")
	testImplementation("org.testcontainers:testcontainers-junit-jupiter")
	testImplementation("org.testcontainers:testcontainers-postgresql")
	testImplementation("org.testcontainers:testcontainers-redpanda")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

dependencyManagement {
	imports {
		mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
	}
}

tasks.withType<Test> {
	useJUnitPlatform()
}
