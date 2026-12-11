const API = '/api/v1';
const money = new Intl.NumberFormat('en-GB', { style: 'currency', currency: 'GBP' });
const $ = (selector, root = document) => root.querySelector(selector);
const tokens = {};

async function call(path, { as, headers = {}, body, type = 'application/json', method = body ? 'POST' : 'GET' } = {}, again = true) {
  if (as) headers.Authorization = `Bearer ${await tokenOf(as)}`;
  if (body) headers['Content-Type'] = type;
  const response = await fetch(API + path, { method, headers, body });
  if (response.status === 401 && as && again) { // tokens expire after half an hour
    delete tokens[as];
    return call(path, { as, headers, body, type, method }, false);
  }
  const text = await response.text();
  const json = response.headers.get('Content-Type')?.includes('json');
  return { status: response.status, ok: response.ok, headers: response.headers, data: json ? JSON.parse(text) : text };
}

async function must(path, options) {
  const response = await call(path, options);
  if (!response.ok) throw new Error(response.data.detail ?? `Request failed with ${response.status}`);
  return response.data;
}

// One login per account and page load; concurrent callers share the same promise
function tokenOf(name) {
  tokens[name] ??= must('/auth/token', { body: JSON.stringify({ email: `${name}@example.com`, password: 'demo1234' }) })
    .then(t => t.accessToken)
    .catch(e => { delete tokens[name]; throw e; });
  return tokens[name];
}

const place = (productId, key = crypto.randomUUID(), quantity = 1) => call('/orders', {
  as: 'ana', headers: { 'Idempotency-Key': key }, body: JSON.stringify({ items: [{ productId, quantity }] }),
});

const newProduct = (name, price, stock) => must('/products', {
  as: 'admin', body: JSON.stringify({ sku: `LAB-${crypto.randomUUID()}`, name, price, stock }),
});

// The demo gateway signs the webhook; the page then delivers it like the real gateway would
async function webhook(orderId, amount) {
  const { body, signature } = await must(`/demo/webhook?orderId=${orderId}&amount=${amount}`, { as: 'admin' });
  return () => must('/webhooks/payments', { headers: { 'X-Signature': signature }, body }).then(r => r.result);
}

function experiment(id, run) {
  const section = document.getElementById(id);
  const button = $('button', section);
  const start = async () => {
    button.disabled = true;
    $('#alert').hidden = true;
    $('.result', section).replaceChildren();
    try {
      await run(section);
    } catch (e) {
      $('#alert').textContent = `${e.message}. This page needs the application running with the demo profile.`;
      $('#alert').hidden = false;
    } finally {
      button.disabled = false;
    }
  };
  button.addEventListener('click', start);
  return start;
}

function dots(section, count) {
  const cells = Array.from({ length: count }, () => document.createElement('i'));
  $('.dots', section).replaceChildren(...cells);
  return cells;
}

function say(section, headline, detail) {
  const strong = document.createElement('strong');
  strong.textContent = headline;
  $('.result', section).replaceChildren(strong, ` ${detail}`);
}

function fill(section, rows) {
  const table = $('table', section);
  $('tbody', table).replaceChildren(...rows.map(columns => {
    const row = document.createElement('tr');
    columns.forEach(text => { row.insertCell().textContent = text; });
    return row;
  }));
  table.hidden = false;
}

experiment('sale', async section => {
  const product = await newProduct('Flash sale item', 99.9, 10);
  await tokenOf('ana');
  const cells = dots(section, 60);
  const started = performance.now();
  const results = await Promise.all(cells.map(async cell => {
    const { status } = await place(product.id);
    cell.className = status === 201 ? 'yes' : 'no';
    return status;
  }));
  const elapsed = Math.round(performance.now() - started);
  const sold = results.filter(s => s === 201).length;
  const refused = results.filter(s => s === 409).length;
  const { stock } = await must(`/products/${product.id}`);
  const failed = results.length - sold - refused;
  say(section, `${sold} sold, ${refused} politely refused, ${stock} left in stock.`,
    `${sold + stock === 10 ? 'Every unit is accounted for.' : 'The units do not add up!'}${failed ? ` ${failed} requests failed.` : ''} ${elapsed} ms.`);
});

experiment('retry', async section => {
  const product = await newProduct('Retry item', 49.9, 100);
  await tokenOf('ana');
  const key = crypto.randomUUID();
  const ids = new Set();
  await Promise.all(dots(section, 30).map(async cell => {
    const { ok, headers, data } = await place(product.id, key);
    if (!ok) {
      cell.className = 'no';
      return;
    }
    cell.className = headers.get('Idempotent-Replayed') === 'true' ? 'same' : 'yes';
    ids.add(data.id);
  }));
  const { stock } = await must(`/products/${product.id}`);
  say(section, `${ids.size} order, ${100 - stock} unit sold.`, 'Green created the order, blue got the same order back.');
});

