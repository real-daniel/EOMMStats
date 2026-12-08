'use strict';

const form = document.querySelector('#lookup-form');
const input = document.querySelector('#steam-id');
const button = form.querySelector('button');
const status = document.querySelector('#lookup-status');
const error = document.querySelector('#lookup-error');
const results = document.querySelector('#results');
const queueResults = document.querySelector('#queue-results');
const matchRows = document.querySelector('#match-rows');
const sampleDetails = document.querySelector('#sample-details');
const percent = new Intl.NumberFormat(undefined, { style: 'percent', maximumFractionDigits: 1 });
const date = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });
const sampleDate = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium' });
const number = new Intl.NumberFormat();
const points = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2, signDisplay: 'exceptZero' });
const preset = document.querySelector('#sample-preset');
const sampleGame = document.querySelector('#sample-game');
const sampleUpdated = document.querySelector('#sample-updated');
const archiveForm = document.querySelector('#archive-form');
const archiveFrom = document.querySelector('#archive-from');
const archiveTo = document.querySelector('#archive-to');
const archivePatch = document.querySelector('#archive-patch');
const archiveCoverage = document.querySelector('#archive-coverage');
const snapshotPaths = {
  deadlock: 'rolling-benchmarks.json',
  league: 'league-benchmark.json',
};
const snapshots = new Map();
const unavailableSnapshots = new Set();
let refreshTimer;
let snapshotRequest;
let archiveRequest;
let filteredArchive;
let archiveError = '';
let activeView;

const queueNames = new Map([
  ['1:1', 'Standard'], ['1:4', 'Ranked'], ['4:1', 'Street Brawl'],
  ['1:2', 'Private lobby'], ['1:3', 'Co-op bots'], ['1:7', 'Hero Labs'],
  ['1:8', 'New-player placement'],
  ['420', 'Ranked Solo/Duo'], ['440', 'Ranked Flex'],
]);
const outcomeNames = { WIN: 'Win', LOSS: 'Loss', OTHER: 'Unscored' };

function element(tag, text, className) {
  const node = document.createElement(tag);
  if (text !== undefined) node.textContent = text;
  if (className) node.className = className;
  return node;
}

function queueName(id) {
  return queueNames.get(id) ?? `Queue ${id}`;
}

function message(node, text) {
  node.textContent = text;
  node.hidden = !text;
}

function rate(label, data, className, action = 'won') {
  const block = element('div', undefined, `rate ${className}`);
  const display = data.winRate === null ? '—' : percent.format(data.winRate);
  block.append(element('span', label, 'rate-label'), element('strong', display));
  if (data.winRate !== null) {
    const bar = element('progress');
    bar.max = 1;
    bar.value = data.winRate;
    bar.setAttribute('aria-label', label);
    block.append(bar);
  }
  block.append(element('span', `${number.format(data.wins)} of ${number.format(data.matches)} ${action}`, 'count'));
  return block;
}

function showLookup({ history, streakOutcomes, matchLimit }) {
  if (history.matches.length === 0) {
    message(status, `No recent matches were available for Steam account ${history.player.playerId}.`);
    return;
  }

  const groups = new Map();
  const cards = streakOutcomes.queues.map((queue) => {
    for (const id of queue.afterTwoLosses.matchIds) groups.set(id, 'After two losses');
    for (const id of queue.otherHistories.matchIds) groups.set(id, 'Other histories');
    const card = element('article', undefined, 'surface queue-card');
    card.append(element('h3', queueName(queue.queueId)),
      rate('After two losses', queue.afterTwoLosses, 'streak'),
      rate('Other histories', queue.otherHistories, 'comparison'));
    return card;
  });

  const rows = history.matches.toReversed().map((match) => {
    const row = element('tr');
    row.append(element('td', match.id), element('td', date.format(match.startedAtEpochSeconds * 1000)),
      element('td', queueName(match.queueId)), element('td', outcomeNames[match.outcome], `outcome-${match.outcome.toLowerCase()}`),
      element('td', groups.get(match.id) ?? 'Not counted', 'muted'));
    return row;
  });
  queueResults.replaceChildren(...cards);
  matchRows.replaceChildren(...rows);
  const firstPlayed = new Date(history.matches[0].startedAtEpochSeconds * 1000);
  const lastPlayed = new Date(history.matches.at(-1).startedAtEpochSeconds * 1000);
  const sampleRange = sampleDate.formatRange(firstPlayed, lastPlayed);
  sampleDetails.textContent = `Steam account ${history.player.playerId} · ${history.matches.length} of up to ${matchLimit} recent matches · ${sampleRange}`;
  results.hidden = false;
  message(status, `Loaded ${history.matches.length} matches. Results are below.`);
}

