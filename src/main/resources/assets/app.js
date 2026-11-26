// Browser client for the workflow API. Plain JavaScript, no framework and no build step.
//
// Everything shown comes from /api/v1/workflows. Values that users control (names, inputs, outputs, errors) are only
// ever inserted as text (textContent / createTextNode), never as HTML, so they can't run code in the page.
'use strict';

const API = '/api/v1/workflows';
const LIST_LIMIT = 15;
const LIST_REFRESH_MS = 2000;
const DETAILS_REFRESH_MS = 1000;
const FINISHED = new Set(['COMPLETED', 'FAILED']);

const EMPTY_TEMPLATE = {
  name: 'my workflow',
  steps: [
    { id: '00000000-0000-0000-0000-00000000000a', type: 'echo', input: { message: 'hello' } },
    { id: '00000000-0000-0000-0000-00000000000b', type: 'aggregate', dependsOn: ['00000000-0000-0000-0000-00000000000a'] },
  ],
};

const state = {
  offset: 0,
  selectedId: null,
  detailsTimer: null,
  openSections: new Set(), // input/output sections the user expanded; kept open across refreshes
};

// --- DOM helpers -------------------------------------------------------------------------------------------------

/** Creates an element. Children may be elements, or strings/numbers (inserted as text). */
function el(tag, attributes = {}, ...children) {
  const element = document.createElement(tag);
  for (const [name, value] of Object.entries(attributes)) {
    if (value === undefined || value === null || value === false) continue;
    if (name === 'className') element.className = value;
    else if (name === 'style') element.setAttribute('style', value);
    else if (name.startsWith('on')) element.addEventListener(name.slice(2), value);
    else element.setAttribute(name, value === true ? '' : String(value));
  }
  for (const child of children.flat()) {
    if (child === undefined || child === null || child === false) continue;
    element.append(child instanceof Node ? child : document.createTextNode(String(child)));
  }
  return element;
}

const $ = (id) => document.getElementById(id);
const badge = (status) => el('span', { className: `badge ${status}` }, status);
const shortId = (id) => (id ? id.slice(-4) : '');

function formatTime(iso) {
  if (!iso) return '';
  const date = new Date(iso);
  return date.toLocaleTimeString([], { hour12: false }) + '.' + String(date.getMilliseconds()).padStart(3, '0');
}

function formatDuration(ms) {
  if (ms < 1000) return `${Math.round(ms)} ms`;
  if (ms < 60000) return `${(ms / 1000).toFixed(1)} s`;
  return `${Math.floor(ms / 60000)} min ${Math.round((ms % 60000) / 1000)} s`;
}

function showMessage(container, kind, ...content) {
  container.replaceChildren(...content);
  container.className = `message ${kind}`;
  container.hidden = false;
}

// --- API ---------------------------------------------------------------------------------------------------------

/** Calls the API and returns {status, body}. Throws only when the server can't be reached at all. */
async function api(method, path = '', body) {
  const response = await fetch(API + path, {
    method,
    headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
    body,
  });
  let json = null;
  try {
    json = await response.json();
  } catch (ignored) {
    // no JSON body
  }
  return { status: response.status, body: json };
}

/** A readable line for an error response: its message, or the HTTP status. */
function errorText(result) {
  return (result.body && result.body.message) || `HTTP ${result.status}`;
}

// --- Submitting --------------------------------------------------------------------------------------------------

async function loadSampleList() {
  try {
    const response = await fetch('/samples/index.json');
    const files = await response.json();
    for (const file of files) {
      $('sample').append(el('option', { value: file }, file.replace(/\.json$/, '')));
    }
  } catch (e) {
    // Samples are a convenience: without them, the empty template still works.
  }
}

async function onSampleChosen() {
  const file = $('sample').value;
  if (!file) {
    $('definition').value = JSON.stringify(EMPTY_TEMPLATE, null, 2);
    return;
  }
  const response = await fetch(`/samples/${encodeURIComponent(file)}`);
  $('definition').value = JSON.stringify(await response.json(), null, 2);
}

async function submit() {
  const result = $('submit-result');
  let definition;
  try {
    definition = JSON.parse($('definition').value);
  } catch (e) {
    showMessage(result, 'error', `Not valid JSON: ${e.message}`);
    return;
  }

  $('submit').disabled = true;
  try {
    const response = await api('POST', '', JSON.stringify(definition));
    if (response.status === 201) {
      const warnings = response.body.warnings || [];
      showMessage(result, 'ok', 'Submitted ', el('code', {}, response.body.id),
          warnings.length ? issueList('Warnings:', warnings) : null);
      state.offset = 0;
      await refreshList();
      select(response.body.id);
    } else if (response.status === 422) {
      showMessage(result, 'error', response.body.message, issueList('', response.body.errors || []));
    } else {
      showMessage(result, 'error', errorText(response));
    }
  } catch (e) {
    showMessage(result, 'error', `Could not reach the API: ${e.message}`);
  } finally {
    $('submit').disabled = false;
  }
}

/** A list of validation problems, each as "path: message". */
function issueList(title, issues) {
  return el('div', {}, title,
      el('ul', {}, issues.map((issue) => el('li', {}, el('code', {}, issue.path), ': ', issue.message))));
}

