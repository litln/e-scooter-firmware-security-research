import { BleDevice, BleLog, propertySummary } from './bleDevice.js';
import { NinebotSession, SessionStatus } from './ninebotSession.js';
import { DASHBOARD } from './ninebotRegisters.js';
import { hex } from './util.js';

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
const pairingCallout = el('pairingCallout');
const pairingProgressBar = el('pairingProgressBar');
const pairingProgressText = el('pairingProgressText');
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
    session = new NinebotSession(ble);
    session.onStatusChange(renderHandshakeStatus);
    session.onPairingProgress(renderPairingProgress);
    renderHandshakeStatus(session.status);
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
// Which step is "current" for each status -- everything before it is done, everything after is
// still pending. FAILED keeps whatever step was current when it broke, marked as failed instead.
const STEP_FOR_STATUS = {
  [SessionStatus.NOT_STARTED]: -1,
  [SessionStatus.LOOKING_FOR_UART]: 0,
  [SessionStatus.AWAITING_INIT]: 1,
  [SessionStatus.AWAITING_PAIRING_BUTTON]: 2,
  [SessionStatus.AUTHENTICATED]: 4, // past the last step -- all done
};
let lastLiveStep = 0;

function renderHandshakeStatus(status, failReason) {
  const labels = {
    [SessionStatus.NOT_STARTED]: 'Not started',
    [SessionStatus.LOOKING_FOR_UART]: 'Looking for Nordic UART service...',
    [SessionStatus.AWAITING_INIT]: 'Exchanging session key (INIT)...',
    [SessionStatus.AWAITING_PAIRING_BUTTON]: 'Waiting for you to confirm pairing on the scooter...',
    [SessionStatus.AUTHENTICATED]: 'Authenticated — handshake succeeded',
    [SessionStatus.FAILED]: `Failed: ${failReason ?? ''}`,
  };
  handshakeStatus.textContent = labels[status] ?? status;
  handshakeStatus.classList.toggle('error', status === SessionStatus.FAILED);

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

handshakeBtn.addEventListener('click', async () => {
  if (!session) return;
  handshakeBtn.disabled = true;
  lastLiveStep = 0;
  await session.start(ble.device?.name);
});

function renderRegisterTable() {
  registerTableBody.innerHTML = '';
  const authenticated = session?.status === SessionStatus.AUTHENTICATED;
  for (const desc of DASHBOARD) {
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
