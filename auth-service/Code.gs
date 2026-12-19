/**
 * AVIP Auth: one login for all AVIP Solar internal apps
 * (AVIP Solar Sales, AVIP Solar Installation, AVIP Solar Expense, Bihar Solar Circle).
 *
 * Bound to the Google Sheet "AVIP Team Directory (Confidential)".
 * That sheet is never shared. Phones never call this script directly:
 * each app's own backend script forwards login / PIN / session checks here,
 * signed with SERVER_KEY.
 *
 * Setup (once, from the AVIP Google account that owns the Team Directory):
 *   1. Open the Team Directory → Extensions → Apps Script → paste this file → Save.
 *   2. Run "setup" once and allow access. Copy the SERVER KEY it prints in the log.
 *   3. Deploy → New deployment → Web app → Execute as: Me, Who has access: Anyone → Deploy.
 *   4. Put the /exec URL and the SERVER KEY into each app backend (AUTH_URL, AUTH_KEY).
 * After any change to this file: Deploy → Manage deployments → Edit → Version: New version.
 *
 * Users tab (one row per person):
 *   Employee ID | Name | Mobile | Designation | Team | Status | Sales App Role |
 *   Installation App Role | Expense App Role | Solar Circle Role | PIN | PIN Salt | Must Set PIN |
 *   Failed Attempts | Locked Until | Device ID | Last Login | Added On
 *
 *   PIN: the office types a temporary 4-digit PIN. At first login the person
 *   chooses their own PIN; only a salted, scrambled code (starting with #) is kept.
 *   To reset a forgotten PIN: type a new temporary 4-digit PIN in the PIN cell.
 *   Status "Disabled" blocks the person from every app within 5 minutes.
 *   A blank app role means the person cannot open that app.
 *
 * App access is managed on the web dashboard (erp.avipsolar.in → Users) by the founders: roles, Active / Disabled,
 * new people, temporary PINs. After the move to the ERP server (ERP_MASTER = 1 in Script Properties) this script
 * only passes every login question on to the server, and this sheet is a copy the server keeps up to date:
 * typing in it changes nothing. Every change made on the dashboard is listed in the "Access Log" tab.
 */

const TZ = 'Asia/Kolkata';
const SESSION_DAYS = 30;          // a login stays valid this long on the phone
const MAX_FAILS = 5;              // wrong PINs before the number is locked
const LOCK_MINUTES = 15;
const VERIFY_CACHE_SECONDS = 300; // a disabled person is blocked within this time

const APP_ROLE_COLUMN = {
  sales: 'Sales App Role',
  installation: 'Installation App Role',
  expense: 'Expense App Role',
  circle: 'Solar Circle Role',
};
const APP_NAME = { sales: 'AVIP Solar Sales', installation: 'AVIP Solar Installation', expense: 'AVIP Solar Expense', circle: 'Bihar Solar Circle' };

const WEAK_PINS = ['0000', '1111', '2222', '3333', '4444', '5555', '6666', '7777', '8888', '9999',
  '1234', '2345', '3456', '4567', '5678', '6789', '4321', '9876', '1212', '1122', '0123', '1004', '2580'];

// ------------------------------------------------------------------ web app

function doGet() {
  return out({ ok: true, app: 'AVIP Auth' });
}

function doPost(e) {
  try {
    const d = JSON.parse(e.postData.contents);
    if (!d.serverKey || d.serverKey !== serverKey()) return out({ ok: false, error: 'Not allowed' });
    // the ERP server's own questions (the move, and the copy of its changes back into this sheet)
    if (String(d.kind).indexOf('erp') === 0) { const r = erpBridge_(d) || {}; r.ok = true; return out(r); }
    // after the move the ERP server is the login service: every question is passed on to it, unchanged
    if (erpMoved_()) return erpForward_(e.postData.contents);
    const handler = HANDLERS[d.kind];
    if (!handler) return out({ ok: false, error: 'unknown kind' });
    if (!APP_ROLE_COLUMN[d.app]) return out({ ok: false, error: 'Unknown app' });
    const result = handler(d) || {};
    result.ok = true;
    return out(result);
  } catch (err) {
    return out({ ok: false, error: String((err && err.message) || err) });
  }
}