function renderBenchmark({ sample, results: benchmark, analyses, matchmaking, game }) {
  const league = game === 'LEAGUE_OF_LEGENDS';
  const dateRange = date.formatRange(new Date(sample.startInclusive), new Date(sample.endExclusive));
  const summary = `${dateRange} · ${number.format(sample.normalizedMatches)} ranked matches · ${number.format(sample.distinctPlayers)}`;
  document.querySelector('#benchmark-sample').textContent = league
    ? `${sample.platform} · ${queueName(sample.queueId)} · ${summary} seed players`
    : `${summary} players`;
  const groups = [
    ['After two losses', benchmark.afterTwoLosses, 'streak'],
    ['Other histories', benchmark.otherHistories, 'comparison'],
  ];
  const cards = groups.map(([label, group, className]) => {
    const card = element('div', undefined, 'surface queue-card');
    card.append(rate(label, { ...group, matches: group.observations }, className));
    card.append(element('p', `${number.format(group.players)} contributing players`, 'method muted'));
    return card;
  });
  document.querySelector('#benchmark-rates').replaceChildren(...cards);
  const interval = benchmark.playerResamplingInterval;
  const gap = benchmark.winRateDifference;
  let detail = 'The sample has too few eligible matches to compare both groups.';
  if (gap !== null) {
    detail = `Win-rate difference: ${points.format(gap * 100)} percentage points.`;
    if (interval) {
      detail += ` Player-resampling interval (95%): ${points.format(interval.lower * 100)} to ${points.format(interval.upper * 100)} points.`;
    }
  }
  document.querySelector('#benchmark-difference').textContent = detail;
  document.querySelector('#benchmark').hidden = false;
  if (benchmark.streakLengths?.length) {
    renderRates('#streak-lengths', '#streak-length-rates', benchmark.streakLengths.map((group) => {
      const label = group.priorLosses === 3 ? '3+ prior losses'
        : `${group.priorLosses} prior ${group.priorLosses === 1 ? 'loss' : 'losses'}`;
      return [label, group];
    }));
  }
  showAdditionalAnalyses(analyses);
  showMatchmaking(matchmaking, league ? sample : null);
}

function renderRates(section, results, groups, action, detail) {
  const cards = groups.map(([label, group]) => {
    const card = element('div', undefined, 'surface queue-card');
    card.append(rate(label, { ...group, matches: group.observations }, 'comparison', action));
    if (detail) card.append(element('p', detail(group), 'method muted'));
    return card;
  });
  document.querySelector(results).replaceChildren(...cards);
  document.querySelector(section).hidden = false;
}

function showAdditionalAnalyses(analyses) {
  if (!analyses) return;
  if (analyses.winStreaks?.streakLengths.length) {
    renderRates('#win-streaks', '#win-streak-rates', analyses.winStreaks.streakLengths.map((group) => {
      const label = group.priorWins === 3 ? '3+ prior wins'
        : `${group.priorWins} prior ${group.priorWins === 1 ? 'win' : 'wins'}`;
      return [label, group];
    }));
  }
  if (analyses.sessionPosition?.positions.length) {
    renderRates('#session-position', '#session-position-rates', analyses.sessionPosition.positions.map((group) =>
      [group.position === 4 ? 'Match 4+' : `Match ${group.position}`, group]));
  }
  if (analyses.nextRankedMatch) {
    const groups = [
      ['Following a win', analyses.nextRankedMatch.afterWin],
      ['Following a loss', analyses.nextRankedMatch.afterLoss],
    ].map(([label, group]) => [label, {
      winRate: group.returnRate, observations: group.eligible, wins: group.returned, censored: group.censored,
    }]);
    renderRates('#next-match', '#next-match-rates', groups, 'started another match',
      (group) => `${number.format(group.censored)} excluded near the end of the sample`);
  }
}

