/* 时序 DayFlow — 日程分享 */
(function () {
  'use strict';

  const U = window.DayFlow.util;
  const store = window.DayFlow.store;
  const CATEGORIES = window.DayFlow.CATEGORIES;

  const PREFS_KEY = 'dayflow.poster.v1';
  const FONT = '"PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", "Geist", system-ui, sans-serif';
  const W = 1080;
  const SCALE = 2;
  const M = 56;
  const P = 52;
  const TIME_W = 124;
  const TIME_GAP = 26;

  const STYLES = {
    clean: {
      name: '极简',
      bg: '#f1f3f7',
      card: '#ffffff',
      border: '#e1e6ee',
      text: '#15181d',
      muted: '#5f6672',
      faint: '#8b93a1',
      accent: '#1d5fbf',
      ddl: '#b42318',
      radius: 28,
      shadow: false,
      band: false,
      corners: false
    },
    card: {
      name: '纸卡',
      bg: '#efe9de',
      card: '#fffdf8',
      border: '#e6dccb',
      text: '#2b251d',
      muted: '#746a5a',
      faint: '#a1947f',
      accent: '#9a5b2e',
      ddl: '#a33a2a',
      radius: 34,
      shadow: true,
      band: true,
      corners: false
    },
    night: {
      name: '夜航',
      bg: '#0b111a',
      card: '#111a26',
      border: '#253346',
      text: '#e9f1fb',
      muted: '#9fb0c4',
      faint: '#6f8199',
      accent: '#5ad1ff',
      ddl: '#ff7b72',
      radius: 22,
      shadow: false,
      band: false,
      corners: true
    }
  };

  function loadPrefs() {
    const fallback = { showNotes: true, showTitle: true, style: 'card' };
    try {
      const saved = JSON.parse(localStorage.getItem(PREFS_KEY) || 'null');
      if (!saved || typeof saved !== 'object') return fallback;
      return {
        showNotes: saved.showNotes !== false,
        showTitle: saved.showTitle !== false,
        style: STYLES[saved.style] ? saved.style : fallback.style
      };
    } catch (err) {
      return fallback;
    }
  }

  function savePrefs(prefs) {
    try {
      localStorage.setItem(PREFS_KEY, JSON.stringify({
        showNotes: prefs.showNotes !== false,
        showTitle: prefs.showTitle !== false,
        style: STYLES[prefs.style] ? prefs.style : 'card'
      }));
    } catch (err) {
      /* 本地存储不可用时仍然可以导出 */
    }
  }

  function colorOf(category) {
    const item = CATEGORIES[category];
    return (item && item.color) || '#6b6b6b';
  }

  function roundRect(ctx, x, y, w, h, r) {
    const radius = Math.max(0, Math.min(r, w / 2, h / 2));
    ctx.beginPath();
    ctx.moveTo(x + radius, y);
    ctx.arcTo(x + w, y, x + w, y + h, radius);
    ctx.arcTo(x + w, y + h, x, y + h, radius);
    ctx.arcTo(x, y + h, x, y, radius);
    ctx.arcTo(x, y, x + w, y, radius);
    ctx.closePath();
  }

  function lastBreak(text) {
    for (let i = text.length - 1; i > 0; i -= 1) {
      if (/[\s，。、；：！？,.;:!?/·—)）]/.test(text[i])) return i + 1;
    }
    return -1;
  }

  /** 按字符换行：中文可任意断行，英文尽量在空格或标点处断开，绝不截断。 */
  function wrapText(ctx, text, maxWidth) {
    const source = String(text == null ? '' : text).replace(/\r\n?/g, '\n');
    if (!source) return [];
    const lines = [];
    source.split('\n').forEach((paragraph) => {
      if (!paragraph) {
        lines.push('');
        return;
      }
      let line = '';
      Array.from(paragraph).forEach((ch) => {
        if (!line && ch === ' ') return;
        const next = line + ch;
        if (line && ctx.measureText(next).width > maxWidth) {
          const point = lastBreak(line);
          if (point > 0 && line.length - point <= 18) {
            lines.push(line.slice(0, point).replace(/\s+$/, ''));
            line = line.slice(point).replace(/^\s+/, '') + ch;
          } else {
            lines.push(line);
            line = ch;
          }
        } else {
          line = next;
        }
      });
      if (line) lines.push(line);
    });
    return lines;
  }

  function buildStatText(events, dateStr) {
    const relative = U.relativeCN(dateStr);
    const year = U.fromYmd(dateStr).getFullYear() + '年';
    if (!events.length) {
      return relative ? year + ' · ' + relative : year;
    }
    const parts = [];
    if (relative) parts.push(relative);
    const total = events.reduce((sum, evt) => sum + Math.max(0, evt.end - evt.start), 0);
    parts.push(events.length + ' 项安排');
    parts.push(U.fmtDuration(total));
    const done = events.filter((evt) => evt.done).length;
    if (done) parts.push('完成 ' + done + ' 项');
    return year + ' · ' + parts.join(' · ');
  }

  function paletteFor(events, ddls, style) {
    const colors = [];
    events.forEach((evt) => {
      const color = colorOf(evt.category);
      if (colors.indexOf(color) < 0) colors.push(color);
    });
    if (ddls.length) colors.push(style.ddl);
    if (!colors.length) colors.push(style.accent);
    return colors.slice(0, 7);
  }

  function drawBrand(ctx, x, y, style) {
    ctx.save();
    ctx.strokeStyle = style.accent;
    ctx.fillStyle = style.accent;
    ctx.lineWidth = 2.6;
    ctx.lineCap = 'round';
    ctx.beginPath();
    ctx.moveTo(x + 1, y + 5);
    ctx.lineTo(x + 21, y + 5);
    ctx.moveTo(x + 1, y + 13);
    ctx.lineTo(x + 14, y + 13);
    ctx.moveTo(x + 1, y + 21);
    ctx.lineTo(x + 18, y + 21);
    ctx.stroke();
    ctx.beginPath();
    ctx.arc(x + 27, y + 13, 3.2, 0, Math.PI * 2);
    ctx.fill();

    ctx.textBaseline = 'top';
    ctx.fillStyle = style.text;
    ctx.font = '600 24px ' + FONT;
    ctx.fillText('时序', x + 40, y);
    const nameWidth = ctx.measureText('时序').width;
    ctx.fillStyle = style.muted;
    ctx.font = '500 17px ' + FONT;
    ctx.fillText('DayFlow', x + 40 + nameWidth + 10, y + 5);
    ctx.restore();
  }

  function drawCorners(ctx, x, y, w, h, len, color) {
    ctx.save();
    ctx.strokeStyle = color;
    ctx.globalAlpha = 0.62;
    ctx.lineWidth = 2;
    ctx.lineCap = 'square';
    ctx.beginPath();
    ctx.moveTo(x, y + len);
    ctx.lineTo(x, y);
    ctx.lineTo(x + len, y);
    ctx.moveTo(x + w - len, y);
    ctx.lineTo(x + w, y);
    ctx.lineTo(x + w, y + len);
    ctx.moveTo(x + w, y + h - len);
    ctx.lineTo(x + w, y + h);
    ctx.lineTo(x + w - len, y + h);
    ctx.moveTo(x + len, y + h);
    ctx.lineTo(x, y + h);
    ctx.lineTo(x, y + h - len);
    ctx.stroke();
    ctx.restore();
  }

  function drawRow(ctx, row, style, titleFont, metaFont, noteFont) {
    const barHeight = Math.max(12, row.height - 14);
    ctx.save();
    ctx.globalAlpha = row.done ? 0.36 : 1;
    ctx.fillStyle = row.color;
    roundRect(ctx, row.barX, row.y + 7, 4, barHeight, 2);
    ctx.fill();
    ctx.restore();

    ctx.textBaseline = 'top';
    ctx.fillStyle = style.text;
    ctx.font = '600 29px ' + FONT;
    ctx.fillText(row.start, row.timeX, row.y);
    ctx.fillStyle = style.muted;
    ctx.font = '400 20px ' + FONT;
    ctx.fillText(row.end, row.timeX, row.y + 39);

    ctx.fillStyle = row.done ? style.muted : style.text;
    ctx.font = titleFont;
    row.titleLines.forEach((line, index) => {
      ctx.fillText(line, row.titleX, row.y + index * row.titleLineH);
    });

    let metaY = row.y + row.titleLines.length * row.titleLineH + (row.meta.length ? 7 : 0);
    row.meta.forEach((block) => {
      ctx.fillStyle = block.kind === 'note' ? style.faint : style.muted;
      ctx.font = block.kind === 'note' ? noteFont : metaFont;
      block.lines.forEach((line, index) => {
        ctx.fillText(line, row.titleX, metaY + index * 31);
      });
      metaY += block.lines.length * 31;
    });
  }

  async function buildDayCanvas(dateStr, options) {
    const opts = Object.assign({ showNotes: true, showTitle: true, style: 'card' }, options || {});
    const style = STYLES[opts.style] || STYLES.card;
    const showNotes = opts.showNotes !== false;
    const showTitle = opts.showTitle !== false;
    const date = /^\d{4}-\d{2}-\d{2}$/.test(String(dateStr || '')) ? dateStr : U.todayStr();

    try {
      if (document.fonts && document.fonts.ready) await document.fonts.ready;
    } catch (err) {
      /* 字体加载失败时使用系统字体 */
    }

    const events = store.byDate(date);
    const ddls = store.ddlsByDate(date);

    const measure = document.createElement('canvas').getContext('2d');
    const contentX = M + P;
    const contentW = W - M * 2 - P * 2;
    const titleX = contentX + 20 + TIME_W + TIME_GAP;
    const titleW = contentW - 20 - TIME_W - TIME_GAP;
    const titleFont = '600 30px ' + FONT;
    const ddlTitleFont = '600 26px ' + FONT;
    const metaFont = '400 21px ' + FONT;
    const noteFont = '400 20px ' + FONT;

    function layoutMeta(target, key, label, text) {
      if (!text) return;
      measure.font = key === 'note' ? noteFont : metaFont;
      target.push({
        kind: key,
        lines: wrapText(measure, label + text, titleW)
      });
    }

    const rows = events.map((evt) => {
      const done = !!evt.done;
      const title = (done ? '✓ ' : '') + evt.title;
      measure.font = titleFont;
      const titleLines = wrapText(measure, title, titleW);
      const meta = [];
      if (evt.location) layoutMeta(meta, 'loc', '地点 · ', evt.location);
      if (showNotes && evt.note) layoutMeta(meta, 'note', '备注 · ', evt.note);
      const metaH = meta.reduce((sum, block) => sum + block.lines.length * 31, 0);
      const height = Math.max(86, titleLines.length * 40 + metaH + 16);
      return {
        kind: 'event',
        y: 0,
        height,
        barX: contentX,
        timeX: contentX + 20,
        titleX,
        titleLineH: 40,
        start: U.fmtTime(evt.start),
        end: U.fmtTime(evt.end),
        color: colorOf(evt.category),
        done,
        titleLines,
        meta
      };
    });

    const ddlRows = ddls.map((ddl) => {
      measure.font = ddlTitleFont;
      const titleLines = wrapText(measure, (ddl.done ? '✓ ' : '') + ddl.title, titleW);
      const meta = [];
      if (showNotes && ddl.note) layoutMeta(meta, 'note', '备注 · ', ddl.note);
      const metaH = meta.reduce((sum, block) => sum + block.lines.length * 31, 0);
      const height = Math.max(72, titleLines.length * 36 + metaH + 14);
      return {
        kind: 'ddl',
        y: 0,
        height,
        barX: contentX,
        timeX: contentX + 20,
        titleX,
        titleLineH: 36,
        start: U.fmtTime(ddl.time),
        end: '',
        color: style.ddl,
        done: !!ddl.done,
        titleLines,
        meta
      };
    });

    const brandH = showTitle ? 62 : 0;
    const dateH = 76;
    measure.font = '400 23px ' + FONT;
    const statLines = wrapText(measure, buildStatText(events, date), contentW);
    const statsH = Math.max(1, statLines.length) * 31;
    const headerH = brandH + dateH + statsH;
    const headerTop = M + P;
    const rowsTop = headerTop + headerH + 34;

    let y = rowsTop;
    rows.forEach((row) => {
      row.y = y;
      y += row.height + 26;
    });
    if (rows.length) y -= 26;

    const ddlLabel = { y: 0 };
    if (ddlRows.length) {
      if (rows.length) y += 46;
      ddlLabel.y = y;
      y += 38;
      ddlRows.forEach((row) => {
        row.y = y;
        y += row.height + 22;
      });
      y -= 22;
    }

    const emptyY = rowsTop + 24;
    if (!rows.length && !ddlRows.length) y = emptyY + 92;

    const contentEnd = y;
    let height = contentEnd + (showTitle ? 66 : 0) + P + M;
    height = Math.max(height, 720);

    const useScale = height * SCALE > 20000 ? 1 : SCALE;
    const canvas = document.createElement('canvas');
    canvas.width = Math.round(W * useScale);
    canvas.height = Math.round(height * useScale);
    const ctx = canvas.getContext('2d');
    ctx.scale(useScale, useScale);
    ctx.textBaseline = 'top';

    ctx.fillStyle = style.bg;
    ctx.fillRect(0, 0, W, height);

    const cardX = M;
    const cardY = M;
    const cardW = W - M * 2;
    const cardH = height - M * 2;

    if (style.shadow) {
      ctx.save();
      ctx.shadowColor = 'rgba(36, 29, 20, .18)';
      ctx.shadowBlur = 42;
      ctx.shadowOffsetY = 18;
      ctx.fillStyle = style.card;
      roundRect(ctx, cardX, cardY, cardW, cardH, style.radius);
      ctx.fill();
      ctx.restore();
    } else {
      ctx.fillStyle = style.card;
      roundRect(ctx, cardX, cardY, cardW, cardH, style.radius);
      ctx.fill();
    }

    if (style.band) {
      const colors = paletteFor(events, ddls, style);
      const segW = cardW / colors.length;
      ctx.save();
      roundRect(ctx, cardX, cardY, cardW, cardH, style.radius);
      ctx.clip();
      colors.forEach((color, index) => {
        ctx.fillStyle = color;
        ctx.fillRect(cardX + index * segW, cardY, segW + 0.6, 7);
      });
      ctx.restore();
    }

    ctx.strokeStyle = style.border;
    ctx.lineWidth = 1.5;
    roundRect(ctx, cardX, cardY, cardW, cardH, style.radius);
    ctx.stroke();

    if (style.corners) {
      drawCorners(ctx, cardX + 16, cardY + 16, cardW - 32, cardH - 32, 24, style.accent);
    }

    let top = headerTop;
    if (showTitle) {
      drawBrand(ctx, contentX, top, style);
      top += brandH;
    }

    ctx.textBaseline = 'top';
    const dateMain = (U.fromYmd(date).getMonth() + 1) + '月' + U.fromYmd(date).getDate() + '日';
    ctx.fillStyle = style.text;
    ctx.font = '700 62px ' + FONT;
    ctx.fillText(dateMain, contentX, top);
    const dateWidth = ctx.measureText(dateMain).width;
    ctx.fillStyle = style.muted;
    ctx.font = '500 27px ' + FONT;
    ctx.fillText(U.weekdayCN(date), contentX + dateWidth + 18, top + 29);

    ctx.fillStyle = style.muted;
    ctx.font = '400 23px ' + FONT;
    statLines.forEach((line, index) => {
      ctx.fillText(line, contentX, top + dateH + index * 31);
    });

    rows.forEach((row) => drawRow(ctx, row, style, titleFont, metaFont, noteFont));

    if (ddlRows.length) {
      ctx.fillStyle = style.ddl;
      ctx.font = '600 22px ' + FONT;
      ctx.fillText('截止事项', contentX + 14, ddlLabel.y);
      ctx.fillStyle = style.ddl;
      roundRect(ctx, contentX, ddlLabel.y + 4, 3, 18, 1.5);
      ctx.fill();
      ddlRows.forEach((row) => {
        drawRow(ctx, row, style, ddlTitleFont, metaFont, noteFont);
      });
    }

    if (!rows.length && !ddlRows.length) {
      ctx.fillStyle = style.text;
      ctx.font = '600 30px ' + FONT;
      ctx.fillText('这一天还没有安排', contentX, emptyY);
      ctx.fillStyle = style.muted;
      ctx.font = '400 22px ' + FONT;
      ctx.fillText('在时间轴上放一件事，或直接对 Agent 说一句。', contentX, emptyY + 46);
    }

    if (showTitle) {
      const footY = cardY + cardH - P - 24;
      ctx.fillStyle = style.faint;
      ctx.font = '400 18px ' + FONT;
      ctx.fillText('时序 DayFlow', contentX, footY);
      const now = new Date();
      const stamp = now.getFullYear() + '-' + U.pad(now.getMonth() + 1) + '-' + U.pad(now.getDate()) +
        ' ' + U.pad(now.getHours()) + ':' + U.pad(now.getMinutes());
      ctx.textAlign = 'right';
      ctx.fillText('导出于 ' + stamp, contentX + contentW, footY);
      ctx.textAlign = 'left';
    }

    return canvas;
  }

  function makePngFile(canvas, dateStr) {
    return new Promise((resolve) => {
      if (typeof File !== 'function' || !canvas.toBlob) {
        resolve(null);
        return;
      }
      canvas.toBlob((blob) => {
        if (!blob) {
          resolve(null);
          return;
        }
        try {
          resolve(new File([blob], 'dayflow-' + dateStr + '.png', { type: 'image/png' }));
        } catch (err) {
          resolve(null);
        }
      }, 'image/png');
    });
  }

  function canNativeShare() {
    if (!navigator.share || !navigator.canShare) return false;
    const ua = navigator.userAgent || '';
    return /Android|iPhone|iPad|iPod|Mobile/i.test(ua) ||
      (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1);
  }

  async function shareCanvas(canvas, dateStr) {
    const date = /^\d{4}-\d{2}-\d{2}$/.test(String(dateStr || '')) ? dateStr : U.todayStr();
    if (canNativeShare()) {
      const file = await makePngFile(canvas, date);
      if (file) {
        try {
          if (navigator.canShare({ files: [file] })) {
            await navigator.share({
              files: [file],
              title: '时序 · 日程分享',
              text: U.monthDayCN(date) + ' 的日程'
            });
            return 'shared';
          }
        } catch (err) {
          if (err && err.name === 'AbortError') return 'cancelled';
        }
      }
    }
    return saveCanvas(canvas, date);
  }

  function saveCanvas(canvas, dateStr) {
    const date = /^\d{4}-\d{2}-\d{2}$/.test(String(dateStr || '')) ? dateStr : U.todayStr();
    const filename = 'dayflow-' + date + '.png';
    const dataUrl = canvas.toDataURL('image/png');

    if (window.DayFlowNative && typeof window.DayFlowNative.exportFile === 'function') {
      try {
        window.DayFlowNative.exportFile(filename, 'image/png', dataUrl);
        return 'native';
      } catch (err) {
        /* 原生桥不可用时回退浏览器下载 */
      }
    }

    const download = (href, revoke) => {
      const a = document.createElement('a');
      a.href = href;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
      if (revoke) setTimeout(() => URL.revokeObjectURL(href), 3000);
    };

    if (canvas.toBlob) {
      canvas.toBlob((blob) => {
        if (!blob) {
          download(dataUrl, false);
          return;
        }
        const url = URL.createObjectURL(blob);
        download(url, true);
      }, 'image/png');
    } else {
      download(dataUrl, false);
    }
    return 'browser';
  }

  window.DayFlow = window.DayFlow || {};
  window.DayFlow.poster = {
    styles: STYLES,
    loadPrefs,
    savePrefs,
    buildDayCanvas,
    shareCanvas,
    saveCanvas
  };
})();