function out(o) {
  return ContentService.createTextOutput(JSON.stringify(o)).setMimeType(ContentService.MimeType.JSON);
}

const HANDLERS = {
  login: login,
  setPin: setPin,
  verify: verify,
  users: users,
  directory: directory,
  setAccess: setAccess,
  addUser: addUser,
  editUser: editUser,
  deleteUser: deleteUser,
  resetPin: resetPin,
};

/** Run once from the editor. */
function setup() {
  secret();
  Logger.log('SERVER KEY (put it in each app backend as AUTH_KEY): ' + serverKey());
  Logger.log('Now deploy as a web app (Execute as: Me, Who has access: Anyone).');
}

/** Run from the editor if the server key ever leaks. Then update AUTH_KEY in every app backend. */
function newServerKey() {
  PropertiesService.getScriptProperties().deleteProperty('SERVER_KEY');
  Logger.log('New SERVER KEY: ' + serverKey());
}

/** Run from the editor to log every phone out at once (e.g. after a lost phone). */
function logoutEveryone() {
  PropertiesService.getScriptProperties().deleteProperty('SECRET');
  secret();
  Logger.log('All sessions ended. Everyone must log in again.');
}

// ------------------------------------------------------------------ secrets

function prop(name, make) {
  const p = PropertiesService.getScriptProperties();
  let v = p.getProperty(name);
  if (!v) {
    v = make();
    p.setProperty(name, v);
  }
  return v;
}

function secret() { return prop('SECRET', function () { return Utilities.getUuid() + Utilities.getUuid(); }); }
function serverKey() { return prop('SERVER_KEY', function () { return 'avk_' + Utilities.getUuid().replace(/-/g, ''); }); }

function b64(bytes) { return Utilities.base64EncodeWebSafe(bytes).replace(/=+$/, ''); }

function hashPin(pin, salt) {
  let h = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, secret() + '|' + salt + '|' + pin);
  // stretch it, so a copied sheet cannot be guessed quickly
  for (let i = 0; i < 500; i++) h = Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, h.concat(Utilities.newBlob(salt).getBytes()));
  return '#' + b64(h).slice(0, 40);
}

function tokenFor(u, app) {
  const exp = Math.floor(Date.now() / 1000) + SESSION_DAYS * 86400;
  return u.id + '.' + app + '.' + exp.toString(36) + '.' + sign(u, app, exp);
}

/** Signature changes when the PIN changes, so a new PIN ends old sessions. */
function sign(u, app, exp) {
  return b64(Utilities.computeHmacSha256Signature(u.id + '|' + app + '|' + exp + '|' + u.pin, secret())).slice(0, 32);
}

function sameText(a, b) {
  if (a.length !== b.length) return false;
  let r = 0;
  for (let i = 0; i < a.length; i++) r |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return r === 0;
}

// ------------------------------------------------------------------ sheet

function sheet() {
  const sh = SpreadsheetApp.getActiveSpreadsheet().getSheetByName('Users');
  if (!sh) throw new Error('Users tab missing in the Team Directory.');
  return sh;
}

function clean(v) { return String(v === undefined || v === null ? '' : v).trim(); }
function last10(v) { return String(v || '').replace(/\D/g, '').slice(-10); }

