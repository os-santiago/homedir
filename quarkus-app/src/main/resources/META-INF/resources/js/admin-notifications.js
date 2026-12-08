(async function () {
  // Admin notifications module for the broadcast page. The init function
  // guards on its root element and no-ops when absent.
  // notifications-center.js (user-facing) is intentionally separate: different
  // audience, different page, different data source (localStorage vs REST).
  function esc(s) {
    return window.HomeDirUtils.escapeHtml(s);
  }

  // --- Broadcast page (root: #admin-list) ---
  async function initBroadcast() {
    const listEl = document.getElementById('admin-list');
    const clearBtn = document.getElementById('clearAll');
    if (!listEl) {
      return;
    }
    async function load() {
      const res = await fetch('/admin/api/notifications/latest?limit=50', { cache: 'no-store' });
      if (!res.ok) return;
      const items = await res.json();
      listEl.textContent = '';
      items.forEach(n => {
        const row = document.createElement('div');
        row.className = 'card row justify-between items-center';
        row.innerHTML = `
        <div class="grow">
          <div class="font-medium">${esc(n.title)}</div>
          <div class="text-sm text-muted-foreground">${esc(n.message)}</div>
          <div class="text-xs">${new Date(n.createdAt).toLocaleString()} — ${esc(n.type)}</div>
        </div>
        <button class="btn-danger" data-id="${esc(n.id)}">Eliminar</button>`;
        listEl.appendChild(row);
      });
    }
    document.getElementById('broadcast').addEventListener('submit', async (e) => {
      e.preventDefault();
      const fd = new FormData(e.target);
      const body = Object.fromEntries(fd.entries());
      const minutes = parseInt(body.expiresMinutes, 10);
      if (!isNaN(minutes)) { body.expiresAt = Date.now() + minutes * 60 * 1000; }
      delete body.expiresMinutes;

      const res = await fetch('/admin/api/notifications/broadcast', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
      if (res.ok) { e.target.reset(); load(); }
    });
    listEl.addEventListener('click', async (e) => {
      const id = e.target?.dataset?.id; if (!id) return;
      if (!confirm('¿Eliminar notificación del backlog?')) return;
      const res = await fetch(`/admin/api/notifications/${id}`, { method: 'DELETE' });
      if (res.status === 204) load();
    });
    if (clearBtn) {
      clearBtn.addEventListener('click', async () => {
        if (!confirm('¿Borrar todo el backlog de notificaciones?')) return;
        const res = await fetch('/admin/api/notifications', { method: 'DELETE' });
        if (res.status === 204) load();
      });
    }
    load();
    const demoBtn = document.getElementById('broadcast-demo');
    if (demoBtn) {
      demoBtn.addEventListener('click', async () => {
        const now = Date.now();
        const payloads = [
          { type: 'ANNOUNCEMENT', category: 'announcement', title: 'Demo 1', message: 'Notificación de prueba 1', expiresAt: now + 5 * 60 * 1000 },
          { type: 'ANNOUNCEMENT', category: 'announcement', title: 'Demo 2', message: 'Notificación de prueba 2', expiresAt: now + 5 * 60 * 1000 }
        ];
        for (const body of payloads) {
          await fetch('/admin/api/notifications/broadcast', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
        }
        load();
      });
    }
  }

  initBroadcast();
})();
