// ── 데이터 ──────────────────────────────────────────────────
// 장부는 장부 폴더의 SQLite DB(ledger.db)에 있고, window.Android(MainActivity.JsBridge)로 읽고 쓴다.
// - 시작 시 고객 목록(잔액 포함)만 읽는다. 기록은 사용 내역·기록 수정을 열 때 해당 고객 것만 읽는다.
// - 변경은 기능별 호출 하나로 저장하고, 성공하면 돌려받은 고객 정보로 화면 모델을 바꾼다.
const HISTORY_ICON =
  '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 3v5h5"/><path d="M3.05 13A9 9 0 1 0 6 5.3L3 8"/><path d="M12 7v5l4 2"/></svg>';

let customers = [];            // [{id, name, phone, deleted, deletedAt, balance}] — 장부 순서
const logCache = new Map();    // 고객 id → 기록 (시간순)
let ready = false;             // 장부가 열려 화면을 그릴 수 있는 상태
let currentCustomerId = null;
let editingLogId = null;
let editingCustomerId = null;  // 고객 등록 팝업이 정보 수정 모드일 때 대상 고객 id
let entryType = "deduct";      // 상세 화면 신규 기록의 종류 (deduct | charge)
let sortKey = null;            // 목록 정렬 기준 (name | balance), null이면 장부 순서 그대로
let sortDir = 1;               // 1 오름차순, -1 내림차순

const $ = (id) => document.getElementById(id);
const won = (n) => Number(n || 0).toLocaleString("ko-KR") + "원";

function escapeHtml(text) {
  const div = document.createElement("div");
  div.textContent = String(text ?? "");
  return div.innerHTML;
}

function nowStamp() {
  const now = new Date();
  const pad = (n) => String(n).padStart(2, "0");
  return `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())} ` +
    `${pad(now.getHours())}:${pad(now.getMinutes())}`;
}

function parseAmount(text) {
  return Number(String(text).replace(/[^\d]/g, ""));
}

const PHONE_RE = /^010-\d{4}-\d{4}$/;

// Android 브리지 호출 — 결과는 JSON 문자열, 실패는 예외
function call(method, ...args) {
  return JSON.parse(Android[method](...args));
}

function findCustomer(id) {
  return customers.find((c) => c.id === id);
}

// 삭제는 소프트 삭제: deleted 플래그만 세우고 기록은 보존
const activeCustomers = () => customers.filter((c) => !c.deleted);
const deletedCustomers = () => customers.filter((c) => c.deleted);

function loadCustomers() {
  customers = call("customers");
  logCache.clear();
}

function logsOf(customerId) {
  if (!logCache.has(customerId)) logCache.set(customerId, call("logs", customerId));
  return logCache.get(customerId);
}

function signedAmount(log) {
  return (log.type === "charge" ? 1 : -1) * Number(log.amount || 0);
}

// 잔액 표시용 클래스: 0원은 회색, 외상(음수)은 빨간색
function moneyClass(balance) {
  if (balance < 0) return " minus";
  return balance === 0 ? " zero" : "";
}

/**
 * 변경 저장: 브리지 호출이 성공하면 돌려받은 고객으로 화면 모델을 바꾸고 그 고객 기록 캐시를 비운다.
 * 실패하면 화면 모델은 그대로 두고 알린다. 성공 시 고객, 실패 시 null
 */
function save(method, args, failMessage) {
  try {
    const updated = call(method, ...args);
    const index = customers.findIndex((c) => c.id === updated.id);
    if (index === -1) customers.push(updated);
    else customers[index] = updated;
    logCache.delete(updated.id);
    setSaveStatus("saved");
    return updated;
  } catch {
    setSaveStatus("error");
    alert(failMessage);
    return null;
  }
}

function setSaveStatus(state, label) {
  const pill = $("saveStatus");
  pill.className = "status-pill";
  if (state === "error") {
    pill.classList.add("is-error");
    pill.textContent = label || "저장 실패";
  } else {
    pill.classList.add("is-saved");
    pill.textContent = label || `저장됨 ${new Date().toTimeString().slice(0, 5)}`;
  }
}

