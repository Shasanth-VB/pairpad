import { merge, moveCursor } from "./merge.js";

const $ = (id) => document.getElementById(id);
const EXTENSIONS = { java: "java", python: "py", javascript: "js", c: "c", "c++": "cpp" };
const SEND_DELAY = 150;

let me = null;
let room = null;
let socket = null;
let retryTimer = null;

// The code as the server last sent it, and the version number that goes with it.
let base = "";
let version = 0;
let waiting = false; // true while the server has not answered our last edit
let sendTimer = null;
let newestOnThisSocket = 0;

// ---------- talking to the server ----------

async function api(method, path, body) {
  const options = { method, headers: {} };
  if (method !== "GET") {
    options.headers["Content-Type"] = "application/json";
    options.body = JSON.stringify(body ?? {});
  }
  const response = await fetch("/api" + path, options);
  const data = await response.json();
  if (!response.ok) throw Object.assign(new Error(data.error), { status: response.status });
  return data;
}

function showNotice(text) {
  $("notice").textContent = text;
  $("notice").hidden = false;
  clearTimeout(showNotice.timer);
  showNotice.timer = setTimeout(() => ($("notice").hidden = true), 4000);
}

/** Runs an action and shows any error in the notice bar. */
function guard(action) {
  return async (event) => {
    event?.preventDefault();
    try {
      await action(event);
    } catch (error) {
      if (error.status === 401 && me) return showLogin();
      showNotice(error.message || "Could not reach the server.");
    }
  };
}

// ---------- screens ----------

function show(screen) {
  for (const id of ["login", "lobby", "room"]) $(id).hidden = id !== screen;
  $("account").hidden = screen === "login";
}

function showLogin() {
  me = null;
  leaveSocket();
  show("login");
  $("username").focus();
}

async function showLobby() {
  leaveSocket();
  room = null;
  history.replaceState(null, "", location.pathname);
  const rooms = await api("GET", "/rooms");
  $("whoami").textContent = me.username;
  $("no-rooms").hidden = rooms.length > 0;
  $("room-list").replaceChildren(...rooms.map(roomRow));
  show("lobby");
}

function roomRow(r) {
  const button = document.createElement("button");
  button.className = "room-row";
  button.append(span(r.name, "room-name"), span(r.language, "muted"), span(accessLabel(r.access), "muted"));
  button.onclick = () => openRoom(r);
  const item = document.createElement("li");
  item.append(button);
  return item;
}

function span(text, className) {
  const element = document.createElement("span");
  element.textContent = text;
  element.className = className;
  return element;
}

const accessLabel = (access) => ({ HOST: "Host", EDIT: "Can edit", READ: "Read only" })[access];

// ---------- the room ----------

function openRoom(r) {
  leaveSocket();
  room = r;
  history.replaceState(null, "", "#" + r.code);
  $("whoami").textContent = me.username;
  $("room-name").textContent = r.name;
  $("room-language").textContent = r.language;
  $("room-code").textContent = r.code;
  $("chat-log").replaceChildren();
  $("members").replaceChildren();
  $("output").textContent = "";
  $("last-edit").textContent = "";
  $("stdin").value = "";
  setCode("");
  setAccess("READ");
  show("room");
  connect();
}

function connect() {
  setStatus("Connecting");
  const scheme = location.protocol === "https:" ? "wss" : "ws";
  const current = new WebSocket(`${scheme}://${location.host}/ws/rooms/${room.code}`);
  socket = current;
  newestOnThisSocket = 0;
  current.onmessage = (event) => socket === current && receive(JSON.parse(event.data));
  current.onclose = (event) => {
    if (socket !== current) return;
    socket = null;
    setStatus("Offline");
    $("code").readOnly = true;
    if (event.code === 1000 || event.code === 1008) {
      // The server ended this on purpose: disbanded, logged out or not allowed in.
      showNotice(event.reason || "You are no longer in this room.");
      guard(showLobby)();
    } else {
      retryTimer = setTimeout(connect, 2000);
    }
  };
}

function leaveSocket() {
  clearTimeout(retryTimer);
  clearTimeout(sendTimer);
  sendTimer = null;
  waiting = false;
  const old = socket;
  socket = null;
  old?.close();
  base = "";
  version = 0;
}

