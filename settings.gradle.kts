plugins {
	// Máy chưa có JDK 25 → Gradle tự tải về (toolchain khai báo trong build.gradle.kts).
	id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "ticketing-platform"