// ── 시작 · 권한 · 장부 폴더 ─────────────────────────────────
const SETUP_TEXT = {
  needsPermission: "장부를 기기 폴더에 저장하려면\n‘모든 파일에 대한 접근’ 권한이 필요합니다.\n설정 화면에서 허용한 뒤 돌아와 주세요.",
  needsFolder: "장부를 저장할 폴더를 지정해주세요.\n장부(ledger.db)와 백업이 이 폴더에 저장되며,\n앱을 지워도 남습니다.",
  error: "장부 폴더를 다시 지정해주세요.",
  older: "장부 폴더의 파일이 앱이 마지막으로 저장한 상태보다\n이전 상태로 바뀌어 있습니다.\n어느 장부로 시작할까요?",
  different: "장부 폴더에 앱이 쓰던 장부와\n다른 장부 파일이 들어 있습니다.\n어느 장부로 시작할까요?",
};

const ledgerSummary = (s) =>
  `고객 ${s.customers}명 · 기록 ${s.logs}건` + (s.lastDate ? `\n마지막 기록 ${s.lastDate}` : "");

// start / resume / 폴더 변경 결과 처리: {status, folder, notice?, message?, changed?}
function applyStartResult(result) {
  if (result.status !== "ready") {
    showSetup(result);
    return;
  }
  const wasReady = ready;
  ready = true;
  $("setupView").classList.add("hidden");
  $("appView").classList.remove("hidden");
  if (!wasReady || result.changed !== false) {
    loadCustomers();
    render();
  }
  if (result.notice) alert(result.notice);
}

function showSetup(result) {
  ready = false;
  $("appView").classList.add("hidden");
  $("setupView").classList.remove("hidden");
  const needsPermission = result.status === "needsPermission";
  const conflict = result.status === "conflict";
  $("setupDesc").textContent = SETUP_TEXT[conflict ? result.reason : result.status] || SETUP_TEXT.error;
  $("setupError").textContent = result.message || "";
  $("setupPermission").classList.toggle("hidden", !needsPermission);
  $("setupConflict").classList.toggle("hidden", !conflict);
  $("setupFolder").classList.toggle("hidden", needsPermission || conflict);
  if (conflict) {
    $("conflictFolder").textContent = ledgerSummary(result.folderLedger);
    $("conflictMirror").textContent = ledgerSummary(result.mirrorLedger);
  }
}

// 장부 폴더 파일과 앱 사본이 다를 때 선택 (useMirror: 사본으로 되돌리기)
function resolveConflict(useMirror) {
  let result;
  try {
    result = call("resolveConflict", useMirror);
  } catch {
    result = { status: "error", message: "장부를 열지 못했습니다." };
  }
  window.onFolderChanged(result);
}

function safeCall(method) {
  try {
    return call(method);
  } catch {
    return { status: "error", message: "장부를 열지 못했습니다." };
  }
}

// 다른 화면(파일 선택기, 설정 등)에서 돌아오면 MainActivity가 호출한다
window.onAppResumed = () => applyStartResult(safeCall("resume"));

// 폴더 선택기에서 폴더를 고르면 MainActivity가 호출한다
window.onFolderChanged = (result) => {
  closeAllModals();
  location.hash = "#/";
  ready = false; // 다른 장부일 수 있으니 목록을 다시 읽는다
  applyStartResult(result);
};

function useDefaultFolder() {
  window.onFolderChanged(safeCall("useDefaultFolder"));
}

function openFolderModal() {
  $("folderLabel").textContent = Android.folderPath() || "";
  openModal("folderModal");
}

// ── 모달 공통 ───────────────────────────────────────────────
const MODAL_IDS = ["logModal", "backupModal", "customerModal", "folderModal"];

function openModal(id) {
  $(id).classList.remove("hidden");
  document.body.classList.add("modal-open");
}

function closeModal(id) {
  $(id).classList.add("hidden");
  const anyOpen = MODAL_IDS.some((m) => !$(m).classList.contains("hidden"));
  if (!anyOpen) document.body.classList.remove("modal-open");
}

function closeAllModals() {
  MODAL_IDS.forEach(closeModal);
}

