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
const historyQueue = document.querySelector('#history-queue');
const historyOutcome = document.querySelector('#history-outcome');
const historyCount = document.querySelector('#history-count');
const percent = new Intl.NumberFormat(undefined, { style: 'percent', maximumFractionDigits: 1 });
const date = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });
const sampleDate = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium' });
const number = new Intl.NumberFormat();
const decimals = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2 });
const points = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2, signDisplay: 'exceptZero' });
const preset = document.querySelector('#sample-preset');
const sampleUpdated = document.querySelector('#sample-updated');
const sampleState = document.querySelector('#benchmark-sample');
const sampleSummary = document.querySelector('#sample-summary');
const archiveForm = document.querySelector('#archive-form');
const archiveSubmit = archiveForm.querySelector('button');
const archiveFrom = document.querySelector('#archive-from');
const archiveTo = document.querySelector('#archive-to');
const archivePatch = document.querySelector('#archive-patch');
const archiveCoverage = document.querySelector('#archive-coverage');
let snapshot;
let snapshotUnavailable = false;
let refreshTimer;
let snapshotRequest;
let archiveRequest;
let filteredArchive;
let filteredPatch;
let archiveError = '';
let activeView;
let activeTopic = 'overview';
let lastPreset = preset.value;
let lookupMatches = [];
const reportLinks = [...document.querySelectorAll('[data-report]')];
const indexMetrics = Object.fromEntries([...document.querySelectorAll('[data-metric]')]
  .map(node => [node.dataset.metric, node]));

const queueNames = new Map([
  ['1:1', 'Standard'], ['1:4', 'Ranked'], ['4:1', 'Street Brawl'],
  ['1:2', 'Private lobby'], ['1:3', 'Co-op bots'], ['1:7', 'Hero Labs'],
  ['1:8', 'New-player placement'],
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

function displayRate(value) {
  return value == null ? '—' : percent.format(value);
}

function setIndexMetric(key, value, label, eligible) {
  const metric = indexMetrics[key];
  message(metric, value == null ? '' : displayRate(value) + ' ' + label);
  if (value != null && eligible != null) {
    metric.append(element('span', number.format(eligible) + ' eligible', 'cell-detail'));
  }
}

function rateBar(value) {
  const bar = element('progress');
  bar.max = 1;
  bar.value = value;
  bar.setAttribute('aria-hidden', 'true');
  return bar;
}

function rateCell(value, observations) {
  const cell = element('div', undefined, observations == null ? 'rate-cell' : undefined);
  if (observations == null && value != null) cell.append(rateBar(value));
  cell.append(element('span', displayRate(value)));
  if (observations != null) {
    cell.append(element('span', number.format(observations) + ' eligible', 'cell-detail'));
  }
  return cell;
}

function renderSummary(metrics, start, end) {
  const entries = [...metrics, ['Match dates', date.formatRange(start, end), 'range-value']];
  sampleSummary.replaceChildren(...entries.map(([label, value, className]) => {
    const item = element('div');
    item.append(element('dt', label), element('dd', value, className));
    return item;
  }));
  sampleSummary.hidden = false;
}

function benchmarkSeries(groups) {
  const series = element('div', undefined, 'benchmark-series');
  for (const [label, group, className] of groups) {
    const row = element('div', undefined, 'series-row ' + className);
    row.append(element('span', label), element('strong', displayRate(group.winRate)));
    const track = element('div', undefined, 'series-track');
    track.setAttribute('aria-hidden', 'true');
    if (group.winRate != null) track.append(rateBar(group.winRate));
    let sample = number.format(group.wins) + ' wins / ' + number.format(group.observations) + ' eligible';
    if (group.players != null) sample += ' · ' + number.format(group.players) + ' players';
    row.append(track, element('span', sample, 'series-count muted small'));
    series.append(row);
  }
  const axis = element('div', undefined, 'series-axis');
  axis.setAttribute('aria-hidden', 'true');
  for (const label of ['0%', '50%', '100%']) axis.append(element('span', label));
  series.append(axis);
  return series;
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
    const card = analysisCard(queueName(queue.queueId), ['Prior results', 'Win rate', 'Wins', 'Eligible'], [
      ['After two losses', queue.afterTwoLosses], ['Other histories', queue.otherHistories],
    ].map(([label, group]) => [label, displayRate(group.winRate), number.format(group.wins), number.format(group.matches)]));
    card.dataset.queue = queue.queueId;
    return card;
  });

  lookupMatches = history.matches.toReversed().map(match => ({ ...match, comparison: groups.get(match.id) }));
  const queues = new Set(lookupMatches.map(match => match.queueId));
  historyQueue.replaceChildren(new Option('All queues', ''), ...[...queues].map(queue => new Option(queueName(queue), queue)));
  historyOutcome.value = '';
  queueResults.replaceChildren(...cards);
  renderHistory();
  const firstPlayed = new Date(history.matches[0].startedAtEpochSeconds * 1000);
  const lastPlayed = new Date(history.matches.at(-1).startedAtEpochSeconds * 1000);
  const sampleRange = sampleDate.formatRange(firstPlayed, lastPlayed);
  sampleDetails.textContent = `Steam account ${history.player.playerId} · ${history.matches.length} of up to ${matchLimit} recent matches · ${sampleRange}`;
  results.hidden = false;
  message(status, `Loaded ${history.matches.length} recent matches.`);
}

