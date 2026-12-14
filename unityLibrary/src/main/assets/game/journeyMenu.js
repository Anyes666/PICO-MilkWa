'use strict';

(function () {
  const query = new URLSearchParams(location.search);
  if (query.has('trial') || query.get('view') === 'nature') return;

  const preference = 'echo-valley.journey';
  const dialog = document.getElementById('journeys');
  const open = document.getElementById('open-journeys');
  const begin = document.getElementById('begin');
  const beginLabel = document.getElementById('begin-label');
  const list = document.getElementById('journey-list');
  const template = document.getElementById('journey-card');
  const database = 'milkwa.echo-valley.v1';
  const explicit = validSlot(query.get('journey'));
  let selected = explicit || rememberedSlot() || '1';
  let reading = false;

  const slots = ['一', '二', '三'].map((number, index) => {
    const id = String(index + 1);
    const item = template.content.firstElementChild.cloneNode(true);
    const card = item.firstElementChild;
    const title = '旅程' + number;
    card.dataset.journey = id;
    card.href = destination(id);
    card.querySelector('h3').textContent = title;
    card.addEventListener('click', () => choose(id));
    list.appendChild(item);
    return { id, title, card, database: index ? database + '.journey' + id : database, result: { kind: 'pending' } };
  });

  begin.addEventListener('click', () => choose(selected));
  open.addEventListener('click', () => {
    dialog.showModal();
    refresh();
  });
  open.hidden = typeof dialog.showModal !== 'function';
  window.addEventListener('storage', event => {
    if (event.key === preference || event.key === null) syncSelection();
  });
  window.addEventListener('focus', () => { syncSelection(); refresh(); });
  window.addEventListener('pageshow', event => {
    if (event.persisted) { syncSelection(); refresh(); }
  });
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) { syncSelection(); refresh(); }
  });

  render();
  refresh();

  function validSlot(value) {
    return value === '1' || value === '2' || value === '3' ? value : null;
  }

  function rememberedSlot() {
    try { return validSlot(localStorage.getItem(preference)); }
    catch (error) { return null; }
  }

  function syncSelection() {
    selected = explicit || rememberedSlot() || selected;
    render();
  }

  function choose(id) {
    selected = id;
    try { localStorage.setItem(preference, id); }
    catch (error) { /* The URL still selects the journey for this visit. */ }
    if (dialog.open) dialog.close();
    render();
  }

  function destination(id) {
    if (query.get('journey') === id || (!query.has('journey') && id === '1')) {
      return 'adventure.html' + location.search + location.hash;
    }
    const fields = location.search.slice(1).split('&').filter(field => field && !new URLSearchParams(field).has('journey'));
    if (id !== '1') fields.push('journey=' + id);
    return 'adventure.html' + (fields.length ? '?' + fields.join('&') : '') + location.hash;
  }

  async function refresh() {
    if (reading) return;
    reading = true;
    await Promise.all(slots.map(async slot => {
      slot.result = await inspect(slot.database);
      renderCard(slot);
      if (slot.id === selected) renderBegin(slot);
    }));
    reading = false;
  }

  function inspect(name) {
    return new Promise(resolve => {
      const unavailable = { kind: 'unavailable' };
      let finished = false;
      const timeout = setTimeout(() => finish(unavailable), 2000);
      function finish(result) {
        if (finished) return;
        finished = true;
        clearTimeout(timeout);
        resolve(result);
      }

      let request;
      try { request = indexedDB.open(name); }
      catch (error) { finish(unavailable); return; }
      request.onblocked = request.onerror = () => finish(unavailable);
      request.onupgradeneeded = () => {
        // Opening a missing database would create it. Abort the creation and report the empty slot.
        request.transaction.abort();
        finish({ kind: 'empty' });
      };
      request.onsuccess = () => {
        const db = request.result;
        try {
          if (!finished) {
            const transaction = db.transaction('adventure', 'readonly');
            const read = transaction.objectStore('adventure').get('main');
            transaction.onabort = read.onerror = () => finish(unavailable);
            read.onsuccess = () => finish(summarize(read.result));
          }
        } catch (error) { finish(unavailable); }
        finally { db.close(); }
      };
    });
  }

  function summarize(record) {
    if (record === undefined) return { kind: 'empty' };
    if (!record || typeof record !== 'object' || Array.isArray(record) || record.version !== 1) {
      return { kind: 'unavailable' };
    }
    const stones = Array.isArray(record.stones) ? record.stones : [];
    const stoneCount = ['crag', 'grove', 'wind'].filter(id => stones.includes(id)).length;
    const won = record.won === true;
    const dinner = won && record.supper && record.supper.invited === true && record.supper.dinner === true;
    let companions;
    if (record.party) {
      const unlocked = Array.isArray(record.party.unlocked) ? record.party.unlocked : [];
      companions = 1 + ['mouse', 'egg', 'aban'].filter(id => unlocked.includes(id)).length;
    } else {
      // Match the migration of saves from before the party system.
      const mouse = won || (Array.isArray(record.opened) && record.opened.includes('chest0')) || stones.length > 0;
      const egg = won || stones.includes('crag');
      const aban = won || (egg && stones.includes('grove'));
      companions = 1 + Number(mouse) + Number(egg) + Number(aban);
    }
    return {
      kind: 'saved', seconds: record.seconds, stoneCount, companions,
      status: dinner ? '已达成结局' : won ? '钟庭获胜，待团聚' : '旅途中',
      complete: Boolean(dinner)
    };
  }

  function formatTime(seconds) {
    if (!Number.isFinite(seconds) || seconds < 0) return '未记录';
    const minutes = Math.floor(seconds / 60);
    if (minutes >= 60) return Math.floor(minutes / 60) + ' 小时 ' + minutes % 60 + ' 分';
    if (minutes > 0) return minutes + ' 分 ' + Math.floor(seconds % 60) + ' 秒';
    if (seconds > 0 && seconds < 1) return '不足 1 秒';
    return Math.floor(seconds) + ' 秒';
  }

  function render() {
    for (const slot of slots) {
      if (slot.id === selected) renderBegin(slot);
      renderCard(slot);
    }
  }

  function renderBegin(slot) {
    const kind = slot.result.kind;
    begin.href = destination(slot.id);
    beginLabel.textContent = kind === 'saved' ? '继续' + slot.title
      : kind === 'unavailable' ? '进入' + slot.title : slot.id === '1' ? '开始游戏' : '开始' + slot.title;
  }

  function renderCard(slot) {
    const card = slot.card;
    const result = slot.result;
    const saved = result.kind === 'saved';
    const current = slot.id === selected;
    card.dataset.state = result.kind;
    card.dataset.complete = result.complete ? 'true' : 'false';
    card.setAttribute('aria-current', current ? 'true' : 'false');
    card.querySelector('.journey-status').textContent = saved ? result.status
      : result.kind === 'empty' ? '尚未出发' : result.kind === 'pending' ? '正在读取' : '暂时无法读取';
    card.querySelector('.journey-progress').hidden = !saved;
    if (saved) {
      card.querySelector('.journey-time').textContent = formatTime(result.seconds);
      card.querySelector('.journey-stones').textContent = result.stoneCount + ' / 3';
      card.querySelector('.journey-party').textContent = result.companions + ' / 4';
    }
    card.querySelector('.journey-enter span').textContent = saved ? '继续' : result.kind === 'empty' ? '开始' : '进入';
  }
}());
