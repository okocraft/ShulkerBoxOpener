plugins {
    alias(libs.plugins.paperNms)
}

group = "net.okocraft"
// The version of the jar and of plugin.yml carries the Minecraft version it is built for.
version = "1.2.0-mc${libs.versions.paper.get().replaceAfter(".build", "").removeSuffix(".build")}"

repositories {
    mavenCentral()
}

paperPlugin {
    paper(libs.paper.api)
    jarName = "ShulkerBoxOpener-${project.version}"
}

tests {
    junit(libs.junit.bom)
}

dependencies {
    testImplementation(libs.junit.jupiter)
}

tasks.register<Jar>("serverTestProbeJar") {
    archiveFileName.set("ShulkerBoxOpenerServerProbe.jar")
    destinationDirectory.set(layout.buildDirectory.dir("server-test"))
    from(sourceSets.test.get().output) {
        include("net/okocraft/shulkerboxopener/servertest/**")
    }
    from("server-test/probe-plugin.yml") {
        rename { "plugin.yml" }
    }
}
