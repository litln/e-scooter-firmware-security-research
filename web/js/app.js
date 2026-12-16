import { BleDevice, BleLog, propertySummary } from './bleDevice.js';
import { NinebotSession, SessionStatus } from './ninebotSession.js';
import { NinebotSessionV2, V2_DASHBOARD } from './ninebotSessionV2.js';
import { DASHBOARD } from './ninebotRegisters.js';
import { hex } from './util.js';

// Legacy fail() messages that mean "nothing answered at all" rather than "answered, but then
// something else went wrong" (e.g. pairing timeout, bad auth) -- only these are worth silently
// retrying on the newer Encryption2 protocol, since a vehicle that got further than this IS
// speaking the legacy protocol and switching away from it would just be confusing.
const LEGACY_NO_ANSWER_PATTERNS = [/Nordic UART service/, /No response to INIT/];

const log = new BleLog();
const ble = new BleDevice(log);
let session = null;

// --- DOM refs ---
const el = (id) => document.getElementById(id);
const connectBtn = el('connectBtn');
const connectStatus = el('connectStatus');
const extraServicesInput = el('extraServices');
const tabsNav = el('tabs');
const inspectorPanel = el('inspector');
const ninebotPanel = el('ninebot');
const logPanel = el('log');
const logOutput = el('logOutput');
const handshakeBtn = el('handshakeBtn');
const handshakeStatus = el('handshakeStatus');
const protocolBadge = el('protocolBadge');
const pairingCallout = el('pairingCallout');
const pairingProgressBar = el('pairingProgressBar');
const pairingProgressText = el('pairingProgressText');
const manualPasswordInput = el('manualPasswordInput');
const useManualPasswordBtn = el('useManualPasswordBtn');
const forgetPasswordBtn = el('forgetPasswordBtn');
const manualPasswordMsg = el('manualPasswordMsg');
const registerTableBody = document.querySelector('#registerTable tbody');
const stepEls = {
  uart: document.querySelector('.step[data-step="uart"]'),
  init: document.querySelector('.step[data-step="init"]'),
  pair: document.querySelector('.step[data-step="pair"]'),
  auth: document.querySelector('.step[data-step="auth"]'),
};
const STEP_ORDER = ['uart', 'init', 'pair', 'auth'];

if (!BleDevice.isSupported) {
  el('unsupported').classList.remove('hidden');
  connectBtn.disabled = true;
}

// --- Tabs ---
document.querySelectorAll('.tab-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.tab-btn').forEach((b) => b.classList.remove('active'));
    btn.classList.add('active');
    [inspectorPanel, ninebotPanel, logPanel].forEach((p) => p.classList.add('hidden'));
    el(btn.dataset.tab).classList.remove('hidden');
  });
});

// --- Log tab ---
log.onEntry((entry) => {
  const time = new Date(entry.timestamp).toLocaleTimeString('en-US', { hour12: false });
  const prefix = { tx: 'TX', rx: 'RX', info: '**', error: '!!' }[entry.direction] ?? '??';
  const hexPart = entry.bytes ? `  [${hex(entry.bytes)}]` : '';
  logOutput.textContent += `${time} ${prefix} ${entry.message}${hexPart}\n`;
  logOutput.scrollTop = logOutput.scrollHeight;
});

// --- Connect flow ---
connectBtn.addEventListener('click', async () => {
  try {
    connectStatus.textContent = 'Opening device picker...';
    const extra = extraServicesInput.value.split(',').map((s) => s.trim()).filter(Boolean);
    await ble.requestDevice(extra);
    connectStatus.textContent = `Connecting to ${ble.device.name || ble.device.id}...`;
    await ble.connect();
    connectStatus.textContent = `Connected: ${ble.device.name || ble.device.id}`;
    tabsNav.classList.remove('hidden');
    renderInspector();
    session = null;
    renderHandshakeStatus(SessionStatus.NOT_STARTED);
    handshakeBtn.disabled = false;
    renderRegisterTable();
  } catch (err) {
    connectStatus.textContent = `Failed: ${err.name ?? ''} ${err.message ?? err}`;
  }
});

// --- Inspector tab ---
function renderInspector() {
  inspectorPanel.innerHTML = '';
  if (ble.services.length === 0) {
    inspectorPanel.textContent = 'No services visible (see the Web Bluetooth limitation note in the footer).';
    return;
  }
  for (const { service, characteristics } of ble.services) {
    const block = document.createElement('div');
    block.className = 'service-block';
    const title = document.createElement('div');
    title.innerHTML = `<strong>Service</strong> <span class="mono">${service.uuid}</span>`;
    block.appendChild(title);
    for (const characteristic of characteristics) {
      block.appendChild(renderCharacteristicRow(characteristic));
    }
    inspectorPanel.appendChild(block);
  }
}