function renderHistory() {
  const queue = historyQueue.value;
  const outcome = historyOutcome.value;
  const matches = lookupMatches.filter(match => (!queue || match.queueId === queue) && (!outcome || match.outcome === outcome));
  const rows = matches.map(match => {
    const row = element('tr');
    row.append(element('td', match.id), element('td', date.format(match.startedAtEpochSeconds * 1000)),
      element('td', queueName(match.queueId)), element('td', outcomeNames[match.outcome], `outcome-${match.outcome.toLowerCase()}`),
      element('td', match.comparison ?? '—', 'muted'));
    return row;
  });
  if (!rows.length) {
    const row = element('tr');
    const empty = element('td', 'No recent matches match these filters.', 'muted');
    empty.colSpan = 5;
    row.append(empty);
    rows.push(row);
  }
  matchRows.replaceChildren(...rows);
  historyCount.textContent = `${matches.length} of ${lookupMatches.length} matches`;
  for (const card of queueResults.children) card.hidden = Boolean(queue && card.dataset.queue !== queue);
}

historyQueue.addEventListener('change', renderHistory);
historyOutcome.addEventListener('change', renderHistory);

function renderBenchmark({ sample, results: benchmark, analyses, matchmaking }) {
  message(sampleState, '');
  renderSummary([
    ['Ranked matches', number.format(sample.normalizedMatches)],
    ['Players observed', number.format(sample.distinctPlayers)],
  ], new Date(sample.startInclusive), new Date(sample.endExclusive));
  document.querySelector('#benchmark-rates').replaceChildren(benchmarkSeries([
    ['After two or more losses', benchmark.afterTwoLosses, 'streak'],
    ['Other histories', benchmark.otherHistories, 'comparison'],
  ]));
  const interval = benchmark.playerResamplingInterval;
  const gap = benchmark.winRateDifference;
  const difference = document.querySelector('#benchmark-difference');
  difference.replaceChildren(element('span', 'Win-rate difference', 'muted small'));
  if (gap == null) {
    difference.append(element('p', 'Too few eligible matches to compare both groups.', 'muted small'));
  } else {
    const value = element('strong', points.format(gap * 100));
    value.append(element('span', ' pp', 'unit'));
    difference.append(value);
    if (interval) {
      const limits = points.format(interval.lower * 100) + ' to ' + points.format(interval.upper * 100) + ' pp';
      difference.append(element('p', limits, 'small'),
        element('p', '95% interval from resampling players', 'muted small'));
    }
  }
  document.querySelector('#benchmark').hidden = false;
  const afterThree = benchmark.streakLengths?.find(group => group.priorLosses === 3);
  setIndexMetric('streaks', afterThree?.winRate, 'win rate after 3+ losses', afterThree?.observations);
  if (benchmark.streakLengths?.length) {
    renderRates('#streak-lengths', '#streak-length-rates', benchmark.streakLengths.map(group => [
      group.priorLosses === 3 ? '3+ losses' : group.priorLosses + (group.priorLosses === 1 ? ' loss' : ' losses'), group,
    ]));
  }
  showAdditionalAnalyses(analyses);
  showMatchmaking(matchmaking);
}