// ── 라우팅: #/ 목록, #/c/{id} 상세, #/c/{id}/edit/{logId} 수정,
//            #/deleted 삭제된 고객 ─────────────────────────────
function parseHash() {
  const parts = location.hash.replace(/^#\/?/, "").split("/").filter(Boolean);
  if (parts[0] === "deleted") return { view: "deleted" };
  if (parts[0] === "c" && parts[1]) {
    if (parts[2] === "edit" && parts[3]) return { view: "edit", customerId: parts[1], logId: parts[3] };
    return { view: "detail", customerId: parts[1] };
  }
  return { view: "list" };
}

function render() {
  if (!ready) return;
  closeAllModals();

  const route = parseHash();
  const show = (name) => {
    $("listView").classList.toggle("hidden", name !== "list");
    $("detailView").classList.toggle("hidden", name !== "detail");
    $("deletedView").classList.toggle("hidden", name !== "deleted");
  };

  if (route.view === "list") {
    show("list");
    renderList();
    return;
  }
  if (route.view === "deleted") {
    show("deleted");
    renderDeleted();
    return;
  }

  const customer = findCustomer(route.customerId);
  const log = customer && route.view === "edit"
    ? logsOf(customer.id).find((l) => l.id === route.logId)
    : null;
  if (!customer || customer.deleted || (route.view === "edit" && !log)) {
    location.hash = "#/";
    return;
  }

  show("detail");
  renderDetail(customer, log);
}

// ── 목록 ────────────────────────────────────────────────────
function updateSortMarks() {
  document.querySelectorAll("th.sortable").forEach((th) => {
    th.querySelector(".sort-mark").textContent =
      th.dataset.sort === sortKey ? (sortDir === 1 ? "▲" : "▼") : "";
  });
}

function renderList() {
  const active = activeCustomers();
  $("customerCount").textContent = `고객 ${active.length}명`;

  const deletedTotal = customers.length - active.length;
  $("deletedLink").classList.toggle("hidden", deletedTotal === 0);
  $("deletedLink").textContent = `삭제된 고객 ${deletedTotal}명 보기`;
  const total = active.reduce((sum, c) => sum + c.balance, 0);
  $("totalBalance").innerHTML = `잔액 합계 <strong>${won(total)}</strong>`;

  const tbody = $("customerRows");
  const keyword = $("searchInput").value.trim().toLowerCase();
  const visible = keyword ? active.filter((c) => c.name.toLowerCase().includes(keyword)) : active;

  if (sortKey === "name") {
    visible.sort((a, b) => sortDir * a.name.localeCompare(b.name, "ko"));
  } else if (sortKey === "balance") {
    visible.sort((a, b) => sortDir * (a.balance - b.balance));
  }
  updateSortMarks();

  if (visible.length === 0) {
    tbody.innerHTML = `<tr><td colspan="3" class="empty">${
      active.length ? "검색 결과가 없습니다." : "고객 데이터가 없습니다."
    }</td></tr>`;
    return;
  }

  tbody.innerHTML = visible.map((c) => `
      <tr class="customer-row" data-id="${escapeHtml(c.id)}">
        <td><span class="name">${escapeHtml(c.name)}</span></td>
        <td class="money${moneyClass(c.balance)}">${won(c.balance)}</td>
        <td class="log-cell">
          <button class="icon-btn log-btn" data-id="${escapeHtml(c.id)}" title="사용 내역">${HISTORY_ICON}</button>
        </td>
      </tr>`).join("");
}

// 행마다 이벤트를 붙이지 않고 표 하나에서 처리 (목록을 다시 그려도 그대로 유지)
function handleCustomerRowsClick(e) {
  const logBtn = e.target.closest(".log-btn");
  if (logBtn) {
    openLogModal(logBtn.dataset.id);
    return;
  }
  const row = e.target.closest(".customer-row");
  if (row) location.hash = `#/c/${row.dataset.id}`;
}

// ── 삭제된 고객 ─────────────────────────────────────────────
function renderDeleted() {
  const deleted = deletedCustomers();
  $("deletedCount").textContent = `삭제된 고객 ${deleted.length}명`;

  const tbody = $("deletedRows");
  if (deleted.length === 0) {
    tbody.innerHTML = '<tr><td colspan="4" class="empty">삭제된 고객이 없습니다.</td></tr>';
    return;
  }

  tbody.innerHTML = deleted.map((c) => `
      <tr>
        <td>
          <span class="name">${escapeHtml(c.name)}</span>
          <div class="deleted-at">${escapeHtml(c.deletedAt || "")} 삭제</div>
        </td>
        <td class="money${moneyClass(c.balance)}">${won(c.balance)}</td>
        <td class="log-cell">
          <button class="icon-btn log-btn" data-id="${escapeHtml(c.id)}" title="사용 내역">${HISTORY_ICON}</button>
        </td>
        <td class="log-cell">
          <button class="restore-btn" data-id="${escapeHtml(c.id)}">복구</button>
        </td>
      </tr>`).join("");
}

function handleDeletedRowsClick(e) {
  const logBtn = e.target.closest(".log-btn");
  if (logBtn) openLogModal(logBtn.dataset.id);
  const restoreBtn = e.target.closest(".restore-btn");
  if (restoreBtn) restoreCustomer(restoreBtn.dataset.id);
}

function deleteCustomer() {
  const customer = findCustomer(currentCustomerId);
  if (!customer) return;

  const balance = customer.balance;
  const question = balance !== 0
    ? `"${customer.name}" 고객의 ${balance > 0 ? "잔액" : "외상"}이 ${won(Math.abs(balance))} 남아 있습니다.\n그래도 삭제할까요? (삭제된 고객 목록에서 복구할 수 있습니다)`
    : `"${customer.name}" 고객을 삭제할까요?\n삭제된 고객 목록에서 복구할 수 있습니다.`;
  if (!confirm(question)) return;

  if (save("setCustomerDeleted", [customer.id, true, nowStamp()], "삭제에 실패했습니다. 다시 시도해주세요.")) {
    location.hash = "#/";
  }
}

function restoreCustomer(customerId) {
  const customer = findCustomer(customerId);
  if (!customer) return;
  if (!confirm(`"${customer.name}" 고객을 복구할까요?`)) return;

  if (save("setCustomerDeleted", [customer.id, false, ""], "복구에 실패했습니다. 다시 시도해주세요.")) {
    renderDeleted();
  }
}

// ── 상세 (신규 차감·충전 / 기록 수정 겸용) ──────────────────
function renderDetail(customer, log) {
  currentCustomerId = customer.id;
  editingLogId = log ? log.id : null;

  $("detailName").textContent = customer.name;
  $("detailPhone").textContent = customer.phone || "";
  $("detailPhone").classList.toggle("hidden", !customer.phone);
  $("detailBalance").textContent = won(customer.balance);
  $("formError").textContent = "";
  $("editBadge").classList.toggle("hidden", !log);
  $("cancelEditBtn").classList.toggle("hidden", !log);
  $("editInfo").classList.toggle("hidden", !log);
  $("typeToggle").classList.toggle("hidden", !!log); // 수정 시엔 종류 변경 불가
  $("deleteCustomerBtn").classList.toggle("hidden", !!log);
  $("deleteLogBtn").classList.toggle("hidden", !log);
  $("editCustomerBtn").classList.toggle("hidden", !!log);

  if (log) {
    $("editInfo").textContent =
      `${log.date} · ${log.type === "charge" ? "충전" : "차감"} 기록을 수정하고 있습니다.`;
    $("orderLabel").textContent = log.type === "charge" ? "충전 내용" : "주문 내용";
    $("orderInput").value = log.order || "";
    $("amountInput").value = Number(log.amount || 0).toLocaleString("ko-KR");
  } else {
    $("orderInput").value = "";
    $("amountInput").value = "";
    setEntryType("deduct");
  }
  $("submitBtn").textContent = submitLabel();
}

function editingLog() {
  return editingLogId ? logsOf(currentCustomerId).find((l) => l.id === editingLogId) : null;
}

function submitLabel() {
  if (editingLogId) return "수정 저장";
  return entryType === "charge" ? "충전하고 저장" : "차감하고 저장";
}

function setEntryType(type) {
  entryType = type;
  $("typeToggle").querySelectorAll("button").forEach((btn) => {
    btn.classList.toggle("active", btn.dataset.type === type);
  });
  const isCharge = type === "charge";
  $("orderLabel").textContent = isCharge ? "충전 내용" : "주문 내용";
  $("orderInput").placeholder = isCharge
    ? "비워두면 '선결제 충전'으로 기록됩니다"
    : "비워두면 '선결제 금액 사용'으로 기록됩니다";
  $("submitBtn").textContent = submitLabel();
}

function handleDetailSubmit(e) {
  e.preventDefault();
  const customer = findCustomer(currentCustomerId);
  if (!customer) return;

  const showError = (msg) => { $("formError").textContent = msg; };
  let order = $("orderInput").value.trim();
  const amountRaw = $("amountInput").value.trim();
  const amount = parseAmount(amountRaw);
  const log = editingLog();
  const type = log ? log.type : entryType;
  if (!amountRaw) return showError("금액을 입력해주세요.");
  // 충전은 0원 허용 (기록만 남기는 용도), 차감은 1원 이상
  if (!Number.isFinite(amount) || (type !== "charge" && amount <= 0)) {
    return showError("금액을 올바르게 입력해주세요.");
  }

  // 내용을 비워두면 종류에 맞는 기본 문구로 기록 (금액만 빠르게 적는 경우)
  if (!order) order = type === "charge" ? "선결제 충전" : "선결제 금액 사용";

  const saved = log
    ? save("updateLog", [log.id, order, amount], "저장에 실패했습니다. 다시 시도해주세요.")
    : save("addLog", [customer.id, entryType, order, amount, nowStamp()], "저장에 실패했습니다. 다시 시도해주세요.");
  if (saved) location.hash = "#/";
}

// ── 기록 삭제: 오입력 정정용, 되돌릴 수 없는 완전 삭제 ──────
function deleteLog() {
  const customer = findCustomer(currentCustomerId);
  const log = editingLog();
  if (!customer || !log) return;

  const after = customer.balance - signedAmount(log);
  if (!confirm(
    `이 ${log.type === "charge" ? "충전" : "차감"} 기록을 삭제할까요?\n\n` +
    `· ${log.date} · ${log.order} · ${won(log.amount)}\n` +
    `· 삭제 후 잔액: ${won(customer.balance)} → ${won(after)}\n\n` +
    `삭제한 기록은 복구할 수 없습니다.\n` +
    `중요한 데이터라면 삭제 전에 백업 생성을 추천합니다.`
  )) return;

  if (save("deleteLog", [log.id], "삭제에 실패했습니다. 다시 시도해주세요.")) {
    location.hash = "#/";
  }
}

// ── 고객 등록 / 정보 수정 (팝업 겸용) ───────────────────────
function openCustomerModal() {
  editingCustomerId = null;
  $("customerForm").reset();
  $("customerError").textContent = "";
  $("customerModalTitle").textContent = "고객 등록";
  $("customerAmountField").classList.remove("hidden");
  $("customerSubmitBtn").textContent = "등록";
  openModal("customerModal");
  $("customerNameInput").focus();
}

// 상세화면에서 이름·연락처 수정: 등록 팝업을 재활용하고 충전 금액 필드만 숨김
function openCustomerEditModal() {
  const customer = findCustomer(currentCustomerId);
  if (!customer) return;
  editingCustomerId = customer.id;
  $("customerForm").reset();
  $("customerError").textContent = "";
  $("customerNameInput").value = customer.name || "";
  $("customerPhoneInput").value = customer.phone || "";
  $("customerModalTitle").textContent = "고객 정보 수정";
  $("customerAmountField").classList.add("hidden");
  $("customerSubmitBtn").textContent = "저장";
  openModal("customerModal");
  $("customerNameInput").focus();
}

function handleCustomerSubmit(e) {
  e.preventDefault();
  const showError = (msg) => { $("customerError").textContent = msg; };
  const name = $("customerNameInput").value.trim();
  const phone = $("customerPhoneInput").value.trim();
  if (!name) return showError("고객 이름을 입력해주세요.");
  if (phone && !PHONE_RE.test(phone)) return showError("연락처는 010-0000-0000 형식으로 입력해주세요.");

  const editing = findCustomer(editingCustomerId);
  let amount = 0;
  if (!editing) {
    const amountRaw = $("customerAmountInput").value.trim();
    amount = parseAmount(amountRaw);
    // 0원 등록 허용 (잔액 없이 고객만 먼저 등록하는 경우)
    if (!amountRaw || !Number.isFinite(amount)) return showError("충전 금액을 올바르게 입력해주세요.");
  }

  const duplicated = customers.some((c) => c !== editing && c.name === name);
  if (duplicated && !confirm(`"${name}" 고객이 이미 있습니다. 같은 이름으로 저장할까요?`)) return;

  const saved = editing
    ? save("updateCustomer", [editing.id, name, phone], "저장에 실패했습니다. 다시 시도해주세요.")
    : save("addCustomer", [name, phone, amount, nowStamp()], "저장에 실패했습니다. 다시 시도해주세요.");
  if (saved) {
    closeModal("customerModal");
    render();
  }
}

// ── 백업: 생성 / 목록 / 파일 저장 ───────────────────────────
function createBackup() {
  // 확인창에 보여준 파일명 그대로 만든다: "2026-12-16 14:23" → data_2026-12-16_1423.json
  const stamp = nowStamp();
  const name = `data_${stamp.slice(0, 10)}_${stamp.slice(11).replace(":", "")}.json`;
  if (!confirm(`현재 장부를 백업할까요?\n\n${name}`)) return;
  try {
    Android.createBackup(name);
    setSaveStatus("saved", `백업 완료 ${new Date().toTimeString().slice(0, 5)}`);
    if (!$("backupModal").classList.contains("hidden")) renderBackupList();
  } catch {
    setSaveStatus("error", "백업 실패");
    alert("백업에 실패했습니다. 장부 폴더와 기기 저장 공간을 확인해주세요.");
  }
}

function formatTime(date) {
  const pad = (n) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} ` +
    `${pad(date.getHours())}:${pad(date.getMinutes())} 저장`;
}

// 백업 파일 목록. 각 파일은 기기의 다른 위치로 JSON·CSV 저장 가능
function renderBackupList() {
  const container = $("backupContent");
  let files;
  try {
    files = call("backups");
  } catch {
    container.innerHTML = '<div class="empty">목록을 불러오지 못했습니다.</div>';
    return;
  }
  if (files.length === 0) {
    container.innerHTML = '<div class="empty">아직 백업 파일이 없습니다.</div>';
    return;
  }

  container.innerHTML = files.map((f) => `
    <div class="backup-row">
      <div>
        <div class="backup-name">${escapeHtml(f.name)}</div>
        <div class="backup-time">${escapeHtml(formatTime(new Date(f.modified)))}</div>
      </div>
      <div class="backup-actions">
        <button class="csv-btn" data-format="json" data-name="${escapeHtml(f.name)}">파일 저장</button>
        <button class="csv-btn" data-format="csv" data-name="${escapeHtml(f.name)}">CSV 저장</button>
      </div>
    </div>`).join("");
}

function handleBackupListClick(e) {
  const btn = e.target.closest(".csv-btn");
  if (!btn) return;
  try {
    Android.exportBackup(btn.dataset.name, btn.dataset.format);
  } catch {
    alert("파일을 읽지 못했습니다.");
  }
}

// ── 로그 팝업 ───────────────────────────────────────────────
function openLogModal(customerId) {
  const customer = findCustomer(customerId);
  if (!customer) return;

  $("logTitle").textContent = `${customer.name} 사용 내역`;
  $("logPhone").textContent = customer.phone || "";
  $("logPhone").classList.toggle("hidden", !customer.phone);

  let logs;
  try {
    logs = logsOf(customerId);
  } catch {
    alert("기록을 불러오지 못했습니다.");
    return;
  }

  // 삭제된 고객의 기록은 조회만 가능 (수정 진입 차단)
  const readOnly = !!customer.deleted;
  const content = $("logContent");
  content.dataset.customerId = customerId;
  content.dataset.readOnly = readOnly ? "1" : "";

  if (logs.length === 0) {
    content.innerHTML = '<div class="empty">아직 기록이 없습니다.</div>';
  } else {
    // 시간순으로 한 번 훑으며 시점별 잔액을 구하고, 최신 기록부터 보여준다
    let balance = 0;
    const rows = logs.map((log) => {
      balance += signedAmount(log);
      const isCharge = log.type === "charge";
      return `
        <div class="log-row${readOnly ? " readonly" : ""}" data-log-id="${escapeHtml(log.id)}">
          <span class="log-order">${escapeHtml(log.order)}</span>
          <span class="log-amt ${isCharge ? "amt-charge" : "amt-deduct"}">${isCharge ? "+" : "−"}${won(log.amount)}</span>
          <span class="log-date">${escapeHtml(log.date)}</span>
          <span class="log-bal">잔액 ${won(balance)}</span>
        </div>`;
    }).reverse().join("");
    content.innerHTML = readOnly
      ? rows
      : `<p class="modal-hint">기록을 누르면 내용을 수정할 수 있어요.</p>${rows}`;
  }

  openModal("logModal");
}

function handleLogContentClick(e) {
  const content = $("logContent");
  const row = e.target.closest(".log-row");
  if (!row || content.dataset.readOnly) return;
  closeModal("logModal");
  location.hash = `#/c/${content.dataset.customerId}/edit/${row.dataset.logId}`;
}