// --- Workflow list -----------------------------------------------------------------------------------------------

async function refreshList() {
  try {
    const response = await api('GET', `?limit=${LIST_LIMIT}&offset=${state.offset}`);
    if (response.status !== 200) {
      showMessage($('list-error'), 'error', errorText(response));
      return;
    }
    $('list-error').hidden = true;
    const page = response.body;
    $('workflows').replaceChildren(...page.items.map((workflow) => el('tr', {
      className: workflow.id === state.selectedId ? 'selected' : null,
      onclick: () => select(workflow.id),
      title: workflow.id,
    }, el('td', {}, workflow.name), el('td', {}, badge(workflow.status)), el('td', { className: 'muted' },
        formatTime(workflow.createdAt)))));
    if (page.items.length === 0) {
      $('workflows').replaceChildren(el('tr', {}, el('td', { colspan: 3, className: 'muted' }, 'No workflows yet.')));
    }
    $('newer').disabled = state.offset === 0;
    $('older').disabled = !page.hasMore;
  } catch (e) {
    showMessage($('list-error'), 'error', `Could not reach the API: ${e.message}`);
  }
}

// --- Workflow details --------------------------------------------------------------------------------------------

function select(id) {
  if (location.hash !== `#/workflows/${id}`) {
    location.hash = `#/workflows/${id}`; // triggers onRoute
  } else {
    onRoute();
  }
}