/** All people as objects; col(name) gives the 1-based column of a header. */
function readUsers() {
  const sh = sheet();
  const values = sh.getDataRange().getValues();
  const headers = values[0].map(clean);
  const col = function (name, alt, optional) {
    let i = headers.indexOf(name);
    if (i < 0 && alt) i = headers.indexOf(alt);
    if (i < 0 && !optional) throw new Error('Column missing in Users tab: ' + name);
    return i;
  };
  const c = {
    id: col('Employee ID'), name: col('Name'), mobile: col('Mobile'), designation: col('Designation'),
    team: col('Team'), status: col('Status'), pin: col('PIN', 'PIN Hash'), salt: col('PIN Salt'),
    must: col('Must Set PIN'), fails: col('Failed Attempts'), locked: col('Locked Until'),
    device: col('Device ID'), last: col('Last Login'),
    sales: col('Sales App Role'), installation: col('Installation App Role'), expense: col('Expense App Role'),
    circle: col('Solar Circle Role', null, true),
  };
  const list = [];
  for (let r = 1; r < values.length; r++) {
    const v = values[r];
    if (clean(v[c.id]) === '' && clean(v[c.mobile]) === '') continue;
    list.push({
      row: r + 1,
      id: clean(v[c.id]), name: clean(v[c.name]), mobile: last10(v[c.mobile]),
      designation: clean(v[c.designation]), team: clean(v[c.team]),
      active: clean(v[c.status]).toLowerCase() !== 'disabled',
      pin: clean(v[c.pin]), salt: clean(v[c.salt]),
      must: v[c.must] === true || clean(v[c.must]).toUpperCase() === 'TRUE',
      fails: Number(v[c.fails]) || 0,
      locked: v[c.locked] instanceof Date ? v[c.locked] : null,
      roles: { sales: clean(v[c.sales]), installation: clean(v[c.installation]), expense: clean(v[c.expense]),
        circle: c.circle < 0 ? '' : clean(v[c.circle]) },
    });
  }
  return { list: list, col: c, sh: sh };
}

function setCell(sh, row, colIndex, value) {
  sh.getRange(row, colIndex + 1).setValue(value);
}

function info(u, app) {
  return {
    id: u.id, name: u.name, mobile: u.mobile, designation: u.designation, team: u.team,
    role: u.roles[app] || '', roles: u.roles,
  };
}

function logLogin(mobile, app, result, d) {
  try {
    const sh = SpreadsheetApp.getActiveSpreadsheet().getSheetByName('Login Log');
    if (!sh) return;
    sh.appendRow([new Date(), "'" + mobile, APP_NAME[app] || app, result, clean(d.deviceId).slice(0, 60), clean(d.appVersion).slice(0, 20)]);
  } catch (_) {}
}

// ------------------------------------------------------------------ handlers

function login(d) {
  const app = d.app;
  const mobile = last10(d.mobile);
  const pin = clean(d.pin);
  if (mobile.length !== 10) throw new Error('Enter your 10-digit mobile number.');
  if (!/^\d{4}$/.test(pin)) throw new Error('PIN must be 4 digits.');
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const t = readUsers();
    const u = t.list.filter(function (x) { return x.mobile === mobile; })[0];
    if (!u) { logLogin(mobile, app, 'Not registered', d); throw new Error('This mobile number is not registered. Please ask the office.'); }
    if (!u.active) { logLogin(mobile, app, 'Disabled', d); throw new Error('Your login is disabled. Please contact the office.'); }
    if (!u.roles[app]) { logLogin(mobile, app, 'No access to app', d); throw new Error('You do not have access to ' + APP_NAME[app] + '. Please ask the office.'); }
    if (u.locked && u.locked.getTime() > Date.now()) {
      const mins = Math.ceil((u.locked.getTime() - Date.now()) / 60000);
      logLogin(mobile, app, 'Locked', d);
      throw new Error('Too many wrong PINs. Try again after ' + mins + ' minute' + (mins > 1 ? 's' : '') + '.');
    }
    if (!u.pin) { logLogin(mobile, app, 'No PIN set', d); throw new Error('Your PIN is not set yet. Please ask the office for a PIN.'); }

    const isHash = u.pin.charAt(0) === '#';
    const ok = isHash ? sameText(hashPin(pin, u.salt), u.pin) : sameText(pin, u.pin);
    if (!ok) {
      const fails = u.fails + 1;
      if (fails >= MAX_FAILS) {
        setCell(t.sh, u.row, t.col.fails, 0);
        setCell(t.sh, u.row, t.col.locked, new Date(Date.now() + LOCK_MINUTES * 60000));
        logLogin(mobile, app, 'Wrong PIN, locked', d);
        throw new Error('Too many wrong PINs. Locked for ' + LOCK_MINUTES + ' minutes.');
      }
      setCell(t.sh, u.row, t.col.fails, fails);
      logLogin(mobile, app, 'Wrong PIN', d);
      throw new Error('Wrong PIN. ' + (MAX_FAILS - fails) + ' tries left.');
    }
    setCell(t.sh, u.row, t.col.fails, 0);
    setCell(t.sh, u.row, t.col.locked, '');
    setCell(t.sh, u.row, t.col.last, new Date());
    if (clean(d.deviceId)) setCell(t.sh, u.row, t.col.device, clean(d.deviceId).slice(0, 60));
    logLogin(mobile, app, 'OK', d);
    return { user: info(u, app), token: tokenFor(u, app), mustSetPin: !isHash || u.must };
  } finally {
    lock.releaseLock();
  }
}