function analysisCard(title, columns, rows, detail) {
  const card = element('article', undefined, 'surface');
  const heading = element('h3', title);
  card.append(heading);
  if (rows.length) {
    const table = element('table');
    table.setAttribute('aria-label', title);
    const header = element('thead');
    const headerRow = element('tr');
    for (const column of columns) {
      const cell = element('th', column);
      cell.scope = 'col';
      headerRow.append(cell);
    }
    header.append(headerRow);
    const body = element('tbody');
    for (const [label, ...values] of rows) {
      const row = element('tr');
      const cell = element('th', label);
      cell.scope = 'row';
      row.append(cell, ...values.map((value) => element('td', value)));
      body.append(row);
    }
    table.append(header, body);
    const wrap = element('div', undefined, 'table-wrap');
    wrap.append(table);
    card.append(wrap);
  } else {
    card.append(element('p', 'Too little data for this sample.', 'method'));
  }
  card.append(element('p', detail, 'method muted'));
  return card;
}

function showMatchmaking(data, leagueSample) {
  const section = document.querySelector('#matchmaking');
  if (!data) {
    document.querySelector('#matchmaking-cards').replaceChildren();
    document.querySelector('#matchmaking-coverage').textContent = 'Waiting for the enriched ranked snapshot.';
    section.hidden = false;
    return;
  }
  const num = (value) => value == null ? '—' : number.format(value);
  const pct = (value) => value == null ? '—' : percent.format(value);
  const pp = (value) => value == null ? '—' : points.format(value * 100) + ' pp';
  const signed = (value) => value == null ? '—' : points.format(value);
  const rate = (events, eligible) => eligible ? pct(events / eligible) + ' (' + num(eligible) + ')' : '—';
  const queue = (result) => result?.queues.find((item) => item.queueId === (leagueSample?.queueId ?? '1:4'));
  const { coverage, lobbyDifficulty, teammateLuck, streakBaseline, returnTiming,
    matchShape, patchComparison, sessionMatchmaking, lobbyPatterns } = data;
  let sample = num(coverage.panelPlayers) + ' sampled players · ' + num(coverage.playerMatches)
    + ' player-matches · ' + num(coverage.completeRosterObservations) + ' with a full roster';
  if (coverage.failedEnrichmentBatches) sample += ' · Some provider requests failed';
  if (leagueSample?.cappedHistories) sample += ' · ' + num(leagueSample.cappedHistories) + ' histories reached the match cap';
  document.querySelector('#matchmaking-coverage').textContent = sample;
  const cards = [];

  cards.push(analysisCard('Lobby difficulty after two losses', ['Rank metric', 'After losses', 'Other', 'Difference'], [
    ['Mean teammate rank', lobbyDifficulty.teammateMeanRank],
    ['Mean opponent rank', lobbyDifficulty.opponentMeanRank],
    ['Lobby rank spread', lobbyDifficulty.lobbyRankSpread],
  ].map(([label, metric]) => [label, num(metric.afterTwoLosses), num(metric.otherHistories), signed(metric.difference)]),
  num(lobbyDifficulty.comparablePlayers) + ' players had comparable observations at the same displayed rank, patch and UTC hour. '
    + (leagueSample ? num(leagueSample.rankedRosterObservations) + ' player-matches had pre-match ranks for the full lobby.'
      : 'One rank sub-tier counts as one step.')));

  const luck = teammateLuck.cohortComparisons[0];
  cards.push(analysisCard('Teammate luck', ['Focal player history', 'Ally − opponent win rate', 'Comparable'], [
    ['All sampled lobbies', pp(teammateLuck.meanWinRateGap), num(teammateLuck.comparableMatches)],
    ['After two losses', pp(luck?.afterTwoLosses.meanWinRateGap), num(luck?.afterTwoLosses.comparableMatches)],
    ['Other histories', pp(luck?.otherHistories.meanWinRateGap), num(luck?.otherHistories.comparableMatches)],
  ], num(teammateLuck.matches) + ' distinct lobbies sampled. Rates use up to 10 earlier completed ranked matches per roster member, with smoothing toward 50%.'));

  const baseline = queue(streakBaseline);
  cards.push(analysisCard('Streaks vs. shuffled outcomes', ['Run type', 'Observed', 'Expected', '95% range'],
    baseline ? [
      ['Win runs', baseline.winRuns], ['Loss runs', baseline.lossRuns], ['Alternating runs', baseline.alternatingRuns],
    ].map(([label, run]) => [label, num(run.observed), num(run.expected),
      run.nullLower95 == null ? '—' : num(run.nullLower95) + '–' + num(run.nullUpper95)]) : [],
    baseline ? 'Runs of ' + streakBaseline.minimumRunLength + '+ matches across ' + num(baseline.eligiblePlayers)
      + ' eligible players. The shuffle preserves each player’s win total.' : 'The shuffle preserves each player’s win total.'));

  cards.push(analysisCard('Return after the match ends', ['Follow-up', 'After a win (n)', 'After a loss (n)'],
    returnTiming.map(({ minutes, afterWin, afterLoss }) => [
      minutes < 60 ? minutes + ' min' : minutes / 60 + ' hr',
      rate(afterWin.returned, afterWin.eligible), rate(afterLoss.returned, afterLoss.eligible),
    ]), 'Counts another observed ranked start. Each rate requires the full follow-up window. '
      + num(coverage.timedPlayers) + ' sampled players had usable match times.'));

  const shape = matchShape.overall;
  const thresholds = matchShape.thresholds;
  const shapeRows = [
    ['Stomp', shape.stomps.rate, shape.stomps.eligibleMatches],
    ['Comeback', shape.comebacks.rate, shape.comebacks.eligibleMatches],
    leagueSample ? ['Remake', leagueSample.normalizedMatches ? leagueSample.remakes / leagueSample.normalizedMatches : null,
      leagueSample.normalizedMatches] : ['Abandon within 5 min', shape.earlyExits.rate, shape.earlyExits.eligibleMatches],
  ];
  const shapeCoverage = leagueSample ? num(leagueSample.usableTimelines) + ' of ' + num(coverage.selectedTimelineMatches)
    + ' requested gold timelines had a usable checkpoint. '
    : num(shape.observedMatches) + ' of ' + num(coverage.selectedTimelineMatches) + ' sampled matches had metadata. ';
  cards.push(analysisCard(leagueSample ? 'Stomps, comebacks and remakes' : 'Stomps, comebacks and early exits',
    ['Outcome', 'Rate', 'Eligible'], shapeRows.map(([label, value, count]) => [label, pct(value), num(count)]),
    shapeCoverage + 'Stomps require a share gap of ' + pct(thresholds.stompLeadShare)
    + ' at ' + thresholds.stompFromSeconds / 60 + ' and ' + thresholds.stompToSeconds / 60
    + ' min. Comebacks are wins after a deficit of ' + pct(thresholds.comebackLeadShare)
    + ' at ' + thresholds.comebackAtSeconds / 60 + ' min.'));

  const patch = queue(patchComparison);
  const patchDates = patchComparison && date.formatRange(new Date(patchComparison.beforeStartInclusive * 1000),
    new Date(patchComparison.afterEndExclusive * 1000));
  cards.push(analysisCard(leagueSample ? 'Before and after the selected patch' : 'Before and after the latest patch',
    ['Metric', 'Before', 'After', 'Change'],
    patch ? [
      ['Lobby rank spread', patch.lobbyRankSpread, num, signed],
      ['Estimated favorite win chance', patch.favoriteWinProbability, pct, pp],
      ['Ranked return within 30 min', patch.returnRate, pct, pp],
    ].map(([label, metric, display, change]) => [
      label, display(metric.before), display(metric.after), change(metric.change),
    ]) : [], patchDates ? patchDates + ' · Compares equal windows using shared UTC weekday and hour. '
      + num(patch?.beforeMatches) + ' sampled before, ' + num(patch?.afterMatches) + ' after.'
      : leagueSample ? 'Include a patch timestamp and equal comparison windows in the collection request.'
        : 'Uses up to seven days on each side when a patch and its surrounding matches are available.'));

  const session = queue(sessionMatchmaking);
  const reference = session ? [
    ['First after a 24 hr break', session.firstAfterLongBreak],
    ['Other matches', session.otherMatches],
    ...session.positions.map(({ position, group }) => ['Session match ' + position + (position === 4 ? '+' : ''), group]),
  ] : [];
  cards.push(analysisCard('First match back and session position', ['Group', 'Win rate (n)', 'Expected (n)'],
    reference.map(([label, group]) => [label, rate(group.wins, group.scoredMatches),
      group.averageExpectedWinProbability == null ? '—'
        : pct(group.averageExpectedWinProbability) + ' (' + num(group.forecastObservations) + ')']),
    'Sessions use a 90-minute gap. ' + (leagueSample ? 'Expected win rates are unavailable in this report. '
      : 'Expected win rates use rank differences and earlier completed matches. ')
      + 'Short windows may lack the lookback to identify a 24-hour break.'));

  const lobby = queue(lobbyPatterns);
  const bands = lobby ? [
    ['All times', lobby.summary],
    ...lobby.utcTimeBands.map(({ fromHourUtc, untilHourUtc, summary }) => [
      String(fromHourUtc).padStart(2, '0') + ':00–' + String(untilHourUtc).padStart(2, '0') + ':00 UTC', summary,
    ]),
  ] : [];
  cards.push(analysisCard('Repeat opponents and party coverage', ['Start time', 'Repeat opponents (n)', 'Rank spread'],
    bands.map(([label, group]) => [label, rate(group.repeatOpponents.assignmentsWithRepeat,
      group.repeatOpponents.eligibleAssignments), num(group.rankSpread.meanRankSpread)]),
  'Rematches use the prior 24 hours of each sampled history. '
    + num(lobbyPatterns.overall.parties.knownPartyAssignments) + ' of ' + num(lobbyPatterns.overall.assignments)
    + ' assignments have verified party size.'));
  document.querySelector('#matchmaking-cards').replaceChildren(...cards);
  section.hidden = false;
}