// ── 데이터 업로드: 웹 data.json 또는 백업 JSON → 장부 DB로 교체 ──
// MainActivity가 고른 파일을 검사해 요약({customers, logs} 또는 {error})을 넘겨준다
window.onFilePicked = (summary) => {
  if (summary.error) {
    alert(summary.error);
    return;
  }
  const hasCurrent = customers.length > 0;
  if (!confirm(
    `선택한 파일로 현재 장부를 바꿀까요?\n\n` +
    `· 고객 ${summary.customers}명 · 기록 ${summary.logs}건\n` +
    (hasCurrent ? "· 바꾸기 전 현재 장부는 백업 목록에 자동 저장됩니다." : "")
  )) return;

  try {
    call("importPicked");
  } catch {
    alert("업로드에 실패했습니다. 현재 장부는 그대로입니다.");
    return;
  }
  loadCustomers();
  setSaveStatus("saved", "업로드 완료");
  if (location.hash === "#/" || location.hash === "") render();
  else location.hash = "#/"; // hashchange에서 다시 그림
};

// ── 이벤트 연결 ─────────────────────────────────────────────
$("permissionBtn").addEventListener("click", () => Android.requestPermission());
$("setupDefaultBtn").addEventListener("click", useDefaultFolder);
$("setupChooseBtn").addEventListener("click", () => Android.chooseFolder());
$("conflictFolderBtn").addEventListener("click", () => resolveConflict(false));
$("conflictMirrorBtn").addEventListener("click", () => resolveConflict(true));