function setPin(d) {
  const app = d.app;
  const pin = clean(d.newPin);
  if (!/^\d{4}$/.test(pin)) throw new Error('PIN must be 4 digits.');
  if (WEAK_PINS.indexOf(pin) >= 0) throw new Error('This PIN is too easy. Choose another.');
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const t = readUsers();
    const u = checkToken(t.list, d.token, app);
    if (u.pin.charAt(0) !== '#' && u.pin === pin) throw new Error('Choose a PIN different from the office PIN.');
    const salt = Utilities.getUuid().replace(/-/g, '').slice(0, 16);
    const hash = hashPin(pin, salt);
    setCell(t.sh, u.row, t.col.pin, hash);
    setCell(t.sh, u.row, t.col.salt, salt);
    setCell(t.sh, u.row, t.col.must, false);
    u.pin = hash;
    u.salt = salt;
    return { user: info(u, app), token: tokenFor(u, app) };
  } finally {
    lock.releaseLock();
  }
}

/** Called by app backends on every request. Cached for a few minutes. */
function verify(d) {
  const app = d.app;
  const tok = clean(d.token);
  const cache = CacheService.getScriptCache();
  const key = 'v_' + b64(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, app + '|' + tok)).slice(0, 40);
  const hit = cache.get(key);
  if (hit) return JSON.parse(hit);
  const u = checkToken(readUsers().list, tok, app);
  const res = { user: info(u, app), mustSetPin: u.pin.charAt(0) !== '#' || u.must };
  cache.put(key, JSON.stringify(res), VERIFY_CACHE_SECONDS);
  return res;
}

function checkToken(list, token, app) {
  const parts = clean(token).split('.');
  if (parts.length !== 4 || parts[1] !== app) throw new Error('SESSION: Please login again.');
  const exp = parseInt(parts[2], 36);
  if (!exp || exp * 1000 < Date.now()) throw new Error('SESSION: Your login has expired. Please login again.');
  const u = list.filter(function (x) { return x.id === parts[0]; })[0];
  if (!u || !u.active || !u.roles[app]) throw new Error('SESSION: Your access has changed. Please login again.');
  if (!sameText(sign(u, app, exp), parts[3])) throw new Error('SESSION: Please login again.');
  return u;
}

/** Active people who can use the app, for lists inside it (no PINs, no mobiles of others unless needed). */
function users(d) {
  return {
    users: readUsers().list
      .filter(function (u) { return u.active && u.roles[d.app]; })
      .map(function (u) { return { id: u.id, name: u.name, mobile: u.mobile, team: u.team, designation: u.designation, role: u.roles[d.app] }; }),
  };
}

// ------------------------------------------------------------------ access set from the web dashboard

// Roles each app understands. A value already used in the sheet's column is accepted too.
const ROLE_CHOICES = {
  sales: ['Sales Executive', 'Manager', 'Founder', 'Franchisee', 'Backend Team'],
  installation: ['Sales', 'Manager', 'Dispatch', 'Installation'],
  expense: ['Member', 'Approver', 'Accounts', 'Admin'],
  circle: ['Founder', 'Sales Manager', 'Sales Executive', 'Accountant', 'Dispatch'],
};
// Apps whose role column exists in the Users tab (Solar Circle Role is optional in older sheets).
function roleApps_(all) { return Object.keys(ROLE_CHOICES).filter(function (app) { return !all.col || all.col[app] === undefined || all.col[app] >= 0; }); }