function renderCharacteristicRow(characteristic) {
  const row = document.createElement('div');
  row.className = 'char-row';
  const header = document.createElement('div');
  header.innerHTML = `<span class="mono">${characteristic.uuid}</span> &mdash; ${propertySummary(characteristic.properties)}`;
  row.appendChild(header);

  const controls = document.createElement('div');
  controls.className = 'row';

  const resultLine = document.createElement('div');
  resultLine.className = 'result';

  if (characteristic.properties.read) {
    const readBtn = document.createElement('button');
    readBtn.className = 'secondary';
    readBtn.textContent = 'Read';
    readBtn.addEventListener('click', async () => {
      const result = await ble.readCharacteristic(characteristic);
      resultLine.textContent = result.ok ? `data=${hex(result.value)}` : `error: ${result.error?.name}: ${result.error?.message}`;
      resultLine.classList.toggle('error', !result.ok);
    });
    controls.appendChild(readBtn);
  }
  if (characteristic.properties.notify || characteristic.properties.indicate) {
    let subscribed = false;
    const subBtn = document.createElement('button');
    subBtn.className = 'secondary';
    subBtn.textContent = 'Subscribe';
    subBtn.addEventListener('click', async () => {
      const result = await ble.setNotificationsEnabled(characteristic, !subscribed, (bytes) => {
        resultLine.textContent = `notify: ${hex(bytes)}`;
        resultLine.classList.remove('error');
      });
      if (result.ok) {
        subscribed = !subscribed;
        subBtn.textContent = subscribed ? 'Unsubscribe' : 'Subscribe';
      } else {
        resultLine.textContent = `error: ${result.error?.name}: ${result.error?.message}`;
        resultLine.classList.add('error');
      }
    });
    controls.appendChild(subBtn);
  }

  row.appendChild(controls);
  row.appendChild(resultLine);
  return row;
}

// --- Ninebot status tab ---
// Unified across both protocols: legacy (ninebotSession.js) and Encryption2 (ninebotSessionV2.js)
// share the string values 'NOT_STARTED' / 'AWAITING_PAIRING_BUTTON' / 'AUTHENTICATED' / 'FAILED',
// so a single map covers both -- only the in-between phase names differ per protocol, and each
// still lands on the same 4-step tracker. AUTHENTICATING (V2 only, the AUTH phase) shares step
// index 3 with "Authenticated" since legacy has no separate visible phase for it.
const STEP_FOR_STATUS = {
  NOT_STARTED: -1,
  LOOKING_FOR_UART: 0,
  LOOKING_FOR_SERVICE: 0,
  AWAITING_INIT: 1,
  EXCHANGING_CHALLENGE: 1,
  AWAITING_PAIRING_BUTTON: 2,
  AUTHENTICATING: 3,
  AUTHENTICATED: 4, // past the last step -- all done
};
const STATUS_LABELS = {
  NOT_STARTED: 'Not started',
  LOOKING_FOR_UART: 'Looking for Nordic UART service...',
  LOOKING_FOR_SERVICE: 'Looking for the Ninebot/Nordic UART service (Encryption2)...',
  AWAITING_INIT: 'Exchanging session key (INIT)...',
  EXCHANGING_CHALLENGE: 'Exchanging the pairing challenge (PRE_COMM)...',
  AWAITING_PAIRING_BUTTON: 'Waiting for you to confirm pairing on the scooter...',
  AUTHENTICATING: 'Verifying the pairing password (AUTH)...',
  AUTHENTICATED: 'Authenticated — handshake succeeded',
};
let lastLiveStep = 0;

function renderHandshakeStatus(status, failReason) {
  handshakeStatus.textContent = status === SessionStatus.FAILED
    ? `Failed: ${failReason ?? ''}`
    : (STATUS_LABELS[status] ?? status);
  handshakeStatus.classList.toggle('error', status === SessionStatus.FAILED);

  const isV2 = session instanceof NinebotSessionV2;
  protocolBadge.classList.toggle('hidden', status === SessionStatus.NOT_STARTED);
  protocolBadge.classList.toggle('v2', isV2);
  protocolBadge.textContent = isV2 ? 'Encryption2 (Max G3-class)' : 'Legacy';

  if (status !== SessionStatus.FAILED && status in STEP_FOR_STATUS) {
    lastLiveStep = STEP_FOR_STATUS[status];
  }
  STEP_ORDER.forEach((key, i) => {
    const el2 = stepEls[key];
    el2.classList.remove('is-active', 'is-done', 'is-failed');
    if (status === SessionStatus.FAILED) {
      if (i < lastLiveStep) el2.classList.add('is-done');
      else if (i === lastLiveStep) el2.classList.add('is-failed');
    } else if (i < lastLiveStep) {
      el2.classList.add('is-done');
    } else if (i === lastLiveStep) {
      el2.classList.add('is-active');
    }
  });

  const waitingForButton = status === SessionStatus.AWAITING_PAIRING_BUTTON;
  pairingCallout.classList.toggle('hidden', !waitingForButton);
  if (!waitingForButton) {
    pairingProgressBar.style.width = '0%';
    pairingProgressText.innerHTML = '&nbsp;';
  }

  handshakeBtn.disabled = status === SessionStatus.AUTHENTICATED;
  renderRegisterTable();
}

