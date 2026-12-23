# Static analysis baseline (SDK-454)

This file records why each group of existing findings was **fixed** or **baselined** when Android Lint,
detekt and CodeQL were added to CI. New findings are not covered by the baselines and fail the build.

Scope: the shipped SDK modules `:analytics` and `:analytics-okhttp`. The demo app `:app` is not analysed:
it is not distributed to customers.

| Tool | Baseline file | Gate |
|---|---|---|
| Android Lint | `analytics/lint-baseline.xml`, `analytics-okhttp/lint-baseline.xml` | `abortOnError`; security checks raised to `error` (see `build.gradle`) |
| detekt 1.23.6 | `analytics/detekt-baseline.xml`, `analytics-okhttp/detekt-baseline.xml` | `maxIssues: 0` (`config/detekt/detekt.yml`) |
| CodeQL (`security-extended`) | none: alerts are triaged in the GitHub Security tab | Code scanning PR check on high/critical |

## Fixed

| Finding | Fix |
|---|---|
| `Utils.generateRandomId()` used `java.util.Random` for session IDs and the global user ID (predictable IDs) | Switched to `java.security.SecureRandom`; also masked the sign bit, since `Math.abs(Long.MIN_VALUE)` stays negative. detekt `ForbiddenImport` now blocks new `java.util.Random` imports. |
| `SampleRateTest` was flaky (100 draws with ±0.1 tolerance ≈ 2 standard errors) | 10,000 draws. |
| `BreadcrumbsManagerTest` used an uninitialised `@Mock` and Mockito's `anyBoolean()` outside stubbing, which also broke `ActivityLifecycleTrackerTest` | Real values / MockK relaxed mock. |

## Baselined: Android Lint

No security-check (`error`-raised) findings exist in the SDK modules, so none are baselined.

| Lint ID | Count | Reason |
|---|---|---|
| `NewApi` (`Iterable#forEach`, `CopyOnWriteArraySet#forEach`, `Map#forEach`, API 24 vs minSdk 21) | 38 | **False positive.** The bundled Lint in AGP 7.4 analyses Kotlin with a 1.7 front end and resolves Kotlin's inline `forEach` as the Java 8 member. Verified with `javap` on all 644 compiled classes: none call `forEach(Consumer)`/`forEach(BiConsumer)`; all use `Iterable.iterator()`. Revisit after the AGP upgrade. |
| `GradleDependency` | 15 | Dependency upgrades are tracked separately; not a security finding by itself. |
| `OldTargetApi` | 2 | Library `targetSdk 31`; upgrade tracked separately (no effect on host apps' targetSdk). |
| `ObsoleteSdkInt`, `InlinedApi`, `ObsoleteLintCustomCheck` | 4 | Code-quality only. |

## Baselined: detekt

| Rule | Count | Reason |
|---|---|---|
| `NewLineAtEndOfFile` | 148 | Formatting only. |
| `TooGenericExceptionCaught`, `SwallowedException`, `EmptyCatchBlock`, `PrintStackTrace` | 39 | Deliberate in most places: the SDK runs inside customer apps and must never crash them, so broad catches around instrumentation are intended (for example the tap handling in `InteractionGestureListener` and `TapTargetResolver`, which runs inside the host app's touch dispatch). New occurrences still fail and need a justification. `PrintStackTrace` call sites should move to `configuration.logger` (follow-up). |
| `GlobalCoroutineUsage` | 3 | Existing fire-and-forget work; moving to an SDK-owned `CoroutineScope` is a follow-up. |
| `EnumNaming`, `VariableNaming`, `ConstructorParameterNaming` | 23 | Names are part of the wire format / public API; renaming would break compatibility. |
| `UnusedPrivateProperty`, `UnusedPrivateMember`, `UnusedParameter`, `MayBeConst`, `EmptyFunctionBlock`, `EmptyDefaultConstructor` | 25 | Code-quality only. |
| `LongParameterList`, `CyclomaticComplexMethod`, `LongMethod`, `LargeClass`, `LoopWithTooManyJumpStatements` | 12 | Complexity of existing code (mainly `Tracker.kt`); refactor tracked separately. |

## Reviewed and accepted (not flagged by a gate)

| Item | Decision |
|---|---|
| `Tracker.kt` logs `BlueTriangleConfiguration.toString()` at init via `android.util.Log.d` | Accepted: contains site ID, session ID and feature flags only (no credentials or user PII). The site ID is public (sent in every beacon). |
| Demo app: `network_config.xml` allows cleartext; `BTTDemoKeyStore` is committed | Accepted: demo app only, not shipped and not analysed. |

## Updating the baselines

Only regenerate a baseline after fixing findings, never to hide new ones. Add a row above for any new
baselined finding.

```bash
./gradlew :analytics:updateLintBaseline :analytics-okhttp:updateLintBaseline
./gradlew detektBaseline
```