/** The person asking must be an active founder: Sales App Role "Founder" or Expense App Role "Admin". */
function founderOnly_(list, byId) {
  const by = list.filter(function (x) { return x.id !== '' && x.id === clean(byId); })[0];
  if (!by || !by.active || (by.roles.sales !== 'Founder' && by.roles.expense !== 'Admin')) throw new Error('Only a founder can see or change app access.');
  return by;
}

function roleChoices_(list) {
  const out = {};
  Object.keys(ROLE_CHOICES).forEach(function (app) {
    const all = ROLE_CHOICES[app].slice();
    list.forEach(function (u) { if (u.roles[app] && all.indexOf(u.roles[app]) < 0) all.push(u.roles[app]); });
    out[app] = all;
  });
  return out;
}

function personOut_(u) {
  return { id: u.id, name: u.name, mobile: u.mobile, designation: u.designation, team: u.team, active: u.active,
    roles: { sales: u.roles.sales, installation: u.roles.installation, expense: u.roles.expense, circle: u.roles.circle || '' } };
}

/** Everyone in the Users tab (disabled people and people without any app too), for the founders' Users page. No PINs. */
function directory(d) {
  const list = readUsers().list;
  founderOnly_(list, d.byId);
  return { people: list.map(personOut_), choices: roleChoices_(list) };
}

/**
 * A founder sets one person's app roles and Status. d: { byId, id, roles: { sales, installation, expense }, active }.
 * Only what is sent is changed. A founder cannot take away their own founder access or disable themselves
 * (another founder does that), so the dashboard can never be left without a founder by one wrong click.
 */
function setAccess(d) {
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const all = readUsers();
    const by = founderOnly_(all.list, d.byId);
    const hits = all.list.filter(function (x) { return x.id !== '' && x.id === clean(d.id); });
    if (hits.length !== 1) throw new Error(hits.length ? 'Two people have this Employee ID in the Team Directory. Correct the sheet first.' : 'This person is not in the Team Directory.');
    const u = hits[0];
    const choices = roleChoices_(all.list);
    const changes = [];
    const roles = d.roles || {};
    roleApps_(all).forEach(function (app) {
      if (roles[app] === undefined || roles[app] === null) return;
      const want = clean(roles[app]);
      if (want === u.roles[app]) return;
      if (want !== '' && choices[app].indexOf(want) < 0) throw new Error('"' + want + '" is not a role of ' + APP_NAME[app] + '.');
      if (u.id === by.id && ((app === 'sales' && u.roles.sales === 'Founder') || (app === 'expense' && u.roles.expense === 'Admin')))
        throw new Error('You cannot change your own founder role. Ask another founder to do it.');
      changes.push({ col: all.col[app], value: want, text: APP_ROLE_COLUMN[app] + ': ' + (u.roles[app] || 'none') + ' → ' + (want || 'none') });
    });
    if (d.active === true || d.active === false) {
      if (d.active !== u.active) {
        if (!d.active && u.id === by.id) throw new Error('You cannot disable yourself. Ask another founder to do it.');
        changes.push({ col: all.col.status, value: d.active ? 'Active' : 'Disabled', text: 'Status: ' + (u.active ? 'Active' : 'Disabled') + ' → ' + (d.active ? 'Active' : 'Disabled') });
      }
    }
    changes.forEach(function (c) { setCell(all.sh, u.row, c.col, c.value); });
    if (changes.length) accessLog_(by, u, changes.map(function (c) { return c.text; }).join('; '));
    const after = readUsers().list.filter(function (x) { return x.row === u.row; })[0];
    return { person: personOut_(after), changed: changes.map(function (c) { return c.text; }) };
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
}

/** Writes one line in the Access Log. Never a PIN. */
function accessLog_(by, u, text) {
  const book = SpreadsheetApp.getActiveSpreadsheet();
  let log = book.getSheetByName('Access Log');
  if (!log) { log = book.insertSheet('Access Log'); log.appendRow(['When', 'Changed By', 'Person', 'Employee ID', 'Change']); }
  log.appendRow([new Date(), by.name, u.name, u.id, text]);
}

