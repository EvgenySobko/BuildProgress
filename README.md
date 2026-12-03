# Studio Build Progress

## Installation

Studio Build Progress supports Android Studio `262.*`. Visit the [plugin website](https://evgenysobko.github.io/BuildProgress/) or [download StudioBuildProgress-0.3.4.zip](https://github.com/EvgenySobko/BuildProgress/releases/download/v0.3.4/StudioBuildProgress-0.3.4.zip).

Open **Settings → Plugins → ⚙ → Install Plugin from Disk**, select the downloaded ZIP without extracting it, and restart Studio if prompted. You can enable or hide **Studio Build Progress** from the status bar context menu.

A single indicator replaces the appearance of Android Studio's built-in background task progress bar while a tracked operation is running. The built-in bar returns when the work finishes or the widget is disabled. If the plugin cannot identify the built-in bar's location, it leaves that bar in place and shows one separate indicator.

With one tracked task and at most one task in Studio's native list, the indicator shows its current details. Click its label to open the built-in background task list. When several tracked tasks overlap, the indicator shows **N tracked tasks**. If the plugin tracks one task and Studio lists multiple background tasks, it shows **N background tasks**. Click either summary to open tracked task details. Each tracked task has its own live progress bar and percentage when known, or an animated bar when progress is unknown. Use **Open Studio Processes** to open the full native task list and cancel tasks.

For keyboard access to the built-in list, find **Background Tasks** through **Find Action** or the **Window** menu. Keyboard navigation through the status bar may skip the indicator.

## Screenshots

![Android Studio showing Gradle sync progress in the status bar](docs/images/gradle-sync.png)

Gradle sync progress in the unified indicator.

![Android Studio showing Gradle build progress in the status bar](docs/images/gradle-build.png)

Gradle build progress in the unified indicator.

## What it shows

- **Commit** — built-in checks and code analysis before **Commit** and **Commit and Push** in Studio's standard commit workflow. The percentage comes from the IDE's progress model when available.
- **Push** — checks from the Push dialog, followed by Git. The widget shows Detekt when it recognizes a pre-push hook message, and an approximate transfer percentage when Git provides one. The plugin does not modify hooks or track Git commands run in an external terminal. Push results remain in the built-in Git interface.
- **Build** — Gradle tasks during ordinary **Run** and **Build** actions. The indicator shows completed tasks and the known total, including participating modules and included builds. The total may grow and the percentage may decrease. App installation and launch are not included.
- **Gradle sync** — ordinary background project sync. The indicator shows the current phase when Gradle or Studio reports it. A percentage appears only when counters are available for that phase, and may start over for the next phase. Otherwise, the bar is indeterminate. There is no overall sync percentage.
- **Indexing** — built-in file scanning and indexing, with a percentage from the IDE's progress model when available.

Concurrent tasks keep their own progress in the live list. There is no combined percentage. If a source does not report a measurable amount of work, its task shows the phase without a percentage. Percentages describe work within the corresponding phase. There is no time estimate. When the tracked work finishes, the built-in indicator returns without retaining a final percentage.

During dependency downloads, the indicator shows bytes received and bytes remaining for the active downloads reported by Gradle. A percentage is available when every such download has a known size. Otherwise, it shows how many downloads have unknown sizes, plus the remaining bytes for known sizes, if any. Gradle discovers transitive dependencies as sync proceeds, so the total size of all future downloads is not known in advance. Once the active downloads finish, the indicator returns to showing the sync phase.

## Building from source

Version 0.3.4 requires Android Studio `262.*` because it uses internal IDE APIs. The SDK is taken from `/Applications/Android Studio.app`, and the code targets Java 21.

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew test buildPlugin verifyPluginStructure
```

The built archive is `build/distributions/StudioBuildProgress-0.3.4.zip`. Install it the same way as a published release.

For a different Studio installation, add `-PstudioPath="/path/to/Android Studio.app"` and set `JAVA_HOME` to its JBR. To launch a separate test instance of Studio with the same `JAVA_HOME`, run `./gradlew runIde`.

## Validation

- The build, plugin structure verification, and 17 tests passed against the installed Studio `262.*` SDK, including download progress calculations for known and unknown sizes.
- In an isolated Studio instance, an ordinary **Sync Project with Gradle Files** downloaded 4.19 MB from a local Maven repository for a small Android project. Received bytes increased and remaining bytes decreased. After the download, the indicator returned to showing the Gradle phase.
- For 0.3.0, synthetic inputs in an isolated Studio instance verified replacement of the built-in bar, opening the task list, restoring the built-in bar, and percentages from Commit and Indexing models. This did not cover real commits, project indexing, or Push in a working project.
- Gradle 9.8.1 events were previously verified in a separate project with 401 modules in the main build plus an included build. All 403 tasks were reported both when populating the configuration cache and when reusing it.