$("uploadBtn").addEventListener("click", () => Android.pickFile());
$("searchInput").addEventListener("input", renderList);
document.querySelectorAll("th.sortable").forEach((th) => {
  th.addEventListener("click", () => {
    // 같은 헤더를 누를 때마다 오름차순 → 내림차순 → 정렬 해제(등록순)
    const key = th.dataset.sort;
    if (sortKey !== key) {
      sortKey = key;
      sortDir = 1;
    } else if (sortDir === 1) {
      sortDir = -1;
    } else {
      sortKey = null;
      sortDir = 1;
    }
    renderList();
  });
});
$("customerRows").addEventListener("click", handleCustomerRowsClick);
$("deletedRows").addEventListener("click", handleDeletedRowsClick);
$("logContent").addEventListener("click", handleLogContentClick);
$("backupContent").addEventListener("click", handleBackupListClick);

$("backBtn").addEventListener("click", () => { location.hash = "#/"; });
$("cancelEditBtn").addEventListener("click", () => { location.hash = "#/"; });
$("deleteCustomerBtn").addEventListener("click", deleteCustomer);
$("deleteLogBtn").addEventListener("click", deleteLog);
$("deletedLink").addEventListener("click", () => { location.hash = "#/deleted"; });
$("deletedBackBtn").addEventListener("click", () => { location.hash = "#/"; });
$("detailForm").addEventListener("submit", handleDetailSubmit);
$("typeToggle").addEventListener("click", (e) => {
  const btn = e.target.closest("button[data-type]");
  if (btn) setEntryType(btn.dataset.type);
});