function tempPin_(v) {
  const pin = clean(v);
  if (!/^\d{4}$/.test(pin)) throw new Error('The temporary PIN must be 4 digits.');
  return pin;
}

/** A founder adds a person. d: { byId, name, mobile, designation, team, roles, pin }. The next Employee ID is given. */
function addUser(d) {
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const all = readUsers();
    const by = founderOnly_(all.list, d.byId);
    const name = clean(d.name).slice(0, 80), mobile = last10(d.mobile), pin = tempPin_(d.pin);
    if (!name) throw new Error('Enter the name.');
    if (mobile.length !== 10) throw new Error('Enter the 10-digit mobile number.');
    if (all.list.some(function (x) { return x.mobile === mobile; })) throw new Error('This mobile number is already in the Team Directory.');
    const choices = roleChoices_(all.list), roles = d.roles || {};
    roleApps_(all).forEach(function (app) {
      const want = clean(roles[app]);
      if (want !== '' && choices[app].indexOf(want) < 0) throw new Error('"' + want + '" is not a role of ' + APP_NAME[app] + '.');
    });
    let top = 0;
    all.list.forEach(function (x) { const m = /^AVIP(\d+)$/.exec(x.id); if (m) top = Math.max(top, Number(m[1])); });
    // an Employee ID is never given twice: the IDs of deleted people are still in the Access Log
    const logSheet = SpreadsheetApp.getActiveSpreadsheet().getSheetByName('Access Log');
    if (logSheet && logSheet.getLastRow() > 1) logSheet.getDataRange().getValues().forEach(function (r) { const m = /^AVIP(\d+)$/.exec(clean(r[3])); if (m) top = Math.max(top, Number(m[1])); });
    const id = 'AVIP' + (top + 1 < 1000 ? ('00' + (top + 1)).slice(-3) : String(top + 1));
    const headers = all.sh.getRange(1, 1, 1, all.sh.getLastColumn()).getValues()[0].map(clean);
    const row = headers.map(function () { return ''; });
    const put = function (c, v) { if (c >= 0) row[c] = v; };
    put(all.col.id, id); put(all.col.name, name); put(all.col.mobile, mobile);
    put(all.col.designation, clean(d.designation).slice(0, 60)); put(all.col.team, clean(d.team).slice(0, 40));
    put(all.col.status, 'Active'); put(all.col.pin, pin); put(all.col.salt, ''); put(all.col.must, true); put(all.col.fails, 0);
    roleApps_(all).forEach(function (app) { put(all.col[app], clean(roles[app])); });
    put(headers.indexOf('Added On'), new Date());
    all.sh.appendRow(row);
    accessLog_(by, { name: name, id: id }, 'Added. ' + roleApps_(all).map(function (app) { return APP_ROLE_COLUMN[app] + ': ' + (clean(roles[app]) || 'none'); }).join('; '));
    const after = readUsers().list.filter(function (x) { return x.id === id; })[0];
    return { person: personOut_(after) };
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
}

function oneUser_(all, id) {
  const hits = all.list.filter(function (x) { return x.id !== '' && x.id === clean(id); });
  if (hits.length !== 1) throw new Error(hits.length ? 'Two people have this Employee ID. Correct the directory first.' : 'This person is not in the Team Directory.');
  return hits[0];
}

