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
const sampleUpdated = document.querySelector('#sample-updated');
let refreshTimer;
let rollingReport;
let activeView;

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

function renderBenchmark({ sample, results: benchmark, analyses }) {
  const dateRange = date.formatRange(new Date(sample.startInclusive), new Date(sample.endExclusive));
  document.querySelector('#benchmark-sample').textContent =
    `${dateRange} · ${number.format(sample.normalizedMatches)} ranked matches · ${number.format(sample.distinctPlayers)} players`;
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
  clearTimeout(refreshTimer);
  if (view === 'analysis') {
    getRollingReport();
  }
}

function renderSelectedPreset() {
  const result = rollingReport?.snapshots[preset.value];
  for (const id of ['benchmark', 'streak-lengths', 'win-streaks', 'session-position', 'next-match']) {
    document.getElementById(id).hidden = true;
  }
  if (!rollingReport) {
    sampleUpdated.textContent = 'Waiting for the first ranked snapshot.';
    return;
  }
  const patch = rollingReport.patch;
  sampleUpdated.textContent = preset.value === 'patch' && patch
    ? `${patch.title} · ${date.format(new Date(patch.publishedAt))}`
    : `Updated ${date.format(new Date(rollingReport.publishedAt))} · Refreshes hourly`;
  if (result) {
    renderBenchmark(result);
    return;
  }
  const status = preset.value === 'patch' ? rollingReport.patchStatus : null;
  document.querySelector('#benchmark-sample').textContent = status === 'waiting'
    ? 'Waiting for post-patch matches to enter the sample.'
    : status === 'outside-supported-window'
      ? 'This patch is older than the 30-day collection window.'
      : 'There are no published ranked matches for this window yet.';
}

async function getRollingReport() {
  clearTimeout(refreshTimer);
  try {
    const response = await fetch('rolling-benchmarks.json');
    if (!response.ok) throw new Error('Snapshot unavailable');
    const report = await response.json();
    if (report.publishedAt !== rollingReport?.publishedAt) {
      rollingReport = report;
      renderSelectedPreset();
    }
  } catch {
    if (!rollingReport) renderSelectedPreset();
  } finally {
    if (activeView === 'analysis') refreshTimer = setTimeout(getRollingReport, 60000);
  }
}

preset.addEventListener('change', renderSelectedPreset);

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
