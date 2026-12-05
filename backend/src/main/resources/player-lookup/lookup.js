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

function rate(label, data, className) {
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
  block.append(element('span', `${data.wins} of ${data.matches} won`, 'count'));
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