function selectView() {
  const view = window.location.hash === '#analysis' ? 'analysis' : 'lookup';
  if (view === activeView) return;
  activeView = view;
  for (const link of document.querySelectorAll('[data-view]')) {
    const selected = link.dataset.view === view;
    document.querySelector(`#${link.dataset.view}-view`).hidden = !selected;
    if (selected) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  }
  stopSnapshotRefresh();
  archiveRequest?.abort();
  if (view === 'analysis') {
    renderSelectedPreset();
    getSnapshot();
    if (preset.value === 'custom') loadArchive();
  }
}

function renderSelectedPreset() {
  for (const id of ['benchmark', 'streak-lengths', 'win-streaks', 'session-position', 'next-match', 'matchmaking', 'archive-analysis']) {
    document.getElementById(id).hidden = true;
  }
  const league = sampleGame.value === 'league';
  const report = snapshots.get(sampleGame.value);
  const failed = unavailableSnapshots.has(sampleGame.value);
  if (preset.value === 'custom') {
    document.querySelector('#benchmark-sample').textContent = '';
    sampleUpdated.textContent = '';
    document.querySelector('#archive-analysis').hidden = false;
    renderArchive();
    return;
  }
  if (!report) {
    document.querySelector('#benchmark-sample').textContent = '';
    sampleUpdated.textContent = failed ? 'The ranked snapshot is currently unavailable.' : 'Loading ranked snapshot…';
    return;
  }
  if (league && !report.snapshots) {
    if (preset.value !== '7d') {
      document.querySelector('#benchmark-sample').textContent = 'The League archive is building. A pilot sample is available under Last 7 days.';
      sampleUpdated.textContent = '';
      return;
    }
    sampleUpdated.textContent = report.publishedAt
      ? `Updated ${date.format(new Date(report.publishedAt))} · Refreshes on demand`
      : 'Refreshes on demand';
    renderBenchmark(report);
    return;
  }
  const result = report.snapshots[preset.value];
  const patch = report.patch;
  sampleUpdated.textContent = preset.value === 'patch' && patch
    ? `${patch.title} · ${date.format(new Date(patch.publishedAt))}`
    : `Updated ${date.format(new Date(report.publishedAt))} · ${report.buildingCoverage ? 'Building archive coverage' : 'Rolling archive'}`;
  if (result) {
    renderBenchmark(result);
    return;
  }
  const status = preset.value === 'patch' ? report.patchStatus : null;
  document.querySelector('#benchmark-sample').textContent = status === 'waiting'
    ? 'Waiting for enough data to identify the patch boundary.'
    : status === 'outside-supported-window'
      ? 'This patch is older than the 30-day collection window.'
      : 'There are no published ranked matches for this window yet.';
}