$("addCustomerBtn").addEventListener("click", openCustomerModal);
$("editCustomerBtn").addEventListener("click", openCustomerEditModal);
$("customerForm").addEventListener("submit", handleCustomerSubmit);
$("closeCustomerBtn").addEventListener("click", () => closeModal("customerModal"));

// 백업 드롭다운
$("backupBtn").addEventListener("click", (e) => {
  e.stopPropagation();
  $("backupMenu").classList.toggle("hidden");
});
const MENU_ACTIONS = {
  menuCreateBackup: createBackup,
  menuBackupList: () => { openModal("backupModal"); renderBackupList(); },
  menuFolder: openFolderModal,
};
Object.entries(MENU_ACTIONS).forEach(([id, action]) => {
  $(id).addEventListener("click", () => {
    $("backupMenu").classList.add("hidden");
    action();
  });
});
document.addEventListener("click", () => $("backupMenu").classList.add("hidden"));

$("closeBackupBtn").addEventListener("click", () => closeModal("backupModal"));
$("closeLogBtn").addEventListener("click", () => closeModal("logModal"));
$("closeFolderBtn").addEventListener("click", () => closeModal("folderModal"));
$("chooseFolderBtn").addEventListener("click", () => Android.chooseFolder());
$("defaultFolderBtn").addEventListener("click", () => {
  if (confirm("장부 폴더를 기본 폴더(Download/이디야장부)로 바꿀까요?\n그 폴더에 장부가 없으면 빈 장부로 시작합니다.")) useDefaultFolder();
});