function onRoute() {
  const match = location.hash.match(/^#\/workflows\/([0-9a-fA-F-]{36})$/);
  clearTimeout(state.detailsTimer);
  state.selectedId = match ? match[1] : null;
  state.openSections.clear();
  for (const row of $('workflows').children) {
    row.classList.toggle('selected', row.title === state.selectedId);
  }
  if (state.selectedId) {
    refreshDetails(state.selectedId);
  } else {
    $('details').replaceChildren(el('p', { className: 'placeholder' }, 'Select a workflow, or submit one, to see it run.'));
  }
}

async function refreshDetails(id) {
  clearTimeout(state.detailsTimer);
  let workflow;
  let executions;
  try {
    const [details, history] = await Promise.all([api('GET', `/${id}`), api('GET', `/${id}/executions`)]);
    if (id !== state.selectedId) return; // another workflow was selected meanwhile
    if (details.status !== 200) {
      $('details').replaceChildren(el('div', { className: 'message error' }, errorText(details)));
      if (details.status !== 404) schedule(id);
      return;
    }
    workflow = details.body;
    executions = history.status === 200 ? history.body : [];
  } catch (e) {
    $('details').replaceChildren(el('div', { className: 'message error' }, `Could not reach the API: ${e.message}`));
    schedule(id);
    return;
  }

  renderDetails(workflow, executions);
  if (!FINISHED.has(workflow.status)) schedule(id);
}

function schedule(id) {
  state.detailsTimer = setTimeout(() => refreshDetails(id), DETAILS_REFRESH_MS);
}

function renderDetails(workflow, executions) {
  const header = el('div', { className: 'details-header' },
      el('div', {},
          el('h2', {}, workflow.name, ' ', badge(workflow.status)),
          el('div', { className: 'meta mono' }, workflow.id),
          el('div', { className: 'meta' }, timingSummary(workflow))),
      workflow.status === 'FAILED'
          ? el('button', { type: 'button', onclick: () => retry(workflow.id) }, 'Retry')
          : null);

  $('details').replaceChildren(
      header,
      el('div', { id: 'retry-result', className: 'message', hidden: true }),
      workflow.error ? el('div', { className: 'message error' }, el('div', { className: 'error-text' }, workflow.error)) : null,
      el('h3', {}, 'Timeline'),
      timeline(workflow, executions),
      el('h3', {}, 'Steps'),
      el('div', { className: 'scroll' }, stepsTable(workflow.steps)),
      el('h3', {}, 'Execution history'),
      el('div', { className: 'scroll' }, historyTable(workflow.steps, executions)));
}

function timingSummary(workflow) {
  const parts = [`created ${formatTime(workflow.createdAt)}`];
  if (workflow.startedAt) parts.push(`started ${formatTime(workflow.startedAt)}`);
  if (workflow.finishedAt) {
    parts.push(`finished ${formatTime(workflow.finishedAt)}`,
        `took ${formatDuration(new Date(workflow.finishedAt) - new Date(workflow.startedAt || workflow.createdAt))}`);
  }
  return parts.join(' · ');
}

async function retry(id) {
  const response = await api('POST', `/${id}/retry`);
  if (response.status !== 200) {
    showMessage($('retry-result'), 'error', errorText(response));
    return;
  }
  await refreshList();
  refreshDetails(id);
}

/** A label for a step: the end of its id and its type, e.g. "…000b sleep". */
function stepLabel(step) {
  return `…${shortId(step.id)} ${step.type}`;
}

/** One row per step, one bar per attempt, on a time axis from the first start to the last finish (or now). */
function timeline(workflow, executions) {
  if (executions.length === 0) {
    return el('p', { className: 'muted' }, 'Nothing has run yet.');
  }
  const now = Date.now();
  const start = Math.min(...executions.map((e) => Date.parse(e.startedAt)));
  const end = Math.max(...executions.map((e) => (e.finishedAt ? Date.parse(e.finishedAt) : now)));
  const span = Math.max(end - start, 1);

  const rows = workflow.steps.map((step) => {
    const bars = executions.filter((e) => e.stepId === step.id).map((e) => {
      const from = Date.parse(e.startedAt);
      const to = e.finishedAt ? Date.parse(e.finishedAt) : now;
      const left = ((from - start) / span) * 100;
      const width = Math.max(((to - from) / span) * 100, 0.4);
      const tip = [`attempt ${e.attempt}: ${e.status}`, `worker ${e.workerId}`,
        `${formatTime(e.startedAt)} → ${e.finishedAt ? formatTime(e.finishedAt) : 'running'} (${formatDuration(to - from)})`,
        e.error ? `error: ${e.error}` : null].filter(Boolean).join('\n');
      return el('div', {
        className: `timeline-bar ${e.status}`,
        style: `left: ${left}%; width: ${width}%;`,
        title: tip,
      }, `#${e.attempt}`);
    });
    return el('div', { className: 'timeline-row' },
        el('div', { className: 'timeline-label', title: step.id }, stepLabel(step)),
        el('div', { className: 'timeline-track' }, bars));
  });

  const legend = el('div', { className: 'legend' }, ['RUNNING', 'COMPLETED', 'FAILED', 'ABANDONED'].map((status) =>
      el('span', { style: `--swatch: var(--${status.toLowerCase()})` }, status.toLowerCase())));

  return el('div', { className: 'timeline' }, rows,
      el('div', { className: 'timeline-axis' }, el('div'), el('div', {}, el('span', {}, '0 s'),
          el('span', {}, formatDuration(span)))),
      legend);
}

function stepsTable(steps) {
  const labels = new Map(steps.map((step) => [step.id, `…${shortId(step.id)}`]));
  return el('table', {},
      el('thead', {}, el('tr', {}, ['Step', 'Status', 'Depends on', 'Attempts', 'Worker', 'Next retry', 'Input / output']
          .map((title) => el('th', {}, title)))),
      el('tbody', {}, steps.map((step) => el('tr', {},
          el('td', { className: 'mono', title: step.id }, stepLabel(step)),
          el('td', {}, badge(step.status),
              step.error ? el('div', { className: 'error-text' }, step.error) : null),
          el('td', { className: 'mono' }, step.dependsOn.map((id) => labels.get(id) || id).join(', ') || '—'),
          el('td', { title: 'this round / over its whole life; at most ' + (step.retry.maxRetries + 1) + ' per round' },
              `${step.roundAttempts} / ${step.attempts}`),
          el('td', { className: 'mono' }, step.workerId || ''),
          el('td', {}, step.nextRunAt ? formatTime(step.nextRunAt) : ''),
          el('td', {}, json('input', step.input, `${step.id}:input`),
              step.output ? json('output', step.output, `${step.id}:output`) : null)))));
}

function historyTable(steps, executions) {
  if (executions.length === 0) return el('p', { className: 'muted' }, 'No attempts yet.');
  const labels = new Map(steps.map((step) => [step.id, stepLabel(step)]));
  return el('table', {},
      el('thead', {}, el('tr', {}, ['Step', 'Attempt', 'Status', 'Worker', 'Started', 'Finished', 'Error']
          .map((title) => el('th', {}, title)))),
      el('tbody', {}, executions.map((e) => el('tr', {},
          el('td', { className: 'mono' }, labels.get(e.stepId) || e.stepId),
          el('td', {}, e.attempt),
          el('td', {}, badge(e.status)),
          el('td', { className: 'mono' }, e.workerId),
          el('td', {}, formatTime(e.startedAt)),
          el('td', {}, formatTime(e.finishedAt)),
          el('td', {}, e.error ? el('span', { className: 'error-text' },
              e.error + (e.retryable === false ? ' (not retryable)' : '')) : '')))));
}

/** Collapsible pretty-printed JSON, as text. Stays open across refreshes once the user opens it. */
function json(title, value, key) {
  const section = el('details', { open: state.openSections.has(key) },
      el('summary', {}, title), el('pre', {}, JSON.stringify(value, null, 2)));
  section.addEventListener('toggle', () => {
    if (section.open) state.openSections.add(key);
    else state.openSections.delete(key);
  });
  return section;
}

// --- Start -------------------------------------------------------------------------------------------------------

$('definition').value = JSON.stringify(EMPTY_TEMPLATE, null, 2);
$('sample').addEventListener('change', onSampleChosen);
$('submit').addEventListener('click', submit);
$('newer').addEventListener('click', () => {
  state.offset = Math.max(0, state.offset - LIST_LIMIT);
  refreshList();
});
$('older').addEventListener('click', () => {
  state.offset += LIST_LIMIT;
  refreshList();
});
window.addEventListener('hashchange', onRoute);

loadSampleList();
refreshList().then(onRoute);
setInterval(refreshList, LIST_REFRESH_MS);