function renderRates(section, results, groups, returnRates = false) {
  const panel = document.querySelector(section);
  const columns = returnRates ? ['Prior result', 'Return rate', 'Returned', 'Eligible', 'Excluded']
    : ['Group', 'Win rate', 'Wins', 'Eligible'];
  const rows = groups.map(([label, group]) => {
    const row = [label, rateCell(group.winRate), number.format(group.wins), number.format(group.observations)];
    if (returnRates) row.push(number.format(group.censored));
    return row;
  });
  document.querySelector(results).replaceChildren(dataTable(panel.querySelector('h3').textContent, columns, rows));
  panel.hidden = false;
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
    renderRates('#next-match', '#next-match-rates', groups, true);
  }
}

function dataTable(title, columns, rows) {
  const table = element('table', undefined, 'data-table');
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
    const labelCell = element('th', label);
    labelCell.scope = 'row';
    row.append(labelCell);
    for (const value of values) {
      const cell = element('td');
      if (value instanceof Node) cell.append(value);
      else cell.textContent = value;
      row.append(cell);
    }
    body.append(row);
  }
  table.append(header, body);
  const wrap = element('div', undefined, 'table-wrap');
  wrap.append(table);
  return wrap;
}

function analysisCard(title, columns, rows, detail, topic) {
  const card = element('article', undefined, 'surface report-panel');
  if (topic) card.dataset.topic = topic;
  card.append(element('h3', title));
  if (rows.length) {
    card.append(dataTable(title, columns, rows));
  } else {
    card.append(element('p', 'No eligible observations in this sample.', 'method'));
  }
  if (detail) {
    const method = element('details', undefined, 'method');
    method.append(element('summary', 'Method and coverage'), element('p', detail));
    card.append(method);
  }
  return card;
}

