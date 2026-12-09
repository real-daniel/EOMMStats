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
const historyPages = document.querySelector('#history-pages');
const historyPrev = document.querySelector('#history-prev');
const historyNext = document.querySelector('#history-next');
const historyPageLabel = document.querySelector('#history-page');
const playerMatchDetail = document.querySelector('#player-match-detail');
const playerMatchTitle = document.querySelector('#player-match-title');
const playerMatchStatus = document.querySelector('#player-match-status');
const playerMatchStats = document.querySelector('#player-match-stats');
const HISTORY_PAGE_SIZE = 50;
const percent = new Intl.NumberFormat(undefined, { style: 'percent', maximumFractionDigits: 1 });
const signedPercent = new Intl.NumberFormat(undefined, { style: 'percent', maximumFractionDigits: 2, signDisplay: 'exceptZero' });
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
let lookupAccount;
let lookupHeroes;
let lookupHeroRequest;
let historyPage = 0;
let detailRequest;
let inspectedMatchButton;
const reportLinks = [...document.querySelectorAll('[data-report]')];
const viewLinks = [...document.querySelectorAll('[data-view]')];
const statViews = new Map();
const statsDetail = document.querySelector('#stats-detail');
const statsDetailTitle = document.querySelector('#stats-detail-title');
const statsDetailScope = document.querySelector('#stats-detail-scope');
const statsDetailStatus = document.querySelector('#stats-detail-status');
const statsDetailContent = document.querySelector('#stats-detail-content');
let statsDetailRequest;
const lobbyRanks = ['Initiate', 'Seeker', 'Acolyte', 'Sentinel', 'Mystic', 'Ritualist',
  'Emissary', 'Oracle', 'Phantom', 'Ascendant', 'Eternus'];
const assetSource = 'https://assets-bucket.deadlock-api.com/assets-api-res/';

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

function assetImage(url, type) {
  if (typeof url !== 'string' || !url.startsWith(assetSource)) return null;
  const image = element('img', undefined, `asset-image asset-${type}`);
  image.alt = '';
  image.width = 32;
  image.height = 32;
  image.loading = 'lazy';
  image.decoding = 'async';
  image.referrerPolicy = 'no-referrer';
  image.addEventListener('error', () => image.classList.add('asset-missing'), { once: true });
  image.src = url;
  return image;
}

function assetLabel(label, url, type, category) {
  const image = assetImage(url, type === 'item' ? 'item-art' : type);
  if (!image && !category) return label;
  const content = element('span', undefined, 'asset-label');
  if (type === 'item') {
    const frame = element('span', undefined, 'asset-item');
    if (image) frame.append(image);
    content.append(frame, element('span', label));
    if (category) {
      const categoryName = category.charAt(0).toUpperCase() + category.slice(1);
      content.dataset.category = category;
      frame.title = categoryName;
      content.append(element('span', ', ' + categoryName, 'visually-hidden'));
    }
  } else {
    content.append(image, element('span', label));
  }
  return content;
}

function rankIcon(tier) {
  return assetSource + 'images/ranks/rank' + String(tier).padStart(2, '0') + '_lg.webp';
}

function reportedRank(badge) {
  const tier = Math.floor(badge / 10);
  const division = badge % 10;
  const name = lobbyRanks[tier - 1];
  return name && Number.isInteger(division) && division >= 1 && division <= 6
    ? assetLabel(`${name} ${division}`, rankIcon(tier), 'rank') : '—';
}

function playerHero(id) {
  const hero = lookupHeroes?.get(id);
  return hero ? assetLabel(hero.name, hero.icon, 'hero') : id == null ? '—' : `Hero ${id}`;
}

