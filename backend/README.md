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
- **League of Legends** uses a Riot PUUID as `playerId` and a platform code such as `NA1` or `EUW1`. Collection maps that code to its regional [Match-V5](https://developer.riotgames.com/apis#match-v5) host and uses the `RIOT_API_KEY` environment variable for `X-Riot-Token`. Each collection makes one match-ID request and then one detail request per returned ID. The collector stops on a Riot HTTP 429 and observes `Retry-After` in that handler instance. If invoking across multiple workers, coordinate rate limiting with the caller or scheduler.
- The collection limit is **1–20 records** per invocation. The collector uses a five-second timeout per HTTP request. Allow for up to 21 sequential requests when configuring a Lambda timeout for Riot collection. Provider credentials are runtime configuration and should be kept out of source control.
- Normalization checks that each row belongs to the requested player, deduplicates identical normalized records by match ID, and sorts the results oldest first. Riot queue IDs are stringified and Deadlock groups by `game_mode:match_mode`. Only Deadlock outcomes `1` and `2` are scored as wins and losses. Riot records with the remake flag are classified as `OTHER`.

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

To release backend code, open the repository's **Actions** tab, select **Deploy EOMM dev**, and choose **Run workflow** on `main`. The workflow builds the JAR, uploads it to a unique S3 key, reviews a CloudFormation code-only change set, and tests the deployed streak endpoint. Its AWS role comes from the GitHub repository variable `EOMM_DEV_DEPLOY_ROLE_ARN`, which holds the `GitHubDeployRoleArn` output from `eomm-ci`. Changes to the infrastructure template are applied separately with a CloudFormation change set.

## Analysis API

The shared `AnalysisApiHandler` consumes API Gateway HTTP API payload format 2.0. Use `POST /analyses/{type}` with a JSON body and a `type` from the following table. The response is JSON. Invalid input receives HTTP `400` and an unknown analysis type receives HTTP `404`.

| Type | Request body | Result |
| --- | --- | --- |
| `streak-outcomes` | The `MatchHistory` returned by normalization, with `player` and `matches`. | Per-queue win rates after two losses and after other histories, with counts and contributing match IDs. |
| `player-lookup` | `{ "steamId": "76561197960265770" }` with a SteamID64, numeric Steam account ID, `[U:1:…]` ID, Steam Community profile link, or custom profile name. | Up to 20 recent observed Deadlock matches and their per-queue streak analysis. |
| `return-timing` | `matches` with `id`, `startedAtEpochSeconds`, `endedAtEpochSeconds`, and `outcome`. `coverage` lists observation intervals with `startedAtEpochSeconds` and `endedAtEpochSeconds`. Supply the observed matches across queues for one player. Optional `followUpMinutes` accepts 30, 120, or 480 (default). | Return rates after wins and losses, timed from match end, with eligible, returned, and censored counts and evidence IDs. Rates use the selected follow-up horizon. |
| `teammate-luck` | `lobbies` with `matchId`, `queueId`, `teamSize`, optional `afterTwoLosses`, and `teammates` and `opponents` arrays of `{ "wins": 3, "games": 5 }` records. Teammates exclude the focal player. Use prior matches in the same queue. Optional `priorGames` shrinks sparse records toward 50% and defaults to zero. | Per-lobby and per-queue gaps between teammate and opponent historical win rates. Reports excluded lobbies and compares the two streak cohorts when supplied. |
| `lobby-difficulty` | `players`, each with a `playerId` and `matches` containing `id`, `startedAtEpochSeconds`, `patch`, `outcome`, `playerRank`, `teammateRanks`, and `opponentRanks`. Supply one queue and a consistent pre-match rank scale. `teamSize` defaults to 6 and is 5 for League. | Teammate rank, opponent rank and lobby rank spread after two or more losses. Compares histories within the same player, focal rank, patch and UTC hour of day. |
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

### Filter the rolling archives

Both games share **Last 12 hours**, **Last 24 hours**, **Last 7 days**, **Since last patch**, and **Custom range**. Custom ranges support minute-level bounds and a patch selector inside the currently published coverage. Win rates by prior streak and match-end return rates use observations outside the selected dates when the archive has the relevant history or follow-up. The protected preview returns aggregate counts. Match rows, rosters, and Riot identifiers stay in S3.

The active range reaches back to the earlier of seven days ago and the current patch, with earlier data for comparisons and recent streak context. Deadlock keeps using its cached hourly batches. League's **Refresh League ranked archive** workflow runs twice an hour and can be dispatched manually. It starts with NA Solo/Duo, tracking a fixed panel selected from Bronze through Diamond. The collector adds new matches by ID, revisits the preceding two hours for late records, and extends older coverage by up to a day each run. It timestamps League patch boundaries from the earliest observed match after seeing both versions. Until then, it searches up to 30 days back. Both collectors use completed UTC hours that ended at least 90 minutes earlier. The League UI reports when coverage is still building.

The archive publishes compact filter indexes to private S3. Refreshes advance the coverage checkpoint after the referenced match partitions are written. The UI reads the newest successful report and exposes the covered dates. A Riot development key requires renewal every 24 hours. Scheduled runs read `RIOT_API_KEY` from GitHub Actions.

The aggregate also reports win rates by prior win streak and by match number within an observed ranked session. The session analysis treats a gap of at least 90 minutes between starts as a new session and excludes sessions that may have started before the sample. A third analysis compares how often another observed ranked match starts within 60 minutes after a win versus a loss. It counts only prior matches with the full follow-up window inside the sample. The timer starts at the previous match's start, so it includes time spent playing that match. None of these measures identify how the matchmaker made its decisions.

The **Matchmaking patterns** cards use up to 200 players per preset with at least three scored ranked matches. The collector selects them deterministically, enriches their matches in batches, and includes separate evidence counts on each card. The net-worth timeline uses up to 144 sampled matches per preset and reports rates at the provider's 9- and 15-minute checkpoints. Return timing measures observed ranked starts after the previous match ends, at 30 minutes, 2 hours, and 8 hours. Teammate luck uses up to 10 older, completed matches per roster member and smooths their win rates toward 50%. Expected win rates use earlier completed matches with similar pre-match team rank gaps. They are retrospective estimates for the observed sample.

The patch comparison samples up to eight matches per UTC hour on either side, with symmetric windows of up to seven days. It matches UTC hours of the week across both periods and shows unavailable estimates when the observations lack overlap. Party-size rates require verified party data and remain unavailable in this collection. The published snapshot contains aggregates without player or match IDs.

## Collect a ranked League of Legends sample

Set `RIOT_API_KEY` in the process environment and pass a JSON request to the packaged collector.

```powershell
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.collect.LeagueRankedCollector league-sample-request.json > league-sample.json
```

```json
{
  "platform": "NA1",
  "queueId": 420,
  "startInclusive": 1796083200,
  "endExclusive": 1796169600,
  "seedPuuids": ["replace-with-a-riot-puuid"],
  "matchesPerSeed": 20,
  "maxTimelines": 10
}
```

The collector queries one platform and queue per sample. Use `420` for Ranked Solo/Duo or `440` for Ranked Flex. Times are Unix seconds. Each request accepts up to 20 distinct seeds, up to 99 matches per seed, and up to 50 timeline requests. Each seed adds one Match-V5 listing request, each unique selected match adds one detail request, and each selected timeline adds one request. The collector shares Riot HTTP 429 handling with the existing lookup importer. This is a sample of matches attached to the supplied seeds.

The output includes the normalized sample and `analysisInputs` matching the eight POST request contracts. For patch comparisons, supply `patchAtEpochSeconds` and `patchWindowSeconds` so both sides fit inside the collection window. Match details supply the patch label, win or loss, five-player rosters, and play duration. Remakes and aborted results are unscored. The highest participant play time supplies match end when available, and match-level fields provide a fallback. Team gold uses timeline frames within 10 seconds of the 10- and 15-minute checkpoints. Timeline coverage counts matches with at least one usable checkpoint.

When a seed hits the listing cap, analyses that need its history use the observed suffix after the oldest fetched second. The session input uses the latest covered start shared by the included seeds. Return timing measures starts in the selected queue and needs an observed follow-up window and usable match times. Teammate luck uses earlier completed matches present in the collected sample. The raw JSON contains seed and roster PUUIDs for submitting analysis inputs, so treat it as local working data.

To show a League report in the local preview, generate the aggregate in dashboard mode and pass its path as the third argument to the preview server. Use `-` for the second argument to start without a Deadlock snapshot. The Analysis tab loads the report automatically when you select **League of Legends**.

```powershell
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.collect.LeagueRankedCollector --dashboard league-sample-request.json > league-report.json
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.web.PlayerLookupApp 8080 - league-report.json
```

To collect rank evidence for future matches, create a rank request with one platform, queue, and up to 50 PUUIDs. Capture it periodically with League-V4. Each successful capture writes a separate file in the same directory. Pass that directory as the final argument when generating a dashboard report.

```json
{"platform":"NA1","queueId":420,"puuids":["replace-with-a-riot-puuid"]}
```

```powershell
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.collect.LeagueRankSnapshots league-rank-request.json league-rank-archive
java -cp backend/target/eomm-backend-0.1.0-SNAPSHOT.jar com.eomm.backend.collect.LeagueRankedCollector --dashboard league-sample-request.json league-rank-archive > league-report.json
```

Rank comparisons require snapshots for all ten players in the match's platform and queue. Each player's latest observation must predate the match start and be at most 24 hours old. An unranked observation leaves that player's rank unknown. This collection has no verified party membership, exact abandon times, or pre-match win forecasts. The dashboard reports Riot-flagged remakes separately.

### Run a League pilot on GitHub Actions

Add the Riot key to the repository's Actions secrets under `RIOT_API_KEY`. Run **Collect League ranked pilot** from the Actions tab and pick NA1 or EUW1 and the ranked queue. It samples up to five active players from the first Gold II ladder page, with up to 12 matches per player from the prior seven days and up to eight timelines. This verifies the collector on a small convenience sample.

After a successful run, the workflow publishes the pilot aggregate to the private artifact bucket at `analyses/league/latest.json`. The hosted preview can show it under **Last 7 days** while the rolling League archive is starting. The run summary also links to that run's archived report.

## Streak outcome analysis

`StreakOutcomeAnalyzer` treats each queue as its own sequence and skips `OTHER` results such as remakes. The first two scored matches in each queue establish history. For each later win or loss, the analyzer checks its two immediately preceding scored outcomes. Two losses put it in `afterTwoLosses`. Every other preceding pair puts it in `otherHistories`, the comparison group for that queue.

Each group returns its match count, wins, contributing match IDs, and a win fraction from 0 to 1. Empty groups have a `null` win rate. The top-level figures combine the `afterTwoLosses` groups across all queues. Use the per-queue figures for comparisons, since queue mix can affect the combined rate. These statistics describe the observed history and do not identify the game's matchmaking policy.