/** A founder corrects a person's name, mobile number, designation or team. Only what is sent is changed. */
function editUser(d) {
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const all = readUsers();
    const by = founderOnly_(all.list, d.byId), u = oneUser_(all, d.id), changes = [];
    const set = function (key, label, value) {
      if (value === undefined || value === null) return;
      if (value === u[key]) return;
      changes.push({ col: all.col[key], value: value, text: label + ': ' + (u[key] || 'blank') + ' → ' + (value || 'blank') });
    };
    if (d.name !== undefined) { if (!clean(d.name)) throw new Error('Enter the name.'); set('name', 'Name', clean(d.name).slice(0, 80)); }
    if (d.mobile !== undefined) {
      const m = last10(d.mobile);
      if (m.length !== 10) throw new Error('Enter the 10-digit mobile number.');
      if (all.list.some(function (x) { return x.mobile === m && x.row !== u.row; })) throw new Error('This mobile number belongs to someone else in the Team Directory.');
      set('mobile', 'Mobile', m);
    }
    if (d.designation !== undefined) set('designation', 'Designation', clean(d.designation).slice(0, 60));
    if (d.team !== undefined) set('team', 'Team', clean(d.team).slice(0, 40));
    changes.forEach(function (c) { setCell(all.sh, u.row, c.col, c.value); });
    if (changes.length) accessLog_(by, u, changes.map(function (c) { return c.text; }).join('; '));
    return { person: personOut_(readUsers().list.filter(function (x) { return x.row === u.row; })[0]), changed: changes.map(function (c) { return c.text; }) };
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
}

/**
 * A founder deletes a person who has left, for good: the line is removed from the Users tab, so the mobile number can no
 * longer log in anywhere and can be given to a new person. Only a person who is already Disabled can be deleted (two steps,
 * so one wrong click removes nobody), and never oneself. The Access Log keeps who deleted whom; the Employee ID is not reused.
 */
function deleteUser(d) {
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const all = readUsers();
    const by = founderOnly_(all.list, d.byId), u = oneUser_(all, d.id);
    if (u.id === by.id) throw new Error('You cannot delete yourself. Ask another founder to do it.');
    if (u.active) throw new Error('Set the Status to Disabled first. Only a disabled person can be deleted.');
    accessLog_(by, u, 'Deleted. Mobile ' + u.mobile + (u.designation ? '; ' + u.designation : '') + (u.team ? '; team ' + u.team : '') + '; ' +
      roleApps_(all).map(function (app) { return APP_ROLE_COLUMN[app] + ': ' + (u.roles[app] || 'none'); }).join('; '));
    all.sh.deleteRow(u.row);
    return { deleted: personOut_(u) };
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
}

/**
 * A founder gives a person a temporary 4-digit PIN (forgotten PIN, or a locked number). The person is logged out
 * everywhere, logs in with it once and must then choose their own PIN. The PIN itself is never written to the log.
 */
