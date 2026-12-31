## Static analysis and CI (SDK-454)

```bash
./gradlew :analytics:lintDebug :analytics-okhttp:lintDebug   # Android Lint; security checks are errors
./gradlew detekt                                              # detekt (config/detekt/detekt.yml)
./gradlew :analytics:updateLintBaseline :analytics-okhttp:updateLintBaseline   # regenerate Lint baselines
./gradlew detektBaseline                                      # regenerate detekt baselines
```

Lint and detekt are configured for `:analytics` and `:analytics-okhttp` only, in the root `build.gradle`
(`subprojects` block); `:app` is not analysed. Existing findings live in each module's `lint-baseline.xml` /
`detekt-baseline.xml`, with the reasons in `docs/security-baseline.md`; add a row there for anything you baseline.
GitHub Actions: `.github/workflows/ci.yml` (build, unit tests, Lint, detekt, demo app) and
`.github/workflows/codeql.yml` (CodeQL `security-extended`), on PRs/pushes to `master` and weekly.
Dependencies : `.github/workflows/dependency-submission.yml` submits the Gradle dependency graph on pushes to
`master` (Dependabot alerts for Gradle need it; `:app` is excluded), and `.github/dependabot.yml` opens monthly update PRs.
Build with JDK 17 (as CI does): AGP 7.4's `jlink` step fails on newer JDKs such as Android Studio's bundled JBR 25.
