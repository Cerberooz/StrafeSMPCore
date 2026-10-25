plugins {
    id("java-library")
    id("com.gradleup.shadow") version "9.6.1"
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.codemc.org/repository/maven-public/")
    maven("https://nexus.bencodez.com/repository/maven-public/")
    maven("https://nexus.scarsz.me/content/groups/public/") { content { includeGroup("com.discordsrv") } }
    maven("https://jitpack.io") { content { includeGroup("com.github.NEZNAMY") } }
}

dependencies {
    testImplementation("org.mockito:mockito-core:5.18.0")
    implementation("org.yaml:snakeyaml:2.2")
    compileOnly("com.fastasyncworldedit:FastAsyncWorldEdit-Core:2.14.3")
    compileOnly("com.fastasyncworldedit:FastAsyncWorldEdit-Bukkit:2.14.3") { isTransitive = false }
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    implementation("com.zaxxer:HikariCP:7.0.2")
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")
    implementation("com.mysql:mysql-connector-j:9.4.0")
    implementation("com.google.code.gson:gson:2.13.2")
    compileOnly("me.clip:placeholderapi:2.11.6")
    compileOnly("net.skinsrestorer:skinsrestorer-api:15.9.3")
    compileOnly("com.bencodez:votingplugin:7.1.1")
    compileOnly("com.github.NEZNAMY:TAB-API:6.1.2")
    compileOnly("com.discordsrv:discordsrv:1.30.1") { isTransitive = false }
}

// Gameplay verification uses Paper/plugin interfaces without packaging them into the plugin.
sourceSets["test"].compileClasspath += sourceSets["main"].compileClasspath
sourceSets["test"].runtimeClasspath += sourceSets["main"].compileClasspath

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://repo.extendedclip.com/content/repositories/placeholderapi/")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(21)
}

tasks.shadowJar {
    relocate("org.yaml.snakeyaml", "cerberooz.cerberooz.strafeSMPCore.libs.snakeyaml")
    archiveClassifier.set("")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    filesMatching("META-INF/LICENSE.txt") {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    }
}

tasks.jar { enabled = false }
// Some compile-only plugin jars bundle an obsolete SnakeYAML. Resolve our declared API first.
tasks.compileJava {
    classpath = files(classpath.filter { it.name.startsWith("snakeyaml-") },
        classpath.filter { !it.name.startsWith("snakeyaml-") })
}
tasks.build { dependsOn(tasks.shadowJar) }

tasks.test {
    // src/test currently contains main-method verification programs, run by the
    // verify* JavaExec tasks below, rather than JUnit/TestNG test cases.
    failOnNoDiscoveredTests = false
}

tasks.register<JavaExec>("verifyMediaStorage") {
    group = "verification"
    description = "Verify Media reward claims, restart recovery, Discord retries and query indexes."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.media.MediaStoreVerification")
}

tasks.register<JavaExec>("verifyRecipeStorage") {
    group = "verification"
    description = "Verify local recipe SQLite persistence and stale editor protection."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.recipes.RecipeStoreVerification")
}
tasks.register<JavaExec>("verifyRecipeAllocation") {
    group = "verification"
    description = "Verify bounded ingredient matching against an exhaustive oracle."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.recipes.RecipeAllocationVerification")
}
tasks.register<JavaExec>("verifyRecipeSchema") {
    group = "verification"
    description = "Verify unsupported recipe schema remains rejected on retries."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.recipes.RecipeSchemaVerification")
}

tasks.register<JavaExec>("verifyMatchRating") {
    group = "verification"
    description = "Verify match rating symmetry, repeat dampening and point bounds."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.MatchRatingVerification")
}

tasks.register<JavaExec>("verifyBattleFlows") {
    group = "verification"
    description = "Exercise actual duel/team queue, roster, cancellation and draw paths with mocked server services."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.battle.BattleFlowVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyBattleScale") {
    group = "verification"
    description = "Measure capped 300-entry matchmaking sweeps with mocked server boundaries."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.battle.BattleFlowVerification")
    args("scale")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyMatchLoot") {
    group = "verification"
    description = "Verify death loot tracking, bounded transfers and restart metadata."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.battle.MatchLootVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyTeamService") {
    group = "verification"
    description = "Verify team mutations, profile snapshots and corrupt chest protection."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.TeamServiceVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyBrewingTracking") {
    group = "verification"
    description = "Verify brewing chunk indexes, deduplication and unload cleanup."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.recipes.BrewingTrackingVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyQueueSettings") {
    group = "verification"
    description = "Verify asynchronous queue configuration persistence and failure handling."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.battle.QueueSettingsVerification")
}

// Run the main-method regression programs in ordinary builds as well.
tasks.register<JavaExec>("verifyArenaMaintenance") {
    group = "verification"
    description = "Verify arena editing, versioned recaptures, failure handling and restart safety."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.battle.ArenaMaintenanceVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyAmethystElytra") {
    group = "verification"
    description = "Verify Amethyst Elytra polling, lockout, reloads and cached combat lookups."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.AmethystElytraVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.check {
    dependsOn("verifyArenaMaintenance", "verifyAmethystElytra", "verifyBattleFlows", "verifyMatchLoot", "verifyTeamService", "verifyBrewingTracking", "verifyQueueSettings", "verifyMatchRating",
        "verifyMediaStorage", "verifyRecipeStorage", "verifyRecipeAllocation", "verifyRecipeSchema")
}
// SQLite's native library cleanup can race between separate verification JVMs on Windows.
tasks.named("verifyRecipeStorage") { mustRunAfter("verifyMediaStorage") }
tasks.named("verifyRecipeSchema") { mustRunAfter("verifyRecipeStorage") }

tasks {
    runServer {
        // Configure the Minecraft version for our task.
        // This is the only required configuration besides applying the plugin.
        // Your plugin's jar (or shadowJar if present) will be used automatically.
        minecraftVersion("1.21.11")
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    processResources {
        if (providers.gradleProperty("privateConfig").orNull == "true") {
            val privateDatabase = layout.projectDirectory.file(".local-build-config/database.yml").asFile
            inputs.file(privateDatabase)
            doLast { privateDatabase.copyTo(destinationDir.resolve("database.yml"), overwrite = true) }
        }
        val props = mapOf("version" to version)
        filesMatching("plugin.yml") {
            expand(props)
        }
        val amethystPack = "assets/Amethyst-Tools-Weapons/Amethyst Tools & Weapons/ResourcePack/assets"
        from("$amethystPack/minecraft/models/ogmydog") {
            include("amethyst_pickaxe.json", "amethyst_sword.json", "amethyst_hoe.json")
            into("custom-items/pack/assets/strafesmpcore/models/item")
            // Texture references need their namespace; unqualified IDs resolve under minecraft.
            filter { line -> line.replace("ogmydog/amethyst_", "strafesmpcore:item/amethyst_") }
        }
        from("$amethystPack/minecraft/textures/ogmydog") {
            include("amethyst_pickaxe.png", "amethyst_sword.png", "amethyst_hoe.png")
            into("custom-items/pack/assets/strafesmpcore/textures/item")
        }
    }
}
