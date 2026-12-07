/* ============================================================================
   media.example.test — the whole client.

   Three moving parts: a staging queue that holds chosen files until Upload is
   pressed, the library listing, and a full-screen viewer. No framework; the page
   is small enough that one file of plain DOM code is easier to read than a build
   step would be.
   ============================================================================ */

// iOS Safari only applies :active (the pressed look) once some touch listener exists.
document.addEventListener('touchstart', function () {}, { passive: true });
(function () {
  'use strict';
  // On a very large screen the whole page is scaled up (the zoom at the end of media.css). Positions read
  // from the screen (a button's place, the window's size, a finger) are in screen pixels; dividing by this
  // turns them into the page's own pixels, which is what a style's top, left or translate take.
  function pageZoom() { return document.body.currentCSSZoom || 1; }

  var $ = function (id) { return document.getElementById(id); };

  var els = {
    label: $('label'), labels: $('labels'), hint: $('hint'),
    drop: $('drop'), file: $('file'),
    stage: $('stage'), stageList: $('stageList'),
    clear: $('clear'), upload: $('upload'), status: $('status'),
    bar: $('bar'), list: $('list'), totals: $('totals'),
    search: $('search'), sort: $('sort'),
    viewer: $('viewer'), viewerStage: $('viewerStage'), viewerName: $('viewerName'),
    viewerPos: $('viewerPos'), viewerDl: $('viewerDl'), viewerGlow: $('viewerGlow'),
    viewerPrev: $('viewerPrev'), viewerNext: $('viewerNext'), viewerClose: $('viewerClose'),
    viewerDel: $('viewerDel'), viewerDlText: $('viewerDlText'),
    viewerQ: $('viewerQ'), viewerQText: $('viewerQText'), viewerQNow: $('viewerQNow'), viewerQMenu: $('viewerQMenu'),
    uploader: $('uploader'), sheetClose: $('sheetClose'), scrim: $('scrim'),
    addFab: $('addFab'), addFabText: $('addFabText'),
    pickBtn: $('pickBtn'), pickbar: $('pickbar'), pickCount: $('pickCount'), pickMove: $('pickMove'), pickOff: $('pickOff'),
    mover: $('mover'), moverTitle: $('moverTitle'), moverClose: $('moverClose'), moverName: $('moverName'),
    moverNew: $('moverNew'), moverList: $('moverList'), viewerMove: $('viewerMove'),
    bin: $('bin'), binList: $('binList'), binBtn: $('binBtn'), binCount: $('binCount'),
    field: $('field')
  };
  var fill = els.bar.firstElementChild;

  var groups = [];      // as returned by GET /api/media
  var staged = [];      // {file, key, url} — url is an object URL for image previews
  var collapsed = {};   // slug -> true, remembered for the session only
  var expanded = {};    // slug -> true once its "+N" tile was tapped: the whole batch shows, for the session
  var sending = false;

  /* ── formatting ────────────────────────────────────────────────────────── */

  function bytes(n) {
    if (n >= 1073741824) return (n / 1073741824).toFixed(2) + ' GB';
    if (n >= 1048576) return (n / 1048576).toFixed(1) + ' MB';
    if (n >= 1024) return Math.round(n / 1024) + ' KB';
    return n + ' B';
  }

  // Only the handful of nouns this page counts, spelled out — "3 batchs" is the kind of thing
  // that makes a tool look unfinished.
  var PLURALS = { file: 'files', batch: 'batches', photo: 'photos' };

  function plural(n, word) {
    return n + ' ' + (n === 1 ? word : (PLURALS[word] || word + 's'));
  }

  function isVideo(name) { return /\.(mp4|m4v|mov|webm|mkv|3gp|avi)$/i.test(name); }
  function isImage(name) { return /\.(jpe?g|png|gif|webp|avif|heic|heif|bmp|tiff?)$/i.test(name); }

  // HEIC has no browser decoder outside Safari, so an <img> for one paints nothing at all.
  // Showing the extension instead is honest; showing a broken image is not.
  function isDisplayableImage(name) { return isImage(name) && !/\.(heic|heif|tiff?)$/i.test(name); }

  // The server can turn most things into a small JPEG, TIFFs included — which the browser
  // cannot open itself, so those get a thumbnail in the grid but still no inline preview.
  // HEIC is the one format neither end can read.
  function hasThumb(name) { return isImage(name) && !/\.(heic|heif)$/i.test(name); }
  // The server draws a PDF's first page as its picture (or answers 404 when it cannot, and the plain tile stays).
  function isPdf(name) { return /\.pdf$/i.test(name); }

  function ext(name) {
    var i = name.lastIndexOf('.');
    return i > 0 ? name.slice(i + 1).toUpperCase() : 'FILE';
  }

  // The day a batch last changed: "Today", "9 Nov", or "9 Nov 2025" from another year. Spelled out here rather
  // than by toLocaleDateString, whose first call sets up the browser's date formatting: the slowest step of the
  // first draw on a slowed phone (~0.1 s of 0.25 s).
  var MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sept', 'Oct', 'Nov', 'Dec'];
  function day(iso) {
    var d = new Date(iso), now = new Date();
    if (isNaN(d)) return '';
    if (d.toDateString() === now.toDateString()) return 'Today';
    var out = d.getDate() + ' ' + MONTHS[d.getMonth()];
    return d.getFullYear() !== now.getFullYear() ? out + ' ' + d.getFullYear() : out;
  }

  /* Every call to the server. When the sign-in has run out, the login wall answers with a redirect to the
     sign-in page; followed, that ends in a refused cross-site request, which read as "Could not load" and
     wiped the library. Not followed, it is told apart and said, with a button that loads the page again
     through the sign-in (as Transport and Cart do). */
  var signedOut = false, leaving = false, loaded = false;
  var SIGNED_OUT = new Error('signed out');
  function api(path, opts) {
    opts = opts || {};
    opts.credentials = 'same-origin';
    opts.redirect = 'manual';
    return fetch(path, opts).then(function (r) {
      if (r.type === 'opaqueredirect' || r.status === 401) { showSignedOut(); throw SIGNED_OUT; }
      return r;
    });
  }
  function showSignedOut() {
    signedOut = true;
    if (snap) snap.forget();
    hideToast();
    document.body.classList.add('signed-out');
    $('signedout').hidden = false;
  }
  $('relogin').addEventListener('click', function () { leaving = true; location.reload(); });
  // A change that did not go through says so: offline (signed out already has its card), or refused
  // by the server, where a view-only account is told why rather than shown a number.
  function failed(what) {
    return function (e) { if (e !== SIGNED_OUT) tell(what + ' failed. Check your connection.', 'err'); };
  }
  function refused(what, r) {
    tell(r.status === 403 ? 'This account can only view files here.' : what + ' failed (' + r.status + ').', 'err');
  }

  // Library messages (deleted, renamed, failed): on a phone the status line is inside the closed upload
  // sheet, so they also show for a moment above the Add button. A delete brings an Undo button, on
  // every screen, for long enough to reach it: the file waits a week in the trash either way.
  var toastTimer = 0;
  function tell(msg, kind, undo, label) {
    say(msg, kind);
    var t = $('toast');
    if (!msg) return;
    if (!undo && (els.uploader.classList.contains('open') || !matchMedia('(max-width: 919px)').matches)) return;
    t.textContent = '';
    var text = document.createElement('span');
    text.textContent = msg;
    t.appendChild(text);
    if (undo) {
      var b = document.createElement('button');
      b.type = 'button'; b.className = 'toast-undo'; b.textContent = label || 'Undo';
      b.addEventListener('click', function () { hideToast(); undo(); });
      t.appendChild(b);
    }
    t.className = 'toast show' + (kind ? ' ' + kind : '') + (undo ? ' act' : '');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(hideToast, label ? 15000 : undo ? 7000 : kind === 'err' ? 4000 : kind === 'busy' ? 120000 : 2400);
  }
  function hideToast() {
    clearTimeout(toastTimer);
    var t = $('toast');
    t.className = t.className.replace(/ show| act/g, '');
  }

  // Puts a delete back from the trash.
  function undoer(r) {
    return r.json().catch(function () { return {}; }).then(function (d) {
      if (!d.undo) return null;
      return function () {
        api('/api/trash/' + encodeURIComponent(d.undo) + '/restore', { method: 'POST' })
          .then(function (x) {
            if (!x.ok) { refused('Undo', x); return; }
            tell('Put back.');
            refresh();
          }).catch(failed('Undo'));
      };
    });
  }

  function say(msg, kind) {
    els.status.textContent = msg || '';
    els.status.className = 'status' + (kind ? ' ' + kind : '');
  }

  /* ── staging ───────────────────────────────────────────────────────────── */

  // Identity for de-duplication: the same file picked twice (easy to do when you re-open the
  // picker to add "one more") should not upload twice.
  function keyOf(f) { return f.name + '\u0000' + f.size + '\u0000' + (f.lastModified || 0); }

  function add(fileList, into) {
    if (!fileList || !fileList.length) return 0;
    var seen = {}, i;
    for (i = 0; i < staged.length; i++) seen[staged[i].key] = true;
    var added = 0;
    for (i = 0; i < fileList.length; i++) {
      var f = fileList[i], k = keyOf(f);
      if (seen[k]) continue;
      seen[k] = true;
      staged.push({
        file: f,
        key: k,
        batch: into == null ? null : into,
        url: isDisplayableImage(f.name) ? URL.createObjectURL(f) : null
      });
      added++;
    }
    renderStage();
    say(added ? '' : 'Already added.', added ? null : 'err');
    return added;
  }

  function removeAt(i) {
    if (sending) return;  // the first file in the queue may be half-way up
    if (staged[i].url) URL.revokeObjectURL(staged[i].url);
    staged.splice(i, 1);
    renderStage();
    say('');
  }

  function clearStage() {
    if (sending) return;
    staged.forEach(function (s) { if (s.url) URL.revokeObjectURL(s.url); });
    staged = [];
    renderStage();
    say('');
  }

  function stagedBytes() {
    return staged.reduce(function (t, s) { return t + s.file.size; }, 0);
  }


  // Short facts side by side (a count, a size, an age), each its own span so CSS spaces them apart
  // instead of a separator character sitting between them.
  function parts(el, list) {
    el.textContent = '';
    list.forEach(function (t) {
      if (t == null || t === '') return;
      var s = document.createElement('span'); s.textContent = t; el.appendChild(s);
    });
  }
  function renderStage() {
    if (!sending) fabText();
    var n = staged.length;
    els.stage.hidden = n === 0;
    els.uploader.classList.toggle('has-files', n > 0);
    $('dropText').textContent = n ? 'Add more' : 'Choose files';
    els.upload.disabled = n === 0 || sending;
    if (n) { parts(els.upload, ['Upload ' + plural(n, 'file'), bytes(stagedBytes())]); } else { els.upload.textContent = 'Upload'; }
    if (!n) { els.stageList.innerHTML = ''; return; }

    els.stageList.innerHTML = '';
    staged.forEach(function (s, i) {
      var li = document.createElement('li');
      li.className = 'stage-item';

      if (s.url) {
        var img = document.createElement('img');
        img.className = 'stage-thumb';
        img.src = s.url;
        img.alt = '';
        li.appendChild(img);
      } else {
        var box = document.createElement('span');
        box.className = 'stage-thumb';
        box.textContent = isVideo(s.file.name) ? 'VID' : ext(s.file.name).slice(0, 4);
        li.appendChild(box);
      }

      var meta = document.createElement('div');
      meta.className = 'stage-meta';
      var nm = document.createElement('span');
      nm.className = 'stage-name';
      nm.textContent = s.file.name;
      nm.title = s.file.name;
      var sz = document.createElement('span');
      sz.className = 'stage-size';
      sz.textContent = bytes(s.file.size);
      meta.appendChild(nm);
      meta.appendChild(sz);
      li.appendChild(meta);

      var x = document.createElement('button');
      x.type = 'button';
      x.className = 'stage-x';
      x.innerHTML = '&times;';
      x.title = 'Remove';
      x.setAttribute('aria-label', 'Remove ' + s.file.name);
      x.onclick = function () { removeAt(i); };
      li.appendChild(x);

      els.stageList.appendChild(li);
    });
  }

  /* ── label hint ────────────────────────────────────────────────────────── */

  // Mirrors MediaController.slug so the "this label exists" hint agrees with where files land.
  function slug(s) {
    s = s.toLowerCase().replace(/[^a-z0-9]+/g, '-').replace(/^-+|-+$/g, '');
    if (s.length > 60) s = s.slice(0, 60).replace(/-+$/, '');
    return s || 'unlabelled';
  }

  function updateHint() {
    var typed = els.label.value.trim();
    if (!typed) {
      els.hint.className = 'hint';
      els.hint.textContent = '';
      return;
    }
    var s = slug(typed), match = null;
    for (var i = 0; i < groups.length; i++) {
      if ((groups[i].slug || 'unlabelled') === s) { match = groups[i]; break; }
    }
    if (match) {
      els.hint.className = 'hint merge';
      els.hint.textContent = 'Adds to the existing batch';
    } else {
      els.hint.className = 'hint';
      els.hint.textContent = '';
    }
  }

  /* ── upload ────────────────────────────────────────────────────────────── */

  // Cloudflare refuses any request over 100 MB, so every file goes up on its own, in slices.
  // 16 MB keeps a slice that breaks off on a weak connection cheap to send again.
  var SLICE = 16 * 1048576;
  var MAX_FILE = 4 * 1073741824;  // MediaController.MAX_FILE

  function uploadId() {
    var a = new Uint8Array(16);
    crypto.getRandomValues(a);
    return Array.prototype.map.call(a, function (x) { return ('0' + x.toString(16)).slice(-2); }).join('');
  }

  function send() {
    if (sending || !staged.length) return;
    var tooBig = staged.filter(function (s) { return s.file.size > MAX_FILE; });
    if (tooBig.length) { say(tooBig[0].file.name + ' is over 4 GB. Remove it to upload the rest.', 'err'); return; }

    var batch = els.label.value.trim();
    var sent = 0, saved = 0, tries = 0;

    sending = true;
    els.upload.disabled = true;
    els.bar.style.display = 'block';

    function show(extra) {
      // Files added while it runs join the end of the queue, so both totals are read each time.
      var total = sent + stagedBytes(), n = saved + staged.length;
      fill.style.width = (total ? Math.min(100, (sent + extra) / total * 100) : 100) + '%';
      parts(els.upload, ['Uploading ' + (saved + 1) + ' of ' + n]);
      els.addFabText.textContent = Math.floor(total ? Math.min(100, (sent + extra) / total * 100) : 100) + '%';
      say(bytes(sent + extra) + ' of ' + bytes(total) + ' sent');
    }

    function stop(msg) {
      sending = false;
      els.bar.style.display = 'none';
      fill.style.width = '0';
      renderStage();
      if (saved) refresh();
      say(msg, 'err');
      openSheet();  // the way to carry on is in there
    }

    function finished() {
      sending = false;
      els.bar.style.display = 'none';
      fill.style.width = '0';
      renderStage();
      say('Uploaded ' + plural(saved, 'file') + '.', 'ok');
      revealNext = true;
      refresh().then(function () { revealNext = false; });
      // On a phone the new files are what you want to see next, in the library behind the sheet.
      setTimeout(function () { if (!sending && !staged.length) closeSheet(); }, 900);
    }

    function next() {
      if (!staged.length) { finished(); return; }
      var s = staged[0];
      if (!s.id) { s.id = uploadId(); s.held = 0; }
      var end = Math.min(s.held + SLICE, s.file.size);
      // XHR rather than fetch: upload progress is the difference between "working" and "broken"
      // on a phone sending full-resolution video.
      var xhr = new XMLHttpRequest();
      xhr.open('PUT', '/api/upload/' + s.id + '?offset=' + s.held + '&size=' + s.file.size);
      xhr.withCredentials = true;
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.setRequestHeader('X-File-Name', encodeURIComponent(s.file.name));
      xhr.setRequestHeader('X-Batch', encodeURIComponent(s.batch == null ? batch : s.batch));
      show(s.held);
      xhr.upload.onprogress = function (e) { if (e.lengthComputable) show(s.held + e.loaded); };

      function again(why) {
        // Three more goes, a little further apart each time, before handing the choice back.
        if (++tries > 3) {
          stop(why + ' ' + (saved ? plural(saved, 'file') + ' uploaded. ' : '') + 'Press Upload to carry on.');
          return;
        }
        setTimeout(next, 1000 * Math.pow(3, tries - 1));
      }

      xhr.onload = function () {
        var res = null;
        try { res = JSON.parse(xhr.responseText); } catch (e) { /* handled below */ }
        if (xhr.status === 409 && res && typeof res.received === 'number') {
          s.held = res.received; again('Upload interrupted.'); return;
        }
        if (xhr.status === 401) { stop('Signed out.'); showSignedOut(); return; }
        if (xhr.status === 403) { stop('This account can only view files here.'); return; }
        if (xhr.status === 413) { stop(s.file.name + ' is too large.'); return; }
        if (xhr.status < 200 || xhr.status >= 300 || !res) { again('Upload failed (' + xhr.status + ').'); return; }
        tries = 0;
        if (res.done) {
          sent += s.file.size;
          saved++;
          if (s.url) URL.revokeObjectURL(s.url);
          staged.shift();
          renderStage();
          els.upload.disabled = true;
        } else if (res.received > s.held) {
          s.held = res.received;
        } else {
          again('Upload failed.'); return;  // nothing arrived: never send the same slice forever
        }
        next();
      };
      // A run-out sign-in also lands here (the wall's redirect cannot be followed by an upload), so ask
      // the server once which it is before trying again.
      xhr.onerror = function () {
        api('/api/media', { method: 'HEAD' }).then(function () {
          again('Upload failed. Check your connection.');
        }, function (e) {
          if (e === SIGNED_OUT) stop('Signed out.');
          else again('Upload failed. Check your connection.');
        });
      };
      xhr.send(s.file.slice(s.held, end));
    }

    next();
  }

  /* ── library ───────────────────────────────────────────────────────────── */

  function url(g, name, download) {
    return '/api/media/' + (g.slug ? encodeURIComponent(g.slug) + '/' : '')
      + encodeURIComponent(name) + (download ? '?download=1' : '');
  }

  // A grid cell is 158 points wide at its largest; the original behind it can be four
  // megabytes. Same file, same path, small version.
  function thumbUrl(g, f) {
    return '/api/thumb/' + (g.slug ? encodeURIComponent(g.slug) + '/' : '')
      + encodeURIComponent(f.name) + ver(f);
  }

  // A file's address for looking at it, marked with its time and size. A file at one address never
  // changes (an upload never overwrites; a new file with the same name is a new time), so the server
  // lets the phone keep what it fetched with this mark, and the grid comes from the phone's cache
  // instead of the network on every visit.
  function ver(f) {
    var t = Date.parse(f.modified);
    return isNaN(t) ? '' : '?v=' + t.toString(36) + '-' + f.size.toString(36);
  }
  function seen(g, f) { return url(g, f.name) + ver(f); }

  function visibleGroups() {
    var q = els.search.value.trim().toLowerCase();
    var out = groups.map(function (g) {
      if (!q) return g;
      if (g.label.toLowerCase().indexOf(q) !== -1) return g;
      var files = g.files.filter(function (f) { return f.name.toLowerCase().indexOf(q) !== -1; });
      if (!files.length) return null;
      // A filtered group reports the filtered totals, so the counts never contradict what is drawn.
      return {
        slug: g.slug, label: g.label, files: files, count: files.length,
        modified: g.modified,
        bytes: files.reduce(function (t, f) { return t + f.size; }, 0)
      };
    }).filter(Boolean);

    var by = els.sort.value;
    out.sort(function (a, b) {
      if (by === 'size') return b.bytes - a.bytes;
      if (by === 'name') return a.label.localeCompare(b.label);
      // Times are ISO text, which sorts as plain text; localeCompare would set up the browser's collation first,
      // a tenth of a second of a slowed phone's first draw.
      var x = a.modified || '', y = b.modified || '';
      return x < y ? 1 : x > y ? -1 : 0;
    });
    return out;
  }

  function renderTotals() {
    var files = 0, size = 0;
    groups.forEach(function (g) { files += g.count; size += g.bytes; });
    parts(els.totals, files ? [plural(files, 'file'), bytes(size), plural(groups.length, 'batch')] : []);
  }

  /* ── motion ──
     Each tile is built once and kept, so redrawing the library (a refresh, a filter, a fold)
     never makes a picture go blank and draw again. What changes moves: a batch opens and
     closes by its height, a batch or file that arrives grows in, a deleted batch folds away.
     Reduced motion: the changes just happen. */
  var shots = new Map();    // tile element by batch and file
  var secs = new Map();     // batch section by batch key
  var arrivals = null;      // after a refresh: the batches and files that weren't there before
  var revealNext = false;   // an upload just finished: the batch that took the files is brought into view
  var picking = false, picks = new Map();   // picking files to move: tile key -> { g, f }
  var moving = null;        // the files the move panel is for ({ files: [{ g, f }], from }), while it is open
  function still() { return matchMedia('(prefers-reduced-motion: reduce)').matches || !document.body.animate; }
  function tileKey(g, f) { return (g.slug || 'unlabelled') + '\u0000' + f.name + '\u0000' + f.size; }
  var EASE = 'cubic-bezier(.2,.8,.2,1)';
  // A box opening (to its height) or closing (to nothing); then() runs when it is done.
  function heightTo(el, open, then) {
    var h = el.offsetHeight;
    el.style.overflow = 'hidden';
    var a = el.animate(open
      ? [{ height: '0px', opacity: 0 }, { height: h + 'px', opacity: 1 }]
      : [{ height: h + 'px' }, { height: '0px' }],   // closing clips, so what stays never dims
      { duration: open ? 260 : 220, easing: EASE, fill: 'forwards' });
    // Held at its end until then() has put the box in its final state, so it never flashes back.
    a.onfinish = function () { if (then) then(); a.cancel(); };
    a.oncancel = function () { el.style.overflow = ''; };
    return a;
  }
  function gridFor(g, fresh) {
    var grid = document.createElement('div');
    grid.className = 'grid';
    g.files.forEach(function (f, i) {
      var k = tileKey(g, f), el = shots.get(k);
      if (el) el.onclick = function () { openViewer(g, i); };
      else {
        el = card(g, f, i);
        shots.set(k, el);
      }
      if (fresh && arrivals && arrivals.files.has(k)) fresh.push(el);
      grid.appendChild(el);
    });
    return grid;
  }
  // Opening a batch waits a moment (a quarter second at most) for its first pictures, so it
  // opens on pictures rather than empty tiles filling in.
  function pictures(grid) {
    var imgs = [].slice.call(grid.querySelectorAll('img'), 0, 12).map(function (i) {
      i.loading = 'eager';
      return i.decode ? i.decode().catch(function () {}) : null;
    });
    return Promise.race([Promise.all(imgs), new Promise(function (r) { setTimeout(r, 250); })]);
  }
  /* ── previews ──
     A batch shows two rows and its last tile says "+N" over the next picture, so a phone sees several batches
     at a glance instead of one long one. The tile opens the rest (for the session). Searching and picking show
     every file. The number of columns comes from a grid on screen; all grids share the list's width. */
  var cols = 0;
  function colsOf(grid) {
    if (grid && grid.offsetParent) {
      var n = getComputedStyle(grid).gridTemplateColumns.split(' ').filter(Boolean).length;
      if (n) cols = n;
    }
    return cols;
  }
  // known: the column count when the caller has just counted it, so a run of batches is measured once rather than
  // laid out again after each one changes.
  function peek(sec, grid, known) {
    var g = sec.__g, key = g.slug || 'unlabelled';
    var old = grid.querySelector(':scope > .more-tile');
    if (old) old.remove();
    var tiles = grid.querySelectorAll(':scope > .shot');
    var c = known || colsOf(grid), limit = c * 2;
    var all = !c || expanded[key] || picking || els.search.value.trim() || tiles.length <= limit;
    tiles.forEach(function (el, i) { el.classList.toggle('over', !all && i >= limit - 1); });
    if (all) return;
    var next = g.files[limit - 1], hidden = tiles.length - (limit - 1);
    var rest = document.createElement('button');
    rest.type = 'button';
    rest.className = 'more-tile';   // not "rest": the light field takes that class while the tab is hidden
    rest.setAttribute('aria-label', 'Show ' + hidden + ' more in ' + g.label);
    if (next && hasThumb(next.name)) {
      var img = document.createElement('img');
      img.src = thumbUrl(g, next);
      img.alt = '';
      img.decoding = 'async';
      rest.appendChild(img);
    }
    var n = document.createElement('span');
    n.className = 'rest-n';
    n.textContent = '+' + hidden;
    rest.appendChild(n);
    rest.onclick = function (e) { e.stopPropagation(); showAll(sec, grid); };
    grid.appendChild(rest);
  }
  // The rest of the batch fades in where it belongs and what is below slides down to make room. The grid's own
  // height is not animated: a grid squeezed to a smaller height squeezes its rows, so the pictures would jump.
  function showAll(sec, grid) {
    var key = sec.__g.slug || 'unlabelled';
    expanded[key] = true;
    var was = [].slice.call(grid.querySelectorAll(':scope > .over'));
    was.forEach(function (el) { var im = el.querySelector('img'); if (im) im.loading = 'eager'; });
    var below = [], n = sec.nextElementSibling;
    for (; n; n = n.nextElementSibling) below.push(n);
    var foot = document.querySelector('footer');
    if (foot) below.push(foot);
    var tops = below.map(function (el) { return el.getBoundingClientRect().top; });
    peek(sec, grid);
    if (still()) return;
    below.forEach(function (el, i) {
      var d = tops[i] - el.getBoundingClientRect().top;
      if (d) el.animate([{ transform: 'translateY(' + d + 'px)' }, { transform: 'none' }], { duration: 300, easing: EASE });
    });
    was.forEach(function (el) { el.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 260, easing: 'ease' }); });
  }
  // Every batch on screen again, after the columns, a search or picking changed what a preview holds. With
  // "smooth" (Select and Cancel) it moves like a "+N" tap: pictures that come back fade in and the batches below
  // slide to their new place, instead of the whole list jumping in one frame.
  var repeekGen = 0;
  function repeek(smooth) {
    var gen = ++repeekGen;
    smooth = smooth && !still();
    var moving = [], tops = [], hidden = [];
    if (smooth) {
      secs.forEach(function (sec) { if (sec.isConnected) moving.push(sec); });
      var foot = document.querySelector('footer');
      if (foot) moving.push(foot);
      tops = moving.map(function (el) { return el.getBoundingClientRect().top; });
      hidden = [].slice.call(els.list.querySelectorAll('.grid > .shot.over'));
    }
    var c = 0;
    secs.forEach(function (sec) {
      var grid = sec.querySelector(':scope > .grid');
      if (grid && !grid.hidden && sec.__g) { c = c || colsOf(grid); peek(sec, grid, c); }
    });
    if (!smooth) return;
    var view = window.innerHeight;
    function onScreen(el) { var r = el.getBoundingClientRect(); return r.bottom > 0 && r.top < view; }
    function slide() {
      moving.forEach(function (el, i) {
        var top = el.getBoundingClientRect().top, d = tops[i] - top;
        if (d && Math.min(top, tops[i]) < view) el.animate([{ transform: 'translateY(' + d + 'px)' }, { transform: 'none' }], { duration: 300, easing: EASE });
      });
    }
    // Pictures going back behind a "+N" tile (Cancel) fade out where they are first, then the list closes up.
    var going = [].slice.call(els.list.querySelectorAll('.grid > .shot.over')).filter(function (el) {
      return hidden.indexOf(el) < 0 && (el.classList.remove('over'), onScreen(el) || (el.classList.add('over'), false));
    });
    if (going.length) {
      var tiles = [].slice.call(els.list.querySelectorAll('.grid > .more-tile'));
      tiles.forEach(function (el) { el.style.display = 'none'; });
      var fades = going.map(function (el) { return el.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 140, easing: 'ease', fill: 'forwards' }); });
      fades[0].finished.catch(function () {}).then(function () {
        if (gen !== repeekGen) {   // Select again (or a new layout) before the fade ended: that one decides
          fades.forEach(function (f) { f.cancel(); });
          tiles.forEach(function (el) { el.style.display = ''; });
          return;
        }
        tops = moving.map(function (el) { return el.getBoundingClientRect().top; });
        going.forEach(function (el, i) { el.classList.add('over'); fades[i].cancel(); });
        tiles.forEach(function (el) { el.style.display = ''; if (onScreen(el)) el.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 200, easing: 'ease' }); });
        slide();
      });
      return;
    }
    slide();
    hidden.forEach(function (el) {
      if (!el.classList.contains('over') && onScreen(el)) el.animate([{ opacity: 0 }, { opacity: 1 }], { duration: 260, easing: 'ease' });
    });
  }
  var lastCols = 0;
  window.addEventListener('resize', function () {
    requestAnimationFrame(function () {
      var any = els.list.querySelector('.group > .grid:not([hidden])');
      cols = 0; colsOf(any);
      if (cols !== lastCols) { lastCols = cols; repeek(); }
    });
  });

  function fold(sec, g, key, tw) {
    collapsed[key] = !collapsed[key];
    tw.classList.toggle('closed', !!collapsed[key]);
    tw.setAttribute('aria-expanded', collapsed[key] ? 'false' : 'true');
    // A closed batch keeps its tiles (hidden), so opening it again shows its pictures at once.
    var grid = sec.querySelector('.grid');
    if (collapsed[key]) {
      if (!grid) return;
      if (still()) { grid.hidden = true; return; }
      heightTo(grid, false, function () { if (collapsed[key]) grid.hidden = true; });
      return;
    }
    if (grid) {
      grid.getAnimations().forEach(function (a) { a.cancel(); });   // opened again mid-close
      if (grid.hidden) { grid.hidden = false; peek(sec, grid); if (!still()) heightTo(grid, true); }
      return;
    }
    grid = gridFor(g);
    if (still()) { sec.appendChild(grid); peek(sec, grid); return; }
    grid.style.display = 'none';
    sec.appendChild(grid);
    pictures(grid).then(function () {
      if (!grid.isConnected || collapsed[key]) return;
      grid.style.display = '';
      peek(sec, grid);
      heightTo(grid, true);
    });
  }


  function section(key) {
    var sec = document.createElement('section');
    sec.className = 'group';
    sec.appendChild(document.createElement('div')).className = 'head';
    secs.set(key, sec);
    return sec;
  }
  function heading(sec, g, key) {
    var old = sec.querySelector(':scope > .head');
    var head = document.createElement('div');
    head.className = 'head';
    // The whole name is the fold toggle: a 44pt row to the thumb, not a 24px triangle.
    var tw = document.createElement('button');
    tw.type = 'button';
    tw.className = 'fold' + (collapsed[key] ? ' closed' : '');
    tw.setAttribute('aria-expanded', collapsed[key] ? 'false' : 'true');
    tw.onclick = function () { if (picking) pickAll(sec); else fold(sec, sec.__g, key, tw); };
    var chev = document.createElement('span');
    chev.className = 'chev';
    chev.setAttribute('aria-hidden', 'true');
    var nm = document.createElement('span');
    nm.className = 'name';
    nm.textContent = g.label;
    var meta = document.createElement('span');
    meta.className = 'meta';
    parts(meta, [plural(g.count, 'file'), bytes(g.bytes), g.modified ? day(g.modified) : null]);
    var title = document.createElement('span');
    title.className = 'title';
    title.appendChild(nm);
    title.appendChild(meta);
    tw.appendChild(chev);
    tw.appendChild(title);
    var all = document.createElement('span');
    all.className = 'pick-all';
    all.setAttribute('aria-hidden', 'true');
    tw.appendChild(all);

    // Rename and Delete batch are rare, so they wait behind one button instead of sitting on every heading.
    var more = document.createElement('button');
    more.type = 'button';
    more.className = 'more';
    more.setAttribute('aria-label', 'Batch actions for ' + g.label);
    more.setAttribute('aria-haspopup', 'menu');
    more.setAttribute('aria-expanded', 'false');
    more.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="5.5" cy="12" r="1.7"/><circle cx="12" cy="12" r="1.7"/><circle cx="18.5" cy="12" r="1.7"/></svg>';
    more.onclick = function (e) { e.stopPropagation(); openMenu(more, sec.__g); };

    head.appendChild(tw);
    head.appendChild(more);
    old.replaceWith(head);
  }

  function render() {
    var shown = visibleGroups();
    var grow = [], fresh = [];

    if (!groups.length || !shown.length) {
      els.list.innerHTML = '<p class="empty">' + (groups.length ? 'No matches.' : 'No files yet.') + '</p>';
      secs.clear();
      return;
    }
    var empty = els.list.querySelector(':scope > .empty');
    if (empty) empty.remove();
    // The faint placeholder batches go with the first real ones; the batches are inserted ahead of them,
    // so left in place they would sit under the library for good.
    var ghost = els.list.querySelector(':scope > .ghost');
    if (ghost) ghost.remove();

    var keep = new Set(), prev = null, toPeek = [];
    shown.forEach(function (g) {
      var key = g.slug || 'unlabelled';
      keep.add(key);
      var sec = secs.get(key) || section(key);
      sec.__g = g;
      sec.style.display = '';
      // The heading is redrawn only when what it says changed.
      var sig = [g.label, g.count, g.bytes, g.modified ? day(g.modified) : ''].join('\u0000');
      if (sec.__sig !== sig) { sec.__sig = sig; heading(sec, g, key); }
      var grid = sec.querySelector(':scope > .grid');
      if (!collapsed[key]) {
        var next = gridFor(g, fresh);
        if (grid) {
          grid.hidden = false;
          var had = grid.querySelectorAll(':scope > .shot');
          var same = had.length === next.children.length;
          for (var i = 0; same && i < next.children.length; i++) same = had[i] === next.children[i];
          if (!same) { grid.replaceWith(next); grid = next; }
          else had.forEach(function (el, i) { el.onclick = function () { openViewer(g, i); }; });
        } else { sec.appendChild(next); grid = next; }
        // Files that just arrived in a batch are what its owner wants to see, so that batch shows whole.
        if (arrivals && fresh.some(function (el) { return el.parentNode === grid; })) expanded[key] = true;
        toPeek.push([sec, grid]);
      } else if (grid && grid.hidden) {   // a closed batch keeps fresh tiles ready to open
        var ready = gridFor(g); ready.hidden = true; grid.replaceWith(ready);
      }
      if (arrivals && arrivals.groups.has(key)) grow.push(sec);
      // Batches stay where they are in the page; only a moved or new one is placed.
      var want = prev ? prev.nextSibling : els.list.firstChild;
      if (want !== sec) els.list.insertBefore(sec, want);
      prev = sec;
    });
    secs.forEach(function (sec, key) { if (!keep.has(key)) { sec.remove(); secs.delete(key); } });
    // Once every batch is in the page, so the columns can be counted on one that is on screen.
    var c = 0;
    for (var t = 0; !c && t < toPeek.length; t++) c = colsOf(toPeek[t][1]);
    toPeek.forEach(function (p) { peek(p[0], p[1], c); });

    // Tiles of files that are gone are let go.
    var live = new Set();
    groups.forEach(function (g) { g.files.forEach(function (f) { live.add(tileKey(g, f)); }); });
    shots.forEach(function (_, k) { if (!live.has(k)) shots.delete(k); });
    picks.forEach(function (_, k) { if (!live.has(k)) picks.delete(k); });
    pickShow();

    if (arrivals && !still()) {
      grow.forEach(function (sec) { heightTo(sec, true); });
      fresh.forEach(function (el) {
        if (grow.indexOf(el.closest('.group')) >= 0) return;   // its whole batch grows in
        el.animate([{ opacity: 0, transform: 'scale(.92)' }, { opacity: 1, transform: 'none' }],
          { duration: 260, easing: EASE });
      });
    }
    if (revealNext && arrivals) { reveal(fresh, grow); revealNext = false; }
    arrivals = null;
  }

  /* After an upload the files' batch is what its owner wants to see next, wherever it sits in the library: the page
     scrolls to it unless it is already in view. */
  function reveal(fresh, grow) {
    var sec = grow[0] || null;
    for (var i = 0; !sec && i < fresh.length; i++) sec = fresh[i].closest('.group');
    if (!sec) return;
    var page = $('page'), box = sec.getBoundingClientRect(), view = page.getBoundingClientRect();
    if (box.top >= view.top && box.top < view.bottom - 160) return;
    var to = page.scrollTop + box.top - view.top - 8;
    page.scrollTo({ top: Math.max(0, to), behavior: still() ? 'auto' : 'smooth' });
  }

  // A video tile asks for its first frame only when it comes near the screen, as the pictures do (loading=lazy),
  // so opening the app doesn't fetch part of every video in the library.
  var videoWatch = window.IntersectionObserver ? new IntersectionObserver(function (seen) {
    seen.forEach(function (e) {
      if (!e.isIntersecting) return;
      videoWatch.unobserve(e.target);
      e.target.src = e.target.__src;
    });
  }, { root: $('page'), rootMargin: '600px 0px' }) : null;
  function nearScreen(v, src) {
    if (!videoWatch) { v.src = src; return; }
    v.__src = src;
    videoWatch.observe(v);
  }

  function card(g, f, index) {
    var href = seen(g, f);
    var shot = document.createElement('button');
    shot.type = 'button';
    shot.className = 'shot';
    shot.setAttribute('aria-label', 'Open ' + f.name);
    shot.onclick = function () { openViewer(g, index); };
    shot.__f = f;
    if (picks.has(tileKey(g, f))) shot.classList.add('picked');

    if (isVideo(f.name)) {
      // preload=metadata fetches a few KB, not the whole file; the #t=0.1 fragment is what makes
      // Safari paint a first frame instead of a black rectangle.
      var v = document.createElement('video');
      v.preload = 'metadata';
      v.muted = true;
      v.playsInline = true;
      shot.appendChild(v);
      nearScreen(v, href + '#t=0.1');
      var play = document.createElement('span');
      play.className = 'play';
      play.setAttribute('aria-hidden', 'true');
      play.innerHTML = '<svg viewBox="0 0 10 10"><path d="M2 1l7 4-7 4z"/></svg>';
      shot.appendChild(play);
    } else if (hasThumb(f.name)) {
      var img = document.createElement('img');
      img.src = thumbUrl(g, f);
      img.loading = 'lazy';
      img.decoding = 'async';
      img.alt = f.name;
      shot.appendChild(img);
    } else if (isPdf(f.name)) {
      // The top of the first page, where a letter's sender and title are, with a small PDF tag.
      var pg = document.createElement('img');
      pg.className = 'page';
      pg.src = thumbUrl(g, f);
      pg.loading = 'lazy';
      pg.decoding = 'async';
      pg.alt = f.name;
      pg.onerror = function () { pg.remove(); tag.remove(); docTile(shot, f); };
      shot.appendChild(pg);
      var tag = document.createElement('span');
      tag.className = 'kind';
      tag.textContent = 'PDF';
      shot.appendChild(tag);
    } else {
      docTile(shot, f);
    }

    shot.title = f.name + ' (' + bytes(f.size) + ')';
    return shot;
  }

  function docTile(shot, f) {
    var doc = document.createElement('span');
    doc.className = 'doc';
    doc.textContent = ext(f.name);
    shot.appendChild(doc);
    // Without a picture the name is the only way to tell two documents apart.
    var dn = document.createElement('span');
    dn.className = 'doc-name';
    dn.textContent = f.name;
    shot.appendChild(dn);
  }

  /* ── the batch menu ────────────────────────────────────────────────────── */

  var menu = null;
  function closeMenu() {
    if (!menu) return;
    var gone = menu.el;
    gone.style.pointerEvents = 'none';
    if (still()) gone.remove();
    else gone.animate([{ opacity: 1 }, { opacity: 0 }], { duration: 120, easing: 'ease' }).onfinish = function () { gone.remove(); };
    menu.from.setAttribute('aria-expanded', 'false');
    menu = null;
  }
  function openMenu(from, g) {
    var again = menu && menu.from === from;
    closeMenu();
    if (again) return;
    var el = document.createElement('div');
    el.className = 'menu';
    el.setAttribute('role', 'menu');
    function item(text, cls, fn) {
      var b = document.createElement('button');
      b.type = 'button';
      b.className = 'menu-item' + (cls ? ' ' + cls : '');
      b.setAttribute('role', 'menuitem');
      b.textContent = text;
      b.onclick = function (e) { if (fn(b, e) !== false) closeMenu(); };
      el.appendChild(b);
    }
    if (g.slug) item('Add files here', '', function () { addTo(g); });
    if (g.slug) item('Download all', '', function () { downloadAll(g); });
    item('Rename batch', '', function () { closeMenu(); rename(g); });
    item('Move files', '', function () { movePick(g); });
    // A whole batch goes at once, so the first tap only turns the item into a red "Delete 22 files"; the second
    // deletes, and Undo follows as for one file. Tapping anywhere else leaves the batch alone.
    if (g.slug) item('Delete batch', 'danger', function (b) {
      if (!b.classList.contains('sure')) {
        b.classList.add('sure');
        b.textContent = 'Delete ' + plural(g.count, 'file');
        return false;
      }
      deleteGroup(g);
    });
    document.body.appendChild(el);
    var z = pageZoom(), b = from.getBoundingClientRect(), h = el.offsetHeight, w = el.offsetWidth;
    var r = { top: b.top / z, bottom: b.bottom / z, right: b.right / z }, vw = window.innerWidth / z, vh = window.innerHeight / z;
    var top = r.bottom + 6 + h > vh - 16 ? r.top - 6 - h : r.bottom + 6;
    el.style.top = Math.max(8, top) + 'px';
    el.style.left = Math.max(8, Math.min(r.right - w, vw - w - 8)) + 'px';
    from.setAttribute('aria-expanded', 'true');
    menu = { el: el, from: from };
  }
  document.addEventListener('click', function (e) { if (menu && !menu.el.contains(e.target)) closeMenu(); });
  $('page').addEventListener('scroll', closeMenu, { passive: true });
  window.addEventListener('resize', closeMenu);

  // No "are you sure?": the file goes to the trash and the message that follows has Undo.
  function deleteFile(g, f, then) {
    api(url(g, f.name), { method: 'DELETE' }).then(function (r) {
      if (!r.ok) { refused('Delete', r); return; }
      undoer(r).then(function (undo) { tell('Deleted ' + f.name + '.', '', undo); });
      if (then) then();
      refresh();
    }).catch(failed('Delete'));
  }

  // More files for a batch that exists: its name goes in, and the picker opens in the same tap.
  function addTo(g) {
    if (sending) { openSheet(); return; }
    els.label.value = g.label;
    updateHint();
    openSheet();
    if (!staged.length) { fromFab = true; els.file.click(); }
  }

  /* Every file of a batch at once. In a browser that is one zip download. The iPhone home-screen app
     ignores downloads, so there the files are fetched and handed to the share sheet together (Save to
     Files, AirDrop, Mail); iOS opens it only straight after a tap, so a Share button follows once they
     are in. Past 1 GB that would not fit in the phone's memory, so the zip is the way, from Safari. */
  var SHARE_MAX = 1073741824;
  function downloadAll(g) {
    var zip = '/api/media/group/' + encodeURIComponent(g.slug) + '/zip';
    if (!viaShare) {
      var a = document.createElement('a');
      a.href = zip; a.download = g.label + '.zip';
      document.body.appendChild(a); a.click(); a.remove();
      return;
    }
    if (g.bytes > SHARE_MAX) { tell('Too large for the app. Open media.example.test in Safari to download it.', 'err'); return; }
    var files = [], i = 0;
    (function next() {
      if (i === g.files.length) {
        if (!navigator.canShare({ files: files })) { tell('This phone cannot share these files.', 'err'); return; }
        tell(plural(files.length, 'file') + ' ready.', '', function () {
          navigator.share({ files: files }).catch(function () {});
        }, 'Share');
        return;
      }
      var f = g.files[i];
      tell('Getting ' + (i + 1) + ' of ' + g.files.length, 'busy');
      api(seen(g, f)).then(function (r) {
        if (!r.ok) throw new Error(r.status);
        return r.blob();
      }).then(function (b) {
        files.push(new File([b], f.name, { type: b.type || 'application/octet-stream' }));
        i++; next();
      }).catch(function (e) { if (e !== SIGNED_OUT) tell('Could not get ' + f.name + '.', 'err'); });
    })();
  }

  /* Rename happens on the batch's own name: it becomes a field with the name selected. Done or tapping away
     saves, Esc puts the old name back. The new name shows at once; if the server refuses, the old one returns. */
  function sectionOf(g) {
    var found = null;
    secs.forEach(function (sec) { if (sec.__g && (sec.__g.slug || 'unlabelled') === (g.slug || 'unlabelled')) found = sec; });
    return found;
  }
  function rename(g) {
    var sec = sectionOf(g), head = sec && sec.querySelector(':scope > .head');
    if (!head || head.querySelector('.rename')) return;
    var field = document.createElement('input');
    field.className = 'rename';
    field.value = g.label;
    field.setAttribute('aria-label', 'Batch name');
    field.setAttribute('autocomplete', 'off');
    field.setAttribute('autocapitalize', 'sentences');
    field.setAttribute('enterkeyhint', 'done');
    field.maxLength = 120;
    head.classList.add('renaming');
    head.insertBefore(field, head.firstChild);
    field.focus();
    field.select();
    var done = false;
    function finish(save) {
      if (done) return;
      done = true;
      var next = field.value.trim();
      head.classList.remove('renaming');
      field.remove();
      if (!save || !next || next === g.label) return;
      var nm = head.querySelector('.name'), was = nm ? nm.textContent : '';
      if (nm) nm.textContent = next;
      api('/api/media/' + encodeURIComponent(g.slug || 'unlabelled'), {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ label: next })
      }).then(function (r) {
        if (!r.ok) { if (nm) nm.textContent = was; refused('Rename', r); return; }
        return r.json().then(function () { refresh(); });
      }).catch(function (e) { if (nm) nm.textContent = was; failed('Rename')(e); });
    }
    field.addEventListener('keydown', function (e) {
      if (e.isComposing) return;
      if (e.key === 'Enter') { e.preventDefault(); finish(true); }
      else if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); finish(false); }
    });
    field.addEventListener('blur', function () { finish(true); });
  }

  function deleteGroup(g) {
    if (!g.slug) { tell('Unnamed files can only be deleted one by one.', 'err'); return; }
    api('/api/media/group/' + encodeURIComponent(g.slug), { method: 'DELETE' }).then(function (r) {
      if (!r.ok) { refused('Delete', r); return; }
      undoer(r).then(function (undo) { tell('Deleted "' + g.label + '".', '', undo); });
      // The batch folds away, then the library catches up.
      var sec = null;
      els.list.querySelectorAll('.group').forEach(function (s) { if (s.__g === g) sec = s; });
      if (sec && !still()) heightTo(sec, false, function () { sec.style.display = 'none'; refresh(); });
      else refresh();
    }).catch(failed('Delete'));
  }

  // The first load takes the answer the page asked for at the top of its head (index.html), so the library is on its
  // way before the stylesheets and this script arrive; if that call failed or is missing, it asks again.
  function firstList() {
    var boot = window.__boot;
    window.__boot = null;
    if (!boot) return api('/api/media');
    return boot.then(function (r) {
      if (r.type === 'opaqueredirect' || r.status === 401) { showSignedOut(); throw SIGNED_OUT; }
      return r;
    }, function () { return api('/api/media'); });
  }

  /* The home-screen app keeps the last library it was sent on the phone (the shared opening's osmosisSnap: the list of
     batches and files only, never a picture), so opening it again draws the batches at once and the opening starts on
     them instead of a round trip later. The fresh answer follows: kept as well, and drawn in place only when it differs,
     after the opening has finished, so nothing swaps while the parts are still settling. Without osmosisSnap (a browser
     tab, an older copy of the opening) the page waits for the answer as before. */
  var snap = window.osmosisSnap || null;
  var SNAP = 'media', SNAP_AGE = 7 * 864e5, SNAP_MAX = 250000;
  var shownText = null;   // the answer the library on screen was drawn from
  var fresh = false;      // an answer has arrived since the page opened (not only the kept copy)
  function keep(text) {
    if (!snap) return;
    if (text.length <= SNAP_MAX) snap.keep(SNAP, text);
    else snap.forget();   // too big to be worth keeping: nothing older stays behind either
  }
  function drawKept() {
    var text = snap && snap.get(SNAP, SNAP_AGE);
    if (!text) return;
    var d;
    try { d = JSON.parse(text); } catch (e) { snap.forget(); return; }
    draw(d, text);
    snap.drawn();
  }

  function draw(d, text) {
    var before = groups.length ? groups : null, next = d.groups || [];
    if (before) {
      var had = new Set(), hadFiles = new Set();
      before.forEach(function (g) {
        had.add(g.slug || 'unlabelled');
        g.files.forEach(function (f) { hadFiles.add(tileKey(g, f)); });
      });
      arrivals = { groups: new Set(), files: new Set() };
      next.forEach(function (g) {
        if (!had.has(g.slug || 'unlabelled')) arrivals.groups.add(g.slug || 'unlabelled');
        g.files.forEach(function (f) { if (!hadFiles.has(tileKey(g, f))) arrivals.files.add(tileKey(g, f)); });
      });
    }
    groups = next;
    shownText = text;
    loaded = true;
    els.labels.innerHTML = '';
    groups.forEach(function (g) {
      var o = document.createElement('option');
      o.value = g.label;
      els.labels.appendChild(o);
    });
    renderTotals();
    render();
    updateHint();
    if (!placed) backInPlace();
  }

  /* Where the library was scrolled to and which batches were folded, kept for this visit (sessionStorage), so when
     iOS has thrown the page away in the background and starts it again, or the page is reloaded, it comes back where
     it was instead of at the top with every batch open. A fresh start of the app has nothing kept and opens at the top. */
  var PLACE = 'media-place', placed = false;
  function backInPlace() {
    placed = true;
    var at = null;
    try { at = JSON.parse(sessionStorage.getItem(PLACE) || 'null'); } catch (e) {}
    if (!at) return;
    var folded = at.collapsed || {}, changed = false;
    Object.keys(folded).forEach(function (k) { if (folded[k] && secs.has(k) && !collapsed[k]) { collapsed[k] = true; changed = true; } });
    if (changed) {
      secs.forEach(function (sec, k) {
        if (!collapsed[k]) return;
        var grid = sec.querySelector(':scope > .grid');
        if (grid) grid.hidden = true;
        sec.__sig = null;   // the heading is drawn again, closed
      });
      render();
    }
    if (at.top > 0) $('page').scrollTop = at.top;
  }
  function rememberPlace() {
    if (!placed) return;   // nothing drawn yet: keep what an earlier visit left
    try { sessionStorage.setItem(PLACE, JSON.stringify({ top: Math.round($('page').scrollTop), collapsed: collapsed })); } catch (e) {}
  }
  var placeTimer = 0;
  $('page').addEventListener('scroll', function () { clearTimeout(placeTimer); placeTimer = setTimeout(rememberPlace, 250); }, { passive: true });
  window.addEventListener('pagehide', rememberPlace);

  function refresh() {
    return firstList()
      .then(function (r) {
        if (!r.ok) { if (r.status === 403 && snap) snap.forget(); throw new Error(r.status); }
        return r.text();
      })
      .then(function (text) {
        var d = JSON.parse(text);
        keep(text);
        var first = !fresh;
        fresh = true;
        retryIn = 0;
        clearTimeout(retryTimer);
        if (text === shownText) return;
        // The kept library is on screen and the opening may still be moving it: the new one waits until it is done.
        if (first && shownText !== null && window.osmosisStartDone) {
          return window.osmosisStartDone.then(function () { draw(d, text); });
        }
        draw(d, text);
      })
      .then(function (v) { loadBin(); return v; })
      .catch(function (e) {
        // Signed out: a library this page was sent stays (the card says what to do). Only a kept copy on screen, or a
        // first open: nothing is shown, since nothing confirmed it may be seen.
        if (e === SIGNED_OUT) {
          if (!fresh) {
            groups = []; shownText = null; loaded = false; secs.clear(); shots.clear();
            els.list.innerHTML = '<p class="empty">Signed out.</p>';
            renderTotals();
          }
          return;
        }
        // No connection, or Media itself not answering (a failed request vs. an error answer): each says which,
        // since only the first is something to fix on the phone. A library already on screen stays as it was;
        // a first open gets a way to try again, and tries by itself (soon, then less often, and once back online).
        // A kept library with no answer yet stays too, and the page keeps trying quietly until one comes.
        var offline = e instanceof TypeError || navigator.onLine === false;
        if (loaded) {
          if (fresh || !retryIn) tell(offline ? 'Can’t refresh: no connection.' : 'Can’t refresh: Media isn’t answering.', 'err');
          if (!fresh) retryLater();
          return;
        }
        els.list.innerHTML = '<div class="empty">' + (offline ? 'Can’t reach Media.' : 'Media isn’t answering.')
          + '<button type="button" class="retry" id="retry">Try again</button></div>';
        $('retry').addEventListener('click', function () {
          this.disabled = true; this.textContent = 'Trying';
          refresh();
        });
        retryLater();
      });
  }
  var retryIn = 0, retryTimer = 0;
  function retryLater() {
    clearTimeout(retryTimer);
    retryIn = Math.min(retryIn ? retryIn * 2 : 2, 30);
    retryTimer = setTimeout(function () { if (!fresh && !signedOut && !document.hidden) refresh(); }, retryIn * 1000);
  }

  /* ── viewer ────────────────────────────────────────────────────────────── */

  var view = null; // {group, index}

  var closing = 0;
  function openViewer(g, i) {
    if (closing) { clearTimeout(closing); closing = 0; els.viewer.classList.remove('closing'); }
    view = { group: g, index: i };
    els.viewer.hidden = false;
    document.body.style.overflow = 'hidden';
    drawViewer();
  }

  // The viewer fades out where it is (a swipe down fades from where the finger let go).
  function closeViewer() {
    if (!view) return;
    view = null;
    var v = els.viewerStage.querySelector('video');
    if (v) v.pause();               // a playing video stops at once
    stopVideo();
    document.body.style.overflow = '';
    els.viewer.classList.add('closing');
    closing = setTimeout(function () {
      closing = 0;
      els.viewer.hidden = true;
      els.viewer.classList.remove('closing');
      els.viewerStage.innerHTML = '';
      els.viewerGlow.style.backgroundImage = '';
      els.viewerStage.style.transition = 'none';
      els.viewerStage.style.transform = '';
      els.viewer.style.removeProperty('--drag-fade');
    }, still() ? 0 : 180);
  }

  function step(d) {
    if (!view) return;
    var files = view.group.files;
    if (files.length < 2) return;
    view.index = (view.index + d + files.length) % files.length;
    drawViewer();
    // The next picture slides in from the side it was swiped from.
    var st = els.viewerStage;
    st.style.transition = 'none';
    st.style.transform = 'translateX(' + (d > 0 ? 36 : -36) + 'px)';
    st.style.opacity = '0';
    requestAnimationFrame(function () {
      requestAnimationFrame(function () {
        st.style.transition = '';
        st.style.transform = '';
        st.style.opacity = '';
      });
    });
  }

  // Delete from the viewer, then show the next file in the batch (or close on the last one).
  function deleteShown() {
    if (!view) return;
    var g = view.group, f = g.files[view.index];
    deleteFile(g, f, function () {
      if (!view || view.group !== g) return;
      g.files.splice(view.index, 1);
      if (!g.files.length) { closeViewer(); return; }
      if (view.index >= g.files.length) view.index = 0;
      drawViewer();
    });
  }

  /* Swipe left or right for the next file, down to put the viewer away: what every phone's
     photo viewer does, so a thumb never has to reach for the arrows. Two fingers are left
     to the browser, so a document can still be pinched up to read. */
  var drag = null, swiped = 0;
  function dragReset(animate) {
    var st = els.viewerStage;
    st.style.transition = animate ? '' : 'none';
    st.style.transform = '';
    els.viewer.style.removeProperty('--drag-fade');
  }
  els.viewer.addEventListener('pointerdown', function (e) {
    if (!view || e.pointerType === 'mouse' || !e.isPrimary) return;
    if (e.target.closest('button, a, .viewer-bar, .viewer-tools')) return;
    // The bottom of a video is its scrubber; leave it to the video.
    if (e.target.tagName === 'VIDEO') {
      var box = e.target.getBoundingClientRect();
      if (e.clientY > box.bottom - 64) return;
    }
    if (window.visualViewport && window.visualViewport.scale > 1.01) return; // zoomed in: panning
    drag = { x: e.clientX, y: e.clientY, dx: 0, dy: 0, axis: null };
  });
  els.viewer.addEventListener('pointermove', function (e) {
    if (!drag) return;
    drag.dx = (e.clientX - drag.x) / pageZoom();
    drag.dy = (e.clientY - drag.y) / pageZoom();
    if (!drag.axis) {
      if (Math.abs(drag.dx) < 10 && Math.abs(drag.dy) < 10) return;
      drag.axis = Math.abs(drag.dx) > Math.abs(drag.dy) ? 'x' : 'y';
    }
    var st = els.viewerStage;
    st.style.transition = 'none';
    if (drag.axis === 'x') {
      st.style.transform = 'translateX(' + drag.dx + 'px)';
    } else {
      var down = Math.max(0, drag.dy);
      st.style.transform = 'translateY(' + down + 'px) scale(' + Math.max(.82, 1 - down / 1400) + ')';
      els.viewer.style.setProperty('--drag-fade', Math.max(.25, 1 - down / 420));
    }
  });
  function dragEnd(e) {
    if (!drag) return;
    var d = drag; drag = null;
    if (d.axis) swiped = Date.now();
    if (e.type === 'pointercancel') { dragReset(true); return; }
    if (d.axis === 'x' && Math.abs(d.dx) > 56) { dragReset(false); step(d.dx < 0 ? 1 : -1); return; }
    if (d.axis === 'y' && d.dy > 110) { closeViewer(); return; }
    dragReset(true);
  }
  els.viewer.addEventListener('pointerup', dragEnd);
  els.viewer.addEventListener('pointercancel', dragEnd);


  /* A picture opens at once: the small version the grid already holds fills the frame first, and the
     original takes its place the moment it has arrived and decoded (a phone screenshot is 2-3 MB). */
  function fitTo(img, w, h, upscale) {
    var st = els.viewerStage, s = Math.min(st.clientWidth / w, st.clientHeight / h);
    if (!upscale) s = Math.min(s, 1);
    if (!(s > 0) || !isFinite(s)) return;
    img.style.width = Math.round(w * s) + 'px';
    img.style.height = Math.round(h * s) + 'px';
  }
  function showPicture(g, f, href) {
    var shown = view, full = new Image();
    full.alt = f.name;
    full.src = href;
    var ready = full.decode ? full.decode() : new Promise(function (r, x) { full.onload = r; full.onerror = x; });
    if (!hasThumb(f.name)) { els.viewerStage.appendChild(full); return; }
    var small = document.createElement('img');
    small.alt = f.name;
    small.className = 'standin';
    small.onload = function () { if (!full.parentNode) fitTo(small, small.naturalWidth, small.naturalHeight, true); };
    small.src = thumbUrl(g, f);
    els.viewerStage.appendChild(small);
    ready.then(function () {
      if (view !== shown || !small.isConnected || shown.group.files[shown.index] !== f) return;
      fitTo(full, full.naturalWidth, full.naturalHeight, false);
      small.replaceWith(full);
    }, function () {
      // The original could not be read: the stand-in stays rather than an empty frame.
      if (small.isConnected) small.classList.remove('standin');
    });
  }
  window.addEventListener('resize', function () {
    var img = view && els.viewerStage.querySelector('img');
    if (img && img.naturalWidth) fitTo(img, img.naturalWidth, img.naturalHeight, img.classList.contains('standin'));
  });

  /* ── a video's size: the original first, smaller copies for a slow connection ─
     Long videos get a 720p and a 480p copy on the server (made once, in the background). The choice is kept on this
     phone: the original by default, a fixed smaller size, or Auto, which plays the original and steps down to the
     copies (and lets the player pick between them) only when the film keeps stopping to load, and goes back up once
     the connection has room for the original again. */
  var QKEY = 'media-quality';
  var hlsLoading = null;
  var playing = null; // the video in the viewer: { v, f, href, mode, low, hls, started, showing, waitAt, stalls[], upAt }
  function loadHls() {
    if (window.Hls) return Promise.resolve(window.Hls);
    if (!hlsLoading) {
      hlsLoading = new Promise(function (ok, no) {
        var s = document.createElement('script');
        s.src = '/hls.light.min.js?v=1.7.4';
        s.onload = function () { if (window.Hls) ok(window.Hls); else no(new Error('no player')); };
        s.onerror = function () { hlsLoading = null; no(new Error('the player did not load')); };
        document.head.appendChild(s);
      });
    }
    return hlsLoading;
  }
  function savedQuality() { try { return localStorage.getItem(QKEY) || 'top'; } catch (e) { return 'top'; } }
  function ready(f) { return f.stream && f.stream.state === 'ready'; }
  function sizeName(w, h) { var l = Math.max(w || 0, h || 0); return l >= 1200 ? '720p' : '480p'; }
  function modeFor(f) {
    var want = savedQuality();
    if (!ready(f)) return 'top';
    if (want === 'auto' || want === 'top') return want;
    return f.stream.levels.indexOf(want) >= 0 ? want : 'top';
  }

  function stopVideo() {
    var p = playing;
    playing = null;
    closeQ();
    els.viewerQ.hidden = true;
    if (!p) return;
    clearInterval(p.timer);
    if (p.hls) { try { p.hls.destroy(); } catch (e) {} }
  }

  function startVideo(v, f, href) {
    stopVideo();
    var p = playing = { v: v, f: f, href: href, mode: modeFor(f), low: false, hls: null, started: false, stalls: [], upAt: 0, upTries: 0 };
    els.viewerQ.hidden = !f.stream;
    // A stop to load counts only once a source has been playing, and never for a jump the owner made.
    v.addEventListener('playing', function () {
      if (p.waitAt && p.settled) noteStall(p, Date.now() - p.waitAt);
      p.waitAt = 0;
      p.started = p.settled = true;
    });
    v.addEventListener('waiting', function () { if (p.settled && !v.seeking) p.waitAt = Date.now(); });
    // Auto on a copy: every 10 s, see whether the connection has room for the original again.
    p.timer = setInterval(function () { maybeUp(p); }, 10000);
    source(p, p.mode);
  }

  // A stall on the original under Auto: one longer than 2 s, or the third in half a minute, steps down.
  function noteStall(p, ms) {
    var now = Date.now();
    p.stalls = p.stalls.filter(function (t) { return now - t < 30000; });
    p.stalls.push(now);
    if (p.mode !== 'auto' || p.low || !ready(p.f)) return;
    if (ms > 2000 || p.stalls.length >= 3) { p.low = true; p.stalls = []; source(p, 'auto'); }
  }
  function maybeUp(p) {
    if (playing !== p || p.mode !== 'auto' || !p.low || !p.hls || p.v.paused) return;
    var v = p.v, need = p.f.size * 8 / (v.duration || 1);
    var ahead = 0;
    for (var i = 0; i < v.buffered.length; i++) { if (v.buffered.start(i) <= v.currentTime && v.buffered.end(i) >= v.currentTime) ahead = v.buffered.end(i) - v.currentTime; }
    // Room for the original with plenty to spare, three checks running, and not straight after a failed try.
    if (p.hls.bandwidthEstimate > need * 2.5 && ahead > 15 && Date.now() - p.upAt > 300000 * p.upTries) {
      p.good = (p.good || 0) + 1;
      if (p.good >= 3) { p.good = 0; p.low = false; p.upAt = Date.now(); p.upTries++; source(p, 'auto'); }
    } else { p.good = 0; }
  }

  // Plays this mode from where the film is now, playing on if it was.
  function source(p, mode) {
    var v = p.v, at = v.currentTime || 0, go = !p.started || !v.paused;
    if (p.hls) { try { p.hls.destroy(); } catch (e) {} p.hls = null; }
    p.mode = mode;
    p.settled = false;
    p.waitAt = 0;
    // Autoplay rather than a later play(): a phone allows it for a video opened by a tap, whenever it is ready.
    v.autoplay = go;
    var resume = function () {
      if (at > 0) { try { v.currentTime = at; } catch (e) {} }
      if (go) { var r = v.play(); if (r && r.catch) r.catch(function () {}); }
    };
    if (mode === 'top' || (mode === 'auto' && !p.low)) {
      p.showing = p.f.stream ? p.f.stream.original : '';
      drawQ();
      v.addEventListener('loadedmetadata', resume, { once: true });
      v.src = p.href;
      return;
    }
    var url = '/api/stream/' + p.f.stream.key + '/' + (mode === 'auto' ? 'master.m3u8' : mode + '/index.m3u8');
    p.showing = mode === 'auto' ? '' : mode;
    drawQ();
    loadHls().then(function (Hls) {
      if (playing !== p || p.mode !== mode) return;
      if (Hls.isSupported()) {
        var h = p.hls = new Hls({ startPosition: at, maxBufferLength: 30, backBufferLength: 30 });
        h.on(Hls.Events.MANIFEST_PARSED, function () { if (go) { var r = v.play(); if (r && r.catch) r.catch(function () {}); } });
        h.on(Hls.Events.LEVEL_SWITCHED, function (e, d) {
          var L = h.levels[d.level];
          if (L && playing === p) { p.showing = sizeName(L.width, L.height); drawQ(); }
        });
        h.on(Hls.Events.ERROR, function (e, d) {
          // A copy that cannot be played: back to the original, which always works.
          if (d.fatal && playing === p) { p.low = false; source(p, 'top'); }
        });
        h.loadSource(url);
        h.attachMedia(v);
      } else if (v.canPlayType('application/vnd.apple.mpegurl')) {
        v.addEventListener('loadedmetadata', resume, { once: true });
        v.src = url;
      } else {
        source(p, 'top');
      }
    }, function () { if (playing === p) source(p, 'top'); });
  }

  // The size button in the viewer's bar: what is chosen, and under Auto what plays now.
  function drawQ() {
    var p = playing;
    if (!p || !p.f.stream) return;
    var name = savedQuality();
    if (!ready(p.f)) name = 'top';
    els.viewerQText.textContent = name === 'auto' ? 'Auto' : name === 'top' ? p.f.stream.original : name;
    els.viewerQNow.textContent = name === 'auto' && p.showing ? p.showing : '';
    els.viewerQNow.hidden = !els.viewerQNow.textContent;
    els.viewerQ.setAttribute('aria-label', 'Video size: ' + els.viewerQText.textContent + (els.viewerQNow.textContent ? ', playing ' + els.viewerQNow.textContent : ''));
  }
  function openQ() {
    var p = playing;
    if (!p || !p.f.stream) return;
    var m = els.viewerQMenu, chosen = ready(p.f) ? savedQuality() : 'top';
    m.innerHTML = '';
    var rows = [['top', p.f.stream.original]];
    if (ready(p.f)) {
      p.f.stream.levels.forEach(function (l) { rows.push([l, l]); });
      rows.push(['auto', 'Auto']);
    }
    rows.forEach(function (r) {
      var b = document.createElement('button');
      b.type = 'button';
      b.className = 'q-row' + (r[0] === chosen ? ' on' : '');
      b.setAttribute('role', 'menuitemradio');
      b.setAttribute('aria-checked', r[0] === chosen ? 'true' : 'false');
      b.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 12.5l4.5 4.5L19 7.5"/></svg>';
      var t = document.createElement('span');
      t.textContent = r[1];
      b.appendChild(t);
      b.onclick = function () {
        try { localStorage.setItem(QKEY, r[0]); } catch (e) {}
        closeQ();
        if (playing === p) { p.low = false; p.upTries = 0; source(p, r[0]); }
      };
      m.appendChild(b);
    });
    if (!ready(p.f)) {
      // Still being made: say how far, so the owner knows smaller sizes are coming.
      var soon = document.createElement('div');
      soon.className = 'q-soon';
      var bar = document.createElement('i');
      bar.style.setProperty('--p', (p.f.stream.percent || 0) + '%');
      var t2 = document.createElement('span');
      t2.textContent = 'Smaller sizes ' + (p.f.stream.percent || 0) + '%';
      soon.appendChild(t2);
      soon.appendChild(bar);
      m.appendChild(soon);
    }
    m.hidden = false;
    els.viewerQ.setAttribute('aria-expanded', 'true');
  }
  function closeQ() {
    els.viewerQMenu.hidden = true;
    els.viewerQ.setAttribute('aria-expanded', 'false');
  }
  els.viewerQ.addEventListener('click', function (e) {
    e.stopPropagation();
    if (els.viewerQMenu.hidden) openQ(); else closeQ();
  });
  // With the menu open, a tap anywhere else only closes the menu (never the viewer behind it).
  document.addEventListener('click', function (e) {
    if (els.viewerQMenu.hidden || els.viewerQMenu.contains(e.target) || els.viewerQ.contains(e.target)) return;
    e.stopPropagation();
    e.preventDefault();
    closeQ();
  }, true);

  function drawViewer() {
    var g = view.group, f = g.files[view.index], href = seen(g, f);
    stopVideo();
    els.viewerStage.innerHTML = '';
    parts(els.viewerName, [f.name, bytes(f.size)]);
    els.viewerPos.textContent = (view.index + 1) + ' / ' + g.files.length;
    els.viewerDl.href = url(g, f.name, true);
    els.viewerDlText.textContent = 'Download';

    // The picture lights the room it is being looked at in: the same file, blown
    // up and blurred behind itself. The thumbnail does that job as well as the
    // original — it is about to be blurred past recognition — and it arrives first,
    // so the room is lit while the full picture is still coming down the wire.
    els.viewerGlow.style.backgroundImage = hasThumb(f.name)
      ? 'url("' + thumbUrl(g, f) + '")'
      : '';

    if (isVideo(f.name)) {
      var v = document.createElement('video');
      v.controls = true;
      v.playsInline = true;
      els.viewerStage.appendChild(v);
      startVideo(v, f, href);
    } else if (isDisplayableImage(f.name)) {
      showPicture(g, f, href);
    } else if (isPdf(f.name)) {
      // The first page as a sheet of paper, and the whole document one tap away (on the page or the button).
      var sheet = document.createElement('div');
      sheet.className = 'pdf-view';
      var open = document.createElement('a');
      open.href = href; open.target = '_blank'; open.rel = 'noopener';
      open.className = 'pdf-page';
      open.setAttribute('aria-label', 'Open ' + f.name);
      var pic = document.createElement('img');
      pic.alt = '';
      pic.src = thumbUrl(g, f);
      pic.onerror = function () { open.remove(); };
      open.appendChild(pic);
      var btn = document.createElement('a');
      btn.className = 'viewer-btn';
      btn.href = href; btn.target = '_blank'; btn.rel = 'noopener';
      btn.textContent = 'Open PDF';
      sheet.appendChild(open);
      sheet.appendChild(btn);
      els.viewerStage.appendChild(sheet);
    } else {
      // HEIC and anything else the browser will not paint inline: say so and offer the file
      // rather than showing an empty frame.
      var p = document.createElement('p');
      p.className = 'fallback';
      p.innerHTML = 'No preview.<br>'
        + '<a class="viewer-btn" style="margin-top:12px" href="'
        + href + '" target="_blank" rel="noopener">Open</a>';
      els.viewerStage.appendChild(p);
    }

    var single = g.files.length < 2;
    els.viewerPrev.hidden = single;
    els.viewerNext.hidden = single;
  }

  /* ── wiring ────────────────────────────────────────────────────────────── */

  els.label.addEventListener('input', updateHint);
  els.drop.onclick = function () { els.file.click(); };
  els.file.onchange = function () { add(els.file.files); els.file.value = ''; };
  // Backing out of the picker from the Add button leaves nothing to look at, so the sheet goes too.
  els.file.addEventListener('cancel', function () { if (fromFab && !staged.length && !sending) closeSheet(); });

  /* ── the upload sheet (phones) ─────────────────────────────────────────── */

  var narrow = matchMedia('(max-width: 919px)');
  var cols = els.uploader.parentNode, fromFab = false;

  // The scrolling page is masked at its top edge, which would also clip a sheet fixed inside it,
  // so on a phone the panel lives in the body instead.
  function place() {
    if (narrow.matches) {
      els.uploader.classList.add('sheet');
      els.uploader.setAttribute('role', 'dialog');
      els.uploader.setAttribute('aria-modal', 'true');
      document.body.insertBefore(els.uploader, els.addFab);
    } else {
      closeSheet(0);
      // The shared sheet movement leaves its place on the panel; the column has no use for it.
      ['transition', 'transform', 'top', 'bottom'].forEach(function (k) { els.uploader.style[k] = ''; });
      els.uploader.classList.remove('sheet');
      els.uploader.removeAttribute('role');
      els.uploader.removeAttribute('aria-modal');
      cols.insertBefore(els.uploader, cols.firstChild);
    }
  }
  var scrimOut = 0, shown = false;
  // The sheet moves as every example.test sheet does (example.test/osmosis-sheet.js): it opens at thumb height,
  // a pull down at the top of its content lowers or closes it, and it glides on at the finger's speed. Without
  // that script it just slides up and down.
  function moves() {
    return window.osmosisSheet ? osmosisSheet(els.uploader, { grips: '.grab, .add-head', close: closeSheet }) : null;
  }
  function openSheet() {
    if (!narrow.matches) return;
    scrimShow(false);
    shown = true;
    els.uploader.classList.add('open');
    document.body.classList.add('sheet-open');
    var c = moves();
    if (c) c.open();
  }
  // The backdrop fades out with the sheet going down, rather than vanishing under it.
  function scrimHide(ms) {
    if (!els.scrim.hidden && !still() && ms > 0) {
      els.scrim.classList.add('out');
      els.scrim.style.animationDuration = Math.min(ms, 320) + 'ms';
      clearTimeout(scrimOut);
      scrimOut = setTimeout(function () { els.scrim.hidden = true; els.scrim.classList.remove('out', 'over'); els.scrim.style.animationDuration = ''; }, Math.min(ms, 320));
    } else { els.scrim.hidden = true; els.scrim.classList.remove('over'); }
  }
  function scrimShow(over) {
    clearTimeout(scrimOut);
    els.scrim.classList.remove('out');
    els.scrim.classList.toggle('over', !!over);
    els.scrim.hidden = false;
  }
  function closeSheet(ms) {
    fromFab = false;
    var c = shown && els.uploader.osmosisSheet;
    var was = shown;
    shown = false;
    // How long the sheet takes to go: a drag that pulled it away says, a tap takes the usual time.
    ms = typeof ms === 'number' ? ms : (c ? 320 : 220);
    if (was) scrimHide(ms);
    // With the shared movement the panel stays visible until it is off the screen.
    if (c) c.close(ms, function () { if (!shown) els.uploader.classList.remove('open'); });
    else els.uploader.classList.remove('open');
    document.body.classList.remove('sheet-open');
    if (!sending) fabText();
  }
  function fabText() {
    els.addFabText.textContent = staged.length ? plural(staged.length, 'file') + ' ready' : 'Add';
  }
  els.addFab.onclick = function () {
    openSheet();
    // Nothing waiting: the picker is what Add means, opened in the same tap.
    if (!staged.length && !sending) { fromFab = true; els.file.click(); }
  };
  els.sheetClose.onclick = closeSheet;
  els.scrim.onclick = function () { if (binOpen) closeBin(); else if (moving) closeMover(); else closeSheet(); };
  if (narrow.addEventListener) narrow.addEventListener('change', place);
  place();
  els.upload.onclick = send;
  els.clear.onclick = clearStage;
  els.search.addEventListener('input', render);
  // The library narrows as you type, so the keyboard's search key has nothing left to do: it puts the keyboard
  // away and leaves what was found in view (as in Sessions). Not while a word is still being composed. Esc
  // empties the field first; pressed again it lets go.
  els.search.addEventListener('keydown', function (e) {
    if (e.isComposing) return;
    if (e.key === 'Enter') { e.preventDefault(); els.search.blur(); return; }
    if (e.key !== 'Escape') return;
    if (els.search.value) { e.preventDefault(); e.stopPropagation(); els.search.value = ''; render(); }
    else els.search.blur();
  });
  // The batch name is the last thing typed before choosing files or sending them: its Done key puts the
  // keyboard away so the buttons below are in view, instead of doing nothing.
  els.label.addEventListener('keydown', function (e) {
    if (e.key === 'Enter' && !e.isComposing) { e.preventDefault(); els.label.blur(); }
  });
  // On a phone the sort is an icon; it takes the colour while the library is sorted any way but newest first.
  function sortMark() { els.sort.classList.toggle('on', els.sort.value !== 'recent'); }
  els.sort.addEventListener('change', function () { sortMark(); render(); });
  sortMark();

  /* ── moving some files to another batch ──
     Select turns a tap on a picture into picking it (a tap on a batch's name picks all of it), and a bar at the
     bottom counts them and has Move. Move offers every batch and a new name; the files go there, the batch they
     left keeps its other files (or goes, when none are left), and Undo puts them back. The viewer moves the one
     file it shows. A long press is left alone: on a phone it is how a picture is saved. */
  var pickbarOut = 0;
  function pickStart() {
    if (picking) return;
    picking = true;
    closeMenu();
    document.body.classList.add('picking');
    els.pickBtn.setAttribute('aria-pressed', 'true');
    clearTimeout(pickbarOut);
    els.pickbar.classList.remove('out');
    els.pickbar.hidden = false;
    repeek(true);
    pickShow();
  }
  function pickEnd() {
    if (!picking) return;
    picking = false;
    picks.clear();
    document.body.classList.remove('picking');
    els.pickBtn.setAttribute('aria-pressed', 'false');
    // The bar fades as the Add button comes back, instead of vanishing in one frame.
    els.pickbar.classList.add('out');
    clearTimeout(pickbarOut);
    pickbarOut = setTimeout(function () { els.pickbar.hidden = true; els.pickbar.classList.remove('out'); }, 150);
    repeek(true);
    pickShow();
  }
  // The ticks on the tiles, how much of each batch is picked, and the count.
  function pickShow() {
    shots.forEach(function (el, k) { el.classList.toggle('picked', picks.has(k)); });
    secs.forEach(function (sec) {
      var g = sec.__g, n = 0;
      if (g) g.files.forEach(function (f) { if (picks.has(tileKey(g, f))) n++; });
      sec.classList.toggle('all-picked', !!g && n > 0 && n === g.files.length);
      sec.classList.toggle('some-picked', n > 0 && (!g || n < g.files.length));
    });
    var n = picks.size;
    els.pickCount.textContent = n ? plural(n, 'file') : 'Pick files';
    els.pickMove.disabled = !n;
  }
  function pickOne(el) {
    var sec = el.closest('.group'), g = sec && sec.__g, f = el.__f;
    if (!g || !f) return;
    var k = tileKey(g, f);
    if (picks.has(k)) picks.delete(k); else picks.set(k, { g: g, f: f });
    pickShow();
  }
  function pickAll(sec) {
    var g = sec.__g;
    if (!g) return;
    var every = g.files.every(function (f) { return picks.has(tileKey(g, f)); });
    g.files.forEach(function (f) {
      var k = tileKey(g, f);
      if (every) picks.delete(k); else picks.set(k, { g: g, f: f });
    });
    pickShow();
  }
  // From a batch's menu: picking starts with that batch open; one file has nothing to choose between.
  function movePick(g) {
    if (g.files.length === 1) { openMover([{ g: g, f: g.files[0] }], 'menu'); return; }
    var key = g.slug || 'unlabelled', sec = secs.get(key);
    if (collapsed[key] && sec) { var tw = sec.querySelector('.fold'); if (tw) fold(sec, g, key, tw); }
    pickStart();
  }
  // A tap on a picture while picking picks it; it reaches the picture's own open-the-viewer never.
  els.list.addEventListener('click', function (e) {
    if (!picking) return;
    var el = e.target.closest && e.target.closest('.shot');
    if (!el || !el.__f) return;
    e.preventDefault();
    e.stopPropagation();
    pickOne(el);
  }, true);
  els.pickBtn.onclick = function () { if (picking) pickEnd(); else pickStart(); };
  els.pickOff.onclick = pickEnd;
  els.pickMove.onclick = function () {
    if (!picks.size) return;
    var list = [];
    picks.forEach(function (p) { list.push(p); });
    openMover(list, 'picks');
  };
  if (els.viewerMove) els.viewerMove.onclick = function () {
    if (!view) return;
    openMover([{ g: view.group, f: view.group.files[view.index] }], 'viewer');
  };

  // The panel: a new name, or one of the batches.
  function moverSheet() {
    return window.osmosisSheet ? osmosisSheet(els.mover, { body: els.moverList, grips: '.grab, .mover-head', close: closeMover }) : null;
  }
  function openMover(files, from) {
    moving = { files: files, from: from };
    els.moverTitle.textContent = 'Move ' + plural(files.length, 'file');
    els.moverName.value = '';
    moverRows();
    scrimShow(from === 'viewer');
    els.mover.classList.toggle('over', from === 'viewer');
    els.mover.hidden = false;
    void els.mover.offsetHeight;
    els.mover.classList.add('open');
    var c = moverSheet();
    if (c) c.open();
  }
  function closeMover(ms) {
    if (!moving) return;
    moving = null;
    var c = els.mover.osmosisSheet;
    ms = typeof ms === 'number' ? ms : (c ? 320 : 220);
    scrimHide(ms);
    var gone = function () { if (!moving) { els.mover.classList.remove('open', 'over'); els.mover.hidden = true; } };
    if (c) c.close(ms, gone);
    else { els.mover.classList.remove('open'); setTimeout(gone, still() ? 0 : ms); }
  }
  els.moverClose.onclick = function () { closeMover(); };

  /* ── recently deleted ──────────────────────────────────────────────────── */
  // A delete waits a week in the trash. Undo on the message reaches it for seven seconds; this reaches it all week.
  var bin = [], binOpen = false;
  function loadBin() {
    return api('/api/trash').then(function (r) { return r.ok ? r.json() : null; }).then(function (d) {
      if (!d) return;
      bin = d.entries || [];
      els.binBtn.hidden = !bin.length;
      els.binCount.textContent = bin.length;
      if (binOpen) { if (bin.length) binRows(); else closeBin(); }
    }).catch(function () {});
  }
  function binSheet() {
    return window.osmosisSheet ? osmosisSheet(els.bin, { body: els.binList, grips: '.grab, .mover-head', close: closeBin }) : null;
  }
  function openBin() {
    binOpen = true;
    binRows();
    scrimShow(false);
    els.bin.hidden = false;
    void els.bin.offsetHeight;
    els.bin.classList.add('open');
    var c = binSheet();
    if (c) c.open();
  }
  function closeBin(ms) {
    if (!binOpen) return;
    binOpen = false;
    var c = els.bin.osmosisSheet;
    ms = typeof ms === 'number' ? ms : (c ? 320 : 220);
    scrimHide(ms);
    var gone = function () { if (!binOpen) { els.bin.classList.remove('open'); els.bin.hidden = true; } };
    if (c) c.close(ms, gone);
    else { els.bin.classList.remove('open'); setTimeout(gone, still() ? 0 : ms); }
  }
  els.binBtn.onclick = openBin;
  $('binClose').onclick = function () { closeBin(); };
  var DAY = 86400000;
  function binRows() {
    els.binList.textContent = '';
    bin.forEach(function (e) {
      var row = document.createElement('div');
      row.className = 'bin-row';
      var pic = document.createElement('span');
      pic.className = 'mover-pic bin-pic';
      pic.innerHTML = e.count > 1
        ? '<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="4" y="7" width="12" height="12" rx="2"/><path d="M8 4.5h9.5A2.5 2.5 0 0 1 20 7v9.5"/></svg>'
        : '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 3.5h7l4 4V20a.5.5 0 0 1-.5.5h-10.5a.5.5 0 0 1-.5-.5V4a.5.5 0 0 1 .5-.5z"/><path d="M14 3.5V8h4"/></svg>';
      var txt = document.createElement('span');
      txt.className = 'bin-text';
      var nm = document.createElement('span');
      nm.className = 'mover-label';
      nm.textContent = e.batch;
      var meta = document.createElement('span');
      meta.className = 'bin-meta';
      var what = document.createElement('span');
      what.className = 'bin-what';
      what.textContent = e.count > 1 ? plural(e.count, 'file') : e.first;
      // Days it can still come back, as a clock and a number.
      var left = Math.max(1, Math.ceil((Date.parse(e.until) - Date.now()) / DAY));
      var days = document.createElement('span');
      days.className = 'bin-days' + (left <= 1 ? ' soon' : '');
      days.title = 'Kept ' + plural(left, 'more day');
      days.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="8"/><path d="M12 8v4l2.5 2"/></svg>';
      days.appendChild(document.createTextNode(left + 'd'));
      meta.appendChild(what); meta.appendChild(days);
      txt.appendChild(nm); txt.appendChild(meta);
      var put = document.createElement('button');
      put.type = 'button';
      put.className = 'bin-put';
      put.textContent = 'Put back';
      put.setAttribute('aria-label', 'Put back ' + (e.count > 1 ? plural(e.count, 'file') + ' of ' + e.batch : e.first));
      put.onclick = function () { putBack(e, row, put); };
      row.appendChild(pic); row.appendChild(txt); row.appendChild(put);
      els.binList.appendChild(row);
    });
  }
  // Put back: the files return to their batch, the sheet goes, and the page brings that batch into view: seeing them
  // again is why they were put back.
  function putBack(e, row, btn) {
    btn.disabled = true;
    api('/api/trash/' + encodeURIComponent(e.id) + '/restore', { method: 'POST' }).then(function (r) {
      if (!r.ok) { btn.disabled = false; refused('Put back', r); return; }
      bin = bin.filter(function (x) { return x.id !== e.id; });
      els.binCount.textContent = bin.length;
      els.binBtn.hidden = !bin.length;
      row.remove();
      closeBin();
      tell('Put back in ' + e.batch + '.');
      revealNext = true;
      refresh().then(function () { revealNext = false; });
    }).catch(function (x) { btn.disabled = false; failed('Put back')(x); });
  }

  function moverRows() {
    els.moverList.textContent = '';
    // Named batches as the library lists them, newest first; the files with no name last.
    var named = groups.filter(function (g) { return g.slug && g.slug !== 'unlabelled'; });
    var bare = groups.filter(function (g) { return !g.slug || g.slug === 'unlabelled'; });
    named.concat(bare.length ? [bare[0]] : [{ slug: 'unlabelled', label: 'Unlabelled', files: [], count: 0 }]).forEach(function (g) {
      var unnamed = !g.slug || g.slug === 'unlabelled';
      var b = document.createElement('button');
      b.type = 'button';
      b.className = 'mover-row' + (unnamed ? ' bare' : '');
      // Where every one of them already is: nothing to move.
      b.disabled = moving.files.every(function (p) { return (p.g.slug || 'unlabelled') === (g.slug || 'unlabelled'); });
      var pic = document.createElement('span');
      pic.className = 'mover-pic';
      var first = g.files.filter(function (f) { return hasThumb(f.name); })[0];
      if (first) {
        var img = document.createElement('img');
        img.src = thumbUrl(g, first); img.alt = ''; img.loading = 'lazy'; img.decoding = 'async';
        pic.appendChild(img);
      }
      var nm = document.createElement('span');
      nm.className = 'mover-label';
      nm.textContent = unnamed ? 'Unlabelled' : g.label;
      var ct = document.createElement('span');
      ct.className = 'mover-count';
      ct.textContent = g.count;
      b.appendChild(pic); b.appendChild(nm); b.appendChild(ct);
      b.onclick = function () { moveTo(unnamed ? { label: '' } : { slug: g.slug, label: g.label }); };
      els.moverList.appendChild(b);
    });
  }
  function moveNew() {
    var name = els.moverName.value.trim();
    if (!name) { els.moverName.focus(); return; }
    moveTo({ label: name });
  }
  els.moverNew.onclick = moveNew;
  els.moverName.addEventListener('keydown', function (e) { if (e.key === 'Enter' && !e.isComposing) { e.preventDefault(); moveNew(); } });

  function sendMove(body) {
    return api('/api/media/move', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });
  }
  function moveTo(target) {
    if (!moving) return;
    var job = moving, labels = {};
    groups.forEach(function (g) { labels[g.slug || ''] = g.label; });
    var body = { files: job.files.map(function (p) { return { slug: p.g.slug || '', name: p.f.name }; }), label: target.label };
    if (target.slug != null) body.slug = target.slug;
    sendMove(body).then(function (r) {
      if (!r.ok) { refused('Move', r); return; }
      return r.json().then(function (d) {
        closeMover();
        var moved = d.moved || [];
        if (!moved.length) { tell('Already there.'); return; }
        // The batch they went to opens, so they can be seen there.
        var key = d.slug || 'unlabelled';
        if (collapsed[key]) { collapsed[key] = false; var sec = secs.get(key); if (sec) { sec.__sig = null; var gr = sec.querySelector(':scope > .grid'); if (gr) gr.hidden = false; } }
        // Sorting a pile of unnamed uploads goes on until it is sorted; anything else is done.
        if (job.from === 'picks') {
          var fromBare = job.files.every(function (p) { return !p.g.slug || p.g.slug === 'unlabelled'; });
          var left = groups.some(function (g) { return (!g.slug || g.slug === 'unlabelled') && g.files.length > job.files.length; });
          if (!(fromBare && left && key !== 'unlabelled')) pickEnd();
          else { picks.clear(); pickShow(); }
        }
        if (job.from === 'viewer' && view) {
          var g = view.group, i = g.files.indexOf(job.files[0].f);
          if (i >= 0) g.files.splice(i, 1);
          if (!g.files.length) closeViewer();
          else { if (view.index >= g.files.length) view.index = 0; drawViewer(); }
        }
        tell('Moved ' + plural(moved.length, 'file') + ' to ' + d.label + '.', '', function () { moveBack(d, moved, labels); });
        refresh();
      });
    }).catch(failed('Move'));
  }
  // Undo: each file back into the batch it came from, which is made again under its old name if it went.
  function moveBack(d, moved, labels) {
    var by = {};
    moved.forEach(function (m) {
      var from = m.from.slug || '';
      (by[from] = by[from] || []).push({ slug: d.slug || '', name: m.name });
    });
    Promise.all(Object.keys(by).map(function (from) {
      return sendMove({ files: by[from], slug: from, label: labels[from] || '' }).then(function (r) { if (!r.ok) throw r; });
    })).then(function () { tell('Put back.'); refresh(); }, function (r) {
      if (r === SIGNED_OUT) return;
      if (r && r.status) refused('Undo', r); else failed('Undo')(r);
      refresh();
    });
  }

  /* ── dropping and pasting files ──
     Files dropped anywhere on the page are added, not only on the box: a frame round the window shows
     it will take them. Dropped on a batch in the library, they go straight up into that batch, since
     where they belong is already said. A dropped folder brings every file inside it, and its name
     becomes the batch name when none is typed. A pasted screenshot or copied file is added too. */
  var zone = $('dropzone'), zoneText = $('dropzoneText');
  var dragDepth = 0, dragWatch = 0, dragOn = null;
  function carriesFiles(e) {
    var t = e.dataTransfer && e.dataTransfer.types;
    return !!t && Array.prototype.indexOf.call(t, 'Files') !== -1;
  }
  function takesDrops() { return !signedOut && !view; }
  // The batch under the pointer, when a drop there can go straight up: not while other chosen files
  // wait for Upload, which would leave them behind.
  function batchUnder(e) {
    if (staged.length && !sending) return null;
    var sec = e.target && e.target.closest ? e.target.closest('#list .group') : null;
    return sec && sec.__g ? sec : null;
  }
  function dragShow(sec) {
    document.body.classList.add('dragging');
    els.drop.classList.add('over');
    if (sec !== dragOn) {
      if (dragOn) dragOn.classList.remove('drop-into');
      dragOn = sec;
      if (sec) sec.classList.add('drop-into');
    }
    zone.classList.toggle('on-batch', !!sec);
    zoneText.textContent = sec ? 'Add to ' + sec.__g.label : 'Drop to add';
  }
  function dragHide() {
    dragDepth = 0;
    clearTimeout(dragWatch);
    document.body.classList.remove('dragging');
    els.drop.classList.remove('over');
    if (dragOn) dragOn.classList.remove('drop-into');
    dragOn = null;
  }
  // A drag that leaves the window, or is called off with Escape, does not always say so; one that has
  // gone quiet for a moment is over.
  function dragAlive() { clearTimeout(dragWatch); dragWatch = setTimeout(dragHide, 900); }

  window.addEventListener('dragenter', function (e) {
    e.preventDefault();
    if (!carriesFiles(e) || !takesDrops()) return;
    dragDepth++;
    dragShow(batchUnder(e));
    dragAlive();
  });
  // Dropping anything anywhere must not make the browser open the file and lose the page.
  window.addEventListener('dragover', function (e) {
    e.preventDefault();
    if (!carriesFiles(e) || !takesDrops()) { if (e.dataTransfer) e.dataTransfer.dropEffect = 'none'; return; }
    e.dataTransfer.dropEffect = 'copy';
    dragShow(batchUnder(e));
    dragAlive();
  });
  window.addEventListener('dragleave', function (e) {
    if (!carriesFiles(e)) return;
    if (--dragDepth <= 0) dragHide();
  });
  window.addEventListener('drop', function (e) {
    e.preventDefault();
    var sec = dragOn;
    dragHide();
    if (!carriesFiles(e) || !takesDrops()) return;
    // The folders have to be asked for now: the drop's list empties once this handler returns.
    var dt = e.dataTransfer, entries = [], folder = null;
    if (dt.items && dt.items.length && dt.items[0].webkitGetAsEntry) {
      for (var i = 0; i < dt.items.length; i++) {
        var en = dt.items[i].kind === 'file' ? dt.items[i].webkitGetAsEntry() : null;
        if (en) entries.push(en);
      }
    }
    var dirs = entries.filter(function (en) { return en.isDirectory; });
    if (dirs.length === 1) folder = dirs[0].name;
    var got = dirs.length ? filesIn(entries) : Promise.resolve([].slice.call(dt.files));
    got.then(function (files) { take(files, sec ? sec.__g : null, folder, !!dirs.length); });
  });

  // Files a computer leaves in folders for itself, never something to keep.
  function junk(name) { return name.charAt(0) === '.' || /^(thumbs\.db|desktop\.ini)$/i.test(name); }
  function filesIn(entries) {
    var out = [];
    function walk(en) {
      if (junk(en.name)) return Promise.resolve();
      if (en.isFile) return new Promise(function (ok) { en.file(function (f) { out.push(f); ok(); }, function () { ok(); }); });
      var reader = en.createReader();
      // A folder is read a hundred or so entries at a time, until it answers with none.
      return new Promise(function (ok) {
        (function more() {
          reader.readEntries(function (list) {
            if (!list.length) { ok(); return; }
            Promise.all(list.map(walk)).then(more);
          }, function () { ok(); });
        })();
      });
    }
    return Promise.all(entries.map(walk)).then(function () {
      return out.sort(function (a, b) { return a.name.localeCompare(b.name, undefined, { numeric: true }); });
    });
  }

  // Where dropped or pasted files go. On a batch: straight up into it. Anywhere else: into the queue,
  // with the upload panel in view so Upload is the next tap.
  function take(files, g, folder, fromFolder) {
    if (!files.length) { tell(fromFolder ? 'That folder is empty.' : 'Nothing to add.', 'err'); return; }
    if (g) {
      var n = add(files, g.slug ? g.label : '');
      if (!n) return;
      if (sending) { tell(plural(n, 'file') + ' more for ' + g.label + '.'); return; }
      send();
      return;
    }
    if (folder && !els.label.value.trim() && !sending) { els.label.value = folder; updateHint(); }
    if (add(files)) openSheet();
  }

  // A pasted screenshot arrives as "image.png" every time; a name with its time tells them apart.
  function pastedName(f) {
    var m = /^image\.(png|jpe?g|gif|webp)$/i.exec(f.name);
    if (!m) return f;
    var d = new Date(), two = function (x) { return ('0' + x).slice(-2); };
    var name = 'Pasted ' + d.getFullYear() + '-' + two(d.getMonth() + 1) + '-' + two(d.getDate())
      + ' ' + two(d.getHours()) + '.' + two(d.getMinutes()) + '.' + two(d.getSeconds()) + '.' + m[1].toLowerCase();
    return new File([f], name, { type: f.type, lastModified: f.lastModified });
  }
  document.addEventListener('paste', function (e) {
    var dt = e.clipboardData;
    if (!takesDrops() || !dt || !dt.files || !dt.files.length) return;
    e.preventDefault();
    take([].map.call(dt.files, pastedName), null, null, false);
  });

  els.viewerClose.onclick = closeViewer;
  els.viewerDel.onclick = deleteShown;
  els.viewerPrev.onclick = function () { step(-1); };
  els.viewerNext.onclick = function () { step(1); };
  els.viewer.addEventListener('click', function (e) {
    // A tap on the dark area closes; the end of a swipe that lands there does not.
    if (Date.now() - swiped < 400) return;
    if (e.target === els.viewer || e.target === els.viewerStage) closeViewer();
  });

  document.addEventListener('keydown', function (e) {
    if (e.key === 'Escape' && binOpen) { closeBin(); return; }
    if (e.key === 'Escape' && moving) { closeMover(); return; }
    if (moving) return;
    if (!view) { if (e.key === 'Escape') { closeMenu(); closeSheet(); pickEnd(); } return; }
    if (e.key === 'Escape' && !els.viewerQMenu.hidden) { closeQ(); return; }
    if (e.key === 'Escape') closeViewer();
    else if (e.key === 'ArrowLeft') step(-1);
    else if (e.key === 'ArrowRight') step(1);
  });

  // An iPhone home-screen app ignores downloads: tapping a link to an attachment does
  // nothing at all. There the file is fetched and handed to the share sheet instead,
  // which offers Save to Files. iOS only allows the share sheet straight after a tap,
  // so if fetching took too long the button turns into Save and the next tap opens it.
  var viaShare = navigator.standalone === true && typeof navigator.canShare === 'function';
  var fetched = null; // { href, file }

  function share(file) {
    navigator.share({ files: [file] }).then(function () {
      els.viewerDlText.textContent = 'Download';
    }, function (err) {
      els.viewerDlText.textContent = err && err.name === 'NotAllowedError' ? 'Save' : 'Download';
    });
  }

  els.viewerDl.addEventListener('click', function (e) {
    if (!viaShare || !view) return;
    e.preventDefault();
    var href = els.viewerDl.href, name = view.group.files[view.index].name;
    if (fetched && fetched.href === href) { share(fetched.file); return; }
    els.viewerDlText.textContent = 'Loading';
    api(href).then(function (r) {
      if (!r.ok) throw new Error(r.status);
      return r.blob();
    }).then(function (blob) {
      if (els.viewerDl.href !== href) return; // moved on to another file meanwhile
      var file = new File([blob], name, { type: blob.type || 'application/octet-stream' });
      if (!navigator.canShare({ files: [file] })) { location.href = href; return; }
      fetched = { href: href, file: file };
      share(file);
    }).catch(function (e) {
      if (els.viewerDl.href === href) els.viewerDlText.textContent = e === SIGNED_OUT ? 'Download' : 'Failed';
    });
  });

  // Leaving mid-upload loses the upload; leaving with files merely staged loses the selection.
  // Both are worth a prompt, and neither is worth one once the page is idle.
  window.addEventListener('beforeunload', function (e) {
    if (leaving || (!sending && !staged.length)) return;
    e.preventDefault();
    e.returnValue = '';
  });

  // The launcher and the sign-in page pause their drifting light in a hidden tab;
  // so does this one. Nothing should animate in a tab nobody is looking at.
  // The home-screen app is not reloaded when it comes back from the background either (no pageshow), so
  // after more than half a minute away the listing is fetched again: files added from another device show.
  var hiddenAt = 0;
  document.addEventListener('visibilitychange', function () {
    els.field.classList.toggle('rest', document.hidden);
    if (document.hidden) { hiddenAt = Date.now(); rememberPlace(); return; }
    // Back after a night away, "Today" on a batch is yesterday now: the dates are redrawn from the clock at once.
    if (loaded) render();
    if (((hiddenAt && Date.now() - hiddenAt > 30000) || !fresh) && !signedOut) refresh();
  });

  // Coming back to a tab the browser had put to sleep restores the page as it was
  // rather than reloading it, so nothing on screen moves — but the listing behind it
  // may be hours old. Fetch it again quietly instead of rebuilding the page.
  window.addEventListener('pageshow', function (e) {
    if (e.persisted) refresh();
  });
  window.addEventListener('online', function () { if (!fresh && !signedOut) refresh(); });

  renderStage();
  updateHint();
  drawKept();
  refresh();
})();
