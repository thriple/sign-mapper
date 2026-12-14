# Memap

Android app (Kotlin, Jetpack Compose) for photo measurement markup and, later, AR mapping. Start with:

- `HANDOFF.md`: current status and next steps.
- `INDEX.md`: where every system and file lives.
- `DECISIONS.md`: why things are the way they are. Don't reverse a decision without asking the user.
- `FEATURES.md`: feature list and status.

Build: GitHub Actions only (`.github/workflows/build.yml`); the container can't reach the Android SDK. The pure-Kotlin parts (`measure/`, `geo/`, `export/`) can be tested locally with a small JVM Gradle project pointing at those folders and their test folders. `desktop/` (Memap Desktop) is such a project and builds here: `gradle -p desktop test installDist`.

Keep HANDOFF.md, FEATURES.md, DECISIONS.md and INDEX.md up to date with every change.
