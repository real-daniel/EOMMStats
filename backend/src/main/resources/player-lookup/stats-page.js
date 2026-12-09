'use strict';

const params = new URLSearchParams(location.search);
const kind = params.get('kind');
const id = params.get('id');
const title = document.querySelector('#stats-detail-title');
const scope = document.querySelector('#stats-detail-scope');
const status = document.querySelector('#stats-detail-status');
const retry = document.querySelector('#stats-detail-retry');
const content = document.querySelector('#stats-detail-content');
const back = document.querySelector('#stats-back');
const windowNames = { '24h': 'Last 24 hours', '7d': 'Last 7 days', '14d': 'Last 14 days',
  '30d': 'Last 30 days', patch: 'Current patch', all: 'All history' };
const filters = new URLSearchParams(params);
filters.delete('kind');
filters.delete('id');
const listView = kind === 'item' ? 'item-stats' : 'hero-stats';
back.textContent = kind === 'item' ? 'All item stats' : 'All hero stats';
back.href = 'index.html' + (filters.size ? '?' + filters : '') + '#' + listView;
const navLink = document.querySelector(`[data-view="${listView}"]`);
navLink.href = back.href;
navLink.setAttribute('aria-current', 'location');

function reportCard(name, controls) {
  const panel = element('section', undefined, 'surface stats-report');
  const header = element('div', undefined, 'stats-report-head');
  header.append(element('h2', name));
  if (controls) header.append(controls);
  const results = element('div', undefined, 'stats-report-results');
  panel.append(header, results);
  return { panel, results };
}

function segmented(label, options, current, onChange) {
  const group = element('fieldset', undefined, 'stats-segments');
  group.append(element('legend', label, 'visually-hidden'));
  for (const [value, name] of options) {
    const option = element('label');
    const control = element('input', undefined, 'visually-hidden');
    control.type = 'radio';
    control.name = label;
    control.value = value;
    control.checked = value === current;
    control.addEventListener('change', () => onChange(value));
    option.append(control, element('span', name));
    group.append(option);
  }
  return group;
}

function reportTable(name, columns, rows, empty = 'No rows meet the match minimum.') {
  if (!rows.length) return element('p', empty, 'stats-empty muted');
  const table = dataTable(name, columns, rows);
  table.tabIndex = 0;
  table.setAttribute('role', 'region');
  table.setAttribute('aria-label', name);
  return table;
}

function showProfile(name, icon, category, facts) {
  title.replaceChildren(assetLabel(name, icon, kind, category));
  document.title = name + ' · EOMMStats';
  scope.replaceChildren(...facts.filter(Boolean).map(fact => element('span', fact)));
}

function itemEntry(item) {
  const cohort = new URLSearchParams(filters);
  if (kind === 'hero') cohort.set('hero', id);
  if (cohort.get('window') === 'all') cohort.set('window', '7d');
  return statsEntry('item', item, cohort);
}

function purchaseCells(result) {
  return [displayRate(result.wins / result.matches), number.format(result.matches),
    purchaseTime(result.buyTime), result.netWorth == null ? '—' : roundedNumber(result.netWorth)];
}

function renderHero(detail, facts, history) {
  const appearances = number.format(detail.appearances) + ' analyzed appearances';
  showProfile(detail.name, detail.icon, null, history ? facts : [...facts, detail.patch, appearances]);
  if (history) {
    const totals = history.overview;
    const range = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium' })
      .formatRange(new Date(history.from), new Date(history.through));
    const overview = reportCard('All-time ranked stats', element('span', range, 'small muted'));
    if (totals) {
      overview.results.append(statsMetrics([
        ['Picks', number.format(totals.matches)], ['Win rate', displayRate(totals.winRate)],
        ['Pick rate', displayRate(totals.pickRate)], ['Wins', number.format(totals.wins)],
        ['Losses', number.format(totals.losses)],
      ]));
    } else {
      overview.results.append(element('p', 'No recorded appearances in this rank range.', 'stats-empty muted'));
    }
    const sampled = element('header', undefined, 'stats-purchase-scope');
    sampled.append(element('h2', 'Purchase stats'),
      element('p', 'Last 7 days · ' + appearances, 'small muted'));
    content.append(overview.panel, sampled);
  }

  const purchaseColumns = ['Item', 'Win rate', 'Matches', 'Avg. buy time', 'Avg. net worth'];
  const purchaseRows = buys => buys.map(row => [itemEntry(row.item), ...purchaseCells(row.result)]);

  const refreshLane = limit => lane.results.replaceChildren(reportTable('Lane items', purchaseColumns,
    purchaseRows(detail.lanes[limit]), 'No lane purchases meet the match minimum.'));
  const laneControls = element('div', undefined, 'stats-lane-controls');
  laneControls.append(element('span', 'Net worth at purchase', 'small muted'),
    segmented('Maximum lane net worth', Object.keys(detail.lanes).map(limit => [limit, '< ' + number.format(limit)]),
      '6000', refreshLane));
  const lane = reportCard('Lane items', laneControls);
  refreshLane('6000');

  const first = reportCard('First Tier 4 purchase',
    element('span', number.format(detail.firstMatches) + ' qualifying matches', 'small muted'));
  first.results.append(reportTable('First Tier 4 purchase', purchaseColumns, purchaseRows(detail.firstTierFour),
    'No first Tier 4 purchases meet the match minimum.'));

  let category = 'weapon';
  let mode = 'exact';
  const categoryNames = [['weapon', 'Weapon'], ['vitality', 'Vitality'], ['spirit', 'Spirit']];
  const controls = segmented('Investment at first crossing', [['exact', 'Exactly 4,800'], ['crossing', '4,800+']],
    mode, value => { mode = value; refreshSpikes(); });
  const spikes = reportCard('4,800-soul investment', controls);
  const spikeControls = element('div', undefined, 'stats-spike-controls');
  const spikeCount = element('span', undefined, 'small muted');
  spikeControls.append(segmented('Item category', categoryNames, category, value => {
    category = value;
    refreshSpikes();
  }), spikeCount);
  spikes.panel.insertBefore(spikeControls, spikes.results);
  function refreshSpikes() {
    const exact = mode === 'exact';
    const selected = exact ? detail.exactSpikes : detail.spikes;
    const matches = (exact ? detail.exactMatches : detail.spikeMatches)[category];
    spikeCount.textContent = number.format(matches) + ' qualifying matches';
    const rows = selected[category].map(row => {
      const build = element('div', undefined, 'stats-build');
      build.append(...row.items.map(itemEntry));
      return exact ? [build, ...purchaseCells(row.result)]
        : [build, number.format(row.investment), ...purchaseCells(row.result)];
    });
    const extraColumns = exact ? [] : ['Investment'];
    const label = categoryNames.find(([value]) => value === category)[1];
    spikes.results.replaceChildren(reportTable(label + ' investment', ['Items held', ...extraColumns,
      ...purchaseColumns.slice(1)], rows, 'No item combinations meet the match minimum.'));
  }
  refreshSpikes();

  const notes = element('details', undefined, 'method stats-method');
  notes.append(element('summary', 'Sample and ranking'),
    element('p', `Scanned ${number.format(detail.matchesScanned)} of up to ${number.format(detail.sampleLimit)} ranked matches sampled across the selected window. `
      + `Rows need at least ${detail.minimumMatches} matches and are ranked by the lower confidence bound of their win rate. `
      + 'Investment uses current shop prices and the items held at the first crossing.'));
  content.append(lane.panel, first.panel, spikes.panel, notes);
}