function renderPairingProgress({ attempt, remainingMs, totalMs }) {
  const pct = Math.max(0, Math.min(100, (remainingMs / totalMs) * 100));
  pairingProgressBar.style.width = `${pct}%`;
  const secondsLeft = Math.ceil(remainingMs / 1000);
  pairingProgressText.textContent = `Attempt ${attempt} • ${secondsLeft}s left — still sending pairing requests, this is normal.`;
}

let pendingManualPassword = null; // set via the "Use this password" button below

useManualPasswordBtn.addEventListener('click', () => {
  const clean = manualPasswordInput.value.replace(/[^0-9a-fA-F]/g, '');
  if (clean.length !== 32) {
    pendingManualPassword = null;
    manualPasswordMsg.textContent = `Must be 16 bytes (32 hex characters); got ${clean.length}. Not saved.`;
    manualPasswordMsg.style.color = 'var(--warn)';
    return;
  }
  pendingManualPassword = clean;
  manualPasswordMsg.textContent = 'Saved. Click "Run auth handshake" above to connect with it.';
  manualPasswordMsg.style.color = 'var(--accent)';
});

forgetPasswordBtn.addEventListener('click', () => {
  pendingManualPassword = null;
  manualPasswordInput.value = '';
  if (session instanceof NinebotSessionV2 && session.serial) {
    session.forgetSavedPassword(session.serial);
    manualPasswordMsg.textContent = `Cleared the manual password field and forgot the saved password for ${session.serial}.`;
  } else {
    manualPasswordMsg.textContent = 'Cleared the manual password field.';
  }
  manualPasswordMsg.style.color = 'var(--muted)';
});

handshakeBtn.addEventListener('click', async () => {
  if (!ble.device) return;
  handshakeBtn.disabled = true;
  lastLiveStep = 0;

  session = new NinebotSession(ble);
  session.onStatusChange(renderHandshakeStatus);
  session.onPairingProgress(renderPairingProgress);
  let status = await session.start(ble.device?.name);

  if (status === SessionStatus.FAILED && LEGACY_NO_ANSWER_PATTERNS.some((re) => re.test(session.failReason || ''))) {
    session.note('No answer on the legacy protocol -- trying the newer Encryption2 protocol used by the Max G3 and similar models...');
    const v2 = new NinebotSessionV2(ble);
    v2.onStatusChange(renderHandshakeStatus);
    v2.onPairingProgress(renderPairingProgress);
    if (pendingManualPassword) {
      v2.setManualPassword(pendingManualPassword);
      v2.note('Using the manually-entered pairing password; skipping SET_PWD entirely.');
    }
    session = v2;
    lastLiveStep = 0;
    status = await v2.start(ble.device?.name);
  }
  renderRegisterTable();
});

function currentDashboard() {
  return session instanceof NinebotSessionV2 ? V2_DASHBOARD : DASHBOARD;
}

function renderRegisterTable() {
  registerTableBody.innerHTML = '';
  const authenticated = session?.status === SessionStatus.AUTHENTICATED;
  for (const desc of currentDashboard()) {
    const tr = document.createElement('tr');

    const labelTd = document.createElement('td');
    labelTd.textContent = desc.label;
    tr.appendChild(labelTd);

    const valueTd = document.createElement('td');
    valueTd.id = `val-${desc.id}`;
    valueTd.textContent = '(not read yet)';
    tr.appendChild(valueTd);

    const actionsTd = document.createElement('td');
    const readBtn = document.createElement('button');
    readBtn.className = 'secondary';
    readBtn.textContent = 'Read';
    readBtn.disabled = !authenticated;
    readBtn.addEventListener('click', () => doRead(desc, valueTd));
    actionsTd.appendChild(readBtn);

    if (desc.writable) {
      const input = document.createElement('input');
      input.placeholder = 'raw value';
      input.style.width = '80px';
      input.style.marginLeft = '8px';
      const writeBtn = document.createElement('button');
      writeBtn.className = 'secondary';
      writeBtn.textContent = 'Write';
      writeBtn.disabled = !authenticated;
      writeBtn.style.marginLeft = '4px';
      writeBtn.addEventListener('click', () => doWrite(desc, input, valueTd));
      actionsTd.appendChild(input);
      actionsTd.appendChild(writeBtn);
    }
    tr.appendChild(actionsTd);
    registerTableBody.appendChild(tr);
  }
}

async function doRead(desc, valueTd) {
  try {
    const value = await session.readRegister(desc);
    valueTd.textContent = `= ${value}`;
    valueTd.classList.remove('error');
  } catch (err) {
    valueTd.textContent = `error: ${err.message}`;
    valueTd.classList.add('error');
  }
}

async function doWrite(desc, input, valueTd) {
  const value = parseInt(input.value, 10);
  if (Number.isNaN(value)) return;
  try {
    await session.writeRegisterLe16(desc, value);
    await doRead(desc, valueTd);
  } catch (err) {
    valueTd.textContent = `error: ${err.message}`;
    valueTd.classList.add('error');
  }
}