function stopSnapshotRefresh() {
  clearTimeout(refreshTimer);
  snapshotRequest?.abort();
}

async function getSnapshot() {
  const game = sampleGame.value;
  const previous = snapshots.get(game);
  const request = new AbortController();
  snapshotRequest = request;
  try {
    const response = await fetch(snapshotPaths[game], { signal: request.signal });
    if (!response.ok) throw new Error('Snapshot unavailable');
    const report = await response.json();
    if (request.signal.aborted) return;
    const valid = game === 'league'
      ? report?.snapshots || report?.game === 'LEAGUE_OF_LEGENDS' && report.sample && report.results && report.matchmaking
      : report?.snapshots;
    if (!valid) throw new Error('Unexpected snapshot format');
    unavailableSnapshots.delete(game);
    if (!previous || !report.publishedAt || report.publishedAt !== previous.publishedAt) {
      snapshots.set(game, report);
      renderSelectedPreset();
    }
  } catch {
    if (request.signal.aborted) return;
    if (previous) snapshots.set(game, previous);
    else snapshots.delete(game);
    unavailableSnapshots.add(game);
    renderSelectedPreset();
  } finally {
    if (!request.signal.aborted && activeView === 'analysis') {
      refreshTimer = setTimeout(getSnapshot, 60000);
    }
  }
}