function statsMetrics(measures) {
  const metrics = element('dl', undefined, 'surface stats-kpis');
  for (const [label, value] of measures) {
    const metric = element('div');
    metric.append(element('dt', label, 'small muted'), element('dd', value));
    metrics.append(metric);
  }
  return metrics;
}

function renderItem(detail, facts) {
  const { item, overview } = detail;
  const category = item.category && item.category[0].toUpperCase() + item.category.slice(1);
  showProfile(item.name, item.icon, item.category, [category, 'Tier ' + number.format(item.tier),
    number.format(item.cost) + ' souls', ...facts, detail.selectedHero && detail.selectedHero + ' filter']);
  if (overview) {
    content.append(statsMetrics([
      ['Buyer matches', number.format(overview.matches)], ['Win rate', displayRate(overview.winRate)],
      ['Purchase rate', displayRate(overview.purchaseRate)],
      ['Avg. buy time', overview.buyTime == null ? '—' : purchaseTime(overview.buyTime)],
      ['Sell rate', displayRate(overview.sellRate)],
    ]));
  }

  const sections = element('div', undefined, 'stats-item-grid');
  const buyers = reportCard('Top heroes by purchases', detail.selectedHero && element('span', 'All heroes', 'small muted'));
  buyers.results.append(reportTable('Top heroes by purchases', ['Hero', 'Win rate', 'Buyer matches'],
    detail.byHero.map(hero => [statsEntry('hero', hero, filters), displayRate(hero.winRate),
      number.format(hero.matches)]), 'No heroes have enough buyer matches.'));
  const timing = reportCard('Net worth at purchase');
  timing.results.append(reportTable('Net worth at purchase', ['Souls', 'Win rate', 'Buyer matches', 'Avg. buy time'],
    detail.netWorth.map(row => [`${number.format(row.from)}–${number.format(row.from + 4999)}`,
      displayRate(row.wins + row.losses ? row.wins / (row.wins + row.losses) : null),
      number.format(row.matches), purchaseTime(row.buyTime)]), 'No net worth ranges have enough buyer matches.'));
  sections.append(buyers.panel, timing.panel);
  content.append(sections);
}

async function load() {
  const validKind = kind === 'hero' || kind === 'item';
  if (!validKind || !/^[1-9][0-9]{0,9}$/.test(id ?? '')) {
    message(status, 'Choose a hero or item from the stats list.');
    return;
  }

  message(status, kind === 'hero' ? 'Analyzing ranked purchases…' : 'Loading item stats…');
  retry.hidden = true;
  content.replaceChildren();
  try {
    const response = await fetch('stats-detail.json?' + params);
    const detail = await response.json();
    if (!response.ok) throw new Error(detail.error || 'Stats are temporarily unavailable.');
    const facts = [windowNames[params.get('window') ?? '7d'], rankRangeLabel(params)];
    if (kind === 'hero') renderHero(detail.purchases ?? detail, facts, detail.purchases ? detail : null);
    else renderItem(detail, facts);
    message(status, '');
  } catch (error) {
    message(status, error instanceof SyntaxError ? 'Stats are temporarily unavailable.' : error.message);
    retry.hidden = false;
  }
}

retry.addEventListener('click', load);
load();