function showMatchmaking(data) {
  const section = document.querySelector('#matchmaking');
  for (const key of ['sessions', 'lobbies', 'matches']) message(indexMetrics[key], '');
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
  const rate = (events, eligible) => rateCell(eligible ? events / eligible : null, eligible);
  const queue = (result) => result?.queues.find((item) => item.queueId === '1:4');
  const { coverage, lobbyDifficulty, teammateLuck, streakBaseline, returnTiming,
    matchShape, patchComparison, sessionMatchmaking, lobbyPatterns } = data;
  const afterLoss = returnTiming.find(group => group.minutes === 30)?.afterLoss;
  const repeats = queue(lobbyPatterns)?.summary.repeatOpponents;
  setIndexMetric('sessions', afterLoss?.eligible ? afterLoss.returned / afterLoss.eligible : null,
    'return within 30 min of a loss', afterLoss?.eligible);
  setIndexMetric('lobbies', repeats?.eligibleAssignments ? repeats.assignmentsWithRepeat / repeats.eligibleAssignments : null,
    'with a repeat opponent', repeats?.eligibleAssignments);
  setIndexMetric('matches', matchShape.overall.stomps.rate, 'stomp rate', matchShape.overall.stomps.eligibleMatches);
  let sample = num(coverage.panelPlayers) + ' sampled players · ' + num(coverage.playerMatches)
    + ' player-matches · ' + num(coverage.completeRosterObservations) + ' with a full roster';
  if (coverage.failedEnrichmentBatches) sample += ' · Some provider requests failed';
  document.querySelector('#matchmaking-coverage').textContent = sample;
  const cards = [];
  const addReport = (topic, title, columns, rows, detail) => cards.push(analysisCard(title, columns, rows, detail, topic));

  addReport('lobbies', 'Lobby difficulty after two losses', ['Rank metric', 'After losses', 'Other', 'Difference'], [
    ['Mean teammate rank', lobbyDifficulty.teammateMeanRank],
    ['Mean opponent rank', lobbyDifficulty.opponentMeanRank],
    ['Lobby rank spread', lobbyDifficulty.lobbyRankSpread],
  ].map(([label, metric]) => [label, metric.afterTwoLosses == null ? '—' : decimals.format(metric.afterTwoLosses),
    metric.otherHistories == null ? '—' : decimals.format(metric.otherHistories), signed(metric.difference)]),
  num(lobbyDifficulty.comparablePlayers) + ' players had comparable observations at the same displayed rank, patch and UTC hour. '
    + 'One rank sub-tier counts as one step.');

  const luck = teammateLuck.cohortComparisons[0];
  addReport('lobbies', 'Teammate luck', ['Prior results', 'Ally − opponent win rate', 'Comparable'], [
    ['All sampled lobbies', pp(teammateLuck.meanWinRateGap), num(teammateLuck.comparableMatches)],
    ['After two losses', pp(luck?.afterTwoLosses.meanWinRateGap), num(luck?.afterTwoLosses.comparableMatches)],
    ['Other histories', pp(luck?.otherHistories.meanWinRateGap), num(luck?.otherHistories.comparableMatches)],
  ], num(teammateLuck.matches) + ' distinct lobbies sampled. Rates use up to 10 earlier completed ranked matches per roster member, with smoothing toward 50%.');

  const baseline = queue(streakBaseline);
  addReport('streaks', 'Streaks vs. shuffled outcomes', ['Run type', 'Observed', 'Expected', '95% range'],
    baseline ? [
      ['Win runs', baseline.winRuns], ['Loss runs', baseline.lossRuns], ['Alternating runs', baseline.alternatingRuns],
    ].map(([label, run]) => [label, num(run.observed), num(run.expected),
      run.nullLower95 == null ? '—' : num(run.nullLower95) + '–' + num(run.nullUpper95)]) : [],
    baseline ? 'Runs of ' + streakBaseline.minimumRunLength + '+ matches across ' + num(baseline.eligiblePlayers)
      + ' eligible players. The shuffle preserves each player’s win total.' : 'The shuffle preserves each player’s win total.');

  addReport('sessions', 'Return after the match ends', ['Follow-up', 'After a win', 'After a loss'],
    returnTiming.map(({ minutes, afterWin, afterLoss }) => [
      minutes < 60 ? minutes + ' min' : minutes / 60 + ' hr',
      rate(afterWin.returned, afterWin.eligible), rate(afterLoss.returned, afterLoss.eligible),
    ]), 'Counts another observed ranked start. Each rate requires the full follow-up window. '
      + num(coverage.timedPlayers) + ' sampled players had usable match times.');

  const shape = matchShape.overall;
  const thresholds = matchShape.thresholds;
  const shapeRows = [
    ['Stomp', shape.stomps.rate, shape.stomps.eligibleMatches],
    ['Comeback', shape.comebacks.rate, shape.comebacks.eligibleMatches],
    ['Abandon within 5 min', shape.earlyExits.rate, shape.earlyExits.eligibleMatches],
  ];
  const shapeCoverage = num(shape.observedMatches) + ' of ' + num(coverage.selectedTimelineMatches)
    + ' sampled matches had metadata. ';
  addReport('matches', 'Stomps, comebacks and early exits',
    ['Outcome', 'Rate', 'Eligible'], shapeRows.map(([label, value, count]) => [label, pct(value), num(count)]),
    shapeCoverage + 'Stomps require a share gap of ' + pct(thresholds.stompLeadShare)
    + ' at ' + thresholds.stompFromSeconds / 60 + ' and ' + thresholds.stompToSeconds / 60
    + ' min. Comebacks are wins after a deficit of ' + pct(thresholds.comebackLeadShare)
    + ' at ' + thresholds.comebackAtSeconds / 60 + ' min.');

  const patch = queue(patchComparison);
  const patchDates = patchComparison && date.formatRange(new Date(patchComparison.beforeStartInclusive * 1000),
    new Date(patchComparison.afterEndExclusive * 1000));
  addReport('matches', 'Before and after the latest patch',
    ['Metric', 'Before', 'After', 'Change'],
    patch ? [
      ['Lobby rank spread', patch.lobbyRankSpread, num, signed],
      ['Estimated favorite win chance', patch.favoriteWinProbability, pct, pp],
      ['Ranked return within 30 min', patch.returnRate, pct, pp],
    ].map(([label, metric, display, change]) => [
      label, display(metric.before), display(metric.after), change(metric.change),
    ]) : [], patchDates ? patchDates + ' · Compares equal windows using shared UTC weekday and hour. '
      + num(patch?.beforeMatches) + ' sampled before, ' + num(patch?.afterMatches) + ' after.'
      : 'Uses up to seven days on each side when a patch and its surrounding matches are available.');

  const session = queue(sessionMatchmaking);
  const reference = session ? [
    ['First after a 24 hr break', session.firstAfterLongBreak],
    ['Other matches', session.otherMatches],
    ...session.positions.map(({ position, group }) => ['Session match ' + position + (position === 4 ? '+' : ''), group]),
  ] : [];
  addReport('sessions', 'First match back and session position', ['Group', 'Win rate', 'Expected'],
    reference.map(([label, group]) => [label, rate(group.wins, group.scoredMatches),
      rateCell(group.averageExpectedWinProbability, group.forecastObservations)]),
    'Sessions use a 90-minute gap. Expected win rates use rank differences and earlier completed matches. '
      + 'Short windows may lack the lookback to identify a 24-hour break.');

  const lobby = queue(lobbyPatterns);
  const bands = lobby ? [
    ['All times', lobby.summary],
    ...lobby.utcTimeBands.map(({ fromHourUtc, untilHourUtc, summary }) => [
      String(fromHourUtc).padStart(2, '0') + ':00–' + String(untilHourUtc).padStart(2, '0') + ':00 UTC', summary,
    ]),
  ] : [];
  addReport('lobbies', 'Repeat opponents and party coverage', ['Start time', 'Repeat opponents', 'Rank spread'],
    bands.map(([label, group]) => [label, rate(group.repeatOpponents.assignmentsWithRepeat,
      group.repeatOpponents.eligibleAssignments), num(group.rankSpread.meanRankSpread)]),
  'Rematches use the prior 24 hours of each sampled history. '
    + num(lobbyPatterns.overall.parties.knownPartyAssignments) + ' of ' + num(lobbyPatterns.overall.assignments)
    + ' assignments have verified party size.');
  document.querySelector('#matchmaking-cards').replaceChildren(...cards);
  section.hidden = false;
}