function receive(message) {
  switch (message.type) {
    case "welcome":
      // After a lost connection, anything typed but not sent is merged back in here.
      catchUp(message);
      $("chat-log").replaceChildren(...message.chat.map(chatLine));
      scrollChat();
      setStatus("Live");
      scheduleSend();
      break;
    case "resync":
      catchUp(message);
      scheduleSend();
      break;
    case "accepted":
      base = sent;
      version = message.version;
      newestOnThisSocket = message.version;
      $("last-edit").textContent = "Last edit by you";
      waiting = false;
      scheduleSend();
      break;
    case "code":
      if (message.version <= version) break; // already have it
      takeServerCode(message.code, message.version);
      $("last-edit").textContent = "Last edit by " + message.by;
      scheduleSend();
      break;
    case "stale":
      // Someone else got in first. Their code has already arrived and been merged, so try again.
      waiting = false;
      scheduleSend();
      break;
    case "denied":
      base = message.code;
      version = message.version;
      waiting = false;
      setCode(message.code);
      showNotice("You have read-only access, so that change was not saved.");
      break;
    case "members":
      showMembers(message.members);
      break;
    case "chat":
      $("chat-log").append(chatLine(message.message));
      scrollChat();
      break;
    case "error":
      waiting = false;
      showNotice(message.message);
      break;
  }
}

let sent = "";

/** The full code from the server, after joining or after the server lost touch for a while. */
function catchUp(message) {
  if (waiting && message.code === sent) base = sent; // our last edit did arrive, only the reply was lost
  if (message.version >= newestOnThisSocket) takeServerCode(message.code, message.version);
  waiting = false;
}

function scheduleSend() {
  if (!sendTimer) sendTimer = setTimeout(sendEdit, SEND_DELAY);
}

/** Only one edit is in flight at a time. Typing during the wait goes out with the next one. */
function sendEdit() {
  sendTimer = null;
  const code = $("code").value;
  if (waiting || code === base || $("code").readOnly || socket?.readyState !== WebSocket.OPEN) return;
  sent = code;
  waiting = true;
  socket.send(JSON.stringify({ type: "edit", baseVersion: version, code }));
}

function takeServerCode(code, newVersion) {
  setCode(merge(base, $("code").value, code));
  base = code;
  version = newVersion;
  newestOnThisSocket = newVersion;
}

function setCode(text) {
  const box = $("code");
  if (box.value !== text) {
    const before = box.value;
    const start = moveCursor(box.selectionStart, before, text);
    const end = moveCursor(box.selectionEnd, before, text);
    const { scrollTop, scrollLeft } = box;
    box.value = text;
    box.setSelectionRange(start, end);
    box.scrollTop = scrollTop;
    box.scrollLeft = scrollLeft;
  }
  drawLineNumbers();
}

function drawLineNumbers() {
  const count = $("code").value.split("\n").length;
  if (drawLineNumbers.count !== count) {
    drawLineNumbers.count = count;
    $("lines").textContent = Array.from({ length: count }, (_, i) => i + 1).join("\n");
  }
  $("lines").scrollTop = $("code").scrollTop;
}

function setAccess(access) {
  $("code").readOnly = access === "READ";
  $("access").textContent = accessLabel(access);
  $("disband").hidden = access !== "HOST";
  $("leave").hidden = access === "HOST";
}

function setStatus(text) {
  $("status").textContent = text;
  $("status").dataset.state = text;
}

function showMembers(members) {
  const mine = members.find((m) => m.userId === me.id);
  if (!mine) return;
  setAccess(mine.access);
  if (mine.access === "READ") setCode(base); // drop typing that can no longer be shared
  scheduleSend();
  $("members").replaceChildren(...members.map((m) => {
    const item = document.createElement("li");
    item.append(span(m.online ? "Online" : "Away", m.online ? "dot online" : "dot"), span(m.username, "member-name"));
    if (mine.access === "HOST" && m.access !== "HOST") {
      const select = document.createElement("select");
      select.setAttribute("aria-label", "Access for " + m.username);
      select.append(new Option("Read only", "READ"), new Option("Can edit", "EDIT"));
      select.value = m.access;
      select.onchange = guard(() => api("PUT", `/rooms/${room.code}/members/${m.userId}`, { access: select.value }));
      item.append(select);
    } else {
      item.append(span(accessLabel(m.access), "muted"));
    }
    return item;
  }));
}