experiment('payment', async section => {
  const product = await newProduct('Payment item', 100, 10);
  const order = async () => (await place(product.id)).data;
  const rows = [];

  const repeated = await order();
  const deliver = await webhook(repeated.id, 100);
  const results = await Promise.all(Array.from({ length: 5 }, deliver));
  rows.push(['Sent the same payment 5 times at once', `Applied ${results.filter(r => r === 'APPLIED').length}, ignored ${results.filter(r => r === 'DUPLICATE').length}`]);

  const late = await order();
  await must(`/orders/${late.id}/cancel`, { as: 'ana', method: 'POST' });
  await (await webhook(late.id, 100))();
  rows.push(['Charged for a cancelled order', await reviewReason(late.id)]);

  const cheap = await order();
  await (await webhook(cheap.id, 0.01))();
  rows.push(['Charged £0.01 for a £100 order', await reviewReason(cheap.id)]);

  await (await webhook(repeated.id, 100))();
  rows.push(['Charged twice for one order', await reviewReason(repeated.id)]);

  fill(section, rows);
  const kept = rows.every(([, outcome]) => !outcome.startsWith('Not found'));
  say(section, kept ? 'No charge was lost.' : 'A charge was lost!', 'What cannot be applied waits for a refund instead of disappearing into an error log.');
});

async function reviewReason(orderId) {
  const pending = await must('/payments/review', { as: 'admin' });
  const found = pending.find(p => p.orderId === orderId);
  return found ? `Kept for review: ${found.reason}` : 'Not found';
}

experiment('reconcile', async section => {
  const to = new Date();
  const from = new Date(to - 7 * 86_400_000);
  const period = new URLSearchParams({ from: from.toISOString(), to: to.toISOString() });
  const csv = await must(`/demo/settlement.csv?${period}`, { as: 'admin' });
  const started = performance.now();
  const run = await must(`/reconciliations?${period}`, { as: 'admin', type: 'text/csv', body: csv });
  const elapsed = Math.round(performance.now() - started);
  const names = {
    MISSING_PAYMENT: 'Settled, but we have no record of it',
    MISSING_IN_SETTLEMENT: 'Paid, but the gateway did not settle it',
    AMOUNT_MISMATCH: 'The amounts differ',
    REFUND_DUE: 'Refund due: the order could not take the money',
    SETTLED_TWICE: 'Settled on two different days',
  };
  // A refund is only clear with its reason: the payment review list has it
  const review = run.discrepancies.some(d => d.kind === 'REFUND_DUE') ? await must('/payments/review', { as: 'admin' }) : [];
  const why = {
    ORDER_CANCELLED: 'the order had been cancelled',
    TOO_LATE: 'it was paid after the deadline',
    ALREADY_PAID: 'the order was already paid',
    AMOUNT_MISMATCH: 'the amount was wrong',
    UNKNOWN_ORDER: 'there is no such order',
  };
  const label = d => {
    const reason = d.kind === 'REFUND_DUE' && review.find(p => p.orderId === d.orderId)?.reason;
    return reason ? `Refund due: ${why[reason] ?? reason}` : names[d.kind];
  };
  fill(section, run.discrepancies.slice(0, 8).map(d => [
    label(d),
    d.recordedAmount === null ? '' : money.format(d.recordedAmount),
    d.settledAmount === null ? '' : money.format(d.settledAmount),
  ]));
  say(section, `${run.discrepancyCount} problems found in ${run.lines} payments.`, `${elapsed} ms.`);
});

const report = experiment('report', async section => {
  const day = date => date.toISOString().slice(0, 10);
  const days = Array.from({ length: 30 }, (_, i) => day(new Date(Date.now() - (29 - i) * 86_400_000)));
  const started = performance.now();
  const data = await must(`/reports/sales?from=${days[0]}&to=${days.at(-1)}`, { as: 'admin' });
  const elapsed = Math.round(performance.now() - started);
  const byDay = new Map(data.days.map(d => [d.day, d]));
  const most = Math.max(1, ...data.days.map(d => d.revenue));
  $('.chart', section).replaceChildren(...days.map(d => {
    const bar = document.createElement('i');
    const revenue = byDay.get(d)?.revenue ?? 0;
    bar.style.height = `${(revenue / most) * 100}%`;
    bar.title = `${d}: ${money.format(revenue)}`;
    return bar;
  }));
  const best = data.topProducts[0];
  say(section, `${money.format(data.revenue)} in sales.`, `Best seller: ${best ? `${best.name}, ${best.units} units` : 'none yet'}. ${elapsed} ms.`);
});

report();
