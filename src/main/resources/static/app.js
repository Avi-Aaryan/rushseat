'use strict';
const el = id => document.getElementById(id);
const txt = (id, value) => { el(id).textContent = value; };
let show, seat = 'C4', active, sample, busy = false, offset = 0;
const now = () => Date.now() + offset;
const url = () => '/api/shows/' + show.id;
const seatUrl = () => url() + '/seats/' + seat;
async function api(path, method = 'GET', body) {
  const response = await fetch(path, {
    method,
    headers: body ? {'Content-Type': 'application/json'} : {},
    body: body ? JSON.stringify(body) : undefined
  });
  if (!response.ok) {
    if (response.status === 409) throw new Error('The hold expired or was replaced.');
    throw new Error('Request failed (' + response.status + '). Start a new show or retry.');
  }
  return response.json();
}
function message(title, details) {
  txt('result', title);
  txt('details', details);
}
function controls() {
  const current = show?.seats.find(s => s.code === seat);
  el('race').disabled = !current || current.state !== 'AVAILABLE' || busy || !!active;
  el('confirm').hidden = !active;
  el('confirm').disabled = busy;
  el('buyers').disabled = busy || !!active;
  el('fresh').disabled = busy;
  txt('chosen', seat);
  txt('race', busy ? 'Working…' : 'Run race →');
  document.querySelectorAll('.seat').forEach(b => {
    b.disabled = busy || !!active || b.dataset.state !== 'AVAILABLE';
  });
}
function render() {
  const grid = el('seats');
  grid.replaceChildren();
  txt('available', show.seats.filter(s => s.state === 'AVAILABLE').length + ' / 48 FREE');
  for (const s of show.seats) {
    const b = document.createElement('button');
    const chosen = s.code === seat;
    b.className = 'seat ' + (chosen && s.state === 'AVAILABLE' ? 'selected' : s.state.toLowerCase());
    b.textContent = s.code;
    b.dataset.state = s.state;
    b.setAttribute('aria-label', s.code + ', ' + s.state.toLowerCase());
    b.setAttribute('aria-pressed', String(chosen));
    b.onclick = () => { seat = s.code; render(); message('Seat ' + seat + ' selected', 'Run a race to place a 90-second hold.'); };
    grid.append(b);
  }
  controls();
}
async function refresh() {
  const [next, audit] = await Promise.all([api(url()), api(url() + '/audit')]);
  show = next;
  offset = show.nowMs - Date.now();
  txt('audit', (audit.valid ? '✓ History verified' : 'History mismatch') + '  /  ' +
    audit.transitions + ' events  /  ' + audit.bookings + ' booked');
  render();
}
async function run(action) {
  if (busy) return;
  busy = true;
  controls();
  try {
    await action();
  } catch (e) {
    message(e.message, 'If a request timed out, its result may still have been recorded.');
    if (show) { try { await refresh(); } catch { show = null; } }
  } finally {
    busy = false;
    controls();
  }
}
function plot(race) {
  const data = race ? [...race.attempts].sort((a,b) => a.durationMs - b.durationMs) : [];
  const max = Math.max(...data.map(x => x.durationMs), 0.001);
  el('bars').replaceChildren();
  for (const a of data) {
    const bar = document.createElement('div');
    bar.style.height = Math.max(4, a.durationMs / max * 100) + '%';
    if (a.won) bar.style.background = '#ff835b';
    bar.title = 'Buyer ' + a.buyer + ': ' + a.durationMs.toFixed(2) + ' ms';
    el('bars').append(bar);
  }
  el('bars').setAttribute('aria-label',race ? data.length + ' measured service times, maximum ' + max.toFixed(2) + ' ms' : 'No measurements yet');
  txt('wins',race ? race.winners : '–');
  txt('losses',race ? data.length - race.winners : '–');
  txt('p95',race ? race.p95Ms.toFixed(1) : '–');
  el('export').hidden = !race;
}
function reset() {
  return run(async () => {
    show = await api('/api/shows','POST');
    seat = 'C4'; active = sample = null;
    plot(null);
    await refresh();
    message('Seat C4 selected','Run a race to place a 90-second hold.');
  });
}
el('fresh').onclick = reset;
el('buyers').oninput = e => {
  txt('buyersLabel',e.target.value);
  txt('count',e.target.value);
};
el('race').onclick = () => run(async () => {
  const n = el('buyers').value;
  const result = await api(seatUrl() + '/race?buyers=' + n,'POST');
  sample = { seat, result };
  plot(result);
  if (result.winners === 1) {
    active = result.winningHold;
    const winner = result.attempts.find(a => a.won);
    message('Buyer ' + winner.buyer + ' holds ' + seat, 'Choose Confirm booking to keep this seat.');
  } else {
    message('Race returned ' + result.winners + ' holds.', 'Check the event audit before starting another race.');
  }
  await refresh();
});
el('confirm').onclick = () => run(async () => {
  await api(seatUrl() + '/confirm','POST',{ ticket: active.ticket });
  active = null;
  message('Seat ' + seat + ' booked','Pick another available seat to run the next race.');
  await refresh();
});
el('export').onclick = () => {
  if (!sample) return;
  const rows = sample.result.attempts.map(a => [sample.seat,a.buyer,a.won,a.durationMs].join(','));
  const link = document.createElement('a');
  link.href = URL.createObjectURL(new Blob([['seat,buyer,won,duration_ms',...rows].join('\n')],{type:'text/csv'}));
  link.download = 'rushseat-' + sample.seat + '.csv';
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 2000);
};
setInterval(() => {
  if (!active || busy) return;
  const seconds = Math.ceil((active.expiresMs - now()) / 1000);
  if (seconds > 0) txt('details', 'Confirm within ' + seconds + 's or the seat returns to inventory.');
  else {
    active = null;
    message('Hold expired','The winning ticket can no longer confirm this seat.');
    run(refresh);
  }
}, 500);
reset();
