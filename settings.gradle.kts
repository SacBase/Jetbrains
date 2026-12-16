rootProject.name = "sac-jetbrains"
// The demo recorder (demo/) only joins the build for scripts/record-demo.sh, so `./gradlew
// buildPlugin`, tests and verification never touch it.
if (providers.gradleProperty("sacDemo").isPresent) include("demo")