function resetPin(d) {
  const lock = LockService.getScriptLock();
  lock.waitLock(20000);
  try {
    const all = readUsers();
    const by = founderOnly_(all.list, d.byId), u = oneUser_(all, d.id), pin = tempPin_(d.pin);
    setCell(all.sh, u.row, all.col.pin, pin);
    setCell(all.sh, u.row, all.col.salt, '');
    setCell(all.sh, u.row, all.col.must, true);
    setCell(all.sh, u.row, all.col.fails, 0);
    setCell(all.sh, u.row, all.col.locked, '');
    accessLog_(by, u, 'Temporary PIN given');
    return { person: personOut_(u) };
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
}

// ------------------------------------------------------------------ the move to the ERP server

function erpMoved_() { return PropertiesService.getScriptProperties().getProperty('ERP_MASTER') === '1'; }

/** After the move: the question goes to the ERP server as it came, and its answer goes back as it is. */
function erpForward_(text) {
  const url = PropertiesService.getScriptProperties().getProperty('ERP_URL');
  let body = '';
  for (let attempt = 0; attempt < 2 && !body; attempt++) {
    try {
      body = UrlFetchApp.fetch(url, { method: 'post', contentType: 'text/plain', payload: text, muteHttpExceptions: true, followRedirects: true }).getContentText();
      JSON.parse(body);
    } catch (e) { body = ''; Utilities.sleep(700); }
  }
  if (!body) return out({ ok: false, error: 'Login service did not answer. Try again in a minute.' });
  return ContentService.createTextOutput(body).setMimeType(ContentService.MimeType.JSON);
}

/**
 * What the ERP server may ask (it comes through the Expense office script, which holds this script's key):
 *  erpState   – has the move happened, and how far the copy back into this sheet has got
 *  erpExport  – exact copy of every tab, with the two keys the server needs to keep every PIN and login valid
 *  erpCutover – on: this script passes every login question to the server; off: it answers from this sheet again
 *  erpMirror  – after the move: the server's changes written into this sheet, in order, never twice
 */
function erpBridge_(d) {
  const props = PropertiesService.getScriptProperties();
  const book = SpreadsheetApp.getActiveSpreadsheet();
  if (d.kind === 'erpState') return { master: erpMoved_(), mirrorSeq: Number(props.getProperty('ERP_MIRROR_SEQ') || 0) };
  const lock = LockService.getScriptLock();
  lock.waitLock(25000);
  try {
    if (d.kind === 'erpExport') {
      return { at: Date.now(), secret: secret(), authKey: serverKey(),
        // worked out here with the real key: the server must get the same answers before it may take over
        check: { pin: hashPin('4826', 'c0ffee1234567890'), sig: sign({ id: 'CHECK', pin: '#check' }, 'expense', 1900000000),
          digest: b64(Utilities.computeDigest(Utilities.DigestAlgorithm.SHA_256, 'expense|token')) },
        sheets: book.getSheets().map(function (sh) {
          const nr = sh.getLastRow(), nc = sh.getLastColumn();
          const vals = nr && nc ? sh.getRange(1, 1, nr, nc).getValues() : [];
          return { name: sh.getName(), rows: vals.map(function (r) { return r.map(function (v) { return v instanceof Date ? { d: v.getTime() } : v; }); }) };
        }) };
    }
    if (d.kind === 'erpCutover') {
      if (d.on) {
        if (!/^https:\/\/erp\.avipsolar\.in\//.test(String(d.url || ''))) throw new Error('The server address is missing.');
        props.setProperty('ERP_URL', String(d.url)); props.setProperty('ERP_MASTER', '1');
        if (d.resetMirror) props.setProperty('ERP_MIRROR_SEQ', '0');
      } else props.deleteProperty('ERP_MASTER');
      return { master: !!d.on };
    }
    if (d.kind === 'erpMirror') {
      let last = Number(props.getProperty('ERP_MIRROR_SEQ') || 0), done = 0;
      (d.batches || []).forEach(function (b) {
        if (!(b.seq > last)) return; // sent twice: already written
        (b.ops || []).forEach(function (op) { erpMirrorOp_(book, op); });
        last = b.seq; done++;
        props.setProperty('ERP_MIRROR_SEQ', String(last));
      });
      SpreadsheetApp.flush();
      return { mirrorSeq: last, applied: done };
    }
  } finally {
    try { lock.releaseLock(); } catch (_) {}
  }
  throw new Error('unknown kind');
}

/** One change from the server: { s: tab, del: row } or { s: tab, set: [[row, col, value], …] }. */
function erpMirrorOp_(book, op) {
  const sh = book.getSheetByName(op.s) || book.insertSheet(op.s);
  if (op.del) { if (op.del <= sh.getMaxRows()) sh.deleteRow(op.del); return; }
  // text that looks like a number (a PIN code, a salt made only of digits) is written as text, or the sheet would turn it into a number
  const val = function (v) { return v && typeof v === 'object' && 'd' in v ? new Date(v.d) : (typeof v === 'string' && /^[+-]?\d[\d.,eE+-]*$/.test(v) ? "'" + v : v); };
  const cells = (op.set || []).slice().sort(function (a, b) { return a[0] - b[0] || a[1] - b[1]; });
  let i = 0;
  while (i < cells.length) {
    let j = i; // cells side by side in one row are written together
    while (j + 1 < cells.length && cells[j + 1][0] === cells[i][0] && cells[j + 1][1] === cells[j][1] + 1) j++;
    const r = cells[i][0], c = cells[i][1], n = j - i + 1;
    if (r > sh.getMaxRows()) sh.insertRowsAfter(sh.getMaxRows(), r - sh.getMaxRows() + 200);
    if (c + n - 1 > sh.getMaxColumns()) sh.insertColumnsAfter(sh.getMaxColumns(), c + n - 1 - sh.getMaxColumns());
    sh.getRange(r, c, 1, n).setValues([cells.slice(i, j + 1).map(function (x) { return val(x[2]); })]);
    i = j + 1;
  }
}