preset.addEventListener('change', () => {
  archiveRequest?.abort();
  renderSelectedPreset();
  if (preset.value === 'custom' && !filteredArchive) loadArchive();
});
sampleGame.addEventListener('change', () => {
  stopSnapshotRefresh();
  archiveRequest?.abort();
  filteredArchive = undefined;
  archiveError = '';
  for (const field of [archiveFrom, archiveTo]) {
    field.value = '';
    field.removeAttribute('min');
    field.removeAttribute('max');
  }
  archivePatch.replaceChildren(new Option('All patches', ''));
  renderSelectedPreset();
  getSnapshot();
  if (preset.value === 'custom') loadArchive();
});

function localMinute(seconds) {
  const value = new Date(seconds * 1000);
  return new Date(value.getTime() - value.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
}

async function loadArchive() {
  archiveRequest?.abort();
  const request = new AbortController();
  archiveRequest = request;
  archiveError = '';
  archiveForm.querySelector('button').disabled = true;
  renderArchive();
  try {
    const query = new URLSearchParams({ game: sampleGame.value });
    if (archiveFrom.value) query.set('from', new Date(archiveFrom.value).toISOString());
    if (archiveTo.value) query.set('to', new Date(archiveTo.value).toISOString());
    if (archivePatch.value) query.set('patch', archivePatch.value);
    const response = await fetch('archive-analysis.json?' + query, { signal: request.signal });
    const report = await response.json();
    if (request.signal.aborted) return;
    if (!response.ok) throw new Error(report.error ?? 'The archive is temporarily unavailable.');
    filteredArchive = report;
    const patch = archivePatch.value;
    archivePatch.replaceChildren(new Option('All patches', ''),
      ...report.patches.map(value => new Option(value, value)));
    archivePatch.value = patch;
    for (const field of [archiveFrom, archiveTo]) {
      field.min = localMinute(report.availableFrom);
      field.max = localMinute(report.availableUntil);
    }
    if (!archiveFrom.value) archiveFrom.value = localMinute(report.start);
    if (!archiveTo.value) archiveTo.value = localMinute(report.end);
  } catch (error) {
    if (!request.signal.aborted) archiveError = error.message;
  } finally {
    if (archiveRequest === request) {
      archiveForm.querySelector('button').disabled = false;
      if (!request.signal.aborted) renderArchive();
    }
  }
}

function renderArchive() {
  const output = document.querySelector('#archive-cards');
  const report = filteredArchive;
  if (!report) {
    output.replaceChildren();
    archiveCoverage.textContent = archiveError || 'Loading archived matches…';
    return;
  }
  const range = date.formatRange(new Date(report.start * 1000), new Date(report.end * 1000));
  const coverageRange = date.formatRange(new Date(report.availableFrom * 1000), new Date(report.availableUntil * 1000));
  const context = report.platform ? report.platform + ' · ' + queueName(report.queueId) + ' · ' : '';
  archiveCoverage.textContent = (archiveError ? archiveError + ' Showing the previous result. ' : '')
    + context + range + ' · ' + number.format(report.matches) + ' matches. Archive coverage ' + coverageRange + '.';
  const display = value => value == null ? '—' : percent.format(value);
  const past = (label, value) => [label, display(value.rate), number.format(value.eligible)];
  const afterGames = value => display(value.rate) + ' (' + number.format(value.eligible) + ')';
  output.replaceChildren(
    analysisCard('Win rate after two losses', ['Prior results', 'Win rate', 'Observations'], [
      past('After two losses', report.afterTwoLosses), past('Other histories', report.otherHistories),
    ], 'The selected dates apply to the measured match. Earlier matches in the archive establish the streak.'),
    analysisCard('Win rate by streak length', ['Previous games', 'After losses (n)', 'After wins (n)'],
      report.byLossStreak.map((losses, index) => [
        index === 3 ? '3+' : String(index), afterGames(losses), afterGames(report.byWinStreak[index]),
      ]), 'Each streak uses earlier observed matches from the same queue.'),
    analysisCard('Return after the match ends', ['Follow-up', 'After a win (n)', 'After a loss (n)'],
      report.returnTiming.map(group => [
        group.minutes < 60 ? group.minutes + ' min' : group.minutes / 60 + ' hr',
        afterGames(group.afterWin), afterGames(group.afterLoss),
      ]), 'Counts another observed ranked start. The full follow-up must fit inside the archive.'),
  );
}
archiveForm.addEventListener('submit', event => {
  event.preventDefault();
  loadArchive();
});

window.addEventListener('hashchange', selectView);
selectView();

form.addEventListener('submit', async (event) => {
  event.preventDefault();
  const steamId = input.value.trim();
  message(error, '');
  results.hidden = true;
  if (!steamId) {
    message(status, '');
    message(error, 'Enter a Steam profile URL, custom name, or Steam ID.');
    input.focus();
    return;
  }

  button.disabled = true;
  button.textContent = 'Looking up…';
  message(status, 'Loading Deadlock match history…');
  try {
    const response = await fetch('player-lookup', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ steamId }),
    });
    const payload = await response.json();
    if (!response.ok) {
      message(status, '');
      message(error, payload.error ?? 'Unable to look up this player.');
      return;
    }
    showLookup(payload);
  } catch {
    message(status, '');
    message(error, 'Could not reach the lookup service. Try again in a moment.');
  } finally {
    button.disabled = false;
    button.textContent = 'Look up player';
  }
});
