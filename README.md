# InToGitHub

Independent Android starter project for GitHub repository and project management.

## Current status
This is a **starter UI/scaffold**, not a functioning GitHub client yet. Buttons are placeholders. No GitHub sign-in, OAuth token handling, API calls, repository mutation, MGit-compatible Git engine, or file transfer is implemented.

## Build
- Android Gradle Plugin: 8.7.3
- Kotlin: 2.0.21
- Java/Kotlin JVM target: 17
- Minimum Android: API 23
- CI workflow: `.github/workflows/android.yml` runs on pushes to all branches and supports manual dispatch.

Open this folder in Android Studio and run `assembleDebug`. The Gradle wrapper is not included in this starter archive; generate it with a compatible Gradle installation (`gradle wrapper`) or let Android Studio initialize the wrapper.

## Planned implementation
See `REQUIREMENTS.txt` for the agreed feature list and status.