MODAL_IDS.forEach((id) => {
  $(id).addEventListener("click", (e) => {
    if (e.target === $(id)) closeModal(id);
  });
});
document.addEventListener("keydown", (e) => {
  if (e.key === "Escape") {
    closeAllModals();
    $("backupMenu").classList.add("hidden");
  }
});

const formatAmountInput = (input) => {
  const digits = input.value.replace(/[^\d]/g, "");
  input.value = digits ? Number(digits).toLocaleString("ko-KR") : "";
};
$("amountInput").addEventListener("input", () => formatAmountInput($("amountInput")));
$("customerAmountInput").addEventListener("input", () => formatAmountInput($("customerAmountInput")));

// 연락처 입력 시 숫자만 남기고 010-0000-0000 형태로 하이픈 자동 삽입
$("customerPhoneInput").addEventListener("input", () => {
  const input = $("customerPhoneInput");
  const digits = input.value.replace(/[^\d]/g, "").slice(0, 11);
  input.value = [digits.slice(0, 3), digits.slice(3, 7), digits.slice(7)]
    .filter(Boolean)
    .join("-");
});

// 키보드의 다음(Enter): 저장하지 않고 다음 입력칸으로, 마지막 칸이면 키보드만 닫는다 (저장은 버튼으로만)
document.addEventListener("keydown", (e) => {
  const input = e.target;
  if (e.key !== "Enter" || input.tagName !== "INPUT" || !input.form) return;
  e.preventDefault();
  const fields = [...input.form.querySelectorAll("input, textarea")]
    .filter((el) => el.offsetParent !== null && !el.disabled); // 숨겨진 칸(수정 모드의 충전 금액 등) 제외
  const next = fields[fields.indexOf(input) + 1];
  if (next) next.focus();
  else input.blur();
});

// 키보드가 올라와 화면이 줄면, 입력 중인 칸이 가려지지 않게 보이는 곳으로 스크롤.
// 키보드가 올라오는 동안 resize가 여러 번 오므로 마지막 크기에서 한 번만 맞춘다
let resizeTimer = null;
window.addEventListener("resize", () => {
  clearTimeout(resizeTimer);
  resizeTimer = setTimeout(() => {
    const el = document.activeElement;
    if (el && (el.tagName === "INPUT" || el.tagName === "TEXTAREA")) {
      el.scrollIntoView({ block: "nearest" });
    }
  }, 150);
});

window.addEventListener("hashchange", render);

applyStartResult(safeCall("start"));
