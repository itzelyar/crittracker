Crit Tracker - Fabric 26.2 client mod (UNTESTED source project)

Needs: JDK 25 and Gradle (or copy gradlew + gradle/ folder from a Fabric 26.2 template project).

Build:   gradle build        (or ./gradlew build)
Output:  build/libs/crittracker-1.0.0.jar   (not the -sources jar)
Install: put that jar + Fabric API (26.2) in your mods folder, with Fabric Loader 0.19.3+.

If the build fails, the safest fix is: generate a project at fabricmc.net/develop/template
(Minecraft 26.2), then copy only src/ from this folder into it.