function selectView() {
  const [viewHash, topic] = window.location.hash.split('/');
  const view = viewHash === '#lookup' ? 'lookup' : 'analysis';
  const previousTopic = activeTopic;
  activeTopic = reportLinks.some(link => link.dataset.report === topic) ? topic : 'overview';
  if (view === activeView) {
    if (view === 'analysis') {
      const fromIndex = document.activeElement?.closest('#report-index');
      applyTopic();
      if (activeTopic !== previousTopic) {
        if (fromIndex) reportLinks.find(link => link.dataset.report === activeTopic).focus({ preventScroll: true });
        window.scrollTo(0, 0);
      }
    }
    return;
  }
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

function applyTopic() {
  const custom = preset.value === 'custom';
  const topic = activeTopic;
  const overview = topic === 'overview';
  const scopeUnavailable = custom && (topic === 'lobbies' || topic === 'matches');
  const selected = reportLinks.find(link => link.dataset.report === topic);
  for (const link of reportLinks) {
    if (link === selected) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  }
  document.getElementById('report-scope').hidden = !scopeUnavailable;
  document.getElementById('archive-analysis').classList.toggle('topic-hidden', scopeUnavailable);
  document.getElementById('benchmark').classList.toggle('topic-hidden', !overview);
  document.getElementById('report-index').hidden = !overview || custom || sampleSummary.hidden;
  for (const panel of document.querySelectorAll('[data-topic]')) {
    panel.classList.toggle('topic-hidden', panel.dataset.topic !== topic);
  }
  const streaks = document.getElementById('analysis-streaks');
  streaks.hidden = !streaks.querySelector('.report-panel:not([hidden], .topic-hidden)');
  document.getElementById('streaks-title').textContent = selected.textContent;
  const matchmaking = document.getElementById('matchmaking');
  document.getElementById('matchmaking-title').textContent = topic === 'lobbies' || topic === 'matches'
    ? selected.textContent : 'Reports using match details';
  const hasData = Boolean(matchmaking.querySelector('article'));
  const usesEnrichment = !overview && !custom && !sampleSummary.hidden;
  matchmaking.classList.toggle('topic-hidden', !usesEnrichment || (hasData && !matchmaking.querySelector('article:not(.topic-hidden)')));
}

function renderSelectedPreset() {
  renderSample();
  applyTopic();
}

function renderSample() {
  for (const id of ['benchmark', 'analysis-streaks', 'streak-lengths', 'win-streaks', 'session-position', 'next-match', 'matchmaking', 'archive-analysis', 'sample-summary']) {
    document.getElementById(id).hidden = true;
  }
  const report = snapshot;
  if (preset.value === 'custom') {
    message(sampleState, '');
    sampleUpdated.textContent = '';
    document.querySelector('#archive-analysis').hidden = false;
    renderArchive();
    return;
  }
  if (!report) {
    message(sampleState, '');
    sampleUpdated.textContent = '';
    message(sampleState, snapshotUnavailable ? 'The ranked snapshot is currently unavailable.' : 'Loading ranked snapshot…');
    return;
  }
  const result = report.snapshots[preset.value];
  const patch = report.patch;
  sampleUpdated.textContent = preset.value === 'patch' && patch
    ? `${patch.title} · ${date.format(new Date(patch.publishedAt))}`
    : `Updated ${date.format(new Date(report.publishedAt))}` + (snapshotUnavailable ? ' · Showing the last available snapshot' : '');
  if (result) {
    renderBenchmark(result);
    return;
  }
  const status = preset.value === 'patch' ? report.patchStatus : null;
  message(sampleState, status === 'waiting'
    ? 'Waiting for enough data to identify the patch boundary.'
    : status === 'outside-supported-window'
      ? 'This patch is older than the 30-day collection window.'
      : 'There are no published ranked matches for this window yet.');
}

function stopSnapshotRefresh() {
  clearTimeout(refreshTimer);
  snapshotRequest?.abort();
}

async function getSnapshot() {
  const request = new AbortController();
  snapshotRequest = request;
  try {
    const response = await fetch('rolling-benchmarks.json', { signal: request.signal });
    if (!response.ok) throw new Error('Snapshot unavailable');
    const report = await response.json();
    if (request.signal.aborted) return;
    if (!report?.snapshots) throw new Error('Unexpected snapshot format');
    const changed = !snapshot || snapshotUnavailable || snapshot.publishedAt !== report.publishedAt;
    snapshot = report;
    snapshotUnavailable = false;
    if (changed) renderSelectedPreset();
  } catch {
    if (request.signal.aborted) return;
    snapshotUnavailable = true;
    renderSelectedPreset();
  } finally {
    if (!request.signal.aborted && activeView === 'analysis') {
      refreshTimer = setTimeout(getSnapshot, 60000);
    }
  }
}

document.getElementById('restore-preset').addEventListener('click', () => {
  preset.value = lastPreset;
  preset.dispatchEvent(new Event('change'));
  preset.focus();
});

preset.addEventListener('change', () => {
  if (preset.value !== 'custom') lastPreset = preset.value;
  archiveRequest?.abort();
  renderSelectedPreset();
  if (preset.value === 'custom' && !filteredArchive) loadArchive();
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
  archiveSubmit.disabled = true;
  renderSelectedPreset();
  try {
    const query = new URLSearchParams();
    if (archiveFrom.value) query.set('from', new Date(archiveFrom.value).toISOString());
    if (archiveTo.value) query.set('to', new Date(archiveTo.value).toISOString());
    if (archivePatch.value) query.set('patch', archivePatch.value);
    const response = await fetch('archive-analysis.json?' + query, { signal: request.signal });
    const report = await response.json();
    if (request.signal.aborted) return;
    if (!response.ok) throw new Error(report.error ?? 'The archive is temporarily unavailable.');
    filteredArchive = report;
    const patch = query.get('patch') ?? '';
    filteredPatch = patch;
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
      archiveSubmit.disabled = false;
      if (!request.signal.aborted) renderSelectedPreset();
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
  const coverageRange = date.formatRange(new Date(report.availableFrom * 1000), new Date(report.availableUntil * 1000));
  renderSummary([
    ['Ranked matches', number.format(report.matches)],
    ['Patch filter', filteredPatch || 'All patches', 'range-value'],
  ], new Date(report.start * 1000), new Date(report.end * 1000));
  sampleUpdated.textContent = report.publishedAt ? `Archive updated ${date.format(new Date(report.publishedAt))}` : '';
  if (archiveSubmit.disabled) {
    archiveCoverage.textContent = 'Applying filters…';
  } else {
    archiveCoverage.textContent = (archiveError ? archiveError + ' Showing the previous result. ' : '')
      + 'Archive coverage ' + coverageRange + '.';
  }
  const past = (label, value) => [label, rateCell(value.rate), number.format(value.events), number.format(value.eligible)];
  const afterGames = value => rateCell(value.rate, value.eligible);
  output.replaceChildren(
    analysisCard('Win rate after two losses', ['Prior results', 'Win rate', 'Wins', 'Eligible'], [
      past('After two losses', report.afterTwoLosses), past('Other histories', report.otherHistories),
    ], 'The selected dates apply to the measured match. Earlier matches in the archive establish the streak.', 'overview'),
    analysisCard('Win rate by streak length', ['Streak length', 'After losses', 'After wins'],
      report.byLossStreak.map((losses, index) => [
        index === 3 ? '3+' : String(index), afterGames(losses), afterGames(report.byWinStreak[index]),
      ]), 'Each streak uses earlier observed matches from the same queue.', 'streaks'),
    analysisCard('Win rate by match number in a session', ['Session match', 'Win rate', 'Wins', 'Eligible'],
      (report.sessionPositions ?? []).map((group, index) => past(index === 3 ? '4+' : String(index + 1), group)),
      report.sessionPositions?.length
        ? 'A session starts after a gap of at least 90 minutes between ranked starts. The archive can use earlier matches to determine position.'
        : 'There are no session positions for the selected range.', 'sessions'),
    analysisCard('Return after the match ends', ['Follow-up', 'After a win', 'After a loss'],
      report.returnTiming.map(group => [
        group.minutes < 60 ? group.minutes + ' min' : group.minutes / 60 + ' hr',
        afterGames(group.afterWin), afterGames(group.afterLoss),
      ]), 'Counts another observed ranked start. The full follow-up must fit inside the archive.', 'sessions'),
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