function chatLine(m) {
  const item = document.createElement("li");
  const time = new Date(m.sentAt).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
  item.append(span(m.username, "chat-name"), span(time, "muted"), span(m.text, "chat-text"));
  return item;
}

const scrollChat = () => ($("chat-log").scrollTop = $("chat-log").scrollHeight);

// ---------- buttons and forms ----------

$("login-form").onsubmit = guard(async (event) => {
  const action = event.submitter?.value === "register" ? "register" : "login";
  me = await api("POST", "/auth/" + action, { username: $("username").value, password: $("password").value });
  $("password").value = "";
  await start();
});

$("logout").onclick = guard(async () => {
  leaveSocket();
  await api("POST", "/auth/logout");
  showLogin();
});

$("home").onclick = guard(async () => me && showLobby());

$("create-form").onsubmit = guard(async () => {
  const created = await api("POST", "/rooms", { name: $("new-name").value, language: $("new-language").value });
  $("new-name").value = "";
  openRoom(created);
});

$("join-form").onsubmit = guard(async () => {
  const code = $("join-code").value.trim();
  const joined = await api("POST", `/rooms/${encodeURIComponent(code)}/join`);
  $("join-code").value = "";
  openRoom(joined);
});

$("copy-code").onclick = guard(async () => {
  await navigator.clipboard.writeText(room.code);
  showNotice("Room code copied.");
});

$("leave").onclick = guard(async () => {
  const code = room.code;
  leaveSocket();
  await api("POST", `/rooms/${code}/leave`);
  await showLobby();
});

$("disband").onclick = () => $("disband-dialog").showModal();
$("disband-dialog").onclose = guard(async () => {
  if ($("disband-dialog").returnValue !== "disband") return;
  $("disband-dialog").returnValue = "";
  const code = room.code;
  leaveSocket();
  await api("DELETE", "/rooms/" + code);
  await showLobby();
});

$("run").onclick = guard(async () => {
  $("run").disabled = true;
  $("output").textContent = "Running...";
  try {
    const result = await api("POST", `/rooms/${room.code}/run`, { code: $("code").value, stdin: $("stdin").value });
    $("output").textContent = result.output;
  } catch (error) {
    $("output").textContent = "";
    throw error;
  } finally {
    $("run").disabled = false;
  }
});

$("download").onclick = () => {
  const link = document.createElement("a");
  link.href = URL.createObjectURL(new Blob([$("code").value], { type: "text/plain" }));
  link.download = "main." + EXTENSIONS[room.language];
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 1000);
};

$("chat-form").onsubmit = guard(async () => {
  const text = $("chat-text").value.trim();
  if (!text) return;
  if (socket?.readyState !== WebSocket.OPEN) throw new Error("You are offline. Try again in a moment.");
  socket.send(JSON.stringify({ type: "chat", text }));
  $("chat-text").value = "";
});

$("code").oninput = () => {
  drawLineNumbers();
  scheduleSend();
};
$("code").onscroll = drawLineNumbers;
$("code").onkeydown = (event) => {
  // Tab types spaces. Escape first lets keyboard users tab out of the editor.
  if (event.key === "Escape") $("code").dataset.leave = "yes";
  else if (event.key === "Tab" && !event.shiftKey && !$("code").readOnly && !$("code").dataset.leave) {
    event.preventDefault();
    const box = $("code");
    box.setRangeText("    ", box.selectionStart, box.selectionEnd, "end");
    box.oninput();
  } else if (event.key !== "Tab") delete $("code").dataset.leave;
};

/** After login, or on a page refresh: go back to the room in the address, or to the list. */
async function start() {
  const code = location.hash.slice(1);
  const known = code && (await api("GET", "/rooms")).find((r) => r.code === code);
  if (known) openRoom(known);
  else await showLobby();
}

try {
  me = await api("GET", "/auth/me");
  await start();
} catch {
  showLogin();
}
