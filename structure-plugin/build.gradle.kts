dependencies {
    implementation(project(":structure-api"))
    implementation(project(":structure-moonrise"))
    compileOnly("io.papermc.paper:paper-api:1.21.4-R0.1-SNAPSHOT")
}

tasks.jar {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(project(":structure-api").sourceSets.main.get().output)
    from(project(":structure-moonrise").sourceSets.main.get().output)
}
