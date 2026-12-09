# EOMM Java backend

This Java 21 and Maven backend packages collection, normalization, and analysis entry points in one JAR.

| Function | Input → output | Implementation scope |
| --- | --- | --- |
| `com.eomm.backend.collect.CollectMatchesHandler` | Collection request → `RawMatchHistory` | Fetch up to the requested number of match records for one player from the selected provider. Keep each record as a raw JSON string. |
| `com.eomm.backend.normalize.NormalizeMatchesHandler` | `RawMatchHistory` → `MatchHistory` | Map the provider fields to match ID, start time in Unix seconds, queue ID, and player outcome. Deduplicate by match ID and order by oldest first. |
| `com.eomm.backend.analyze.AnalyzeMatchesHandler` | `MatchHistory` → analysis result | Report win rates and contributing match IDs after two consecutive losses and after other histories in each queue. |
| `com.eomm.backend.analyze.AnalysisApiHandler` | HTTP API event → HTTP API response | Route `POST /analyses/{type}` to the requested analyzer. |

## Collect and normalize

- **Deadlock** uses the numeric 32-bit Steam account ID as `playerId` and `null` for `platform`. Collection uses the [Deadlock API match-history endpoint](https://api.deadlock-api.com/docs/) and accepts its documented cached history fallback on HTTP 429. Cached history can be incomplete. `DEADLOCK_API_KEY` is optional and is sent as `X-API-KEY` when supplied.
- The collection limit is **1–20 records** per invocation. The collector uses a five-second timeout per HTTP request. Provider credentials are runtime configuration and should be kept out of source control.
- Normalization checks that each row belongs to the requested player, deduplicates identical normalized records by match ID, and sorts the results oldest first. Deadlock groups by `game_mode:match_mode`. Only Deadlock outcomes `1` and `2` are scored as wins and losses.

Example collection event for Deadlock with a placeholder account ID:

```json
{
  "player": {"game": "DEADLOCK", "playerId": "12345678", "platform": null},
  "limit": 10
}
```

## Build

With JDK 21 and Maven available, run from the repository root.

```powershell
mvn -f backend/pom.xml clean package
```

The Maven build runs provider, analyzer, and HTTP adapter tests. The packaged JAR is `backend/target/eomm-backend-0.1.0-SNAPSHOT.jar`.

## Development deployment

The [`eomm-ci` template](../infra/github-deploy.yaml) defines a private artifact bucket and an AWS role that trusts GitHub Actions from this repository's `main` branch. The [`eomm-dev` template](../infra/dev.yaml) defines the IAM-authenticated `/health` and `/analyses/{type}` routes. Both stacks use `us-east-2`.

The hourly **Refresh rolling ranked analyses** workflow also prepares hero purchase totals. It fetches each ranked match page once for all heroes, refreshes the latest three completed hours for late records, and fills missing hours in the background. It backfills 30 days or the current patch, whichever starts earlier. The archive stores aggregate totals by hero, UTC day, and lobby badge. The detail page reads saved dates and fetches missing dates on demand.

Apply the analysis role's purchase archive read permission from [`infra/dev.yaml`](../infra/dev.yaml) before using the saved data in development. The scheduled writer uses the existing GitHub role on `main`. After merging, run **Refresh rolling ranked analyses** to start the backfill without waiting for the next scheduled run.

To release backend code, open the repository's **Actions** tab, select **Deploy EOMM dev**, and choose **Run workflow** on `main`. The workflow builds the JAR, uploads it to a unique S3 key, reviews a CloudFormation code-only change set, and tests the deployed streak endpoint. Its AWS role comes from the GitHub repository variable `EOMM_DEV_DEPLOY_ROLE_ARN`, which holds the `GitHubDeployRoleArn` output from `eomm-ci`. Changes to the infrastructure template are applied separately with a CloudFormation change set.

### Pull request previews

Opening or updating a pull request from a branch in this repository builds a preview in the project's selected Region. The workflow summary and the PR deployment link point to the password-protected dashboard. The same URL appears in the `PreviewUrl` output of the `eomm-preview-pr-<number>` CloudFormation stack. Closing or merging the PR removes its preview stack.

The shared `eomm-preview-ci` stack uses [pr-preview-ci.yaml](../infra/pr-preview-ci.yaml). An operator publishes [pr-preview.yaml](../infra/pr-preview.yaml) to `templates/pr-preview.yaml` in the preview artifact bucket. The GitHub `aws-preview` environment is restricted to `main`. Its `PREVIEW_SETTINGS` variable holds the stack outputs as camel-case keys plus `matchDataBucket`. Its `PREVIEW_AUTH_DIGEST` secret holds the SHA-256 digest of the Base64-encoded preview username and password in `username:password` format. Use a preview-only login. The dashboard can read the published archive and benchmarks.

## Analysis API

The shared `AnalysisApiHandler` consumes API Gateway HTTP API payload format 2.0. Use `POST /analyses/{type}` with a JSON body and a `type` from the following table. The response is JSON. Invalid input receives HTTP `400` and an unknown analysis type receives HTTP `404`.

| Type | Request body | Result |
| --- | --- | --- |
| `streak-outcomes` | The `MatchHistory` returned by normalization, with `player` and `matches`. | Per-queue win rates after two losses and after other histories, with counts and contributing match IDs. |
| `player-lookup` | `{ "steamId": "76561197960265770" }` with a SteamID64, numeric Steam account ID, `[U:1:…]` ID, Steam Community profile link, or custom profile name. | All observed matches dated in the active ranked season, with per-queue streak analysis. An optional `matchId` requests pre-match lobby ranks and teammate luck for one ranked match involving that player. |
| `return-timing` | `matches` with `id`, `startedAtEpochSeconds`, `endedAtEpochSeconds`, and `outcome`. `coverage` lists observation intervals with `startedAtEpochSeconds` and `endedAtEpochSeconds`. Supply the observed matches across queues for one player. Optional `followUpMinutes` accepts 30, 120, or 480 (default). | Return rates after wins and losses, timed from match end, with eligible, returned, and censored counts and evidence IDs. Rates use the selected follow-up horizon. |
| `teammate-luck` | `lobbies` with `matchId`, `queueId`, `teamSize`, optional `afterTwoLosses`, and `teammates` and `opponents` arrays of `{ "wins": 3, "games": 5 }` records. Teammates exclude the focal player. Use prior matches in the same queue. Optional `priorGames` shrinks sparse records toward 50% and defaults to zero. | Per-lobby and per-queue gaps between teammate and opponent historical win rates. Reports excluded lobbies and compares the two streak cohorts when supplied. |
| `lobby-difficulty` | `players`, each with a `playerId` and `matches` containing `id`, `startedAtEpochSeconds`, `patch`, `outcome`, `playerRank`, `teammateRanks`, and `opponentRanks`. Supply one queue and a consistent pre-match rank scale. `teamSize` defaults to 6. | Teammate rank, opponent rank and lobby rank spread after two or more losses. Compares histories within the same player, focal rank, patch and UTC hour of day. |
| `streak-baseline` | `histories` as an array of normalized `MatchHistory` objects. Optional `minimumRunLength` and `simulations` default to 5 and 500. | Observed versus simulated win, loss and alternating runs, preserving each player's scored outcome totals within a queue. |
| `match-shape` | `thresholds` with `stompFromSeconds`, `stompToSeconds`, `stompLeadShare`, `comebackAtSeconds`, `comebackLeadShare`, and `earlyExitCutoffSeconds`. Each `matches` record has `matchId`, `queueId`, `durationSeconds`, optional `winner` (`TEAM0` or `TEAM1`), `checkpoints` with `elapsedSeconds` and both team scores, `expectedTeamSize`, and `team0AbandonSeconds` and `team1AbandonSeconds` arrays. | Sustained leads by the eventual winner, wins after a qualifying deficit, and early exits, with separate denominators and missing-data counts. An abandon time of zero means the player stayed. |
| `patch-comparison` | `patchAtEpochSeconds`, `windowSeconds` on each side of the patch, and `matches` with `id`, `queueId`, `startedAtEpochSeconds`, and available `lobbyRankSpread`, `favoriteWinProbability` (0.5–1), or paired `returnEligible` and `returned` counts. Use the same return horizon on both sides. | Before/after differences by queue, standardized over UTC hours of the week with observations in both periods for that metric. A short window may have no overlap. |
| `session-matchmaking` | `histories` with `playerId` and `matches` containing `matchId`, `startedAtEpochSeconds`, `queueId`, `outcome`, and optional `expectedWinProbability`. Supply `observationStartEpochSeconds`; `longBreakHours` and `sessionGapMinutes` are optional. | Observed win rates and separately covered pre-match win estimates for the first game after a long break and by observed session position. |
| `lobby-patterns` | `players` with `playerId` and `matches` containing `matchId`, `queueId`, `startedAtEpochSeconds`, `outcome`, `expectedOpponentCount`, `opponentAccountIds`, optional `lobbyRankSpread`, and, when verified, `ownPartySize` and `largestOpponentPartySize`. Optional `lookbackMinutes` defaults to 1,440. | Repeat opponents, rank spread and observed results by party-size pairing, queue, and six-hour UTC start band. Uses earlier supplied rosters and reports whether party tags were observed. |

The POST routes accept caller-supplied observations. The ranked Deadlock dashboard runs the same Java analyses in the rolling collector and publishes aggregate results for the browser.

## Open the player lookup locally

Build the backend JAR, then run the following command from the repository root with JDK 21. The server binds to loopback and serves the page at `http://127.0.0.1:8080/`. Pass a port as the last argument if 8080 is already in use.

```powershell
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.web.PlayerLookupApp
```

The page sends the Steam ID to the Java backend, which collects and normalizes available Deadlock matches before calculating streak outcomes. It shows an empty result when the provider has no history and a retry message when the provider is unavailable.

## Open the AWS player lookup preview

In the `eomm-dev` CloudFormation stack in Ohio (`us-east-2`), open the **LookupPreviewUrl** output. Sign in with the shared preview login, then submit a Steam ID. API Gateway serves the page and sends lookup requests to the Java Lambda.

To enable or rotate preview access, supply `LookupPreviewAuthSha256` when updating the stack. Generate a random password with at least 32 bytes of entropy. For a username and password, Base64-encode the UTF-8 text `username:password`, then SHA-256 hash the Base64 text and pass the lowercase hex digest. Share the login privately and keep it out of source control. An empty parameter disables the preview.

## Collect a ranked Deadlock sample

From the repository root, use the packaged JAR with two ISO-8601 UTC timestamps and a new output directory. The start is inclusive and the end is exclusive.

```powershell
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.collect.DeadlockCohortCollector 2026-12-05T01:35:00Z 2026-12-05T01:37:00Z backend/target/ranked-sample
```

The collector accepts windows up to four hours. It requests consecutive ten-minute slices and subdivides any slice that reaches the provider's match cap. It saves the combined provider rows as `raw.json`, deduplicates match IDs, and writes per-player `histories.json`. Unscored matches and matches without 12 distinct players with complete outcomes are excluded. The `manifest.json` records the source, coverage window, requests, counts, and exclusions. It is written last.

`benchmark.json` compares win rates after two observed ranked losses with the rate after other observed ranked histories. Each eligible player-match pair contributes one observation. The benchmark reports both denominators and player counts. When at least 20 players contribute to each group, it includes a 95% percentile interval from resampling whole player histories. That interval captures player-level variation within the sample. Shared matches and missing provider metadata can affect the results, so it does not establish population-wide uncertainty or a matchmaking effect.

To show the rolling presets in the local lookup preview, download the published bundle and pass its path after the server port.

```powershell
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.web.PlayerLookupApp 8080 backend/target/rolling-benchmarks.json
```

The hosted preview reads `cohorts/deadlock/ranked/rolling/snapshots/latest.json` from the private **MatchDataBucket** CloudFormation output. The lookup page reads only the aggregate bundle and loads it independently of player searches.

The hosted **Analysis** tab offers **Last 12 hours**, **Last 24 hours**, **Last 7 days**, and **Since last patch**. The `Refresh rolling ranked analyses` GitHub Actions workflow runs once an hour and uses the most recent full UTC hour that ended at least 90 minutes ago. It saves compressed hourly match batches in private S3, then combines the batches by player before running the analyses. It replaces the four published snapshots together only after the run completes. The patch preset uses a published patch-note timestamp, includes minor updates, and supports up to 30 days without truncating an older patch window.

The first rolling run backfills the missing hours; subsequent runs reuse the cached batches. A failed run leaves the previous published snapshot available and any completed hours can be reused. GitHub can disable schedules on inactive public repositories. The same workflow can be dispatched manually from the repository’s Actions tab.

### Filter the rolling archive

The Deadlock archive offers **Last 12 hours**, **Last 24 hours**, **Last 7 days**, **Since last patch**, and **Custom range**. Custom ranges support minute-level bounds and a patch selector inside the currently published coverage. Streaks, session position, and match-end returns use matches outside the selected dates when the archive has the relevant history or follow-up. Sessions are separated by at least 90 minutes between ranked starts. The protected preview returns aggregate counts. Match rows and rosters stay in S3.

The active range reaches back to the earlier of seven days ago and the current patch, with earlier data for comparisons and recent streak context. Collection uses cached batches for completed UTC hours that ended at least 90 minutes earlier.

The archive publishes compact filter indexes to private S3. Refreshes advance the coverage checkpoint after the referenced match partitions are written. The UI reads the newest successful report and exposes the covered dates.

The aggregate also reports win rates by prior win streak and by match number within an observed ranked session. The session analysis treats a gap of at least 90 minutes between starts as a new session and excludes sessions that may have started before the sample. A third analysis compares how often another observed ranked match starts within 60 minutes after a win versus a loss. It counts only prior matches with the full follow-up window inside the sample. The timer starts at the previous match's start, so it includes time spent playing that match. None of these measures identify how the matchmaker made its decisions.

The **Matchmaking patterns** cards use up to 200 players per preset with at least three scored ranked matches. The collector selects them deterministically, enriches their matches in batches, and includes separate evidence counts on each card. The net-worth timeline uses up to 144 sampled matches per preset and reports rates at the provider's 9- and 15-minute checkpoints. Return timing measures observed ranked starts after the previous match ends, at 30 minutes, 2 hours, and 8 hours. Expected win rates use earlier completed matches with similar pre-match team rank gaps. They are retrospective estimates for the observed sample.

The patch comparison samples up to eight matches per UTC hour on either side, with symmetric windows of up to seven days. It matches UTC hours of the week across both periods and shows unavailable estimates when the observations lack overlap. Party-size rates require verified party data and remain unavailable in this collection. The published snapshot contains aggregates without player or match IDs.

## Streak outcome analysis

`StreakOutcomeAnalyzer` treats each queue as its own sequence and skips `OTHER` results such as remakes. The first two scored matches in each queue establish history. For each later win or loss, the analyzer checks its two immediately preceding scored outcomes. Two losses put it in `afterTwoLosses`. Every other preceding pair puts it in `otherHistories`, the comparison group for that queue.

Each group returns its match count, wins, contributing match IDs, and a win fraction from 0 to 1. Empty groups have a `null` win rate. The top-level figures combine the `afterTwoLosses` groups across all queues. Use the per-queue figures for comparisons, since queue mix can affect the combined rate. These statistics describe the observed history and do not identify the game's matchmaking policy.
