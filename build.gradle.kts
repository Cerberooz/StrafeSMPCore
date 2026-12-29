plugins {
    id("java-library")
    id("com.gradleup.shadow") version "9.6.1"
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://maven.enginehub.org/repo/") {
        content { includeGroup("com.sk89q.worldguard"); includeGroup("com.sk89q.worldguard.worldguard-libs") }
    }
    maven("https://repo.codemc.org/repository/maven-public/")
    maven("https://nexus.bencodez.com/repository/maven-public/")
    maven("https://nexus.scarsz.me/content/groups/public/") { content { includeGroup("com.discordsrv") } }
    maven("https://jitpack.io") { content { includeGroup("com.github.NEZNAMY") } }
}

dependencies {
    testImplementation("org.mockito:mockito-core:5.18.0")
    testRuntimeOnly("org.bstats:bstats-bukkit:3.2.1") // WorldGuard's plugin type references Metrics.
    testRuntimeOnly("com.sk89q.worldguard.worldguard-libs:core:7.0.17")
    implementation("org.yaml:snakeyaml:2.2")
    compileOnly("com.fastasyncworldedit:FastAsyncWorldEdit-Core:2.14.3")
    compileOnly("com.fastasyncworldedit:FastAsyncWorldEdit-Bukkit:2.14.3") { isTransitive = false }
    compileOnly("com.sk89q.worldguard:worldguard-core:7.0.17") { isTransitive = false }
    compileOnly("com.sk89q.worldguard:worldguard-bukkit:7.0.17") { isTransitive = false }
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    implementation("com.zaxxer:HikariCP:7.0.2")
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")
    implementation("com.mysql:mysql-connector-j:9.4.0")
    implementation("com.google.code.gson:gson:2.13.2")
    compileOnly("me.clip:placeholderapi:2.11.6")
    compileOnly("net.skinsrestorer:skinsrestorer-api:15.9.3")
    compileOnly("net.luckperms:api:5.4")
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
// Packaging is fast by default; run `check` explicitly for the complete regression suite.
tasks.build { setDependsOn(listOf(tasks.assemble, tasks.shadowJar)) }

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

tasks.register<JavaExec>("verifyRecipeCommand") {
    group = "verification"
    description = "Verify recipe command removal, reload restoration and command conflicts."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.recipes.RecipeCommandVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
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

tasks.register<JavaExec>("verifyMatchResultIcons") {
    group = "verification"
    description = "Verify standard Unicode result symbols and built-in text fonts."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.message.MatchResultIconsVerification")
}
tasks.check { dependsOn("verifyMatchResultIcons") }

tasks.register<JavaExec>("verifyDeathBarrels") {
    group = "verification"
    description = "Verify stacked death-barrel overflow, item conservation and partial placement failures."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.battle.MatchDeathBarrelsVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyFriendlyFireRegions") {
    group = "verification"
    description = "Verify optional WorldGuard friendly-fire flags, boundaries and failure handling."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.FriendlyFireRegionsVerification")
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

tasks.register<JavaExec>("verifyTeamService") {
    group = "verification"
    description = "Verify team mutations, profile snapshots and corrupt chest protection."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.TeamServiceVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyTeamChat") {
    group = "verification"
    description = "Verify private team/alliance chat routing, toggles, privacy and membership cleanup."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.TeamChatVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyTeamMenus") {
    group = "verification"
    description = "Verify team GUI layout, command actions and capture menu previews."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.TeamMenuVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyTeamBenefits") {
    group = "verification"
    description = "Verify banked team rewards, click claims, restart checkpoints and server-sale-only money boosts."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.TeamBenefitsVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyChatFilter") {
    group = "verification"
    description = "Verify blacklist masking, Unicode offsets, chat events and configuration reload."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.ChatFilterVerification")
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

// Main-method regression programs run through explicit verification tasks or `check`.
tasks.register<JavaExec>("verifyMolerDream") {
    group = "verification"
    description = "Verify permanent mole chambers, protection checks, restart recovery and custom assets."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.MolerDreamVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}
tasks.register<JavaExec>("verifyArenaMaintenance") {
    group = "verification"
    description = "Verify arena editing, versioned recaptures, failure handling and restart safety."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.battle.ArenaMaintenanceVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyCustomItemMaterials") {
    group = "verification"
    description = "Verify material-aware tool mappings, pack merges and unchanged-asset reloads."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.CustomItemMaterialVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyBanItems") {
    group = "verification"
    description = "Verify narrow item whitelist exceptions across Amethyst Elytra wear and appearance changes."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.BanItemsVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyPhysicsHotPaths") {
    group = "verification"
    description = "Verify allocation-free physics lookups preserve arena/chamber boundaries and protection."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.PhysicsHotPathVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.check { dependsOn("verifyPhysicsHotPaths") }

tasks.check { dependsOn("verifyBanItems") }

tasks.register<JavaExec>("verifyAmethystElytra") {
    group = "verification"
    description = "Verify Amethyst Elytra polling, lockout, reloads and cached combat lookups."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.AmethystElytraVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.check {
    dependsOn("verifyCombatBodySpawning")
    dependsOn("verifyRecipeCommand")
    dependsOn("verifyRtpq")
    dependsOn("verifyTeamBenefits")
    dependsOn("verifyTeamMenus")
    dependsOn("verifyRegionPlus")
    dependsOn("verifyCustomItemMaterials")
    dependsOn("verifyManagedPack", "verifyPortalTints", "verifyResourcePackMenu")
    dependsOn("verifyClaimables")
    dependsOn("verifyChatFilter")
    dependsOn("verifyAxir", "verifyLunarTeamView", "verifyCombatBodies")
    dependsOn("verifyMolerDream", "verifyDeathBarrels", "verifyTeamChat", "verifyFriendlyFireRegions")
    dependsOn("verifyArenaMaintenance", "verifyAmethystElytra", "verifyBattleFlows", "verifyTeamService", "verifyBrewingTracking", "verifyQueueSettings", "verifyMatchRating",
        "verifyMediaStorage", "verifyRecipeStorage", "verifyRecipeAllocation", "verifyRecipeSchema")
}

tasks.register<JavaExec>("verifyClaimables") {
    group = "verification"
    description = "Verify claimable values, restart/replay fencing, kit capacity and permanent rank inheritance."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.claimables.ClaimablesVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}
tasks.register<JavaExec>("verifyAxir") {
    group = "verification"
    description = "Verify AXIR durable refunds, restart fencing, exclusions, Discord layout and Java2D images."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.axir.AxirVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading", "-Djava.awt.headless=true")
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
        inputs.property("pluginVersion", project.version.toString())
        val props = mapOf("version" to project.version.toString())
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

 tasks.register<JavaExec>("verifyLunarTeamView") {
    group = "verification"
    description = "Verify Lunar Team View filtering, clearing and optional Apollo transport."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.team.LunarTeamViewVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyCombatBodies") {
    group = "verification"
    description = "Verify combat body durable snapshots and bounded journal cleanup."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodyStoreVerification")
}

tasks.register<JavaExec>("verifyCombatBodySpawning") {
    group = "verification"
    description = "Verify combat mannequin exemptions against WorldGuard's actual spawn listener."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodySpawnVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyManagedPack") {
    group = "verification"
    description = "Verify managed item/block separation, asset reloads, allocation and publication rollback."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.pack.ManagedPackVerification")
    jvmArgs("-Djava.awt.headless=true", "-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyResourcePackMenu") {
    group = "verification"
    description = "Verify manual and automatic pack delivery status, cached loads, retry timeouts and failure reporting."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.ResourcePackMenuVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}

tasks.register<JavaExec>("verifyPortalTints") {
    group = "verification"
    description = "Verify named/hex portal tints, neutral animation export and per-tint model caching."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.module.PortalTintVerification")
    jvmArgs("-Djava.awt.headless=true")
}

tasks.register<JavaExec>("verifyRegionPlus") {
    group = "verification"
    description = "Verify RegionPlus persistence, WorldGuard flags and snapshot-free build decay."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.region.RegionPlusVerification")
}

tasks.register<JavaExec>("verifyRtpq") {
    group = "verification"
    description = "Verify RTPQ marked shapes, marker editing, region exclusions, queues, shared safe landings and configuration."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("cerberooz.cerberooz.strafeSMPCore.rtpq.RtpqVerification")
    jvmArgs("-XX:+EnableDynamicAgentLoading")
}