async function loadLookupHeroes() {
  if (lookupHeroes || lookupHeroRequest) return;
  const request = fetch('hero-catalog.json');
  lookupHeroRequest = request;
  try {
    const response = await request;
    if (!response.ok) return;
    const heroes = await response.json();
    lookupHeroes = new Map(heroes.map(hero => [hero.id, hero]));
    for (const cell of matchRows.querySelectorAll('[data-hero-id]')) {
      cell.replaceChildren(playerHero(Number(cell.dataset.heroId)));
    }
  } catch {
    // Match history stays usable if the hero catalog is unavailable.
  } finally {
    lookupHeroRequest = null;
  }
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

function showLookup({ history, streakOutcomes, season, matchDisplay }) {
  if (history.matches.length === 0) {
    message(status, `No observed matches in ${season.name} for Steam account ${history.player.playerId}.`);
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

  lookupMatches = history.matches.toReversed().map(match => ({ ...match, ...matchDisplay?.[match.id],
    comparison: groups.get(match.id) }));
  lookupAccount = history.player.playerId;
  historyPage = 0;
  const queues = new Set(lookupMatches.map(match => match.queueId));
  historyQueue.replaceChildren(new Option('All queues', ''), ...[...queues].map(queue => new Option(queueName(queue), queue)));
  historyOutcome.value = '';
  queueResults.replaceChildren(...cards);
  renderHistory();
  const started = sampleDate.format(season.startEpochSeconds * 1000);
  sampleDetails.textContent = `${season.name} · Since ${started} · Steam account ${lookupAccount}`;
  results.hidden = false;
  message(status, `Loaded ${number.format(history.matches.length)} observed matches in ${season.name}.`);
  if (lookupMatches.some(match => match.heroId != null)) loadLookupHeroes();
}

function renderHistory() {
  const queue = historyQueue.value;
  const outcome = historyOutcome.value;
  const matches = lookupMatches.filter(match => (!queue || match.queueId === queue) && (!outcome || match.outcome === outcome));
  const pages = Math.max(1, Math.ceil(matches.length / HISTORY_PAGE_SIZE));
  const offset = historyPage * HISTORY_PAGE_SIZE;
  const rows = matches.slice(offset, offset + HISTORY_PAGE_SIZE).map(match => {
    const row = element('tr');
    const id = element('td');
    if (match.queueId === '1:4') {
      const inspect = element('button', match.id, 'match-detail-button');
      inspect.type = 'button';
      inspect.setAttribute('aria-label', 'Inspect ranked match ' + match.id);
      inspect.addEventListener('click', () => {
        inspectedMatchButton = inspect;
        inspectMatch(match.id);
      });
      id.append(inspect);
    } else {
      id.textContent = match.id;
    }
    const hero = element('td');
    if (match.heroId != null) hero.dataset.heroId = match.heroId;
    hero.append(playerHero(match.heroId));
    const rank = element('td');
    rank.append(reportedRank(match.badge));
    row.append(id, element('td', date.format(match.startedAtEpochSeconds * 1000)), hero,
      element('td', queueName(match.queueId)), rank, element('td', outcomeNames[match.outcome], `outcome-${match.outcome.toLowerCase()}`),
      element('td', match.comparison ?? '—', 'muted'));
    return row;
  });
  if (!rows.length) {
    const row = element('tr');
    const empty = element('td', 'No season matches match these filters.', 'muted');
    empty.colSpan = 7;
    row.append(empty);
    rows.push(row);
  }
  matchRows.replaceChildren(...rows);
  historyCount.textContent = `${number.format(matches.length)} of ${number.format(lookupMatches.length)} matches`;
  historyPages.hidden = pages < 2;
  historyPrev.disabled = historyPage === 0;
  historyNext.disabled = historyPage >= pages - 1;
  historyPageLabel.textContent = `Page ${historyPage + 1} of ${pages}`;
  for (const card of queueResults.children) card.hidden = Boolean(queue && card.dataset.queue !== queue);
}

for (const filter of [historyQueue, historyOutcome]) {
  filter.addEventListener('change', () => {
    historyPage = 0;
    renderHistory();
  });
}
historyPrev.addEventListener('click', () => {
  historyPage--;
  renderHistory();
});
historyNext.addEventListener('click', () => {
  historyPage++;
  renderHistory();
});
document.querySelector('#close-match-detail').addEventListener('click', () => {
  detailRequest?.abort();
  playerMatchDetail.hidden = true;
  if (inspectedMatchButton?.isConnected) inspectedMatchButton.focus();
  else historyQueue.focus();
});

async function inspectMatch(matchId) {
  detailRequest?.abort();
  const request = new AbortController();
  detailRequest = request;
  playerMatchTitle.textContent = 'Ranked match ' + matchId;
  playerMatchStats.replaceChildren();
  message(playerMatchStatus, 'Loading lobby ranks and prior results…');
  playerMatchDetail.hidden = false;
  playerMatchTitle.focus();
  try {
    const response = await fetch('player-lookup', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, signal: request.signal,
      body: JSON.stringify({ steamId: lookupAccount, matchId }),
    });
    const report = await response.json();
    if (request.signal.aborted) return;
    if (!response.ok) throw new Error(report.error ?? 'Lobby details are unavailable.');
    const rank = team => team.meanRank == null ? '—' : decimals.format(team.meanRank);
    const rankCoverage = team => `${team.rankedPlayers} of ${team.rosterPlayers}`;
    const lucky = report.teammateLuck;
    const table = dataTable('Matchmaking details', ['Measure', 'Teammates', 'Opponents'], [
      ['Mean pre-match rank (rank steps)', rank(report.allies), rank(report.opponents)],
      ['Players with rank data', rankCoverage(report.allies), rankCoverage(report.opponents)],
      ['Prior ranked win rate', displayRate(lucky?.teammateMeanWinRate), displayRate(lucky?.opponentMeanWinRate)],
    ]);
    const gap = lucky?.winRateGap == null ? 'Teammate luck is unavailable for this lobby.'
      : 'Teammate luck · ' + signedPercent.format(lucky.winRateGap) + ' ally − opponent win-rate difference';
    playerMatchStats.replaceChildren(table, element('p', gap, 'method'),
      element('p', 'Uses up to 10 completed ranked games per player before this match, with smoothing toward 50%. '
        + report.playersWithHistory + ' of 11 roster members had usable history. Teammates exclude the player you looked up.', 'method'));
    message(playerMatchStatus, '');
  } catch (failure) {
    if (!request.signal.aborted) message(playerMatchStatus, failure.message);
  }
}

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
  difference.replaceChildren(element('span', 'Observed win-rate difference', 'muted small'));
  if (gap == null) {
    difference.append(element('p', 'Too few eligible matches to compare both groups.', 'muted small'));
  } else {
    difference.append(element('strong', signedPercent.format(gap)));
    if (interval) {
      const limits = signedPercent.format(interval.lower) + ' to ' + signedPercent.format(interval.upper);
      difference.append(element('p', '95% confidence interval', 'muted small'),
        element('p', limits, 'small'),
        element('p', 'Player-level bootstrap', 'muted small'));
    }
  }
  document.querySelector('#benchmark').hidden = false;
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
    const labelCell = element('th');
    if (label instanceof Node) labelCell.append(label);
    else labelCell.textContent = label;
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

function purchaseTime(seconds) {
  const rounded = Math.round(seconds);
  return Math.floor(rounded / 60) + ':' + String(rounded % 60).padStart(2, '0');
}

function detailTable(title, columns, rows, empty = 'Too few observations in this sample.') {
  if (!rows.length) return element('p', empty, 'small muted');
  const table = dataTable(title, columns, rows);
  table.tabIndex = 0;
  table.setAttribute('role', 'region');
  table.setAttribute('aria-label', title);
  return table;
}

function rankedPurchaseCells(result) {
  return [displayRate(result.wins / result.matches), number.format(result.matches),
    purchaseTime(result.buyTime), result.netWorth == null ? '—' : roundedNumber(result.netWorth)];
}

function itemLabel(item) {
  return assetLabel(item.name, item.icon, 'item', item.category);
}

function buildDetailPanel(title) {
  const panel = element('section', undefined, 'stats-detail-panel');
  panel.append(element('h3', title));
  return panel;
}

function renderHeroDetail(detail) {
  const sample = element('p', `${number.format(detail.appearances)} scored hero appearances with purchase records.`, 'small muted');
  const opening = element('div', undefined, 'stats-detail-grid spaced');
  const lane = buildDetailPanel('Laning purchases');
  const limit = element('select');
  for (const value of Object.keys(detail.lanes)) limit.add(new Option(`${number.format(value)} souls`, value));
  limit.value = '6000';
  const label = element('label', 'Net worth below');
  label.append(limit);
  const laneTable = element('div');
  const columns = ['Item', 'Win rate', 'Matches', 'Avg. time', 'Avg. net worth'];
  function refreshLane() {
    laneTable.replaceChildren(detailTable('Laning purchases', columns, detail.lanes[limit.value].map(row =>
      [itemLabel(row.item), ...rankedPurchaseCells(row.result)])));
  }
  limit.addEventListener('change', refreshLane);
  refreshLane();
  lane.append(label, laneTable);

  const first = buildDetailPanel('First Tier 4 purchase');
  first.append(element('p', 'The first Tier 4 purchase in each match. Tier 4 items start at 6,400 souls.', 'small muted'),
    detailTable('First Tier 4 purchase', columns, detail.firstTierFour.map(row =>
      [itemLabel(row.item), ...rankedPurchaseCells(row.result)])));
  opening.append(lane, first);

  const spikes = element('section', undefined, 'stats-detail-section');
  spikes.append(element('h3', '4,800-soul category spikes'),
    element('p', 'Items held the first time each category reached the investment breakpoint.', 'small muted'));
  const investment = element('select');
  investment.add(new Option('Exactly 4,800 souls', 'exact'));
  investment.add(new Option('4,800 souls or more', 'crossing'));
  const investmentLabel = element('label', 'Category investment ', 'small');
  investmentLabel.append(investment);
  const spikeTables = element('div', undefined, 'spaced');
  function refreshSpikes() {
    const selected = investment.value === 'exact' ? detail.exactSpikes : detail.spikes;
    spikeTables.replaceChildren(...['weapon', 'vitality', 'spirit'].map(category => {
      const title = category[0].toUpperCase() + category.slice(1);
      const panel = buildDetailPanel(title);
      const rows = selected[category].map(row => {
        const items = element('div', undefined, 'stats-detail-items');
        items.append(...row.items.map(itemLabel));
        return [items, number.format(row.investment), ...rankedPurchaseCells(row.result)];
      });
      panel.append(detailTable(title + ' investment spike', ['Items held', 'Investment', ...columns.slice(1)], rows));
      return panel;
    }));
  }
  investment.addEventListener('change', refreshSpikes);
  refreshSpikes();
  spikes.append(investmentLabel, spikeTables);

  const method = element('details', undefined, 'method');
  method.append(element('summary', 'How the rankings work'),
    element('p', `Samples up to ${detail.sampleLimit} recent matches across three parts of the selected time window. `
      + `Rows require ${detail.minimumMatches} matches and are ordered by the lower bound of the observed win rate. `
      + 'Purchase net worth comes from the provider’s recorded snapshots. Investment uses current shop values '
      + 'and removes sold items, including components replaced by upgrades. Match outcomes can reflect factors other than purchases.'));
  statsDetailContent.append(sample, opening, spikes, method);
}

function renderItemDetail(detail) {
  const item = detail.item;
  const overview = detail.overview;
  const measures = [['Cost', `${number.format(item.cost)} souls`], ['Tier', number.format(item.tier)]];
  if (overview) {
    measures.push(['Buyer matches', number.format(overview.matches)], ['Win rate', displayRate(overview.winRate)],
      ['Purchase rate', displayRate(overview.purchaseRate)],
      ['Avg. buy time', overview.buyTime == null ? '—' : purchaseTime(overview.buyTime)],
      ['Sell rate', displayRate(overview.sellRate)]);
  }
  const summary = element('dl', undefined, 'stats-detail-kpis');
  for (const [label, value] of measures) {
    const metric = element('div');
    metric.append(element('dt', label, 'small muted'), element('dd', value));
    summary.append(metric);
  }

  const groups = element('div', undefined, 'stats-detail-grid spaced');
  const byHero = buildDetailPanel('Buyers by hero');
  byHero.append(element('p', 'Most frequent buyers across heroes in the selected time and rank window.', 'small muted'),
    detailTable('Buyers by hero', ['Hero', 'Win rate', 'Buyer matches'], detail.byHero.map(hero => [
      assetLabel(hero.name, hero.icon, 'hero'), displayRate(hero.winRate), number.format(hero.matches),
    ])));
  const timing = buildDetailPanel('Net worth at purchase');
  timing.append(element('p', 'Player net worth when the item was bought. Uses the selected hero filter.', 'small muted'),
    detailTable('Net worth at purchase', ['Net worth (souls)', 'Win rate', 'Buyer matches', 'Avg. time'], detail.netWorth.map(row => [
      `${number.format(row.from)}–${number.format(row.from + 4999)}`,
      displayRate(row.wins + row.losses ? row.wins / (row.wins + row.losses) : null),
      number.format(row.matches), purchaseTime(row.buyTime),
    ])));
  groups.append(byHero, timing);
  statsDetailContent.append(summary, groups);
}

async function openStatsDetail(kind, row, applied, scope) {
  statsDetailRequest?.abort();
  const request = new AbortController();
  statsDetailRequest = request;
  const params = new URLSearchParams(applied);
  params.set('kind', kind);
  params.set('id', row.id);
  statsDetailTitle.replaceChildren(assetLabel(row.name, row.icon, kind, row.category));
  statsDetailScope.textContent = scope;
  statsDetailContent.replaceChildren();
  message(statsDetailStatus, 'Loading detailed stats…');
  if (!statsDetail.open) statsDetail.showModal();
  try {
    const response = await fetch('stats-detail.json?' + params, { signal: request.signal });
    const detail = await response.json();
    if (request.signal.aborted) return;
    if (!response.ok) throw new Error(detail.error ?? 'Detailed stats are temporarily unavailable.');
    if (kind === 'hero') renderHeroDetail(detail);
    else renderItemDetail(detail);
    message(statsDetailStatus, '');
  } catch (error) {
    if (!request.signal.aborted) {
      message(statsDetailStatus, error instanceof SyntaxError ? 'Detailed stats are temporarily unavailable.' : error.message);
    }
  }
}

statsDetail.addEventListener('close', () => statsDetailRequest?.abort());

function bindRankRange(scope) {
  const slider = scope.querySelector('.rank-slider');
  const minimum = scope.elements.namedItem('minRank');
  const maximum = scope.elements.namedItem('maxRank');
  const reset = scope.querySelector('.rank-reset');
  const selection = scope.querySelector('.rank-selection');
  const track = slider.querySelector('.rank-track');
  const rangeEnd = lobbyRanks.length;

  function update() {
    const low = minimum.valueAsNumber;
    const high = maximum.valueAsNumber;
    const full = low === 1 && high === rangeEnd;
    const lowName = lobbyRanks[low - 1];
    const highName = lobbyRanks[high - 1];
    slider.style.setProperty('--rank-start', `${100 * (low - 1) / (rangeEnd - 1)}%`);
    slider.style.setProperty('--rank-end', `${100 * (rangeEnd - high) / (rangeEnd - 1)}%`);
    slider.classList.toggle('rank-single', low === high);
    minimum.setAttribute('aria-valuetext', lowName);
    minimum.setAttribute('aria-valuemax', String(high));
    maximum.setAttribute('aria-valuetext', highName);
    maximum.setAttribute('aria-valuemin', String(low));
    if (full) {
      selection.textContent = 'All ranks';
    } else {
      selection.replaceChildren(assetLabel(lowName, rankIcon(low), 'rank'));
      if (low !== high) selection.append('–', assetLabel(highName, rankIcon(high), 'rank'));
    }
    reset.disabled = full;
  }

  minimum.addEventListener('input', () => {
    minimum.valueAsNumber = Math.min(minimum.valueAsNumber, maximum.valueAsNumber);
    update();
  });
  maximum.addEventListener('input', () => {
    maximum.valueAsNumber = Math.max(maximum.valueAsNumber, minimum.valueAsNumber);
    update();
  });
  slider.addEventListener('click', event => {
    if (event.target === minimum || event.target === maximum) return;
    const { left, width } = track.getBoundingClientRect();
    const offset = Math.min(1, Math.max(0, (event.clientX - left) / width));
    const rank = Math.round(offset * (rangeEnd - 1)) + 1;
    const low = minimum.valueAsNumber;
    const high = maximum.valueAsNumber;
    const handle = rank <= low || Math.abs(rank - low) < Math.abs(rank - high) ? minimum : maximum;
    handle.valueAsNumber = rank;
    handle.focus();
    update();
  });
  reset.addEventListener('click', () => {
    minimum.valueAsNumber = 1;
    maximum.valueAsNumber = rangeEnd;
    minimum.focus();
    update();
  });
  update();
  return (params) => {
    if (minimum.valueAsNumber === 1 && maximum.valueAsNumber === rangeEnd) {
      params.delete('minRank');
      params.delete('maxRank');
    }
  };
}

function createStatsView(view, columnGroups) {
  const panel = document.getElementById(view + '-view');
  const title = panel.querySelector('h1').textContent;
  const scope = panel.querySelector('.stats-sample');
  scope.prepend(document.querySelector('#stats-sample-fields').content.cloneNode(true));
  const omitFullRankRange = bindRankRange(scope);
  const hero = scope.elements.namedItem('hero');
  const heroPickerIcon = scope.querySelector('.hero-picker-icon');
  const search = panel.querySelector('.stats-search');
  const category = panel.querySelector('.stats-category');
  const tier = panel.querySelector('.stats-tier');
  const tabs = [...panel.querySelectorAll('[role="tab"]')];
  const statsStatus = panel.querySelector('.stats-status');
  const retry = panel.querySelector('.stats-retry');
  let output = panel.querySelector('.stats-results');
  const windowLabel = panel.querySelector('.stats-window');
  const names = new Intl.Collator(undefined, { sensitivity: 'base' });
  let applied = new URLSearchParams({ window: '7d' });
  let appliedScope = '';
  let data;
  let heroOptions = [];
  let request;
  let metrics = 'overview';
  let sortKey = 'matches';
  let descending = true;

  function render(focusColumn) {
    if (!data) return;
    const columns = columnGroups[metrics];
    if (!columns.some(([key]) => key === sortKey)) {
      sortKey = 'matches';
      descending = true;
    }
    const query = search.value.trim().toLocaleLowerCase();
    const rows = data.rows.filter(row => row.name.toLocaleLowerCase().includes(query)
      && (!category?.value || row.category === category.value)
      && (!tier?.value || String(row.tier) === tier.value));
    rows.sort((a, b) => {
      const first = a[sortKey];
      const second = b[sortKey];
      if (first == null && second != null) return 1;
      if (second == null && first != null) return -1;
      const order = typeof first === 'number' ? first - second : names.compare(first, second);
      return (descending ? -order : order) || names.compare(a.name, b.name);
    });
    if (!rows.length) {
      statsStatus.textContent = data.rows.length ? 'No results match your filters.' : 'No results for this sample.';
      output.replaceChildren();
      return;
    }
    const kind = view === 'hero-stats' ? (rows.length === 1 ? 'hero' : 'heroes')
      : (rows.length === 1 ? 'item' : 'items');
    const shown = number.format(rows.length);
    statsStatus.textContent = rows.length === data.rows.length ? `${shown} ${kind}`
      : `${shown} of ${number.format(data.rows.length)} shown`;
    const type = view === 'hero-stats' ? 'hero' : 'item';
    const table = dataTable(title, columns.map(([, label]) => label), rows.map(row =>
      columns.map(([key, , format]) => {
        if (key === 'name') {
          if (row.id == null) return assetLabel(row.name, row.icon, type, row.category);
          const control = element('button', undefined, 'stats-entry');
          control.type = 'button';
          control.setAttribute('aria-label', `View ${row.name} details`);
          control.append(assetLabel(row.name, row.icon, type, row.category));
          control.addEventListener('click', () => openStatsDetail(type, row, applied, appliedScope));
          return control;
        }
        return row[key] == null || row[key] === '' ? '—' : format(row[key]);
      })));
    table.tabIndex = 0;
    table.setAttribute('role', 'region');
    table.setAttribute('aria-label', title + ' table');
    table.querySelectorAll('thead th').forEach((cell, index) => {
      const [key, label] = columns[index];
      const control = element('button', label, 'stats-sort');
      control.type = 'button';
      if (key === sortKey) {
        cell.setAttribute('aria-sort', descending ? 'descending' : 'ascending');
        const arrow = element('span', descending ? ' ↓' : ' ↑');
        arrow.setAttribute('aria-hidden', 'true');
        control.append(arrow);
      }
      control.addEventListener('click', () => {
        descending = key === sortKey ? !descending : key !== 'name';
        sortKey = key;
        render(index);
      });
      cell.replaceChildren(control);
    });
    output.replaceChildren(table);
    if (focusColumn !== undefined) table.querySelectorAll('thead button')[focusColumn].focus();
  }

  async function load(next = applied) {
    const unchanged = String(next) === String(applied);
    if (unchanged && (request || (data && Date.now() < Date.parse(data.through) + 3600000))) return;
    applied = next;
    request?.abort();
    const current = new AbortController();
    request = current;
    data = null;
    output.replaceChildren();
    message(windowLabel, '');
    retry.hidden = true;
    statsStatus.textContent = 'Loading ranked stats…';
    try {
      const response = await fetch(view + '.json?' + applied, { signal: current.signal });
      const snapshot = await response.json();
      if (current.signal.aborted) return;
      if (!response.ok) throw new Error(snapshot.error ?? 'Stats request failed');
      const range = date.formatRange(new Date(snapshot.from), new Date(snapshot.through));
      if (!Array.isArray(snapshot.rows)) throw new Error('Invalid stats response');
      if (hero) {
        const selection = hero.value;
        heroOptions = snapshot.heroes;
        hero.replaceChildren(new Option('All heroes', ''), ...heroOptions.map(entry =>
          new Option(entry.name, String(entry.id))));
        hero.value = selection;
        updateHeroPicker();
      }
      data = snapshot;
      const minimum = applied.get('minRank');
      const maximum = applied.get('maxRank');
      const low = lobbyRanks[minimum - 1];
      const high = lobbyRanks[maximum - 1];
      const rankLabel = low === high ? (low ?? 'All ranks')
        : low && high ? `${low}–${high}` : low ? `${low} and above` : `Up to ${high}`;
      const sample = `${number.format(data.appearances)} player appearances`;
      const selectedHero = snapshot.heroes.find(entry => String(entry.id) === applied.get('hero'));
      appliedScope = [snapshot.patch, range, rankLabel, selectedHero?.name].filter(Boolean).join(' · ');
      message(windowLabel, [appliedScope, sample].join(' · '));
      render();
    } catch (error) {
      if (!current.signal.aborted) {
        statsStatus.textContent = error instanceof SyntaxError ? 'Deadlock stats are temporarily unavailable.'
          : (error.message || 'Deadlock stats are temporarily unavailable.');
        retry.hidden = false;
      }
    } finally {
      if (request === current) request = null;
    }
  }

  function updateHeroPicker() {
    const selected = heroOptions.find(entry => String(entry.id) === hero.value);
    const icon = assetImage(selected?.icon, 'hero');
    heroPickerIcon.replaceChildren(...(icon ? [icon] : []));
    heroPickerIcon.hidden = !icon;
  }

  scope.addEventListener('submit', event => {
    event.preventDefault();
    const params = new URLSearchParams([...new FormData(scope)].filter(([, value]) => value));
    omitFullRankRange(params);
    load(params);
  });
  function selectMetrics(tab) {
    if (metrics === tab.dataset.metrics) return;
    output.replaceChildren();
    metrics = tab.dataset.metrics;
    for (const button of tabs) {
      const selected = button === tab;
      button.setAttribute('aria-selected', String(selected));
      button.tabIndex = selected ? 0 : -1;
      document.getElementById(button.getAttribute('aria-controls')).hidden = !selected;
    }
    output = document.getElementById(tab.getAttribute('aria-controls'));
    render();
  }
  tabs.forEach((tab, index) => {
    tab.addEventListener('click', () => selectMetrics(tab));
    tab.addEventListener('keydown', event => {
      const destinations = {
        ArrowLeft: (index - 1 + tabs.length) % tabs.length,
        ArrowRight: (index + 1) % tabs.length,
        Home: 0,
        End: tabs.length - 1,
      };
      const target = tabs[destinations[event.key]];
      if (!target) return;
      event.preventDefault();
      selectMetrics(target);
      target.focus();
    });
  });
  search.addEventListener('input', () => render());
  hero?.addEventListener('change', updateHeroPicker);
  category?.addEventListener('change', () => render());
  tier?.addEventListener('change', () => render());
  retry.addEventListener('click', () => load());
  return load;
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
  if (!data) {
    document.querySelector('#matchmaking-cards').replaceChildren();
    document.querySelector('#matchmaking-coverage').textContent = 'Waiting for the enriched ranked snapshot.';
    section.hidden = false;
    return;
  }
  const num = (value) => value == null ? '—' : number.format(value);
  const pct = (value) => value == null ? '—' : percent.format(value);
  const signed = (value) => value == null ? '—' : points.format(value);
  const rateDifference = (value) => value == null ? '—' : signedPercent.format(value);
  const rate = (events, eligible) => rateCell(eligible ? events / eligible : null, eligible);
  const queue = (result) => result?.queues.find((item) => item.queueId === '1:4');
  const { coverage, streakBaseline, returnTiming,
    matchShape, patchComparison, sessionMatchmaking, lobbyPatterns } = data;
  let sample = num(coverage.panelPlayers) + ' sampled players · ' + num(coverage.playerMatches)
    + ' player-matches · ' + num(coverage.completeRosterObservations) + ' with a full roster';
  if (coverage.failedEnrichmentBatches) sample += ' · Some provider requests failed';
  document.querySelector('#matchmaking-coverage').textContent = sample;
  const cards = [];
  const addReport = (topic, title, columns, rows, detail) => cards.push(analysisCard(title, columns, rows, detail, topic));

  const baseline = queue(streakBaseline);
  addReport('streaks', 'Streaks vs. shuffled outcomes', ['Run type', 'Observed', 'Expected', '95% null interval'],
    baseline ? [
      ['Win runs', baseline.winRuns], ['Loss runs', baseline.lossRuns], ['Alternating runs', baseline.alternatingRuns],
    ].map(([label, run]) => [label, num(run.observed), num(run.expected),
      run.nullLower95 == null ? '—' : num(run.nullLower95) + '–' + num(run.nullUpper95)]) : [],
    baseline ? 'Runs of ' + streakBaseline.minimumRunLength + '+ matches across ' + num(baseline.eligiblePlayers)
      + ' eligible players. The null interval comes from shuffling outcomes while preserving each player’s win total.'
      : 'The shuffle preserves each player’s win total.');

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
      ['Favorite’s predicted win probability', patch.favoriteWinProbability, pct, rateDifference],
      ['Ranked return within 30 min', patch.returnRate, pct, rateDifference],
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
  addReport('sessions', 'First match back and session position', ['Group', 'Observed win rate', 'Predicted win probability'],
    reference.map(([label, group]) => [label, rate(group.wins, group.scoredMatches),
      rateCell(group.averageExpectedWinProbability, group.forecastObservations)]),
    'Sessions use a 90-minute gap. Pre-match predictions use rank differences and earlier completed matches. '
      + 'Short windows may lack the lookback to identify a 24-hour break.');

  const lobby = queue(lobbyPatterns);
  const bands = lobby ? [
    ['All times', lobby.summary],
    ...lobby.utcTimeBands.map(({ fromHourUtc, untilHourUtc, summary }) => [
      String(fromHourUtc).padStart(2, '0') + ':00–' + String(untilHourUtc).padStart(2, '0') + ':00 UTC', summary,
    ]),
  ] : [];
  addReport('lobbies', 'Repeat opponents and rank spread', ['Start time', 'Repeat opponents', 'Rank spread'],
    bands.map(([label, group]) => [label, rate(group.repeatOpponents.assignmentsWithRepeat,
      group.repeatOpponents.eligibleAssignments), num(group.rankSpread.meanRankSpread)]),
  'Rematches use the prior 24 hours of each sampled history. Rank spread uses lobbies with complete pre-match ranks.');
  document.querySelector('#matchmaking-cards').replaceChildren(...cards);
  section.hidden = false;
}

function selectView() {
  const [viewHash, topic] = window.location.hash.split('/');
  const view = viewLinks.find(link => link.hash === viewHash)?.dataset.view ?? 'analysis';
  const previousTopic = activeTopic;
  activeTopic = reportLinks.some(link => link.dataset.report === topic) ? topic : 'overview';
  if (view === activeView) {
    if (view === 'analysis') {
      applyTopic();
      if (activeTopic !== previousTopic) window.scrollTo(0, 0);
    }
    return;
  }
  activeView = view;
  for (const link of viewLinks) {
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
  statViews.get(view)?.();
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

const heroColumns = [
  ['name', 'Hero', value => value],
  ['matches', 'Picks', value => number.format(value)],
  ['winRate', 'Win rate', value => percent.format(value)],
];
const roundedNumber = value => number.format(Math.round(value));
statViews.set('hero-stats', createStatsView('hero-stats', {
  overview: [...heroColumns,
    ['pickShare', 'Pick share', value => percent.format(value)],
    ['wins', 'Wins', value => number.format(value)],
    ['losses', 'Losses', value => number.format(value)],
  ],
  combat: [...heroColumns,
    ['kills', 'Avg. kills', value => decimals.format(value)],
    ['deaths', 'Avg. deaths', value => decimals.format(value)],
    ['assists', 'Avg. assists', value => decimals.format(value)],
    ['damage', 'Avg. player damage', roundedNumber],
    ['damageTaken', 'Avg. damage taken', roundedNumber],
    ['accuracy', 'Accuracy', value => percent.format(value)],
  ],
  economy: [...heroColumns,
    ['netWorth', 'Avg. net worth', roundedNumber],
    ['lastHits', 'Avg. last hits', value => decimals.format(value)],
    ['denies', 'Avg. denies', value => decimals.format(value)],
    ['bossDamage', 'Avg. boss damage', roundedNumber],
  ],
}));
statViews.set('item-stats', createStatsView('item-stats', { overview: [
  ['name', 'Item', value => value],
  ['tier', 'Tier', value => number.format(value)],
  ['cost', 'Cost (souls)', value => number.format(value)],
  ['matches', 'Buyer matches', value => number.format(value)],
  ['purchaseRate', 'Purchase rate', value => percent.format(value)],
  ['winRate', 'Win rate', value => percent.format(value)],
  ['buyTime', 'Avg. buy time', purchaseTime],
  ['sellRate', 'Sell rate', value => percent.format(value)],
] }));

window.addEventListener('hashchange', selectView);
selectView();

form.addEventListener('submit', async (event) => {
  event.preventDefault();
  const steamId = input.value.trim();
  detailRequest?.abort();
  playerMatchDetail.hidden = true;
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
  message(status, 'Loading Deadlock season history…');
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
